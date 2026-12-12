;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.deletion-model
  (:require
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]))

(defn registered?
  "Check the marker. The caller must lock and revalidate the object before
   using it to authorize a state change."
  [cfg object-type object-id]
  (:registered
   (db/exec-one! cfg ["SELECT EXISTS (SELECT 1 FROM root_only_deletion_marker
                                     WHERE object_type = ? AND object_id = ?) AS registered"
                      (name object-type) object-id])))

(defn get-profile-root-hidden-team-ids
  "Return teams currently owned solely by a root-only deleted profile."
  [cfg team-ids]
  (if (seq team-ids)
    (db/run! cfg
             (fn [{:keys [::db/conn]}]
               (into #{}
                     (map :team-id)
                     (db/exec! conn ["SELECT DISTINCT owner.team_id
                                        FROM team_profile_rel AS owner
                                        JOIN profile AS p ON p.id = owner.profile_id
                                        JOIN root_only_deletion_marker AS m
                                          ON m.object_type = 'profile' AND m.object_id = p.id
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
  "A root-only deleted profile hides only a team it currently owns alone.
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

(defn record
  "Record a root-only deletion with a fresh marker identity while holding the
   object lock, in the same transaction as the deletion mark. Repeated calls
   retain the existing identity."
  [cfg object-type object-id]
  (db/exec-one! cfg ["INSERT INTO root_only_deletion_marker (object_type, object_id)
                      VALUES (?, ?) ON CONFLICT (object_type, object_id) DO NOTHING"
                     (name object-type) object-id]))

(defn forget
  "Remove the marker under the object lock, in the same transaction as the
   corresponding restore or final purge. Repeated calls are harmless."
  [cfg object-type object-id]
  (db/exec-one! cfg ["DELETE FROM root_only_deletion_marker
                      WHERE object_type = ? AND object_id = ?"
                     (name object-type) object-id]))
