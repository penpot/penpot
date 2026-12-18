;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.permissions
  "A permission checking helper factories."
  (:require
   [app.binfile.common :as bfc]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.types.team :as ctt]
   [app.db :as db]
   [app.nitrate :as nitrate]))

(def schema:permissions
  [:map {:title "Permissions"}
   [:type {:gen/elements [:membership :share-link]} :keyword]
   [:is-owner ::sm/boolean]
   [:is-admin ::sm/boolean]
   [:can-edit ::sm/boolean]
   [:can-read ::sm/boolean]
   [:is-logged ::sm/boolean]])

(def valid-roles
  #{:admin :owner :editor :viewer})

(defn assign-role-flags
  [params role]
  (assert (contains? valid-roles role) "expected a valid role")
  (cond-> params
    (= role :owner)
    (assoc :is-owner true
           :is-admin true
           :can-edit true)

    (= role :admin)
    (assoc :is-owner false
           :is-admin true
           :can-edit true)

    (= role :editor)
    (assoc :is-owner false
           :is-admin false
           :can-edit true)

    (= role :viewer)
    (assoc :is-owner false
           :is-admin false
           :can-edit false)))

(defn make-admin-predicate-fn
  "A simple factory for admin permission predicate functions."
  [qfn]
  (assert (fn? qfn) "expected a function")
  (fn check
    ([perms] (:is-admin perms))
    ([conn & args] (check (apply qfn conn args)))))

(defn make-edition-predicate-fn
  "A simple factory for edition permission predicate functions."
  [qfn]
  (assert (fn? qfn) "expected a function")
  (fn check
    ([perms] (:can-edit perms))
    ([conn & args] (check (apply qfn conn args)))))

(defn make-deletion-predicate-fn
  "A factory for deletion permission predicate functions. Deleting needs
  edition, except for a read-only owner (see
  `app.common.types.team/read-only-owner?`), who can still delete the
  projects and files of the team they own."
  [qfn]
  (assert (fn? qfn) "expected a function")
  (fn check
    ([perms] (or (:can-edit perms) (:is-owner perms)))
    ([conn & args] (check (apply qfn conn args)))))

(defn make-read-predicate-fn
  "A simple factory for read permission predicate functions."
  [qfn]
  (assert (fn? qfn) "expected a function")
  (fn check
    ([perms] (:can-read perms))
    ([conn & args] (check (apply qfn conn args)))))

(defn make-comment-predicate-fn
  "A simple factory for comment permission predicate functions."
  [qfn]
  (assert (fn? qfn) "expected a function")
  (fn check
    ([perms]
     (and (:is-logged perms) (= (:who-comment perms) "all")))
    ([conn & args]
     (check (apply qfn conn args)))))

(defn make-check-fn
  "Helper that converts a predicate permission function to a check
  function (function that raises an exception)."
  [pred]
  (fn [& args]
    (when-not (apply pred args)
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "not found"))))

;; --- Organization owner (Nitrate) viewer access
;;
;; Read-permission helpers that augment normal Penpot membership with
;; Nitrate organization-owner viewer access. Edit/admin permission
;; providers intentionally stay membership-only.

(def viewer-role-flags
  "Role flags granted to a non-member organization owner: read-only.
  Shared so callers that build full team/file rows shape permissions the
  same way the permission lookups do."
  {:is-owner false
   :is-admin false
   :can-edit false})

;; Bound only while the authorizer applies its existing permission helpers.
;; Their other callers continue to read current state through their cfg.
(def ^:dynamic ^:private *authorization-snapshot* nil)

(defn- snapshot-for
  [profile-id resource]
  (when (and (= profile-id (:profile-id *authorization-snapshot*))
             (= resource (:resource *authorization-snapshot*)))
    *authorization-snapshot*))

(def ^:private sql:team-permissions
  "SELECT tpr.is_owner,
          tpr.is_admin,
          tpr.can_edit
     FROM team_profile_rel AS tpr
     JOIN team AS t ON (t.id = tpr.team_id)
    WHERE tpr.profile_id = ?
      AND tpr.team_id = ?
      AND t.deleted_at IS NULL")

(defn get-team-permissions
  [conn profile-id team-id]
  (if-let [snapshot (snapshot-for profile-id [:team team-id])]
    (:membership snapshot)
    (let [rows (db/exec! conn [sql:team-permissions profile-id team-id])]
      (when (seq rows)
        (assoc (ctt/derive-role-flags rows) :can-read true)))))

(def ^:private sql:project-permissions
  "select tpr.is_owner,
          tpr.is_admin,
          tpr.can_edit
     from team_profile_rel as tpr
    inner join project as p on (p.team_id = tpr.team_id)
    where p.id = ?
      and tpr.profile_id = ?
      and exists (select 1
                    from team as t
                   where t.id = p.team_id
                     and t.deleted_at is null)
   union all
   select ppr.is_owner,
          ppr.is_admin,
          ppr.can_edit
     from project_profile_rel as ppr
    inner join project as p on (p.id = ppr.project_id)
    where ppr.project_id = ?
      and ppr.profile_id = ?
      and exists (select 1
                    from team as t
                   where t.id = p.team_id
                     and t.deleted_at is null)
      and exists (select 1
                    from team_profile_rel as tpr
                   where tpr.team_id = p.team_id
                     and tpr.profile_id = ppr.profile_id)")

(defn get-project-permissions
  [conn profile-id project-id]
  (if-let [snapshot (snapshot-for profile-id [:project project-id])]
    (:membership snapshot)
    (let [rows (db/exec! conn [sql:project-permissions
                               project-id profile-id
                               project-id profile-id])]
      (when (seq rows)
        (assoc (ctt/derive-role-flags rows) :can-read true)))))

(defn get-team-id-for-resource
  "Returns the team that owns the resource of a `[type id]` reference,
  where type is :team, :project, or :file, or nil when the id names none.
  By default, soft-deleted teams, projects, and files resolve to nil; pass
  the legacy `:include-deleted? true` option, following the naming
  convention of storage and binfile helpers, to resolve the ownership of a
  soft-deleted row too. The project and file branches return their owner
  team id without checking that the team row exists."
  [cfg [type id] & {:keys [include-deleted?]}]
  (case type
    :team
    (some-> (db/exec-one! cfg [(str "SELECT id FROM team WHERE id = ?"
                                    (when-not include-deleted?
                                      " AND deleted_at IS NULL"))
                               id])
            :id)

    :project
    (some-> (db/exec-one! cfg [(str "SELECT team_id FROM project WHERE id = ?"
                                    (when-not include-deleted?
                                      " AND deleted_at IS NULL"))
                               id])
            :team-id)

    :file
    (some-> (db/exec-one! cfg [(str "SELECT p.team_id"
                                    " FROM file AS f"
                                    " JOIN project AS p ON (p.id = f.project_id)"
                                    " WHERE f.id = ?"
                                    (when-not include-deleted?
                                      " AND f.deleted_at IS NULL AND p.deleted_at IS NULL"))
                               id])
            :team-id)

    (ex/raise :type :internal
              :code :invalid-resource-type
              :hint (str "unknown resource type: " (pr-str type)))))

(defn get-team-ids-for-files
  "Returns a map from each of `file-ids` that names a file to the id of
  the team that owns it. By default, soft-deleted files and projects are
  omitted; pass the legacy `:include-deleted? true` option, following the
  naming convention of storage and binfile helpers, to resolve them too."
  [cfg file-ids & {:keys [include-deleted?]}]
  (if (empty? file-ids)
    {}
    (db/run! cfg (fn [{:keys [::db/conn]}]
                   (let [sql (str "SELECT f.id, p.team_id"
                                  " FROM file AS f"
                                  " JOIN project AS p ON (p.id = f.project_id)"
                                  " WHERE f.id = ANY(?)"
                                  (when-not include-deleted?
                                    " AND f.deleted_at IS NULL AND p.deleted_at IS NULL"))]
                     (->> (db/exec! conn [sql (db/create-array conn "uuid" file-ids)])
                          (into {} (map (juxt :id :team-id)))))))))

(defn get-team-id-for-project
  [cfg project-id]
  (get-team-id-for-resource cfg [:project project-id]))

(defn get-team-id-for-file
  [cfg file-id]
  (get-team-id-for-resource cfg [:file file-id]))

(defn resolve-team-id
  "Resolves the team that owns the project/file `params` references, or
  `params`' own `:team-id`. A soft-deleted file/project/team resolves to
  nil: no caller may rely on a dead team for access decisions. The team
  row is checked for all branches — the SQL filters cover file and
  project, this final check covers the team itself."
  [cfg {:keys [team-id project-id file-id]}]
  (let [resolved-team-id (cond (some? team-id)    team-id
                               (some? project-id) (get-team-id-for-project cfg project-id)
                               (some? file-id)    (get-team-id-for-file cfg file-id))]
    (when (and resolved-team-id
               (some? (db/get* cfg :team {:id resolved-team-id})))
      resolved-team-id)))

(defn get-organization-owner-permissions
  "When `profile-id` is a non-member owner of the organization that owns
  the team/project/file referenced by `params`, returns read-only viewer
  permissions; otherwise nil."
  [cfg profile-id & {:as params}]
  (let [resource (cond
                   (:team-id params)    [:team (:team-id params)]
                   (:project-id params) [:project (:project-id params)]
                   (:file-id params)    [:file (:file-id params)])
        snapshot (snapshot-for profile-id resource)
        team-id  (if snapshot
                   (when (and (:live snapshot) (:team-live snapshot))
                     (:team-id snapshot))
                   (resolve-team-id cfg params))]
    (when team-id
      (when (nitrate/organization-owner-of-team? cfg profile-id team-id)
        (assoc viewer-role-flags
               :can-read true
               :type :membership
               :is-logged (some? profile-id))))))

(defn- get-file-membership-permissions
  [cfg profile-id file-id]
  (if-let [snapshot (snapshot-for profile-id [:file file-id])]
    (:membership snapshot)
    (bfc/get-file-permissions cfg profile-id file-id)))

(defn get-file-read-permissions
  ([cfg profile-id file-id]
   (or (get-file-membership-permissions cfg profile-id file-id)
       (get-organization-owner-permissions cfg profile-id :file-id file-id)))

  ([cfg profile-id file-id share-id]
   (or (if-let [snapshot (snapshot-for profile-id [:file file-id])]
         (or (:membership snapshot)
             (when (= share-id (:share-id snapshot))
               (:share-permissions snapshot)))
         (bfc/get-file-permissions cfg profile-id file-id share-id))
       (get-organization-owner-permissions cfg profile-id :file-id file-id))))

(defn get-team-read-permissions
  [cfg profile-id team-id]
  (or (get-team-permissions cfg profile-id team-id)
      (get-organization-owner-permissions cfg profile-id :team-id team-id)))

(defn get-project-read-permissions
  [cfg profile-id project-id]
  (or (get-project-permissions cfg profile-id project-id)
      (get-organization-owner-permissions cfg profile-id :project-id project-id)))

(defn get-comment-permissions
  "Returns the permissions of `profile-id` on `file-id`, through its
  membership or the share link `share-id`, when they allow it to comment;
  nil otherwise. A share link must allow commenting explicitly; a
  membership may comment through read permissions."
  [cfg profile-id file-id share-id]
  (let [perms (get-file-read-permissions cfg profile-id file-id share-id)]
    (when (if (= :share-link (:type perms))
            (and (:is-logged perms) (= (:who-comment perms) "all"))
            (or (:can-read perms)
                (and (:is-logged perms) (= (:who-comment perms) "all"))))
      perms)))

(defn- get-authorization-snapshot
  "Reads ownership, membership, and share-link facts in one statement on
  the supplied connection, including any uncommitted changes it can see."
  [cfg profile-id [type id :as resource] share-id include-deleted?]
  (let [[resource-sql permission-sql permission-args]
        (case type
          :team
          [(str "SELECT t.id AS team_id, t.deleted_at IS NULL AS live,"
                " t.deleted_at IS NULL AS team_live FROM team t WHERE t.id = ?"
                (when-not include-deleted? " AND t.deleted_at IS NULL"))
           sql:team-permissions [profile-id id]]

          :project
          [(str "SELECT p.team_id, p.deleted_at IS NULL AS live,"
                " EXISTS (SELECT 1 FROM team t WHERE t.id = p.team_id AND t.deleted_at IS NULL) AS team_live"
                " FROM project p WHERE p.id = ?"
                (when-not include-deleted? " AND p.deleted_at IS NULL"))
           sql:project-permissions [id profile-id id profile-id]]

          :file
          [(str "SELECT p.team_id, (f.deleted_at IS NULL AND p.deleted_at IS NULL) AS live,"
                " EXISTS (SELECT 1 FROM team t WHERE t.id = p.team_id AND t.deleted_at IS NULL) AS team_live"
                " FROM file f JOIN project p ON p.id = f.project_id WHERE f.id = ?"
                (when-not include-deleted? " AND f.deleted_at IS NULL AND p.deleted_at IS NULL"))
           bfc/sql:file-permissions [id profile-id id profile-id id profile-id]]

          (ex/raise :type :internal
                    :code :invalid-resource-type
                    :hint (str "unknown resource type: " (pr-str type))))
        file? (= :file type)
        sql   (str "WITH resource AS (" resource-sql ")"
                   " SELECT r.team_id, r.live, r.team_live, m.is_owner, m.is_admin, m.can_edit, m.present"
                   (when file? ", s.id AS share_id, s.pages, s.who_comment, s.who_inspect")
                   " FROM resource r LEFT JOIN (SELECT x.*, true AS present FROM ("
                   permission-sql ") x) m ON true"
                   (when file?
                     (str " LEFT JOIN (" bfc/sql:file-share-link ") s ON true")))
        args  (cond-> (into [sql id] permission-args)
                file? (into [share-id id]))
        rows  (db/exec! cfg args)
        row   (first rows)
        roles (filter :present rows)
        membership (when (seq roles)
                     (cond-> (assoc (ctt/derive-role-flags roles) :can-read true)
                       file? (assoc :type :membership :is-logged (some? profile-id))))
        share (when (:share-id row)
                (bfc/make-share-link-permissions profile-id row))]
    (when row
      {:resource          resource
       :profile-id        profile-id
       :team-id           (:team-id row)
       :live              (:live row)
       :team-live         (:team-live row)
       :membership        membership
       :share-id          share-id
       :share-permissions share})))

(defn- get-resource-permissions
  [cfg profile-id [type id] access share-id]
  (case type
    :team
    (case access
      :read   (get-team-read-permissions cfg profile-id id)
      :edit   (get-team-permissions cfg profile-id id)
      :delete (get-team-permissions cfg profile-id id)
      (ex/raise :type :internal
                :code :invalid-access-requirement
                :hint (str "unsupported access requirement for a team: " (pr-str access))))

    :project
    (case access
      :read   (get-project-read-permissions cfg profile-id id)
      :edit   (get-project-permissions cfg profile-id id)
      :delete (get-project-permissions cfg profile-id id)
      (ex/raise :type :internal
                :code :invalid-access-requirement
                :hint (str "unsupported access requirement for a project: " (pr-str access))))

    :file
    (case access
      :read    (get-file-read-permissions cfg profile-id id share-id)
      :edit    (get-file-membership-permissions cfg profile-id id)
      :comment (get-comment-permissions cfg profile-id id share-id)
      :delete  (get-file-membership-permissions cfg profile-id id)
      (ex/raise :type :internal
                :code :invalid-access-requirement
                :hint (str "unsupported access requirement for a file: " (pr-str access))))))

(defn- access-allowed?
  [type access permissions page-id]
  (and (some? permissions)
       (case access
         :read    (:can-read permissions)
         :edit    (:can-edit permissions)
         :comment true
         :delete  (case type
                    :team              (and (:is-owner permissions)
                                            (not (ctt/read-only-owner? permissions)))
                    (:project :file)   (or (:can-edit permissions)
                                           (:is-owner permissions))))
       (or (nil? page-id)
           (not= :share-link (:type permissions))
           (contains? (or (:pages permissions) #{}) page-id))))

(defn authorize
  "Returns the resolved resource, owning team id, and permissions of
  `profile-id` for `spec`, or raises the standard :not-found error when
  the profile may not access it. `spec` is a map with `:resource` as
  `[type id]` (:team, :project, or :file), `:access` as one of :read,
  :edit, :comment, or :delete, and optional :share-id, :page-id, and the
  legacy :include-deleted? option, following the naming convention of
  storage and binfile helpers. Share-link permissions enforce the page
  scope when :page-id is given. Read-only owners may delete files and
  projects, not
  teams. Team :delete is membership-level only; product team deletion
  still enforces the organization delete-team policy in
  `app.rpc.commands.teams/delete-team`. This is the shared authorization
  entry point for preparation and profile-aware internal commands; raw
  primitives keep their caller-authorized contract."
  [cfg profile-id {:keys [resource access share-id page-id include-deleted?]}]
  (when-not (contains? #{:read :edit :comment :delete} access)
    (ex/raise :type :internal
              :code :invalid-access-requirement
              :hint (str "unsupported access requirement: " (pr-str access))))
  (let [snapshot (get-authorization-snapshot cfg profile-id resource
                                             (when (#{:read :comment} access) share-id)
                                             include-deleted?)
        team-id  (:team-id snapshot)
        perms    (when team-id
                   (binding [*authorization-snapshot* snapshot]
                     (get-resource-permissions cfg profile-id resource access share-id)))]
    (when-not (and team-id
                   (access-allowed? (first resource) access perms page-id))
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "not found"))
    {:resource    resource
     :team-id     team-id
     :permissions perms}))
