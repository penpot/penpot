;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.projects
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.team :as ctt]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.db.sql :as-alias sql]
   [app.features.deletion-model :as deletion-model]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.logical-deletion :as ldel]
   [app.features.profile-purge :as profile-purge]
   [app.loggers.audit :as-alias audit]
   [app.loggers.webhooks :as webhooks]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.teams :as teams]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.rpc.notifications :as ntf]
   [app.rpc.permissions :as perms]
   [app.rpc.quotes :as quotes]
   [app.util.services :as sv]))

;; --- Check Project Permissions

(def ^:private sql:project-permissions
  "select p.team_id,
          tpr.is_owner,
          tpr.is_admin,
          tpr.can_edit
     from team_profile_rel as tpr
    inner join project as p on (p.team_id = tpr.team_id)
    inner join team as t on (t.id = p.team_id)
    where p.id = ?
      and tpr.profile_id = ?
      and p.deleted_at is null
      and t.deleted_at is null
   union all
   select p.team_id,
          ppr.is_owner,
          ppr.is_admin,
          ppr.can_edit
     from project_profile_rel as ppr
    inner join project as p on (p.id = ppr.project_id)
    inner join team as t on (t.id = p.team_id)
    where ppr.project_id = ?
      and ppr.profile_id = ?
      and p.deleted_at is null
      and t.deleted_at is null
      and exists (select 1
                    from team_profile_rel as tpr
                   where tpr.team_id = p.team_id
                     and tpr.profile_id = ppr.profile_id)")

(defn- get-permissions
  [conn profile-id project-id]
  (let [rows (db/exec! conn [sql:project-permissions
                             project-id profile-id
                             project-id profile-id])]
    (when (and (seq rows)
               (not (deletion-model/profile-root-hidden-team? conn (:team-id (first rows)))))
      (assoc (ctt/derive-role-flags rows) :can-read true))))

(defn- get-read-permissions
  [cfg profile-id project-id]
  (when-let [permissions (or (get-permissions cfg profile-id project-id)
                             (perms/get-organization-owner-permissions cfg profile-id :project-id project-id))]
    (let [project (db/get* cfg :project {:id project-id})]
      (when (and project
                 (not (deletion-model/profile-root-hidden-team? cfg (:team-id project))))
        permissions))))

(def has-edit-permissions?
  (perms/make-edition-predicate-fn get-permissions))

(def has-read-permissions?
  (perms/make-read-predicate-fn get-read-permissions))

(def has-delete-permissions?
  (perms/make-deletion-predicate-fn get-permissions))

(def check-edition-permissions!
  (perms/make-check-fn has-edit-permissions?))

(def check-delete-permissions
  (perms/make-check-fn has-delete-permissions?))

(def check-read-permissions!
  (perms/make-check-fn has-read-permissions?))

(defn get-project-for-update
  "Lock a live project and its team for the caller's transaction."
  [cfg project-id]
  (lifecycle/lock-live-project-for-update cfg project-id))

;; --- QUERY: Get projects

(def ^:private sql:projects
  "SELECT p.*,
          coalesce(tpp.is_pinned, false) as is_pinned,
          (SELECT count(*) FROM file AS f
            WHERE f.project_id = p.id
              AND f.deleted_at is null) AS count,
          (SELECT count(*) FROM file AS f
            WHERE f.project_id = p.id) AS total_count
     FROM project AS p
    INNER JOIN team AS t ON (t.id = p.team_id)
     LEFT JOIN team_project_profile_rel AS tpp
            ON (tpp.project_id = p.id AND
                tpp.team_id = p.team_id AND
                tpp.profile_id = ?)
    WHERE p.team_id = ?
      AND t.deleted_at is null
    ORDER BY p.modified_at DESC")

(defn get-projects
  [conn profile-id team-id]
  (db/exec! conn [sql:projects profile-id team-id]))

(def ^:private schema:get-projects
  [:map {:title "get-projects"}
   [:team-id ::sm/uuid]])

(sv/defmethod ::get-projects
  {::doc/added "1.18"
   ::doc/changes [["2.12" "This endpoint now return deleted but recoverable projects"]]
   ::sm/params schema:get-projects}
  [cfg {:keys [::rpc/profile-id team-id]}]
  (teams/check-read-permissions! cfg profile-id team-id)
  (get-projects cfg profile-id team-id))

;; --- QUERY: Get all projects

(declare get-all-projects)

(def ^:private schema:get-all-projects
  [:map {:title "get-all-projects"}])

(sv/defmethod ::get-all-projects
  {::doc/added "1.18"
   ::sm/params schema:get-all-projects}
  [{:keys [::db/pool]} {:keys [::rpc/profile-id]}]
  (dm/with-open [conn (db/open pool)]
    (get-all-projects conn profile-id)))

;; Only the projects the profile can edit. A read-only owner team row
;; denies it even when a project row grants it (see
;; `app.common.types.team/derive-role-flags`).
(def sql:all-projects
  "select p1.*, t.name as team_name, t.is_default as is_default_team
     from project as p1
    inner join team as t on (t.id = p1.team_id)
    where t.id in (select team_id
                     from team_profile_rel as tpr
                    where tpr.profile_id = ?
                      and (tpr.can_edit = true or
                           tpr.is_owner = true or
                           tpr.is_admin = true)
                      and not (tpr.is_owner is true and
                               tpr.is_admin is false and
                               tpr.can_edit is false))
      and t.deleted_at is null
      and p1.deleted_at is null
   union
   select p2.*, t.name as team_name, t.is_default as is_default_team
     from project as p2
    inner join team as t on (t.id = p2.team_id)
    where p2.id in (select project_id
                     from project_profile_rel as ppr
                    inner join project as p on (p.id = ppr.project_id)
                    where ppr.profile_id = ?
                      and exists (select 1
                                    from team_profile_rel as tpr
                                   where tpr.team_id = p.team_id
                                     and tpr.profile_id = ppr.profile_id
                                     and not (tpr.is_owner is true and
                                              tpr.is_admin is false and
                                              tpr.can_edit is false))
                      and (ppr.can_edit = true or
                           ppr.is_owner = true or
                           ppr.is_admin = true))
      and t.deleted_at is null
      and p2.deleted_at is null
    order by team_name, name;")

(defn get-all-projects
  [conn profile-id]
  (let [projects (db/exec! conn [sql:all-projects profile-id profile-id])
        hidden   (deletion-model/get-profile-root-hidden-team-ids
                  conn (into #{} (map :team-id) projects))]
    (filterv #(not (contains? hidden (:team-id %))) projects)))


;; --- QUERY: Get project

(def ^:private schema:get-project
  [:map {:title "get-project"}
   [:id ::sm/uuid]])

(sv/defmethod ::get-project
  {::doc/added "1.18"
   ::rpc/id-type :project
   ::sm/params schema:get-project}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id id]}]
  (dm/with-open [conn (db/open pool)]
    (let [project (db/get-by-id conn :project id)]
      (check-read-permissions! cfg profile-id id)
      project)))



;; --- MUTATION: Create Project

(defn- create-project
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/request-at profile-id team-id] :as params}]
  (assert (ct/inst? request-at) "expect request-at assigned")
  (let [params    (-> params
                      (assoc :created-at request-at)
                      (assoc :modified-at request-at))
        project   (teams/create-project conn params)
        timestamp (::rpc/request-at params)]
    (teams/create-project-role conn profile-id (:id project) :owner)
    (db/insert! conn :team-project-profile-rel
                {:id (uuid/next)
                 :project-id (:id project)
                 :profile-id profile-id
                 :created-at timestamp
                 :modified-at timestamp
                 :team-id team-id
                 :is-pinned false})
    (assoc project :is-pinned false)))

(def ^:private schema:create-project
  [:map {:title "create-project" :closed true}
   [:team-id ::sm/uuid]
   [:name [:string {:max 250 :min 1}]]])

(sv/defmethod ::create-project
  {::doc/added "1.18"
   ::doc/changes [["2.19" "The optional :id param is rejected with a params-validation error; the server always generates the identifier"]]
   ::webhooks/event? true
   ::sm/params schema:create-project}
  [cfg {:keys [::rpc/profile-id team-id] :as params}]

  (teams/check-edition-permissions! cfg profile-id team-id)
  (quotes/check! cfg {::quotes/id ::quotes/projects-per-team
                      ::quotes/profile-id profile-id
                      ::quotes/team-id team-id})

  (let [params  (assoc params :profile-id profile-id)
        project (db/tx-run! cfg
                            (fn [{:keys [::db/conn] :as cfg}]
                              (lifecycle/lock-live-team conn team-id)
                              (teams/check-edition-permissions! conn profile-id team-id)
                              (create-project cfg params)))]
    (rph/with-meta project {::audit/props {:id (:id project)}})))

;; --- MUTATION: Toggle Project Pin

(def ^:private
  sql:update-project-pin
  "insert into team_project_profile_rel (team_id, project_id, profile_id, is_pinned)
   values (?, ?, ?, ?)
       on conflict (team_id, project_id, profile_id)
       do update set is_pinned=?")

(def ^:private schema:update-project-pin
  [:map {:title "update-project-pin"}
   [:team-id ::sm/uuid]
   [:is-pinned ::sm/boolean]
   [:id ::sm/uuid]])

(sv/defmethod ::update-project-pin
  {::doc/added "1.18"
   ::rpc/id-type :project
   ::sm/params schema:update-project-pin
   ::webhooks/batch-timeout (ct/duration "5s")
   ::webhooks/batch-key (webhooks/key-fn ::rpc/profile-id :id)
   ::webhooks/event? true
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id id team-id is-pinned] :as params}]
  (check-read-permissions! cfg profile-id id)
  (db/exec-one! conn [sql:update-project-pin team-id id profile-id is-pinned is-pinned])
  nil)

;; --- MUTATION: Rename Project

(declare rename-project)

(def ^:private schema:rename-project
  [:map {:title "rename-project"}
   [:name [:string {:max 250 :min 1}]]
   [:id ::sm/uuid]])

(sv/defmethod ::rename-project
  {::doc/added "1.18"
   ::rpc/id-type :project
   ::sm/params schema:rename-project
   ::webhooks/event? true
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id id name] :as params}]
  (check-edition-permissions! conn profile-id id)
  (let [project (db/get-by-id conn :project id ::sql/for-update true)
        name    (d/normalize-string name)]
    (db/update! conn :project
                {:name name}
                {:id id})
    (rph/with-meta (rph/wrap)
      {::audit/props {:team-id (:team-id project)
                      :prev-name (:name project)}})))

;; --- MUTATION: Delete Project

(def ^:private sql:mark-project-deleted
  "UPDATE project
      SET deleted_at = LEAST(deleted_at, ?::timestamptz)
    WHERE id = ?
   RETURNING id, is_default, team_id, name, created_at, modified_at, deleted_at")

(defn- delete-project
  [{:keys [::db/conn] :as cfg} team project-id]
  (let [delay   (ldel/get-deletion-delay team)
        project (db/exec-one! conn [sql:mark-project-deleted (ct/in-future delay) project-id])]

    (when (or (:is-default project)
              (profile-purge/default-reference? conn :project project-id))
      (ex/raise :type :validation
                :code :non-deletable-project
                :hint "impossible to delete default project"))

    (deletion-model/record cfg :project project-id)

    project))

(def ^:private schema:delete-project
  [:map {:title "delete-project"}
   [:id ::sm/uuid]])

(sv/defmethod ::delete-project
  {::doc/added "1.18"
   ::rpc/id-type :project
   ::sm/params schema:delete-project
   ::webhooks/event? true
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id id] :as params}]
  (check-delete-permissions conn profile-id id)
  (lifecycle/lock-live-project-path conn id :write-project)
  (check-delete-permissions conn profile-id id)
  (let [team    (teams/get-team conn
                                :profile-id profile-id
                                :project-id id)
        project (delete-project cfg team id)]

    ;; Deleting the project ends read access for whoever had one of its
    ;; files open, so the whole team is announced and the watcher
    ;; re-checks each member against the subscriptions they hold.
    (ntf/notify-team-permissions-changed cfg (:id team))

    (rph/with-meta (rph/wrap)
      {::audit/props {:team-id (:team-id project)
                      :name (:name project)
                      :created-at (:created-at project)
                      :modified-at (:modified-at project)}})))
