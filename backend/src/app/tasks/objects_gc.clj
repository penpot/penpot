;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.objects-gc
  "A maintenance task that performs a general purpose garbage collection
  of deleted or unreachable objects."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-order :as orders]
   [app.features.fdata :as fdata]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.rpc.commands.profile :as profile]
   [app.storage :as sto]
   [app.tasks.delete-object :as dobj]
   [integrant.core :as ig]))

;; Each proc below streams its pending keys with `db/plan`, a server-side
;; cursor, inside a read-only transaction of its own, and deletes them chunk
;; by chunk, each chunk in a transaction of its own, unrelated to the plan
;; one. A chunk that fails is rolled back on its own, reported with `l/err`
;; and skipped, so it takes down its own work and nothing else: the run keeps
;; going and the next run retries the skipped rows.
;;
;; A plan row is a view over the open result set, valid only while the
;; reduction is running, so the key is read inside the reducing function:
;; buffering the row itself yields nil columns.
;;
;; Every proc beats its job (`jobs/heartbeat`) after each processed chunk,
;; through the pool and never through the chunk transaction, so a long backlog
;; in a single proc cannot outrun the orphan lease.

(defn- submit-hard-delete-event
  "Emits one hard-delete audit event for the batch of rows just purged
  by this task, so a projection of the audit stream can drop its local
  rows. Each GC section purges in its own chunk transactions, so each
  chunk carries only its own entity key (`:team-ids`, `:project-ids`
  or `:file-ids`); a single event spanning sections could never share
  their transactions. Runs inside the caller transaction, next to the
  deletes: if the purge aborts, the event aborts with it."
  [cfg ids-key ids]
  (when cf/audit-persist?
    (audit/submit cfg
                  {:name "hard-delete-objects"
                   :type "command"
                   :props {:objects {ids-key (vec ids)}}
                   :context {:triggered-by "objects-gc"}})))

(def ^:private sql:get-upload-sessions
  "SELECT us.id
     FROM upload_session AS us
    WHERE (us.deleted_at IS NOT NULL
           AND us.deleted_at <= ?)
       OR (us.deleted_at IS NULL
           AND us.created_at <= ?)
       OR EXISTS (SELECT 1
                    FROM profile AS p
                   WHERE p.id = us.profile_id
                     AND p.deleted_at IS NOT NULL
                     AND p.deleted_at <= ?)
    ORDER BY us.created_at ASC")

(def ^:private sql:lock-upload-sessions
  "SELECT us.id
     FROM upload_session AS us
    WHERE us.id = ANY(?::uuid[])
      AND ((us.deleted_at IS NOT NULL
            AND us.deleted_at <= ?)
        OR (us.deleted_at IS NULL
            AND us.created_at <= ?)
        OR EXISTS (SELECT 1
                     FROM profile AS p
                    WHERE p.id = us.profile_id
                      AND p.deleted_at IS NOT NULL
                      AND p.deleted_at <= ?))
      FOR UPDATE OF us
     SKIP LOCKED")

(def ^:private sql:delete-session-chunks
  "DELETE FROM upload_session_chunk
    WHERE session_id = ?
    RETURNING object_id")

(defn- delete-upload-sessions-chunk
  "Purges one chunk of consumed upload sessions (marked by assemble-chunks),
  stalled sessions (never assembled within max-age) and sessions owned by
  profiles pending purge. Referenced storage objects are touched so the
  storage GC reclaims them with its usual delay; chunk mappings are removed
  before the session row (NO ACTION foreign keys)."
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold ::sto/storage]}]
                  (let [stalled-threshold (ct/minus threshold {:hours 1})
                        ids (db/create-array conn "uuid" ids)]
                    (->> (db/exec! conn [sql:lock-upload-sessions ids threshold stalled-threshold threshold])
                         (reduce (fn [total {:keys [id]}]
                                   (l/trc :obj "upload-session" :id (str id))

                                   ;; Remove the chunk mappings, marking as touched all
                                   ;; related storage objects in a single round-trip.
                                   (doseq [{:keys [object-id]} (db/exec! conn [sql:delete-session-chunks id])]
                                     (some->> object-id (sto/touch-object! storage)))

                                   (let [affected (-> (db/delete! conn :upload-session {:id id})
                                                      (db/get-update-count))]
                                     (+ total affected)))
                                 0)))))
    (catch Throwable cause
      (l/err :obj "upload-session"
             :hint "error on chunk deletion, skipping it"
             :chunk ids
             :cause cause)
      0)))

(defn- delete-upload-sessions
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [stalled-threshold (ct/minus threshold {:hours 1})
        rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-upload-sessions-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map :id) (partition-all chunk-size)) rf 0
                             (db/plan conn [sql:get-upload-sessions threshold stalled-threshold threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-profiles
  "SELECT id FROM profile
    WHERE deleted_at IS NOT NULL
      AND deleted_at <= ?
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-profiles
  "SELECT id, photo_id, deleted_at FROM profile
    WHERE id = ANY(?::uuid[])
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(defn- prepare-deleted-profile
  [{:keys [::db/conn] :as cfg} {:keys [id deleted-at]}]
  (if (orders/enabled?)
    (do
      (when-let [{:keys [generation]} (orders/get-deletion-order conn :profile id)]
        (dobj/execute-delete-object cfg {:object :profile :id id :generation generation}))
      ;; An old collector cannot grant a new order to still-live teams
      ;; solely because a marked profile owns them at this moment.
      (if (seq (profile/get-owned-teams conn id))
        (do (l/wrn :hint "deferring profile purge with live teams" :profile-id id) false)
        true))
    (do
      (dobj/delete-object cfg {:object :profile :id id :deleted-at deleted-at})
      true)))

(defn- get-propagated-rows
  [cfg object rows]
  (if (and (orders/enabled?) (seq rows))
    (let [pending (orders/get-pending-ids cfg object (mapv :id rows))]
      (remove #(contains? pending (:id %)) rows))
    rows))

(defn- delete-profiles-chunk
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold ::sto/storage] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [ids (db/create-array conn "uuid" ids)]
                    (->> (db/exec! conn [sql:lock-profiles ids threshold])
                         (reduce (fn [total {:keys [id photo-id deleted-at] :as row}]
                                   (l/trc :obj "profile" :id (str id))

                                   (if (prepare-deleted-profile cfg row)
                                     (do
                                       (some->> photo-id (sto/touch-object! storage))
                                       (let [affected (-> (db/delete! conn :profile {:id id})
                                                          (db/get-update-count))]
                                         (when (pos? affected)
                                           (orders/forget-orders cfg :profile [id]))
                                         (+ total affected)))
                                     total))
                                 0)))))
    (catch Throwable cause
      (l/err :obj "profile"
             :hint "error on chunk deletion, skipping it"
             :chunk ids
             :cause cause)
      0)))

(defn- delete-profiles
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-profiles-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map :id) (partition-all chunk-size)) rf 0
                             (db/plan conn [sql:get-profiles threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-teams
  "SELECT id FROM team
    WHERE deleted_at IS NOT NULL
      AND deleted_at <= ?
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-teams
  "SELECT deleted_at, id, photo_id FROM team
    WHERE id = ANY(?::uuid[])
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(defn- delete-teams-chunk
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold ::sto/storage] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [ids (db/create-array conn "uuid" ids)
                        [total deleted-ids]
                        (->> (db/exec! conn [sql:lock-teams ids threshold])
                             (get-propagated-rows cfg :team)
                             (reduce (fn [[total deleted-ids] {:keys [id photo-id deleted-at]}]
                                       (l/trc :obj "team"
                                              :id (str id)
                                              :deleted-at (ct/format-inst deleted-at))

                                       ;; Mark as deleted the storage object
                                       (some->> photo-id (sto/touch-object! storage))

                                       ;; And finally, permanently delete the team.
                                       (let [affected (-> (db/delete! conn :team {:id id})
                                                          (db/get-update-count))]
                                         [(+ total affected)
                                          (cond-> deleted-ids (pos? affected) (conj id))]))
                                     [0 []]))]
                    (when (seq deleted-ids)
                      (orders/forget-orders cfg :team deleted-ids)
                      (submit-hard-delete-event cfg :team-ids deleted-ids))
                    total)))
    (catch Throwable cause
      (l/err :obj "team"
             :hint "error on chunk deletion, skipping it"
             :chunk ids
             :cause cause)
      0)))

(defn- delete-teams
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-teams-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map :id) (partition-all chunk-size)) rf 0
                             (db/plan conn [sql:get-teams threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-fonts
  "SELECT id FROM team_font_variant
    WHERE deleted_at IS NOT NULL
      AND deleted_at <= ?
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-fonts
  "SELECT id, team_id, deleted_at, woff1_file_id, woff2_file_id, otf_file_id, ttf_file_id
     FROM team_font_variant
    WHERE id = ANY(?::uuid[])
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(defn- delete-fonts-chunk
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold ::sto/storage]}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [ids (db/create-array conn "uuid" ids)]
                    (->> (db/exec! conn [sql:lock-fonts ids threshold])
                         (reduce (fn [total {:keys [id team-id deleted-at] :as font}]
                                   (l/trc :obj "font-variant"
                                          :id (str id)
                                          :team-id (str team-id)
                                          :deleted-at (ct/format-inst deleted-at))

                                   ;; Mark as deleted the all related storage objects
                                   (some->> (:woff1-file-id font) (sto/touch-object! storage))
                                   (some->> (:woff2-file-id font) (sto/touch-object! storage))
                                   (some->> (:otf-file-id font)   (sto/touch-object! storage))
                                   (some->> (:ttf-file-id font)   (sto/touch-object! storage))

                                   (let [affected (-> (db/delete! conn :team-font-variant {:id id})
                                                      (db/get-update-count))]
                                     (+ total affected)))
                                 0)))))
    (catch Throwable cause
      (l/err :obj "font-variant"
             :hint "error on chunk deletion, skipping it"
             :chunk ids
             :cause cause)
      0)))

(defn- delete-fonts
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-fonts-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map :id) (partition-all chunk-size)) rf 0
                             (db/plan conn [sql:get-fonts threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-projects
  "SELECT id FROM project
    WHERE deleted_at IS NOT NULL
      AND deleted_at <= ?
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-projects
  "SELECT id, deleted_at, team_id FROM project
    WHERE id = ANY(?::uuid[])
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(defn- delete-projects-chunk
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [ids (db/create-array conn "uuid" ids)
                        [total deleted-ids]
                        (->> (db/exec! conn [sql:lock-projects ids threshold])
                             (get-propagated-rows cfg :project)
                             (reduce (fn [[total deleted-ids] {:keys [id team-id deleted-at]}]
                                       (l/trc :obj "project"
                                              :id (str id)
                                              :team-id (str team-id)
                                              :deleted-at (ct/format-inst deleted-at))

                                       (let [affected (-> (db/delete! conn :project {:id id})
                                                          (db/get-update-count))]
                                         [(+ total affected)
                                          (cond-> deleted-ids (pos? affected) (conj id))]))
                                     [0 []]))]
                    (when (seq deleted-ids)
                      (orders/forget-orders cfg :project deleted-ids)
                      (submit-hard-delete-event cfg :project-ids deleted-ids))
                    total)))
    (catch Throwable cause
      (l/err :obj "project"
             :hint "error on chunk deletion, skipping it"
             :chunk ids
             :cause cause)
      0)))

(defn- delete-projects
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-projects-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map :id) (partition-all chunk-size)) rf 0
                             (db/plan conn [sql:get-projects threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-files
  "SELECT id FROM file
    WHERE deleted_at IS NOT NULL
      AND deleted_at <= ?
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-files
  "SELECT id, deleted_at, project_id FROM file
    WHERE id = ANY(?::uuid[])
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(def ^:private sql:delete-file-changes-of-files
  "DELETE FROM file_change WHERE file_id = ANY(?::uuid[])")

(def ^:private sql:delete-file-data-of-files
  "DELETE FROM file_data WHERE file_id = ANY(?::uuid[])
     RETURNING storage_object_id")

(def ^:private sql:delete-file-media-objects-of-files
  "DELETE FROM file_media_object WHERE file_id = ANY(?::uuid[])
     RETURNING media_id, thumbnail_id")

(def ^:private sql:delete-file-thumbnails-of-files
  "DELETE FROM file_thumbnail WHERE file_id = ANY(?::uuid[])
     RETURNING media_id")

(def ^:private sql:delete-file-tagged-object-thumbnails-of-files
  "DELETE FROM file_tagged_object_thumbnail WHERE file_id = ANY(?::uuid[])
     RETURNING media_id")

(def ^:private sql:lock-storage-objects
  "SELECT id FROM storage_object
    WHERE id = ANY(?::uuid[])
    ORDER BY id
      FOR UPDATE")

(defn- storage-refs
  [rows]
  (into #{} (comp (mapcat (juxt :media-id :thumbnail-id :storage-object-id))
                  (remove nil?))
        rows))

(defn- touch-storage-ref
  [cfg {:keys [media-id thumbnail-id storage-object-id]}]
  (let [storage (sto/resolve cfg ::db/reuse-conn true)]
    (some->> media-id (sto/touch-object! storage))
    (some->> thumbnail-id (sto/touch-object! storage))
    (some->> storage-object-id (sto/touch-object! storage))))

(defn- delete-files-chunk
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [ids    (db/create-array conn "uuid" ids)
                        rows   (get-propagated-rows cfg :file (db/exec! conn [sql:lock-files ids threshold]))
                        doomed (when (seq rows)
                                 (db/create-array conn "uuid" (mapv :id rows)))
                        ;; The file row wins over its descendants. Every child
                        ;; still pointing at a doomed file goes now, even if its
                        ;; own date was not reached or its mark was missed: a
                        ;; stale child must not roll back the whole chunk.
                        _          (when (some? doomed)
                                     (db/exec-one! conn [sql:delete-file-changes-of-files doomed]))
                        data-rows  (when (some? doomed)
                                     (db/exec! conn [sql:delete-file-data-of-files doomed]))
                        media-rows (when (some? doomed)
                                     (db/exec! conn [sql:delete-file-media-objects-of-files doomed]))
                        thumb-rows (when (some? doomed)
                                     (db/exec! conn [sql:delete-file-thumbnails-of-files doomed]))
                        tagged-rows (when (some? doomed)
                                      (db/exec! conn
                                                [sql:delete-file-tagged-object-thumbnails-of-files doomed]))
                        storage-ids (storage-refs (concat data-rows media-rows
                                                          thumb-rows tagged-rows))
                        ;; storage-gc-touched locks candidates by ascending id.
                        ;; Take the same order before touching, in this same
                        ;; transaction, so the two jobs cannot invert locks.
                        _          (when (seq storage-ids)
                                     (db/exec! conn [sql:lock-storage-objects
                                                     (db/create-array conn "uuid"
                                                                      (vec storage-ids))]))
                        _          (when (some? doomed)
                                     (run! (partial touch-storage-ref cfg) data-rows)
                                     (run! (partial touch-storage-ref cfg) media-rows)
                                     (run! (partial touch-storage-ref cfg) thumb-rows)
                                     (run! (partial touch-storage-ref cfg) tagged-rows))
                        [total deleted-ids]
                        (->> rows
                             (reduce (fn [[total deleted-ids] {:keys [id deleted-at project-id]}]
                                       (l/trc :obj "file"
                                              :id (str id)
                                              :project-id (str project-id)
                                              :deleted-at (ct/format-inst deleted-at))

                                       (let [affected (-> (db/delete! conn :file {:id id})
                                                          (db/get-update-count))]
                                         [(+ total affected)
                                          (cond-> deleted-ids (pos? affected) (conj id))]))
                                     [0 []]))]
                    (when (seq deleted-ids)
                      (orders/forget-orders cfg :file deleted-ids)
                      (submit-hard-delete-event cfg :file-ids deleted-ids))
                    total)))
    (catch Throwable cause
      (l/err :obj "file"
             :hint "error on chunk deletion, skipping it"
             :chunk ids
             :cause cause)
      0)))

(defn- delete-files
  "Deletes the pending files chunk by chunk.

  Every doomed file purges its remaining descendants in the same transaction,
  so a child with a missed mark or a later deletion date cannot block the
  physical deletion of its parent."
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-files-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map :id) (partition-all chunk-size)) rf 0
                             (db/plan conn [sql:get-files threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-file-thumbnails
  "SELECT file_id, revn FROM file_thumbnail
    WHERE deleted_at IS NOT NULL
      AND deleted_at <= ?
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-file-thumbnails
  "SELECT file_id, revn, media_id, deleted_at
     FROM file_thumbnail
    WHERE (file_id, revn) IN (SELECT file_id, revn FROM unnest(?::uuid[], ?::bigint[]) AS u(file_id, revn))
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(defn- delete-file-thumbnails-chunk
  [cfg rows]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold ::sto/storage]}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [file-ids (db/create-array conn "uuid" (map :file-id rows))
                        revns    (db/create-array conn "int8" (map :revn rows))]
                    (->> (db/exec! conn [sql:lock-file-thumbnails file-ids revns threshold])
                         (reduce (fn [total {:keys [file-id revn media-id deleted-at]}]
                                   (l/trc :obj "file-thumbnail"
                                          :file-id (str file-id)
                                          :revn revn
                                          :deleted-at (ct/format-inst deleted-at))

                                   ;; Mark as deleted the storage object
                                   (some->> media-id (sto/touch-object! storage))

                                   (let [affected (-> (db/delete! conn :file-thumbnail {:file-id file-id :revn revn})
                                                      (db/get-update-count))]
                                     (+ total affected)))
                                 0)))))
    (catch Throwable cause
      (l/err :obj "file-thumbnail"
             :hint "error on chunk deletion, skipping it"
             :chunk rows
             :cause cause)
      0)))

(defn- delete-file-thumbnails
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-file-thumbnails-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map (fn [row] {:file-id (:file-id row) :revn (:revn row)}))
                                   (partition-all chunk-size))
                             rf 0
                             (db/plan conn [sql:get-file-thumbnails threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-file-object-thumbnails
  "SELECT file_id, object_id FROM file_tagged_object_thumbnail
    WHERE deleted_at IS NOT NULL
      AND deleted_at <= ?
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-file-object-thumbnails
  "SELECT file_id, object_id, media_id, deleted_at
     FROM file_tagged_object_thumbnail
    WHERE (file_id, object_id) IN (SELECT file_id, object_id FROM unnest(?::uuid[], ?::text[]) AS u(file_id, object_id))
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(defn- delete-file-object-thumbnails-chunk
  [cfg rows]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold ::sto/storage]}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [file-ids   (db/create-array conn "uuid" (map :file-id rows))
                        object-ids (db/create-array conn "text" (map :object-id rows))]
                    (->> (db/exec! conn [sql:lock-file-object-thumbnails file-ids object-ids threshold])
                         (reduce (fn [total {:keys [file-id object-id media-id deleted-at]}]
                                   (l/trc :obj "file-object-thumbnail"
                                          :file-id (str file-id)
                                          :object-id object-id
                                          :deleted-at (ct/format-inst deleted-at))

                                   ;; Mark as deleted the storage object
                                   (some->> media-id (sto/touch-object! storage))

                                   (let [affected (-> (db/delete! conn :file-tagged-object-thumbnail
                                                                  {:file-id file-id :object-id object-id})
                                                      (db/get-update-count))]
                                     (+ total affected)))
                                 0)))))
    (catch Throwable cause
      (l/err :obj "file-object-thumbnail"
             :hint "error on chunk deletion, skipping it"
             :chunk rows
             :cause cause)
      0)))

(defn- delete-file-object-thumbnails
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-file-object-thumbnails-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map (fn [row] {:file-id (:file-id row) :object-id (:object-id row)}))
                                   (partition-all chunk-size))
                             rf 0
                             (db/plan conn [sql:get-file-object-thumbnails threshold]
                                      {:fetch-size 5}))))))

;; Media and thumbnails follow the file, but their expiry is their own and
;; this proc does not take the file lock. A restore that runs at the same
;; instant can bring the file back after these rows are gone. The cascade
;; delete rework owns that race; do not add the file lock here piecemeal.
(def ^:private sql:get-file-media-objects
  "SELECT id FROM file_media_object
    WHERE deleted_at IS NOT NULL
      AND deleted_at <= ?
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-file-media-objects
  "SELECT id, file_id, media_id, thumbnail_id, deleted_at
     FROM file_media_object
    WHERE id = ANY(?::uuid[])
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(defn- delete-file-media-objects-chunk
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold ::sto/storage]}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [ids (db/create-array conn "uuid" ids)]
                    (->> (db/exec! conn [sql:lock-file-media-objects ids threshold])
                         (reduce (fn [total {:keys [id file-id deleted-at] :as fmo}]
                                   (l/trc :obj "file-media-object"
                                          :id (str id)
                                          :file-id (str file-id)
                                          :deleted-at (ct/format-inst deleted-at))

                                   ;; Mark as deleted the all related storage objects
                                   (some->> (:media-id fmo) (sto/touch-object! storage))
                                   (some->> (:thumbnail-id fmo) (sto/touch-object! storage))

                                   (let [affected (-> (db/delete! conn :file-media-object {:id id})
                                                      (db/get-update-count))]
                                     (+ total affected)))
                                 0)))))
    (catch Throwable cause
      (l/err :obj "file-media-object"
             :hint "error on chunk deletion, skipping it"
             :chunk ids
             :cause cause)
      0)))

(defn- delete-file-media-objects
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-file-media-objects-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map :id) (partition-all chunk-size)) rf 0
                             (db/plan conn [sql:get-file-media-objects threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-file-data
  "SELECT file_id, id FROM file_data
    WHERE (deleted_at IS NOT NULL AND deleted_at <= ?)
       OR file_id IN (SELECT id FROM file
                       WHERE deleted_at IS NOT NULL AND deleted_at <= ?)
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-file-data
  "WITH expired_files AS MATERIALIZED (
     SELECT id FROM file
      WHERE id = ANY(?::uuid[])
        AND deleted_at <= ?
      ORDER BY id
        FOR UPDATE SKIP LOCKED
   )
   SELECT fd.file_id, fd.id, fd.type, fd.deleted_at, fd.backend, fd.storage_object_id
     FROM file_data AS fd
    WHERE (fd.file_id, fd.id) IN (SELECT file_id, id FROM unnest(?::uuid[], ?::uuid[]) AS u(file_id, id))
      AND (fd.file_id IN (SELECT id FROM expired_files)
           OR (fd.type <> 'main'
               AND fd.deleted_at <= ?
               AND fd.deleted_at IS DISTINCT FROM
                   (SELECT f.deleted_at FROM file AS f WHERE f.id = fd.file_id)))
      FOR UPDATE OF fd SKIP LOCKED")

(defn- delete-file-data-chunk
  [cfg rows]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [file-ids (db/create-array conn "uuid" (map :file-id rows))
                        ids      (db/create-array conn "uuid" (map :id rows))]
                    ;; Main data and children without their own deadline
                    ;; follow the file. Legacy trash copied the file's date
                    ;; to children; those dates must not bypass its lock.
                    (->> (db/exec! conn [sql:lock-file-data file-ids threshold
                                         file-ids ids threshold])
                         (reduce (fn [total {:keys [file-id id type deleted-at backend storage-object-id]}]

                                   (some->> storage-object-id
                                            (fdata/touch-storage-object cfg))

                                   (l/trc :obj "file-data"
                                          :id (str id)
                                          :file-id (str file-id)
                                          :type type
                                          :backend backend
                                          :deleted-at (ct/format-inst deleted-at))

                                   (let [affected (-> (db/delete! conn :file-data
                                                                  {:file-id file-id
                                                                   :id id
                                                                   :type type})
                                                      (db/get-update-count))]
                                     (+ total affected)))
                                 0)))))
    (catch Throwable cause
      (l/err :obj "file-data"
             :hint "error on chunk deletion, skipping it"
             :chunk rows
             :cause cause)
      0)))

(defn- delete-file-data
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-file-data-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map (fn [row] {:file-id (:file-id row) :id (:id row)}))
                                   (partition-all chunk-size))
                             rf 0
                             (db/plan conn [sql:get-file-data threshold threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-file-change
  "SELECT id, file_id FROM file_change
    WHERE (deleted_at IS NOT NULL AND deleted_at <= ?)
       OR file_id IN (SELECT id FROM file
                       WHERE deleted_at IS NOT NULL AND deleted_at <= ?)
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-file-change
  "WITH expired_file AS MATERIALIZED (
     SELECT id FROM file
      WHERE id = ?
        AND deleted_at <= ?
        FOR UPDATE SKIP LOCKED
   )
   SELECT fc.file_id, fc.id, fc.deleted_at FROM file_change AS fc
    WHERE fc.file_id = ?
      AND fc.id = ANY(?::uuid[])
      AND (fc.file_id IN (SELECT id FROM expired_file)
           OR (fc.deleted_at <= ?
               AND fc.deleted_at IS DISTINCT FROM
                   (SELECT f.deleted_at FROM file AS f WHERE f.id = fc.file_id)))
      FOR UPDATE SKIP LOCKED")

(defn- delete-file-changes-chunk
  [cfg rows]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold]}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  ;; The rows are locked per file, with a constant `file_id`,
                  ;; so the planner prunes to the partition that holds each
                  ;; one instead of scanning all of them for a tuple `IN`.
                  (->> (group-by :file-id rows)
                       (mapcat (fn [[file-id file-rows]]
                                 (let [ids (db/create-array conn "uuid" (map :id file-rows))]
                                   (db/exec! conn [sql:lock-file-change file-id threshold
                                                   file-id ids threshold]))))
                       (reduce (fn [total {:keys [id file-id deleted-at]}]
                                 (l/trc :obj "file-change"
                                        :id (str id)
                                        :file-id (str file-id)
                                        :deleted-at (ct/format-inst deleted-at))

                                 (let [affected (-> (db/delete! conn :file-change
                                                                {:id id :file-id file-id})
                                                    (db/get-update-count))]
                                   (+ total affected)))
                               0))))
    (catch Throwable cause
      (l/err :obj "file-change"
             :hint "error on chunk deletion, skipping it"
             :chunk rows
             :cause cause)
      0)))

(defn- delete-file-changes
  [{:keys [::threshold ::chunk-size] :as cfg}]
  (let [rf (fn ([total] total)
             ([total chunk]
              (let [deleted (delete-file-changes-chunk cfg chunk)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map (fn [row] {:id (:id row)
                                                   :file-id (:file-id row)}))
                                   (partition-all chunk-size))
                             rf 0
                             (db/plan conn [sql:get-file-change threshold threshold]
                                      {:fetch-size 5}))))))

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage params)) "expected valid storage to be provided"))

(defmethod ig/expand-key ::job-def
  [k v]
  {k (assoc v ::chunk-size 100)})

(def schema:objects-gc-params
  "Accept the old job params so queued jobs can finish while paused."
  [:map {:closed true}
   [:skip-delay {:optional true} :boolean]
   [:chunk-size {:optional true} :int]])

(defmethod ig/init-key ::job-def
  [_ _]
  {::jobs/name      :objects-gc
   ::jobs/schema    schema:objects-gc-params
   ;; Keep queued jobs drainable without running the legacy physical purge.
   ::jobs/handler   (constantly nil)
   ::jobs/decoder   (sm/decoder schema:objects-gc-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:objects-gc-params)})

(defn execute-objects-gc
  "Run the legacy physical purge. The paused worker job does not call it."
  ([cfg] (execute-objects-gc cfg {}))
  ([cfg params]
   (let [threshold (if (:skip-delay params)
                     (ct/in-future {:days 3650})
                     (ct/now))
         cfg       (assoc cfg
                          ::threshold threshold
                          ::chunk-size (or (:chunk-size params)
                                           (::chunk-size cfg)))

         ;; NOTE: upload sessions go first: deleting a profile cascades to its
         ;; sessions, which would hit the upload_session_chunk NO ACTION foreign
         ;; key while mappings still exist.
         total     (+ (delete-upload-sessions cfg)
                      (delete-profiles cfg)
                      (delete-file-media-objects cfg)
                      (delete-file-object-thumbnails cfg)
                      (delete-file-thumbnails cfg)
                      (delete-file-data cfg)
                      (delete-file-changes cfg)
                      (delete-files cfg)
                      (delete-projects cfg)
                      (delete-fonts cfg)
                      (delete-teams cfg))]
     {:processed total})))
