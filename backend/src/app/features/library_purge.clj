;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.library-purge
  (:require
   [app.db :as db])
  (:import
   (java.sql SQLTransientException)))

(defn enabled?
  "Legacy file cleanup preserves branches owned by purge jobs."
  []
  true)

(defn file-jobs-enabled?
  []
  true)

(defn project-jobs-enabled?
  []
  true)

(defn team-jobs-enabled?
  []
  true)

(def ^:private sql:get-marked-files
  "SELECT f.id FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
     JOIN team AS t ON (t.id = p.team_id)
    WHERE f.id = ANY(?)
       AND (f.deleted_at IS NOT NULL OR p.deleted_at IS NOT NULL OR t.deleted_at IS NOT NULL)")

(defn get-marked-files
  "Check the hierarchy inside the collector's write transaction, after
   locking the paths. Marked branches no longer belong to the legacy file
   collectors once library preservation is enabled."
  [{:keys [::db/conn]} ids]
  (when (and (enabled?) (seq ids))
    (let [ids (db/create-array conn "uuid" ids)]
      (into #{} (map :id) (db/exec! conn [sql:get-marked-files ids])))))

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
