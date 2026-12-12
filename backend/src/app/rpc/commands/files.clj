;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.files
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.helpers :as cfh]
   [app.common.files.migrations :as fmg]
   [app.common.files.stats :as cfs]
   [app.common.files.tokens :as cfo]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.schema.desc-js-like :as-alias smdj]
   [app.common.time :as ct]
   [app.common.transit :as t]
   [app.common.types.components-list :as ctkl]
   [app.common.types.file :as ctf]
   [app.common.types.plugins :as ctpg]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uri :as uri]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as-alias sql]
   [app.features.deletion-deadline :as deadlines]
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as deletion-order]
   [app.features.fdata :as feat.fdata]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.library-purge :as libraries]
   [app.features.logical-deletion :as ldel]
   [app.http.sse :as sse]
   [app.jobs :as jobs]
   [app.loggers.audit :as-alias audit]
   [app.loggers.webhooks :as-alias webhooks]
   [app.msgbus :as mbus]
   [app.redis :as rds]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.projects :as projects]
   [app.rpc.commands.teams :as teams]
   [app.rpc.cond :as-alias cond]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.rpc.notifications :as ntf]
   [app.rpc.permissions :as perms]
   [app.util.events :as events]
   [app.util.pointer-map :as pmap]
   [app.util.services :as sv]
   [cuerdas.core :as str]
   [promesa.exec :as px]))

;; --- FEATURES

(defn resolve-public-uri
  [media-id]
  (when media-id
    (str (cf/get :public-uri) "/assets/by-id/" media-id)))

;; --- HELPERS

(def long-cache-duration
  (ct/duration {:days 7}))

(defn decode-row
  [{:keys [features] :as row}]
  (when row
    (cond-> row
      (db/pgarray? features) (assoc :features (db/decode-pgarray features #{})))))

(defn check-version!
  [file]
  (let [version (:version file)]
    (when (> version fmg/version)
      (ex/raise :type :restriction
                :code :file-version-not-supported
                :hint "file version is greated that the maximum"
                :file-version version
                :max-version fmg/version))
    file))


;; --- FILE DATA

;; --- FILE PERMISSIONS

(def has-edit-permissions?
  (perms/make-edition-predicate-fn bfc/get-file-permissions))

(def has-read-permissions?
  (perms/make-read-predicate-fn perms/get-file-read-permissions))

(def has-comment-permissions?
  (perms/make-comment-predicate-fn perms/get-file-read-permissions))

(def has-delete-permissions?
  (perms/make-deletion-predicate-fn bfc/get-file-permissions))

(def check-edition-permissions!
  (perms/make-check-fn has-edit-permissions?))

(def check-delete-permissions
  (perms/make-check-fn has-delete-permissions?))

(def check-read-permissions!
  (perms/make-check-fn has-read-permissions?))

;; A user has comment permissions if:
;; - For :membership type: they have read permissions OR explicit comment permissions
;; - For :share-link type: they must have explicit comment permissions (who-comment=all)
;;   This prevents share-link holders with who-comment=team from bypassing the restriction

(defn check-comment-permissions!
  [cfg profile-id file-id share-id]
  (let [perms    (perms/get-file-read-permissions cfg profile-id file-id share-id)
        allowed? (if (= :share-link (:type perms))
                   (has-comment-permissions? perms)
                   (or (has-read-permissions? perms)
                       (has-comment-permissions? perms)))]
    (when-not allowed?
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "not found"))
    perms))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; QUERY COMMANDS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; --- COMMAND QUERY: get-file (by id)

(def schema:file
  [:map {:title "File"}
   [:id ::sm/uuid]
   [:features ::cfeat/features]
   [:has-media-trimmed ::sm/boolean]
   [:comment-thread-seqn [::sm/int {:min 0}]]
   [:name [:string {:max 250}]]
   [:revn [::sm/int {:min 0}]]
   [:vern [::sm/int {:min 0}]]
   [:modified-at ::ct/inst]
   [:is-shared ::sm/boolean]
   [:project-id ::sm/uuid]
   [:created-at ::ct/inst]
   [:data {:optional true} ::sm/any]])

(def schema:permissions-mixin
  [:map {:title "PermissionsMixin"}
   [:permissions perms/schema:permissions]])

(def schema:file-with-permissions
  [:merge {:title "FileWithPermissions"}
   schema:file
   schema:permissions-mixin])

(def ^:private
  schema:get-file
  [:map {:title "get-file"}
   [:features {:optional true} ::cfeat/features]
   [:id ::sm/uuid]])

(defn get-minimal-file
  [cfg id & {:as opts}]
  (let [opts (assoc opts ::sql/columns [:id :modified-at :deleted-at :revn :vern])]
    (db/get cfg :file {:id id} opts)))

(defn- get-minimal-file-with-perms
  [cfg {:keys [:id ::rpc/profile-id]}]
  (let [mfile (get-minimal-file cfg id)
        perms (perms/get-file-read-permissions cfg profile-id id)]
    (assoc mfile :permissions perms)))

(defn get-file-etag
  [{:keys [::rpc/profile-id]} {:keys [modified-at revn vern deleted-at permissions]}]
  (str profile-id "/" revn "/" vern "/" (hash fmg/available-migrations) "/"
       (ct/format-inst modified-at :iso)
       "/"
       (uri/map->query-string permissions)
       "/"
       (some-> deleted-at (ct/format-inst :iso))))

(sv/defmethod ::get-file
  "Retrieve a file by its ID. Only authenticated users."
  {::doc/added "1.17"
   ::rpc/id-type :file
   ::cond/get-object #(get-minimal-file-with-perms %1 %2)
   ::cond/key-fn get-file-etag
   ::sm/params schema:get-file
   ::sm/result schema:file-with-permissions
   ::db/transaction true}
  [cfg {:keys [::rpc/profile-id id project-id] :as params}]
  ;; The COND middleware makes initial request for a file and
  ;; permissions when the incoming request comes with an
  ;; ETAG. When ETAG does not matches, the request is resolved
  ;; and this code is executed, in this case the permissions
  ;; will be already prefetched and we just reuse them instead
  ;; of making an additional database queries.
  (let [perms (or (:permissions (::cond/object params))
                  (perms/get-file-read-permissions cfg profile-id id))]
    (check-read-permissions! perms)

    (let [team (teams/get-team cfg
                               :profile-id profile-id
                               :project-id project-id
                               :file-id id)

          file (-> (bfc/get-file cfg id
                                 :project-id project-id)
                   (assoc :permissions perms)
                   (check-version!))]

      (-> (cfeat/get-team-enabled-features cf/flags team)
          (cfeat/check-client-features! (:features params))
          (cfeat/check-file-features! (:features file)))

      (as-> file file
        ;; This operation is needed for backward comapatibility with
        ;; frontends that does not support pointer-map resolution
        ;; mechanism; this just resolves the pointers on backend and
        ;; return a complete file
        (if (and (contains? (:features file) "fdata/pointer-map")
                 (not (contains? (:features params) "fdata/pointer-map")))
          (feat.fdata/realize-pointers cfg file)
          file)

        ;; `fdata/objects-map` is not negotiated: the feature is
        ;; consolidated and every client decodes `ObjectsMap` through its
        ;; transit handler. Converting it here rewrites the page map, and
        ;; doing that on a page that is still a pointer produces a fresh
        ;; fragment id with no row behind it (a read never persists), so
        ;; the client would get a 404 for every page.

        ;; The storage pointer is internal bookkeeping: it never leaves the
        ;; backend in a response.
        (bfc/file->response file)))))

;; --- COMMAND QUERY: get-file-fragment (by id)

(def schema:file-fragment
  [:map {:title "FileFragment"}
   [:id ::sm/uuid]
   [:file-id ::sm/uuid]
   [:created-at ::ct/inst]
   [:data ::sm/any]])

(def schema:get-file-fragment
  [:map {:title "get-file-fragment"}
   [:file-id ::sm/uuid]
   [:fragment-id ::sm/uuid]
   [:share-id {:optional true} ::sm/uuid]])

(defn- get-file-fragment
  "Read one fragment of a file for the client that holds its pointer.
  The direct RPC serves only unmarked rows. A scoped read can include a
  marked fragment only after verifying that it belongs to the current
  data of a deleted dependency."
  [cfg file-id fragment-id & {:keys [include-deleted?]}]
  ;; Resolve through the file data backend: a fragment can live on cold
  ;; storage, and reading its row directly would hand `nil` to `blob/decode`.
  ;; Only the public fields leave the backend: the row also carries the
  ;; internal storage pointer and the backend metadata.
  (when-let [row (db/get cfg :file-data {:file-id file-id
                                         :id fragment-id
                                         :type "fragment"}
                         {::db/remove-deleted (not include-deleted?)})]
    (let [fragment (->> row
                        (feat.fdata/resolve-file-data cfg)
                        (feat.fdata/decode-file-data cfg))]
      (select-keys fragment (sm/keys schema:file-fragment)))))

(defn- check-fragment-scope
  "Checks that the fragment is reachable from the pages authorized by
  the share-link. Raises a :not-found exception if the fragment is not reachable.
  Only the fragments of the link's pages are authorized: root-level pointers
  (such as the file's components) never pass."
  [cfg file-id fragment-id pages]
  (let [fdata (-> (bfc/get-file cfg file-id :read-only? true)
                  (get :data)
                  (select-keys [:pages-index])
                  (update :pages-index select-keys pages))]
    (when-not (contains? (feat.fdata/get-used-pointer-ids fdata) fragment-id)
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "object not found"))))

(sv/defmethod ::get-file-fragment
  "Retrieve a file fragment by its ID. Only authenticated users."
  {::doc/added "1.17"
   ::rpc/auth false
   ::sm/params schema:get-file-fragment
   ::sm/result schema:file-fragment}
  [cfg {:keys [::rpc/profile-id file-id fragment-id share-id]}]
  (db/run! cfg (fn [cfg]
                 (let [perms (perms/get-file-read-permissions cfg profile-id file-id share-id)]
                   (check-read-permissions! perms)
                   (when (= :share-link (:type perms))
                     (check-fragment-scope cfg file-id fragment-id (:pages perms)))
                   (-> (get-file-fragment cfg file-id fragment-id)
                       (rph/with-http-cache long-cache-duration))))))

;; --- COMMAND QUERY: get-project-files

(def ^:private sql:project-files
  "select f.id,
          f.project_id,
          f.created_at,
          f.modified_at,
          f.name,
          f.revn,
          f.vern,
          f.is_shared,
          ft.media_id AS thumbnail_id,
          p.team_id
     from file as f
     inner join project as p on (p.id = f.project_id)
     left join file_thumbnail as ft on (ft.file_id = f.id
                                        and ft.revn = f.revn
                                        and ft.deleted_at is null)
    where f.project_id = ?
      and f.deleted_at is null
    order by f.modified_at desc")

(defn get-project-files
  [conn project-id]
  (db/exec! conn [sql:project-files project-id]))

(def schema:get-project-files
  [:map {:title "get-project-files"}
   [:project-id ::sm/uuid]])

(def schema:files
  [:vector schema:file])

(sv/defmethod ::get-project-files
  "Get all files for the specified project."
  {::doc/added "1.17"
   ::sm/params schema:get-project-files
   ::sm/result schema:files}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id project-id]}]
  (projects/check-read-permissions! cfg profile-id project-id)
  (get-project-files pool project-id))

;; --- COMMAND QUERY: has-file-libraries

(declare get-has-file-libraries)

(def schema:has-file-libraries
  [:map {:title "has-file-libraries"}
   [:file-id ::sm/uuid]])

(sv/defmethod ::has-file-libraries
  "Checks if the file has libraries. Returns a boolean"
  {::doc/added "1.15.1"
   ::sm/params schema:has-file-libraries
   ::sm/result ::sm/boolean}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id file-id]}]
  (dm/with-open [conn (db/open pool)]
    (check-read-permissions! cfg profile-id file-id)
    (get-has-file-libraries conn file-id)))

(def ^:private sql:has-file-libraries
  "SELECT COUNT(*) > 0 AS has_libraries
     FROM file_library_rel AS flr
     JOIN file AS fl ON (flr.library_file_id = fl.id)
    WHERE flr.file_id = ?::uuid
      AND (fl.deleted_at IS NULL OR
           fl.deleted_at > now())")

(defn- get-has-file-libraries
  [conn file-id]
  (let [row (db/exec-one! conn [sql:has-file-libraries file-id])]
    (:has-libraries row)))


;; --- COMMAND QUERY: get-library-usage


(declare get-library-usage)

(def schema:get-library-usage
  [:map {:title "get-library-usage"}
   [:file-id ::sm/uuid]])
:sample
(sv/defmethod ::get-library-usage
  "Gets the number of files that use the specified library."
  {::doc/added "2.10.0"
   ::sm/params schema:get-library-usage
   ::sm/result ::sm/int}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id file-id]}]
  (dm/with-open [conn (db/open pool)]
    (check-read-permissions! cfg profile-id file-id)
    (get-library-usage conn file-id)))

(def ^:private sql:get-library-usage
  "SELECT COUNT(*) AS used
     FROM file_library_rel AS flr
     JOIN file AS fl ON (flr.library_file_id = fl.id)
    WHERE flr.library_file_id = ?::uuid
      AND (fl.deleted_at IS NULL OR
           fl.deleted_at > now())")

(defn- get-library-usage
  [conn file-id]
  (let [row (db/exec-one! conn [sql:get-library-usage file-id])]
    {:used-in (:used row)}))


;; --- QUERY COMMAND: get-page

(defn- prune-objects
  "Given the page data and the object-id returns the page data with all
  other not needed objects removed from the `:objects` data
  structure."
  [page id-or-ids]
  (update page :objects (fn [objects]
                          (reduce (fn [result object-id]
                                    (->> (cfh/get-children-with-self objects object-id)
                                         (filter some?)
                                         (d/index-by :id)
                                         (merge result)))
                                  {}
                                  (if (uuid? id-or-ids)
                                    [id-or-ids]
                                    id-or-ids)))))

(defn- prune-thumbnails
  "Given the page data, removes the `:thumbnail` prop from all
  shapes."
  [page]
  (update page :objects update-vals #(dissoc % :thumbnail)))

(defn get-page
  [{:keys [::db/conn] :as cfg} {:keys [profile-id file-id page-id object-id share-id] :as params}]

  (when (and (uuid? object-id)
             (not (uuid? page-id)))
    (ex/raise :type :validation
              :code :params-validation
              :hint "page-id is required when object-id is provided"))

  (let [perms (perms/get-file-read-permissions cfg profile-id file-id share-id)
        file  (bfc/get-file cfg file-id :read-only? true)

        resolved-page-id (or page-id (-> file :data :pages first))

        _ (when (and (= :share-link (:type perms))
                     (not (contains? (:pages perms) resolved-page-id)))
            (ex/raise :type :not-found
                      :code :object-not-found
                      :hint "object not found"))

        proj  (db/get conn :project {:id (:project-id file)})

        team  (-> (db/get conn :team {:id (:team-id proj)})
                  (teams/decode-row))

        _     (-> (cfeat/get-team-enabled-features cf/flags team)
                  (cfeat/check-client-features! (:features params))
                  (cfeat/check-file-features! (:features file)))

        page  (feat.fdata/with-pointers cfg
                (let [page (dm/get-in file [:data :pages-index resolved-page-id])]
                  (if (pmap/pointer-map? page)
                    (deref page)
                    page)))]

    (when-not perms
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "object not found"))

    (cond-> (prune-thumbnails page)
      (some? object-id)
      (prune-objects object-id))))

(def schema:get-page
  [:map {:title "get-page"}
   [:file-id ::sm/uuid]
   [:page-id {:optional true} ::sm/uuid]
   [:share-id {:optional true} ::sm/uuid]
   [:object-id {:optional true} [:or ::sm/uuid [::sm/set ::sm/uuid]]]
   [:features {:optional true} ::cfeat/features]])

(sv/defmethod ::get-page
  "Retrieves the page data from file and returns it. If no page-id is
  specified, the first page will be returned. If object-id is
  specified, only that object and its children will be returned in the
  page objects data structure.

  If you specify the object-id, the page-id parameter becomes
  mandatory.

  Mainly used for rendering purposes on the exporter. It does not
  accepts client features."
  {::doc/added "1.17"
   ::sm/params schema:get-page}
  [cfg {:keys [::rpc/profile-id file-id share-id] :as params}]
  (db/tx-run! cfg
              (fn [cfg]
                (check-read-permissions! cfg profile-id file-id share-id)
                (get-page cfg (assoc params :profile-id profile-id)))))

;; --- COMMAND QUERY: get-team-shared-files

(defn- get-components-with-variants
  "Return a set with all the variant-ids, and a list of components, but
  with only one component by variant.

  Returns a vector of unique components and a set of all variant ids"
  [fdata]
  (loop [variant-ids #{}
         components' []
         components  (ctkl/components-seq fdata)]
    (if-let [{:keys [variant-id] :as component} (first components)]
      (cond
        (nil? variant-id)
        (recur variant-ids
               (conj components' component)
               (rest components))

        (contains? variant-ids variant-id)
        (recur variant-ids
               components'
               (rest components))

        :else
        (recur (conj variant-ids variant-id)
               (conj components' component)
               (rest components)))

      [(d/index-by :id components') variant-ids])))

(defn- sample-assets
  [assets limit]
  (let [assets (into [] (map val) assets)]
    {:count (count assets)
     :sample (->> assets
                  (sort-by #(str/lower (:name %)))
                  (into [] (take limit)))}))

(defn- calculate-library-summary
  "Calculate the file library summary (counters and samples)"
  [{:keys [data] :as file}]
  (let [load-objects
        (fn [sample]
          (mapv #(ctf/load-component-objects data %) sample))

        [components variant-ids]
        (get-components-with-variants data)

        components-sample
        (-> (sample-assets components 4)
            (update :sample load-objects))

        tokens-lib         (cfo/get-tokens-lib data)
        tokens-count       (if (some? tokens-lib) (count (ctob/get-all-tokens tokens-lib)) 0)
        token-sets-count   (if (some? tokens-lib) (count (ctob/get-sets tokens-lib)) 0)
        token-themes-count (if (some? tokens-lib) (count (ctob/get-themes-no-hidden tokens-lib)) 0)]

    {:components components-sample
     :variants {:count (count variant-ids)}
     :colors (sample-assets (:colors data) 3)
     :typographies (sample-assets (:typographies data) 3)
     :tokens-count tokens-count
     :token-sets-count token-sets-count
     :token-themes-count token-themes-count}))

(def ^:private file-summary-cache-key-ttl
  (ct/duration {:days 30}))

(defn file-summary-cache-key
  "Build the redis cache key for the file library summary. The tenant is
   included to prevent key collisions between tenants sharing a redis instance"
  [id]
  (str "penpot.library-summary." (cf/get :tenant) "." id))

(defn- get-file-with-summary
  "Get a file without data with a summary of its local library content"
  [cfg id]
  (let [get-from-cache
        (fn [{:keys [::rds/conn]} cache-key]
          (when-let [result (rds/get conn cache-key)]
            (let [file    (bfc/get-file cfg id :load-data? false)
                  summary (t/decode-str result)]
              (-> (assoc file :library-summary summary)
                  (dissoc :data :migrations)
                  (bfc/file->response)))))

        calculate-from-db
        (fn []
          (let [file   (bfc/get-file cfg id)
                result (feat.fdata/with-pointers cfg
                         (calculate-library-summary file))]
            ;; The storage pointer is internal bookkeeping: this summary is an
            ;; RPC response and must not expose it. The applied migrations go
            ;; for the same reason: this endpoint is not where a client
            ;; completes a read, and `schema:file` declares the key optional.
            (-> file
                (assoc :library-summary result)
                (dissoc :legacy-data)
                (dissoc :data :migrations)
                (bfc/file->response))))

        persist-to-cache
        (fn [{:keys [::rds/conn]} data cache-key]
          (rds/set conn cache-key (t/encode-str data)
                   (rds/build-set-args {:ex file-summary-cache-key-ttl})))]

    (if (contains? cf/flags :redis-cache)
      (let [cache-key (file-summary-cache-key id)]
        (or (rds/run! cfg get-from-cache cache-key)
            (let [file (calculate-from-db)]
              (rds/run! cfg persist-to-cache (:library-summary file) cache-key)
              file)))
      (calculate-from-db))))

(def ^:private sql:team-shared-files
  "WITH file_library_agg AS (
      SELECT flr.file_id,
             coalesce(array_agg(flr.library_file_id) filter (WHERE flr.library_file_id IS NOT NULL), '{}') AS library_file_ids
        FROM file_library_rel flr
       GROUP BY flr.file_id
   )

   SELECT f.id,
          fla.library_file_ids,
          ft.media_id AS thumbnail_id
     FROM file AS f
    INNER JOIN project AS p ON (p.id = f.project_id)
     LEFT JOIN file_thumbnail AS ft ON (ft.file_id = f.id AND ft.revn = f.revn AND ft.deleted_at IS NULL)
     LEFT JOIN file_library_agg AS fla ON (fla.file_id = f.id)
    WHERE f.is_shared = true
      AND f.deleted_at IS NULL
      AND p.deleted_at IS NULL
      AND p.team_id = ?
    ORDER BY f.modified_at DESC")

(defn- get-team-shared-files
  [{:keys [::db/conn] :as cfg} {:keys [team-id profile-id]}]
  (teams/check-read-permissions! cfg profile-id team-id)

  (let [process-row
        (fn [{:keys [id library-file-ids]}]
          ;; One shared file that fails to load (for example, a migration
          ;; error on old data) must not break the whole list; skip it
          ;; and report it with its id. Old data can also fail with a JVM
          ;; Error (an assert or a deep recursion), so catch Throwable.
          (try
            (let [file (get-file-with-summary cfg id)]
              (assoc file :library-file-ids (db/decode-pgarray library-file-ids #{})))
            (catch Throwable cause
              (when (instance? InterruptedException cause)
                (.interrupt (Thread/currentThread)))
              (l/error :hint "unable to load shared file"
                       :file-id (str id)
                       :team-id (str team-id)
                       :cause cause)
              nil)))

        xform
        (keep process-row)]

    (->> (db/plan conn [sql:team-shared-files team-id] {:fetch-size 1})
         (transduce xform conj #{}))))

(def ^:private schema:get-team-shared-files
  [:map {:title "get-team-shared-files"}
   [:team-id ::sm/uuid]])

(sv/defmethod ::get-team-shared-files
  "Get all file (libraries) for the specified team."
  {::doc/added "1.17"
   ::sm/params schema:get-team-shared-files}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (db/tx-run! cfg get-team-shared-files (assoc params :profile-id profile-id)))

;; --- COMMAND QUERY: get-file-summary

(defn- get-file-summary
  [cfg id]
  (let [file (get-file-with-summary cfg id)]
    (-> (:library-summary file)
        (assoc :name (:name file)))))

(def ^:private
  schema:get-file-summary
  [:map {:title "get-file-summary"}
   [:id ::sm/uuid]])

(sv/defmethod ::get-file-summary
  "Retrieve a file summary by its ID. Only authenticated users."
  {::doc/added "1.20"
   ::rpc/id-type :file
   ::sm/params schema:get-file-summary}
  [cfg {:keys [::rpc/profile-id id] :as params}]
  (check-read-permissions! cfg profile-id id)
  (get-file-summary cfg id))


;; --- COMMAND QUERY: get-file-stats

(def ^:private sql:file-stats-library-counts
  "SELECT
     (SELECT COUNT(*)
        FROM file_library_rel AS flr
        JOIN file AS fl ON (fl.id = flr.library_file_id)
       WHERE flr.file_id = ?::uuid
         AND (fl.deleted_at IS NULL OR fl.deleted_at > now())) AS library_count,
     (SELECT COUNT(*)
        FROM file_library_rel AS flr
        JOIN file AS fl ON (fl.id = flr.file_id)
       WHERE flr.library_file_id = ?::uuid
         AND (fl.deleted_at IS NULL OR fl.deleted_at > now())) AS referenced_by_count")

(defn- get-file-stats-library-counts
  [conn file-id]
  (let [row (db/exec-one! conn [sql:file-stats-library-counts file-id file-id])]
    {:library-count       (or (:library-count row) 0)
     :referenced-by-count (or (:referenced-by-count row) 0)}))

(defn- get-file-stats
  [{:keys [::db/conn] :as cfg} file-id]
  (let [file    (bfc/get-file cfg file-id)
        base    (feat.fdata/with-pointers cfg
                  (cfs/calc-file-stats (:data file)))
        lib-cnt (get-file-stats-library-counts conn file-id)]
    (-> base
        (merge lib-cnt)
        (assoc :file-id    file-id
               :revn       (:revn file)
               :updated-at (:modified-at file)))))

(def ^:private schema:shape-counts
  [:map {:title "FileStatsShapeCounts"}
   [:total [::sm/int {:min 0}]]
   [:by-type [:map-of :keyword [::sm/int {:min 0}]]]])

(def ^:private schema:get-file-stats-result
  [:map {:title "FileStats"}
   [:file-id ::sm/uuid]
   [:page-count [::sm/int {:min 0}]]
   [:shape-counts schema:shape-counts]
   [:component-count [::sm/int {:min 0}]]
   [:deleted-component-count [::sm/int {:min 0}]]
   [:color-count [::sm/int {:min 0}]]
   [:typography-count [::sm/int {:min 0}]]
   [:library-count [::sm/int {:min 0}]]
   [:referenced-by-count [::sm/int {:min 0}]]
   [:revn [::sm/int {:min 0}]]
   [:updated-at ::ct/inst]])

(def ^:private schema:get-file-stats
  [:map {:title "get-file-stats"}
   [:id ::sm/uuid]])

(sv/defmethod ::get-file-stats
  "Return aggregate statistics for a single file: page count, shape
   counts by type, component/color/typography counts, and inbound and
   outbound library reference counts. Cheap alternative to `get-file`
   when only metrics are needed."
  {::doc/added "2.17"
   ::rpc/id-type :file
   ::sm/params schema:get-file-stats
   ::sm/result schema:get-file-stats-result
   ::db/transaction true}
  [cfg {:keys [::rpc/profile-id id]}]
  (check-read-permissions! cfg profile-id id)
  (get-file-stats cfg id))


;; --- COMMAND QUERY: get-file-plugin-data

(def ^:private schema:get-file-plugin-data
  [:map {:title "get-file-plugin-data"}
   [:id ::sm/uuid]
   [:namespace {:optional true} :keyword]])

(sv/defmethod ::get-file-plugin-data
  "Return the file-level plugin data: the arbitrary key/value metadata
   stored on the file root through the Plugin API. Optionally narrowed
   to a single `namespace`. Lets external tooling read metadata such as
   issue or commit references without downloading the whole file."
  {::doc/added "2.20"
   ::sm/params schema:get-file-plugin-data
   ::sm/result ctpg/schema:plugin-data
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id id namespace]}]
  (check-read-permissions! conn profile-id id)
  (let [plugin-data (-> (bfc/get-file cfg id)
                        (get-in [:data :plugin-data]))]
    (if namespace
      (select-keys plugin-data [namespace])
      (or plugin-data {}))))

;; --- COMMAND QUERY: get-file-tokens

(def ^:private schema:get-file-tokens
  [:map {:title "get-file-tokens"}
   [:file-id ::sm/uuid]])

(sv/defmethod ::get-file-tokens
  "Return the design tokens of a file as a DTCG document, or nil when
   the file has none. Active themes and sets come from the file's
   tokens status. Cheap alternative to `get-file` when only the tokens
   are needed."
  {::doc/added "2.20"
   ::sm/params schema:get-file-tokens
   ::sm/result [:maybe [:map-of :string :any]]}
  [cfg {:keys [::rpc/profile-id file-id]}]
  (bfc/check-file-exists cfg file-id)
  (check-read-permissions! cfg profile-id file-id)
  (let [{:keys [data]} (bfc/get-file cfg file-id)]
    (feat.fdata/with-pointers cfg
      (when-let [tokens-lib (cfo/get-tokens-lib data)]
        (ctob/export-dtcg-json tokens-lib (cfo/get-tokens-status data))))))


;; --- COMMAND QUERY: get-file-libraries

(def ^:private schema:get-file-libraries
  [:map {:title "get-file-libraries"}
   [:file-id ::sm/uuid]
   [:include-deleted-libraries {:optional true} ::sm/boolean]])

(sv/defmethod ::get-file-libraries
  "Get libraries used by the specified file. Opt in to include deleted dependencies."
  {::doc/added "1.17"
   ::sm/params schema:get-file-libraries}
  [cfg {:keys [::rpc/profile-id file-id include-deleted-libraries]}]
  (if include-deleted-libraries
    (bfc/run-linked-library-read cfg
                                 (fn [cfg]
                                   (check-read-permissions! cfg profile-id file-id)
                                   (-> (bfc/get-file-library-dependencies cfg file-id)
                                       (rph/with-header "cache-control" "no-store"))))
    (do
      (bfc/check-file-exists cfg file-id)
      (check-read-permissions! cfg profile-id file-id)
      (bfc/get-file-libraries cfg file-id))))

(def ^:private schema:get-linked-library
  [:map {:title "get-linked-library" :closed true}
   [:file-id ::sm/uuid]
   [:library-id ::sm/uuid]
   [:features {:optional true} ::cfeat/features]])

(sv/defmethod ::get-linked-library
  "Read a library through an existing dependency of an authenticated reader's file.
   Use get-linked-library-fragment with the same source for any pointers."
  {::sm/params schema:get-linked-library
   ::sm/result schema:file}
  [cfg {:keys [::rpc/profile-id file-id library-id features]}]
  (bfc/run-linked-library-read cfg
                               (fn [cfg]
                                 (check-read-permissions! cfg profile-id file-id)
                                 (let [dependency (bfc/get-file-library-dependency cfg file-id library-id)
                                       team       (teams/get-team-for-file cfg file-id)
                                       file       (-> (bfc/get-file cfg library-id :include-deleted? true :read-only? true)
                                                      (check-version!))]
                                   (-> (cfeat/get-team-enabled-features cf/flags team)
                                       (cfeat/check-client-features! features)
                                       (cfeat/check-file-features! (:features file)))
                                   (-> file
                                       (assoc :deleted-at (:deleted-at dependency))
                                       (bfc/file->response)
                                       (rph/with-header "cache-control" "no-store"))))))

(def ^:private schema:get-linked-library-fragment
  [:map {:title "get-linked-library-fragment" :closed true}
   [:file-id ::sm/uuid]
   [:library-id ::sm/uuid]
   [:fragment-id ::sm/uuid]])

(sv/defmethod ::get-linked-library-fragment
  "Read a fragment currently referenced by a library linked to the authorized source."
  {::sm/params schema:get-linked-library-fragment
   ::sm/result schema:file-fragment}
  [cfg {:keys [::rpc/profile-id file-id library-id fragment-id]}]
  (bfc/run-linked-library-read cfg
                               (fn [cfg]
                                 (check-read-permissions! cfg profile-id file-id)
                                 (let [dependency (bfc/get-file-library-dependency cfg file-id library-id)
                                       file       (bfc/get-file cfg library-id
                                                                :include-deleted? true
                                                                :read-only? true
                                                                :migrate? false
                                                                :load-migrations? false)]
                                   (when-not (contains? (feat.fdata/get-used-pointer-ids (:data file)) fragment-id)
                                     (ex/raise :type :not-found :code :object-not-found :hint "not found"))
                                   (-> (get-file-fragment cfg library-id fragment-id
                                                          :include-deleted? (some? (:deleted-at dependency)))
                                       (rph/with-header "cache-control" "no-store"))))))

;; --- COMMAND QUERY: Files that use this File library

(def ^:private sql:library-using-files
  "SELECT f.id,
          f.name
     FROM file_library_rel AS flr
     JOIN file AS f ON (f.id = flr.file_id)
     JOIN project AS p ON (p.id = f.project_id)
     WHERE flr.library_file_id = ?
       AND (f.deleted_at IS NULL OR f.deleted_at > now())
       AND (p.deleted_at IS NULL OR p.deleted_at > now())")

(defn get-library-file-references
  [conn file-id]
  (db/exec! conn [sql:library-using-files file-id]))

(def ^:private schema:get-library-file-references
  [:map {:title "get-library-file-references"}
   [:file-id ::sm/uuid]])

(sv/defmethod ::get-library-file-references
  "Returns all the file references that use specified file (library) id."
  {::doc/added "1.17"
   ::sm/params schema:get-library-file-references}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id file-id] :as params}]
  (dm/with-open [conn (db/open pool)]
    (check-read-permissions! cfg profile-id file-id)
    (get-library-file-references conn file-id)))

;; --- COMMAND QUERY: get-team-recent-files

(def sql:team-recent-files
  "with recent_files as (
     select f.id,
            f.revn,
            f.vern,
            f.project_id,
            f.created_at,
            f.modified_at,
            f.name,
            f.is_shared,
            ft.media_id AS thumbnail_id,
            row_number() over w as row_num,
            p.team_id
       from file as f
      inner join project as p on (p.id = f.project_id)
       left join file_thumbnail as ft on (ft.file_id = f.id
                                          and ft.revn = f.revn
                                          and ft.deleted_at is null)
      where p.team_id = ?
        and p.deleted_at is null
        and f.deleted_at is null
     window w as (partition by f.project_id order by f.modified_at desc)
      order by f.modified_at desc
   )
   select * from recent_files where row_num <= 10;")

(defn get-team-recent-files
  [conn team-id]
  (db/exec! conn [sql:team-recent-files team-id]))

(def ^:private schema:get-team-recent-files
  [:map {:title "get-team-recent-files"}
   [:team-id ::sm/uuid]])

(sv/defmethod ::get-team-recent-files
  {::doc/added "1.17"
   ::sm/params schema:get-team-recent-files}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id team-id]}]
  (dm/with-open [conn (db/open pool)]
    (teams/check-read-permissions! cfg profile-id team-id)
    (get-team-recent-files conn team-id)))


;; --- COMMAND QUERY: get-team-deleted-files

(def sql:team-deleted-files
  "WITH deleted_files AS (
     SELECT f.id,
            f.revn,
            f.vern,
            f.project_id,
            f.created_at,
            f.modified_at,
            f.name,
            LEAST(f.deleted_at, p.deleted_at) AS will_be_deleted_at,
            ft.media_id AS thumbnail_id,
            row_number() OVER w AS row_num,
            p.team_id
       FROM file AS f
      INNER JOIN project AS p ON (p.id = f.project_id)
      INNER JOIN team AS t ON (t.id = p.team_id AND t.deleted_at IS NULL)
       LEFT JOIN file_thumbnail AS ft on (ft.file_id = f.id
                                          AND ft.revn = f.revn)
      WHERE p.team_id = ?
         AND LEAST(f.deleted_at, p.deleted_at) > ?::timestamptz
     WINDOW w AS (PARTITION BY f.project_id
                      ORDER BY f.modified_at DESC)
      ORDER BY f.modified_at DESC
   )
   SELECT * FROM deleted_files")

(defn get-team-deleted-files
  [conn team-id]
  (db/exec! conn [sql:team-deleted-files team-id (ct/now)]))

(def ^:private schema:get-team-deleted-files
  [:map {:title "get-team-deleted-files"}
   [:team-id ::sm/uuid]])

(sv/defmethod ::get-team-deleted-files
  {::doc/added "2.12"
   ::sm/params schema:get-team-deleted-files}
  [cfg {:keys [::rpc/profile-id team-id]}]
  (db/run! cfg (fn [{:keys [::db/conn] :as cfg}]
                 (teams/check-read-permissions! cfg profile-id team-id)
                 (get-team-deleted-files conn team-id))))

;; --- COMMAND QUERY: get-file-info


(defn- get-file-info
  [{:keys [::db/conn]} {:keys [id]}]
  (let [row (db/get-with-sql conn ["SELECT f.id, f.deleted_at, t.id AS team_id
                                      FROM file AS f
                                      JOIN project AS p ON p.id = f.project_id
                                      JOIN team AS t ON t.id = p.team_id
                                     WHERE f.id = ?
                                       AND f.deleted_at IS NULL
                                       AND p.deleted_at IS NULL
                                       AND t.deleted_at IS NULL" id])]
    (when (deletion-model/profile-root-hidden-team? conn (:team-id row))
      (ex/raise :type :not-found :code :object-not-found))
    (dissoc row :team-id)))

(sv/defmethod ::get-file-info
  "Retrieve minimal file info by its ID."
  {::rpc/auth false
   ::doc/added "2.2.0"
   ::sm/params schema:get-file}
  [cfg params]
  (db/tx-run! cfg get-file-info params))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; MUTATION COMMANDS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; --- MUTATION COMMAND: rename-file

(defn rename-file
  [conn {:keys [id name]}]
  (db/update! conn :file
              {:name name
               :modified-at (ct/now)}
              {:id id}
              {::db/return-keys true}))

(sv/defmethod ::rename-file
  {::doc/added "1.17"
   ::rpc/id-type :file
   ::webhooks/event? true

   ::sm/webhook
   [:map {:title "RenameFileEvent"}
    [:id ::sm/uuid]
    [:project-id ::sm/uuid]
    [:name [:string {:max 250}]]
    [:created-at ::ct/inst]
    [:modified-at ::ct/inst]]

   ::sm/params
   [:map {:title "RenameFileParams"}
    [:name [:string {:min 1 :max 250}]]
    [:id ::sm/uuid]]

   ::sm/result
   [:map {:title "SimplifiedFile"}
    [:id ::sm/uuid]
    [:name [:string {:max 250}]]
    [:created-at ::ct/inst]
    [:modified-at ::ct/inst]]

   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id id] :as params}]
  (check-edition-permissions! conn profile-id id)
  (let [file (rename-file conn params)]
    (rph/with-meta
      (select-keys file [:id :name :created-at :modified-at])
      {::audit/props {:project-id (:project-id file)
                      :created-at (:created-at file)
                      :modified-at (:modified-at file)}})))

;; --- MUTATION COMMAND: set-file-shared

(defn- set-file-shared
  [{:keys [::db/conn]} {:keys [profile-id id] :as params}]
  (check-edition-permissions! conn profile-id id)
  (let [{:keys [team-id]} (lifecycle/lock-live-file-path conn id :write-file)]
    (libraries/lock-team-graph conn team-id))
  (check-edition-permissions! conn profile-id id)
  (let [file (db/get-by-id conn :file id {:columns [:id :name :project-id :is-shared]})
        file (cond
               (false? (:is-shared params))
               (do
                 (db/delete! conn :file-library-sync {:library-file-id id})
                 (db/delete! conn :file-library-rel {:library-file-id id})
                 (when (:is-shared file)
                   (db/update! conn :file
                               {:is-shared false
                                :modified-at (ct/now)}
                               {:id id}))
                 (assoc file :is-shared false))

               (and (false? (:is-shared file))
                    (true? (:is-shared params)))
               (let [file (assoc file :is-shared true)]
                 (db/update! conn :file
                             {:is-shared true
                              :modified-at (ct/now)}
                             {:id id})
                 file)

               (= (:is-shared file) (:is-shared params))
               ;; File is already in the desired state (idempotent);
               ;; this can happen when the frontend sends a duplicate
               ;; request due to optimistic updates or race conditions.
               file

               :else
               (ex/raise :type :validation
                         :code :invalid-shared-state
                         :hint "unexpected state found"
                         :params-is-shared (:is-shared params)
                         :file-is-shared (:is-shared file)))]

    (rph/with-meta
      (select-keys file [:id :name :is-shared])
      {::audit/props {:name (:name file)
                      :project-id (:project-id file)
                      :is-shared (:is-shared file)}})))

(def ^:private
  schema:set-file-shared
  [:map {:title "set-file-shared"}
   [:id ::sm/uuid]
   [:is-shared ::sm/boolean]])

(sv/defmethod ::set-file-shared
  {::doc/added "1.17"
   ::rpc/id-type :file
   ::webhooks/event? true
   ::sm/params schema:set-file-shared}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (db/tx-run! cfg set-file-shared (assoc params :profile-id profile-id)))

;; --- MUTATION COMMAND: delete-file

(def ^:private sql:mark-file-deleted
  "UPDATE file
      SET deleted_at = LEAST(deleted_at, ?::timestamptz)
    WHERE id = ?
   RETURNING name, deleted_at, project_id, created_at, modified_at")

(defn- schedule-file-deletion
  [{:keys [::db/conn] :as cfg} file-id deleted-at]
  (when-let [file (db/exec-one! conn [sql:mark-file-deleted deleted-at file-id])]
    (deletion-order/submit-delete cfg :file file-id (:deleted-at file))
    file))

(defn- mark-file-deleted
  [{:keys [::db/conn] :as cfg} team file-id]
  (when-let [file (db/exec-one! conn [sql:mark-file-deleted
                                      (ct/in-future (ldel/get-deletion-delay team))
                                      file-id])]
    (deletion-model/record cfg :file file-id)
    file))

(def ^:private
  schema:delete-file
  [:map {:title "delete-file"}
   [:id ::sm/uuid]])

(defn- delete-file
  [{:keys [::db/conn] :as cfg} {:keys [profile-id id] :as params}]
  (check-delete-permissions conn profile-id id)
  (lifecycle/lock-live-file-path conn id :write-file)
  (check-delete-permissions conn profile-id id)
  (let [team (teams/get-team conn
                             :profile-id profile-id
                             :file-id id)
        file (mark-file-deleted cfg team id)
        msgbus (::mbus/msgbus cfg)]

    (mbus/pub! msgbus
               :topic id
               :message {:type :file-deleted
                         :file-id id
                         :profile-id profile-id})

    ;; Deleting the file ends read access for whoever had it open, and
    ;; which profiles those are is only known to the connections
    ;; themselves, so the whole team is announced and the watcher
    ;; re-checks each of them.
    (ntf/notify-team-permissions-changed cfg (:id team))

    (rph/with-meta (rph/wrap)
      {::audit/props {:team-id (:id team)
                      :project-id (:project-id file)
                      :name (:name file)
                      :created-at (:created-at file)
                      :modified-at (:modified-at file)
                      :deleted-at (:deleted-at file)}})))

(sv/defmethod ::delete-file
  {::doc/added "1.17"
   ::rpc/id-type :file
   ::webhooks/event? true
   ::sm/params schema:delete-file}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (db/tx-run! cfg delete-file (assoc params :profile-id profile-id)))

;; --- Library relation helpers

(defn- check-library-team-ownership!
  "Verify that file and library belong to the same team.
  Prevents cross-team library relation injection."
  [conn file-id library-id]
  (let [sql "SELECT EXISTS (
               SELECT 1 FROM file AS f
               JOIN project AS fp ON (fp.id = f.project_id)
               JOIN file AS l ON (l.id = ?)
               JOIN project AS lp ON (lp.id = l.project_id)
               WHERE f.id = ? AND fp.team_id = lp.team_id
             ) AS ok"
        row (db/exec-one! conn [sql library-id file-id])]
    (when-not (:ok row)
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "file and library must belong to the same team"))))

;; --- MUTATION COMMAND: link-file-to-library

(def sql:link-file-to-library
  "insert into file_library_rel (file_id, library_file_id)
   values (?, ?)
       on conflict do nothing;")

(defn link-file-to-library
  [conn {:keys [file-id library-id]}]
  (let [file    (lifecycle/lock-live-file-path conn file-id)
        library (lifecycle/lock-live-file-path conn library-id)]
    (when-not (= (:team-id file) (:team-id library))
      (ex/raise :type :not-found :code :object-not-found))
    (libraries/lock-team-graph conn (:team-id file))
    (when-not (:is-shared (db/get-by-id conn :file library-id))
      (ex/raise :type :validation :code :invalid-library
                :hint "library must be published")))
  (db/exec-one! conn [sql:link-file-to-library file-id library-id])
  (bfc/upsert-file-library-sync! conn {:file-id file-id
                                       :library-file-id library-id
                                       :synced-at (ct/now)}))

(def ^:private
  schema:link-file-to-library
  [:map {:title "link-file-to-library"}
   [:file-id ::sm/uuid]
   [:library-id ::sm/uuid]])

(sv/defmethod ::link-file-to-library
  "Link a file to a library. Returns the recursive list of libraries used by that library"
  {::doc/added "1.17"
   ::webhooks/event? true
   ::sm/params schema:link-file-to-library
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id file-id library-id] :as params}]

  (when (= file-id library-id)
    (ex/raise :type :validation
              :code :invalid-library
              :hint "A file cannot be linked to itself"))

  (check-edition-permissions! conn profile-id file-id)
  (check-edition-permissions! conn profile-id library-id)
  (check-library-team-ownership! conn file-id library-id)
  (let [file    (lifecycle/lock-live-file-path conn file-id)
        library (lifecycle/lock-live-file-path conn library-id)]
    (when-not (= (:team-id file) (:team-id library))
      (ex/raise :type :not-found :code :object-not-found))
    (libraries/lock-team-graph conn (:team-id file)))
  (check-edition-permissions! conn profile-id file-id)
  (check-edition-permissions! conn profile-id library-id)

  (when (= :circular (bfc/library-link-status cfg file-id library-id))
    (ex/raise :type :validation
              :code :circular-library-reference
              :hint "linking this library would create a circular dependency"))

  (link-file-to-library conn params)
  (bfc/get-libraries cfg [library-id]))

;; --- MUTATION COMMAND: unlink-file-from-library

(defn unlink-file-from-library
  [conn {:keys [file-id library-id]}]
  (let [{:keys [team-id]} (lifecycle/lock-live-file-path conn file-id)]
    (libraries/lock-team-graph conn team-id))
  (let [where {:file-id file-id :library-file-id library-id}]
    (db/delete! conn :file-library-sync where)
    (db/delete! conn :file-library-rel where)))

(def ^:private schema:unlink-file-to-library
  [:map {:title "unlink-file-to-library"}
   [:file-id ::sm/uuid]
   [:library-id ::sm/uuid]])

(def ^:private sql:unlink-library-path
  "SELECT f.id AS file_id, p.id AS project_id, t.id AS team_id,
          f.deleted_at AS file_deleted_at, p.deleted_at AS project_deleted_at
     FROM file AS f
     JOIN project AS p ON p.id = f.project_id
     JOIN team AS t ON t.id = p.team_id
    WHERE f.id = ? AND t.deleted_at IS NULL")

(defn- get-locked-unlink-library-path
  [conn library-id]
  (let [path (lifecycle/lock-rows db/exec-one! conn
                                  [(str sql:unlink-library-path
                                        " FOR SHARE OF f, p, t NOWAIT")
                                   library-id])]
    (when-not path
      (ex/raise :type :not-found :code :object-not-found))
    (when-not (= path (db/exec-one! conn [sql:unlink-library-path library-id]))
      (throw (java.sql.SQLTransientException. "Library hierarchy changed while locking")))
    path))

(sv/defmethod ::unlink-file-from-library
  {::doc/added "1.17"
   ::webhooks/event? true
   ::sm/params schema:unlink-file-to-library
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id file-id library-id] :as params}]
  (check-edition-permissions! conn profile-id file-id)
  (libraries/lock-file-graphs conn [file-id library-id])
  (let [file    (lifecycle/lock-live-file-path conn file-id)
        library (get-locked-unlink-library-path conn library-id)]
    (libraries/lock-file-graphs conn [file-id library-id])
    (check-edition-permissions! conn profile-id file-id)
    (when-not (= (:team-id file) (:team-id library))
      (ex/raise :type :not-found :code :object-not-found))
    (if (or (:file-deleted-at library) (:project-deleted-at library))
      (when-not (db/get* conn :file-library-rel {:file-id file-id
                                                 :library-file-id library-id})
        (ex/raise :type :not-found :code :object-not-found))
      (check-edition-permissions! conn profile-id library-id)))
  (unlink-file-from-library conn params)
  nil)

;; --- MUTATION COMMAND: update-sync

(defn update-sync
  [conn {:keys [file-id library-id]}]
  (let [{:keys [team-id]} (lifecycle/lock-live-file-path conn file-id)]
    (libraries/lock-team-graph conn team-id))
  (when-not (db/get* conn :file-library-rel {:file-id file-id :library-file-id library-id})
    (ex/raise :type :not-found :code :object-not-found))
  (bfc/upsert-file-library-sync! conn {:file-id file-id
                                       :library-file-id library-id
                                       :synced-at (ct/now)}))

(def ^:private schema:update-file-library-sync-status
  [:map {:title "update-file-library-sync-status"}
   [:file-id ::sm/uuid]
   [:library-id ::sm/uuid]])

(sv/defmethod ::update-file-library-sync-status
  "Update the synchronization status of a file->library link"
  {::doc/added "1.17"
   ::sm/params schema:update-file-library-sync-status
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id file-id library-id] :as params}]
  (check-edition-permissions! conn profile-id file-id)
  (check-edition-permissions! conn profile-id library-id)
  (check-library-team-ownership! conn file-id library-id)
  (update-sync conn params))

;; --- MUTATION COMMAND: ignore-sync

(defn ignore-sync
  [conn {:keys [file-id date] :as params}]
  (db/update! conn :file
              {:ignore-sync-until date
               :modified-at (ct/now)}
              {:id file-id}
              {::db/return-keys true}))

(def ^:private schema:ignore-file-library-sync-status
  [:map {:title "ignore-file-library-sync-status"}
   [:file-id ::sm/uuid]
   [:date ::ct/inst]])

;; TODO: improve naming
(sv/defmethod ::ignore-file-library-sync-status
  "Ignore updates in linked files"
  {::doc/added "1.17"
   ::sm/params schema:ignore-file-library-sync-status
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id file-id] :as params}]
  (check-edition-permissions! conn profile-id file-id)
  (->  (ignore-sync conn params)
       (update :features db/decode-pgarray #{})))

;; --- MUTATION COMMAND: delete-files-immediatelly

(def ^:private sql:get-delete-team-files-candidates
  "SELECT f.id, LEAST(p.deleted_at, ?::timestamptz) AS deleted_at
    FROM file AS f
    JOIN project AS p ON (p.id = f.project_id)
    JOIN team AS t ON (t.id = p.team_id)
   WHERE t.deleted_at IS NULL
     AND t.id = ?
     AND f.id = ANY(?::uuid[])
   ORDER BY f.project_id, f.id")

(def ^:private sql:get-delete-team-projects-candidates
  "SELECT p.id, LEAST(p.deleted_at, ?::timestamptz) AS deleted_at
    FROM project AS p
    JOIN team AS t ON (t.id = p.team_id)
    WHERE t.deleted_at IS NULL
     AND t.id = ?
     AND p.deleted_at IS NOT NULL
     AND p.is_default IS FALSE
     AND NOT EXISTS (SELECT 1 FROM profile AS r WHERE r.default_project_id = p.id)
     AND p.id = ANY(?::uuid[])
   ORDER BY p.id")

(def ^:private sql:lock-delete-projects
  "SELECT p.id
     FROM project AS p
     JOIN team AS t ON t.id = p.team_id
    WHERE t.id = ? AND t.deleted_at IS NULL
      AND (p.id = ANY(?::uuid[])
           OR EXISTS (SELECT 1 FROM file AS f
                       WHERE f.project_id = p.id AND f.id = ANY(?::uuid[])))
    ORDER BY p.id
      FOR UPDATE OF p")

(def ^:private schema:permanently-delete-team-files
  [:map {:title "permanently-delete-team-files"}
   [:team-id ::sm/uuid]
   [:ids [::sm/set ::sm/uuid]]
   [:project-ids {:optional true} [::sm/set ::sm/uuid]]])

(defn- get-permanent-delete-candidates
  [conn sql locks request-at team-id ids]
  (let [ids (db/create-array conn "uuid" ids)]
    (if (deletion-order/enabled?)
      (let [locked (db/exec! conn [(str sql " " locks) request-at team-id ids])
            fresh  (db/exec! conn [sql request-at team-id ids])]
        (when-not (= locked fresh)
          (ex/raise :type :conflict
                    :code :delete-scope-changed
                    :hint "the deletion selection changed"))
        locked)
      (db/exec! conn [(str sql " " locks) request-at team-id ids]))))

(defn- permanently-delete-team-projects
  "Brings the deletion of the given projects of the trash forward to
  `request-at`. Projects of another team or not in the trash are left
  alone."
  [{:keys [::db/conn] :as cfg} request-at team-id project-ids]
  (let [projects (get-permanent-delete-candidates conn sql:get-delete-team-projects-candidates
                                                  "FOR UPDATE OF p" request-at team-id project-ids)]
    (doseq [{:keys [id deleted-at]} projects]
      (db/update! conn :project
                  {:deleted-at deleted-at}
                  {:id id}
                  {::db/return-keys false})
      (when-not (deletion-model/registered? conn :project id)
        (deletion-order/submit-delete cfg :project id deleted-at)))))

(defn- permanently-delete-team-files
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/request-at ::rpc/profile-id team-id ids project-ids]}]
  (when (deletion-order/enabled?)
    (lifecycle/lock-live-team conn team-id)
    (teams/check-delete-permissions conn profile-id team-id))
  ;; Match restore and the project cascade: lock projects before files.
  (db/exec! conn [(str sql:lock-delete-projects (when (deletion-order/enabled?) " NOWAIT")) team-id
                  (db/create-array conn "uuid" (or project-ids #{}))
                  (db/create-array conn "uuid" ids)])
  (when (seq project-ids)
    (permanently-delete-team-projects cfg request-at team-id project-ids))
  (let [files (get-permanent-delete-candidates conn sql:get-delete-team-files-candidates
                                               (if (deletion-order/enabled?)
                                                 "FOR UPDATE OF f NOWAIT FOR UPDATE OF p NOWAIT"
                                                 "FOR UPDATE OF f")
                                               request-at team-id ids)]

    (reduce (fn [acc {:keys [id deleted-at]}]
              (events/tap :progress {:file-id id :index (inc (count acc)) :total (count files)})
              (if-let [{:keys [deleted-at previous-deleted-at]}
                       (db/exec-one! conn ["WITH previous AS MATERIALIZED (
                                               SELECT id, deleted_at FROM file WHERE id = ? FOR UPDATE
                                             )
                                             UPDATE file AS f
                                                SET deleted_at = LEAST(f.deleted_at, ?)
                                               FROM previous AS p
                                              WHERE f.id = p.id
                                          RETURNING f.deleted_at, p.deleted_at AS previous_deleted_at"
                                           id deleted-at])]
                (do (cond
                      (deletion-model/registered? conn :file id) nil
                      (nil? previous-deleted-at)
                      (deletion-model/record cfg :file id)
                      :else (deletion-order/submit-delete cfg :file id deleted-at))
                    (conj acc id))
                acc))
            #{}
            files)))

(sv/defmethod ::permanently-delete-team-files
  "Mark the specified files, and the given trashed projects
  (`project-ids`), to be deleted immediatelly on the specified team.
  The team-id on params will be used to filter and check delete
  permissions on team: edition, or a read-only owner (see
  `app.rpc.permissions/make-deletion-predicate-fn`)."

  {::doc/added "2.13"
   ::doc/changes [["3.0" "Add optional :project-ids param"]]
   ::sm/params schema:permanently-delete-team-files}

  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id team-id] :as params}]
  (teams/check-delete-permissions pool profile-id team-id)
  (sse/response #(db/tx-run! cfg permanently-delete-team-files params)))

;; --- MUTATION COMMAND: restore-files-immediatelly

(def ^:private sql:restore-files
  "UPDATE file SET deleted_at = null, has_media_trimmed = false
    WHERE id = ANY(?::uuid[])")

(def ^:private sql:restore-file-changes
  "UPDATE file_change AS fc
      SET deleted_at = NULL, updated_at = now()
     FROM file AS f JOIN project AS p ON p.id = f.project_id
    WHERE f.id = ANY(?::uuid[])
      AND fc.file_id = f.id
      AND fc.deleted_at = COALESCE(f.deleted_at, p.deleted_at)")

(def ^:private sql:restore-file-data
  "UPDATE file_data AS fd
      SET deleted_at = NULL
     FROM file AS f JOIN project AS p ON p.id = f.project_id
    WHERE f.id = ANY(?::uuid[])
      AND fd.file_id = f.id
      AND fd.deleted_at = COALESCE(f.deleted_at, p.deleted_at)")

(def ^:private sql:restore-file-media-objects
  "UPDATE file_media_object AS child SET deleted_at = null
     FROM file AS f JOIN project AS p ON p.id = f.project_id
    WHERE f.id = ANY(?::uuid[]) AND child.file_id = f.id
      AND child.deleted_at = COALESCE(f.deleted_at, p.deleted_at)")

(def ^:private sql:restore-file-thumbnails
  "UPDATE file_thumbnail AS child SET deleted_at = null
     FROM file AS f JOIN project AS p ON p.id = f.project_id
    WHERE f.id = ANY(?::uuid[]) AND child.file_id = f.id
      AND child.deleted_at = COALESCE(f.deleted_at, p.deleted_at)")

(def ^:private sql:restore-file-tagged-object-thumbnails
  "UPDATE file_tagged_object_thumbnail AS child SET deleted_at = null
     FROM file AS f JOIN project AS p ON p.id = f.project_id
    WHERE f.id = ANY(?::uuid[]) AND child.file_id = f.id
      AND child.deleted_at = COALESCE(f.deleted_at, p.deleted_at)")

(def ^:private sql:restore-storage-objects
  ;; Collect referenced storage ids first (UUID set), then join by PK.
  ;; `file_data` points at its object with the `storage_object_id` column, so
  ;; the reference is already a uuid and no JSON cast is needed.
  "WITH ids AS (SELECT unnest(?::uuid[]) AS file_id),
        refs AS (
          SELECT unnest(?::uuid[]) AS id
          UNION
          SELECT fmo.media_id AS id
            FROM file_media_object AS fmo
            JOIN ids ON (ids.file_id = fmo.file_id)
           WHERE fmo.deleted_at IS NULL
             AND fmo.media_id IS NOT NULL
          UNION
          SELECT fmo.thumbnail_id
            FROM file_media_object AS fmo
            JOIN ids ON (ids.file_id = fmo.file_id)
           WHERE fmo.deleted_at IS NULL
             AND fmo.thumbnail_id IS NOT NULL
          UNION
          SELECT ft.media_id
            FROM file_thumbnail AS ft
            JOIN ids ON (ids.file_id = ft.file_id)
           WHERE ft.deleted_at IS NULL
             AND ft.media_id IS NOT NULL
          UNION
          SELECT fot.media_id
            FROM file_tagged_object_thumbnail AS fot
            JOIN ids ON (ids.file_id = fot.file_id)
           WHERE fot.deleted_at IS NULL
             AND fot.media_id IS NOT NULL
          UNION
           SELECT fd.storage_object_id
             FROM file_data AS fd
             JOIN ids ON (ids.file_id = fd.file_id)
            WHERE fd.deleted_at IS NULL
              AND fd.storage_object_id IS NOT NULL
              AND (fd.type NOT IN ('snapshot', 'revision')
                   OR NOT EXISTS (SELECT 1 FROM file_change AS fc
                                   WHERE fc.file_id = fd.file_id AND fc.id = fd.id
                                     AND fc.deleted_at IS NOT NULL))
        ),
        locked AS (
          SELECT so.id
            FROM storage_object AS so
            JOIN refs ON refs.id = so.id
           WHERE so.deleted_at IS NOT NULL
           ORDER BY so.id
           FOR UPDATE OF so
        )
   UPDATE storage_object AS so
       SET deleted_at = null
      FROM locked
     WHERE so.id = locked.id")

(defn- restore-files
  [conn file-ids]
  (let [file-ids (db/create-array conn "uuid" file-ids)]
    ;; Match snapshot deletion's lock order and keep the deadline until all
    ;; descendant marks have been compared with it.
    (db/exec-one! conn [sql:restore-file-changes file-ids])
    (db/exec-one! conn [sql:restore-file-data file-ids])
    (db/exec-one! conn [sql:restore-file-media-objects file-ids])
    (db/exec-one! conn [sql:restore-file-thumbnails file-ids])
    (db/exec-one! conn [sql:restore-file-tagged-object-thumbnails file-ids])
    (db/exec-one! conn ["DELETE FROM object_deletion_order AS d
                         USING file AS f
                         WHERE d.object_type = 'file' AND d.object_id = f.id
                           AND f.id = ANY(?::uuid[]) AND f.deleted_at IS NOT NULL" file-ids])
    (db/exec-one! conn [sql:restore-files file-ids])))

(defn- restore-root-file-marks
  [conn file-ids deadline]
  ;; Equality is a compatibility heuristic, not proof of ancestry: it can
  ;; also clear an independent mark that happens to have the same deadline.
  (let [ids (db/create-array conn "uuid" file-ids)]
    ;; Snapshot deletion and file purge lock metadata before payloads.
    (db/exec-one! conn ["UPDATE file_change SET deleted_at = NULL, updated_at = now()
                         WHERE file_id = ANY(?::uuid[]) AND deleted_at = ?" ids deadline])
    (db/exec-one! conn ["UPDATE file_data SET deleted_at = NULL
                         WHERE file_id = ANY(?::uuid[]) AND deleted_at = ?" ids deadline])
    (db/exec-one! conn ["UPDATE file_media_object SET deleted_at = NULL
                         WHERE file_id = ANY(?::uuid[]) AND deleted_at = ?" ids deadline])
    (db/exec-one! conn ["UPDATE file_thumbnail SET deleted_at = NULL
                         WHERE file_id = ANY(?::uuid[]) AND deleted_at = ?" ids deadline])
    (db/exec-one! conn ["UPDATE file_tagged_object_thumbnail SET deleted_at = NULL
                         WHERE file_id = ANY(?::uuid[]) AND deleted_at = ?" ids deadline])
    (db/exec-one! conn ["DELETE FROM root_only_deletion_marker
                         WHERE object_type = 'file' AND object_id = ANY(?::uuid[])
                           AND EXISTS (SELECT 1 FROM file WHERE id = object_id AND deleted_at = ?)"
                        ids deadline])
    (db/exec-one! conn ["DELETE FROM object_deletion_order AS d
                         USING file AS f
                         WHERE d.object_type = 'file' AND d.object_id = f.id
                           AND f.id = ANY(?::uuid[]) AND f.deleted_at = ?" ids deadline])
    (db/exec-one! conn ["UPDATE file SET deleted_at = NULL, has_media_trimmed = false
                         WHERE id = ANY(?::uuid[]) AND deleted_at = ?" ids deadline])))

(defn- restore-matching-file-groups
  [conn groups]
  (doseq [[deadline file-ids] groups]
    (restore-root-file-marks conn file-ids deadline)))

(defn restore-matching-file-marks
  "Clear file and descendant marks equal to deadline and revive live storage
  references. The caller must select authorized files, stop at independently
  marked branches, and lock their hierarchy and file rows before calling.
  Pass all file IDs and additional live storage references in one call to
  lock storage objects in UUID order."
  ([conn file-ids deadline]
   (restore-matching-file-marks conn file-ids deadline []))
  ([conn file-ids deadline storage-ids]
   (when (seq file-ids)
     (restore-matching-file-groups conn [[deadline file-ids]]))
   (when (or (seq file-ids) (seq storage-ids))
     (db/exec-one! conn [sql:restore-storage-objects
                         (db/create-array conn "uuid" file-ids)
                         (db/create-array conn "uuid" storage-ids)]))))

(defn- restore-root-marks
  [conn project-ids file-ids]
  (let [projects (db/create-array conn "uuid" project-ids)
        files    (db/create-array conn "uuid" file-ids)
        rows     (db/exec! conn ["SELECT f.id, CASE WHEN p.id = ANY(?::uuid[])
                                                      THEN p.deleted_at ELSE f.deleted_at END AS deadline
                                    FROM file AS f JOIN project AS p ON p.id = f.project_id
                                   WHERE (p.id = ANY(?::uuid[]) AND p.deleted_at IS NOT NULL
                                          AND (f.deleted_at IS NULL OR f.deleted_at = p.deleted_at))
                                      OR f.id = ANY(?::uuid[])
                                   ORDER BY f.id FOR UPDATE OF f NOWAIT"
                                 projects projects files])]
    (restore-matching-file-groups
     conn
     (->> rows
          (filter :deadline)
          (group-by :deadline)
          (sort-by key)
          (mapv (fn [[deadline group]] [deadline (mapv :id group)]))))
    (mapv :id rows)))

(def ^:private sql:restore-projects
  "UPDATE project SET deleted_at = null WHERE id = ANY(?::uuid[])")

(defn- restore-projects
  [conn project-ids]
  (let [project-ids (db/create-array conn "uuid" project-ids)]
    (db/exec-one! conn ["DELETE FROM object_deletion_order AS d
                         USING project AS p
                         WHERE d.object_type = 'project' AND d.object_id = p.id
                           AND p.id = ANY(?::uuid[]) AND p.deleted_at IS NOT NULL" project-ids])
    (->> (db/exec-one! conn [sql:restore-projects project-ids])
         (db/get-update-count))))

(def ^:private sql:restore-scope
  "SELECT f.id, f.project_id, f.deleted_at AS file_deleted_at,
          p.deleted_at AS project_deleted_at,
          fo.generation AS file_generation, po.generation AS project_generation,
          (SELECT marker_id FROM root_only_deletion_marker
            WHERE object_type = 'file' AND object_id = f.id) AS file_marker_id,
          (SELECT marker_id FROM root_only_deletion_marker
            WHERE object_type = 'project' AND object_id = p.id) AS project_marker_id
     FROM file AS f
     JOIN project AS p ON p.id = f.project_id
     JOIN team AS t ON t.id = p.team_id
     LEFT JOIN object_deletion_order AS fo ON fo.object_type = 'file' AND fo.object_id = f.id
     LEFT JOIN object_deletion_order AS po ON po.object_type = 'project' AND po.object_id = p.id
    WHERE t.id = ? AND t.deleted_at IS NULL AND f.id = ANY(?)
    ORDER BY f.id")

(def ^:private sql:lock-restore-scope
  (str sql:restore-scope
       " FOR UPDATE OF f NOWAIT FOR UPDATE OF p NOWAIT FOR SHARE OF t NOWAIT"))

(def ^:private sql:lock-restore-order-projects
  "SELECT p.id FROM project AS p
     JOIN team AS t ON t.id = p.team_id
    WHERE t.id = ? AND t.deleted_at IS NULL
      AND EXISTS (SELECT 1 FROM file AS f
                   WHERE f.project_id = p.id AND f.id = ANY(?::uuid[]))
    ORDER BY p.id
      FOR UPDATE OF p NOWAIT")

(defn- get-restore-scope
  [{:keys [::db/conn]} team-id file-ids]
  (mapv #(merge {:file-marker-id nil :project-marker-id nil} %)
        (db/exec! conn [sql:restore-scope team-id (db/create-array conn "uuid" file-ids)])))

(defn- lock-restore-scope
  [conn team-id ids]
  (lifecycle/lock-live-team conn team-id)
  (db/exec! conn [sql:lock-restore-order-projects team-id ids])
  (let [locked  (lifecycle/lock-rows db/exec! conn [sql:lock-restore-scope team-id ids])
        current (db/exec! conn [sql:restore-scope team-id ids])]
    (when-not (= locked current)
      (ex/raise :type :validation
                :code :restore-scope-changed
                :hint "the selected files or their deletion order changed"))
    current))

(defn- check-restore-deadlines
  [_conn scope]
  (deadlines/check-restore-deadlines
   (ct/now)
   (mapcat (fn [{:keys [file-deleted-at project-deleted-at]}]
             (cond-> [project-deleted-at]
               (not (and file-deleted-at project-deleted-at
                         (not= file-deleted-at project-deleted-at)))
               (conj file-deleted-at)))
           scope)))

(defn- same-restore-scope?
  [expected current]
  (and (= (:id expected) (:id current))
       (= (:project-id expected) (:project-id current))
       (= (:file-marker-id expected) (:file-marker-id current))
       (= (:project-marker-id expected) (:project-marker-id current))
       (= (:project-deleted-at expected) (:project-deleted-at current))
       (= (:project-generation expected) (:project-generation current))
       (or (= ((juxt :file-deleted-at :file-generation) expected)
              ((juxt :file-deleted-at :file-generation) current))
           ;; A pending project cascade may have reached this file since
           ;; submission. It is still the same deletion we intend to undo.
           (and (nil? (:file-deleted-at expected))
                (some? (:project-deleted-at expected))
                (some? (:project-generation expected))
                (= (:project-generation expected) (:file-generation current))
                (= (:project-deleted-at expected) (:file-deleted-at current))))))

(def ^:private sql:keep-unselected-files-in-trash
  "WITH marked AS (
     UPDATE file AS f
        SET deleted_at = p.deleted_at
       FROM project AS p
      WHERE f.project_id = p.id
        AND p.id = ANY(?)
         AND p.deleted_at IS NOT NULL
         AND f.deleted_at IS NULL
        AND NOT (f.id = ANY(?))
      RETURNING f.id
   )
   INSERT INTO object_deletion_order
      (object_type, object_id, generation, root_type, root_id)
   SELECT 'file', id, ?, 'file', id FROM marked
   ON CONFLICT (object_type, object_id)
   DO UPDATE SET generation = EXCLUDED.generation,
                 root_type = EXCLUDED.root_type,
                 root_id = EXCLUDED.root_id,
                 propagated_at = NULL")

(defn- keep-unselected-files-in-trash
  [{:keys [::db/conn] :as cfg} project-ids file-ids generation]
  ;; Reopening the project must not revive the other files. Give the newly
  ;; marked files independent orders. One follow-up job streams their
  ;; work instead of admitting one queue row per file in the restore.
  (when (pos? (db/get-update-count
               (db/exec-one! conn [sql:keep-unselected-files-in-trash project-ids file-ids generation])))
    (jobs/submit cfg {::jobs/name :propagate-restore-file-deletions
                      ::jobs/params {:generation generation}})))

(defn- restore-selection
  [{:keys [::db/conn] :as cfg} scope generation]
  (let [scope         (filterv #(or (:file-deleted-at %) (:project-deleted-at %)) scope)
        projects      (into #{} (map :project-id) scope)
        root-projects (into #{} (filter #(deletion-model/registered? conn :project %)) projects)
        legacy-projects (reduce disj projects root-projects)
        selected      (into #{} (map :id) scope)
        restorable    (filterv #(or (nil? (:project-deleted-at %))
                                    (nil? (:file-deleted-at %))
                                    (= (:file-deleted-at %) (:project-deleted-at %)))
                               scope)
        file-ids      (into #{} (map :id) restorable)
        mutable-files (into #{} (comp (remove #(contains? root-projects (:project-id %)))
                                      (map :id))
                            restorable)
        root-files    (into #{} (filter #(deletion-model/registered? conn :file %)) mutable-files)
        legacy-files  (reduce disj mutable-files root-files)]
    (when (and generation (seq legacy-projects))
      (keep-unselected-files-in-trash cfg
                                      (db/create-array conn "uuid" legacy-projects)
                                      (db/create-array conn "uuid" selected)
                                      generation))
    (when (and (nil? generation) (seq legacy-projects))
      (let [siblings (db/exec! conn ["SELECT f.id, p.deleted_at
                                       FROM file AS f
                                       JOIN project AS p ON p.id = f.project_id
                                      WHERE p.id = ANY(?::uuid[])
                                        AND p.deleted_at IS NOT NULL
                                        AND f.deleted_at IS NULL
                                        AND NOT (f.id = ANY(?::uuid[]))
                                      ORDER BY f.project_id, f.id
                                        FOR UPDATE OF f"
                                     (db/create-array conn "uuid" legacy-projects)
                                     (db/create-array conn "uuid" selected)])]
        (doseq [{:keys [id deleted-at]} siblings]
          (schedule-file-deletion cfg id deleted-at))))
    (when (seq legacy-files)
      (restore-files conn legacy-files))
    (let [root-ids (when (or (seq root-projects) (seq root-files))
                     (restore-root-marks conn root-projects root-files))
          ids      (into (vec legacy-files) root-ids)]
      ;; Lock all referenced storage objects together in UUID order.
      (when (seq ids)
        (db/exec-one! conn [sql:restore-storage-objects
                            (db/create-array conn "uuid" ids)
                            (db/create-array conn "uuid" [])])))
    (when (seq legacy-projects)
      (restore-projects conn legacy-projects))
    (when (seq root-projects)
      (restore-projects conn root-projects))
    (doseq [id root-projects]
      (deletion-model/forget conn :project id))
    file-ids))

(defn apply-restore-order
  "Recheck a queued restore and restore the selection in the caller's
   transaction. Leave any necessary new sibling orders in the same commit."
  [{:keys [::db/conn] :as cfg} job-id {:keys [profile-id team-id selection]}]
  (let [file-ids (into #{} (map :id) selection)
        ids      (db/create-array conn "uuid" file-ids)
        current  (lock-restore-scope conn team-id ids)]
    (teams/check-edition-permissions! conn profile-id team-id)
    (check-restore-deadlines conn current)
    (when-not (and (= (count selection) (count current))
                   (every? true? (map same-restore-scope? selection current)))
      (ex/raise :type :validation
                :code :restore-scope-changed
                :hint "the selected files or their deletion order changed"))
    (if (seq file-ids)
      (restore-selection cfg current job-id)
      #{})))

(defn- restore-deleted-team-files
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id team-id ids]}]
  (teams/check-edition-permissions! conn profile-id team-id)
  (let [scope (lock-restore-scope conn team-id (db/create-array conn "uuid" ids))
        files (into #{} (map :id) scope)]
    (if (seq files)
      (do
        (teams/check-edition-permissions! conn profile-id team-id)
        (check-restore-deadlines conn scope)
        (let [restored (restore-selection cfg scope nil)]
          (doseq [[index id] (map-indexed vector (filter restored (map :id scope)))]
            (events/tap :progress {:file-id id :index (inc index) :total (count ids)}))
          restored))
      #{})))

(def ^:private schema:restore-deleted-team-files
  [:map {:title "restore-deleted-team-files"}
   [:team-id ::sm/uuid]
   [:ids [::sm/set ::sm/uuid]]])

(defn- submit-restore-order
  [cfg profile-id team-id ids]
  (db/tx-run! cfg
              (fn [cfg]
                (teams/check-edition-permissions! cfg profile-id team-id)
                (jobs/submit cfg {::jobs/name :restore-deleted-team-files
                                  ::jobs/params {:profile-id profile-id
                                                 :team-id team-id
                                                 :selection (get-restore-scope cfg team-id ids)}}))))

(defn- await-restore-result
  [cfg job-id total]
  (let [elapsed (ct/tpoint)]
    (loop []
      (let [{:keys [status result error]} (jobs/get-job cfg job-id)]
        (case status
          "completed"
          (do
            (doseq [[index id] (map-indexed vector result)]
              (events/tap :progress {:file-id id :index (inc index) :total total}))
            result)

          ("new" "scheduled" "running" "retry")
          (if (< (inst-ms (elapsed)) 120000)
            (do (px/sleep 500) (recur))
            (ex/raise :type :conflict
                      :code :restore-still-running
                      :hint "the restore is still running"))

          (case (:code (jobs/decode-job-error error))
            :object-not-found (ex/raise :type :not-found :code :object-not-found)
            :restore-scope-changed (ex/raise :type :validation :code :restore-scope-changed)
            :restore-deadline-expired (deadlines/raise-restore-expired)
            (ex/raise :type :internal :code :restore-job-failed :hint "the restore did not complete")))))))

(sv/defmethod ::restore-deleted-team-files
  "Restores the specified files and their projects on the team. A root-only
  project also clears descendant marks matching its deletion deadline.
  Rejects the selection if an object being restored has reached its deadline."
  {::doc/added "2.13"
   ::sse/stream? true
   ::sm/params schema:restore-deleted-team-files}
  [cfg {:keys [::rpc/profile-id team-id ids] :as params}]
  (if (deletion-order/enabled?)
    (try
      (let [job (submit-restore-order cfg profile-id team-id ids)]
        (sse/response #(await-restore-result cfg job (count ids))))
      (catch clojure.lang.ExceptionInfo cause
        (sse/response #(throw cause))))
    (sse/response #(db/tx-run! cfg restore-deleted-team-files params))))
