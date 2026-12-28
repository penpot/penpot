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
   [app.db :as db]))

(defn jobs-enabled?
  "Profile purge is handled by purge jobs."
  []
  true)

(defn check-job-admission
  "Serialize new job references with profile marks and the final delete."
  [conn id]
  (when id
    (let [{:keys [deleted-at]} (db/exec-one! conn ["SELECT deleted_at FROM profile WHERE id = ? FOR SHARE NOWAIT" id])]
      (when (and deleted-at (not (ct/is-after? deleted-at (ct/now))))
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
   )")

(def ^:private sql:get-blocked-projects
  "SELECT p.id FROM project AS p WHERE p.id = ANY(?) AND (
       EXISTS (SELECT 1 FROM profile AS r WHERE r.default_project_id = p.id)
   )")

(defn- get-ids
  [conn sql ids]
  (when (seq ids)
    (into #{} (map :id) (db/exec! conn [sql (db/create-array conn "uuid" ids)]))))

(defn- get-blocked-ids
  [conn team-ids project-ids]
  (let [teams    (get-ids conn sql:get-blocked-teams team-ids)
        projects (get-ids conn sql:get-blocked-projects project-ids)]
    (when (or (seq teams) (seq projects))
      (l/wrn :hint "deferring purge with blocked profile references"
             :teams (count teams) :team-id (first teams)
             :projects (count projects) :project-id (first projects)))
    [teams projects]))

(defn blocked-locked-path?
  "Check profile blockers on a path already locked by purge authorization in
   this transaction. A team scope checks only the team; project and file
   scopes also check the project. Non-nil due flags denote deletion marks,
   including future ones."
  [conn scope {:keys [team-id team-due project-id project-due]}]
  (let [team-ids         (when (some? team-due) [team-id])
        project-ids      (case scope
                           (:file :project) (when (some? project-due) [project-id])
                           :team nil)
        [teams projects] (get-blocked-ids conn team-ids project-ids)]
    (boolean (or (seq teams) (seq projects)))))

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
  "Allow locked paths whose marked ancestors are not protected by profile
   references. Lock marked ancestors before checking those references."
  ([cfg object ids]
   (get-unblocked-ids cfg object ids nil))
  ([{:keys [::db/conn]} object ids _root]
   (when (seq ids)
     (let [paths                 (get-current-paths conn object ids)
           current               (get-current-paths conn object (mapv :id paths))
           paths                 (filter paths current)
           teams                 (into #{} (keep #(when (:team-deleted-at %) (:team-id %))) paths)
           projects              (into #{} (keep #(when (:project-deleted-at %) (:project-id %))) paths)
           locked-t              (get-ids conn sql:lock-marked-teams teams)
           locked-p              (get-ids conn sql:lock-marked-projects projects)
           [blocked-t blocked-p] (get-blocked-ids conn locked-t locked-p)]
       (into #{}
             (comp (filter (fn [{:keys [project-id project-deleted-at team-id team-deleted-at]}]
                             (and (or (nil? project-deleted-at)
                                      (and (contains? locked-p project-id) (not (contains? blocked-p project-id))))
                                  (or (nil? team-deleted-at)
                                      (and (contains? locked-t team-id) (not (contains? blocked-t team-id)))))))
                   (map :id))
             paths)))))
