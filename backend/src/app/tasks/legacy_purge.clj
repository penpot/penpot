;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.legacy-purge
  "Eligibility of rows historically purged by the legacy collectors."
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.deletion-order :as orders]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.library-purge :as libraries]
   [app.features.profile-purge :as profile-purge]))

(defn get-propagated-rows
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

(defn get-root-only-protected-ids
  [{:keys [::db/conn]} object ids lock?]
  (when (seq ids)
    (let [path          (case object
                          :file "file f JOIN project p ON p.id = f.project_id JOIN team t ON t.id = p.team_id"
                          :project "project p JOIN team t ON t.id = p.team_id"
                          :team "team t")
          id            (case object :file "f.id" :project "p.id" :team "t.id")
          file-check    (when (= :file object) " OR (m.object_type = 'file' AND m.object_id = f.id)")
          project-check (when (#{:file :project} object) " OR (m.object_type = 'project' AND m.object_id = p.id)")
          ids           (db/create-array conn "uuid" ids)
          sql           (str "SELECT " id " AS id FROM " path
                             " WHERE " id " = ANY(?) AND EXISTS (
                                SELECT 1 FROM root_only_deletion_marker m WHERE
                                  (m.object_type = 'team' AND m.object_id = t.id)"
                             file-check project-check
                             " OR (m.object_type = 'profile' AND EXISTS (
                                SELECT 1 FROM team_profile_rel r JOIN profile owner ON owner.id = r.profile_id
                                 WHERE r.team_id = t.id AND r.profile_id = m.object_id
                                   AND r.is_owner AND owner.deleted_at IS NOT NULL
                                   AND NOT EXISTS (SELECT 1 FROM team_profile_rel member
                                                    WHERE member.team_id = t.id
                                                      AND member.profile_id <> r.profile_id))))")]
      (when lock?
        ;; The exclusive team lock blocks new memberships. Existing
        ;; memberships are locked separately to prevent removal or role changes.
        (db/exec! conn [(str "SELECT t.id FROM " path " WHERE " id " = ANY(?)
                               ORDER BY t.id FOR UPDATE OF t NOWAIT") ids])
        (db/exec! conn [(str "SELECT member.team_id, member.profile_id FROM " path
                             " JOIN team_profile_rel member ON member.team_id = t.id
                                 WHERE " id " = ANY(?)
                                 ORDER BY member.team_id, member.profile_id FOR SHARE OF member NOWAIT") ids]))
      (into #{} (map :id) (db/exec! conn [sql ids])))))

(defn- get-job-owned-ids
  [cfg object ids]
  (case object
    :file (when (libraries/file-jobs-enabled?)
            (libraries/get-marked-files cfg ids))
    :project (libraries/get-owned-projects cfg ids)
    :team (libraries/get-owned-teams cfg ids)))

(defn get-discovery-rows
  "Filter a page that already excluded pending orders without taking path
   or membership locks. The worker must still apply the locked checks."
  [cfg object rows]
  (let [ids       (mapv :id rows)
        protected (get-root-only-protected-ids cfg object ids false)
        owned     (get-job-owned-ids cfg object ids)]
    (filterv #(not (or (contains? protected (:id %))
                       (contains? owned (:id %)))) rows)))

(defn get-unblocked-rows
  "Revalidate legacy scope in the transaction that owns the target locks."
  [cfg object id-fn rows]
  (let [allowed   (profile-purge/get-unblocked-ids cfg object (into #{} (map id-fn) rows))
        root-only (get-root-only-protected-ids cfg object allowed true)
        protected (if (and (= :file object) (not= :id id-fn))
                    (get-marked-file-ids cfg allowed)
                    (get-job-owned-ids cfg object allowed))]
    (filterv (fn [row]
               (let [id (id-fn row)]
                 (and (contains? allowed id)
                      (not (contains? protected id))
                      (not (contains? root-only id)))))
             rows)))

(defn get-locked-target
  "Recheck a due legacy target and hold the same row and path locks as its
   former collector. Check propagation before applying the path guards."
  [{:keys [::db/conn] :as cfg} object id]
  (let [sql (case object
              :file "SELECT id, project_id FROM file"
              :project "SELECT id, team_id FROM project"
              :team "SELECT id, photo_id FROM team")]
    (when-let [row (lifecycle/lock-rows db/exec-one! conn
                                        [(str sql " WHERE id = ? AND deleted_at <= now() FOR UPDATE NOWAIT") id])]
      (first (get-unblocked-rows cfg object :id (get-propagated-rows cfg object [row]))))))

(defn admit-page
  "Visit a bounded page of legacy candidates in the admission transaction.
   Resume failed or skipped work on the next sweep, which has a new cutoff."
  [{:keys [::db/conn] :as cfg} object limit submit]
  (let [table     (case object :file "file" :project "project" :team "team" :profile "profile")
        key       (str "legacy-collector-" table)
        cycle    (str key "-cutoff")
        cursor    (db/exec-one! conn ["SELECT after_at, after_id FROM purge_discovery_cursor
                                      WHERE object_type = ?" key])
        cutoff    (or (:after-at (db/get* conn :purge-discovery-cursor {:object-type cycle}))
                      (ct/now))
        page-size 64
        sql       (str "SELECT e.id, e.deleted_at FROM " table " AS e
                         WHERE e.deleted_at <= ? AND e.created_at <= ?
                           AND NOT EXISTS (SELECT 1 FROM root_only_deletion_marker m
                                            WHERE m.object_type = ? AND m.object_id = e.id)
                           AND NOT EXISTS (SELECT 1 FROM object_deletion_order d
                                            WHERE d.object_type = ? AND d.object_id = e.id"
                       (when (not= :profile object)
                         " AND (d.propagated_at IS NULL OR (d.root_type = d.object_type AND d.root_id = d.object_id))")
                       ")
                           AND (?::timestamptz IS NULL OR (e.deleted_at, e.id) > (?::timestamptz, ?::uuid))
                         ORDER BY e.deleted_at, e.id LIMIT ?")
        rows      (db/exec! conn [sql cutoff cutoff table table (:after-at cursor)
                                  (:after-at cursor) (:after-id cursor) (inc page-size)])
        page      (into [] (take page-size) rows)
        eligible  (into #{} (map :id) (if (= :profile object) page (get-discovery-rows cfg object page)))
        {:keys [admitted more last-row]}
        (loop [remaining (seq page)
               admitted 0
               last-row nil]
          (if (and remaining (< admitted limit))
            (let [{:keys [id] :as row} (first remaining)]
              (recur (next remaining)
                     (if (and (contains? eligible id) (submit id)) (inc admitted) admitted)
                     row))
            {:admitted admitted :more (or (some? remaining) (> (count rows) page-size)) :last-row last-row}))]
    (if more
      (db/exec-one! conn ["INSERT INTO purge_discovery_cursor (object_type, after_at, after_id)
                           VALUES (?, ?, ?), (?, ?, '00000000-0000-0000-0000-000000000000') ON CONFLICT (object_type)
                           DO UPDATE SET after_at = EXCLUDED.after_at, after_id = EXCLUDED.after_id"
                          key (:deleted-at last-row) (:id last-row) cycle cutoff])
      (when cursor
        (db/exec-one! conn ["DELETE FROM purge_discovery_cursor WHERE object_type IN (?, ?)" key cycle])))
    {:admitted admitted :more more :delay (when (and more (zero? admitted)) "30s")}))
