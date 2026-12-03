;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.offload-file-data
  "A maintenance task responsible of moving file data from hot
  storage (the database row) to a cold storage (fs or s3)."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.jobs :as jobs]
   [app.jobs.metrics :as metrics]
   [app.metrics :as mtx]
   [app.storage :as sto]
   [integrant.core :as ig]))

(def ^:private sql:get-file-data
  "SELECT id, file_id, type, data, xmin::text AS row_xid, ctid::text AS row_tid
     FROM file_data
    WHERE file_id = ?
      AND backend = 'db'
      AND deleted_at IS NULL
      AND storage_object_id IS NULL")

(def ^:private sql:lock-file
  ;; Saves, snapshot creation, and data GC serialize on the file row.
  ;; Snapshot deletion can still mark its payload without this lock.
  "SELECT id FROM file WHERE id = ? AND deleted_at IS NULL FOR UPDATE SKIP LOCKED")

(defn- upload-row
  [cfg {:keys [id file-id type data row-xid row-tid] :as row}]
  (jobs/heartbeat cfg)
  {:id id
   :file-id file-id
   :type type
   :size (alength ^bytes data)
   :row-xid row-xid
   :row-tid row-tid
   :storage-object-id (fdata/upload-file-data cfg row)})

(defn- attach-row
  [cfg {:keys [id file-id type size] :as row}]
  (jobs/heartbeat cfg)
  (when (fdata/attach-offload cfg row)
    (l/trc :hint "file data row offloaded"
           :file-id (str file-id)
           :id (str id)
           :type type
           :bytes size)
    row))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HANDLER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- offload-file-rows
  "Offload every live hot-storage row of one file inside the caller
  transaction. Takes the file row lock first and skips when the row
  is locked or gone. Returns a summary map with the offloaded rows,
  bytes, per-type stats and the skipped flag."
  [{:keys [::db/conn] :as cfg} file-id]
  (if (db/exec-one! conn [sql:lock-file file-id])
    (let [;; Stage only upload IDs and tuple metadata, not payload bytes.
          ;; Finish all uploads before holding any storage row locks.
          uploads (into [] (map (partial upload-row cfg))
                        (db/plan conn [sql:get-file-data file-id]))
          {:keys [rows bytes by-type]}
          (transduce
           (keep (partial attach-row cfg))
           (completing
            (fn [stats {:keys [type size]}]
              (-> stats
                  (update :rows inc)
                  (update :bytes + size)
                  (update-in [:by-type type]
                             (fn [{r :rows b :bytes :or {r 0 b 0}}]
                               {:rows (inc r) :bytes (+ b size)})))))
           {:rows 0 :bytes 0 :by-type {}}
           uploads)]
      (db/after-commit
       (fn []
         (doseq [[type {:keys [rows bytes]}] by-type]
           (metrics/record-offload-rows cfg type rows)
           (metrics/record-offload-bytes cfg type bytes))))
      (l/trc :hint "file data offloaded"
             :file-id (str file-id)
             :offloaded rows
             :bytes bytes)
      {:offloaded rows :bytes bytes :by-type by-type :skipped 0})
    (do
      (l/dbg :hint "skip offload, file is locked or gone"
             :file-id (str file-id))
      {:offloaded 0 :bytes 0 :by-type {} :skipped 1})))

(defn execute-offload-file-data
  "Plain job handler: offload the file data rows of one file."
  [cfg params]
  (let [file-id (:file-id params)
        tpoint  (ct/tpoint)]
    (try
      (let [summary (-> cfg
                        (assoc ::db/rollback (:rollback? params))
                        (db/tx-run! offload-file-rows file-id))]
        (metrics/record-offload-duration cfg
                                         (if (pos? (:skipped summary)) :skip :ok)
                                         (inst-ms (tpoint)))
        summary)
      (catch Throwable cause
        (metrics/record-offload-duration cfg :error (inst-ms (tpoint)))
        (throw cause)))))

(def schema:offload-file-data-params
  [:map
   [:file-id ::sm/uuid]])

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage params)) "expected valid storage to be provided")
  (assert (some? (::mtx/metrics params)) "expected metrics to be provided"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name      :offload-file-data
   ::jobs/schema    schema:offload-file-data-params
   ::jobs/handler
   (fn [_context params]
     (execute-offload-file-data cfg params))
   ::jobs/decoder   (sm/decoder schema:offload-file-data-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:offload-file-data-params)})
