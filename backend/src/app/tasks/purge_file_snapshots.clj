;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-file-snapshots
  "Remove expired snapshots daily. A read-only scan uses
  the deadline on `file_change`, not the payload, and excludes snapshots
  referenced by branch origins or base revisions. Process candidates in
  independent transactions of up to `:chunk-size` rows (default 100).

  Lock files, skipping busy rows regardless of deletion marks on files
  or ancestors. Group by file, lock
  still-due snapshot rows and check both references again before deleting
  snapshots, then matching payloads. Touch released Storage objects in that
  transaction. Leave revisions and shared fragments alone.

  Report progress between chunks and count deleted snapshot rows. Commits
  depend on the data locks, not a job lease check. An interruption stops
  the sweep without undoing prior commits. Ordinary chunk failures leave
  those candidates for another pass."
  (:require
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.features.logical-deletion :as ldel]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [integrant.core :as ig]))

(def ^:private sql:unreferenced-snapshot
  "A branch origin or base source must survive even when its referrer is
  marked for deletion. Apply this guard to both discovery and
  deletion."
  "NOT EXISTS (SELECT 1 FROM file_branch AS b
                WHERE b.file_id = c.file_id AND b.branch_point_id = c.id)
   AND NOT EXISTS (SELECT 1 FROM file_change AS r
                    WHERE r.file_id = c.file_id AND r.base_source_change_id = c.id)")

(def ^:private sql:get-expired-snapshots
  "Stream candidate keys without locking the sweep. History kind and
  deadline govern expiry, not a label or payload deadline."
  (str "SELECT c.file_id, c.id
          FROM file_change AS c
         WHERE c.kind = ?
           AND c.deleted_at IS NOT NULL
           AND c.deleted_at <= ?
           AND " sql:unreferenced-snapshot "
         ORDER BY c.deleted_at, c.file_id, c.id"))

(def ^:private sql:lock-expired-snapshots
  "Recheck expiry and lock metadata before payloads, matching promotion
  order. Defer busy snapshots to another pass."
  "SELECT c.id
     FROM file_change AS c
    WHERE c.file_id = ?
      AND c.id = ANY(?::uuid[])
      AND c.deleted_at <= ?
      AND c.kind = ?
    ORDER BY c.id
      FOR UPDATE OF c SKIP LOCKED")

(def ^:private sql:delete-snapshots
  "Recheck dependencies in a fresh statement after locking. Only returned
  IDs qualify for payload deletion."
  (str "DELETE FROM file_change AS c
         WHERE c.file_id = ?
           AND c.id = ANY(?::uuid[])
           AND " sql:unreferenced-snapshot "
         RETURNING c.id"))

(def ^:private sql:delete-payloads
  "Restrict cleanup to the deleted snapshots in this file. Return
  external objects for touching in the same transaction."
  "DELETE FROM file_data
    WHERE file_id = ?
      AND id = ANY(?::uuid[])
      AND type = 'snapshot'
    RETURNING storage_object_id")

(defn- delete-file-snapshots
  "Remove eligible snapshots for one file, keeping the partition key in
  every query. Only snapshot IDs actually deleted authorize payload removal.
  Return the count and released references so the caller can lock Storage
  objects across the whole chunk in a single order."
  [conn cutoff file-id rows]
  (let [ids     (db/create-array conn "uuid" (map :id rows))
        ;; The discovery snapshot is only a hint. Read both the deadline and
        ;; the row's class again under lock, with a constant partition key.
        locked  (db/exec! conn [sql:lock-expired-snapshots file-id ids cutoff fchanges/snapshot-kind])]
    (when (seq locked)
      (let [ids     (db/create-array conn "uuid" (map :id locked))
            ;; Recheck branch origins and base revisions after locking snapshots.
            ;; Their FKs prevent new references from racing the delete.
            deleted (db/exec! conn [sql:delete-snapshots file-id ids])
            ;; Match snapshot promotion and file purge: lock file_change before
            ;; file_data. The payload has no deadline of its own here.
            refs    (when (seq deleted)
                      (let [ids (db/create-array conn "uuid" (map :id deleted))]
                        (db/exec! conn [sql:delete-payloads file-id ids])))]
        {:deleted (count deleted) :refs refs}))))

(defn- process-chunk
  "Commit snapshot and payload removal with their Storage touches. Visit
  files in a consistent order when scans overlap. A failed transaction
  contributes no deletions; propagate even wrapped interruptions rather
  than advancing to the next chunk."
  [cfg cutoff rows]
  (try
    (db/tx-run! (assoc cfg ::db/lock-timeout (ct/duration "3s"))
                (fn [{:keys [::db/conn] :as cfg}]
                  (db/disable-deletion-protection conn)
                  (let [rows    (ldel/lock-files-for-cleanup cfg rows)
                        results (into []
                                      (keep (fn [[file-id rows]]
                                              (delete-file-snapshots conn cutoff file-id rows)))
                                      (sort-by key (group-by :file-id rows)))]
                    (when-let [ids (not-empty (into #{} (comp (mapcat :refs) (keep :storage-object-id)) results))]
                      (sto/touch-released cfg ids))
                    (transduce (map :deleted) + 0 results))))
    (catch Exception cause
      (ex/rethrow-interruption cause)
      (l/err :hint "error purging file snapshot chunk, deferring it"
             :chunk-size (count rows)
             :cause cause)
      0)))

(defn- read-candidate
  "Retain only the partition key and snapshot ID across cursor advances.
  The write transaction must decide eligibility from current rows."
  [row]
  {:file-id (:file-id row)
   :id (:id row)})

(defn execute
  "Scan snapshots due at the start of the pass. Keep the read cursor
  independent of chunk commits so earlier deletions survive an interrupted
  sweep. `:processed` counts committed `file_change` deletions, not payloads."
  [cfg {:keys [chunk-size] :or {chunk-size 100}}]
  (let [cfg    (db/own-transaction cfg)
        cutoff (ct/now)
        rf     (fn
                 ([total] total)
                 ([total rows]
                  (let [deleted (process-chunk cfg cutoff rows)]
                    (jobs/heartbeat cfg)
                    (+ total deleted))))]
    {:processed
     (db/tx-run! (assoc cfg ::db/read-only true)
                 (fn [{:keys [::db/conn]}]
                   (transduce (comp (map read-candidate) (partition-all chunk-size))
                              rf 0 (db/plan conn [sql:get-expired-snapshots fchanges/snapshot-kind cutoff]
                                            {:fetch-size 100}))))}))

(def ^:private schema:params
  [:map {:closed true}
   [:chunk-size {:optional true} [:int {:min 1 :max 100}]]])

(defmethod ig/assert-key ::job-def
  [_ cfg]
  (assert (db/pool? (::db/pool cfg)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage cfg)) "expected valid storage to be provided"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name          :purge-file-snapshots
   ::jobs/schema        schema:params
   ::jobs/result-schema [:map [:processed :int]]
   ::jobs/handler       (fn [_context params]
                          (execute cfg params))
   ::jobs/decoder       (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:params)})
