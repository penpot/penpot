;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.profile
  (:require
   [app.auth :as auth]
   [app.auth.passwords :as passwords]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.transit :as t]
   [app.common.types.plugins :as ctp]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as-alias sql]
   [app.email :as eml]
   [app.http.session :as session]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.main :as-alias main]
   [app.media :as media]
   [app.media.validation :as media.v]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as climit]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.setup :as-alias setup]
   [app.storage :as sto]
   [app.tokens :as tokens]
   [app.util.services :as sv]
   [cuerdas.core :as str]))

(declare check-profile-existence!)
(declare check-props-size)
(declare decode-row)
(declare filter-props)
(declare get-profile)
(declare strip-private-attrs)

(def schema:props-notifications
  "The email choices of a profile. `:email-tasks` is optional because a
  profile saved before the key existed does not have it, and the readers
  of the setting take a missing one as `:partial`."
  [:map {:title "props-notifications"}
   [:dashboard-comments [::sm/one-of #{:all :partial :none}]]
   [:email-comments [::sm/one-of #{:all :partial :none}]]
   [:email-invites [::sm/one-of #{:all :none}]]
   [:email-tasks {:optional true} [::sm/one-of #{:all :partial :none}]]])

(def schema:nudge
  [:map {:title "Nudge"}
   [:big {:optional true} ::sm/number]
   [:small {:optional true} ::sm/number]])

(def system-managed-props
  "Props keys managed by the system (not user-writable via RPC)."
  #{:subscription :plugins})

(def schema:props
  [:map {:title "ProfileProps" :closed true}
   [:plugins {:optional true} ctp/schema:plugin-registry]
   [:renderer {:optional true} [::sm/one-of #{:svg :wasm}]]
   [:mcp-enabled {:optional true} ::sm/boolean]
   [:newsletter-updates {:optional true} ::sm/boolean]
   [:newsletter-news {:optional true} ::sm/boolean]
   [:onboarding-team-id {:optional true} ::sm/uuid]
   [:onboarding-viewed {:optional true} ::sm/boolean]
   [:onboarding-questions {:optional true} [:map-of :keyword :string]]
   [:onboarding-questions-answered {:optional true} ::sm/boolean]
   [:nitrate-onboarding-viewed {:optional true} ::sm/boolean]
   [:promotional-banner-collapsed {:optional true} ::sm/boolean]
   [:v2-info-shown {:optional true} ::sm/boolean]
   [:release-notes-viewed {:optional true}
    [::sm/text {:max 100}]]
   [:notifications {:optional true} schema:props-notifications]
   [:workspace-visited {:optional true} ::sm/boolean]
   [:custom-shortcuts {:optional true}
    [:map-of {:gen/max 10} :keyword [:map-of :keyword :string]]]
   [:nudge {:optional true} schema:nudge]])

(def schema:props-writeable
  "Props schema for user-writable fields (excludes system-managed keys)."
  (reduce sm/dissoc-key schema:props system-managed-props))

(def schema:profile
  [:map {:title "Profile"}
   [:id ::sm/uuid]
   [:fullname [::sm/word-string {:max 250}]]
   [:email ::sm/email]
   [:theme {:optional true} :string]
   [:is-admin {:optional true} ::sm/boolean]
   [:is-active {:optional true} ::sm/boolean]
   [:is-blocked {:optional true} ::sm/boolean]
   [:is-demo {:optional true} ::sm/boolean]
   [:is-muted {:optional true} ::sm/boolean]
   [:created-at {:optional true} ::ct/inst]
   [:modified-at {:optional true} ::ct/inst]
   [:default-project-id {:optional true} ::sm/uuid]
   [:default-team-id {:optional true} ::sm/uuid]
   [:props {:optional true} schema:props]])

(defn clean-email
  "Clean and normalizes email address string"
  [email]
  (let [email (str/lower email)
        email (if (str/starts-with? email "mailto:")
                (subs email 7)
                email)
        email (if (or (str/starts-with? email "<")
                      (str/ends-with? email ">"))
                (str/trim email "<>")
                email)]
    email))

(defn- with-nitrate-licence
  [profile cfg]
  (if (contains? cf/flags :admin-console)
    (nitrate/add-nitrate-licence-to-profile cfg profile)
    profile))

;; --- QUERY: Get profile (own)



(sv/defmethod ::get-profile
  {::rpc/auth false
   ::doc/added "1.18"
   ::sm/params [:map]
   ::sm/result schema:profile}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id]}]
  ;; We need to return the anonymous profile object in two cases, when
  ;; no profile-id is in session, and when db call raises not found. In all other
  ;; cases we need to reraise the exception.
  (try
    (let [profile (-> (get-profile pool profile-id)
                      (strip-private-attrs)
                      (update :props filter-props))]
      (with-nitrate-licence profile cfg))

    (catch Throwable cause
      (if (= :not-found (-> cause ex-data :type))
        (with-nitrate-licence {:id uuid/zero :fullname "Anonymous User"} cfg)
        (throw cause)))))

(defn get-profile
  "Get profile by id. Throws not-found exception if no profile found."
  [conn id & {:as opts}]
  (-> (db/get-by-id conn :profile id opts)
      (decode-row)))

;; --- MUTATION: Update Profile (own)

(def ^:private
  schema:update-profile
  [:map {:title "update-profile"}
   [:fullname [::sm/word-string {:max 250}]]
   [:lang {:optional true} [:string {:max 8}]]
   [:theme {:optional true} [:string {:max 250}]]])

(sv/defmethod ::update-profile
  {::doc/added "1.0"
   ::sm/params schema:update-profile
   ::sm/result schema:profile
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id fullname lang theme] :as params}]
  ;; NOTE: we need to retrieve the profile independently if we use
  ;; it or not for explicit locking and avoid concurrent updates of
  ;; the same row/object.
  (let [profile (get-profile conn profile-id ::db/for-update true)
        fullname (d/normalize-string fullname)
        lang     (if (contains? params :lang)
                   (d/normalize-string lang)
                   (:lang profile))
        theme    (if (contains? params :theme)
                   (d/normalize-string theme)
                   (:theme profile))
        ;; Update the profile map with direct params
        profile (-> profile
                    (assoc :fullname fullname)
                    (assoc :lang lang)
                    (assoc :theme theme))]

    (db/update! conn :profile
                {:fullname fullname
                 :lang lang
                 :theme theme}
                {:id profile-id}
                {::db/return-keys false})

    (-> profile
        (strip-private-attrs)
        (d/without-nils)
        (with-nitrate-licence cfg)
        (rph/with-meta {::audit/props (audit/profile->props profile)}))))


;; --- MUTATION: Update Password

(declare validate-password!)
(declare update-profile-password!)

(def ^:private
  schema:update-profile-password
  [:map {:title "update-profile-password"}
   [:password [::sm/word-string {:max 500}]]
   ;; Social registered users don't have old-password
   [:old-password {:optional true} [:maybe [::sm/word-string {:max 500}]]]])

(sv/defmethod ::update-profile-password
  {::doc/added "1.0"
   ::sm/params schema:update-profile-password
   ::climit/id :auth/global
   ::db/transaction true}
  [cfg {:keys [::rpc/profile-id password] :as params}]
  (let [profile (validate-password! cfg (assoc params :profile-id profile-id))]

    (when (= (:email profile) (str/lower (:password params)))
      (ex/raise :type :validation
                :code :email-as-password
                :hint "you can't use your email as password"))

    ;; Validate password strength against common password dictionary
    (passwords/validate-password (:password params))

    (update-profile-password! cfg (assoc profile :password password))

    (eml/send-template cfg {::eml/reuse-conn true
                            ::eml/template "password-changed"
                            :public-uri (cf/get :public-uri)
                            :to (:email profile)
                            :name (:fullname profile)})

    (->> (rph/get-request params)
         (session/get-session)
         (session/invalidate-others cfg))

    nil))

(defn- validate-password!
  [{:keys [::db/conn] :as cfg} {:keys [profile-id old-password] :as params}]
  (let [profile (db/get-by-id conn :profile profile-id ::sql/for-update true)]
    (when (and (not= (:password profile) "!")
               (not (:valid (auth/verify-password old-password (:password profile)))))
      (ex/raise :type :validation
                :code :old-password-not-match))
    profile))

(defn update-profile-password!
  [{:keys [::db/conn] :as cfg} {:keys [id password] :as profile}]
  (when-not (db/read-only? conn)
    (db/update! conn :profile
                {:password (auth/derive-password password)}
                {:id id})
    nil))


;; --- MUTATION: Update notifications

(def ^:private
  schema:update-profile-notifications
  [:map {:title "update-profile-notifications"}
   [:dashboard-comments [::sm/one-of #{:all :partial :none}]]
   [:email-comments [::sm/one-of #{:all :partial :none}]]
   [:email-invites [::sm/one-of #{:all :none}]]
   [:email-tasks {:optional true} [::sm/one-of #{:all :partial :none}]]])

(declare update-notifications!)

(sv/defmethod ::update-profile-notifications
  {::doc/added "2.4.0"
   ::sm/params schema:update-profile-notifications
   ::climit/id :auth/global}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (db/tx-run! cfg update-notifications! (assoc params :profile-id profile-id)))

(defn- update-notifications!
  [{:keys [::db/conn] :as cfg} {:keys [profile-id dashboard-comments email-comments email-invites email-tasks]}]
  (let [profile
        (get-profile conn profile-id ::db/for-update true)

        ;; A client that predates `:email-tasks` does not send it: the
        ;; stored choice stays as the user left it.
        notifications
        (merge (get-in profile [:props :notifications])
               {:dashboard-comments dashboard-comments
                :email-comments email-comments
                :email-invites email-invites}
               (when (some? email-tasks)
                 {:email-tasks email-tasks}))

        props
        (-> (get profile :props)
            (assoc :notifications notifications)
            (check-props-size))]

    (db/update! conn :profile
                {:props (db/tjson props)}
                {:id profile-id}
                {::db/return-keys false})
    nil))

;; --- MUTATION: Update Photo

(declare upload-photo)
(declare update-profile-photo)

(def ^:private
  schema:update-profile-photo
  [:map {:title "update-profile-photo"}
   [:file media.v/schema:upload]])

(sv/defmethod ::update-profile-photo
  {:doc/added "1.1"
   ::climit/id [[:process-image/by-profile ::rpc/profile-id]
                [:process-image/global]]
   ::sm/params schema:update-profile-photo
   ::rpc/multipart-only-params [:file]
   ::sm/result :nil}
  [cfg {:keys [::rpc/profile-id file] :as params}]
  ;; Validate incoming mime type
  (media.v/check-upload-path file)
  (media.v/check-media-type file #{"image/jpeg" "image/png" "image/webp"})
  (media.v/check-media-size file)
  (update-profile-photo cfg (assoc params :profile-id profile-id)))

(defn update-profile-photo
  [{:keys [::db/pool ::sto/storage] :as cfg} {:keys [profile-id file] :as params}]

  (let [photo   (upload-photo cfg params)
        profile (db/get-by-id pool :profile profile-id ::sql/for-update true)]

    ;; Schedule deletion of old photo
    (when-let [id (:photo-id profile)]
      (sto/touch-object! storage id))

    ;; Save new photo
    (db/update! pool :profile
                {:photo-id (:id photo)}
                {:id profile-id})

    (-> (rph/wrap)
        (rph/with-meta {::audit/replace-props
                        {:file-name (:filename file)
                         :file-size (:size file)
                         :file-path (str (:path file))
                         :file-mtype (:mtype file)}}))))

(defn- generate-thumbnail
  [cfg input]
  (let [input   (media/run cfg {:cmd :info :input input})
        thumb   (media/run cfg {:cmd :profile-thumbnail
                                :format :jpeg
                                :quality 85
                                :width 256
                                :height 256
                                :input input})
        hash    (sto/calculate-hash (:data thumb))
        content (-> (sto/content (:data thumb) (:size thumb))
                    (sto/wrap-with-hash hash))]
    {::sto/content content
     ::sto/deduplicate? true
     :bucket "profile"
     :content-type (:mtype thumb)}))

(defn upload-photo
  "Generate the thumbnail of a photo and store it.

  The caller declares the `process-image` limits: this helper runs inside
  them, so a command that calls it has to take them."
  [{:keys [::sto/storage] :as cfg} {:keys [file]}]
  (sto/put-object! storage (generate-thumbnail cfg file)))

;; --- MUTATION: Delete Photo

(sv/defmethod ::delete-profile-photo
  {::doc/added "2.17"
   ::sm/params [:map]
   ::sm/result :nil
   ::db/transaction true}
  [{:keys [::db/conn ::sto/storage]} {:keys [::rpc/profile-id]}]
  (let [profile (get-profile conn profile-id ::db/for-update true)]
    (when-let [id (:photo-id profile)]
      (sto/touch-object! storage id))

    (db/update! conn :profile
                {:photo-id nil}
                {:id profile-id}
                {::db/return-keys false})

    nil))

;; --- MUTATION: Request Email Change

(declare ^:private request-email-change!)
(declare ^:private change-email-immediately!)

(def ^:private
  schema:request-email-change
  [:map {:title "request-email-change"}
   [:email ::sm/email]])

(sv/defmethod ::request-email-change
  {::doc/added "1.0"
   ::sm/params schema:request-email-change}
  [cfg {:keys [::rpc/profile-id email] :as params}]
  (db/tx-run! cfg
              (fn [cfg]
                (let [profile (db/get-by-id cfg :profile profile-id)
                      params  (assoc params
                                     :profile profile
                                     :email (clean-email email))]
                  (if (contains? cf/flags :smtp)
                    (request-email-change! cfg params)
                    (change-email-immediately! cfg params))))))

(defn- change-email-immediately!
  [{:keys [::db/conn]} {:keys [profile email] :as params}]
  (when (not= email (:email profile))
    (check-profile-existence! conn params))

  (db/update! conn :profile
              {:email email}
              {:id (:id profile)})

  {:changed true})

(defn- request-email-change!
  [{:keys [::db/conn] :as cfg} {:keys [profile email] :as params}]
  (let [token   (tokens/generate cfg
                                 {:iss :change-email
                                  :exp (ct/in-future "15m")
                                  :profile-id (:id profile)
                                  :email email})
        ptoken  (tokens/generate cfg
                                 {:iss :profile-identity
                                  :profile-id (:id profile)
                                  :exp (ct/in-future {:days 30})})]

    (when (not= email (:email profile))
      (check-profile-existence! conn params))

    (when-not (eml/allow-send-emails? conn profile)
      (ex/raise :type :validation
                :code :profile-is-muted
                :hint "looks like the profile has reported repeatedly as spam or has permanent bounces."))

    (when (eml/has-bounce-reports? conn email)
      (ex/raise :type :restriction
                :code :email-has-permanent-bounces
                :email email
                :hint "looks like the email has bounce reports"))

    (when (eml/has-complaint-reports? conn email)
      (ex/raise :type :restriction
                :code :email-has-complaints
                :email email
                :hint "looks like the email has spam complaint reports"))

    (when (eml/has-bounce-reports? conn (:email profile))
      (ex/raise :type :restriction
                :code :email-has-permanent-bounces
                :email (:email profile)
                :hint "looks like the email has bounce reports"))

    (when (eml/has-complaint-reports? conn (:email profile))
      (ex/raise :type :restriction
                :code :email-has-complaints
                :email (:email profile)
                :hint "looks like the email has spam complaint reports"))

    (eml/send-template cfg {::eml/reuse-conn true
                            ::eml/template "change-email"
                            :public-uri (cf/get :public-uri)
                            :to (:email profile)
                            :name (:fullname profile)
                            :pending-email email
                            :token token
                            :extra-data ptoken})
    nil))

;; --- MUTATION: Update Profile Props

(def ^:private
  schema:update-profile-props
  [:map {:title "update-profile-props"}
   [:props schema:props-writeable]])

(def default-props-max-size
  "Default total serialized size limit (in bytes) for profile props.
  Overridable with the :profile-props-max-size config entry."
  (* 1024 1024 2)) ;; 2 MiB

(defn- props-size
  "Returns the serialized size in UTF-8 bytes of the props map."
  [props]
  (if props
    (alength ^bytes (t/encode props {:type :json-verbose}))
    0))

(defn check-props-size
  "Raises :props-too-large when props exceed the total size limit.
  Returns props unchanged so it can be threaded into the write.

  Used by the user-facing props writers; system writers (OIDC login,
  management subscription) write fixed-key props and skip it."
  [props]
  (let [limit (cf/get :profile-props-max-size default-props-max-size)
        size  (props-size props)]
    (when (> size limit)
      (ex/raise :type :validation
                :code :props-too-large
                :hint "profile props exceed maximum size"))
    props))

(defn update-profile-props
  [{:keys [::db/conn] :as cfg} profile-id props]
  (let [profile (get-profile conn profile-id ::db/for-update true)
        props   (->> (apply dissoc props system-managed-props)
                     (reduce-kv (fn [props k v]
                                  ;; We don't accept namespaced keys
                                  (if (simple-ident? k)
                                    (if (nil? v)
                                      (dissoc props k)
                                      (assoc props k v))
                                    props))
                                (:props profile))
                     (check-props-size))]

    (db/update! conn :profile
                {:props (db/tjson props)}
                {:id profile-id}
                {::db/return-keys false})

    (filter-props props)))

(sv/defmethod ::update-profile-props
  {::doc/added "1.0"
   ::sm/params schema:update-profile-props
   ::db/transaction true}
  [cfg {:keys [::rpc/profile-id props]}]
  (update-profile-props cfg profile-id props))

;; --- MUTATION: Delete Profile

(declare ^:private get-owned-teams)

(sv/defmethod ::delete-profile
  {::doc/added "1.0"
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id] :as params}]
  (let [profile    (db/get* conn :profile {:id profile-id} {::db/remove-deleted false})
        teams      (get-owned-teams conn profile-id)
        deleted-at (ct/now)]

    ;; If we found owned teams with participants, we don't allow
    ;; delete profile until the user properly transfer ownership or
    ;; explicitly removes all participants from the team
    (when (some pos? (map :participants teams))
      (ex/raise :type :validation
                :code :owner-teams-with-people
                :hint "The user need to transfer ownership of owned teams."
                :context {:teams (mapv :id teams)}))

    ;; Mark profile deleted immediatelly
    (db/update! conn :profile
                {:deleted-at deleted-at}
                {:id profile-id})

    ;; Delete owned organizations on the fly (no grace period).
    ;; Nitrate iterates the user's owned organizations and, per organization, calls
    ;; Penpot back through two paths: ::notify-user-organizations-deletion
    ;; (during delete-owned-organizations) and ::notify-organization-deletion.
    ;; Both preserve organization teams unchanged and only prefix or delete
    ;; imported "Personal Projects" teams according to whether they still have files.
    ;; Let Nitrate clean up the data associated with the deleted Penpot user:
    ;; owned organizations, remaining memberships, and subscription cancellation.
    (when (contains? cf/flags :admin-console)
      (nitrate/call cfg :cleanup-deleted-penpot-user
                    {:profile-id profile-id}))

    ;; Schedule cascade deletion to a worker
    (jobs/submit cfg
                 {::jobs/name :delete-object
                  ::jobs/params {:object :profile
                                 :deleted-at deleted-at
                                 :id profile-id}})

    ;; Invalidate all sessions for this profile to ensure immediate
    ;; access revocation across all devices
    (session/invalidate-all cfg profile-id)

    (-> (rph/wrap nil)
        (rph/with-meta {::audit/props {:id (:id profile)
                                       :email (:email profile)
                                       :fullname (:fullname profile)
                                       :created-at (:created-at profile)
                                       :modified-at (:modified-at profile)
                                       :deleted-at deleted-at}})
        (rph/with-transform (session/delete-fn cfg)))))

(def sql:get-subscription-editors
  "SELECT DISTINCT
          p.id,
          p.fullname AS name,
          p.email AS email
     FROM team_profile_rel AS tpr1
     JOIN team as t
       ON tpr1.team_id = t.id
     JOIN team_profile_rel AS tpr2
       ON (tpr1.team_id = tpr2.team_id)
     JOIN profile AS p
       ON (tpr2.profile_id = p.id)
    WHERE tpr1.profile_id = ?
      AND tpr1.is_owner IS true
      AND tpr2.can_edit IS true
      AND t.deleted_at IS NULL")

(sv/defmethod ::get-subscription-usage
  {::doc/added "2.9"}
  [cfg {:keys [::rpc/profile-id]}]
  (let [editors (db/exec! cfg [sql:get-subscription-editors profile-id])]
    {:editors editors}))

;; --- QUERY: Owned Organizations Summary (for delete-account modal)

(def ^:private schema:owned-organization-summary
  [:map
   [:id ::sm/uuid]
   [:name ::sm/text]
   [:slug ::sm/text]
   [:team-count ::sm/int]
   [:member-count ::sm/int]
   [:avatar-bg-url {:optional true} [:maybe ::sm/uri]]
   [:logo-id {:optional true} [:maybe ::sm/uuid]]
   [:custom-photo {:optional true} [:maybe ::sm/text]]])

(def ^:private schema:get-owned-organizations-summary-result
  [:vector schema:owned-organization-summary])

(sv/defmethod ::get-owned-organizations-summary
  "List organizations owned by the current profile with team and member counts.
   Used by the delete-account modal to warn the user about cascading deletion."
  {::doc/added "2.18"
   ::sm/result schema:get-owned-organizations-summary-result}
  [cfg {:keys [::rpc/profile-id]}]
  (if (contains? cf/flags :admin-console)
    (or (nitrate/call cfg :get-owned-organizations-summary {:profile-id profile-id}) [])
    []))

;; --- HELPERS

;; Owned teams with their participant count. The predicate over
;; `t.deleted_at` is injected: the read path asks for live teams, and the
;; restore path asks for the ones the delete cascade stamped with the
;; profile's own instant. Both predicates are constants of this namespace,
;; never operator input.
(def sql:owned-teams
  "WITH owner_teams AS (
      SELECT tpr.team_id AS id
        FROM team_profile_rel AS tpr
        JOIN team AS t ON (t.id = tpr.team_id)
       WHERE tpr.is_owner IS TRUE
         AND tpr.profile_id = ?
         AND %s
   )
   SELECT tpr.team_id AS id,
          count(tpr.profile_id) - 1 AS participants
     FROM team_profile_rel AS tpr
    WHERE tpr.team_id IN (SELECT id from owner_teams)
    GROUP BY 1")

(defn get-owned-teams
  "Teams the profile owns. `:deleted-at` returns the ones soft-deleted at
  that exact instant: the delete cascade stamps the children with the
  parent's date, so the restore path uses it to bring back only what the
  cascade took. Without it the answer holds live teams only."
  [conn profile-id & {:keys [deleted-at]}]
  (if (some? deleted-at)
    (db/exec! conn [(format sql:owned-teams "t.deleted_at = ?::timestamptz")
                    profile-id deleted-at])
    (db/exec! conn [(format sql:owned-teams "t.deleted_at IS NULL")
                    profile-id])))

(def ^:private sql:profile-existence
  "select exists (select * from profile
                   where email = ?
                     and deleted_at is null) as val")

(defn- check-profile-existence!
  [conn {:keys [email] :as params}]
  (let [result (db/exec-one! conn [sql:profile-existence email])]
    (when (:val result)
      (ex/raise :type :validation
                :code :email-already-exists))
    params))

(def ^:private sql:profile-by-email
  "select p.* from profile as p
    where p.email = ?
      and (p.deleted_at is null or
           p.deleted_at > now())")

(defn get-profile-by-email
  "Returns a profile looked up by email or `nil` if not match found."
  [conn email]
  (->> (db/exec! conn [sql:profile-by-email (clean-email email)])
       (map decode-row)
       (first)))

(defn strip-private-attrs
  "Only selects a publicly visible profile attrs."
  [row]
  (dissoc row :password :deleted-at))

(defn filter-props
  "Removes all namespace qualified props from `props` attr."
  [props]
  (into {} (filter (fn [[k _]] (simple-ident? k))) props))

(defn- truncate-string
  "Cuts s to at most n chars without splitting a surrogate pair."
  [^String s n]
  (if (> (count s) n)
    (let [n (if (Character/isHighSurrogate (.charAt s (dec n))) (dec n) n)]
      (subs s 0 n))
    s))

(defn- clamp-plugin-entry
  [entry]
  (reduce-kv (fn [entry k n]
               (let [v (get entry k)]
                 (if (and (string? v) (> (count v) n))
                   (assoc entry k (truncate-string v n))
                   entry)))
             entry
             ctp/registry-entry-max-lengths))

(defn clamp-plugins-registry
  "Fits a plugin registry into the registry schema caps: keeps the
  first `ctp/max-plugins` plugins with data and truncates the bounded
  strings. Applied on read, so a stored registry over the caps cannot
  keep the profile over the props size limit."
  [{:keys [ids data] :as plugins}]
  (let [ids  (->> ids
                  (filter #(contains? data %))
                  (distinct)
                  (take ctp/max-plugins)
                  (vec))
        data (update-vals (select-keys data ids) clamp-plugin-entry)]
    (assoc plugins :ids ids :data data)))

(defn decode-row
  [{:keys [props] :as row}]
  (cond-> row
    (db/pgobject? props "jsonb")
    (assoc :props (-> (db/decode-transit-pgobject props)
                      (d/update-when :plugins #(cond-> % (map? %) (clamp-plugins-registry)))))))
