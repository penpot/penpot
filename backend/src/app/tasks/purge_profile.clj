;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-profile
  "Remove one account selected by `:purge-profile-scheduler`. Recheck the
  profile ID and expired profile source under lock, then lock memberships
  and owned teams to decide which teams must go first.

  Submit `:purge-team` for every solely owned team, even when shared.
  Wait while these teams remain, including when a child retries because
  another account references a default. Only co-ownership blocks admission.

  Once no owned team remains, any unresolved default still blocks deletion.
  Otherwise remove all upload sessions regardless of age and touch their
  released chunks together with the profile photo. The session and account
  deletes, Storage touches and audit event commit before job completion."
  (:require
   [app.common.schema :as sm]
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [app.tasks.upload-sessions-gc :as uploads]
   [integrant.core :as ig]))

(def ^:private schema:params purge/schema:profile-params)

(def ^:private sql:lock-profile-memberships
  "Freeze roles before deciding which teams this account owns. Fail on
  contention rather than skipping a possible owner."
  "SELECT team_id FROM team_profile_rel WHERE profile_id = ?
   ORDER BY team_id FOR SHARE NOWAIT")

(def ^:private sql:lock-owned-teams
  "Prevent new participants from joining owned teams during child
  admission. Acquire team locks in ID order without waiting."
  "SELECT t.id FROM team t JOIN team_profile_rel r ON r.team_id = t.id
  WHERE r.profile_id = ? AND r.is_owner
  ORDER BY t.id FOR UPDATE OF t NOWAIT")

(def ^:private sql:lock-team-memberships
  "Keep participant and co-owner checks stable until admission commits. A
  busy membership must defer the whole decision."
  "SELECT team_id, profile_id FROM team_profile_rel
   WHERE team_id = ANY(?) ORDER BY team_id, profile_id FOR SHARE NOWAIT")

(def ^:private sql:get-ownership-state
  "Wait for solely owned teams, not for another owner to leave."
  "SELECT EXISTS (
     SELECT 1 FROM team_profile_rel AS owner
      WHERE owner.profile_id = ? AND owner.is_owner
    ) AS present,
    EXISTS (
      SELECT 1 FROM team_profile_rel AS owner
       WHERE owner.profile_id = ? AND owner.is_owner
         AND NOT EXISTS (
           SELECT 1 FROM team_profile_rel AS member
            WHERE member.team_id = owner.team_id
              AND member.profile_id <> owner.profile_id
              AND member.is_owner)
    ) AS pending")

(defn- get-locked-owned-teams
  "Distinguish any remaining ownership (`:present`) from work the profile
  purge can wait for (`:pending`). Only ownership matters for admission."
  [conn profile-id]
  ;; Lock all of this profile's memberships before selecting owners. Holding
  ;; each team lock prevents a new member attaching while admission runs.
  (lifecycle/lock-rows db/exec! conn
                       [sql:lock-profile-memberships profile-id])
  (let [teams (lifecycle/lock-rows db/exec! conn
                                   [sql:lock-owned-teams profile-id])
        ids   (mapv :id teams)]
    (when (seq ids)
      (lifecycle/lock-rows db/exec! conn
                           [sql:lock-team-memberships (db/create-array conn "uuid" ids)]))
    (db/exec-one! conn [sql:get-ownership-state profile-id profile-id])))

(def ^:private sql:lock-profile-sessions
  "Account removal covers even recent uploads. Retry rather than leaving
  a busy session behind."
  "SELECT id FROM upload_session WHERE profile_id = ?
     ORDER BY id FOR UPDATE NOWAIT")

(def ^:private sql:delete-profile-sessions
  "Remove only sessions locked by this attempt after their chunk mappings
  have released their storage references."
  "DELETE FROM upload_session WHERE id = ANY(?)")

(defn- delete-profile
  "Remove the locked profile after the caller has resolved ownership and
  defaults. Lock all its sessions without waiting, including recent ones:
  no upload can outlive the account. Touch chunks and photo together for
  a consistent lock order. Return the combined session and profile count."
  [{:keys [::db/conn] :as cfg} {:keys [id photo-id]}]
  (let [sessions (mapv :id (db/exec! conn [sql:lock-profile-sessions id]))
        released (into [] (uploads/delete-session-chunks conn sessions))]
    (sto/touch-released cfg (cond-> released photo-id (conj photo-id)))
    (when (seq sessions)
      (db/exec-one! conn [sql:delete-profile-sessions (db/create-array conn "uuid" sessions)]))
    (db/delete! conn :profile {:id id})
    (inc (count sessions))))

(def ^:private sql:get-profile
  "Read defaults and photo under the authorization lock before deciding
  whether final deletion can release the photo."
  "SELECT id, photo_id, default_team_id, default_project_id
      FROM profile WHERE id = ?")

(defn- execute
  "Decide whether to wait, report a blocker or remove the locked account.
  Finish eligible team work before reporting other ownership conflicts.
  Never clear leftover defaults here: only the corresponding child purge
  can verify them while it still holds the target rows."
  [{:keys [::db/conn] :as cfg} {:keys [profile-id deletion-source] :as params}]
  (let [path (purge/get-locked-authorization conn :profile params)]
    (if-not path
      {:deleted false}
      (let [{:keys [present pending]} (get-locked-owned-teams conn profile-id)]
        (cond
          pending
          (do
            (purge/schedule-children cfg :profile :team params)
            :waiting-children)

          present
          {:deleted false :blocked "owned-team-has-participants"}

          :else
          (let [{:keys [default-team-id default-project-id] :as row}
                (db/exec-one! conn [sql:get-profile profile-id])]
            (if (or default-team-id default-project-id)
              {:deleted false :blocked "unverified-defaults"}
              (do
                (db/disable-deletion-protection conn)
                (delete-profile cfg row)
                (audit/submit-hard-delete-event cfg "purge-profile" :profile-ids [profile-id] deletion-source)
                {:deleted true}))))))))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-profile
   ::jobs/replay-safe true
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean] [:blocked {:optional true} :string]]
   ::jobs/handler (purge/wrap-handler cfg execute)})
