;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-queue
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.tasks.purge-reason :as reason]))

(defn submit-hierarchy
  "Submit one exclusive purge job. Producers of the same object share its
   label, regardless of which root authorizes the purge."
  [cfg object id params]
  (jobs/submit cfg {::jobs/name (case object
                                  :file :purge-file
                                  :team :purge-team
                                  :project :purge-project
                                  :profile :purge-profile
                                  :team-font-variant :purge-team-font-variant)
                    ::jobs/queue :purge
                    ::jobs/replay-safe true
                    ::jobs/label (str (name object) ":" id)
                    ::jobs/skip-if-active true
                    ::jobs/max-retries 1
                    ::jobs/params params}))

(defn- with-write-transaction
  [cfg f]
  (db/tx-run! cfg
              (fn [cfg]
                (db/exec-one! cfg ["SET LOCAL lock_timeout = '3s'"])
                (db/exec-one! cfg ["SET LOCAL statement_timeout = '30s'"])
                (f cfg))))

(defn- submit-candidates
  [cfg query submit]
  ;; The row is only valid inside the reducer. Heartbeat before taking the
  ;; job row lock, through a separate connection, so it survives rollback.
  (reduce (fn [total row]
            (jobs/heartbeat cfg)
            (if (submit row)
              (inc total)
              total))
          0
          (db/plan cfg query)))

(defn schedule-roots-with
  "Stream a scheduler's candidates and submit all jobs in one transaction.
   The selection is a hint; each purge rechecks its authorization."
  [cfg job-id get-query submit]
  (with-write-transaction cfg
    (fn [cfg]
      (let [cutoff   (:cutoff (db/exec-one! cfg ["SELECT clock_timestamp() AS cutoff"]))
            admitted (submit-candidates cfg (get-query cutoff) #(submit cfg %))]
        (when job-id
          (jobs/protect-attempt cfg job-id))
        {:admitted admitted}))))

(defn schedule-roots
  [cfg job-id object]
  (let [[table id-key] (case object
                         :file ["file" :file-id]
                         :project ["project" :project-id]
                         :team ["team" :team-id]
                         :profile ["profile" :profile-id])
        sql            (str "SELECT id FROM " table " WHERE deleted_at <= ? ORDER BY id")]
    (schedule-roots-with cfg job-id #(vector sql %)
                         (fn [cfg {:keys [id]}]
                           (submit-hierarchy cfg object id
                                             {id-key id :reason {:version 1 :root {:type object :id id}}})))))

(defn- get-reason-child-params
  [child parent-params child-id]
  (case child
    :file (assoc (select-keys parent-params [:project-id :team-id :reason]) :file-id child-id)
    :project (assoc (select-keys parent-params [:team-id :reason]) :project-id child-id)
    :team-font-variant (assoc (select-keys parent-params [:team-id :reason]) :font-variant-id child-id)
    :team {:team-id child-id :reason (:reason parent-params)}))

(defn schedule-reason-children
  "Under the caller's parent lock, submit every eligible child. This does
   not establish whether any children still exist."
  [cfg parent child params]
  (let [[source parent-id] (case [parent child]
                             [:project :file]
                             ["file AS c WHERE c.project_id = ?" (:project-id params)]

                             [:team :project]
                             ["project AS c WHERE c.team_id = ?" (:team-id params)]

                             [:team :team-font-variant]
                             ["team_font_variant AS c WHERE c.team_id = ?" (:team-id params)]

                             [:profile :team]
                             ["team_profile_rel AS c WHERE c.profile_id = ? AND c.is_owner
                                 AND NOT EXISTS (SELECT 1 FROM team_profile_rel AS other
                                                  WHERE other.team_id = c.team_id AND other.profile_id <> c.profile_id)"
                              (:profile-id params)])
        id-column          (if (= parent :profile) "c.team_id" "c.id")
        sql                (str "SELECT " id-column " AS id FROM " source " ORDER BY " id-column)]
    (when-not (reason/compatible? parent params)
      (throw (ex-info "Invalid reason child discovery request" {:parent parent :child child})))
    {:admitted (submit-candidates cfg [sql parent-id]
                                  (fn [{:keys [id]}]
                                    (submit-hierarchy cfg child id (get-reason-child-params child params id))))}))

(def ^:private child-wait (ct/duration "30s"))

(defn with-purge-transaction
  "The job transition, business writes and child jobs share the transaction."
  [cfg execute]
  (fn [{job-id :id} params]
    (with-write-transaction cfg
      (fn [cfg]
        (let [result (execute cfg params)]
          (if (= :waiting-children result)
            (jobs/reschedule-with-write cfg job-id child-wait)
            (jobs/complete-with-write cfg job-id result)))))))
