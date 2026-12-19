;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.deletion-model
  (:require
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]))

(defn get-profile-root-hidden-team-ids
  "Return teams currently owned solely by a deleted profile."
  [cfg team-ids]
  (if (seq team-ids)
    (db/run! cfg
             (fn [{:keys [::db/conn]}]
               (into #{}
                     (map :team-id)
                     (db/exec! conn ["SELECT DISTINCT owner.team_id
                                        FROM team_profile_rel AS owner
                                        JOIN profile AS p ON p.id = owner.profile_id
                                       WHERE owner.team_id = ANY(?)
                                         AND owner.is_owner
                                         AND p.deleted_at IS NOT NULL
                                         AND NOT EXISTS (
                                           SELECT 1 FROM team_profile_rel AS member
                                            WHERE member.team_id = owner.team_id
                                              AND member.profile_id <> owner.profile_id)"
                                     (db/create-array conn "uuid" team-ids)]))))
    #{}))

(defn profile-root-hidden-team?
  "A deleted profile hides only a team it currently owns alone.
   Other participants keep a shared team outside that profile's scope."
  [cfg team-id]
  (contains? (get-profile-root-hidden-team-ids cfg [team-id]) team-id))

(defn lock-team-visibility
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
