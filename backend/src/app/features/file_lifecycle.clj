;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.file-lifecycle
  (:require
   [app.common.exceptions :as ex]
   [app.db :as db])
  (:import
   java.sql.SQLException
   java.sql.SQLTransientException))

(defn lock-rows
  "Execute a NOWAIT row lock query and classify contention as retryable."
  [execute conn query]
  (try
    (execute conn query)
    (catch SQLException cause
      (if (db/lock-not-available? cause)
        (throw (SQLTransientException. "Resource hierarchy is busy" cause))
        (throw cause)))))

(defn- raise-not-found
  []
  (ex/raise :type :not-found :code :object-not-found :hint "object not found"))

(defn- lock-live-row
  [conn query]
  (or (lock-rows db/exec-one! conn query)
      (raise-not-found)))

(defn- lock-live-path
  [conn sql locks id]
  (let [path (lock-live-row conn [(str sql locks) id])]
    ;; A concurrent move may have committed between the first statement's
    ;; snapshot and lock acquisition. Do not write under different ancestors
    ;; than the ones we locked.
    (when-not (= path (db/exec-one! conn [sql id]))
      (throw (SQLTransientException. "Resource hierarchy changed while locking")))
    path))

(defn lock-live-team
  "Hold a shared lock on a live team until the caller's write transaction
   ends. Check permissions separately. Contention is retryable."
  [conn team-id]
  (lock-live-row conn ["SELECT id FROM team
                         WHERE id = ? AND deleted_at IS NULL
                           FOR SHARE NOWAIT" team-id]))

(def ^:private sql:get-live-project-path
  "SELECT p.id AS project_id, t.id AS team_id
     FROM project AS p
     JOIN team AS t ON t.id = p.team_id
    WHERE p.id = ?
      AND p.deleted_at IS NULL
      AND t.deleted_at IS NULL")

(defn lock-live-project-path
  "Return the live project path and hold locks until the transaction ends.
   Select write modes for any rows the caller will update."
  ([conn project-id]
   (lock-live-project-path conn project-id :share))
  ([conn project-id mode]
   (let [locks (case mode
                 :share " FOR SHARE OF p, t NOWAIT"
                 :write-project " FOR NO KEY UPDATE OF p NOWAIT FOR SHARE OF t NOWAIT"
                 :write-project-and-team " FOR NO KEY UPDATE OF p, t NOWAIT")]
     (lock-live-path conn sql:get-live-project-path locks project-id))))

(defn lock-live-project-for-update
  "Wait for the project lock used by project moves and imports, then take
   a shared lock on its current live team without waiting."
  [conn project-id]
  (let [project (or (db/exec-one! conn ["SELECT id, team_id FROM project
                                         WHERE id = ? AND deleted_at IS NULL
                                           FOR NO KEY UPDATE" project-id])
                    (raise-not-found))]
    (lock-live-team conn (:team-id project))
    project))

(def ^:private sql:get-live-file-path
  "SELECT f.id AS file_id, p.id AS project_id, t.id AS team_id
     FROM file AS f
     JOIN project AS p ON p.id = f.project_id
     JOIN team AS t ON t.id = p.team_id
    WHERE f.deleted_at IS NULL
      AND p.deleted_at IS NULL
      AND t.deleted_at IS NULL")

(defn lock-live-file-path
  "Return the live file's path and hold the selected locks until the caller's
   transaction ends. Save modes lock only the team and require the file row
   to be locked already; the project can change after the path check.
   Select write modes for rows the caller will update to avoid lock upgrades.
   Check permissions separately.
  Contention is retryable: move and restore can use another lock order."
  ([conn file-id]
   (lock-live-file-path conn file-id :share))
  ([conn file-id mode]
   (let [locks (case mode
                 :share " FOR SHARE OF t, p, f NOWAIT"
                 :write-file " FOR NO KEY UPDATE OF f NOWAIT FOR SHARE OF t, p NOWAIT"
                 :save " FOR SHARE OF t NOWAIT"
                 :save-with-team-update " FOR NO KEY UPDATE OF t NOWAIT")]
     (lock-live-path conn (str sql:get-live-file-path " AND f.id = ?") locks file-id))))

(defn lock-live-file-paths-for-move
  "Lock every moving file, its project for the timestamp update, and its
   live team. Reject the whole selection if any file is missing or deleted."
  [conn ids]
  (let [fids  (db/create-array conn "uuid" ids)
        sql   (str sql:get-live-file-path " AND f.id = ANY(?) ORDER BY f.id")
        locks " FOR UPDATE OF f NOWAIT FOR NO KEY UPDATE OF p NOWAIT FOR SHARE OF t NOWAIT"
        paths (lock-rows db/exec! conn [(str sql locks) fids])]
    (when (not= (count ids) (count paths))
      (raise-not-found))
    (when (not= paths (db/exec! conn [sql fids]))
      (throw (SQLTransientException. "Resource hierarchy changed while locking")))
    paths))

(def ^:private sql:try-lock-team-library-links
  "Do not wait for another graph writer while holding file or project rows."
  "SELECT pg_try_advisory_xact_lock(736813, ?) AS locked")

(defn try-lock-team-library-links
  "Return false if another transaction owns the team graph."
  [conn team-id]
  (:locked (db/exec-one! conn [sql:try-lock-team-library-links (int (hash team-id))])))

(defn lock-team-library-links
  "Serialize changes to the same team's dependency graph. Do not wait
   while holding file or project row locks."
  [conn team-id]
  (when-not (try-lock-team-library-links conn team-id)
    (throw (SQLTransientException. "Library dependency graph is busy"))))

(defn lock-teams-library-links
  [conn team-ids]
  (run! #(lock-team-library-links conn %) (sort (set team-ids))))

(def ^:private sql:get-file-teams
  "SELECT f.id, p.team_id FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
    WHERE f.id = ANY(?) ORDER BY f.id")

(defn lock-file-library-links
  "Serialize changes to the graphs of the files' teams."
  [conn ids]
  (let [ids   (db/create-array conn "uuid" ids)
        paths (db/exec! conn [sql:get-file-teams ids])]
    (lock-teams-library-links conn (map :team-id paths))
    (when-not (= paths (db/exec! conn [sql:get-file-teams ids]))
      (throw (SQLTransientException. "Library dependency graph moved")))))

(defn update-project-modified-at
  "Advance a project's timestamp without moving it backwards."
  [conn project-id modified-at]
  (db/exec-one! conn ["UPDATE project SET modified_at = GREATEST(modified_at, ?)
                        WHERE id = ?" modified-at project-id]))
