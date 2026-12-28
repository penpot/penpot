;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-team-font-variant
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.tasks.purge-authorization :as authorization]
   [app.tasks.purge-queue :as queue]
   [app.tasks.purge-reason :as reason]
   [app.tasks.purge-storage :as storage]
   [integrant.core :as ig]))

(def ^:private schema:params reason/schema:font-variant-params)

(defn- individual-visible?
  [{:keys [::db/conn] :as cfg} team-id team-due]
  ;; The team lock prevents new members. Owner locks serialize profile marks
  ;; and restores with the visibility check, including on shared teams.
  (lifecycle/lock-rows db/exec! conn
                       ["SELECT profile_id FROM team_profile_rel
                          WHERE team_id = ? ORDER BY profile_id FOR SHARE NOWAIT" team-id])
  (lifecycle/lock-rows db/exec! conn
                       ["SELECT p.id FROM profile p JOIN team_profile_rel r ON r.profile_id = p.id
                          WHERE r.team_id = ? AND r.is_owner ORDER BY p.id FOR SHARE OF p NOWAIT" team-id])
  (if-not (true? team-due)
    (not (model/profile-root-hidden-team? conn team-id))
    (do
      ;; Prevent a new default-project reference while checking legacy guards.
      (lifecycle/lock-rows db/exec! conn
                           ["SELECT id FROM project WHERE team_id = ? ORDER BY id FOR UPDATE NOWAIT" team-id])
      (and (not (:claimed
                 (db/exec-one! conn ["SELECT EXISTS (
                                        SELECT 1 FROM team_profile_rel r
                                        JOIN profile p ON p.id = r.profile_id
                                        WHERE r.team_id = ? AND r.is_owner AND p.deleted_at IS NOT NULL
                                      ) AS claimed" team-id])))
           (contains? (profile-purge/get-unblocked-ids cfg :team [team-id]) team-id)))))

(defn- profile-references-block?
  [conn team-id profile-id]
  ;; Lock projects to prevent concurrent default-project references.
  (lifecycle/lock-rows db/exec! conn
                       ["SELECT id FROM project WHERE team_id = ? ORDER BY id FOR UPDATE NOWAIT" team-id])
  (:referenced
   (db/exec-one! conn ["SELECT EXISTS (
                        SELECT 1 FROM profile WHERE id <> ? AND default_team_id = ?
                        UNION ALL
                        SELECT 1 FROM profile r JOIN project p ON p.id = r.default_project_id
                         WHERE r.id <> ? AND p.team_id = ?
                      ) AS referenced" profile-id team-id profile-id team-id])))

(defn- execute-reason-purge
  [{:keys [::db/conn] :as cfg} {:keys [team-id font-variant-id reason] :as params}]
  (let [{root-type :type root-id :id} (:root reason)]
    (if-let [{:keys [team-due]} (authorization/get-locked-authorization conn :font-variant params)]
      (if (if (= root-type :font-variant)
            (individual-visible? cfg team-id team-due)
            true)
        (do
          (when (case root-type
                  :profile (profile-references-block? conn team-id root-id)
                  :team (not (contains? (profile-purge/get-unblocked-ids cfg :team [team-id] (:root reason)) team-id))
                  false)
            (ex/raise :type :conflict :code :team-font-purge-blocked
                      :hint "team font deletion is waiting for its account or a lock"))
          (let [{:keys [woff1-file-id woff2-file-id otf-file-id ttf-file-id]}
                (db/exec-one! conn ["SELECT woff1_file_id, woff2_file_id, otf_file_id, ttf_file_id
                                       FROM team_font_variant WHERE id = ?" font-variant-id])]
            (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
            (db/delete! conn :team-font-variant {:id font-variant-id})
            (storage/touch-released cfg (into [] (remove nil?) [woff1-file-id woff2-file-id otf-file-id ttf-file-id]))
            (audit/submit-hard-delete-event cfg "purge-team-font-variant" :font-variant-ids [font-variant-id] {:reason reason})
            {:deleted true}))
        {:deleted false})
      {:deleted false})))

(defn- execute
  [cfg params]
  (if (contains? params :reason)
    (execute-reason-purge cfg params)
    {:deleted false}))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-team-font-variant
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean]]
   ::jobs/handler (queue/with-purge-transaction cfg execute)})
