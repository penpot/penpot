;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-project
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.library-purge :as libraries]
   [app.features.profile-purge :as profile-purge]
   [app.features.root-only-profile-purge :as root-profile]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.tasks.legacy-purge :as legacy-purge]
   [app.tasks.purge-authorization :as authorization]
   [app.tasks.purge-continuation :as continuation]
   [app.tasks.purge-queue :as queue]
   [app.tasks.purge-reason :as reason]
   [app.worker :as-alias wrk]
   [integrant.core :as ig])
  (:import
   (java.sql SQLTransientException)))

(def ^:private schema:params reason/schema:project-params)

(def ^:private sql:project-path
  "SELECT p.id AS project_id, p.deleted_at AS project_deleted_at, p.team_id, t.deleted_at AS team_deleted_at
     FROM project AS p JOIN team AS t ON (t.id = p.team_id)
    WHERE p.id = ?")

(defn- get-locked-project
  [conn {:keys [project-id generation team-id]}]
  (when-let [path (lifecycle/lock-rows db/exec-one! conn
                                       [(str sql:project-path " FOR UPDATE OF p NOWAIT FOR SHARE OF t NOWAIT")
                                        project-id])]
    (when-not (= path (db/exec-one! conn [sql:project-path project-id]))
      (throw (SQLTransientException. "Project path changed while locking")))
    (let [team  (libraries/get-due-team-order conn path)
          order (if team-id
                  (when (= team-id (:team-id path)) team)
                  (when-not team (libraries/get-due-project-order conn path)))]
      (when (and (= generation (:generation order)) (:propagated-at order))
        path))))

(defn- schedule-files
  [{:keys [::db/conn] :as cfg} {:keys [project-id generation] :as params} free]
  (let [limit (min 8 free)]
    (when (pos? limit)
      (queue/schedule-children conn :project project-id :file generation limit
                               #(queue/submit-file cfg (assoc params :file-id %))))))

(defn- execute-purge
  [{:keys [::db/conn] :as cfg} {:keys [project-id team-id] :as params}]
  (when-not (libraries/project-jobs-enabled?)
    (ex/raise :type :restriction
              :code :project-purge-disabled
              :hint "the project purge job is not enabled"
              ::wrk/non-retryable true))
  (if (get-locked-project conn params)
    (let [[object id] (if team-id [:team team-id] [:project project-id])]
      (when-not (contains? (profile-purge/get-unblocked-ids cfg object [id]) id)
        (ex/raise :type :conflict
                  :code :project-purge-blocked
                  :hint "project deletion is waiting for its account or a lock"))
      ;; A plain read sees locked files too. The project write lock
      ;; prevents a new child reference from attaching during finalization.
      (if (:has-files (db/exec-one! conn ["SELECT EXISTS (SELECT 1 FROM file WHERE project_id = ?) AS has_files"
                                          project-id]))
        (let [free (queue/get-free-slots conn (cf/get :tenant))]
          (when (nil? free)
            (throw (SQLTransientException. "Purge admission lock is busy")))
          (continuation/register cfg :project params)
          (schedule-files cfg params free)
          {:deleted false :waiting true})
        (do
          (continuation/forget cfg :project params)
          (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
          (db/delete! conn :project {:id project-id})
          (orders/forget-orders cfg :project [project-id])
          (audit/submit-hard-delete-event cfg "purge-project" :project-ids [project-id])
          {:deleted true})))
    (do
      (continuation/forget cfg :project params)
      {:deleted false})))

(defn- execute-reason-purge
  [{:keys [::db/conn] :as cfg} {:keys [project-id reason] :as params}]
  (let [root-type (get-in reason [:root :type])
        root-id   (get-in reason [:root :id])
        path      (authorization/get-locked-authorization conn :project params)]
    (if-not (:root-only path)
      (do (continuation/forget cfg :project params)
          {:deleted false})
      (do
        (when-not (if (= root-type :profile)
                    (not (:referenced (db/exec-one! conn ["SELECT EXISTS (
                                                            SELECT 1 FROM profile WHERE id <> ?
                                                              AND (default_project_id = ? OR default_team_id = ?)
                                                          ) AS referenced"
                                                          root-id project-id (:team-id path)])))
                    (and (contains? (profile-purge/get-unblocked-ids cfg root-type [root-id]) root-id)
                         (contains? (profile-purge/get-unblocked-ids cfg :project [project-id]) project-id)))
          (ex/raise :type :conflict :code :project-purge-blocked
                    :hint "project deletion is waiting for its account or a lock"))
        (if (:has-files (db/exec-one! conn ["SELECT EXISTS (SELECT 1 FROM file WHERE project_id = ?) AS has_files"
                                            project-id]))
          (let [free (queue/get-free-slots conn (cf/get :tenant))]
            (when (nil? free)
              (throw (SQLTransientException. "Purge admission lock is busy")))
            (continuation/register cfg :project params)
            (when (pos? free)
              (queue/schedule-reason-children cfg :project :file params (min 8 free)))
            {:deleted false :waiting true})
          (do
            (when (and (= root-type :profile)
                       (not (root-profile/clear-final-default conn :project (assoc params :profile-id root-id))))
              (ex/raise :type :conflict :code :project-purge-blocked
                        :hint "project deletion is waiting for its account or a lock"))
            (continuation/forget cfg :project params)
            (queue/forget-reason-cursors cfg :project project-id)
            (model/forget conn :project project-id)
            (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
            (db/delete! conn :project {:id project-id})
            (orders/forget-orders cfg :project [project-id])
            (audit/submit-hard-delete-event cfg "purge-project" :project-ids [project-id] {:reason reason})
            {:deleted true}))))))

(defn- execute-collector-purge
  [{:keys [::db/conn] :as cfg} {:keys [project-id] :as params}]
  (let [target (legacy-purge/get-locked-target cfg :project project-id)]
    (cond
      (nil? target)
      (do (continuation/forget cfg :project params) {:deleted false})

      (:present (db/exec-one! conn ["SELECT EXISTS (SELECT 1 FROM file WHERE project_id = ?) AS present"
                                    project-id]))
      ;; Wait for the independent file path; the legacy project does not
      ;; grant deletion authority over its children.
      (do
        (if (:present (db/exec-one! conn ["SELECT EXISTS (
                                            SELECT 1 FROM file WHERE project_id = ?
                                              AND (deleted_at IS NULL OR deleted_at > now())
                                          ) AS present" project-id]))
          (continuation/forget cfg :project params)
          (continuation/register cfg :project params))
        {:deleted false :waiting true})

      :else
      (do
        (continuation/forget cfg :project params)
        (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
        (db/delete! conn :project {:id project-id})
        (orders/forget-orders cfg :project [project-id])
        (audit/submit-hard-delete-event cfg "purge-project" :project-ids [project-id])
        {:deleted true}))))

(defn- execute
  [cfg {:keys [reason legacy] :as params}]
  (cond
    reason (execute-reason-purge cfg params)
    legacy (execute-collector-purge cfg params)
    :else (execute-purge cfg params)))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-project
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean] [:waiting {:optional true} :boolean]]
   ::jobs/handler (queue/with-purge-transaction cfg execute)})
