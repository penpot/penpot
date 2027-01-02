;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.storage.gc-deleted
  "Permanently remove due storage objects marked for deletion, including
  unpromoted uploads marked by storage-gc-pending."
  (:require
   [app.common.data :as d]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.metrics :as mtx]
   [app.storage :as sto]
   [app.storage.impl :as impl]
   [integrant.core :as ig]))

(def ^:private sql:delete-sobjects
  "DELETE FROM storage_object
    WHERE id = ANY(?::uuid[])
    RETURNING id, backend")

(defn- process-chunk-deletion
  "Delete every locked row before starting backend I/O. If a reference
  prevents deletion, no blob is removed. If I/O fails, rollback restores the
  rows, not any blobs the backend already removed."
  [{:keys [::db/conn ::sto/storage]} rows]
  (when (seq rows)
    (let [ids     (db/create-array conn "uuid" (mapv :id rows))
          deleted (db/exec! conn [sql:delete-sobjects ids])
          groups  (d/group-by (comp keyword :backend) :id #{} deleted)]
      (reduce-kv (fn [counts backend-id ids]
                   (impl/check-interrupted)
                   (let [backend (impl/resolve-backend storage backend-id)
                         failed  (impl/del-objects-in-bulk backend ids)]
                     (impl/check-interrupted)
                     (when-not (= #{} failed)
                       (throw (ex-info "backend did not confirm every blob deletion"
                                       {:backend backend-id :failed-ids failed})))
                     (doseq [id ids]
                       (l/dbg :hint "permanently delete storage object"
                              :id (str id)
                              :backend (name backend-id)))
                     (assoc counts backend-id (count ids))))
                 {} groups))))

(def ^:private sql:get-deleted-sobjects
  "SELECT s.id, s.deleted_at
     FROM storage_object AS s
    WHERE s.deleted_at IS NOT NULL
      AND s.deleted_at <= ?
      AND s.status IN ('valid', 'deleting')
      AND (s.deleted_at, s.id) > (?, ?)
    ORDER BY s.deleted_at ASC, s.id ASC
    LIMIT ?
      FOR UPDATE SKIP LOCKED")

(def ^:private sql:get-first-deleted-sobjects
  "SELECT s.id, s.deleted_at
     FROM storage_object AS s
    WHERE s.deleted_at IS NOT NULL
      AND s.deleted_at <= ?
      AND s.status IN ('valid', 'deleting')
    ORDER BY s.deleted_at ASC, s.id ASC
    LIMIT ?
      FOR UPDATE SKIP LOCKED")

(def ^:private chunk-size
  "Marked objects read, locked and deleted in each transaction."
  25)

(def ^:private throttle-every
  "Deleted objects between throttle pauses."
  5000)

(def ^:private throttle-ms
  "Pause applied every `throttle-every` deleted objects, letting the
  database (and its replicas) breathe on huge backlogs."
  5000)

(defn- throttle
  "Sleeps `throttle-ms` when the deleted count crosses a `throttle-every`
  boundary. Runs between chunk transactions, never holding one open."
  [prev-total new-total]
  (when (> (quot new-total throttle-every)
           (quot prev-total throttle-every))
    (l/inf :hint "throttling storage gc"
           :deleted new-total
           :pause-ms throttle-ms)
    (Thread/sleep (long throttle-ms))))

(defn- fetch-and-lock-chunk
  "Reads and locks one chunk of marked objects in `(deleted_at, id)` order.
  Objects already locked by another process are skipped, so two concurrent
  runs never take the same chunk. Runs inside the caller's transaction."
  [conn last-deleted-at last-id]
  (let [[sql params] (if (some? last-deleted-at)
                       [sql:get-deleted-sobjects
                        [(ct/now) last-deleted-at last-id chunk-size]]
                       [sql:get-first-deleted-sobjects
                        [(ct/now) chunk-size]])]
    (db/exec! conn (into [sql] params))))

(defn- server-error
  "Return the PostgreSQL server error of a foreign key violation, or nil. It
  carries the constraint and the referencing table, which is what the operator
  needs: any `NO ACTION` foreign key on `storage_object` can block the delete,
  not only the `file_data` one."
  [cause]
  (when (and (instance? org.postgresql.util.PSQLException cause)
             (= "23503" (.getSQLState ^java.sql.SQLException cause)))
    (.getServerErrorMessage ^org.postgresql.util.PSQLException cause)))

(defn- delete-chunk
  [cfg last-deleted-at last-id]
  (impl/check-interrupted)
  (let [selected (volatile! nil)]
    (try
      (db/tx-run! cfg
                  (fn [{:keys [::db/conn] :as tx}]
                    (let [rows   (fetch-and-lock-chunk conn last-deleted-at last-id)
                          _      (vreset! selected rows)
                          _      (impl/check-interrupted)
                          counts (process-chunk-deletion tx rows)]
                      (impl/check-interrupted)
                      [rows counts])))
      (catch Exception cause
        (impl/check-interrupted cause)
        (if-let [rows @selected]
          (do
            (if-let [serr (server-error cause)]
              (l/err :hint "chunk deletion blocked by a live reference; fix the reference and let the next run reclaim the chunk"
                     :ids (map :id rows)
                     :constraint (.getConstraint ^org.postgresql.util.ServerErrorMessage serr)
                     :table (.getTable ^org.postgresql.util.ServerErrorMessage serr)
                     :cause cause)
              (l/err :hint "unexpected error on chunk deletion"
                     :ids (map :id rows)
                     :cause cause))
            [rows {}])
          (throw cause))))))

(defn- clean-deleted
  "Commit each chunk only after confirming its blobs are gone. Advance past
  failed chunks and skip locked rows until the next run, but stop the sweep
  on interruption. Pending uploads stay untouched until marked `deleting`."
  [{:keys [::mtx/metrics] :as cfg}]
  (loop [total           0
         last-deleted-at nil
         last-id         nil]

    (let [[rows counts] (delete-chunk cfg last-deleted-at last-id)]

      ;; Reported only after the chunk commits: a rolled-back chunk leaves
      ;; an empty count map, so retried rows are never counted twice.
      (doseq [[backend-id n] counts]
        (mtx/run! metrics
                  :id :storage-gc-deleted-objects
                  :inc n
                  :labels [(name backend-id)]))

      ;; Beat the job after every chunk: each chunk commits on its own, so a
      ;; long sweep neither loses work on a late failure nor outruns the
      ;; orphan lease.
      (jobs/heartbeat cfg)

      (if-let [cursor (peek rows)]
        (let [new-total (+ total (reduce + 0 (vals counts)))]
          (throttle total new-total)
          (recur new-total
                 (:deleted-at cursor)
                 (:id cursor)))
        total))))

(declare execute-storage-gc-deleted)

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (sto/valid-storage? (::sto/storage params)) "expect valid storage")
  (assert (db/pool? (::db/pool params)) "expect valid db pool")
  (assert (mtx/metrics? (::mtx/metrics params)) "expect valid metrics instance"))

(def schema:storage-gc-deleted-params
  "Params map (no params needed; cfg-provided config only)."
  [:map {:closed true}])

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name      :storage-gc-deleted
   ::jobs/schema    schema:storage-gc-deleted-params
   ::jobs/handler
   (fn [_context params]
     (execute-storage-gc-deleted cfg params))
   ::jobs/decoder   (sm/decoder schema:storage-gc-deleted-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:storage-gc-deleted-params)})

(defn execute-storage-gc-deleted
  "Plain job handler: clean the marked-deleted storage objects."
  ([cfg] (execute-storage-gc-deleted cfg {}))
  ([cfg _params]
   ;; NOTE: no outer transaction here on purpose — clean-deleted
   ;; commits each chunk in its own transaction, so a late failure
   ;; only loses the in-flight chunk.
   (let [total (clean-deleted (db/own-transaction cfg))]
     (l/inf :hint "task finished" :total total)
     {:deleted total})))
