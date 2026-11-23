;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.file-snapshots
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
   [app.jobs :as jobs]
   [app.storage :as sto]
   [app.storage.impl :as-alias stimpl]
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
  ;; `fd.storage_object_id` is load-bearing: `restore!` hands this map to
  ;; `update-file!` so the previous main object is touched before the row is
  ;; replaced. Removing it would leave the old blob unreclaimed with no error.
  "SELECT f.id,
          f.revn,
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
  (str "WITH snapshots AS (" sql:snapshots ")"
       "SELECT " sql:snapshot-columns
       " FROM snapshots AS c
         WHERE c.file_id = ?
           AND c.id = ?
           AND " sql:snapshot-visible))

(defn- reject-snapshot-not-found
  [file-id snapshot-id]
  (ex/raise :type :not-found
            :code :snapshot-not-found
            :hint "unable to find snapshot with the provided id"
            :snapshot-id snapshot-id
            :file-id file-id))

(defn get-minimal-snapshot
  "Get the minimal snapshot info (without the data blob). The query filters
  by `file_id`, which lets the planner prune the partitions of `file_change`
  when it chooses an index scan. Raises `:snapshot-not-found` when there is
  no matching snapshot."
  [cfg file-id snapshot-id]
  (let [now (ct/now)]
    (or (-> (db/get-with-sql cfg [sql:get-snapshot-without-data file-id snapshot-id now]
                             {::db/remove-deleted false
                              ::db/throw-if-not-exists false})
            (decode-snapshot))
        (reject-snapshot-not-found file-id snapshot-id))))

(def ^:private sql:get-snapshot
  (str sql:snapshots
       " AND c.file_id = ?
          AND c.id = ?
          AND ((" sql:snapshot-visible ")
                OR (? AND c.created_by = 'admin'
                      AND (c.deleted_at IS NULL OR c.deleted_at >= ?::timestamptz)))"))

(defn- get-snapshot-row
  [cfg file-id snapshot-id now operator?]
  (db/get-with-sql cfg [sql:get-snapshot file-id snapshot-id now operator? now]
                   {::db/remove-deleted false
                    ::db/throw-if-not-exists false}))

(defn- decode-snapshot-with-data
  [cfg row]
  (some->> row
           (decode-snapshot)
           (fdata/resolve-file-data cfg)
           (fdata/decode-file-data cfg)
           (bfc/file->response)))

(defn- load-snapshot
  [cfg file-id snapshot-id now operator? & {:keys [legacy-only]}]
  (when-let [row (get-snapshot-row cfg file-id snapshot-id now operator?)]
    (decode-snapshot-with-data cfg (cond-> row legacy-only (assoc :backend "legacy-db")))))

(defn get-snapshot
  "Get a fully decoded snapshot for read-only preview or restoration.
  Returns the snapshot map with decoded :data field, or nil when the file has
  no snapshot with that id. The internal storage pointer of the row is not
  part of the result."
  [cfg file-id snapshot-id]
  (load-snapshot cfg file-id snapshot-id (ct/now) false))

(def ^:private sql:lock-snapshot
  "SELECT id FROM file_change
     WHERE file_id = ? AND id = ? AND kind = 1")

(def ^:private sql:lock-snapshot-payload
  "SELECT type, deleted_at FROM file_data
    WHERE file_id = ? AND id = ?")

(defn- reject-snapshot-without-data
  [file-id snapshot]
  (ex/raise :type :internal
            :code :snapshot-without-data
            :hint "snapshot has no readable data"
            :label (:label snapshot)
            :file-id file-id))

(defn- deadline-reached?
  [deadline now]
  (some-> deadline (ct/is-before-or-equal? now)))

(defn- get-locked-snapshot
  "Read a snapshot under the file lock. Pinning holds write locks and cannot
  extend a deadline once the snapshot is eligible for GC."
  [cfg file-id snapshot-id mode operator?]
  (let [pin? (identical? mode :pin)
        lock (if pin? " FOR NO KEY UPDATE" " FOR SHARE")]
    ;; Independent snapshot deletion writes history before its payload.
    ;; Read visibility and data in a fresh statement after both row locks.
    (when-not (db/exec-one! cfg [(str sql:lock-snapshot lock) file-id snapshot-id])
      (reject-snapshot-not-found file-id snapshot-id))
    (let [payload (db/exec-one! cfg [(str sql:lock-snapshot-payload lock) file-id snapshot-id])
          now     (ct/now)
          row     (get-snapshot-row cfg file-id snapshot-id now operator?)
          expiry  (:deleted-at payload)]
      (when (or (nil? row)
                (and pin?
                     (or (deadline-reached? (:deleted-at row) now)
                         (deadline-reached? expiry now))))
        (reject-snapshot-not-found file-id snapshot-id))
      ;; An automatic or operator snapshot can carry its own future expiry.
      ;; If no payload row was locked, only read the locked legacy data.
      (when (and payload
                 (or (not= "snapshot" (:type payload))
                     (and expiry
                          (or (= "user" (:created-by row))
                              (ct/is-before? expiry now)))))
        (reject-snapshot-without-data file-id row))
      (let [snapshot (decode-snapshot-with-data cfg (if payload row (assoc row :backend "legacy-db")))]
        (when-not (map? (:data snapshot))
          (reject-snapshot-without-data file-id snapshot))
        snapshot))))

(def ^:private sql:get-visible-snapshots
  (str "WITH "
       "snapshots1 AS ( " sql:snapshots "),"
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
           WHERE c.file_id = ?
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
  "Return a limited vector of visible snapshots without payloads.
  Preserve stored labels, including nil."
  [cfg file-id]
  (let [now (ct/now)]
    (->> (db/exec! cfg [sql:get-visible-snapshots file-id now])
         (mapv decode-snapshot))))

(def ^:private schema:decoded-file
  [:map {:title "DecodedFile"}
   [:id ::sm/uuid]
   [:revn :int]
   [:vern :int]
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
   [:deleted-at {:optional true} ::ct/inst]
   [:keep? {:optional true} ::sm/boolean]])

(def ^:private check-create-params
  (sm/check-fn schema:create-params))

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
          (check-snapshot))

        data
        (fdata/encode-file-data cfg (:id file) (:data file))]

    (db/insert! cfg :file-change
                (-> snapshot
                    (update :features into-array)
                    (update :migrations into-array)
                    (assoc :kind fchanges/snapshot-kind)
                    (assoc :updated-at created-at)
                    (assoc :profile-id profile-id)
                    (assoc :session-id session-id)
                    (dissoc :modified-at))
                {::db/return-keys false})

    (fdata/upsert! cfg
                   {:id snapshot-id
                    :file-id (:id file)
                    :type "snapshot"
                    :storage-object-id nil
                    :data data
                    :created-at created-at
                    :deleted-at deleted-at})

    (assoc snapshot :snapshot-result :created)))

(def ^:private sql:revision-snapshots
  "SELECT id
     FROM file_change
    WHERE file_id = ? AND revn = ?
      AND kind = 1
    ORDER BY id
    LIMIT 2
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
  [cfg file id payload now]
  (let [file-id  (:id file)
        snapshot (read-snapshot-candidate
                  #(load-snapshot cfg file-id id now true :legacy-only (nil? payload)))]
    (when (and (map? (:data snapshot))
               (not (deadline-reached? (:deleted-at snapshot) now))
               (not (and (= "user" (:created-by snapshot)) (:deleted-at payload)))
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
  [cfg snapshot {:keys [label profile-id]}]
  (let [where       (select-keys snapshot [:id :file-id])
        modified-at (ct/now)
        version     {:label (or label (generate-snapshot-label))
                     :created-by "user"
                     :profile-id profile-id
                     :deleted-at nil}]
    (db/update! cfg :file-change
                (assoc version :updated-at modified-at)
                (assoc where :kind fchanges/snapshot-kind)
                {::db/return-keys false})
    (db/update! cfg :file-data
                {:deleted-at nil :modified-at modified-at}
                (assoc where :type "snapshot")
                {::db/return-keys false})
    (snapshot-info (merge snapshot version {:modified-at modified-at}) :promoted)))

(defn- operator-snapshot?
  "A backup an operator can own: automatic (`system`) or a legacy
  administrative row (`admin`)."
  [{:keys [created-by]}]
  (contains? #{"system" "admin"} created-by))

(defn- deadline-covers?
  [actual required]
  (or (nil? actual)
      (and required (ct/is-after-or-equal? actual required))))

(defn- reuse-snapshot
  [cfg file {:keys [id]} {:keys [created-by label deleted-at profile-id check-quota]}]
  (let [file-id  (:id file)
        ;; The revision lookup already locked the history row. Take the
        ;; payload lock next and check eligibility with a fresh timestamp.
        payload  (db/exec-one! cfg [(str sql:lock-snapshot-payload " FOR NO KEY UPDATE") file-id id])
        now      (ct/now)
        snapshot (when (or (nil? payload)
                           (and (= "snapshot" (:type payload))
                                (not (deadline-reached? (:deleted-at payload) now))))
                   (get-equivalent-snapshot cfg file id payload now))]
    (cond
      (nil? snapshot)
      (snapshot-conflict file)

      ;; A user version never changes owner or label.
      (= "user" (:created-by snapshot))
      (snapshot-info snapshot :existing)

      (and (= "user" created-by) (operator-snapshot? snapshot))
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

(defn create!
  "Save a snapshot of a decoded file, or reuse its existing snapshot.
  Callers read the state under the file row lock in the same transaction."
  [cfg file & {:keys [created-by skip-existing reuse-existing check-quota keep?]
               :or {created-by "system" check-quota (constantly nil)}
               :as params}]
  (let [params (check-create-params
                (cond-> (d/without-nils (assoc params :created-by created-by :check-quota check-quota))
                  (and (= "system" created-by) (nil? (:deleted-at params)) (not keep?))
                  (assoc :deleted-at (ct/in-future (cf/get-deletion-delay)))))
        file   (check-decoded-file file)]
    (db/tx-run! cfg
                (fn [cfg]
                  (let [[candidate extra] (db/exec! cfg [sql:revision-snapshots (:id file) (:revn file)])]
                    (cond
                      (nil? candidate)
                      (do (check-quota)
                          (insert-snapshot cfg file params))

                      skip-existing
                      nil

                      extra
                      (snapshot-conflict file)

                      (and (= "user" created-by) (not reuse-existing))
                      (ex/raise :type :restriction
                                :code :snapshot-reload-required
                                :hint "reload the editor to reuse this revision's snapshot")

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

(defn update!
  "Pin or rename a readable snapshot in the caller's transaction."
  [cfg params]

  (let [{:keys [id file-id label modified-at]} (check-update-params params)]
    ;; Pinning never updates the file row. A shared lock still excludes a
    ;; restore, save or file deletion, but not a pin on another snapshot.
    (bfc/get-file cfg file-id
                  :load-data? false
                  :load-migrations? false
                  :lock-for-share? true)
    (get-locked-snapshot cfg file-id id :pin false)

    (let [now   (ct/now)
          where {:file-id file-id :id id}
          res   (db/update! cfg :file-change
                            {:label label
                             :created-by "user"
                             ;; The partition runbook uses this watermark.
                             :updated-at now
                             :deleted-at nil}
                            (assoc where :kind fchanges/snapshot-kind)
                            {::db/return-keys false})]
      (db/update! cfg :file-data
                  {:deleted-at nil
                   :modified-at (or modified-at now)}
                  (assoc where :type "snapshot")
                  {::db/return-keys false})
      (pos? (db/get-update-count res)))))

(defn restore!
  "Restore a snapshot inside the caller's transaction. Reject damaged snapshots
  before publishing their data or references. With `:with-version-info`,
  return the new vern and the locked version's notification fields."
  [{:keys [::db/conn] :as cfg} file-id snapshot-id
   & {:keys [operator expected-revn with-version-info] :or {operator false}}]
  (let [lock-sql (str bfc/sql:get-minimal-file " FOR UPDATE OF f SKIP LOCKED")
        row      (db/exec-one! conn [lock-sql file-id])]
    (when-not row
      (ex/raise :type :conflict
                :code :file-locked
                :hint "the file is currently locked by another operation, retry later"))

    (when (or (= "purging" (:deletion-state row))
              (and (some? expected-revn) (:deleted-at row)))
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "database object not found"))
    (when (and (some? expected-revn) (not= (:revn row) expected-revn))
      (ex/raise :type :validation
                :code :file-modified
                :hint "the file was modified during the restore process, please retry"))

    (let [file (-> (db/exec-one! conn [sql:get-minimal-file file-id])
                   (d/update-when :metadata fdata/decode-metadata))
          vern (rand-int Integer/MAX_VALUE)

          ;; We reuse the main connection here for storage operations
          ;; becaue the main operations are touching and we need them
          ;; to be atomic with the current transaction
          storage
          (sto/resolve cfg ::db/reuse-conn true)

          snapshot
          (get-locked-snapshot cfg file-id snapshot-id :restore operator)]

      (fdata/validate-restore-fragments cfg file-id (:data snapshot))

      (let [;; If the snapshot has applied migrations stored, we reuse
            ;; them, if not, we take a safest set of migrations as
            ;; starting point. This is because, at the time of
            ;; implementing snapshots, migrations were not taken into
            ;; account so we need to make this backward compatible in
            ;; some way.
            migrations
            (snapshot-migrations snapshot)

            ;; Snapshots can contain pointers even after the team has
            ;; stopped using the feature.
            team
            (-> (db/get-with-sql cfg ["SELECT t.features
                                         FROM team t
                                         JOIN project p ON p.team_id = t.id
                                         JOIN file f ON f.project_id = p.id
                                        WHERE f.id = ?" file-id])
                (update :features db/decode-pgarray #{})
                (update :features cfeat/migrate-legacy-features))

            pointer-enabled?
            (contains? (cfeat/get-team-enabled-features cf/flags team)
                       "fdata/pointer-map")

            file
            (-> file
                (update :revn inc)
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
                  (update :features disj "fdata/pointer-map" "storage/pointer-map")))

            file
            (bfc/with-catch-up-boundary file {:kind "restore"
                                              :vern vern
                                              :revn (:revn file)})]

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

        (if with-version-info
          (assoc (select-keys snapshot [:created-at :created-by :label]) :vern vern)
          vern)))))

(defn delete!
  [cfg & {:keys [id file-id deleted-at]}]
  (assert (uuid? id) "missing id")
  (assert (uuid? file-id) "missing file-id")
  (assert (ct/inst? deleted-at) "missing deleted-at")

  (jobs/submit cfg
               {::jobs/name :delete-object
                ::jobs/params {:object :snapshot
                               :deleted-at deleted-at
                               :file-id file-id
                               :id id}})
  (db/update! cfg :file-change
              {:deleted-at deleted-at
               :updated-at (ct/now)}
              {:id id :file-id file-id :kind fchanges/snapshot-kind}
              {::db/return-keys false})
  true)

(def ^:private sql:get-snapshots
  (str sql:snapshots " AND c.file_id = ?"))

(defn lock-by!
  [conn file-id id profile-id]
  (assert (uuid? file-id) "missing file-id")
  (assert (uuid? id) "missing id")
  (-> (db/update! conn :file-change
                  {:locked-by profile-id
                   :updated-at (ct/now)}
                  {:id id :file-id file-id :kind fchanges/snapshot-kind}
                  {::db/return-keys false})
      (db/get-update-count)
      (pos?)))

(defn unlock!
  [conn file-id id]
  (assert (uuid? file-id) "missing file-id")
  (assert (uuid? id) "missing id")
  (-> (db/update! conn :file-change
                  {:locked-by nil
                   :updated-at (ct/now)}
                  {:id id :file-id file-id :kind fchanges/snapshot-kind}
                  {::db/return-keys false})
      (db/get-update-count)
      (pos?)))

(defn reduce-snapshots
  "Process the file snapshots using efficient reduction; the file
  reduction comes with all snapshots, including maked as deleted.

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
      (->> (db/plan conn [sql:get-snapshots file-id] {:fetch-size 1})
           (transduce xform f init)))))
