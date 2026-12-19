;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.file-history-gc
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [app.tasks.legacy-purge :as legacy-purge]
   [app.tasks.purge-storage :as storage]
   [integrant.core :as ig]))

(def ^:private sql:get-expired-changes
  "SELECT c.file_id, c.id, c.label, c.kind
     FROM file_change AS c
    WHERE c.deleted_at IS NOT NULL
      AND c.deleted_at <= ?
      AND NOT EXISTS (SELECT 1 FROM file_branch AS b
                       WHERE b.file_id = c.file_id AND b.parent_change_id = c.id)
    ORDER BY c.deleted_at, c.file_id, c.id")

(def ^:private sql:lock-expired-changes
  "SELECT c.id, c.label, c.kind
     FROM file_change AS c
     JOIN file AS f ON f.id = c.file_id
    WHERE c.file_id = ?
      AND c.id = ANY(?::uuid[])
      AND c.deleted_at <= ?
      AND NOT EXISTS (SELECT 1 FROM file_data AS d
                       WHERE d.file_id = c.file_id AND d.id = c.id AND d.type = 'revision')
      AND (c.label IS NOT NULL OR c.kind <> ?
           OR f.deleted_at IS NULL OR c.deleted_at <> f.deleted_at)
    ORDER BY c.id
      FOR UPDATE OF c SKIP LOCKED")

(def ^:private sql:delete-changes
  "DELETE FROM file_change AS c
    WHERE c.file_id = ?
      AND c.id = ANY(?::uuid[])
      AND NOT EXISTS (SELECT 1 FROM file_branch AS b
                       WHERE b.file_id = c.file_id AND b.parent_change_id = c.id)
    RETURNING c.id")

(def ^:private sql:delete-payloads
  "DELETE FROM file_data
    WHERE file_id = ?
      AND id = ANY(?::uuid[])
      AND type IN ('snapshot', 'legacy-revision')
    RETURNING storage_object_id")

(defn- independent-revision?
  [{:keys [label kind]}]
  (and (nil? label) (= fchanges/revision-kind kind)))

(defn- delete-file-history
  [conn cutoff independent? file-id rows]
  (let [ids     (db/create-array conn "uuid" (map :id rows))
        ;; The discovery snapshot is only a hint. Read both the deadline and
        ;; the row's class again under lock, with a constant partition key.
        locked  (db/exec! conn [sql:lock-expired-changes file-id ids cutoff fchanges/revision-kind])
        expired (filterv #(= independent? (independent-revision? %)) locked)]
    (when (seq expired)
      (let [ids     (db/create-array conn "uuid" (map :id expired))
            ;; Recheck the branch origin in a fresh snapshot after locking
            ;; history. The FK prevents a new origin from racing the delete.
            deleted (db/exec! conn [sql:delete-changes file-id ids])
            ;; Match snapshot promotion and file purge: lock file_change before
            ;; file_data. The payload has no deadline of its own here.
            refs    (when (seq deleted)
                      (let [ids (db/create-array conn "uuid" (map :id deleted))]
                        (db/exec! conn [sql:delete-payloads file-id ids])))]
        {:deleted (count deleted) :refs refs}))))

(defn- get-locked-revision-rows
  [conn rows]
  (let [ids    (db/create-array conn "uuid" (into #{} (map :file-id) rows))
        locked (into #{} (map :id)
                     (db/exec! conn ["SELECT id FROM file WHERE id = ANY(?)
                                      ORDER BY id FOR SHARE SKIP LOCKED" ids]))]
    (filterv #(contains? locked (:file-id %)) rows)))

(defn- get-unblocked-history-rows
  [{:keys [::db/conn] :as cfg} rows]
  (let [rows      (legacy-purge/get-unblocked-rows cfg :file :file-id rows)
        ids       (into #{} (map :file-id) rows)
        _         (when (seq ids)
                    (db/exec! conn ["SELECT owner.id FROM file f
                                      JOIN project p ON p.id = f.project_id
                                      JOIN team_profile_rel r ON r.team_id = p.team_id AND r.is_owner
                                      JOIN profile owner ON owner.id = r.profile_id
                                     WHERE f.id = ANY(?)
                                     ORDER BY owner.id FOR SHARE OF owner NOWAIT"
                                    (db/create-array conn "uuid" ids)]))
        protected (legacy-purge/get-root-only-protected-ids cfg :file ids false)]
    (filterv #(not (contains? protected (:file-id %))) rows)))

(defn- process-chunk
  [cfg cutoff independent? rows]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (db/exec-one! conn ["SET LOCAL lock_timeout = '3s'"])
                  ;; A file lock serializes legacy revision expiry with restore,
                  ;; saves and purge even when a protected ancestor exists.
                  (let [rows    (if independent?
                                  (get-locked-revision-rows conn rows)
                                  (get-unblocked-history-rows cfg rows))
                        results (into []
                                      (keep (fn [[file-id rows]]
                                              (delete-file-history conn cutoff independent? file-id rows)))
                                      (sort-by key (group-by :file-id rows)))]
                    (when-let [ids (not-empty (into #{} (comp (mapcat :refs) (keep :storage-object-id)) results))]
                      (storage/touch-released cfg ids))
                    (transduce (map :deleted) + 0 results))))
    (catch Exception cause
      (l/err :hint "error purging file history chunk, deferring it"
             :independent-revisions independent?
             :chunk-size (count rows)
             :cause cause)
      0)))

(defn- read-candidate
  [row]
  ;; db/plan rows are views of the live result set, not persistent maps.
  {:file-id (:file-id row)
   :id (:id row)
   :label (:label row)
   :kind (:kind row)})

(defn execute-file-history-gc
  "Purge expired, unreferenced file history with its payload.
   Return the number of file_change rows deleted in committed chunks."
  [cfg {:keys [chunk-size] :or {chunk-size 100}}]
  (let [cfg    (db/own-transaction cfg)
        cutoff (ct/now)
        rf     (fn
                 ([total] total)
                 ([total rows]
                  (reduce-kv (fn [total independent? rows]
                               (let [deleted (process-chunk cfg cutoff independent? rows)]
                                 (jobs/heartbeat cfg)
                                 (+ total deleted)))
                             total
                             (group-by independent-revision? rows))))]
    {:processed
     (db/tx-run! (assoc cfg ::db/read-only true)
                 (fn [{:keys [::db/conn]}]
                   (transduce (comp (map read-candidate) (partition-all chunk-size))
                              rf 0 (db/plan conn [sql:get-expired-changes cutoff]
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
  {::jobs/name          :file-history-gc
   ::jobs/schema        schema:params
   ::jobs/result-schema [:map [:processed :int]]
   ::jobs/handler       (fn [_context params]
                          (execute-file-history-gc cfg params))
   ::jobs/decoder       (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:params)})
