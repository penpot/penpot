;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.comments
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.geom.point :as gpt]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uri :as uri]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as sql]
   [app.email :as eml]
   [app.features.fdata :as feat.fdata]
   [app.loggers.audit :as-alias audit]
   [app.loggers.webhooks :as-alias webhooks]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.profile :as profile]
   [app.rpc.commands.teams :as teams]
   [app.rpc.doc :as-alias doc]
   [app.rpc.permissions :as perms]
   [app.rpc.prepare :as prepare]
   [app.rpc.quotes :as quotes]
   [app.rpc.retry :as rtry]
   [app.util.services :as sv]
   [clojure.set :as set]
   [cuerdas.core :as str]))

;; --- GENERAL PURPOSE INTERNAL HELPERS

(def r-mentions-split #"@\[[^\]]*\]\([^\)]*\)")
(def r-mentions #"@\[([^\]]*)\]\(([^\)]*)\)")

(def comment-max-length 750)

(defn- share-link-pages
  "The set of pages granted by a share-link, or nil when the access to the
   file is not restricted to a page scope."
  [perms]
  (when (= :share-link (:type perms))
    (or (:pages perms) #{})))

(defn- format-comment
  [{:keys [content]}]
  (->> (d/interleave-all
        (str/split content r-mentions-split)
        (->> (re-seq r-mentions content)
             (map (fn [[_ user _]] user))))
       (str/join "")))

(defn- format-comment-url
  [thread file]
  (str/ffmt "%/#/workspace?%"
            (cf/get :public-uri)
            (uri/map->query-string
             {:file-id (:id file)
              :page-id (:page-id file)
              :team-id (:team-id file)
              :comment-id (:id thread)})))

(defn- format-comment-ref
  [thread file]
  (str/ffmt "#%, %, %"
            (:seqn thread)
            (:name file)
            (:page-name file)))

(defn- get-team-users
  [conn team-id]
  (->> (teams/get-users+props conn team-id)
       (map profile/decode-row)
       (d/index-by :id)))

(defn- notification-email?
  [profile-id owner-id props]
  (if (= profile-id owner-id)
    (not= :none (-> props :notifications :email-comments))
    (= :all (-> props :notifications :email-comments))))

(defn- mention-email?
  [props]
  (not= :none (-> props :notifications :email-comments)))

(defn send-comment-emails!
  [{:keys [::db/conn] :as cfg} profile comment thread file]
  (let [team-users        (get-team-users conn (:team-id file))
        comment-reference (format-comment-ref thread file)
        comment-content   (format-comment comment)
        comment-url       (format-comment-url thread file)
        profile-id        (get profile :id)

        ;; Users mentioned in this comment
        comment-mentions
        (-> (:mentions comment)
            (disj profile-id))

        ;; Users mentioned in this thread
        thread-mentions
        (-> (:mentions thread)
            ;; Remove the mentions in the comment because we're already sending a
            ;; notification
            (set/difference comment-mentions)
            (disj profile-id))

        ;; All users
        notificate-users-ids
        (-> (set (keys team-users))
            (set/difference comment-mentions)
            (set/difference thread-mentions)
            (disj profile-id))]

    (doseq [mention comment-mentions]
      (let [{:keys [fullname email props]} (get team-users mention)]
        (when (mention-email? props)
          (eml/send-template
           cfg
           {::eml/reuse-conn true
            ::eml/template "comment-mention"
            :public-uri (cf/get :public-uri)
            :to email
            :name fullname
            :source-user (:fullname profile)
            :comment-reference comment-reference
            :comment-content comment-content
            :comment-url comment-url}))))

    ;; Send to the thread users
    (doseq [mention thread-mentions]
      (let [{:keys [fullname email props]} (get team-users mention)]
        (when (mention-email? props)
          (eml/send-template
           cfg
           {::eml/reuse-conn true
            ::eml/template "comment-thread"
            :public-uri (cf/get :public-uri)
            :to email
            :name fullname
            :source-user (:fullname profile)
            :comment-reference comment-reference
            :comment-content comment-content
            :comment-url comment-url}))))

    ;; Send to users with the "all" flag activated
    (doseq [user-id notificate-users-ids]
      (let [{:keys [id fullname email props]} (get team-users user-id)]
        (when (notification-email? id (:owner-id thread) props)
          (eml/send-template
           cfg
           {::eml/reuse-conn true
            ::eml/template "comment-notification"
            :public-uri (cf/get :public-uri)
            :to email
            :name fullname
            :source-user (:fullname profile)
            :comment-reference comment-reference
            :comment-content comment-content
            :comment-url comment-url}))))))

(defn- decode-row
  [{:keys [participants position mentions] :as row}]
  (cond-> row
    (db/pgpoint? position) (assoc :position (db/decode-pgpoint position))
    (db/pgobject? participants) (assoc :participants (db/decode-transit-pgobject participants))
    (db/pgarray? mentions) (assoc :mentions (db/decode-pgarray mentions #{}))))

(def xf-decode-row
  (map decode-row))

(defn- get-file
  "A specialized version of get-file for comments module."
  [cfg file-id page-id]
  (feat.fdata/with-pointers cfg
    (let [file (bfc/get-file cfg file-id)
          data (get file :data)]
      (-> file
          (assoc :page-name (dm/get-in data [:pages-index page-id :name]))
          (assoc :page-id page-id)
          (dissoc :data)
          ;; The storage pointer is internal bookkeeping: it never leaves the
          ;; backend in a response.
          (bfc/file->response)))))

;; FIXME: rename
(defn- get-comment-thread
  [conn thread-id & {:as opts}]
  (-> (db/get-by-id conn :comment-thread thread-id opts)
      (decode-row)))

(defn- get-comment
  [conn comment-id & {:as opts}]
  (db/get-by-id conn :comment comment-id opts))

(defn- require-found
  "Returns `value` when present, or raises the standard :not-found error."
  [value]
  (or value
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "not found")))

(defn- require-prepared-location
  [params thread]
  (let [context (require-found (prepare/get-context params))]
    (when-not (= (select-keys context [:file-id :page-id])
                 (select-keys thread [:file-id :page-id]))
      (ex/raise :type :not-found :code :object-not-found :hint "not found"))
    thread))

(def ^:private sql:get-thread-location
  "SELECT ct.file_id, ct.page_id
     FROM comment_thread AS ct
    WHERE ct.id = ?")

(def ^:private sql:get-comment-location
  "SELECT ct.file_id, ct.page_id
     FROM comment AS c
     JOIN comment_thread AS ct ON (ct.id = c.thread_id)
    WHERE c.id = ?")

(defn- get-thread-location
  "Returns the file and page of the comment thread `thread-id`, or nil when
  the thread does not exist."
  [cfg thread-id]
  (when-let [thread-id (uuid/coerce thread-id)]
    (db/exec-one! cfg [sql:get-thread-location thread-id])))

(defn- get-comment-location
  "Returns the file and page of the thread that owns `comment-id`, or nil
  when the comment does not exist."
  [cfg comment-id]
  (when-let [comment-id (uuid/coerce comment-id)]
    (db/exec-one! cfg [sql:get-comment-location comment-id])))

(defn- authorize-comment
  "Checks comment access for `profile-id` to `file-id` on `page-id` through
  the membership or the share link `share-id`, and returns the authorizer
  result."
  [cfg profile-id file-id share-id page-id]
  (require-found file-id)
  (perms/authorize cfg profile-id {:resource [:file file-id]
                                   :access   :comment
                                   :share-id share-id
                                   :page-id  page-id}))

(defn- prepared-comment
  "Builds the prepared context and file reference of an authorized comment
  request."
  [{:keys [team-id permissions]} file-id page-id]
  {:context  {:file-id     file-id
              :page-id     page-id
              :permissions permissions}
   :sso-refs [(cond-> {:type :file :id file-id :team-id team-id}
                (= :share-link (:type permissions)) (assoc :sso-exempt true))]})

(defn- prepare-file-comment
  "Preparation of a comment method that reaches `file-id` through `share-id`,
  on `page-id` when given: checks comment access once and returns the file
  reference."
  ([cfg params]
   (prepare-file-comment cfg params nil))
  ([cfg {:keys [::rpc/profile-id file-id share-id] :as params} page-id]
   (let [{:keys [context sso-refs]}
         (prepared-comment (authorize-comment cfg profile-id file-id share-id page-id)
                           file-id page-id)]
     {:params   params
      :context  context
      :sso-refs sso-refs})))

(defn- prepare-thread-comment
  "Preparation of a comment method that names its comment thread by
  `thread-key`: resolves the file and page of the thread, checks comment
  access once and returns the file reference. An unknown thread has no
  access check nor reference, so the handler reports it."
  [cfg {:keys [::rpc/profile-id share-id] :as params} thread-key]
  (if-let [{:keys [file-id page-id]} (get-thread-location cfg (get params thread-key))]
    (let [{:keys [context sso-refs]}
          (prepared-comment (authorize-comment cfg profile-id file-id share-id page-id)
                            file-id page-id)]
      {:params   params
       :context  context
       :sso-refs sso-refs})
    {:params   params
     :context  nil
     :sso-refs []}))

(defn- prepare-thread-comment-by-thread-id
  [cfg params]
  (prepare-thread-comment cfg params :thread-id))

(defn- prepare-thread-comment-by-id
  [cfg params]
  (prepare-thread-comment cfg params :id))

(defn- prepare-comment
  "Preparation of a comment method that names its comment by :id: resolves
  the file and page of its thread, checks comment access once and returns
  the file reference. An unknown comment has no access check nor reference,
  so the handler reports it."
  [cfg {:keys [::rpc/profile-id id share-id] :as params}]
  (if-let [{:keys [file-id page-id]} (get-comment-location cfg id)]
    (let [{:keys [context sso-refs]}
          (prepared-comment (authorize-comment cfg profile-id file-id share-id page-id)
                            file-id page-id)]
      {:params   params
       :context  context
       :sso-refs sso-refs})
    {:params   params
     :context  nil
     :sso-refs []}))

(defn- prepare-get-comment-thread
  "Preparation of get-comment-thread: checks comment access to :file-id,
  constrained to the page of the thread when the thread belongs to it, and
  returns the file reference."
  [cfg {:keys [::rpc/profile-id file-id id share-id] :as params}]
  (let [location (get-thread-location cfg id)
        page-id  (when (= file-id (:file-id location))
                   (:page-id location))
        {:keys [context sso-refs]}
        (prepared-comment (authorize-comment cfg profile-id file-id share-id page-id)
                          file-id page-id)]
    {:params   params
     :context  context
     :sso-refs sso-refs}))

(defn- prepare-create-comment-thread
  "Preparation of create-comment-thread: checks comment access to :file-id
  on :page-id and returns the file reference."
  [cfg {:keys [page-id] :as params}]
  (prepare-file-comment cfg params page-id))

(defn- prepare-get-unread-comment-threads
  "Preparation of get-unread-comment-threads: checks read access to
  :team-id and returns the team reference."
  [cfg {:keys [::rpc/profile-id team-id] :as params}]
  (perms/authorize cfg profile-id {:resource [:team team-id]
                                   :access   :read})
  {:params   params
   :context  nil
   :sso-refs [{:type :team :id team-id :team-id team-id}]})

(def ^:private sql:get-next-seqn
  "SELECT (f.comment_thread_seqn + 1) AS next_seqn
     FROM file AS f
    WHERE f.id = ?
      FOR UPDATE")

(defn- get-next-seqn
  [conn file-id]
  (let [res (db/exec-one! conn [sql:get-next-seqn file-id])]
    (:next-seqn res)))

(def sql:upsert-comment-thread-status
  "insert into comment_thread_status (thread_id, profile_id, modified_at)
   values (?, ?, ?)
       on conflict (thread_id, profile_id)
       do update set modified_at = ?
   returning modified_at;")

(defn upsert-comment-thread-status!
  ([conn profile-id thread-id]
   (upsert-comment-thread-status! conn profile-id thread-id (ct/in-future "1s")))
  ([conn profile-id thread-id mod-at]
   (db/exec-one! conn [sql:upsert-comment-thread-status thread-id profile-id mod-at mod-at])))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; QUERY COMMANDS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; --- COMMAND: Get Comment Threads

(declare ^:private get-comment-threads)

(def ^:private
  schema:get-comment-threads
  [:and
   [:map {:title "get-comment-threads"}
    [:file-id {:optional true} ::sm/uuid]
    [:team-id {:optional true} ::sm/uuid]
    [:share-id {:optional true} [:maybe ::sm/uuid]]]
   [::sm/contains-any #{:file-id :team-id}]])

(sv/defmethod ::get-comment-threads
  {::doc/added "1.15"
   ::sm/params schema:get-comment-threads
   ::rpc/prepare prepare-file-comment}
  [cfg {:keys [::rpc/profile-id file-id] :as params}]
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 (let [permissions (:permissions (prepare/get-context params))
                       threads     (get-comment-threads conn profile-id file-id)]
                   (if-let [pages (share-link-pages permissions)]
                     (filterv #(contains? pages (:page-id %)) threads)
                     threads)))))

(defn- get-comment-threads-sql
  [where]
  (str/ffmt
   "SELECT DISTINCT ON (ct.id)
           ct.*,
           pf.fullname AS owner_fullname,
           pf.email AS owner_email,
           pf.photo_id AS owner_photo_id,
           p.team_id AS team_id,
           f.name AS file_name,
           f.project_id AS project_id,
           first_value(c.content) OVER w AS content,
           (SELECT count(1)
              FROM comment AS c
             WHERE c.thread_id = ct.id) AS count_comments,
           (SELECT count(1)
              FROM comment AS c
             WHERE c.thread_id = ct.id
               AND c.created_at >= coalesce(cts.modified_at, ct.created_at)) AS count_unread_comments
      FROM comment_thread AS ct
     INNER JOIN comment AS c ON (c.thread_id = ct.id)
     INNER JOIN file AS f ON (f.id = ct.file_id)
     INNER JOIN project AS p ON (p.id = f.project_id)
      LEFT JOIN comment_thread_status AS cts ON (cts.thread_id = ct.id AND cts.profile_id = ?)
      LEFT JOIN profile AS pf ON (ct.owner_id = pf.id)
     WHERE f.deleted_at IS NULL
       AND p.deleted_at IS NULL
       %1
    WINDOW w AS (PARTITION BY c.thread_id ORDER BY c.created_at ASC)"
   where))

(def ^:private sql:comment-threads-by-file-id
  (get-comment-threads-sql "AND ct.file_id = ?"))

(defn- get-comment-threads
  [conn profile-id file-id]
  (->> (db/exec! conn [sql:comment-threads-by-file-id profile-id file-id])
       (into [] xf-decode-row)))

;; --- COMMAND: Get Unread Comment Threads

(def ^:private sql:unread-all-comment-threads-by-team
  (str "WITH threads AS ("
       (get-comment-threads-sql "AND p.team_id = ?")
       ")"
       "SELECT t.* FROM threads AS t
         WHERE t.count_unread_comments > 0"))

(def ^:private sql:unread-partial-comment-threads-by-team
  (str "WITH threads AS ("
       (get-comment-threads-sql "AND p.team_id = ? AND (ct.owner_id = ? OR ? = ANY(ct.mentions))")
       ")"
       "SELECT t.* FROM threads AS t
         WHERE t.count_unread_comments > 0"))

(defn- get-unread-comment-threads
  [cfg profile-id team-id]
  (let [profile (-> (db/get cfg :profile {:id profile-id} ::db/remove-deleted false)
                    (profile/decode-row))
        notify  (or (-> profile :props :notifications :dashboard-comments) :all)
        result  (case notify
                  :all     (db/exec! cfg [sql:unread-all-comment-threads-by-team profile-id team-id])
                  :partial (db/exec! cfg [sql:unread-partial-comment-threads-by-team profile-id team-id profile-id profile-id])
                  [])]
    (into [] xf-decode-row result)))

(def ^:private
  schema:get-unread-comment-threads
  [:map {:title "get-unread-comment-threads"}
   [:team-id ::sm/uuid]])

(sv/defmethod ::get-unread-comment-threads
  {::doc/added "1.15"
   ::sm/params schema:get-unread-comment-threads
   ::rpc/prepare prepare-get-unread-comment-threads}
  [cfg {:keys [::rpc/profile-id team-id]}]
  (get-unread-comment-threads cfg profile-id team-id))

;; --- COMMAND: Get Single Comment Thread

(def ^:private
  schema:get-comment-thread
  [:map {:title "get-comment-thread"}
   [:file-id ::sm/uuid]
   [:id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]])

(def ^:private sql:get-comment-thread
  (get-comment-threads-sql "AND ct.file_id = ? AND ct.id = ? AND ct.page_id = ?"))

(sv/defmethod ::get-comment-thread
  {::doc/added "1.15"
   ::sm/params schema:get-comment-thread
   ::rpc/prepare prepare-get-comment-thread}
  [cfg {:keys [::rpc/profile-id file-id id] :as params}]
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 (some-> (db/exec-one! conn [sql:get-comment-thread profile-id file-id id
                                             (:page-id (prepare/get-context params))])
                         (decode-row)))))

;; --- COMMAND: Retrieve Comments

(declare ^:private get-comments)

(def ^:private
  schema:get-comments
  [:map {:title "get-comments"}
   [:thread-id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]])

(sv/defmethod ::get-comments
  {::doc/added "1.15"
   ::sm/params schema:get-comments
   ::rpc/prepare prepare-thread-comment-by-thread-id}
  [cfg {:keys [thread-id] :as params}]
  (require-found (prepare/get-context params))
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 (let [{:keys [file-id page-id]} (prepare/get-context params)]
                   (get-comments conn thread-id file-id page-id)))))

(def sql:get-comments
  "SELECT c.*,
          ct.file_id AS file_id,
          pf.fullname AS owner_fullname,
          pf.email AS owner_email,
          pf.photo_id AS owner_photo_id
     FROM comment AS c
    INNER JOIN comment_thread AS ct ON (ct.id = c.thread_id)
     LEFT JOIN profile AS pf ON (c.owner_id = pf.id)
     WHERE c.thread_id = ? AND ct.file_id = ? AND ct.page_id = ?
    ORDER BY c.created_at ASC")

(defn- get-comments
  [conn thread-id file-id page-id]
  (->> (db/exec! conn [sql:get-comments thread-id file-id page-id])
       (into [] xf-decode-row)))

;; --- COMMAND: Get file comments users

;; All the profiles that had comment the file, plus the current
;; profile.

(defn- file-comment-users-sql
  [where]
  (str/ffmt
   "WITH available_profiles AS (
      SELECT DISTINCT c.owner_id AS id
        FROM comment c
        JOIN comment_thread ct
          ON ct.id = c.thread_id
       WHERE ct.file_id = ?::uuid
         %1
    ),
    profile_ids AS (
      SELECT id FROM available_profiles
      UNION
      SELECT ?::uuid
    )
    SELECT p.id,
           p.email,
           p.fullname AS name,
           p.fullname,
           p.photo_id,
           p.is_active
      FROM profile p
      JOIN profile_ids AS x
        ON x.id = p.id;"
   where))

(def ^:private sql:file-comment-users
  (file-comment-users-sql ""))

(def ^:private sql:file-comment-users-by-page
  (file-comment-users-sql "AND ct.page_id = ANY(?::uuid[])"))

(defn get-file-comments-users
  "Returns the profiles of the users that commented the file. When `pages` is
   not nil, only the commenters of the threads on those pages are returned."
  [conn file-id profile-id pages]
  (if (some? pages)
    (db/exec! conn [sql:file-comment-users-by-page
                    file-id
                    (db/create-array conn "uuid" pages)
                    profile-id])
    (db/exec! conn [sql:file-comment-users file-id profile-id])))

(def ^:private
  schema:get-profiles-for-file-comments
  [:map {:title "get-profiles-for-file-comments"}
   [:file-id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]])

(sv/defmethod ::get-profiles-for-file-comments
  "Retrieves a list of profiles with limited set of properties of all
  participants on comment threads of the file. When the request is done with
  a share link, only the participants on the pages granted by the link are
  returned."
  {::doc/added "1.15"
   ::doc/changes ["1.15" "Imported from queries and renamed."
                  "2.19" "With a share link, only the participants on the pages granted by the link are returned."]
   ::sm/params schema:get-profiles-for-file-comments
   ::rpc/prepare prepare-file-comment}
  [cfg {:keys [::rpc/profile-id file-id] :as params}]
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 (let [permissions (:permissions (prepare/get-context params))]
                   (get-file-comments-users conn file-id profile-id (share-link-pages permissions))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; MUTATION COMMANDS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(declare ^:private create-comment-thread)

;; --- COMMAND: Create Comment Thread

(def ^:private
  schema:create-comment-thread
  [:map {:title "create-comment-thread"}
   [:file-id ::sm/uuid]
   [:position ::gpt/point]
   [:content [:string {:max comment-max-length}]]
   [:page-id ::sm/uuid]
   [:frame-id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]
   [:mentions {:optional true} [::sm/set ::sm/uuid]]])

(defn- update-thread-seqn
  [conn file-id seqn]
  (db/update! conn :file
              {:comment-thread-seqn seqn}
              {:id file-id}
              {::db/return-keys false}))

(defn add-owner
  [thread-or-comment profile]
  (-> thread-or-comment
      (assoc :owner-fullname (:fullname profile))
      (assoc :owner-email (:email profile))
      (assoc :owner-photo-id (:photo-id profile))))

(sv/defmethod ::create-comment-thread
  {::doc/added "1.15"
   ::webhooks/event? true
   ::rtry/enabled true
   ::rtry/when rtry/conflict-exception?
   ::sm/params schema:create-comment-thread
   ::rpc/prepare prepare-create-comment-thread}
  [cfg {:keys [::rpc/profile-id file-id page-id] :as params}]
  (let [{:keys [team-id project-id] :as file} (get-file cfg file-id page-id)]
    (-> cfg
        (assoc ::quotes/profile-id profile-id)
        (assoc ::quotes/team-id team-id)
        (assoc ::quotes/project-id project-id)
        (assoc ::quotes/file-id file-id)
        (quotes/check! {::quotes/id ::quotes/comment-threads-per-file}
                       {::quotes/id ::quotes/comments-per-file}))

    (let [params (assoc params ::file file)
          thread (db/tx-run! cfg create-comment-thread params)]

      (vary-meta thread assoc ::audit/props (assoc thread :team-id team-id)))))

(defn- create-comment-thread
  [{:keys [::db/conn] :as cfg}
   {:keys [::rpc/profile-id ::rpc/request-at ::file position content mentions frame-id] :as params}]

  (let [;; NOTE: we take the next seq number from a separate query
        ;; because we need to lock the file for avoid race conditions

        ;; FIXME: this method touches and locks the file table,which
        ;; is already heavy-update tablel; we need to think on move
        ;; the sequence state management to a different table or
        ;; different storage (example: redis) for alivate the update
        ;; pression on the file table

        profile   (profile/get-profile conn profile-id)
        seqn      (get-next-seqn conn (:id file))

        file-id   (get file :id)
        thread-id (uuid/next)

        thread    (-> (db/insert! conn :comment-thread
                                  {:id thread-id
                                   :file-id file-id
                                   :page-name (:page-name file)
                                   :page-id (:page-id file)
                                   :owner-id profile-id
                                   :participants (db/tjson #{profile-id})
                                   :created-at request-at
                                   :modified-at request-at
                                   :seqn seqn
                                   :frame-id frame-id
                                   :position (db/pgpoint position)
                                   :mentions (db/encode-pgarray mentions conn "uuid")})
                      (decode-row))
        comment   (-> (db/insert! conn :comment
                                  {:id (uuid/next)
                                   :thread-id thread-id
                                   :owner-id profile-id
                                   :created-at request-at
                                   :modified-at request-at
                                   :mentions (db/encode-pgarray mentions conn "uuid")
                                   :content content})
                      (decode-row))]

    ;; Make the current thread as read.
    (upsert-comment-thread-status! conn profile-id thread-id request-at)

    ;; Optimistic update of current seq number on file.
    (update-thread-seqn conn file-id seqn)

    ;; Send mentions emails
    (send-comment-emails! cfg profile comment thread file)

    (-> thread
        (add-owner profile)
        (assoc :comment-id (:id comment)))))

;; --- COMMAND: Update Comment Thread Status

(def ^:private
  schema:update-comment-thread-status
  [:map {:title "update-comment-thread-status"}
   [:id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]])

(sv/defmethod ::update-comment-thread-status
  {::doc/added "1.15"
   ::sm/params schema:update-comment-thread-status
   ::rpc/prepare prepare-thread-comment-by-id
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id id] :as params}]
  (require-found (prepare/get-context params))
  (require-prepared-location params (require-found (get-comment-thread conn id ::sql/for-update true)))
  (upsert-comment-thread-status! conn profile-id id))

;; --- COMMAND: Update Comment Thread

(def ^:private
  schema:update-comment-thread
  [:map {:title "update-comment-thread"}
   [:id ::sm/uuid]
   [:is-resolved :boolean]
   [:share-id {:optional true} [:maybe ::sm/uuid]]])

(sv/defmethod ::update-comment-thread
  {::doc/added "1.15"
   ::sm/params schema:update-comment-thread
   ::rpc/prepare prepare-thread-comment-by-id
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [id is-resolved] :as params}]
  (require-found (prepare/get-context params))
  (require-prepared-location params (require-found (get-comment-thread conn id ::sql/for-update true)))
  (db/update! conn :comment-thread
              {:is-resolved is-resolved}
              {:id id})
  nil)

;; --- COMMAND: Add Comment

(def ^:private
  schema:create-comment
  [:map {:title "create-comment"}
   [:thread-id ::sm/uuid]
   [:content [:string {:max comment-max-length}]]
   [:share-id {:optional true} [:maybe ::sm/uuid]]
   [:mentions {:optional true} [::sm/set ::sm/uuid]]])

(sv/defmethod ::create-comment
  {::doc/added "1.15"
   ::webhooks/event? true
   ::sm/params schema:create-comment
   ::rpc/prepare prepare-thread-comment-by-thread-id
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id ::rpc/request-at thread-id content mentions] :as params}]
  (require-found (prepare/get-context params))
  (let [{:keys [file-id page-id] :as thread}
        (require-prepared-location params (require-found (get-comment-thread conn thread-id ::sql/for-update true)))]
    (let [{:keys [team-id project-id] :as file}
          (get-file cfg file-id page-id)]

      (quotes/check! cfg {::quotes/id ::quotes/comments-per-file
                          ::quotes/profile-id profile-id
                          ::quotes/team-id team-id
                          ::quotes/project-id project-id
                          ::quotes/file-id file-id})

      (let [profile  (profile/get-profile conn profile-id)
            mentions (into #{} mentions)
            params   {:id (uuid/next)
                      :created-at request-at
                      :modified-at request-at
                      :thread-id thread-id
                      :owner-id profile-id
                      :content content
                      :mentions (db/encode-pgarray mentions conn "uuid")}

            comment (-> (db/insert! conn :comment params)
                        (decode-row)
                        (assoc :file-id file-id)
                        (add-owner profile))]

        ;; Update thread modified-at attribute and assoc the current
        ;; profile to the participant set.
        (let [mentions     (into (:mentions thread) mentions)
              participants (-> (:participants thread #{})
                               (conj profile-id))
              params       {:modified-at request-at
                            :participants (db/tjson participants)
                            :mentions (db/encode-pgarray mentions conn "uuid")}

              ;; Update the page-name cached attribute on comment thread table.
              params       (cond-> params
                             (not= (:page-name file) (:page-name thread))
                             (assoc :page-name (:page-name file)))]

          (db/update! conn :comment-thread params
                      {:id thread-id}
                      {::db/return-keys false}))

        ;; Update the current profile status in relation to the current thread
        (upsert-comment-thread-status! conn profile-id thread-id)

        (send-comment-emails! cfg profile comment thread file)

        (vary-meta comment assoc ::audit/props (assoc comment :team-id team-id))))))

;; --- COMMAND: Update Comment

(def ^:private
  schema:update-comment
  [:map {:title "update-comment"}
   [:id ::sm/uuid]
   [:content [:string {:max comment-max-length}]]
   [:share-id {:optional true} [:maybe ::sm/uuid]]
   [:mentions {:optional true} [::sm/set ::sm/uuid]]])

;; TODO: Check if there are new mentions, if there are send the new emails.

(sv/defmethod ::update-comment
  {::doc/added "1.15"
   ::sm/params schema:update-comment
   ::rpc/prepare prepare-comment
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id ::rpc/request-at id content mentions] :as params}]
  (require-found (prepare/get-context params))
  (let [{:keys [thread-id owner-id] :as comment}
        (require-found (get-comment conn id ::sql/for-update true))

        {:keys [file-id page-id] :as thread}
        (require-prepared-location params (require-found (get-comment-thread conn thread-id ::sql/for-update true)))]

    ;; Don't allow edit comments to not owners
    (when-not (= owner-id profile-id)
      (ex/raise :type :validation
                :code :not-allowed))

    (let [{:keys [page-name]} (get-file cfg file-id page-id)]
      (db/update! conn :comment
                  {:content content
                   :modified-at request-at
                   :mentions (db/encode-pgarray mentions conn "uuid")}
                  {:id id})

      (db/update! conn :comment-thread
                  {:modified-at request-at
                   :page-name page-name
                   :mentions
                   (-> (:mentions thread)
                       (into mentions)
                       (db/encode-pgarray conn "uuid"))}
                  {:id thread-id}
                  {::db/return-keys false})
      nil)))

;; --- COMMAND: Delete Comment Thread

(def ^:private
  schema:delete-comment-thread
  [:map {:title "delete-comment-thread"}
   [:id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]])

(sv/defmethod ::delete-comment-thread
  {::doc/added "1.15"
   ::sm/params schema:delete-comment-thread
   ::rpc/prepare prepare-thread-comment-by-id
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id id] :as params}]
  (require-found (prepare/get-context params))
  (let [{:keys [owner-id] :as thread}
        (require-prepared-location params (require-found (get-comment-thread conn id ::sql/for-update true)))]
    (when-not (= owner-id profile-id)
      (ex/raise :type :validation
                :code :not-allowed))

    (db/delete! conn :comment-thread {:id id}
                {::db/return-keys false})
    nil))

;; --- COMMAND: Delete comment

(def ^:private
  schema:delete-comment
  [:map {:title "delete-comment"}
   [:id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]])

(sv/defmethod ::delete-comment
  {::doc/added "1.15"
   ::sm/params schema:delete-comment
   ::rpc/prepare prepare-comment
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id id] :as params}]
  (require-found (prepare/get-context params))
  (let [{:keys [owner-id thread-id] :as comment}
        (require-found (get-comment conn id ::sql/for-update true))]
    (require-prepared-location params (require-found (get-comment-thread conn thread-id ::sql/for-update true)))
    (when-not (= owner-id profile-id)
      (ex/raise :type :validation
                :code :not-allowed))

    (db/delete! conn :comment {:id id}
                {::db/return-keys false})
    nil))

;; --- COMMAND: Update comment thread position

(def ^:private
  schema:update-comment-thread-position
  [:map {:title "update-comment-thread-position"}
   [:id ::sm/uuid]
   [:position ::gpt/point]
   [:frame-id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]])

(sv/defmethod ::update-comment-thread-position
  {::doc/added "1.15"
   ::sm/params schema:update-comment-thread-position
   ::rpc/prepare prepare-thread-comment-by-id
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/request-at id position frame-id] :as params}]
  (require-found (prepare/get-context params))
  (require-prepared-location params (require-found (get-comment-thread conn id ::sql/for-update true)))
  (db/update! conn :comment-thread
              {:modified-at request-at
               :position (db/pgpoint position)
               :frame-id frame-id}
              {:id id}
              {::db/return-keys false})
  nil)

;; --- COMMAND: Update comment frame

(def ^:private
  schema:update-comment-thread-frame
  [:map {:title "update-comment-thread-frame"}
   [:id ::sm/uuid]
   [:frame-id ::sm/uuid]
   [:share-id {:optional true} [:maybe ::sm/uuid]]])

(sv/defmethod ::update-comment-thread-frame
  {::doc/added "1.15"
   ::sm/params schema:update-comment-thread-frame
   ::rpc/prepare prepare-thread-comment-by-id
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/request-at id frame-id] :as params}]
  (require-found (prepare/get-context params))
  (require-prepared-location params (require-found (get-comment-thread conn id ::sql/for-update true)))
  (db/update! conn :comment-thread
              {:modified-at request-at
               :frame-id frame-id}
              {:id id}
              {::db/return-keys false})
  nil)

;; --- COMMAND: Mark all comment threads as read

;; The dashboard sends the thread ids in batches of this same size
;; (frontend/src/app/main/data/comments.cljs), so the batch has to fit in
;; this limit.
(def ^:private max-mark-all-threads 500)

(def ^:private
  schema:mark-all-threads-as-read
  [:map {:title "mark-all-threads-as-read"}
   [:threads [:vector {:max max-mark-all-threads} ::sm/uuid]]])

(def ^:private sql:comment-threads-files
  "SELECT ct.id, ct.file_id
     FROM comment_thread ct
    WHERE ct.id = ANY(?::uuid[])")

(def ^:private sql:upsert-comment-thread-status-batch
  "insert into comment_thread_status (thread_id, profile_id, modified_at)
   select t.id, ?::uuid, ?::timestamptz
     from unnest(?::uuid[]) as t(id)
       on conflict (thread_id, profile_id)
       do update set modified_at = excluded.modified_at;")

(defn- get-comment-threads-files
  [cfg thread-ids]
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 (db/exec! conn [sql:comment-threads-files
                                 (db/create-array conn "uuid" thread-ids)]))))

(defn- prepare-mark-all-threads
  "Preparation of mark-all-threads-as-read: resolves the file of every
  thread, checks comment access to every file once and returns one file
  reference per file. An empty list has no reference. A missing or
  unreachable thread raises the handler's :not-found error before any SSO
  lookup."
  [cfg {:keys [::rpc/profile-id threads] :as params}]
  (let [thread-ids (distinct threads)]
    (if (empty? thread-ids)
      {:params   params
       :context  nil
       :sso-refs []}
      (let [rows     (get-comment-threads-files cfg thread-ids)
            found    (into #{} (map :id) rows)
            file-ids (distinct (map :file-id rows))]
        (when-not (= (count thread-ids) (count found))
          (ex/raise :type :not-found
                    :code :object-not-found
                    :hint "not found"))
        (let [refs (mapv (fn [file-id]
                           (let [{:keys [team-id]}
                                 (perms/authorize cfg profile-id
                                                  {:resource [:file file-id]
                                                   :access :comment
                                                   :include-deleted? true})]
                             {:type :file :id file-id :team-id team-id}))
                         file-ids)]
          {:params   params
           :context  {:thread-ids thread-ids}
           :sso-refs refs})))))

(defn- check-comment-threads-exist
  "Raises the standard :not-found error when any of `thread-ids` does not
  exist."
  [conn thread-ids]
  (let [rows  (db/exec! conn [sql:comment-threads-files
                              (db/create-array conn "uuid" thread-ids)])
        found (into #{} (map :id) rows)]
    (when-not (= (count thread-ids) (count found))
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "not found"))))

(defn- upsert-comment-thread-status-batch
  [conn profile-id thread-ids]
  (db/exec! conn [sql:upsert-comment-thread-status-batch
                  profile-id
                  (ct/in-future "1s")
                  (db/create-array conn "uuid" thread-ids)]))

(sv/defmethod ::mark-all-threads-as-read
  "Marks the given comment threads as read for the current profile. The
  caller needs to have access to the file that owns every thread."
  {::doc/added "1.15"
   ::doc/changes [["2.19" "The caller needs access to the file that owns every thread and the number of threads is limited to 500"]]
   ::sm/params schema:mark-all-threads-as-read
   ::rpc/prepare prepare-mark-all-threads}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (let [thread-ids (:thread-ids (prepare/get-context params))]
    ;; Nothing to write: an empty list must not open a transaction nor run
    ;; the queries with an empty array.
    (when (seq thread-ids)
      (db/tx-run!
       cfg
       (fn [{:keys [::db/conn]}]
         (check-comment-threads-exist conn thread-ids)
         (upsert-comment-thread-status-batch conn profile-id thread-ids)
         nil)))))
