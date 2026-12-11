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
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as orders]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.library-purge :as libraries]
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [app.tasks.file-purge-data :as purge-data]
   [app.tasks.profile-purge-data :as profile-data]
   [app.tasks.purge-queue :as purge-queue]
   [integrant.core :as ig]))

;; The deletion procs below stream their pending keys with `db/plan`, a server-side
;; cursor, inside a read-only transaction of its own, and deletes them chunk
;; by chunk, each chunk in a transaction of its own, unrelated to the plan
;; one. A chunk that fails is rolled back on its own, reported with `l/err`
;; and skipped, so it takes down its own work and nothing else: the run keeps
;; going and the next run retries the skipped rows.
;;
;; A plan row is a view over the open result set, valid only while the
;; reduction is running, so the key is read inside the reducing function:
;; buffering the row itself yields nil columns.
;; Font discovery instead reads keyset pages before submitting purge jobs.
;;
;; Every proc beats its job (`jobs/heartbeat`) after each processed chunk,
;; through the pool and never through the chunk transaction, so a long backlog
;; in a single proc cannot outrun the orphan lease.

(def ^:private sql:get-upload-sessions
  "SELECT us.id
     FROM upload_session AS us
    WHERE (us.deleted_at IS NOT NULL
           AND us.deleted_at <= ?)
       OR (us.deleted_at IS NULL
           AND us.created_at <= ?)
    ORDER BY us.created_at ASC")

(def ^:private sql:lock-upload-sessions
  "SELECT us.id
     FROM upload_session AS us
    WHERE us.id = ANY(?::uuid[])
      AND ((us.deleted_at IS NOT NULL
            AND us.deleted_at <= ?)
        OR (us.deleted_at IS NULL
            AND us.created_at <= ?))
      FOR UPDATE OF us
     SKIP LOCKED")

(defn- delete-upload-sessions-chunk
  "Purges one chunk of consumed upload sessions (marked by assemble-chunks),
  or stalled sessions (never assembled within max-age)."
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold] :as cfg}]
                  (let [stalled-threshold (ct/minus threshold {:hours 1})
                        ids (db/create-array conn "uuid" ids)]
                    (->> (db/exec! conn [sql:lock-upload-sessions ids threshold stalled-threshold])
                         (reduce (fn [total {:keys [id]}]
                                   (l/trc :obj "upload-session" :id (str id))
                                   (+ total (profile-data/purge-upload-session cfg id)))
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
                             (db/plan conn [sql:get-upload-sessions threshold stalled-threshold]
                                      {:fetch-size 5}))))))

(def ^:private sql:get-profiles
  "SELECT id FROM profile
    WHERE deleted_at IS NOT NULL
      AND deleted_at <= ?
    ORDER BY deleted_at ASC")

(def ^:private sql:lock-profiles
  "SELECT id, photo_id, deleted_at, default_team_id, default_project_id FROM profile
    WHERE id = ANY(?::uuid[])
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(defn- defer-profile
  [profile-id reason]
  (l/wrn :hint "deferring profile purge" :profile-id profile-id :reason reason)
  nil)

(defn- get-propagated-rows
  [cfg object rows]
  (if (seq rows)
    (let [pending (orders/get-pending-ids cfg object (mapv :id rows))]
      (remove #(contains? pending (:id %)) rows))
    rows))

(defn- get-marked-file-ids
  [{:keys [::db/conn]} ids]
  (when (seq ids)
    (into #{} (map :id)
          (db/exec! conn ["SELECT f.id FROM file f
                             JOIN project p ON p.id = f.project_id
                             JOIN team t ON t.id = p.team_id
                            WHERE f.id = ANY(?)
                              AND (f.deleted_at IS NOT NULL OR p.deleted_at IS NOT NULL OR t.deleted_at IS NOT NULL)"
                          (db/create-array conn "uuid" ids)]))))

(defn- get-root-only-protected-ids
  [{:keys [::db/conn]} object ids]
  (when (seq ids)
    (let [path (case object
                 :file "file f JOIN project p ON p.id = f.project_id JOIN team t ON t.id = p.team_id"
                 :project "project p JOIN team t ON t.id = p.team_id"
                 :team "team t")
          id   (case object :file "f.id" :project "p.id" :team "t.id")
          file-check (if (= object :file)
                       "OR (m.object_type = 'file' AND m.object_id = f.id)" "")
          project-check (if (#{:file :project} object)
                          "OR (m.object_type = 'project' AND m.object_id = p.id)" "")
          ids  (db/create-array conn "uuid" ids)
          sql  (str "SELECT " id " AS id FROM " path
                    " WHERE " id " = ANY(?) AND EXISTS (
                       SELECT 1 FROM root_only_deletion_marker m WHERE
                         (m.object_type = 'team' AND m.object_id = t.id) "
                    file-check " " project-check "
                         OR (m.object_type = 'profile' AND EXISTS (
                           SELECT 1 FROM team_profile_rel r JOIN profile owner ON owner.id = r.profile_id
                            WHERE r.team_id = t.id AND r.profile_id = m.object_id
                              AND r.is_owner AND owner.deleted_at IS NOT NULL
                              AND NOT EXISTS (SELECT 1 FROM team_profile_rel member
                                               WHERE member.team_id = t.id
                                                 AND member.profile_id <> r.profile_id))))")]
      ;; An exclusive team lock blocks the FK key-share lock used by a new
      ;; membership. Existing memberships also need locks to prevent removal
      ;; after the visibility check. Both locks are non-waiting: other paths
      ;; can lock these rows in a different order. A concurrent profile marker
      ;; remains subject to the documented independent-expiry race.
      (db/exec! conn [(str "SELECT t.id FROM " path
                           " WHERE " id " = ANY(?)
                            ORDER BY t.id FOR UPDATE OF t NOWAIT")
                      ids])
      (db/exec! conn [(str "SELECT member.team_id, member.profile_id FROM " path
                           " JOIN team_profile_rel member ON member.team_id = t.id
                            WHERE " id " = ANY(?)
                            ORDER BY member.team_id, member.profile_id FOR SHARE OF member NOWAIT")
                      ids])
      (into #{} (map :id) (db/exec! conn [sql ids])))))

(defn- get-unblocked-rows
  [cfg object id-fn rows]
  (let [allowed   (profile-purge/get-unblocked-ids cfg object (into #{} (map id-fn) rows))
        root-only (get-root-only-protected-ids cfg object allowed)
        protected (case object
                    :file (if (= id-fn :id)
                            (when (libraries/file-jobs-enabled?)
                              (libraries/get-marked-files cfg allowed))
                            (get-marked-file-ids cfg allowed))
                    :project (libraries/get-owned-projects cfg allowed)
                    :team (libraries/get-owned-teams cfg allowed)
                    nil)]
    (filterv (fn [row]
               (let [id (id-fn row)]
                 (and (contains? allowed id)
                      (not (contains? protected id))
                      (not (contains? root-only id)))))
             rows)))

(defn- get-unblocked-font-rows
  [{:keys [::db/conn] :as cfg} rows]
  (let [allowed   (profile-purge/get-unblocked-ids cfg :team (into #{} (map :team-id) rows))
        owned     (libraries/get-owned-teams cfg allowed)
        protected (get-root-only-protected-ids cfg :team allowed)
        live      (when (seq protected)
                    (into #{} (map :id)
                          (db/exec! conn ["SELECT t.id FROM team t WHERE t.id = ANY(?)
                                           AND t.deleted_at IS NULL AND NOT EXISTS (
                                             SELECT 1 FROM root_only_deletion_marker m
                                              WHERE m.object_type = 'team' AND m.object_id = t.id)"
                                          (db/create-array conn "uuid" protected)])))
        hidden    (deletion-model/get-profile-root-hidden-team-ids conn live)]
    ;; This is only discovery: the worker locks and rechecks visibility.
    (filterv (fn [{:keys [team-id]}]
               (and (contains? allowed team-id)
                    (not (contains? owned team-id))
                    (or (not (contains? protected team-id))
                        (and (contains? live team-id) (not (contains? hidden team-id))))))
             rows)))

(defn- delete-profiles-chunk
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [ids (db/create-array conn "uuid" ids)]
                    (->> (db/exec! conn [sql:lock-profiles ids threshold])
                         (reduce (fn [total {:keys [id] :as row}]
                                   (l/trc :obj "profile" :id (str id))
                                   (let [{:keys [generation] :as order} (orders/get-deletion-order conn :profile id)]
                                     (if (and (profile-purge/jobs-enabled?) (profile-data/own-order? id generation order))
                                       total
                                       (if-let [blocked (profile-data/prepare-deleted-profile cfg row order)]
                                         (do (defer-profile id blocked) total)
                                         (+ total (profile-data/delete-profile cfg row))))))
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
                             (get-unblocked-rows cfg :team :id)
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
                      (audit/submit-hard-delete-event cfg "objects-gc" :team-ids deleted-ids))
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
    WHERE deleted_at IS NOT NULL AND deleted_at <= ?
      AND (?::uuid IS NULL OR id > ?::uuid)
    ORDER BY id LIMIT ?")

(def ^:private sql:lock-fonts
  "SELECT id, team_id, deleted_at
     FROM team_font_variant
    WHERE id = ANY(?::uuid[])
      AND deleted_at IS NOT NULL
      AND deleted_at <= ?
      FOR UPDATE
     SKIP LOCKED")

(defn- schedule-fonts-chunk
  [cfg budget]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold ::chunk-size] :as cfg}]
                  (let [tenant (cf/get :tenant)
                        free   (purge-queue/get-free-slots conn tenant)]
                    (if (pos? (or free 0))
                      (let [key   (str "objects-gc-font-variant:" tenant)
                            _     (db/exec-one! conn ["INSERT INTO purge_discovery_cursor (object_type)
                                                       VALUES (?) ON CONFLICT DO NOTHING" key])
                            after (:after-id (db/exec-one! conn ["SELECT after_id FROM purge_discovery_cursor
                                                                  WHERE object_type = ? FOR UPDATE" key]))
                            limit (min (max 1 chunk-size) free budget)
                            page  (db/exec! conn [sql:get-fonts threshold after after limit])
                            ids   (mapv :id page)
                            rows  (when (seq ids)
                                    (->> (db/exec! conn [sql:lock-fonts (db/create-array conn "uuid" ids) threshold])
                                         (get-unblocked-font-rows cfg)))
                            more  (= limit (count ids))
                            last-id (when more (peek ids))]
                        (doseq [{:keys [id team-id]} rows]
                          (purge-queue/submit-hierarchy
                           cfg :team-font-variant id
                           {:team-id team-id :font-variant-id id
                            :reason {:version 1 :root {:type :font-variant :id id}}}))
                        (db/exec-one! conn ["UPDATE purge_discovery_cursor SET after_at = ?, after_id = ?
                                             WHERE object_type = ?"
                                            (when last-id (ct/now)) last-id key])
                        {:more more :scanned (count ids)})
                      nil))))
    (catch Throwable cause
      (l/err :obj "font-variant"
             :hint "error on chunk admission, retrying on the next run"
             :cause cause)
      nil)))

(defn- schedule-fonts
  [cfg]
  ;; Cursor and admission commit together. Scan at most 128 rows per run and
  ;; stop at the end or when capacity is exhausted. Later sweeps retry skipped
  ;; locks and failed jobs.
  (loop [budget 128]
    (let [{:keys [more scanned]} (schedule-fonts-chunk cfg budget)
          remaining (- budget (or scanned 0))]
      (jobs/heartbeat cfg)
      (when (and more (pos? remaining))
        (recur remaining))))
  ;; Admission is not a physical deletion and does not count as processed.
  0)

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
                             (get-unblocked-rows cfg :project :id)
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
                      (audit/submit-hard-delete-event cfg "objects-gc" :project-ids deleted-ids))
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

(defn- delete-files-chunk
  [cfg ids]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [ids    (db/create-array conn "uuid" ids)
                        rows   (->> (db/exec! conn [sql:lock-files ids threshold])
                                    (get-propagated-rows cfg :file)
                                    (get-unblocked-rows cfg :file :id))
                        ;; The file row wins over its descendants. Every child
                        ;; still pointing at a doomed file goes now, even if its
                        ;; own date was not reached or its mark was missed: a
                        ;; stale child must not roll back the whole chunk.
                        _      (when (seq rows)
                                 (let [ids (mapv :id rows)]
                                   (libraries/lock-file-graphs conn ids)
                                   (purge-data/delete-descendants cfg (db/create-array conn "uuid" ids))))
                        [total deleted-ids]
                        (->> rows
                             (reduce (fn [[total deleted-ids] {:keys [id deleted-at project-id]}]
                                       (l/trc :obj "file"
                                              :id (str id)
                                              :project-id (str project-id)
                                              :deleted-at (ct/format-inst deleted-at))

                                       (db/delete! conn :file-library-sync {:file-id id})
                                       (db/delete! conn :file-library-sync {:library-file-id id})
                                       (let [affected (-> (db/delete! conn :file {:id id})
                                                          (db/get-update-count))]
                                         [(+ total affected)
                                          (cond-> deleted-ids (pos? affected) (conj id))]))
                                     [0 []]))]
                    (when (seq deleted-ids)
                      (orders/forget-orders cfg :file deleted-ids)
                      (audit/submit-hard-delete-event cfg "objects-gc" :file-ids deleted-ids))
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
                (fn [{:keys [::db/conn ::threshold ::sto/storage] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [file-ids (db/create-array conn "uuid" (map :file-id rows))
                        revns    (db/create-array conn "int8" (map :revn rows))]
                    (->> (db/exec! conn [sql:lock-file-thumbnails file-ids revns threshold])
                         (get-unblocked-rows cfg :file :file-id)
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
                (fn [{:keys [::db/conn ::threshold ::sto/storage] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [file-ids   (db/create-array conn "uuid" (map :file-id rows))
                        object-ids (db/create-array conn "text" (map :object-id rows))]
                    (->> (db/exec! conn [sql:lock-file-object-thumbnails file-ids object-ids threshold])
                         (get-unblocked-rows cfg :file :file-id)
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
                (fn [{:keys [::db/conn ::threshold ::sto/storage] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (let [ids (db/create-array conn "uuid" ids)]
                    (->> (db/exec! conn [sql:lock-file-media-objects ids threshold])
                         (get-unblocked-rows cfg :file :file-id)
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
                         (get-unblocked-rows cfg :file :file-id)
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
   SELECT fc.file_id, fc.id, fc.deleted_at, fc.label, fc.kind,
          (fc.deleted_at <= ? AND fc.deleted_at IS DISTINCT FROM
           (SELECT f.deleted_at FROM file AS f WHERE f.id = fc.file_id)) AS independent_expiry
     FROM file_change AS fc
    WHERE fc.file_id = ?
      AND fc.id = ANY(?::uuid[])
      AND (fc.file_id IN (SELECT id FROM expired_file)
           OR (fc.deleted_at <= ?
               AND fc.deleted_at IS DISTINCT FROM
                   (SELECT f.deleted_at FROM file AS f WHERE f.id = fc.file_id)))
      FOR UPDATE SKIP LOCKED")

(defn- independent-revision?
  [{:keys [label kind independent-expiry]}]
  (and independent-expiry (nil? label) (= fchanges/revision-kind kind)))

(defn- get-unblocked-file-changes
  [cfg rows]
  ;; Only a revision's own due expiry bypasses the hierarchy guard. Retained
  ;; revisions and dates inherited from trash still follow the file.
  (let [owned (into [] (remove independent-revision?) rows)
        independent (filter independent-revision? rows)]
    (into (get-unblocked-rows cfg :file :file-id owned) independent)))

(defn- delete-file-changes-chunk
  [cfg rows]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn ::threshold] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  ;; The rows are locked per file, with a constant `file_id`,
                  ;; so the planner prunes to the partition that holds each
                  ;; one instead of scanning all of them for a tuple `IN`.
                  (->> (group-by :file-id rows)
                       (mapcat (fn [[file-id file-rows]]
                                 (let [ids (db/create-array conn "uuid" (map :id file-rows))]
                                   (db/exec! conn [sql:lock-file-change file-id threshold threshold
                                                   file-id ids threshold]))))
                       (get-unblocked-file-changes cfg)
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
  "Accept old job params while paused. The explicit collector does not let
  :skip-delay bypass the deletion deadline."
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
   (let [cfg   (assoc cfg
                      ::threshold (ct/now)
                      ::chunk-size (or (:chunk-size params)
                                       (::chunk-size cfg)))

         ;; The separate session pass owns only independent expiration.
         ;; Account-caused sessions are reclaimed in the profile transaction.
         total (+ (delete-upload-sessions cfg)
                  (delete-profiles cfg)
                  (delete-file-media-objects cfg)
                  (delete-file-object-thumbnails cfg)
                  (delete-file-thumbnails cfg)
                  (delete-file-data cfg)
                  (delete-file-changes cfg)
                  (delete-files cfg)
                  (delete-projects cfg)
                  (schedule-fonts cfg)
                  (delete-teams cfg))]
     {:processed total})))
