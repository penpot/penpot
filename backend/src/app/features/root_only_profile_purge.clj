;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.features.root-only-profile-purge
  (:require
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.tasks.purge-authorization :as auth]))

(defn clear-final-default
  "Revalidate a profile-root reason and clear its own default for a final
   project or team purge. Params must include the matching :profile-id and
   target path. Return true only when the caller may proceed.
   The caller must retain the same READ COMMITTED transaction through DELETE;
   this function never deletes the target. Unrelated defaults stay unchanged.
   A team must have no projects before its default can be cleared."
  [conn target {:keys [reason] :as params}]
  (when (and (#{:project :team} target)
             (= :profile (get-in reason [:root :type]))
             (= (:profile-id params) (get-in reason [:root :id])))
    (when-let [{:keys [team-id project-id root-only]}
               (auth/get-locked-authorization conn target params)]
      (when root-only
        (let [profile-id (get-in reason [:root :id])
              profile    (db/exec-one! conn ["SELECT default_team_id, default_project_id FROM profile WHERE id = ?" profile-id])
              default-t  (:default-team-id profile)
              default-p  (:default-project-id profile)
              members    (when (and (= target :project) (= default-p project-id))
                           (lifecycle/lock-rows db/exec! conn
                                                ["SELECT profile_id, is_owner FROM project_profile_rel
                                                   WHERE project_id = ? ORDER BY profile_id FOR SHARE NOWAIT"
                                                 project-id]))
              valid      (case target
                           :project (or (not= default-p project-id)
                                        (and (= default-t team-id)
                                             (= 1 (count members))
                                             (= profile-id (:profile-id (first members)))
                                             (:is-owner (first members))))
                           :team (and (or (not= default-t team-id) (nil? default-p))
                                      (not (:present (db/exec-one! conn ["SELECT EXISTS (SELECT 1 FROM project WHERE team_id = ?) AS present"
                                                                         team-id])))))
              other-ref  (:referenced
                          (db/exec-one! conn
                                        (case target
                                          :project ["SELECT EXISTS (SELECT 1 FROM profile WHERE id <> ? AND default_project_id = ?) AS referenced"
                                                    profile-id project-id]
                                          :team ["SELECT EXISTS (SELECT 1 FROM profile WHERE id <> ? AND default_team_id = ?
                                                                  UNION ALL SELECT 1 FROM profile r JOIN project p ON p.id = r.default_project_id
                                                                   WHERE r.id <> ? AND p.team_id = ?) AS referenced"
                                                 profile-id team-id profile-id team-id])))]
          (when (and valid (not other-ref))
            (case target
              :project (when (= default-p project-id)
                         (db/exec-one! conn ["UPDATE profile SET default_project_id = NULL WHERE id = ?" profile-id]))
              :team (when (= default-t team-id)
                      (db/exec-one! conn ["UPDATE profile SET default_team_id = NULL WHERE id = ?" profile-id])))
            true))))))
