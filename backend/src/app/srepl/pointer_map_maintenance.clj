;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.srepl.pointer-map-maintenance
  "Transactional pointer-map retirement for the 2.20 rollout."
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.migrations :as fmg]
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-revisions :as frev]
   [app.features.file-snapshots :as fsnap]
   [app.srepl.helpers :as h]
   [app.util.blob :as blob]))

(def ^:private sql:lock-file
  "SELECT id, deleted_at
     FROM file
    WHERE id = ?
       FOR UPDATE")

(def ^:private sql:pointer-features
  "ARRAY['fdata/pointer-map', 'storage/pointer-map']::text[]")

(def ^:private sql:lock-teams
  (str "SELECT id FROM team
         WHERE features && " sql:pointer-features "
         ORDER BY id FOR UPDATE"))

(def ^:private sql:disable-team-features
  (str "UPDATE team
            SET features = array_remove(array_remove(features, 'fdata/pointer-map'),
                                        'storage/pointer-map')
          WHERE id = ANY(?::uuid[])
      RETURNING id"))

(def ^:private sql:get-marked-files
  (str "SELECT id
           FROM file
          WHERE features && " sql:pointer-features "
            AND deleted_at IS NULL
      ORDER BY id"))

(def ^:private sql:get-remaining-counts
  (str "SELECT (SELECT count(*)
                  FROM team
                 WHERE features && " sql:pointer-features ") AS teams,
               (SELECT count(*)
                  FROM file
                 WHERE features && " sql:pointer-features "
                    AND deleted_at IS NULL) AS files"))

(def ^:private sql:lock-snapshot-data
  "SELECT id, created_at, modified_at, deleted_at, metadata, storage_object_id
     FROM file_data
    WHERE file_id = ? AND id = ? AND type = 'snapshot'
      FOR UPDATE")

(defn- materialize-snapshots
  [cfg file-id]
  (fsnap/reduce-snapshots
   cfg file-id
   (map (fn [snapshot]
          (let [pointers (seq (fdata/get-used-pointer-ids (:data snapshot)))
                snapshot (if pointers (fdata/realize-pointers cfg snapshot) snapshot)
                row      (or (db/exec-one! cfg [sql:lock-snapshot-data file-id (:id snapshot)])
                             (throw (ex-info "snapshot data row is missing"
                                             {:code :snapshot-data-missing
                                              :file-id file-id
                                              :snapshot-id (:id snapshot)})))]
            (if pointers
              (let [metadata (some-> (:metadata row) fdata/decode-metadata)
                    params   (cond-> {:id (:id snapshot)
                                      :file-id file-id
                                      :type "snapshot"
                                      :storage-object-id (:storage-object-id row)
                                      :data (blob/encode (:data snapshot))
                                      :created-at (:created-at row)
                                      :modified-at (:modified-at row)
                                      :deleted-at (:deleted-at row)}
                               metadata
                               (assoc :metadata metadata))]
                (when (not= (:storage-object-id snapshot) (:storage-object-id row))
                  (throw (ex-info "snapshot data changed during retirement"
                                  {:code :snapshot-data-changed
                                   :file-id file-id
                                   :snapshot-id (:id snapshot)})))
                (fdata/upsert! cfg params)
                :materialized)
              :unchanged))))
   (fn
     ([count] count)
     ([count result]
      (if (= :materialized result) (inc count) count)))
   0))

(defn- materialize-file
  "Materialize one active file and its snapshots inside the caller's transaction.
  The file row lock serializes with saves and file-gc."
  [cfg file-id]
  ;; The joined file_data row must be read in a fresh statement
  ;; after acquiring the file row lock.
  (let [row (db/exec-one! cfg [sql:lock-file file-id])]
    (cond
      (:deleted-at row)
      :skipped

      :else
      (if-let [file (bfc/get-file cfg file-id
                                  :throw-if-not-exists? false
                                  :migrate? false)]
        (let [pointers (fdata/original-pointers (:data file))]
          (if (or (contains? (:features file) "fdata/pointer-map")
                  (contains? (:features file) "storage/pointer-map")
                  (seq (:root pointers))
                  (seq (:pages pointers)))
            (let [before   (fdata/realize cfg file)
                  file     (-> before
                               (update :features disj "fdata/pointer-map" "storage/pointer-map"))
                  file     (if (seq (:migrations file))
                             file
                             (assoc file :migrations
                                    (fmg/generate-migrations-from-version
                                     (or (:version file) (get-in file [:data :version])))))]
              (materialize-snapshots cfg file-id)
              (if-let [step (frev/transition before file :derived/migration)]
                (h/persist-transition cfg step false)
                (bfc/update-file! cfg file))
              :materialized)
            :unchanged))
        (throw (ex-info "selected file no longer exists"
                        {:code :file-missing :file-id file-id}))))))

(defn retire-pointer-maps
  "Process one finite pass in a transaction, excluding soft-deleted files and
  materializing snapshots of each selected file. Counts describe its view, not a
  commit: an existing transaction is controlled by
  its caller. ::db/rollback requests a dry run when this call owns the transaction;
  nested transactions follow db/tx-run! semantics. Writers can mark more files or
  reactivate features, so check remaining counts and run again later. A busy
  lock aborts the pass after a short wait; retry after the contention clears.
  The local lock timeout remains in effect until the surrounding transaction ends."
  [cfg]
  (let [tpoint
        (ct/tpoint)

        result
        (db/tx-run! cfg
                    (fn [cfg]
                      ;; Other writers can lock teams or files in a different order.
                      ;; Bound every lock wait to limit contention and deadlock exposure.
                      (db/exec! cfg ["SET LOCAL lock_timeout = '3s'"])
                      (let [ids   (mapv :id (db/exec! cfg [sql:get-marked-files]))
                            total (count ids)]
                        ;; Saves acquire the file advisory lock before the team
                        ;; row lock. Match that order for every selected file.
                        (doseq [id ids]
                          (db/xact-lock! cfg id))
                        (let [team-ids
                              (mapv :id (db/exec! cfg [sql:lock-teams]))

                              teams
                              (count (db/exec! cfg [sql:disable-team-features
                                                    (db/create-array (::db/conn cfg) "uuid" team-ids)]))

                              results
                              (reduce (fn [summary [index id]]
                                        (l/info :hint "processing pointer-map file" :file-id id :index (inc index) :total total)
                                        (let [tpoint     (ct/tpoint)
                                              result     (materialize-file cfg id)
                                              elapsed-ms (inst-ms (tpoint))]
                                          (l/info :hint "staged pointer-map file" :file-id id :index (inc index) :total total
                                                  :result result :elapsed-ms elapsed-ms)
                                          (update-in summary [:counts result] inc)))
                                      {:counts {:materialized 0 :unchanged 0 :skipped 0}}
                                      (map-indexed vector ids))]
                          (assoc results :teams-updated teams :selected total
                                 :remaining (db/exec-one! cfg [sql:get-remaining-counts]))))))
        result     (assoc result :rollback-only (boolean (::db/rollback cfg)))
        elapsed-ms (inst-ms (tpoint))]
    (l/info :hint "pointer-map transaction returned" :elapsed-ms elapsed-ms
            :selected (:selected result) :rollback-only (:rollback-only result))
    result))
