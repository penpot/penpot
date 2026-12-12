;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-authorization
  "Locked current-state checks for reason-based purge work."
  (:require
   [app.common.exceptions :as ex]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.file-lifecycle :as lifecycle]
   [app.tasks.purge-reason :as reason])
  (:import
   java.sql.Connection
   java.sql.SQLTransientException))

(def ^:private paths
  {:profile ["SELECT id AS profile_id, deleted_at <= now() AS profile_due FROM profile WHERE id = ?"
             " FOR UPDATE NOWAIT" :profile-id]
   :team ["SELECT id AS team_id, deleted_at <= now() AS team_due FROM team WHERE id = ?"
          " FOR UPDATE NOWAIT" :team-id]
   :project ["SELECT p.id AS project_id, p.team_id, p.deleted_at <= now() AS project_due, t.deleted_at <= now() AS team_due
                FROM project p JOIN team t ON t.id = p.team_id WHERE p.id = ?"
             " FOR UPDATE OF p, t NOWAIT" :project-id]
   :file ["SELECT f.id AS file_id, f.project_id, p.team_id, f.deleted_at <= now() AS file_due,
                  p.deleted_at <= now() AS project_due, t.deleted_at <= now() AS team_due
             FROM file f JOIN project p ON p.id = f.project_id JOIN team t ON t.id = p.team_id WHERE f.id = ?"
          " FOR UPDATE OF f, p, t NOWAIT" :file-id]
   :font-variant ["SELECT f.id AS font_variant_id, f.team_id,
                          f.deleted_at <= now() AS font_variant_due,
                          t.deleted_at <= now() AS team_due
                     FROM team_font_variant f JOIN team t ON t.id = f.team_id WHERE f.id = ?"
                  " FOR UPDATE OF f, t NOWAIT" :font-variant-id]})

(defn- get-locked-path
  [conn target params]
  (let [[sql locks id-key] (get paths target)
        id                 (get params id-key)]
    (when-let [path (lifecycle/lock-rows db/exec-one! conn [(str sql locks) id])]
      (when-not (= path (db/exec-one! conn [sql id]))
        (throw (SQLTransientException. "Purge path changed while locking")))
      path)))

(defn- get-locked-profile
  [conn profile-id]
  (lifecycle/lock-rows db/exec-one! conn
                       ["SELECT id AS profile_id, deleted_at <= now() AS profile_due
                           FROM profile WHERE id = ? FOR UPDATE NOWAIT" profile-id]))

(defn- sole-owner?
  [conn team-id profile-id]
  ;; The exclusive team lock also conflicts with the FK key-share lock needed
  ;; to insert a new membership. Lock existing memberships before checking them.
  (let [members (lifecycle/lock-rows db/exec! conn
                                     ["SELECT profile_id, is_owner FROM team_profile_rel
                                        WHERE team_id = ? ORDER BY profile_id FOR SHARE NOWAIT"
                                      team-id])]
    (and (= 1 (count members))
         (= profile-id (:profile-id (first members)))
         (:is-owner (first members)))))

(defn get-locked-authorization
  "Return the current locked path and :root-only marker, or nil when ineligible.
   The caller owns a READ COMMITTED transaction and must keep it open through
   its write. Other isolation levels and autocommit raise a structured error.
   A reason has no order identity: this checks the current root, not lineage,
   and cannot distinguish a restore followed by a new deletion."
  [^Connection conn target {:keys [reason] :as params}]
  (when (or (.getAutoCommit conn)
            (not= "read committed" (:transaction-isolation
                                    (db/exec-one! conn ["SHOW transaction_isolation"]))))
    (ex/raise :type :internal
              :code :purge-authorization-invalid-transaction
              :hint "purge authorization requires a READ COMMITTED transaction"))
  (when (and (contains? paths target) (reason/compatible? target params))
    (when-let [path (get-locked-path conn target params)]
      (let [{root-type :type root-id :id} (:root reason)
            profile (when (and (= root-type :profile) (not= target :profile))
                      (get-locked-profile conn root-id))
            due     (case root-type
                      :profile (if (= target :profile) (:profile-due path) (:profile-due profile))
                      :team (:team-due path)
                      :project (:project-due path)
                      :file (:file-due path)
                      :font-variant (:font-variant-due path))]
        (when (and due
                   (or (nil? (:team-id params)) (= (:team-id params) (:team-id path)))
                   (or (nil? (:project-id params)) (= (:project-id params) (:project-id path)))
                   (or (not= root-type :profile)
                       (= target :profile)
                       (sole-owner? conn (:team-id path) root-id)))
          (assoc path :root-only (if (= root-type :font-variant)
                                   true
                                   (model/registered? conn root-type root-id))))))))
