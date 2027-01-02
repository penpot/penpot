;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.logical-deletion
  "Deletion and restore deadlines, team visibility and profile reference guards."
  (:require
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as-alias sql]
   [app.features.file-lifecycle :as lifecycle]))

(def ^:private canceled-status
  #{"canceled" "unpaid"})

(defn get-deletion-delay
  "Calculate the next deleted-at for a resource (file, team, etc) in function
  of team settings"
  [team]
  (if-let [{:keys [type status]} (get team :subscription)]
    (cond
      (and (= "unlimited" type) (not (contains? canceled-status status)))
      (ct/duration {:days 30})

      (and (contains? #{"enterprise" "nitrate"} type)
           (not (contains? canceled-status status)))
      (ct/duration {:days 90})

      :else
      (cf/get-deletion-delay))

    (cf/get-deletion-delay)))

(defn- expired?
  [now deadline]
  (and (some? deadline) (not (ct/is-after? deadline now))))

(defn raise-restore-deadline-expired
  []
  (ex/raise :type :restriction
            :code :restore-deadline-expired
            :hint "the deadline to restore this content has passed"))

(defn check-restore-deadlines
  "Check the deadlines after locking the rows that the restore depends on."
  [now deadlines]
  (when (some #(expired? now %) deadlines)
    (raise-restore-deadline-expired)))

(def ^:private sql:get-hidden-team-ids
  "Before the owner deadline any other member keeps the team visible.
  After expiry only another owner can do so."
  "SELECT DISTINCT owner.team_id
     FROM team_profile_rel AS owner
     JOIN profile AS p ON p.id = owner.profile_id
    WHERE owner.team_id = ANY(?)
      AND owner.is_owner
      AND p.deleted_at IS NOT NULL
      AND NOT EXISTS (
        SELECT 1 FROM team_profile_rel AS member
         WHERE member.team_id = owner.team_id
           AND member.profile_id <> owner.profile_id
           AND (member.is_owner OR p.deleted_at > now()))")

(defn get-team-ids-hidden-by-owner-deletion
  "Hide a sole member's team at the owner mark and a shared team at sole-owner expiry."
  [cfg team-ids]
  (if (seq team-ids)
    (db/run! cfg
             (fn [{:keys [::db/conn]}]
               (into #{}
                     (map :team-id)
                     (db/exec! conn [sql:get-hidden-team-ids
                                     (db/create-array conn "uuid" team-ids)]))))
    #{}))

(defn team-hidden-by-owner-deletion?
  "Co-ownership prevents a profile mark from hiding the team."
  [cfg team-id]
  (contains? (get-team-ids-hidden-by-owner-deletion cfg [team-id]) team-id))

(defn lock-team-for-visibility-check
  "Lock a live team, its memberships and owner profiles without waiting.
   Return nil if the team is absent or deleted. Check visibility after locking."
  [conn team-id]
  (when-let [team (lifecycle/lock-rows db/exec-one! conn
                                       ["SELECT id FROM team WHERE id = ?
                                         AND deleted_at IS NULL FOR UPDATE NOWAIT"
                                        team-id])]
    (lifecycle/lock-rows db/exec! conn
                         ["SELECT profile_id FROM team_profile_rel
                            WHERE team_id = ? ORDER BY profile_id FOR SHARE NOWAIT"
                          team-id])
    (lifecycle/lock-rows db/exec! conn
                         ["SELECT p.id FROM profile AS p
                            JOIN team_profile_rel AS r ON r.profile_id = p.id
                           WHERE r.team_id = ? AND r.is_owner
                           ORDER BY p.id FOR SHARE OF p NOWAIT"
                          team-id])
    team))

(defn live-profile?
  "Sessions and subscriptions lose access at the mark, not at expiry."
  [cfg profile-id]
  (some? (db/get* cfg :profile {:id profile-id :deleted-at nil} {::sql/columns [:id]})))

(defn check-profile-can-receive-jobs
  "Serialize new job references with profile marks and the final delete."
  [conn profile-id]
  (when profile-id
    (let [{:keys [deleted-at]} (lifecycle/lock-rows db/exec-one! conn
                                                    ["SELECT deleted_at FROM profile WHERE id = ? FOR SHARE NOWAIT" profile-id])]
      (when deleted-at
        (ex/raise :type :restriction
                  :code :profile-purge-in-progress
                  :hint "cannot add a job to a profile pending purge")))))

(defn referenced-by-profile-default?
  "A local default reference protects a row but does not prove ownership."
  [cfg resource-type resource-id]
  (let [sql (case resource-type
              :project "SELECT EXISTS (SELECT 1 FROM profile WHERE default_project_id = ?) AS referenced"
              :team "SELECT EXISTS (
                       SELECT 1 FROM profile WHERE default_team_id = ?
                       UNION ALL
                       SELECT 1 FROM project AS p JOIN profile AS r ON (r.default_project_id = p.id)
                        WHERE p.team_id = ?
                     ) AS referenced")]
    (:referenced (db/exec-one! cfg (cond-> [sql resource-id] (= :team resource-type) (conj resource-id))))))

(def ^:private sql:team-blocked-by-profile
  "Protect team and project defaults. A marked owner blocks an expired
  team source only when no other member remains."
  "SELECT EXISTS (
     SELECT 1 FROM profile WHERE default_team_id = ?
     UNION ALL SELECT 1 FROM project p JOIN profile r ON r.default_project_id = p.id
                WHERE p.team_id = ?
     UNION ALL SELECT 1 FROM team_profile_rel r JOIN profile p ON p.id = r.profile_id
                WHERE r.team_id = ? AND r.is_owner AND p.deleted_at IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM team_profile_rel other
                                   WHERE other.team_id = r.team_id AND other.profile_id <> r.profile_id)
   ) AS blocked")

(defn purge-blocked-by-profile?
  "Apply only the authorized root's guards to the locked path. An expired
  file never inherits profile blockers from its ancestors."
  [conn source-type {:keys [team-id project-id]}]
  (let [blocked (case source-type
                  :team (:blocked (db/exec-one! conn [sql:team-blocked-by-profile team-id team-id team-id]))
                  :project (referenced-by-profile-default? conn :project project-id)
                  :file false)]
    (when blocked
      (l/wrn :hint "deferring purge with blocked profile references"
             :source-type source-type :team-id team-id :project-id project-id))
    blocked))

(def ^:private sql:lock-files-for-cleanup
  "Share file locks in ID order to exclude restore and physical purge.
  Leave busy files for another sweep; a move cannot change independent
  expiry."
  "SELECT id FROM file WHERE id = ANY(?)
   ORDER BY id FOR SHARE SKIP LOCKED")

(defn lock-files-for-cleanup
  "Keep candidates whose files we can lock against restore and physical
  purge in this batch. Independent expiry does not depend on the path."
  [{:keys [::db/conn]} rows]
  (when (seq rows)
    (let [ids    (db/create-array conn "uuid" (into #{} (map :file-id) rows))
          locked (db/exec! conn [sql:lock-files-for-cleanup ids])
          files  (into #{} (map :id) locked)]
      (filterv #(contains? files (:file-id %)) rows))))
