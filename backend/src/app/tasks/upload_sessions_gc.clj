;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.upload-sessions-gc
  "Run daily to reclaim upload sessions independently of account deletion.
  Scan for sessions past their deletion deadline or, if unmarked, at least
  one hour old. Stream IDs into separate write transactions of up to
  `:chunk-size` sessions (default 100).

  Recheck expiry while locking each batch and skip busy sessions. For an
  unmarked session, check again after locking whether an active import
  still needs it. Remove chunk mappings, touch their Storage objects and
  delete the session in that transaction. `:purge-profile` also calls
  `delete-session-chunks` but decides which sessions to lock itself.

  Count deleted sessions and signal progress between batches. A batch can
  commit after lease loss until interruption reaches the worker. Propagate
  interruptions, keep earlier commits and leave failed or skipped batches
  for later scans."
  (:require
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [integrant.core :as ig]))

(def ^:private sql:expired
  "Use the explicit deadline when present. Only unmarked sessions can
  expire by age, both at discovery and under lock."
  "((deleted_at IS NOT NULL AND deleted_at <= ?)
    OR (deleted_at IS NULL AND created_at <= ?))")

(def ^:private sql:get-sessions
  "Stream oldest candidates first without blocking uploads. A stale scan
  alone cannot authorize deletion."
  (str "SELECT id FROM upload_session
         WHERE " sql:expired "
         ORDER BY created_at ASC"))

(def ^:private sql:lock-sessions
  "Recheck both expiry paths under lock and skip busy uploads. The caller
  checks active imports in a fresh statement."
  (str "SELECT id, profile_id, deleted_at FROM upload_session
         WHERE id = ANY(?::uuid[]) AND " sql:expired "
         FOR UPDATE SKIP LOCKED"))

(def ^:private sql:delete-session-chunks
  "Capture objects as their mappings disappear so the caller can touch
  them before committing session cleanup."
  "DELETE FROM upload_session_chunk WHERE session_id = ANY(?) RETURNING object_id")

(defn delete-session-chunks
  "Delete chunk mappings for locked sessions in the caller's transaction.
  Return the released object IDs so the caller can touch them for Storage
  GC before deleting the sessions. Return nil for an empty session list."
  [conn ids]
  (when (seq ids)
    (mapv :object-id
          (db/exec! conn [sql:delete-session-chunks (db/create-array conn "uuid" ids)]))))

(defn- purge-upload-session
  "Remove one session and return the number of session rows deleted,
  not the chunk count. The caller must lock it and check expiry and any
  active import first; a stalled upload may have no deletion mark."
  [{:keys [::db/conn] :as cfg} id]
  (sto/touch-released cfg (delete-session-chunks conn [id]))
  (db/get-update-count (db/delete! conn :upload-session {:id id})))

(defn- purge-chunk
  "Recheck both age thresholds under session locks. A queued import can
  still need an old unconsumed upload, so look for active references in
  a fresh statement after locking. Consumed uploads follow their own
  deadline. Count only sessions removed in a successful transaction."
  [cfg ids threshold stalled-threshold]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (let [ids  (db/create-array conn "uuid" ids)
                        rows (db/exec! conn [sql:lock-sessions ids threshold stalled-threshold])]
                    (reduce (fn [total {:keys [id deleted-at] :as session}]
                              (if (and (nil? deleted-at)
                                       (jobs/active-import-for-upload? cfg session))
                                total
                                (do
                                  (l/trc :obj "upload-session" :id id)
                                  (+ total (purge-upload-session cfg id)))))
                            0 rows))))
    (catch Throwable cause
      (ex/rethrow-interruption cause)
      (l/err :hint "error purging upload session chunk, skipping it"
             :chunk ids
             :cause cause)
      0)))

(defn- execute
  "Fix both cutoffs at scan start so a session cannot age into this pass
  while earlier batches run. Keep the cursor separate from the writes:
  skipping a busy session must not restart the scan or undo prior batches."
  [cfg chunk-size]
  (let [cfg               (db/own-transaction cfg)
        threshold         (ct/now)
        stalled-threshold (ct/minus threshold {:hours 1})
        rf                (fn ([total] total)
                            ([total ids]
                             (let [deleted (purge-chunk cfg ids threshold stalled-threshold)]
                               (jobs/heartbeat cfg)
                               (+ total deleted))))]
    ;; Buffer IDs, not cursor-backed rows that expire on the next read.
    {:processed (db/tx-run! (assoc cfg ::db/read-only true)
                            (fn [{:keys [::db/conn]}]
                              (transduce (comp (map :id) (partition-all chunk-size)) rf 0
                                         (db/plan conn [sql:get-sessions threshold stalled-threshold]
                                                  {:fetch-size 5}))))}))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}
                [:chunk-size {:optional true} [:int {:min 1 :max 100}]]]]
    {::jobs/name :upload-sessions-gc
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:processed :int]]
     ::jobs/handler (fn [_ {:keys [chunk-size] :or {chunk-size 100}}]
                      (execute cfg chunk-size))}))
