;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-team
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
   [app.tasks.purge-storage :as storage]
   [integrant.core :as ig]))

(def ^:private schema:params reason/schema:team-params)

(defn- execute-reason-purge
  [{:keys [::db/conn] :as cfg} {:keys [team-id reason] :as params}]
  (let [root-type (get-in reason [:root :type])
        root-id   (get-in reason [:root :id])
        path      (authorization/get-locked-authorization conn :team params)]
    (if-not path
      {:deleted false}
      (do
        (when-not (if (= root-type :profile)
                    (not (:referenced (db/exec-one! conn ["SELECT EXISTS (
                                                            SELECT 1 FROM profile WHERE id <> ? AND default_team_id = ?
                                                            UNION ALL
                                                            SELECT 1 FROM profile r JOIN project p ON p.id = r.default_project_id
                                                             WHERE r.id <> ? AND p.team_id = ?
                                                          ) AS referenced"
                                                          root-id team-id root-id team-id])))
                    (contains? (profile-purge/get-unblocked-ids cfg :team [team-id] (:root reason)) team-id))
          (ex/raise :type :conflict :code :team-purge-blocked
                    :hint "team deletion is waiting for its account or a lock"))
        (let [{:keys [has-projects has-fonts photo-id]}
              (db/exec-one! conn ["SELECT photo_id,
                                          EXISTS (SELECT 1 FROM project WHERE team_id = ?) AS has_projects,
                                          EXISTS (SELECT 1 FROM team_font_variant WHERE team_id = ?) AS has_fonts
                                     FROM team WHERE id = ?" team-id team-id team-id])]
          (if (or has-projects has-fonts)
            (do
              (queue/schedule-reason-children cfg :team :project params)
              (queue/schedule-reason-children cfg :team :team-font-variant params)
              :waiting-children)
            (do
              (when (and (= root-type :profile)
                         (not (root-profile/clear-final-default conn :team (assoc params :profile-id root-id))))
                (ex/raise :type :conflict :code :team-purge-blocked
                          :hint "team deletion is waiting for its account or a lock"))
              (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
              (when photo-id (storage/touch-released cfg [photo-id]))
              (db/delete! conn :team {:id team-id})
              (audit/submit-hard-delete-event cfg "purge-team" :team-ids [team-id] {:reason reason})
              {:deleted true})))))))

(defn- execute
  [cfg {:keys [reason] :as params}]
  (if reason
    (execute-reason-purge cfg params)
    {:deleted false}))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-team
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean] [:waiting {:optional true} :boolean]]
   ::jobs/handler (queue/with-purge-transaction cfg execute)})
