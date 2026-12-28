;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.storage.gc-pending
  "Mark stale pending uploads as deleting for storage-gc-deleted. This job
  neither removes metadata rows nor accesses backend blobs."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.storage.impl :as impl]
   [integrant.core :as ig]))

(def ^:private sql:mark-pending-chunk
  "WITH chunk AS MATERIALIZED (
     SELECT id
       FROM storage_object
      WHERE status = 'pending'
        AND created_at <= now() - interval '24 hours'
      ORDER BY created_at ASC
      LIMIT ?
      FOR UPDATE SKIP LOCKED
   )
   UPDATE storage_object AS s
      SET status = 'deleting',
          deleted_at = now()
     FROM chunk
    WHERE s.id = chunk.id
      AND s.status = 'pending'")

(def ^:private chunk-size
  100)

(defn- mark-pending-chunk
  "Select, lock and mark a chunk of pending rows in one transaction."
  [cfg]
  (impl/check-interrupted)
  (db/tx-run! cfg
              (fn [{:keys [::db/conn] :as tx}]
                (let [marked (-> (db/exec-one! conn [sql:mark-pending-chunk chunk-size])
                                 (db/get-update-count))]
                  (impl/check-interrupted)
                  (when (and (pos? marked) jobs/*job-id*)
                    (jobs/protect-attempt tx jobs/*job-id*))
                  (impl/check-interrupted)
                  marked))))

(defn- mark-pending
  [cfg]
  (loop [total 0]
    (let [marked (mark-pending-chunk cfg)]
      (if (pos? marked)
        (do
          (jobs/heartbeat cfg)
          (recur (long (+ total marked))))
        total))))

(declare execute-storage-gc-pending)

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected valid db pool"))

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

(defmethod ig/init-key ::legacy-job-def
  [_ {:keys [::job-def]}]
  (assoc job-def ::jobs/name :storage-pending-gc))

(defn execute-storage-gc-pending
  "Mark the stale uploads that have not yet been promoted."
  [cfg _params]
  (let [total (mark-pending (db/own-transaction cfg))]
    (l/inf :hint "task finished" :total total)
    {:processed total}))
