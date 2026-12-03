;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.srepl.pointer-map-maintenance
  "Transactional pointer-map retirement for the 2.20 rollout."
  (:require
   [app.binfile.common :as bfc]
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.fdata :as fdata]))

(def ^:private sql:lock-file
  "SELECT id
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
      ORDER BY id"))

(def ^:private sql:get-remaining-counts
  (str "SELECT (SELECT count(*)
                  FROM team
                 WHERE features && " sql:pointer-features ") AS teams,
               (SELECT count(*)
                  FROM file
                  WHERE features && " sql:pointer-features ") AS files"))

(defn- materialize-file
  "Materialize one file inside the caller's transaction, including a soft-deleted file.
  Snapshots are not rewritten. The file row lock serializes with saves and file-gc."
  [cfg file-id]
  ;; The joined file_data row must be read in a fresh statement
  ;; after acquiring the file row lock.
  (db/exec-one! cfg [sql:lock-file file-id])
  (if-let [file (bfc/get-file cfg file-id
                              :include-deleted? true
                              :throw-if-not-exists? false
                              :migrate? false)]
    (let [pointers (fdata/original-pointers (:data file))]
      (if (or (contains? (:features file) "fdata/pointer-map")
              (contains? (:features file) "storage/pointer-map")
              (seq (:root pointers))
              (seq (:pages pointers)))
        (let [row  (db/get cfg :file-data {:file-id file-id :id file-id}
                           {::db/remove-deleted false
                            ::db/check-deleted false})
              file (-> (fdata/realize-pointers cfg file)
                       (update :features disj "fdata/pointer-map" "storage/pointer-map"))]
          (bfc/update-file! cfg file)
          ;; The normal writer clears the main row's deletion
          ;; date. Keep it when processing a deleted file.
          (when (:deleted-at row)
            (db/update! cfg :file-data
                        {:deleted-at (:deleted-at row)}
                        {:file-id file-id :id file-id}))
          :materialized)
        :unchanged))
    (throw (ex-info "selected file no longer exists"
                    {:code :file-missing :file-id file-id}))))

(defn retire-pointer-maps
  "Process one finite pass in a transaction, including deleted files but not snapshots.
  Counts describe its view, not a commit: an existing transaction is controlled by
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
                                      {:counts {:materialized 0 :unchanged 0}}
                                      (map-indexed vector ids))]
                          (assoc results :teams-updated teams :selected total
                                 :remaining (db/exec-one! cfg [sql:get-remaining-counts]))))))
        result     (assoc result :rollback-only (boolean (::db/rollback cfg)))
        elapsed-ms (inst-ms (tpoint))]
    (l/info :hint "pointer-map transaction returned" :elapsed-ms elapsed-ms
            :selected (:selected result) :rollback-only (:rollback-only result))
    result))
