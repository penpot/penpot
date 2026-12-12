;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.library-purge
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as orders]
   [app.features.profile-purge :as profile-purge])
  (:import
   (java.sql SQLTransientException)))

(defn enabled?
  "Legacy file cleanup preserves branches owned by purge jobs."
  []
  true)

(defn file-jobs-enabled?
  []
  true)

(defn independent-file-order?
  [id {:keys [root-type root-id]}]
  (and (= :file root-type) (= id root-id)))

(defn project-jobs-enabled?
  []
  true)

(defn team-jobs-enabled?
  []
  true)

(defn- get-due-order
  [conn object id deadline]
  (when (and deadline (not (ct/is-after? deadline (ct/now)))
             (not (deletion-model/registered? conn object id)))
    (let [{:keys [root-type root-id] :as order} (orders/get-deletion-order conn object id)]
      (when (and (= object root-type) (= id root-id))
        order))))

(defn get-due-project-order
  "Resolve the purge authority from the locked project, not the child."
  [conn {:keys [project-id project-deleted-at]}]
  (when (project-jobs-enabled?)
    (get-due-order conn :project project-id project-deleted-at)))

(defn get-due-team-order
  "Resolve the purge authority from the locked team, not its descendants."
  [conn {:keys [team-id team-deleted-at]}]
  (when (and (team-jobs-enabled?) team-deleted-at (not (ct/is-after? team-deleted-at (ct/now)))
             (not (deletion-model/registered? conn :team team-id)))
    (let [{:keys [root-type root-id generation] :as order} (orders/get-deletion-order conn :team team-id)]
      (when (or (and (= :team root-type) (= team-id root-id))
                (and (profile-purge/jobs-enabled?) (= :profile root-type)
                     (:verified (db/exec-one! conn ["SELECT EXISTS (SELECT 1 FROM profile_purge_target
                                                                     WHERE team_id = ? AND profile_id = ? AND generation = ?) AS verified"
                                                    team-id root-id generation]))))
        order))))

(def ^:private sql:get-marked-files
  "SELECT f.id FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
     JOIN team AS t ON (t.id = p.team_id)
    WHERE f.id = ANY(?)
       AND (f.deleted_at IS NOT NULL OR p.deleted_at IS NOT NULL OR t.deleted_at IS NOT NULL)")

(def ^:private sql:get-owned-files
  "SELECT f.id FROM file AS f
     JOIN object_deletion_order AS d ON (d.object_type = 'file' AND d.object_id = f.id)
    WHERE f.id = ANY(?) AND f.deleted_at IS NOT NULL
       AND d.root_type = 'file' AND d.root_id = f.id")

(def ^:private sql:get-project-owned-files
  (str sql:get-owned-files
       " UNION ALL
         SELECT f.id FROM file AS f
          JOIN project AS p ON (p.id = f.project_id)
          JOIN object_deletion_order AS d ON (d.object_type = 'project' AND d.object_id = p.id)
         WHERE f.id = ANY(?) AND p.deleted_at IS NOT NULL
           AND d.root_type = 'project' AND d.root_id = p.id"))

(def ^:private sql:get-team-owned-files
  (str sql:get-project-owned-files
       " UNION ALL
         SELECT f.id FROM file AS f
          JOIN project AS p ON (p.id = f.project_id)
          JOIN team AS t ON (t.id = p.team_id)
          JOIN object_deletion_order AS d ON (d.object_type = 'team' AND d.object_id = t.id)
         WHERE f.id = ANY(?) AND t.deleted_at IS NOT NULL
           AND ((d.root_type = 'team' AND d.root_id = t.id) OR (? AND d.root_type = 'profile'))"))

(def ^:private sql:get-owned-projects
  "SELECT object_id AS id FROM object_deletion_order
    WHERE object_type = 'project' AND object_id = ANY(?)
      AND root_type = 'project' AND root_id = object_id")

(def ^:private sql:get-team-owned-projects
  (str sql:get-owned-projects
       " UNION ALL
         SELECT p.id FROM project AS p
          JOIN team AS t ON (t.id = p.team_id)
          JOIN object_deletion_order AS d ON (d.object_type = 'team' AND d.object_id = t.id)
         WHERE p.id = ANY(?) AND t.deleted_at IS NOT NULL
           AND ((d.root_type = 'team' AND d.root_id = t.id) OR (? AND d.root_type = 'profile'))"))

(defn get-owned-projects
  "Check after locking the marked projects in the collector."
  [{:keys [::db/conn]} ids]
  (when (and (project-jobs-enabled?) (seq ids))
    (let [ids (db/create-array conn "uuid" ids)
          sql (if (team-jobs-enabled?)
                [sql:get-team-owned-projects ids ids (profile-purge/jobs-enabled?)]
                [sql:get-owned-projects ids])]
      (into #{} (map :id) (db/exec! conn sql)))))

(defn get-owned-teams
  "Check after locking marked teams, including from the font collector."
  [{:keys [::db/conn]} ids]
  (when (and (team-jobs-enabled?) (seq ids))
    (let [sql "SELECT t.id FROM team AS t
                JOIN object_deletion_order AS d ON (d.object_type = 'team' AND d.object_id = t.id)
               WHERE t.id = ANY(?) AND t.deleted_at IS NOT NULL
                 AND ((d.root_type = 'team' AND d.root_id = t.id) OR (? AND d.root_type = 'profile'))"]
      (into #{} (map :id) (db/exec! conn [sql (db/create-array conn "uuid" ids) (profile-purge/jobs-enabled?)])))))

(defn get-marked-files
  "Check the hierarchy inside the collector's write transaction, after
   locking the paths. Marked branches no longer belong to the legacy file
   collectors once library preservation is enabled."
  [{:keys [::db/conn]} ids]
  (when (and (enabled?) (seq ids))
    (let [ids (db/create-array conn "uuid" ids)
          sql (cond
                (team-jobs-enabled?) [sql:get-team-owned-files ids ids ids (profile-purge/jobs-enabled?)]
                (project-jobs-enabled?) [sql:get-project-owned-files ids ids]
                (file-jobs-enabled?) [sql:get-owned-files ids]
                :else [sql:get-marked-files ids])]
      (into #{} (map :id) (db/exec! conn sql)))))

(defn lock-team-graph
  "Serialize changes to the same team's dependency graph. Do not wait
   while holding file or project row locks."
  [conn team-id]
  (when-not (:locked (db/exec-one! conn ["SELECT pg_try_advisory_xact_lock(736813, ?) AS locked"
                                         (int (hash team-id))]))
    (throw (SQLTransientException. "Library dependency graph is busy"))))

(defn lock-team-graphs
  [conn team-ids]
  (run! #(lock-team-graph conn %) (sort (set team-ids))))

(def ^:private sql:get-file-teams
  "SELECT f.id, p.team_id FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
    WHERE f.id = ANY(?) ORDER BY f.id")

(defn lock-file-graphs
  "Serialize changes to the graphs of the files' teams."
  [conn ids]
  (let [ids   (db/create-array conn "uuid" ids)
        paths (db/exec! conn [sql:get-file-teams ids])]
    (lock-team-graphs conn (map :team-id paths))
    (when-not (= paths (db/exec! conn [sql:get-file-teams ids]))
      (throw (SQLTransientException. "Library dependency graph moved")))))
