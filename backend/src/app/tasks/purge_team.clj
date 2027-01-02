;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-team
  "Remove one team for `:purge-team-scheduler` or `:purge-profile`.
  Lock the team and recheck the deletion source. A profile source requires
  continued sole ownership regardless of the team deadline.
  Check profile blockers before submitting any work for descendants.

  If any project or font variant remains, submit purges for both groups
  with the original source before asking the runner to reschedule this job.
  The next attempt checks again, even if no new child job was admitted.

  With both groups gone, verify and clear any matching default for the
  source profile, touch the team photo for Storage GC and delete the team.
  This removes memberships, not the other profiles. The final transaction
  also records the audit event. The runner records completion separately."
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.features.logical-deletion :as ldel]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [integrant.core :as ig]))

(def ^:private schema:params purge/schema:team-params)

(def ^:private sql:get-team-state
  "Keep the photo until both child groups are empty. Busy children still
  block deletion even if their jobs are already active."
  "SELECT photo_id,
          EXISTS (SELECT 1 FROM project WHERE team_id = ?) AS has_projects,
          EXISTS (SELECT 1 FROM team_font_variant WHERE team_id = ?) AS has_fonts
     FROM team WHERE id = ?")

(defn- execute
  "Advance both child groups in the same attempt so a pending project
  does not delay font cleanup. Return `:waiting-children` while either
  group exists. The team still owns its photo and may still be a profile
  default during that wait; release both only on the final delete."
  [{:keys [::db/conn] :as cfg}
   {{source-type :type source-id :id :as deletion-source} :deletion-source :keys [team-id] :as params}]
  (let [path (purge/get-locked-authorization conn :team params)]
    (if-not path
      {:deleted false}
      (do
        (when (if (= source-type :profile)
                (purge/other-team-default? conn source-id team-id)
                (ldel/purge-blocked-by-profile? conn source-type path))
          (ex/raise :type :conflict :code :team-purge-blocked
                    :hint "team deletion is waiting for its account or a lock"))
        (let [{:keys [has-projects has-fonts photo-id]}
              (db/exec-one! conn [sql:get-team-state team-id team-id team-id])]
          (if (or has-projects has-fonts)
            (do
              (purge/schedule-children cfg :team :project params)
              (purge/schedule-children cfg :team :team-font-variant params)
              :waiting-children)
            (do
              (when (and (= source-type :profile)
                         (not (purge/unlink-default-team conn (assoc params :profile-id source-id))))
                (ex/raise :type :conflict :code :team-purge-blocked
                          :hint "team deletion is waiting for its account or a lock"))
              (db/disable-deletion-protection conn)
              (when photo-id (sto/touch-released cfg [photo-id]))
              (db/delete! conn :team {:id team-id})
              (audit/submit-hard-delete-event cfg "purge-team" :team-ids [team-id] deletion-source)
              {:deleted true})))))))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-team
   ::jobs/replay-safe true
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean]]
   ::jobs/handler (purge/wrap-handler cfg execute)})
