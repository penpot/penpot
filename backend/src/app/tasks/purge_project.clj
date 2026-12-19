;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-project
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.features.profile-purge :as profile-purge]
   [app.features.root-only-profile-purge :as root-profile]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.tasks.purge-authorization :as authorization]
   [app.tasks.purge-queue :as queue]
   [app.tasks.purge-reason :as reason]
   [integrant.core :as ig]))

(def ^:private schema:params reason/schema:project-params)

(defn- execute-reason-purge
  [{:keys [::db/conn] :as cfg} {:keys [project-id reason] :as params}]
  (let [root-type (get-in reason [:root :type])
        root-id   (get-in reason [:root :id])
        path      (authorization/get-locked-authorization conn :project params)]
    (if-not path
      {:deleted false}
      (do
        (when-not (if (= root-type :profile)
                    (not (:referenced (db/exec-one! conn ["SELECT EXISTS (
                                                            SELECT 1 FROM profile WHERE id <> ?
                                                              AND (default_project_id = ? OR default_team_id = ?)
                                                          ) AS referenced"
                                                          root-id project-id (:team-id path)])))
                    (and (contains? (profile-purge/get-unblocked-ids cfg root-type [root-id] (:root reason)) root-id)
                         (contains? (profile-purge/get-unblocked-ids cfg :project [project-id] (:root reason)) project-id)))
          (ex/raise :type :conflict :code :project-purge-blocked
                    :hint "project deletion is waiting for its account or a lock"))
        (if (:has-files (db/exec-one! conn ["SELECT EXISTS (SELECT 1 FROM file WHERE project_id = ?) AS has_files"
                                            project-id]))
          (do
            (queue/schedule-reason-children cfg :project :file params)
            :waiting-children)
          (do
            (when (and (= root-type :profile)
                       (not (root-profile/clear-final-default conn :project (assoc params :profile-id root-id))))
              (ex/raise :type :conflict :code :project-purge-blocked
                        :hint "project deletion is waiting for its account or a lock"))
            (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
            (db/delete! conn :project {:id project-id})
            (audit/submit-hard-delete-event cfg "purge-project" :project-ids [project-id] {:reason reason})
            {:deleted true}))))))

(defn- execute
  [cfg {:keys [reason] :as params}]
  (if reason
    (execute-reason-purge cfg params)
    {:deleted false}))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-project
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean] [:waiting {:optional true} :boolean]]
   ::jobs/handler (queue/with-purge-transaction cfg execute)})
