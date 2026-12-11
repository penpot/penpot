;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-team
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
   [app.tasks.purge-storage :as storage]
   [app.worker :as-alias wrk]
   [integrant.core :as ig])
  (:import
   java.sql.SQLTransientException))

(def ^:private schema:params reason/schema:team-params)

(defn- get-locked-team
  [conn {:keys [team-id generation]}]
  (when-let [row (lifecycle/lock-rows db/exec-one! conn ["SELECT id AS team_id, deleted_at AS team_deleted_at, photo_id
                                                            FROM team WHERE id = ? FOR UPDATE NOWAIT"
                                                         team-id])]
    (let [order (libraries/get-due-team-order conn row)]
      (when (and (= generation (:generation order)) (:propagated-at order))
        row))))

(defn- schedule-children
  [{:keys [::db/conn] :as cfg} {:keys [team-id generation] :as params} free]
  (when (pos? free)
    ;; This turn is a hint, separate from both child scan cursors.
    (let [project-turn #uuid "00000000-0000-0000-0000-000000000000"
          font-turn    #uuid "00000000-0000-0000-0000-000000000001"
          turn         (:after-id (db/exec-one! conn ["SELECT after_id FROM purge_scan_cursor
                                                        WHERE parent_type = 'team' AND parent_id = ?
                                                          AND child_type = 'legacy-team-turn' AND generation = ?"
                                                      team-id generation]))
          first-child  (if (= turn font-turn) :team-font-variant :project)
          other-child  (if (= first-child :project) :team-font-variant :project)
          budget       (min 8 free)
          admitted     (volatile! 0)
          schedule     (fn [child limit]
                         (when (pos? limit)
                           (queue/schedule-children
                            conn :team team-id child generation limit
                            (fn [id]
                              (let [key (if (= child :project) :project-id :font-variant-id)]
                                (when (queue/submit-hierarchy cfg child id (assoc params key id))
                                  (vswap! admitted inc)))))))]
      (schedule first-child (min 4 budget))
      (schedule other-child (min 4 (- budget @admitted)))
      (schedule first-child (- budget @admitted))
      (schedule other-child (- budget @admitted))
      (db/exec-one! conn ["INSERT INTO purge_scan_cursor (parent_type, parent_id, child_type, generation, after_id)
                           VALUES ('team', ?, 'legacy-team-turn', ?, ?)
                           ON CONFLICT (parent_type, parent_id, child_type)
                           DO UPDATE SET generation = EXCLUDED.generation, after_id = EXCLUDED.after_id"
                          team-id generation (if (= first-child :project) font-turn project-turn)]))))

(defn- schedule-reason-children
  [{:keys [::db/conn] :as cfg} {:keys [team-id reason] :as params} free]
  (when (pos? free)
    (let [project-turn #uuid "00000000-0000-0000-0000-000000000000"
          font-turn    #uuid "00000000-0000-0000-0000-000000000001"
          {:keys [version root]} reason
          key          [team-id version (name (:type root)) (:id root)]
          turn         (:after-id (db/exec-one! conn (into ["SELECT after_id FROM reason_purge_scan_cursor
                                                             WHERE parent_type = 'team' AND parent_id = ?
                                                               AND child_type = 'team-turn' AND reason_version = ?
                                                               AND root_type = ? AND root_id = ?"] key)))
          first-child  (if (= turn font-turn) :team-font-variant :project)
          other-child  (if (= first-child :project) :team-font-variant :project)
          budget       (min 8 free)
          admitted     (volatile! 0)
          schedule     (fn [child limit]
                         (when (pos? limit)
                           (vswap! admitted + (:admitted (queue/schedule-reason-children
                                                          cfg :team child params limit)))))]
      (schedule first-child (min 4 budget))
      (schedule other-child (min 4 (- budget @admitted)))
      (schedule first-child (- budget @admitted))
      (schedule other-child (- budget @admitted))
      (db/exec-one! conn (into ["INSERT INTO reason_purge_scan_cursor
                                 (parent_type, parent_id, child_type, reason_version, root_type, root_id, after_id)
                               VALUES ('team', ?, 'team-turn', ?, ?, ?, ?)
                               ON CONFLICT (parent_type, parent_id, child_type, reason_version, root_type, root_id)
                               DO UPDATE SET after_id = EXCLUDED.after_id"]
                               (conj key (if (= first-child :project) font-turn project-turn)))))))

(defn- execute-purge
  [{:keys [::db/conn] :as cfg} {:keys [team-id] :as params}]
  (when-not (libraries/team-jobs-enabled?)
    (ex/raise :type :restriction
              :code :team-purge-disabled
              :hint "the team purge job is not enabled"
              ::wrk/non-retryable true))
  (if-let [{:keys [photo-id]} (get-locked-team conn params)]
    (do
      (when-not (contains? (profile-purge/get-unblocked-ids cfg :team [team-id]) team-id)
        (ex/raise :type :conflict
                  :code :team-purge-blocked
                  :hint "team deletion is waiting for its account or a lock"))
      (if (:has-children (db/exec-one! conn ["SELECT EXISTS (SELECT 1 FROM project WHERE team_id = ?)
                                                   OR EXISTS (SELECT 1 FROM team_font_variant WHERE team_id = ?) AS has_children"
                                             team-id team-id]))
        (let [free (queue/get-free-slots conn (cf/get :tenant))]
          (when (nil? free)
            (throw (SQLTransientException. "Purge admission lock is busy")))
          (continuation/register cfg :team params)
          (schedule-children cfg params free)
          {:deleted false :waiting true})
        (do
          (continuation/forget cfg :team params)
          (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
          (when photo-id (storage/touch-released cfg [photo-id]))
          (db/delete! conn :team {:id team-id})
          (orders/forget-orders cfg :team [team-id])
          (audit/submit-hard-delete-event cfg "purge-team" :team-ids [team-id])
          {:deleted true})))
    (do
      (continuation/forget cfg :team params)
      {:deleted false})))

(defn- execute-reason-purge
  [{:keys [::db/conn] :as cfg} {:keys [team-id reason] :as params}]
  (let [root-type (get-in reason [:root :type])
        root-id   (get-in reason [:root :id])
        path      (authorization/get-locked-authorization conn :team params)]
    (if-not (:root-only path)
      (do (continuation/forget cfg :team params)
          {:deleted false})
      (do
        (when-not (if (= root-type :profile)
                    (not (:referenced (db/exec-one! conn ["SELECT EXISTS (
                                                            SELECT 1 FROM profile WHERE id <> ? AND default_team_id = ?
                                                            UNION ALL
                                                            SELECT 1 FROM profile r JOIN project p ON p.id = r.default_project_id
                                                             WHERE r.id <> ? AND p.team_id = ?
                                                          ) AS referenced"
                                                          root-id team-id root-id team-id])))
                    (contains? (profile-purge/get-unblocked-ids cfg :team [team-id]) team-id))
          (ex/raise :type :conflict :code :team-purge-blocked
                    :hint "team deletion is waiting for its account or a lock"))
        (let [{:keys [has-projects has-fonts photo-id]}
              (db/exec-one! conn ["SELECT photo_id,
                                          EXISTS (SELECT 1 FROM project WHERE team_id = ?) AS has_projects,
                                          EXISTS (SELECT 1 FROM team_font_variant WHERE team_id = ?) AS has_fonts
                                     FROM team WHERE id = ?" team-id team-id team-id])]
          (if (or has-projects has-fonts)
            (let [free (queue/get-free-slots conn (cf/get :tenant))]
              (when (nil? free)
                (throw (SQLTransientException. "Purge admission lock is busy")))
              (continuation/register cfg :team params)
              (schedule-reason-children cfg params free)
              {:deleted false :waiting true})
            (do
              (when (and (= root-type :profile)
                         (not (root-profile/clear-final-default conn :team (assoc params :profile-id root-id))))
                (ex/raise :type :conflict :code :team-purge-blocked
                          :hint "team deletion is waiting for its account or a lock"))
              (continuation/forget cfg :team params)
              (queue/forget-reason-cursors cfg :team team-id)
              (model/forget conn :team team-id)
              (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
              (when photo-id (storage/touch-released cfg [photo-id]))
              (db/delete! conn :team {:id team-id})
              (orders/forget-orders cfg :team [team-id])
              (audit/submit-hard-delete-event cfg "purge-team" :team-ids [team-id] {:reason reason})
              {:deleted true})))))))

(defn- execute-collector-purge
  [{:keys [::db/conn] :as cfg} {:keys [team-id] :as params}]
  (let [{:keys [id photo-id]} (legacy-purge/get-locked-target cfg :team team-id)]
    (cond
      (nil? id)
      (do (continuation/forget cfg :team params) {:deleted false})

      (:present (db/exec-one! conn ["SELECT EXISTS (SELECT 1 FROM project WHERE team_id = ?)
                                            OR EXISTS (SELECT 1 FROM team_font_variant WHERE team_id = ?) AS present"
                                    team-id team-id]))
      (do
        (if (:present (db/exec-one! conn ["SELECT EXISTS (
                                            SELECT 1 FROM project WHERE team_id = ?
                                              AND (deleted_at IS NULL OR deleted_at > now())
                                          ) OR EXISTS (
                                            SELECT 1 FROM team_font_variant WHERE team_id = ?
                                              AND (deleted_at IS NULL OR deleted_at > now())
                                          ) AS present" team-id team-id]))
          (continuation/forget cfg :team params)
          (continuation/register cfg :team params))
        {:deleted false :waiting true})

      :else
      (do
        (continuation/forget cfg :team params)
        (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
        (when photo-id (storage/touch-released cfg [photo-id]))
        (db/delete! conn :team {:id team-id})
        (orders/forget-orders cfg :team [team-id])
        (audit/submit-hard-delete-event cfg "purge-team" :team-ids [team-id])
        {:deleted true}))))

(defn- execute
  [cfg {:keys [reason legacy] :as params}]
  (cond
    reason (execute-reason-purge cfg params)
    legacy (execute-collector-purge cfg params)
    :else (execute-purge cfg params)))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-team
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean] [:waiting {:optional true} :boolean]]
   ::jobs/handler (queue/with-purge-transaction cfg execute)})
