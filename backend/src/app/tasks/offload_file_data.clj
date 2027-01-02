;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.offload-file-data
  "Move one file's database payloads to object storage. The registered
  `:offload-file-data` handler can run on explicit submission, but its
  automatic producer, `:file-gc`, is paused. The query selects all live
  database rows, without excluding metadata-only base revisions.

  Given `:file-id`, skip a missing, marked or locked file. Otherwise hold
  the file lock while streaming its unmarked `file_data` rows with backend
  `db`. Decode metadata and call `fdata/upsert!` with backend `storage`
  and the expected object pointer. The reference updates commit together
  for the file; blob uploads have their own Storage lifecycle.

  Signal progress per row and report rows and bytes by type, distinguishing
  a skipped file from one with nothing left to move."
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
  "SELECT fd.*
     FROM file_data AS fd
    WHERE fd.file_id = ?
      AND fd.backend = 'db'
      AND fd.deleted_at IS NULL")

(def ^:private sql:lock-file
  ;; This excludes saves that lock the file, not every snapshot writer.
  ;; A busy file can wait for another pass rather than delaying an edit.
  "SELECT id FROM file WHERE id = ? AND deleted_at IS NULL FOR UPDATE SKIP LOCKED")

(defn- decode-row
  "Normalize a `file_data` row read with `SELECT fd.*`: NULL columns are
  absent (the db layer uses `next.jdbc.optional`) and jsonb metadata arrives
  as a `PGobject`, while `fdata/upsert!` expects a decoded metadata map. A
  JSON `null` decodes to nil, and the key has to disappear rather than travel
  as `:metadata nil`, which the schema rejects."
  [row]
  (let [metadata (some-> (:metadata row) fdata/decode-metadata)]
    (cond-> (dissoc row :metadata)
      (some? metadata) (assoc :metadata metadata))))

(defn- offload-file-data
  "Move a row through the normal file-data writer so it checks the
  expected Storage pointer before replacing it. Report the input byte
  count by row type, not the size of the stored representation."
  [cfg {:keys [id file-id type data] :as fdata}]
  (jobs/heartbeat cfg)
  ;; The pointer key is normalized here because a NULL `storage_object_id`
  ;; is omitted by the row builder; `decode-row` already normalized metadata.
  (fdata/upsert! cfg (assoc fdata
                            :backend "storage"
                            :storage-object-id (:storage-object-id fdata)))
  (let [size (if (bytes? data) (alength ^bytes data) 0)]
    (l/trc :hint "file data row offloaded"
           :file-id (str file-id)
           :id (str id)
           :type type
           :bytes size)
    {:type type
     :size size}))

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
    (let [{:keys [rows bytes by-type]}
          (transduce
           (map decode-row)
           (completing
            (fn [stats fdata]
              (let [{:keys [type size]} (offload-file-data cfg fdata)]
                (-> stats
                    (update :rows inc)
                    (update :bytes + size)
                    (update-in [:by-type type]
                               (fn [{r :rows b :bytes :or {r 0 b 0}}]
                                 {:rows (inc r) :bytes (+ b size)}))))))
           {:rows 0 :bytes 0 :by-type {}}
           (db/plan conn [sql:get-file-data file-id]))]
      (l/trc :hint "file data offloaded"
             :file-id (str file-id)
             :offloaded rows
             :bytes bytes)
      {:offloaded rows :bytes bytes :by-type by-type :skipped 0})
    (do
      (l/dbg :hint "skip offload, file is locked or gone"
             :file-id (str file-id))
      {:offloaded 0 :bytes 0 :by-type {} :skipped 1})))

(defn execute
  "Offload one file and report the outcome separately from the volume
  moved. A locked or missing file is a skip; a live file with no database
  payloads left is a successful pass with zero bytes. Record failures
  without swallowing the exception the runner needs."
  [cfg params]
  (let [file-id (:file-id params)
        tpoint  (ct/tpoint)]
    (try
      (let [summary (-> cfg
                        (assoc ::db/rollback (:rollback? params))
                        (db/tx-run! offload-file-rows file-id))]
        (if (pos? (:skipped summary))
          (do
            (metrics/record-offload-duration cfg :skip (inst-ms (tpoint)))
            summary)
          (do
            (doseq [[type {:keys [rows bytes]}] (:by-type summary)]
              (metrics/record-offload-rows cfg type rows)
              (metrics/record-offload-bytes cfg type bytes))
            (metrics/record-offload-duration cfg :ok (inst-ms (tpoint)))
            summary)))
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
     (execute cfg params))
   ::jobs/decoder   (sm/decoder schema:offload-file-data-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:offload-file-data-params)})
