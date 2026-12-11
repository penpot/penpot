;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.profile-purge
  (:require
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]))

(defn jobs-enabled?
  "Generation-backed profile orders remain owned by purge jobs."
  []
  true)

(defn check-job-admission
  "Serialize new job references with profile marks and the final delete."
  [conn id]
  (when id
    (let [{:keys [deleted-at]} (db/exec-one! conn ["SELECT deleted_at FROM profile WHERE id = ? FOR SHARE NOWAIT" id])]
      (when (and deleted-at (not (ct/is-after? deleted-at (ct/now)))
                 (or (deletion-model/registered? conn :profile id)
                     (:owned (db/exec-one! conn ["SELECT EXISTS (SELECT 1 FROM object_deletion_order
                                                                     WHERE object_type = 'profile' AND object_id = ?
                                                                       AND root_type = 'profile' AND root_id = object_id) AS owned"
                                                 id]))))
        (ex/raise :type :restriction
                  :code :profile-purge-in-progress
                  :hint "cannot add a job to a profile pending purge")))))

(defn default-reference?
  "A local default reference protects a row but does not prove ownership."
  [cfg object id]
  (let [sql (case object
              :project "SELECT EXISTS (SELECT 1 FROM profile WHERE default_project_id = ?) AS referenced"
              :team "SELECT EXISTS (
                       SELECT 1 FROM profile WHERE default_team_id = ?
                       UNION ALL
                       SELECT 1 FROM project AS p JOIN profile AS r ON (r.default_project_id = p.id)
                        WHERE p.team_id = ?
                     ) AS referenced")]
    (:referenced (db/exec-one! cfg (cond-> [sql id] (= :team object) (conj id))))))

(def ^:private sql:lock-profile-teams
  "SELECT t.id FROM team AS t
     JOIN team_profile_rel AS r ON (r.team_id = t.id)
    WHERE r.profile_id = ? AND r.is_owner
    ORDER BY t.id FOR UPDATE OF t NOWAIT FOR SHARE OF r NOWAIT")

(def ^:private sql:lock-profile-memberships
  "SELECT team_id FROM team_profile_rel WHERE profile_id = ?
    ORDER BY team_id FOR SHARE NOWAIT")

(def ^:private sql:get-profile-teams
  "SELECT t.id, t.deleted_at, d.root_type, d.root_id, d.generation,
           EXISTS (SELECT 1 FROM root_only_deletion_marker AS marker
                    WHERE marker.object_type = 'team' AND marker.object_id = t.id) AS root_only,
          EXISTS (SELECT 1 FROM team_profile_rel AS member
                   WHERE member.team_id = t.id AND member.profile_id <> ?) AS has_participants
     FROM team AS t
     LEFT JOIN object_deletion_order AS d ON (d.object_type = 'team' AND d.object_id = t.id)
    WHERE t.id = ANY(?)
    ORDER BY t.id")

(def ^:private sql:lock-owned-default-project
  "SELECT p.id
     FROM project AS p
     JOIN project_profile_rel AS r ON (r.project_id = p.id)
    WHERE p.id = ? AND p.team_id = ? AND r.profile_id = ? AND r.is_owner
    FOR UPDATE OF p NOWAIT FOR SHARE OF r NOWAIT")

(defn get-locked-targets
  "Lock the owner's teams and verify the personal default pair. Check all
    owned teams for participants, including independent marks. Exclude root-only
    teams from the handoff. Return only live teams, teams of this order, and
    teams without an order for a fresh legacy handoff. Current, sole ownership
    grants that new handoff, not the date or origin of earlier marks."
  [{:keys [::db/conn]} {:keys [id default-team-id default-project-id]} order]
  (let [_       (db/exec! conn [sql:lock-profile-memberships id])
        teams   (db/exec! conn [sql:lock-profile-teams id])
        teams   (db/exec! conn [sql:get-profile-teams id (db/create-array conn "uuid" (mapv :id teams))])
        matches (fn [team]
                  (and (= "profile" (:root-type team))
                       (= id (:root-id team))
                       (= (:generation order) (:generation team))))
        targets (filterv #(and (not (:root-only %))
                               (or (nil? (:deleted-at %))
                                   (matches %)
                                   (and (nil? order) (nil? (:generation %)))))
                         teams)]
    (cond
      (and (or default-team-id default-project-id)
           (not (and (or (some #(= default-team-id (:id %)) targets)
                         (some #(and (= default-team-id (:id %)) (:root-only %)) teams))
                     (some? (db/exec-one! conn [sql:lock-owned-default-project
                                                default-project-id default-team-id id])))))
      {:blocked :unverified-defaults}

      (some :has-participants teams)
      {:blocked :owned-team-has-participants}

      :else
      {:targets targets})))

(defn record-targets
  "Persist the verified handoff before deleting the profile in this transaction."
  [cfg {:keys [id default-team-id default-project-id]} generation team-ids]
  (when (seq team-ids)
    (db/insert-many-chunked! cfg :profile-purge-target
                             [:team-id :profile-id :generation :default-project-id]
                             (mapv (fn [team-id]
                                     [team-id id generation (when (= team-id default-team-id) default-project-id)])
                                   team-ids))))

(def ^:private sql:lock-file-paths
  "SELECT f.id, f.deleted_at AS file_deleted_at,
          p.id AS project_id, p.deleted_at AS project_deleted_at,
          t.id AS team_id, t.deleted_at AS team_deleted_at
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
     JOIN team AS t ON (t.id = p.team_id)
    WHERE f.id = ANY(?) ORDER BY f.id FOR SHARE OF f, p, t SKIP LOCKED")

(def ^:private sql:lock-project-paths
  "SELECT p.id, p.id AS project_id, p.deleted_at AS project_deleted_at,
          t.id AS team_id, t.deleted_at AS team_deleted_at
     FROM project AS p
     JOIN team AS t ON (t.id = p.team_id)
    WHERE p.id = ANY(?) ORDER BY p.id FOR SHARE OF p, t SKIP LOCKED")

(def ^:private sql:lock-team-paths
  "SELECT id, id AS team_id, deleted_at AS team_deleted_at
     FROM team WHERE id = ANY(?) ORDER BY id FOR SHARE SKIP LOCKED")

(def ^:private sql:lock-marked-teams
  "SELECT id FROM team WHERE id = ANY(?) ORDER BY id FOR UPDATE SKIP LOCKED")

(def ^:private sql:lock-marked-projects
  "SELECT id FROM project WHERE id = ANY(?) ORDER BY id FOR UPDATE SKIP LOCKED")

(def ^:private sql:get-blocked-teams
  "SELECT t.id FROM team AS t WHERE t.id = ANY(?) AND (
       EXISTS (SELECT 1 FROM profile AS p WHERE p.default_team_id = t.id)
    OR EXISTS (SELECT 1 FROM project AS p JOIN profile AS r ON (r.default_project_id = p.id)
                WHERE p.team_id = t.id)
    OR EXISTS (SELECT 1 FROM team_profile_rel AS r JOIN profile AS p ON (p.id = r.profile_id)
                WHERE r.team_id = t.id AND r.is_owner AND p.deleted_at IS NOT NULL)
    OR EXISTS (SELECT 1 FROM object_deletion_order AS d
                WHERE d.object_type = 'team' AND d.object_id = t.id AND d.root_type = 'profile'
                  AND NOT EXISTS (SELECT 1 FROM profile_purge_target AS h
                                   WHERE h.team_id = t.id AND h.generation = d.generation
                                     AND h.profile_id = d.root_id))
   )")

(def ^:private sql:get-blocked-projects
  "SELECT p.id FROM project AS p WHERE p.id = ANY(?) AND (
       EXISTS (SELECT 1 FROM profile AS r WHERE r.default_project_id = p.id)
    OR EXISTS (SELECT 1 FROM object_deletion_order AS d
                WHERE d.object_type = 'project' AND d.object_id = p.id AND d.root_type = 'profile'
                  AND NOT EXISTS (SELECT 1 FROM profile_purge_target AS h
                                   WHERE h.team_id = p.team_id AND h.generation = d.generation
                                     AND h.profile_id = d.root_id))
   )")

(def ^:private sql:get-blocked-files
  "SELECT f.id FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
     JOIN object_deletion_order AS d ON (d.object_type = 'file' AND d.object_id = f.id)
    WHERE f.id = ANY(?) AND f.deleted_at IS NOT NULL AND d.root_type = 'profile'
      AND NOT EXISTS (SELECT 1 FROM profile_purge_target AS h
                       WHERE h.team_id = p.team_id AND h.generation = d.generation
                         AND h.profile_id = d.root_id)")

(defn- get-locked-ids
  [conn sql ids]
  (when (seq ids)
    (into #{} (map :id) (db/exec! conn [sql (db/create-array conn "uuid" ids)]))))

(defn- get-current-paths
  [conn object ids]
  (let [sql   (case object
                :file sql:lock-file-paths
                :project sql:lock-project-paths
                :team sql:lock-team-paths)
        ids   (db/create-array conn "uuid" ids)
        paths (db/exec! conn [sql ids])]
    ;; Re-read the paths after obtaining the locks, in case an ancestor
    ;; moved just before its row locked. Discard any path we did not lock.
    (into #{} paths)))

(defn get-unblocked-ids
  "Allow only locked paths whose marked ancestors have no pending account
   handoff. Live personal defaults do not block independent file purges.
   Take an exclusive lock on marked ancestors before checking profile
   references, so a new foreign key cannot attach in the gap."
  [{:keys [::db/conn]} object ids]
  (when (seq ids)
    (let [paths     (get-current-paths conn object ids)
          current  (get-current-paths conn object (mapv :id paths))
          paths    (filter paths current)
          teams    (into #{} (keep #(when (:team-deleted-at %) (:team-id %))) paths)
          projects (into #{} (keep #(when (:project-deleted-at %) (:project-id %))) paths)
          locked-t (get-locked-ids conn sql:lock-marked-teams teams)
          locked-p (get-locked-ids conn sql:lock-marked-projects projects)
          blocked-t (get-locked-ids conn sql:get-blocked-teams locked-t)
          blocked-p (get-locked-ids conn sql:get-blocked-projects locked-p)
          blocked-f (when (= :file object)
                      (get-locked-ids conn sql:get-blocked-files
                                      (into [] (keep #(when (:file-deleted-at %) (:id %))) paths)))]
      (when (or (seq blocked-t) (seq blocked-p) (seq blocked-f))
        (l/wrn :hint "deferring purge with a blocked profile handoff"
               :teams (count blocked-t) :team-id (first blocked-t)
               :projects (count blocked-p) :project-id (first blocked-p)
               :files (count blocked-f) :file-id (first blocked-f)))
      (into #{}
            (comp (filter (fn [{:keys [id project-id project-deleted-at team-id team-deleted-at]}]
                            (and (not (contains? blocked-f id))
                                 (or (nil? project-deleted-at)
                                     (and (contains? locked-p project-id) (not (contains? blocked-p project-id))))
                                 (or (nil? team-deleted-at)
                                     (and (contains? locked-t team-id) (not (contains? blocked-t team-id)))))))
                  (map :id))
            paths))))
