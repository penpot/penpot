;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.file-snapshots
  (:refer-clojure :exclude [update])
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.migrations :as fmg]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as-alias sql]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-migrations :as fmigr]
   [app.rpc.notifications :as ntf]
   [app.storage :as sto]
   [app.storage.impl :as-alias stimpl]
   [app.util.blob :as blob]
   [cuerdas.core :as str]))

(def sql:snapshots
  "SELECT c.id,
          c.label,
          c.created_at,
          c.updated_at AS modified_at,
          c.deleted_at,
          c.profile_id,
          c.created_by,
          c.locked_by,
          c.revn,
          c.features,
          c.migrations,
          c.version,
          c.file_id,
          c.data AS legacy_data,
          fd.data AS data,
          coalesce(fd.backend, 'legacy-db') AS backend,
          fd.metadata AS metadata,
          fd.storage_object_id AS storage_object_id
     FROM file_change AS c
     LEFT JOIN file_data AS fd ON (fd.file_id = c.file_id
                                   AND fd.id = c.id
                                   AND fd.type = 'snapshot')
    WHERE c.kind = 1")

(def ^:private sql:file-snapshots
  (str sql:snapshots " AND c.file_id = ?"))

(def ^:private sql:main-snapshots
  (str sql:file-snapshots " AND c.branch_id = ?"))

(defn- make-main-snapshot-key
  [file-id id]
  {:file-id file-id :id id :branch-id uuid/zero})

;; `:migrations` is an ordered set everywhere (see `common.types.file`),
;; and `need-migration?`/`migrate` use set semantics on it: the pgarray
;; must never surface as a vector, where `contains?`/`set/difference`
;; would compare indexes instead of names.
(defn- decode-migrations
  [value]
  (into (d/ordered-set) (db/decode-pgarray value [])))

(defn- decode-snapshot
  [snapshot]
  (some-> snapshot
          (-> (d/update-when :metadata fdata/decode-metadata)
              (d/update-when :migrations decode-migrations)
              (d/update-when :features db/decode-pgarray #{}))))

(def ^:private sql:get-minimal-file
  ;; `fd.storage_object_id` is load-bearing: `restore` hands this map to
  ;; `update-file!` so the previous main object is touched before the row is
  ;; replaced. Removing it would leave the old blob unreclaimed with no error.
  "SELECT f.id,
          f.revn,
          f.vern,
          f.is_shared,
          f.modified_at,
          f.deleted_at,
          fd.backend AS backend,
          fd.metadata AS metadata,
          fd.storage_object_id AS storage_object_id
     FROM file AS f
     LEFT JOIN file_data AS fd ON (fd.file_id = f.id AND fd.id = f.id)
    WHERE f.id = ?")

(def ^:private sql:snapshot-columns
  "c.id,
   c.label,
   c.revn,
   c.created_at,
   c.modified_at,
   c.deleted_at,
   c.profile_id,
   c.created_by,
   c.locked_by,
   c.features,
   c.metadata,
   c.migrations,
   c.version,
   c.file_id")

(def ^:private sql:snapshot-visible
  "CASE WHEN c.created_by = 'user'
        THEN c.deleted_at IS NULL
        WHEN c.created_by = 'system'
        THEN c.deleted_at IS NULL OR c.deleted_at >= ?::timestamptz
   END")

(def ^:private sql:get-snapshot-without-data
  (str "WITH snapshots AS (" sql:main-snapshots ")"
       "SELECT " sql:snapshot-columns
       " FROM snapshots AS c
         WHERE c.id = ?
           AND " sql:snapshot-visible))

(defn get-minimal-snapshot
  "Get the minimal snapshot info (without the data blob) on the default
  branch. Filtering by `file_id` lets the planner prune partitions.
  Raises `:snapshot-not-found` when there is no matching snapshot."
  [cfg file-id snapshot-id]
  (let [now (ct/now)]
    (or (-> (db/get-with-sql cfg [sql:get-snapshot-without-data file-id uuid/zero snapshot-id now]
                             {::db/remove-deleted false
                              ::db/throw-if-not-exists false})
            (decode-snapshot))
        (ex/raise :type :not-found
                  :code :snapshot-not-found
                  :hint "unable to find snapshot with the provided id"
                  :snapshot-id snapshot-id
                  :file-id file-id))))

(def ^:private sql:get-snapshot
  (str sql:main-snapshots
       " AND c.id = ?
          AND ((" sql:snapshot-visible ")
                OR (? AND c.created_by = 'admin'
                      AND (c.deleted_at IS NULL OR c.deleted_at >= ?::timestamptz)))"))

(defn- load-snapshot
  [cfg file-id snapshot-id now include-legacy-admin?]
  (some->> (db/get-with-sql cfg [sql:get-snapshot file-id uuid/zero snapshot-id now include-legacy-admin? now]
                            {::db/remove-deleted false
                             ::db/throw-if-not-exists false})
           (decode-snapshot)
           (fdata/resolve-file-data cfg)
           (fdata/decode-file-data cfg)
           (bfc/file->response)))

(defn get-snapshot
  "Get a fully decoded default-branch snapshot for read-only preview or restoration.
  Returns the snapshot map with decoded :data field, or nil when the file has
  no snapshot with that id. The internal storage pointer of the row is not
  part of the result."
  [cfg file-id snapshot-id]
  (load-snapshot cfg file-id snapshot-id (ct/now) false))

(def ^:private sql:get-visible-snapshots
  (str "WITH "
       "snapshots1 AS ( " sql:main-snapshots "),"
       "snapshots2 AS (
          SELECT c.id,
                 c.label,
                 c.revn,
                 c.version,
                 c.created_at,
                 c.modified_at,
                 c.created_by,
                 c.locked_by,
                 c.profile_id,
                 c.deleted_at
            FROM snapshots1 AS c
           ORDER BY c.created_at DESC
       ), snapshots3 AS (
          (SELECT * FROM snapshots2
            WHERE created_by = 'system'
              AND (deleted_at IS NULL OR
                   deleted_at >= ?::timestamptz)
            LIMIT 500)
          UNION ALL
          (SELECT * FROM snapshots2
            WHERE created_by = 'user'
              AND deleted_at IS NULL
            LIMIT 500)
       )
       SELECT * FROM snapshots3;"))

(defn get-visible-snapshots
  "List visible default-branch snapshots for the API, with limited fields
  and a separate limit for user and system versions."
  [cfg file-id]
  (let [now (ct/now)]
    (->> (db/exec! cfg [sql:get-visible-snapshots file-id uuid/zero now])
         (mapv decode-snapshot))))

(def ^:private schema:decoded-file
  [:map {:title "DecodedFile"}
   [:id ::sm/uuid]
   [:revn :int]
   [:vern ::sm/safe-int]
   [:data :map]
   [:version :int]
   [:features ::cfeat/features]
   [:migrations [::sm/set :string]]])

(def ^:private schema:snapshot
  [:map {:title "Snapshot"}
   [:id ::sm/uuid]
   [:revn [::sm/int {:min 0}]]
   [:version [::sm/int {:min 0}]]
   [:features ::cfeat/features]
   [:migrations [::sm/set ::sm/text]]
   [:profile-id {:optional true} ::sm/uuid]
   [:label ::sm/text]
   [:file-id ::sm/uuid]
   [:created-by [:enum "system" "user" "admin"]]
   [:deleted-at {:optional true} ::ct/inst]
   [:modified-at ::ct/inst]
   [:created-at ::ct/inst]])

(def ^:private check-snapshot
  (sm/check-fn schema:snapshot))

(def ^:private check-decoded-file
  (sm/check-fn schema:decoded-file))

(defn- generate-snapshot-label
  []
  (let [ts (-> (ct/now)
               (ct/format-inst)
               (str/replace #"[T:\.]" "-")
               (str/rtrim "Z"))]
    (str "snapshot-" ts)))

(def ^:private schema:create-params
  [:map {:title "SnapshotCreateParams"}
   [:profile-id {:optional true} [:maybe ::sm/uuid]]
   [:created-by {:optional true} [:enum "user" "system" "admin"]]
   [:label {:optional true} ::sm/text]
   [:session-id {:optional true} ::sm/uuid]
   [:modified-at {:optional true} ::ct/inst]
   [:deleted-at {:optional true} ::ct/inst]])

(def ^:private check-create-params
  (sm/check-fn schema:create-params))

(defn- persist-snapshot
  "Write a snapshot and its encoded document in the caller's transaction."
  [cfg snapshot bytes]
  (let [{:keys [id file-id created-at modified-at]} snapshot]
    (db/insert! cfg :file-change
                (-> snapshot
                    (clojure.core/update :features into-array)
                    (clojure.core/update :migrations into-array)
                    (assoc :branch-id uuid/zero
                           :kind fchanges/snapshot-kind
                           :updated-at modified-at)
                    (dissoc :modified-at))
                {::db/return-keys false})
    (fdata/upsert! cfg {:id id
                        :file-id file-id
                        :type "snapshot"
                        :storage-object-id nil
                        :data bytes
                        :created-at created-at})))

(defn- insert-snapshot
  [cfg file {:keys [label created-by deleted-at profile-id session-id]}]
  (let [snapshot-id (uuid/next)

        created-at
        (ct/now)

        label
        (or label (generate-snapshot-label))

        snapshot
        (cond-> {:id snapshot-id
                 :revn (:revn file)
                 :version (:version file)
                 :file-id (:id file)
                 :features (:features file)
                 :migrations (:migrations file)
                 :label label
                 :created-at created-at
                 :modified-at created-at
                 :created-by created-by}

          deleted-at
          (assoc :deleted-at deleted-at)

          profile-id
          (assoc :profile-id profile-id)

          :always
          (check-snapshot))]

    (persist-snapshot cfg (assoc snapshot :session-id session-id)
                      (blob/encode (:data file)))

    (assoc snapshot :snapshot-result :created)))

(defn- set-replay-base
  "Advance the branch's replay base, not its head."
  [cfg {:keys [id revn vern]}]
  (let [result (db/update! cfg :file-branch
                           {:replay-base-revn revn :replay-base-vern vern}
                           {:file-id id :id uuid/zero}
                           {::db/return-keys false})]
    (when-not (= 1 (db/get-update-count result))
      (ex/raise :type :internal :code :missing-file-branch
                :hint "cannot record a base without a default branch"
                :file-id id))))

(defn- record-base
  "Record the installed state with a metadata-only revision.
  The caller owns the transaction and the lock on the installed file."
  [cfg {:keys [id revn vern version features migrations] :as file} snapshot-id
   {:keys [revision-id created-at profile-id session-id]}]
  (let [revision-id (or revision-id (uuid/next))
        created-at  (or created-at (ct/now))]
    (db/insert! cfg :file-change
                {:id revision-id
                 :file-id id
                 :branch-id uuid/zero
                 :kind fchanges/revision-kind
                 :revn revn
                 :vern vern
                 :version version
                 :features (into-array features)
                 :migrations (into-array migrations)
                 :created-at created-at
                 :updated-at created-at
                 :profile-id profile-id
                 :session-id session-id
                 :base-source-change-id snapshot-id}
                {::db/return-keys false})
    (fdata/upsert! cfg {:id revision-id
                        :file-id id
                        :type "revision"
                        :backend "db"
                        :storage-object-id nil
                        :created-at created-at})
    (set-replay-base cfg file)
    nil))

(defn- persist-base-snapshot
  [cfg {:keys [id revn data version features migrations]} created-at]
  (let [snapshot-id (uuid/next)]
    (persist-snapshot cfg {:id snapshot-id
                           :file-id id
                           :revn revn
                           :version version
                           :features features
                           :migrations migrations
                           :label (str "internal/snapshot/" revn)
                           :created-at created-at
                           :modified-at created-at
                           :created-by "system"}
                      data)
    snapshot-id))

(defn record-current-base
  "Snapshot the final stored state without decoding it or running migrations.
  The caller holds the file lock (or has just inserted it) and owns the transaction."
  [cfg file-id params]
  (let [file        (bfc/get-file cfg file-id :decode? false :migrate? false)
        created-at  (or (:created-at params) (ct/now))
        snapshot-id (persist-base-snapshot cfg file created-at)]
    (record-base cfg file snapshot-id (assoc params :created-at created-at))))

(defn- can-adopt-base?
  "Check the new snapshot slot under the file lock. Expired and marked
  snapshots still occupy the slot until physically deleted."
  [cfg file-id revn]
  (and (nil? (:replay-base-revn
              (db/get* cfg :file-branch {:file-id file-id :id uuid/zero}
                       {::db/remove-deleted false ::sql/columns [:replay-base-revn]})))
       (nil? (db/get* cfg :file-change
                      {:file-id file-id :branch-id uuid/zero
                       :kind fchanges/snapshot-kind :revn revn}
                      {::db/remove-deleted false ::sql/columns [:id]}))))

(defn adopt-current-base
  "After the main write, retain its exact stored state if the file has no
  base and the snapshot slot is available. The caller keeps the file lock
  and links this snapshot to the ordinary edit revision in the same transaction."
  [cfg {:keys [id revn]} created-at]
  (when (can-adopt-base? cfg id revn)
    (let [file        (bfc/get-file cfg id :decode? false :migrate? false)
          snapshot-id (persist-base-snapshot cfg file created-at)]
      (set-replay-base cfg file)
      snapshot-id)))

(def ^:private sql:revision-snapshots
  "SELECT id
     FROM file_change
    WHERE file_id = ? AND branch_id = ? AND revn = ?
      AND kind = 1
    ORDER BY id
    LIMIT 2
      FOR UPDATE")

(def ^:private sql:lock-snapshot-payload
  "SELECT deleted_at FROM file_data
    WHERE file_id = ? AND id = ? AND type = 'snapshot'
      FOR UPDATE")

(defn- snapshot-migrations
  [snapshot]
  (or (:migrations snapshot)
      (fmg/generate-migrations-from-version 67)))

(defn- read-snapshot-candidate
  [read]
  (try
    (read)
    (catch clojure.lang.ExceptionInfo cause
      (when-not (contains? #{:fragment-not-found :missing-storage-object ::stimpl/object-bytes-not-found}
                           (:code (ex-data cause)))
        (throw cause)))))

(defn- get-equivalent-snapshot
  [cfg file id now]
  (let [file-id  (:id file)
        snapshot (read-snapshot-candidate #(load-snapshot cfg file-id id now true))]
    (when (and (map? (:data snapshot))
               (= (:version file) (:version snapshot))
               (= (:features file) (:features snapshot))
               (= (seq (:migrations file)) (seq (snapshot-migrations snapshot))))
      ;; A missing shared fragment must fail the live read, not be treated as
      ;; a missing candidate fragment.
      (let [live-data (:data (fdata/realize cfg file))
            saved-data (read-snapshot-candidate
                        #(:data (fdata/realize cfg (assoc snapshot :id file-id))))]
        (when (and (some? saved-data) (= live-data saved-data))
          snapshot)))))

(defn- snapshot-conflict
  [file]
  (ex/raise :type :validation
            :code :snapshot-version-conflict
            :hint "the revision already has a snapshot that cannot be reused"
            :file-id (:id file)
            :revn (:revn file)))

(defn- snapshot-info
  [snapshot result]
  (-> (select-keys snapshot [:id :file-id :revn :version :features :migrations
                             :label :created-at :modified-at :created-by
                             :profile-id :locked-by :deleted-at])
      (assoc :snapshot-result result)))

(defn- promote-snapshot
  [cfg {:keys [file-id id] :as snapshot} {:keys [label profile-id]}]
  (let [modified-at (ct/now)
        version     {:label (or label (generate-snapshot-label))
                     :created-by "user"
                     :profile-id profile-id
                     :deleted-at nil}]
    (db/update! cfg :file-change
                (assoc version :updated-at modified-at)
                (make-main-snapshot-key file-id id)
                {::db/return-keys false})
    (db/update! cfg :file-data
                {:deleted-at nil :modified-at modified-at}
                {:file-id file-id :id id :type "snapshot"}
                {::db/return-keys false})
    (snapshot-info (merge snapshot version {:modified-at modified-at}) :promoted)))

(defn- promotable-snapshot?
  "An automatic or legacy administrative snapshot eligible for promotion."
  [{:keys [created-by]}]
  (contains? #{"system" "admin"} created-by))

(defn- deadline-covers?
  [actual required]
  (or (nil? actual)
      (and required (ct/is-after-or-equal? actual required))))

(defn- reuse-snapshot
  [cfg file {:keys [id]} {:keys [created-by label deleted-at profile-id check-quota]}]
  (let [file-id  (:id file)
        now      (ct/now)
        ;; Candidate selection locks metadata before payload, as deletion does.
        payload  (db/exec-one! cfg [sql:lock-snapshot-payload file-id id])
        snapshot (when (deadline-covers? (:deleted-at payload) now)
                   (get-equivalent-snapshot cfg file id now))]
    (cond
      (nil? snapshot)
      (snapshot-conflict file)

      ;; A user version never changes owner or label.
      (= "user" (:created-by snapshot))
      (snapshot-info snapshot :existing)

      (and (= "user" created-by) (promotable-snapshot? snapshot))
      (do (check-quota)
          (promote-snapshot cfg snapshot {:label label
                                          :profile-id profile-id}))

      (and (= created-by (:created-by snapshot))
           (or (nil? label) (= label (:label snapshot)))
           (deadline-covers? (:deleted-at snapshot) deleted-at)
           (deadline-covers? (:deleted-at payload) deleted-at))
      (snapshot-info snapshot :existing)

      :else
      (snapshot-conflict file))))

(defn create
  "Save a snapshot of a decoded file on the default branch, or reuse its existing snapshot.
  Callers read the state under the file row lock in the same transaction."
  [cfg file & {:keys [created-by skip-existing check-quota]
               :or {created-by "system" check-quota (constantly nil)}
               :as params}]
  (let [params (check-create-params
                (cond-> (d/without-nils (assoc params :created-by created-by :check-quota check-quota))
                  (and (= "system" created-by) (nil? (:deleted-at params)))
                  (assoc :deleted-at (ct/in-future (cf/get-deletion-delay)))))
        file   (check-decoded-file file)]
    (db/tx-run! cfg
                (fn [cfg]
                  (let [[candidate extra] (db/exec! cfg [sql:revision-snapshots
                                                         (:id file) uuid/zero (:revn file)])]
                    (cond
                      (nil? candidate)
                      (do (check-quota)
                          (insert-snapshot cfg file params))

                      skip-existing
                      nil

                      extra
                      (snapshot-conflict file)

                      :else
                      (reuse-snapshot cfg file candidate params)))))))

(def ^:private schema:update-params
  [:map {:title "SnapshotUpdateParams"}
   [:id ::sm/uuid]
   [:file-id ::sm/uuid]
   [:label ::sm/text]
   [:modified-at {:optional true} ::ct/inst]])

(def ^:private check-update-params
  (sm/check-fn schema:update-params))

(defn update
  [cfg params]
  (let [{:keys [id file-id label modified-at]}
        (check-update-params params)

        modified-at
        (or modified-at (ct/now))

        ;; Keep the metadata → payload lock order used by promotion and deletion.
        updated? (-> (db/update! cfg :file-change
                                 {:label label
                                  :created-by "user"
                                  ;; The partition runbook uses updated_at as a watermark.
                                  :updated-at (ct/now)
                                  :deleted-at nil}
                                 (make-main-snapshot-key file-id id)
                                 {::db/return-keys false})
                     (db/get-update-count)
                     (pos?))]
    (when updated?
      (db/update! cfg :file-data
                  {:deleted-at nil
                   :modified-at modified-at}
                  {:file-id file-id
                   :id id
                   :type "snapshot"}
                  {::db/return-keys false}))
    updated?))

(defn restore
  "Restore a default-branch snapshot in the caller's transaction and return its new head.
  With `:with-version-info`, include the restored snapshot's notification fields.
  Register the team invalidation of a live shared library on that commit."
  [{:keys [::db/conn] :as cfg} file-id snapshot-id
   & {:keys [expected-revn with-version-info]}]
  (let [lock-sql (str sql:get-minimal-file " FOR UPDATE OF f SKIP LOCKED")
        row      (db/exec-one! conn [lock-sql file-id])]

    (when-not row
      (ex/raise :type :conflict
                :code :file-locked
                :hint "the file is currently locked by another operation, retry later"))

    (when (some? expected-revn)
      (when (:deleted-at row)
        (ex/raise :type :not-found
                  :code :object-not-found
                  :hint "database object not found"))
      (when (not= (:revn row) expected-revn)
        (ex/raise :type :validation
                  :code :file-modified
                  :hint "the file was modified during the restore process, please retry")))

    (let [file         (-> row
                           (dissoc :is-shared)
                           (d/update-when :metadata fdata/decode-metadata))
          current-vern (:vern row)
          vern         (if (= current-vern sm/max-safe-int)
                         sm/min-safe-int
                         (inc current-vern))

          ;; We reuse the main connection here for storage operations
          ;; becaue the main operations are touching and we need them
          ;; to be atomic with the current transaction
          storage
          (sto/resolve cfg ::db/reuse-conn true)

          snapshot
          (get-snapshot cfg file-id snapshot-id)]

      (when-not snapshot
        (ex/raise :type :not-found
                  :code :snapshot-not-found
                  :hint "unable to find snapshot with the provided id"
                  :snapshot-id snapshot-id
                  :file-id file-id))

      (when-not (:data snapshot)
        (ex/raise :type :internal
                  :code :snapshot-without-data
                  :hint "snapshot has no data"
                  :label (:label snapshot)
                  :file-id file-id))

      (let [;; If the snapshot has applied migrations stored, we reuse
            ;; them, if not, we take a safest set of migrations as
            ;; starting point. This is because, at the time of
            ;; implementing snapshots, migrations were not taken into
            ;; account so we need to make this backward compatible in
            ;; some way.
            migrations
            (snapshot-migrations snapshot)

            ;; For a team notice, keep the project in the same team until
            ;; commit. The lock on the file already protects its project ID.
            team-sql
            (str "SELECT t.id, t.features,
                         (p.deleted_at IS NULL AND t.deleted_at IS NULL) AS active
                    FROM team t
                    JOIN project p ON p.team_id = t.id
                    JOIN file f ON f.project_id = p.id
                   WHERE f.id = ?"
                 (when (:is-shared row) " FOR SHARE OF p"))

            team
            (-> (db/get-with-sql cfg [team-sql file-id])
                (clojure.core/update :features db/decode-pgarray #{})
                (clojure.core/update :features cfeat/migrate-legacy-features))

            ;; A snapshot can retain pointers after the team stops using them.
            pointer-enabled?
            (contains? (cfeat/get-team-enabled-features cf/flags team)
                       "fdata/pointer-map")

            file
            (-> file
                (clojure.core/update :revn inc)
                (assoc :migrations migrations)
                (assoc :data (:data snapshot))
                (assoc :vern vern)
                (assoc :version (:version snapshot))
                (assoc :has-media-trimmed false)
                (assoc :modified-at (:modified-at snapshot))
                (assoc :features (:features snapshot)))

            file
            (if pointer-enabled?
              file
              (-> (fdata/realize-pointers cfg file)
                  (clojure.core/update :features disj "fdata/pointer-map" "storage/pointer-map")))]

        (l/dbg :hint "restoring snapshot"
               :file-id (str file-id)
               :label (:label snapshot)
               :snapshot-id (str (:id snapshot)))

        ;; In the same way, on reseting the file data, we need to restore
        ;; the applied migrations on the moment of taking the snapshot.
        ;; The snapshot data may hold shared pointer-mapped pages; the
        ;; loader stays bound while persisting so any page the encode
        ;; path does load keeps working (`enable-objects-map` skips the
        ;; unloaded ones).
        (fdata/with-pointers cfg
          (bfc/update-file! cfg file ::bfc/reset-migrations? true))

        (record-base cfg (fmigr/resolve-applied-migrations cfg file) snapshot-id nil)

        ;; FIXME: this should be separated functions, we should not have
        ;; inline sql here.

        ;; clean object thumbnails
        (let [sql (str "update file_tagged_object_thumbnail "
                       "   set deleted_at = now() "
                       " where file_id=? returning media_id")
              res (db/exec! conn [sql file-id])]
          (doseq [media-id (into #{} (keep :media-id) res)]
            (sto/touch-object! storage media-id)))

        ;; clean file thumbnails
        (let [sql (str "update file_thumbnail "
                       "   set deleted_at = now() "
                       " where file_id=? returning media_id")
              res (db/exec! conn [sql file-id])]
          (doseq [media-id (into #{} (keep :media-id) res)]
            (sto/touch-object! storage media-id)))

        (when (and (:is-shared row)
                   (nil? (:deleted-at row))
                   (:active team))
          (ntf/notify-change cfg (assoc file :team-id (:id team)) nil
                             {:type :library-restored
                              :file-id file-id
                              :revn (:revn file)
                              :vern vern}))

        (cond-> (select-keys file [:revn :vern])
          with-version-info (merge (select-keys snapshot [:created-at :created-by :label])))))))

(defn delete
  [cfg & {:keys [id file-id deleted-at]}]
  (assert (uuid? id) "missing id")
  (assert (uuid? file-id) "missing file-id")
  (assert (ct/inst? deleted-at) "missing deleted-at")

  (-> (db/update! cfg :file-change
                  {:deleted-at deleted-at
                   :updated-at (ct/now)}
                  (make-main-snapshot-key file-id id)
                  {::db/return-keys false})
      (db/get-update-count)
      (pos?)))

(defn lock-by
  [conn file-id id profile-id]
  (assert (uuid? file-id) "missing file-id")
  (assert (uuid? id) "missing id")
  (-> (db/update! conn :file-change
                  {:locked-by profile-id
                   :updated-at (ct/now)}
                  (make-main-snapshot-key file-id id)
                  {::db/return-keys false})
      (db/get-update-count)
      (pos?)))

(defn unlock
  [conn file-id id]
  (assert (uuid? file-id) "missing file-id")
  (assert (uuid? id) "missing id")
  (-> (db/update! conn :file-change
                  {:locked-by nil
                   :updated-at (ct/now)}
                  (make-main-snapshot-key file-id id)
                  {::db/return-keys false})
      (db/get-update-count)
      (pos?)))

(defn reduce-snapshots
  "Process snapshots across every branch of a file, including those marked
  for deletion.

  Snapshot data may hold pointer-mapped pages, so the fragment loader
  is bound while reducing: consumers that walk page content (media
  refs, stats) transparently load fragments, consumers that only read
  pointer ids never trigger a load."
  [cfg file-id xform f init]
  (let [conn  (db/get-connection cfg)
        xform (comp
               (map (partial fdata/resolve-file-data cfg))
               (map (partial fdata/decode-file-data cfg))
               xform)]

    (fdata/with-pointers cfg
      (->> (db/plan conn [sql:file-snapshots file-id] {:fetch-size 1})
           (transduce xform f init)))))
