;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-file
  "Coordinate and execute one atomic file purge."
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.library-purge :as libraries]
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.tasks.file-purge-data :as purge-data]
   [app.tasks.purge-authorization :as authorization]
   [app.tasks.purge-queue :as queue]
   [app.tasks.purge-reason :as reason]
   [integrant.core :as ig]))

(def ^:private schema:params reason/schema:file-params)

(defn- delete-file
  ([cfg file-id] (delete-file cfg file-id nil))
  ([{:keys [::db/conn] :as cfg} file-id reason]
   (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
   (purge-data/delete-descendants cfg file-id)
   ;; Sync is not covered by the file_library_rel foreign keys.
   (db/delete! conn :file-library-sync {:file-id file-id})
   (db/delete! conn :file-library-sync {:library-file-id file-id})
   (db/delete! conn :file {:id file-id})
   (if reason
     (audit/submit-hard-delete-event cfg "purge-file" :file-ids [file-id] {:reason reason})
     (audit/submit-hard-delete-event cfg "purge-file" :file-ids [file-id]))))

(defn- default-project-authorized?
  [conn profile-id team-id project-id]
  (let [{:keys [default-team-id default-project-id]}
        (db/exec-one! conn ["SELECT default_team_id, default_project_id FROM profile WHERE id = ?" profile-id])]
    (if (= default-project-id project-id)
      (let [members (lifecycle/lock-rows db/exec! conn
                                         ["SELECT profile_id, is_owner FROM project_profile_rel
                                            WHERE project_id = ? ORDER BY profile_id FOR SHARE NOWAIT"
                                          project-id])]
        (and (= default-team-id team-id)
             (= 1 (count members))
             (= profile-id (:profile-id (first members)))
             (:is-owner (first members))))
      true)))

(defn- execute-reason-purge
  [{:keys [::db/conn] :as cfg} {:keys [file-id reason] :as params}]
  (if-let [{:keys [team-id project-id project-due team-due]}
           (authorization/get-locked-authorization conn :file params)]
    (let [{root-type :type root-id :id} (:root reason)
          [object id] (case root-type
                        :file [:file file-id]
                        :project [:project root-id]
                        :team [:team root-id]
                        :profile [:file file-id])
          blocked (if (= root-type :profile)
                    (or
                     (not (default-project-authorized? conn root-id team-id project-id))
                     (do
                       ;; The team lock prevents path changes. Lock each project
                       ;; before checking defaults so a new FK cannot attach.
                       (lifecycle/lock-rows db/exec! conn
                                            ["SELECT id FROM project WHERE team_id = ? ORDER BY id FOR UPDATE NOWAIT"
                                             team-id])
                       (:referenced
                        (db/exec-one! conn ["SELECT EXISTS (
                                              SELECT 1 FROM profile WHERE id <> ? AND default_team_id = ?
                                              UNION ALL
                                              SELECT 1 FROM profile r JOIN project p ON p.id = r.default_project_id
                                               WHERE r.id <> ? AND p.team_id = ?
                                            ) AS referenced"
                                            root-id team-id root-id team-id]))))
                    (and (or (some? project-due) (some? team-due))
                         (not (contains? (profile-purge/get-unblocked-ids cfg object [id] (:root reason)) id))))]
      (when blocked
        (ex/raise :type :conflict
                  :code :file-purge-blocked
                  :hint "file deletion is waiting for its account or a lock"))
      (libraries/lock-team-graph conn team-id)
      (delete-file cfg file-id reason)
      {:deleted true})
    {:deleted false}))

(defn- execute
  [cfg {:keys [reason] :as params}]
  (if reason
    (execute-reason-purge cfg params)
    {:deleted false}))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-file
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map
                         [:deleted :boolean]]
   ::jobs/handler (queue/with-purge-transaction cfg execute)})
