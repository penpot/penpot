;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-profile
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.tasks.profile-purge-data :as profile-data]
   [app.tasks.purge-authorization :as authorization]
   [app.tasks.purge-continuation :as continuation]
   [app.tasks.purge-queue :as queue]
   [app.tasks.purge-reason :as reason]
   [integrant.core :as ig])
  (:import
   java.sql.SQLTransientException))

(def ^:private schema:params reason/schema:profile-params)

(defn- execute-purge
  [{:keys [::db/conn] :as cfg} {:keys [profile-id generation legacy]}]
  (or
   (when (profile-purge/jobs-enabled?)
     (when-let [row (lifecycle/lock-rows db/exec-one! conn ["SELECT id, deleted_at, default_team_id, default_project_id, photo_id
                                                             FROM profile WHERE id = ? FOR UPDATE NOWAIT"
                                                            profile-id])]
       (when (and (:deleted-at row) (not (ct/is-after? (:deleted-at row) (ct/now))))
         (let [order (orders/get-deletion-order conn :profile profile-id)]
           (when (if legacy (nil? order) (profile-data/own-order? profile-id generation order))
             (if-let [blocked (profile-data/prepare-deleted-profile cfg row order)]
               {:deleted false :blocked (name blocked)}
               (do
                 (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                 (profile-data/delete-profile cfg row)
                 (when-not legacy
                   (audit/submit-hard-delete-event cfg "purge-profile" :profile-ids [profile-id]))
                 {:deleted true})))))))
   {:deleted false}))

(defn- get-locked-owned-teams
  [conn profile-id]
  ;; Lock all of this profile's memberships before selecting owners. Holding
  ;; each team lock prevents a new member attaching while admission runs.
  (lifecycle/lock-rows db/exec! conn
                       ["SELECT team_id FROM team_profile_rel WHERE profile_id = ?
                         ORDER BY team_id FOR SHARE NOWAIT" profile-id])
  (let [teams (lifecycle/lock-rows db/exec! conn
                                   ["SELECT t.id FROM team t JOIN team_profile_rel r ON r.team_id = t.id
                                    WHERE r.profile_id = ? AND r.is_owner
                                    ORDER BY t.id FOR UPDATE OF t NOWAIT" profile-id])
        ids   (mapv :id teams)]
    (when (seq ids)
      (lifecycle/lock-rows db/exec! conn
                           ["SELECT team_id, profile_id FROM team_profile_rel
                             WHERE team_id = ANY(?) ORDER BY team_id, profile_id FOR SHARE NOWAIT"
                            (db/create-array conn "uuid" ids)]))
    (db/exec-one! conn ["SELECT EXISTS (
                           SELECT 1 FROM team_profile_rel AS owner
                            WHERE owner.profile_id = ? AND owner.is_owner
                         ) AS present,
                         EXISTS (
                           SELECT 1 FROM team_profile_rel AS owner
                            WHERE owner.profile_id = ? AND owner.is_owner
                              AND NOT EXISTS (
                                SELECT 1 FROM team_profile_rel AS member
                                 WHERE member.team_id = owner.team_id
                                   AND member.profile_id <> owner.profile_id)
                         ) AS eligible" profile-id profile-id])))

(defn- execute-reason-purge
  [{:keys [::db/conn] :as cfg} {:keys [profile-id reason] :as params}]
  (let [path (authorization/get-locked-authorization conn :profile params)]
    (if-not (:root-only path)
      (do (continuation/forget cfg :profile params)
          {:deleted false})
      (let [{:keys [present eligible]} (get-locked-owned-teams conn profile-id)]
        (cond
          eligible
          (let [free (queue/get-free-slots conn (cf/get :tenant))]
            (when (nil? free)
              (throw (SQLTransientException. "Purge admission lock is busy")))
            (when (pos? free)
              (queue/schedule-reason-children cfg :profile :team params (min 8 free)))
            (continuation/register cfg :profile params)
            {:deleted false :waiting true})

          present
          (do (continuation/forget cfg :profile params)
              {:deleted false :blocked "owned-team-has-participants"})

          :else
          (let [{:keys [default-team-id default-project-id] :as row}
                (db/exec-one! conn ["SELECT id, photo_id, default_team_id, default_project_id
                                        FROM profile WHERE id = ?" profile-id])]
            (continuation/forget cfg :profile params)
            (if (or default-team-id default-project-id)
              {:deleted false :blocked "unverified-defaults"}
              (do
                (queue/forget-reason-cursors cfg :profile profile-id)
                (model/forget conn :profile profile-id)
                (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                (profile-data/delete-profile cfg row)
                (audit/submit-hard-delete-event cfg "purge-profile" :profile-ids [profile-id] {:reason reason})
                {:deleted true}))))))))

(defn- execute
  [cfg params]
  (if (contains? params :reason)
    (execute-reason-purge cfg params)
    (execute-purge cfg params)))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-profile
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean] [:blocked {:optional true} :string]
                         [:waiting {:optional true} :boolean]]
   ::jobs/handler (queue/with-purge-transaction cfg execute)})
