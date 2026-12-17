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

(defn get-team-id-for-resource
  "Returns the team that owns the resource of a `[type id]` reference,
  where type is :team, :project, or :file, or nil when the id names none.
  By default, soft-deleted teams, projects, and files resolve to nil; pass
  `:include-deleted? true` to resolve the ownership of a soft-deleted row
  too. The project and file branches return their owner team id without
  checking that the team row exists."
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
  omitted; pass `:include-deleted? true` to resolve them too."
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
  (when-let [team-id (resolve-team-id cfg params)]
    (when (nitrate/organization-owner-of-team? cfg profile-id team-id)
      (assoc viewer-role-flags
             :can-read true
             :type :membership
             :is-logged (some? profile-id)))))

(defn get-file-read-permissions
  ([cfg profile-id file-id]
   (or (bfc/get-file-permissions cfg profile-id file-id)
       (get-organization-owner-permissions cfg profile-id :file-id file-id)))

  ([cfg profile-id file-id share-id]
   (or (bfc/get-file-permissions cfg profile-id file-id share-id)
       (get-organization-owner-permissions cfg profile-id :file-id file-id))))
