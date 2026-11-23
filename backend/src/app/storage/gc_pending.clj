;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.storage.gc-pending
  "A maintenance task that reclaims storage objects created in 'pending'
  state that were never promoted to 'valid' (e.g. after a crash between
  writing the blob and promoting the row).

  Pending rows are invisible to the normal lifecycle (dedup, gc, reads). This
  task removes the orphaned blob (if any) and the pending row itself, without
  ever iterating the whole physical store."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [app.storage.impl :as impl]
   [integrant.core :as ig]))

(def ^:private sql:pending-sobjects
  "SELECT id, backend, created_at
     FROM storage_object
    WHERE status = 'pending'
      AND created_at <= now() - interval '24 hours'")

(def ^:private sql:pending-order
  " ORDER BY created_at, id
    LIMIT 1
      FOR UPDATE SKIP LOCKED")

(def ^:private sql:get-first-pending-sobject
  (str sql:pending-sobjects sql:pending-order))

(def ^:private sql:get-next-pending-sobject
  (str sql:pending-sobjects " AND (created_at, id) > (?, ?)" sql:pending-order))

(def ^:private sql:delete-pending-sobject
  "DELETE FROM storage_object WHERE id = ? AND status = 'pending'")

(defn- reclaim-pending-object
  "Lock one eligible row, check the SQL delete, then delete its blob before
  commit. Return the row as the next cursor even if deletion rolled back."
  [{:keys [::db/conn ::sto/storage]} cursor]
  (let [query (if cursor
                [sql:get-next-pending-sobject (:created-at cursor) (:id cursor)]
                [sql:get-first-pending-sobject])]
    (when-let [{:keys [id backend] :as row} (db/exec-one! conn query)]
      (try
        (db/exec-one! conn [sql:delete-pending-sobject id])
        ;; Keep the row lock while storage is still deleting the blob.
        (db/exec-one! conn ["SET LOCAL idle_in_transaction_session_timeout = 0"])
        ;; Deleting an already absent blob is a success.
        (impl/del-object (impl/resolve-backend storage (keyword backend)) row)
        [row 1]
        (catch InterruptedException cause
          (throw cause))
        (catch Exception cause
          (db/rollback! conn)
          (l/err :hint "pending storage object deletion failed; the next run will retry"
                 :id (str id)
                 :backend backend
                 :cause cause)
          [row 0])))))

(defn- reclaim-pending-objects
  [cfg]
  (loop [total 0
         cursor nil]
    (if-let [[row deleted] (db/tx-run! cfg reclaim-pending-object cursor)]
      (do
        (jobs/heartbeat cfg)
        (recur (+ total (long deleted)) row))
      total)))

(declare execute-storage-gc-pending)

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected valid db pool")
  (assert (sto/valid-storage? (::sto/storage params)) "expect valid storage"))

(def schema:storage-gc-pending-params
  "Params map (no params needed; cfg-provided config only)."
  [:map {:closed true}])

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name      :storage-gc-pending
   ::jobs/schema    schema:storage-gc-pending-params
   ::jobs/handler
   (fn [_context params]
     (execute-storage-gc-pending cfg params))
   ::jobs/decoder   (sm/decoder schema:storage-gc-pending-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:storage-gc-pending-params)})

(defn execute-storage-gc-pending
  "Plain job handler: reclaim storage objects created in 'pending' state
  that were never promoted to 'valid'."
  ([cfg] (execute-storage-gc-pending cfg {}))
  ([cfg _params]
   (jobs/heartbeat cfg)
   (let [total (reclaim-pending-objects (db/own-transaction cfg))]
     (l/inf :hint "task finished" :total total)
     {:processed total})))
