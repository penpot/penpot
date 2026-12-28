;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.legacy-purge
  "Eligibility of rows historically purged by the legacy collectors."
  (:require
   [app.db :as db]
   [app.features.profile-purge :as profile-purge]))

(defn- get-marked-file-ids
  [{:keys [::db/conn]} ids]
  (when (seq ids)
    (into #{} (map :id)
          (db/exec! conn ["SELECT f.id FROM file f
                             JOIN project p ON p.id = f.project_id
                             JOIN team t ON t.id = p.team_id
                            WHERE f.id = ANY(?)
                              AND (f.deleted_at IS NOT NULL OR p.deleted_at IS NOT NULL OR t.deleted_at IS NOT NULL)"
                          (db/create-array conn "uuid" ids)]))))

(defn get-root-only-protected-ids
  "Protect history on a marked path or under a deleted sole owner.
   The name remains for the history collector until its caller is migrated."
  [{:keys [::db/conn]} object ids lock?]
  (when (seq ids)
    (let [path          (case object
                          :file "file f JOIN project p ON p.id = f.project_id JOIN team t ON t.id = p.team_id"
                          :project "project p JOIN team t ON t.id = p.team_id"
                          :team "team t")
          id            (case object :file "f.id" :project "p.id" :team "t.id")
          file-check    (when (= :file object) " OR f.deleted_at IS NOT NULL")
          project-check (when (#{:file :project} object) " OR p.deleted_at IS NOT NULL")
          ids           (db/create-array conn "uuid" ids)
          sql           (str "SELECT " id " AS id FROM " path
                             " WHERE " id " = ANY(?) AND (t.deleted_at IS NOT NULL"
                             file-check project-check
                             " OR EXISTS (
                                 SELECT 1 FROM team_profile_rel r JOIN profile owner ON owner.id = r.profile_id
                                  WHERE r.team_id = t.id AND r.is_owner AND owner.deleted_at IS NOT NULL
                                    AND NOT EXISTS (SELECT 1 FROM team_profile_rel member
                                                     WHERE member.team_id = t.id
                                                       AND member.profile_id <> r.profile_id)))")]
      (when lock?
        ;; The exclusive team lock blocks new memberships. Existing
        ;; memberships are locked separately to prevent removal or role changes.
        (db/exec! conn [(str "SELECT t.id FROM " path " WHERE " id " = ANY(?)
                               ORDER BY t.id FOR UPDATE OF t NOWAIT") ids])
        (db/exec! conn [(str "SELECT member.team_id, member.profile_id FROM " path
                             " JOIN team_profile_rel member ON member.team_id = t.id
                                 WHERE " id " = ANY(?)
                                 ORDER BY member.team_id, member.profile_id FOR SHARE OF member NOWAIT") ids]))
      (into #{} (map :id) (db/exec! conn [sql ids])))))

(defn get-unblocked-rows
  "Revalidate legacy scope in the transaction that owns the target locks."
  [cfg object id-fn rows]
  (let [allowed   (profile-purge/get-unblocked-ids cfg object (into #{} (map id-fn) rows))
        protected (if (= :file object)
                    (get-marked-file-ids cfg allowed)
                    (get-root-only-protected-ids cfg object allowed false))]
    (filterv (fn [row]
               (let [id (id-fn row)]
                 (and (contains? allowed id)
                      (not (contains? protected id)))))
             rows)))
