;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.teams
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.organization :as cto]
   [app.common.types.team :as types.team]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as sql]
   [app.email :as eml]
   [app.features.logical-deletion :as ldel]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.main :as-alias main]
   [app.media.validation :as media.v]
   [app.msgbus :as mbus]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.profile :as profile]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.rpc.nitrate.organization-helper :as noh]
   [app.rpc.notifications :as ntf]
   [app.rpc.permissions :as perms]
   [app.rpc.quotes :as quotes]
   [app.setup :as-alias setup]
   [app.storage :as sto]
   [app.util.services :as sv]
   [clojure.set :as set]))

;; --- Helpers & Specs

(def ^:private sql:team-permissions
  "SELECT tpr.is_owner,
          tpr.is_admin,
          tpr.can_edit
     FROM team_profile_rel AS tpr
     JOIN team AS t ON (t.id = tpr.team_id)
    WHERE tpr.profile_id = ?
      AND tpr.team_id = ?
      AND t.deleted_at IS NULL")

(defn get-permissions
  [conn profile-id team-id]
  (let [rows (db/exec! conn [sql:team-permissions profile-id team-id])]
    (when (seq rows)
      (assoc (types.team/derive-role-flags rows) :can-read true))))

(defn get-read-permissions
  [cfg profile-id team-id]
  (or (get-permissions cfg profile-id team-id)
      (perms/get-organization-owner-permissions cfg profile-id :team-id team-id)))

(def has-admin-permissions?
  (perms/make-admin-predicate-fn get-permissions))

(def has-edit-permissions?
  (perms/make-edition-predicate-fn get-permissions))

(def has-read-permissions?
  (perms/make-read-predicate-fn get-read-permissions))

(def has-delete-permissions?
  (perms/make-deletion-predicate-fn get-permissions))

(def check-admin-permissions!
  (perms/make-check-fn has-admin-permissions?))

(def check-delete-permissions
  (perms/make-check-fn has-delete-permissions?))

(def check-edition-permissions!
  (perms/make-check-fn has-edit-permissions?))

(def check-read-permissions!
  (perms/make-check-fn has-read-permissions?))

(defn check-invitation-permissions
  "Returns the team permissions of `profile-id`, raising the error of the
  invitation family when they are not the admin ones that every invitation
  command requires. Accepts a connection, a pool or a cfg."
  [conn profile-id team-id]
  (let [perms (get-permissions conn profile-id team-id)]
    (when-not (:is-admin perms)
      (ex/raise :type :validation
                :code :insufficient-permissions))
    perms))

(def ^:private sql:restore-read-only-owners
  "UPDATE team_profile_rel
      SET is_admin = TRUE,
          can_edit = TRUE
    WHERE team_id = ANY(?)
      AND is_owner IS TRUE
      AND is_admin IS FALSE
      AND can_edit IS FALSE
    RETURNING team_id, profile_id")

(defn- membership-flags-changed?
  [row flags]
  (not= (select-keys row [:is-owner :is-admin :can-edit])
        (select-keys flags [:is-owner :is-admin :can-edit])))

(defn- params->role
  "Derive the team role from membership flags."
  [{:keys [is-owner is-admin can-edit]}]
  (cond is-owner :owner is-admin :admin can-edit :editor :else :viewer))

(defn submit-membership-change-event
  "Emit `update-team-member-role` with the member's new role and flags.
  Callers emit only when the flags change, inside the mutation transaction.
  Event options carry the actor, request context and previous owner."
  [cfg {:keys [profile-id team-id] :as params} {:keys [actor-id rpc-params prev-owner-id]}]
  (when cf/audit-persist?
    (audit/submit cfg
                  (-> (audit/event-from-rpc-params (or rpc-params {}))
                      (assoc :name "update-team-member-role"
                             :type "action"
                             :profile-id (or actor-id profile-id))
                      (assoc :props (d/without-nils
                                     {:team-id team-id
                                      :member-id profile-id
                                      :role (params->role params)
                                      :is-owner (boolean (:is-owner params))
                                      :is-admin (boolean (:is-admin params))
                                      :can-edit (boolean (:can-edit params))
                                      :prev-owner-id prev-owner-id}))))))

(defn restore-read-only-owners
  "Gives the read-only owners of `team-ids` full ownership back. A
  read-only owner marks the Personal Projects team of an organization
  Viewer, so a team that leaves its organization must not keep one.
   Emits one membership-change event per affected member, in the same
   transaction, so projections can follow
  the flag change; `:actor-id` defaults to each subject member."
  [cfg team-ids & {:keys [actor-id]}]
  (when (seq team-ids)
    (let [conn     (::db/conn cfg)
          ids      (db/create-array conn "uuid" team-ids)
          affected (db/exec! conn [sql:restore-read-only-owners ids])]
      (doseq [{:keys [team-id profile-id]} affected]
        (submit-membership-change-event
         cfg
         (merge (get types.team/permissions-for-role :owner)
                {:team-id team-id :profile-id profile-id})
         {:actor-id actor-id})))))

(defn decode-row
  [{:keys [features subscription] :as row}]
  (when row
    (cond-> row
      (some? features) (assoc :features (db/decode-pgarray features #{}))
      (some? subscription) (assoc :subscription (db/decode-transit-pgobject subscription)))))

;; FIXME: move

(defn check-profile-muted
  "Check if the member's email is part of the global bounce report"
  [conn member]
  (let [email (profile/clean-email (:email member))]
    (when (and member (not (eml/allow-send-emails? conn member)))
      (ex/raise :type :validation
                :code :member-is-muted
                :email email
                :hint "the profile has reported repeatedly as spam or has bounces"))))

(defn check-email-bounce
  "Check if the email is part of the global complain report"
  [conn email show?]
  (when (eml/has-bounce-reports? conn email)
    (ex/raise :type :restriction
              :code :email-has-permanent-bounces
              :email (if show? email "private")
              :hint "this email has been repeatedly reported as bounce")))

(defn check-email-spam
  "Check if the member email is part of the global complain report"
  [conn email show?]
  (when (eml/has-complaint-reports? conn email)
    (ex/raise :type :restriction
              :code :email-has-complaints
              :email (if show? email "private")
              :hint "this email has been repeatedly reported as spam")))


;; --- Query: Teams

(def sql:get-teams-with-permissions
  "SELECT t.*,
          tp.is_owner,
          tp.is_admin,
          tp.can_edit,
          (t.id = ?) AS is_default
     FROM team_profile_rel AS tp
     JOIN team AS t ON (t.id = tp.team_id)
    WHERE t.deleted_at IS null
      AND tp.profile_id = ?
    ORDER BY tp.created_at ASC")

(def sql:get-teams-with-permissions-and-subscription
  "SELECT t.*,
          tp.is_owner,
          tp.is_admin,
          tp.can_edit,
          (t.id = ?) AS is_default,

          jsonb_build_object(
            '~:type', COALESCE(p.props->'~:subscription'->>'~:type', 'professional'),
            '~:status', CASE COALESCE(p.props->'~:subscription'->>'~:type', 'professional')
                          WHEN 'professional' THEN 'active'
                          ELSE COALESCE(p.props->'~:subscription'->>'~:status', 'incomplete')
                       END,
            '~:seats', p.props->'~:subscription'->'~:quantity',
            '~:owner-id', '~u' || p.id::text
          ) AS subscription
     FROM team_profile_rel AS tp
     JOIN team AS t ON (t.id = tp.team_id)
     JOIN team_profile_rel AS tpr
       ON (tpr.team_id = t.id AND tpr.is_owner IS true)
     JOIN profile AS p
       ON (tpr.profile_id = p.id)
    WHERE t.deleted_at IS null
      AND tp.profile_id = ?
    ORDER BY tp.created_at ASC")

(defn process-permissions
  [team]
  (let [permissions (-> (types.team/derive-role-flags [team])
                        (assoc :type :membership))]
    (-> team
        (dissoc :is-owner :is-admin :can-edit)
        (assoc :permissions permissions))))

(def ^:private
  xform:process-teams
  (comp
   (map decode-row)
   (map process-permissions)))

(defn get-teams
  [conn profile-id]
  (let [profile (profile/get-profile conn profile-id)
        sql     (if (contains? cf/flags :subscriptions)
                  sql:get-teams-with-permissions-and-subscription
                  sql:get-teams-with-permissions)]
    (->> (db/exec! conn [sql (:default-team-id profile) profile-id])
         (into [] xform:process-teams))))

(def ^:private schema:get-teams
  [:map {:title "get-teams"}])

(sv/defmethod ::get-teams
  {::doc/added "1.17"
   ::sm/params schema:get-teams}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id] :as params}]
  (dm/with-open [conn (db/open pool)]
    (let [teams (get-teams conn profile-id)]
      (if (contains? cf/flags :admin-console)
        (as-> (nitrate/add-organization-info-to-teams cfg teams params) teams
          (remove #(get-in % [:organization :expired-license]) teams)
          (nitrate/add-owner-licence-to-teams cfg teams params))
        teams))))

(def ^:private sql:get-owned-teams
  "SELECT t.id, t.name,
          (SELECT count(*) FROM team_profile_rel WHERE team_id=t.id) AS total_members,
          (SELECT count(*) FROM team_profile_rel WHERE team_id=t.id AND can_edit=true) AS total_editors
     FROM team AS t
     JOIN team_profile_rel AS tpr ON (tpr.team_id = t.id)
    WHERE t.is_default IS false
      AND tpr.is_owner IS true
      AND tpr.profile_id = ?
      AND t.deleted_at IS NULL")

(defn- get-owned-teams
  [cfg profile-id]
  (->> (db/exec! cfg [sql:get-owned-teams profile-id])
       (into [] (map decode-row))))

(sv/defmethod ::get-owned-teams
  {::doc/added "2.8.0"
   ::sm/params schema:get-teams}
  [cfg {:keys [::rpc/profile-id]}]
  (get-owned-teams cfg profile-id))

;; --- Query: Team (by ID)

(declare get-team)

(def ^:private schema:get-team
  [:and
   [:map {:title "get-team"}
    [:id {:optional true} ::sm/uuid]
    [:file-id {:optional true} ::sm/uuid]]

   [:fn (fn [params]
          (or (contains? params :id)
              (contains? params :file-id)))]])

(sv/defmethod ::get-team
  {::doc/added "1.17"
   ::rpc/id-type :team
   ::sm/params schema:get-team}
  [cfg {:keys [::rpc/profile-id id file-id] :as params}]
  (let [team (get-team cfg :profile-id profile-id :team-id id :file-id file-id)]
    (if (contains? cf/flags :admin-console)
      (let [team (nitrate/add-organization-info-to-team cfg team params)]
        (first (nitrate/add-owner-licence-to-teams cfg [team] params)))
      team)))

(defn- get-organization-owner-viewer-team
  "When `profile-id` is a non-member owner of the organization that owns
  the requested team, returns the team shaped with viewer permissions;
  otherwise nil. `cfg` must carry the nitrate client."
  [cfg profile-id default-team-id params]
  (when-let [team-id (perms/resolve-team-id cfg params)]
    (when (nitrate/organization-owner-of-team? cfg profile-id team-id)
      ;; resolve-team-id already proved the team row live; the guard
      ;; that used to live here (when-not is-row-deleted?) was dead.
      (when-let [team (db/get* cfg :team {:id team-id})]
        (-> team
            (decode-row)
            (merge perms/viewer-role-flags)
            (assoc :is-default (= team-id default-team-id))
            (process-permissions))))))

(defn get-team
  [cfg & {:keys [profile-id team-id project-id file-id] :as params}]

  (assert (uuid? profile-id) "profile-id is mandatory")

  (let [{:keys [default-team-id] :as profile}
        (profile/get-profile cfg profile-id)

        sql
        (if (contains? cf/flags :subscriptions)
          sql:get-teams-with-permissions-and-subscription
          sql:get-teams-with-permissions)

        result
        (cond
          (some? team-id)
          (let [sql (str "WITH teams AS (" sql ") "
                         "SELECT * FROM teams WHERE id=?")]
            (db/exec-one! cfg [sql default-team-id profile-id team-id]))

          (some? project-id)
          (let [sql (str "WITH teams AS (" sql ") "
                         "SELECT t.* FROM teams AS t "
                         "  JOIN project AS p ON (p.team_id = t.id) "
                         " WHERE p.id=?")]
            (db/exec-one! cfg [sql default-team-id profile-id project-id]))

          (some? file-id)
          (let [sql (str "WITH teams AS (" sql ") "
                         "SELECT t.* FROM teams AS t "
                         "  JOIN project AS p ON (p.team_id = t.id) "
                         "  JOIN file AS f ON (f.project_id = p.id) "
                         " WHERE f.id=?")]
            (db/exec-one! cfg [sql default-team-id profile-id file-id]))

          :else
          (throw (IllegalArgumentException. "invalid arguments")))]

    (if result
      (-> result
          (decode-row)
          (process-permissions))
      (or (get-organization-owner-viewer-team cfg profile-id default-team-id params)
          (ex/raise :type :not-found
                    :code :team-does-not-exist)))))

;; --- Organization Viewers

(defn check-organization-viewer-role
  "Raises `:member-is-organization-viewer` when `role` is not viewer and
  `profile-id` is a Viewer in the organization of the team: a Viewer can
  only be viewer in its teams, and only the organization owner changes
  that, by making them an Editor. Fails closed when Nitrate cannot answer.

  Calls Nitrate over HTTP: use it outside a transaction when possible."
  [cfg team-id profile-id role]
  (when (and (not= :viewer role)
             (contains? (nitrate/get-team-organization-viewer-ids-strict cfg team-id) profile-id))
    (ex/raise :type :validation
              :code :member-is-organization-viewer
              :hint "a Viewer of the organization can only be viewer in its teams")))

;; --- People Invited to the Organization as Viewers

(defn get-invited-organization-viewer-emails
  "The emails, among `invitations` (maps with the `:email` and the
  `:profile-id` it has, if any), of people outside the organization whose
  pending invitations make them join it as Viewers: the org role chosen
  for them is Viewer, so they can only be viewers in its teams. Fails
  closed when Nitrate cannot answer. `joining-team-ids` count as teams of
  the organization: teams about to join it, which Nitrate does not list
  yet.

  Calls Nitrate over HTTP: use it outside a transaction."
  ([cfg organization-id invitations]
   (get-invited-organization-viewer-emails cfg organization-id invitations nil))
  ([cfg organization-id invitations joining-team-ids]
   (let [params     {:organization-id organization-id :throw-on-error? true}
         summary    (nitrate/call cfg :get-organization-summary params)
         member-ids (nitrate/call cfg :get-organization-members params)]
     (when (or (nil? summary) (nil? member-ids))
       (ex/raise :type :nitrate-unavailable
                 :hint "nitrate did not return the organization teams and members"))
     (let [member-ids (set member-ids)
           emails     (into []
                            (comp (remove #(contains? member-ids (:profile-id %)))
                                  (map :email))
                            invitations)]
       (if (empty? emails)
         #{}
         (let [team-ids (into (noh/get-organization-team-ids summary) joining-team-ids)
               roles    (db/run! cfg (fn [{:keys [::db/conn]}]
                                       (noh/get-chosen-organization-roles
                                        conn organization-id team-ids emails)))]
           (into #{}
                 (keep (fn [[email role]] (when (= :viewer role) email)))
                 roles)))))))

(defn check-invited-organization-viewer-role
  "Raises `:member-is-organization-viewer` when `role` is not viewer and
  `email`, outside the organization, is invited to it as a Viewer: its
  team invitations can only be viewer ones until the organization owner
  changes that org role. `profile-id` is the profile of `email`, if any.
  Fails closed when Nitrate cannot answer.

  Calls Nitrate over HTTP: use it outside a transaction."
  [cfg organization-id email profile-id role]
  (let [email (profile/clean-email email)]
    (when (and (not= :viewer role)
               (contains? (get-invited-organization-viewer-emails
                           cfg organization-id [{:email email :profile-id profile-id}])
                          email))
      (ex/raise :type :validation
                :code :member-is-organization-viewer
                :hint "a person invited to the organization as a Viewer can only be viewer in its teams"))))

(defn- mark-invited-organization-viewers
  "Flags with `:is-organization-viewer` the viewer `invitations` of people
  invited to the organization of the team as Viewers (see
  `get-invited-organization-viewer-emails`). Only to show it: a failed
  Nitrate lookup flags nobody, and the role changes check it again
  strictly. An invitation still stored as editor or admin is not flagged:
  it keeps its role selector, which only accepts viewer, so the flag never
  shows a role the invitation does not hold."
  [cfg team-id invitations]
  (let [pending (filter #(and (= :viewer (:role %))
                              (not (:is-organization-viewer %)))
                        invitations)]
    (if (and (contains? cf/flags :admin-console) (seq pending))
      (try
        (let [organization-id (-> (nitrate/call cfg :get-team-organization {:team-id team-id})
                                  :organization
                                  :id)
              emails          (if organization-id
                                (get-invited-organization-viewer-emails cfg organization-id pending)
                                #{})]
          (mapv #(cond-> % (contains? emails (:email %)) (assoc :is-organization-viewer true))
                invitations))
        (catch Throwable cause
          (l/error :hint "failed to get the people invited to the organization as viewers"
                   :team-id team-id
                   :cause cause)
          invitations))
      invitations)))

;; --- Query: Team Members

(def sql:team-members
  "SELECT tp.*,
          p.id,
          p.email,
          p.fullname AS name,
          p.fullname AS fullname,
          p.photo_id,
          p.is_active
     FROM team_profile_rel AS tp
     JOIN profile AS p ON (p.id = tp.profile_id)
    WHERE tp.team_id = ?")

(defn get-team-members
  [conn team-id]
  (db/exec! conn [sql:team-members team-id]))

(def ^:private schema:get-team-memebrs
  [:map {:title "get-team-members"}
   [:team-id ::sm/uuid]])

(defn mark-organization-viewers
  "Flags with `:is-organization-viewer` the rows whose profile, read with
  `get-profile-id`, is a Viewer in the organization of the team: their role
  in the team cannot be changed. Only to show it: a failed Nitrate lookup
  flags nobody, and the role changes check it again strictly."
  [cfg team-id get-profile-id rows]
  (if (contains? cf/flags :admin-console)
    (let [viewer-ids (nitrate/get-team-organization-viewer-ids cfg team-id)]
      (mapv #(assoc % :is-organization-viewer (contains? viewer-ids (get-profile-id %)))
            rows))
    rows))

(sv/defmethod ::get-team-members
  {::doc/added "1.17"
   ::doc/changes [["3.0" "Members flag `:is-organization-viewer` when the organization of the team limits them to viewer"]]
   ::sm/params schema:get-team-memebrs}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id team-id]}]
  (let [members (dm/with-open [conn (db/open pool)]
                  (check-read-permissions! cfg profile-id team-id)
                  (get-team-members conn team-id))]
    ;; Nitrate is asked outside the connection: it is an HTTP call.
    (mark-organization-viewers cfg team-id :id members)))

;; --- Query: Team Users

(declare get-users)
(declare get-team-for-file)

(def ^:private schema:get-team-users
  [:and {:title "get-team-users"}
   [:map
    [:team-id {:optional true} ::sm/uuid]
    [:file-id {:optional true} ::sm/uuid]]
   [:fn #(or (contains? % :team-id)
             (contains? % :file-id))]])

;; FIXME: split in two separated requests

(sv/defmethod ::get-team-users
  "Get team users by team-id or by file-id"
  {::doc/added "1.17"
   ::sm/params schema:get-team-users}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id team-id file-id]}]
  (dm/with-open [conn (db/open pool)]
    (if team-id
      (do
        (check-read-permissions! cfg profile-id team-id)
        (get-users conn team-id))
      (let [{team-id :id} (get-team-for-file conn file-id)]
        (check-read-permissions! cfg profile-id team-id)
        (get-users conn team-id)))))

;; This is a similar query to team members but can contain more data
;; because some user can be explicitly added to project or file (not
;; implemented in UI)

(def sql:team-users
  "select pf.id, pf.fullname, pf.photo_id, pf.email
     from profile as pf
    inner join team_profile_rel as tpr on (tpr.profile_id = pf.id)
    where tpr.team_id = ?
    union
   select pf.id, pf.fullname, pf.photo_id, pf.email
     from profile as pf
    inner join project_profile_rel as ppr on (ppr.profile_id = pf.id)
    inner join project as p on (ppr.project_id = p.id)
    where p.team_id = ?
   union
   select pf.id, pf.fullname, pf.photo_id, pf.email
     from profile as pf
    inner join file_profile_rel as fpr on (fpr.profile_id = pf.id)
    inner join file as f on (fpr.file_id = f.id)
    inner join project as p on (f.project_id = p.id)
    where p.team_id = ?")

(defn get-users
  [conn team-id]
  (db/exec! conn [sql:team-users team-id team-id team-id]))

;; Get the users but add the props property
(def sql:team-users+props
  "select pf.id, pf.fullname, pf.photo_id, pf.email, pf.props
     from profile as pf
    inner join team_profile_rel as tpr on (tpr.profile_id = pf.id)
    where tpr.team_id = ?
    union
   select pf.id, pf.fullname, pf.photo_id, pf.email, pf.props
     from profile as pf
    inner join project_profile_rel as ppr on (ppr.profile_id = pf.id)
    inner join project as p on (ppr.project_id = p.id)
    where p.team_id = ?
   union
   select pf.id, pf.fullname, pf.photo_id, pf.email, pf.props
     from profile as pf
    inner join file_profile_rel as fpr on (fpr.profile_id = pf.id)
    inner join file as f on (fpr.file_id = f.id)
    inner join project as p on (f.project_id = p.id)
    where p.team_id = ?")

(defn get-users+props
  [conn team-id]
  (db/exec! conn [sql:team-users+props team-id team-id team-id]))

(def sql:get-team-by-file
  "SELECT t.*
     FROM team AS t
     JOIN project AS p ON (p.team_id = t.id)
     JOIN file AS f ON (f.project_id = p.id)
    WHERE f.id = ?")

(defn get-team-for-file
  [conn file-id]
  (let [team (->> (db/exec! conn [sql:get-team-by-file file-id])
                  (remove db/is-row-deleted?)
                  (map decode-row)
                  (first))]
    (when-not team
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "database object not found"))

    team))

;; --- Query: Team Stats

(declare get-team-stats)

(def ^:private schema:get-team-stats
  [:map {:title "get-team-stats"}
   [:team-id ::sm/uuid]])

(sv/defmethod ::get-team-stats
  {::doc/added "1.17"
   ::sm/params schema:get-team-stats}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id team-id]}]
  (dm/with-open [conn (db/open pool)]
    (check-read-permissions! cfg profile-id team-id)
    (get-team-stats conn team-id)))

(def sql:team-stats
  "select (select count(*) from project where team_id = ?) as projects,
          (select count(*) from file as f join project as p on (p.id = f.project_id) where p.team_id = ?) as files")

(defn get-team-stats
  [conn team-id]
  (db/exec-one! conn [sql:team-stats team-id team-id]))

;; --- Query: Team invitations

(def ^:private schema:get-team-invitations
  [:map {:title "get-team-invitations"}
   [:team-id ::sm/uuid]])

(def sql:team-invitations
  "SELECT ti.email_to AS email,
          ti.role,
          (ti.valid_until < ?::timestamptz) AS expired,
          p.id AS profile_id
     FROM team_invitation AS ti
     LEFT JOIN profile AS p
            ON p.email = ti.email_to
           AND p.deleted_at IS NULL
    WHERE ti.team_id = ?
    ORDER BY ti.valid_until DESC, ti.created_at DESC")

(defn get-team-invitations
  "The invitations of the team. Each one carries the `:profile-id` of the
  invited email when it already has a profile."
  [conn team-id]
  (let [now (ct/now)]
    (->> (db/exec! conn [sql:team-invitations now team-id])
         (mapv #(update % :role keyword)))))

(sv/defmethod ::get-team-invitations
  {::doc/added "1.17"
   ::doc/changes [["3.0" "Invitations flag `:is-organization-viewer` when the organization of the team limits the invited person to viewer"]]
   ::sm/params schema:get-team-invitations}
  [{:keys [::db/pool] :as cfg} {:keys [::rpc/profile-id team-id]}]
  (check-invitation-permissions cfg profile-id team-id)

  (let [invitations (dm/with-open [conn (db/open pool)]
                      (get-team-invitations conn team-id))]
    ;; The profile id only serves to find the Viewers: the list shows emails.
    (->> (mark-organization-viewers cfg team-id :profile-id invitations)
         (mark-invited-organization-viewers cfg team-id)
         (mapv #(dissoc % :profile-id)))))


;; --- COMMAND QUERY: get-team-info

(defn get-team-info
  [cfg {:keys [id] :as params}]
  (-> (db/get* cfg :team
               {:id id}
               {::sql/columns [:id :is-default :features]})
      (decode-row)))

(sv/defmethod ::get-team-info
  "Retrieve minimal team info by its ID."
  {::rpc/auth false
   ::doc/added "2.2.0"
   ::sm/params schema:get-team}
  [cfg params]
  (db/tx-run! cfg get-team-info params))


;; --- Mutation: Create Team

(declare create-team)
(declare create-project)
(declare create-project-role)
(declare ^:private create-team*)
(declare ^:private create-team-role)
(declare ^:private create-team-default-project)

(def ^:private schema:create-team
  [:map {:title "create-team" :closed true}
   [:name types.team/schema:team-name]
   [:features {:optional true} ::cfeat/features]
   [:organization-id {:optional true} ::sm/uuid]
   [:is-default {:optional true} :boolean]])

(sv/defmethod ::create-team
  {::doc/added "1.17"
   ::doc/changes [["2.19" "The optional :id param is rejected with a params-validation error; the server always generates the identifier"]]
   ::sm/params schema:create-team}
  [cfg {:keys [::rpc/profile-id organization-id] :as params}]

  (quotes/check! cfg {::quotes/id ::quotes/teams-per-profile
                      ::quotes/profile-id profile-id})

  ;; When creating inside an organization, verify the user has permission to do so.
  ;; Fail closed: if organization permissions cannot be fetched, deny the operation.
  (when (and organization-id (contains? cf/flags :admin-console))
    ;; Verify caller is a member of the organization
    (nitrate/assert-membership cfg profile-id organization-id)

    (let [organization-perms (nitrate/call cfg :get-organization-permissions
                                           {:organization-id organization-id
                                            ::rpc/profile-id profile-id})]
      (if (nil? organization-perms)
        (ex/raise :type :validation
                  :code :not-allowed
                  :hint "Unable to verify organization permissions")
        (when-not (cto/allowed? :create-team
                                {:organization-perms organization-perms
                                 :profile-id profile-id})
          (ex/raise :type :validation
                    :code :not-allowed
                    :hint "You are not allowed to create teams in this organization")))))

  (let [features (-> (cfeat/get-enabled-features cf/flags)
                     (set/difference cfeat/frontend-only-features)
                     (set/difference cfeat/no-team-inheritable-features))
        params   (-> params
                     (assoc :profile-id profile-id)
                     (assoc :features features))
        team     (db/tx-run! cfg create-team params)]

    (with-meta team
      {::audit/props {:id (:id team)
                      :team-id (:id team)
                      :is-default (:is-default team)
                      :created-at (:created-at team)
                      :modified-at (:modified-at team)}})))


(defn create-default-organization-team
  ([cfg profile-id organization-id]
   (create-default-organization-team cfg profile-id organization-id uuid/zero))
  ([cfg profile-id organization-id actor-id]
   (quotes/check! cfg {::quotes/id ::quotes/teams-per-profile
                       ::quotes/profile-id profile-id})

   (let [features (-> (cfeat/get-enabled-features cf/flags)
                      (set/difference cfeat/frontend-only-features)
                      (set/difference cfeat/no-team-inheritable-features))
         params   {:profile-id profile-id
                   :name "Personal Projects"
                   :features features
                   :organization-id organization-id
                   :is-default true}
         team     (create-team cfg params {:actor-id (or actor-id uuid/zero)
                                           :emit-team-event true})]
     (select-keys team [:id]))))

(declare limit-invitations-to-viewer)

(defn- join-organization
  "If needed, create a default team for the user on the organization,
  and initialize the user in the organization with the org `role` or,
  when nil, the one their pending invitations to it carry, Editor
  without any. The pending editor or admin team invitations of a Viewer
  become viewer invitations. Answers the `:default-team-id` and the
  `:role`, or nil when the user already belongs to the organization."
  [cfg profile-id organization-id email role actor-id]
  (assert (db/connection-map? cfg)
          "expected cfg with valid connection")
  (when (contains? cf/flags :admin-console)
    (db/tx-run!
     cfg
     (fn [{:keys [::db/conn] :as tx-cfg}]

       (let [membership (nitrate/call cfg :get-organization-membership {:profile-id profile-id
                                                                        :organization-id organization-id})]
         ;; Only when the user doesn't belong to the organization yet
         (when (and
                (some? (:organization-id membership)) ;; the organization exists
                (not (:is-member membership)))        ;; the user is not a member of the organization yet

           (let [summary          (nitrate/call cfg :get-organization-summary {:organization-id organization-id})
                 team-ids         (noh/get-organization-team-ids summary)
                 member-email     (or email (:email (db/get conn :profile {:id profile-id} {:columns [:email]})))
                 role             (or role
                                      (noh/get-pending-organization-role conn organization-id team-ids member-email)
                                      :editor)
                 default-team     (create-default-organization-team (assoc tx-cfg ::db/conn conn) profile-id organization-id actor-id)
                 default-team-id  (:id default-team)
                 result           (nitrate/call tx-cfg :add-profile-to-organization (cond-> {:profile-id profile-id
                                                                                             :team-id default-team-id
                                                                                             :organization-id organization-id
                                                                                             :role role}
                                                                                      (some? email) (assoc :email email)))]
             (when (not (:is-member result))
               (ex/raise :type :internal
                         :code :failed-add-profile-organization-nitrate
                         :context {:profile-id profile-id
                                   :organization-id organization-id
                                   :default-team-id default-team-id}))
             (when (= :viewer role)
               ;; A Viewer keeps their Personal Projects as a read-only
               ;; owner, as when a member becomes a Viewer.
               (let [current (db/get* conn :team-profile-rel {:team-id default-team-id :profile-id profile-id})]
                 (db/update! conn :team-profile-rel
                             types.team/read-only-owner-flags
                             {:team-id default-team-id :profile-id profile-id})
                 (when (membership-flags-changed? current types.team/read-only-owner-flags)
                   (submit-membership-change-event
                    tx-cfg
                    (merge types.team/read-only-owner-flags
                           {:team-id default-team-id :profile-id profile-id})
                    {:actor-id profile-id})))
               (limit-invitations-to-viewer tx-cfg {:email member-email
                                                    :team-ids team-ids
                                                    :organization-id organization-id
                                                    :organization-owner-id (or (:owner-id summary) profile-id)}))
             {:default-team-id default-team-id
              :role role})))))))

(defn initialize-user-in-organization
  "If needed, create a default team for the user on the organization,
   and initialize the user in the organization, with the org `role`
   when given: see `join-organization`."
  ([cfg profile-id organization-id]
   (initialize-user-in-organization cfg profile-id organization-id nil nil))
  ([cfg profile-id organization-id email]
   (initialize-user-in-organization cfg profile-id organization-id email nil))
  ([cfg profile-id organization-id email role]
   (initialize-user-in-organization cfg profile-id organization-id email role nil))
  ([cfg profile-id organization-id email role actor-id]
   (:default-team-id (join-organization cfg profile-id organization-id email role actor-id))))

(defn- submit-membership-event
  "Emits an audit event for a new team membership, so the event stream carries
  every membership add, including the ones that only happen as a side effect of
  another command (team creation, invitation accepted without email roundtrip,
  duplicated team). `event-opts` carries what the row lacks: `:actor-id` (the
  action owner, defaulting to the member) and `:rpc-params` (request context,
  which sibling events get from `prepare-rpc-event`)."
  [cfg {:keys [profile-id team-id] :as params} {:keys [actor-id rpc-params]}]
  (when cf/audit-persist?
    (audit/submit cfg
                  (-> (audit/event-from-rpc-params (or rpc-params {}))
                      (assoc :name "add-team-member"
                             :type "action"
                             :profile-id (or actor-id profile-id))
                      (assoc :props (d/without-nils
                                     {:team-id team-id
                                      :member-id profile-id
                                      :role (params->role params)
                                      :is-owner (boolean (:is-owner params))
                                      :is-admin (boolean (:is-admin params))
                                      :can-edit (boolean (:can-edit params))}))))))

(defn add-profile-to-team!
  ([cfg params]
   (add-profile-to-team! cfg params nil nil))
  ([cfg params options]
   (add-profile-to-team! cfg params options nil))
  ([{:keys [::db/conn] :as cfg} {:keys [:profile-id :team-id] :as params} options event-opts]
   (assert (db/connection-map? cfg)
           "expected cfg with valid connection")
   (let [joined  (when (contains? cf/flags :admin-console)
                   (let [membership (nitrate/call cfg :get-organization-membership-by-team {:profile-id profile-id :team-id team-id})]
                     ;; Only when the team belong to an organization and the user is not a member
                     (when (and
                            (some? (:organization-id membership)) ;; the team do belong to an organization
                            (not (:is-member membership)))        ;; the user is not a member of the organization yet
                       (join-organization cfg profile-id (:organization-id membership) nil nil (:actor-id event-opts)))))
         ;; Who joins the organization as a Viewer joins the team as viewer.
         params  (cond-> params
                   (= :viewer (:role joined))
                   (merge (get types.team/permissions-for-role :viewer)))
         options (merge options {::db/return-keys [:id]})
         result  (db/insert! conn :team-profile-rel (assoc params :id (uuid/next)) options)]
     ;; Only emit when a row was actually inserted: with `on-conflict-do-nothing`
     ;; an existing membership returns nil and must not be reported twice.
     (when (some? result)
       (submit-membership-event cfg params event-opts))
     result)))

(defn create-team
  "This is a complete team creation process, it creates the team
  object and all related objects (default role and default project)."
  ([cfg params]
   (create-team cfg params {}))
  ([{:keys [::db/conn] :as cfg} params {:keys [actor-id emit-team-event]}]
   (assert (db/connection-map? cfg)
           "expected cfg with valid connection")
   (let [team    (create-team* conn params)
         params  (assoc params
                        :team-id (:id team)
                        :role :owner)
         project (create-team-default-project conn params)
         actor   (or actor-id (::rpc/profile-id params) (:profile-id params) uuid/zero)]
     (create-team-role cfg params actor)
     (when emit-team-event
       (audit/submit-create-event cfg {::rpc/profile-id actor}
                                  "create-team"
                                  (assoc (select-keys team [:id :name :is-default :created-at :modified-at])
                                         :team-id (:id team)
                                         :organization-id (:organization-id params)
                                         :features (:features params))))
     (audit/submit-create-event cfg {::rpc/profile-id actor}
                                "create-project"
                                (select-keys project [:id :team-id :name :is-default :created-at :modified-at]))
     ;; Set team organization in Nitrate if organization-id is provided
     (when (and (contains? cf/flags :admin-console) (:organization-id params))
       (nitrate/set-team-organization cfg team params))
     (assoc team :default-project-id (:id project)))))

(defn- create-team*
  [conn {:keys [id name is-default features]}]
  (let [id         (or id (uuid/next))
        is-default (if (boolean? is-default) is-default false)
        features   (db/create-array conn "text" features)
        name       (d/normalize-string name)
        team       (db/insert! conn :team
                               {:id id
                                :name name
                                :features features
                                :is-default is-default})]
    (decode-row team)))

(defn- create-team-role
  [cfg {:keys [profile-id team-id role]} actor-id]
  (assert (db/connection-map? cfg)
          "expected cfg with valid connection")
  (let [params {:team-id team-id
                :profile-id profile-id}
        params (perms/assign-role-flags params role)]
    (add-profile-to-team! cfg params nil {:actor-id actor-id})))

(defn- create-team-default-project
  [conn {:keys [profile-id team-id] :as params}]
  (let [project {:id (uuid/next)
                 :team-id team-id
                 :name "Drafts"
                 :is-default true}
        project (create-project conn project)]
    (create-project-role conn profile-id (:id project) :owner)
    project))

;; NOTE: we have project creation here because there are cyclic
;; dependency between teams and projects namespaces, and the project
;; creation happens in both sides, on team creation and on simple
;; project creation, so it make sense to have this functions in this
;; namespace too.

(defn create-project
  [conn {:keys [id team-id name is-default created-at modified-at]}]
  ;; NOTE: the explicit id is kept for internal callers that duplicate or
  ;; import projects with a remapped id (see management.clj); the RPC
  ;; commands no longer accept a client-provided id.
  (let [id         (or id (uuid/next))
        is-default (if (boolean? is-default) is-default false)
        name       (d/normalize-string name)
        params     {:id id
                    :name name
                    :team-id team-id
                    :is-default is-default
                    :created-at created-at
                    :modified-at modified-at}]
    (db/insert! conn :project (d/without-nils params))))

(defn create-project-role
  [conn profile-id project-id role]
  (let [params {:project-id project-id
                :profile-id profile-id
                :id (uuid/next)}]
    (->> (perms/assign-role-flags params role)
         (db/insert! conn :project-profile-rel))))

;; --- Mutation: Update Team

(def ^:private schema:update-team
  [:map {:title "update-team"}
   [:name types.team/schema:team-name]
   [:id ::sm/uuid]])

(sv/defmethod ::update-team
  {::doc/added "1.17"
   ::rpc/id-type :team
   ::sm/params schema:update-team
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id id name]}]
  (check-edition-permissions! conn profile-id id)
  (let [name (d/normalize-string name)]
    (db/update! conn :team
                {:name name}
                {:id id}))
  (rph/with-meta (rph/wrap)
    {::audit/props {:team-id id}}))


;; --- Mutation: Leave Team

;; Remove every team-scoped relation of a profile that leaves (or is
;; removed from) a team. File and project roles hang from the team
;; membership: keeping them would let the former member keep reading
;; and editing files through `sql:file-permissions`. Pins are personal
;; state of the same team, so they go too. Other teams are untouched,
;; and rejoining grants fresh roles. Runs inside the caller's
;; transaction.
(def ^:private sql:delete-team-file-rels
  "DELETE FROM file_profile_rel AS fpr
    USING file AS f
    INNER JOIN project AS p ON (p.id = f.project_id)
    WHERE fpr.file_id = f.id
      AND p.team_id = ?
      AND fpr.profile_id = ?")

(def ^:private sql:delete-team-project-rels
  "DELETE FROM project_profile_rel AS ppr
    USING project AS p
    WHERE ppr.project_id = p.id
      AND p.team_id = ?
      AND ppr.profile_id = ?")

(defn- delete-team-rels
  [conn profile-id team-id]
  (db/exec! conn [sql:delete-team-file-rels team-id profile-id])
  (db/exec! conn [sql:delete-team-project-rels team-id profile-id])
  (db/delete! conn :team-project-profile-rel {:profile-id profile-id
                                              :team-id team-id})
  (db/delete! conn :team-profile-rel {:profile-id profile-id
                                      :team-id team-id}))

(defn assign-team-owner
  "Makes `owner-id` the owner of the team, adding them to it when they
  are not a member yet. Expects a transaction in `cfg`. When the new
  owner is already a member, emits a membership-change event if their
  flags actually changed, carrying the caller's `:prev-owner-id`; when
  they are added, the usual `add-team-member` event carries the actor."
  [{:keys [::db/conn] :as cfg} team-id owner-id {:keys [actor-id rpc-params prev-owner-id]}]
  (let [owner-flags (get types.team/permissions-for-role :owner)
        current     (db/get* conn :team-profile-rel {:team-id team-id :profile-id owner-id})]
    (if current
      (do
        (db/update! conn :team-profile-rel
                    owner-flags
                    {:team-id team-id :profile-id owner-id})
        (when (membership-flags-changed? current owner-flags)
          (submit-membership-change-event
           cfg
           (merge owner-flags {:team-id team-id :profile-id owner-id})
           {:actor-id actor-id
            :rpc-params rpc-params
            :prev-owner-id prev-owner-id})))
      (add-profile-to-team! cfg (assoc owner-flags
                                       :team-id team-id
                                       :profile-id owner-id)
                            nil
                            {:actor-id actor-id :rpc-params rpc-params}))))

(defn- get-organization-owner-id
  "The owner of the organization of `team`, who can take it over without
  being a member of it. Nil when the team belongs to no organization or
  the admin console is disabled. Fails closed when Nitrate cannot answer.

  Calls Nitrate over HTTP: use it only when the answer is needed."
  [cfg team]
  (when (contains? cf/flags :admin-console)
    (-> (nitrate/add-organization-info-to-team-strict cfg team nil)
        (get-in [:organization :owner-id]))))

(defn leave-team
  [{:keys [::db/conn ::mbus/msgbus] :as cfg} {:keys [profile-id id reassign-to actor-id] :as params}]
  (let [perms   (get-permissions conn profile-id id)
        members (get-team-members conn id)
        team    (db/get conn :team {:id id})]

    (cond
      ;; we can only proceed if there are more members in the team
      ;; besides the current profile
      (<= (count members) 1)
      (ex/raise :type :validation
                :code :no-enough-members-for-leave
                :context {:members (count members)})

      ;; if the `reassign-to` is filled and has a different value
      ;; than the current profile-id, we proceed to reassing the
      ;; owner role to profile identified by the `reassign-to`.
      ;; Ignore the reasignation if the current profile is not
      ;; the owner. A read-only owner works in the team as a viewer and
      ;; cannot hand it over either.
      (and reassign-to
           (not= reassign-to profile-id)
           (:is-owner perms)
           (not (types.team/read-only-owner? perms)))
      (let [member (d/seek #(= reassign-to (:id %)) members)]
        ;; Besides a member, the organization owner can take the team
        ;; over: with only Viewers of the organization left, nobody else can
        (when-not (or member
                      (= reassign-to (get-organization-owner-id cfg team)))
          (ex/raise :type :not-found :code :member-does-not-exist))

        ;; A Viewer of the organization cannot own one of its teams
        (check-organization-viewer-role cfg id reassign-to :owner)

        ;; unasign owner role to current profile
        (db/update! conn :team-profile-rel
                    {:is-owner false}
                    {:team-id id
                     :profile-id profile-id})

        ;; assign owner role to new profile
        (assign-team-owner cfg id reassign-to {:actor-id (or actor-id profile-id)
                                               :rpc-params params
                                               :prev-owner-id profile-id})

        ;; notify new owner
        (mbus/pub! msgbus
                   :topic reassign-to
                   :message {:type :team-role-change
                             :topic reassign-to
                             :team-id id
                             :role :owner}))

      ;; and finally, if all other conditions does not match and the
      ;; current profile is owner, we dont allow it because there
      ;; must always be an owner.
      (:is-owner perms)
      (ex/raise :type :validation
                :code :owner-cant-leave-team
                :hint "releasing owner before leave"))

    (delete-team-rels conn profile-id id)

    ;; The leaver is told so, exactly as a removed member is, so the
    ;; session stops asking for content it can no longer read.
    (db/after-commit
     (fn []
       (mbus/pub! msgbus
                  :topic profile-id
                  :message {:type :team-membership-change
                            :change :removed
                            :team-id id
                            :team-name (:name team)})))
    (ntf/notify-permissions-changed cfg profile-id)

    nil))

(def ^:private schema:leave-team
  [:map {:title "leave-team"}
   [:id ::sm/uuid]
   [:reassign-to {:optional true} ::sm/uuid]])

(sv/defmethod ::leave-team
  {::doc/added "1.17"
   ::rpc/id-type :team
   ::sm/params schema:leave-team
   ::db/transaction true}
  [cfg {:keys [::rpc/profile-id id] :as params}]
  (rph/with-meta (rph/wrap (leave-team cfg (assoc params :profile-id profile-id)))
    {::audit/props {:member-id profile-id
                    :team-id id}}))


;; --- Mutation: Delete Team

(defn delete-team
  "Mark a team for deletion"
  [{:keys [::db/conn] :as cfg} {:keys [profile-id team-id] :as params}]

  (let [team  (get-team conn :profile-id profile-id :team-id team-id)
        team  (if (contains? cf/flags :admin-console)
                (nitrate/add-organization-info-to-team cfg team params)
                team)
        perms (get team :permissions)
        organization   (:organization team)
        in-organization? (and (contains? cf/flags :admin-console) organization)
        can-delete?
        (if in-organization?
          (cto/allowed? :delete-team
                        {:organization-perms organization
                         :profile-id profile-id
                         :team-perms perms})
          (boolean (:is-owner perms)))]

    (when-not can-delete?
      (ex/raise :type :validation
                :code :only-owner-can-delete-team))

    ;; Protect the user's personal default team from deletion.
    ;; Organization-scoped default teams ("Personal Projects") are allowed to be deleted when they have no files.
    (when (and (:is-default team) (not in-organization?))
      (ex/raise :type :validation
                :code :non-deletable-team
                :hint "impossible to delete default team"))

    (let [delay           (ldel/get-deletion-delay team)
          organization-id (dm/get-in team [:organization :id])
          team-name       (:name team)
          team            (db/update! conn :team
                                      {:deleted-at (ct/in-future delay)}
                                      {:id team-id}
                                      {::db/return-keys true})]

      ;; Api call to nitrate
      (when (contains? cf/flags :admin-console)
        (nitrate/call cfg :delete-team {:profile-id profile-id :team-id team-id}))

      (jobs/submit cfg
                   {::jobs/name :delete-object
                    ::jobs/params {:object :team
                                   :deleted-at (:deleted-at team)
                                   :id team-id}})
      ;; The team is soft-deleted, so every subscription its members hold
      ;; loses its authorization at once. One event: the watcher resolves
      ;; the members itself.
      (ntf/notify-team-permissions-changed cfg team-id)
      (rph/with-meta (rph/wrap team)
        {::audit/props {:organization-id organization-id
                        :team-id team-id
                        :team-name team-name}}))))

(def ^:private schema:delete-team
  [:map {:title "delete-team"}
   [:id ::sm/uuid]])

(sv/defmethod ::delete-team
  "Marks a team for deletion. A read-only owner can delete the projects
  and files of their Personal Projects, but not the team itself."
  {::doc/added "1.17"
   ::rpc/id-type :team
   ::sm/params schema:delete-team
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id id] :as params}]
  (when (types.team/read-only-owner? (get-permissions conn profile-id id))
    (ex/raise :type :validation
              :code :only-owner-can-delete-team))
  (let [result (delete-team cfg {:team-id id :profile-id profile-id})
        team   (rph/unwrap result)]
    ;; The client keeps receiving nil; the audit event carries the deleted row.
    ;; Both prop sets are kept: the organization ones (develop) and the entity
    ;; identity and timestamps (staging); `with-meta` merges shallowly, so the
    ;; maps are merged explicitly.
    (rph/with-meta (rph/wrap)
      {::audit/props (merge (::audit/props (meta result))
                            {:id (:id team)
                             :name (:name team)
                             :created-at (:created-at team)
                             :modified-at (:modified-at team)
                             :deleted-at (:deleted-at team)})})))

;; --- Mutation: Team Update Role

(defn update-team-member-role
  [{:keys [::db/conn ::mbus/msgbus] :as cfg} {:keys [profile-id team-id member-id role] :as params}]
  ;; We retrieve all team members instead of query the
  ;; database for a single member. This is just for
  ;; convenience, if this becomes a bottleneck or problematic,
  ;; we will change it to more efficient fetch mechanisms.
  (let [perms   (get-permissions conn profile-id team-id)
        members (get-team-members conn team-id)
        member  (d/seek #(= member-id (:id %)) members)
        is-owner? (:is-owner perms)
        is-admin? (:is-admin perms)]

    ;; If no member is found, just 404
    (when-not member
      (ex/raise :type :not-found
                :code :member-does-not-exist))

    ;; First check if we have permissions to change roles. An owner is
    ;; always an admin too, except a read-only owner, who cannot.
    (when-not is-admin?
      (ex/raise :type :validation
                :code :insufficient-permissions))

    ;; Don't allow change role of owner member
    (when (:is-owner member)
      (ex/raise :type :validation
                :code :cant-change-role-to-owner))

    ;; Don't allow promote to owner to admin users.
    (when (and (not is-owner?) (= role :owner))
      (ex/raise :type :validation
                :code :cant-promote-to-owner))

    (mbus/pub! msgbus
               :topic member-id
               :message {:type :team-role-change
                         :topic member-id
                         :team-id team-id
                         :role role})

    (let [params (get types.team/permissions-for-role role)]
      ;; Only allow single owner on team
      (when (= role :owner)
        (db/update! conn :team-profile-rel
                    {:is-owner false}
                    {:team-id team-id
                     :profile-id profile-id}))

      (db/update! conn :team-profile-rel
                  params
                  {:team-id team-id
                   :profile-id member-id})

      ;; A role change never removes read access on its own, but the open
      ;; subscriptions are re-checked rather than assumed: the watcher
      ;; decides from fresh data, which is also what keeps a downgrade to
      ;; viewer from being mistaken for a revocation.
      (ntf/notify-permissions-changed cfg member-id)
      nil)))

(def ^:private schema:update-team-member-role
  [:map {:title "update-team-member-role"}
   [:team-id ::sm/uuid]
   [:member-id ::sm/uuid]
   [:role types.team/schema:role]])

(sv/defmethod ::update-team-member-role
  {::doc/added "1.17"
   ::sm/params schema:update-team-member-role}
  [cfg {:keys [::rpc/profile-id team-id member-id role] :as params}]
  ;; Checked before the transaction because it asks Nitrate. Only for who
  ;; can change roles: anybody else gets the usual permission error.
  (let [perms (get-permissions cfg profile-id team-id)]
    (when (or (:is-owner perms) (:is-admin perms))
      (check-organization-viewer-role cfg team-id member-id role)))
  (db/tx-run! cfg update-team-member-role (assoc params :profile-id profile-id))
  ;; The client keeps receiving nil; when ownership moves, the audit event
  ;; names the demoted member so a projection can keep a single owner.
  (rph/with-meta (rph/wrap)
    {::audit/props (merge (get types.team/permissions-for-role (:role params))
                          (when (= :owner (:role params))
                            {:prev-owner-id profile-id}))}))

;; --- Limit an organization Viewer to viewer

;; The teams where the member can still edit: the ones whose role has to
;; drop to viewer. Default teams stay out: this check covers the
;; profile's own default team. An organization's "Your Penpot" team is
;; not flagged `is_default` here: Nitrate leaves it out of `team-ids`
;; when it limits a member, and a team joining an organization is never
;; one.
(def ^:private sql:get-member-editable-teams
  "SELECT t.id, t.name, t.photo_id, tpr.is_owner
     FROM team_profile_rel AS tpr
     JOIN team AS t ON t.id = tpr.team_id
    WHERE tpr.profile_id = ?
      AND t.id = ANY(?)
      AND t.deleted_at IS NULL
      AND t.is_default IS FALSE
      AND tpr.can_edit IS TRUE
      FOR UPDATE OF tpr")

(def ^:private sql:downgrade-member-team-invitations
  "UPDATE team_invitation AS ti
      SET role = 'viewer',
          updated_at = now()
     FROM profile AS p
    WHERE p.id = ?
      AND lower(ti.email_to) = lower(p.email)
      AND ti.team_id = ANY(?)
      AND ti.role IN ('editor', 'admin')
RETURNING ti.team_id, ti.email_to")

(defn- submit-invitation-role-event
  "Records a pending invitation turned into a viewer invitation with the
  event and props of the same change made by hand, attributed to who
  asked for it: the member who brings the team into the organization, or
  the organization owner when Nitrate asks with its shared key. The
  organization travels with it: the team could leave it before the event
  is archived."
  [cfg {:keys [::rpc/profile-id organization-owner-id organization-id] :as params} {:keys [team-id email-to]}]
  (when cf/audit-persist?
    (audit/submit cfg
                  (-> (audit/event-from-rpc-params params)
                      (assoc :name "update-team-invitation-role"
                             :profile-id (if (or (nil? profile-id) (= uuid/zero profile-id))
                                           organization-owner-id
                                           profile-id)
                             :props (d/without-nils
                                     {:organization-id organization-id
                                      :team-id team-id
                                      :email email-to
                                      :role :viewer}))))))

(defn limit-member-to-viewer
  "Limits a Viewer of an organization to viewer in the given teams of the
  organization: their team roles drop to viewer, the teams they own pass
  to the organization owner and their pending editor or admin team
  invitations become viewer invitations. Answers the teams whose
  ownership moved, as rows with `:id`, `:name` and `:photo-id`.

  Expects a transaction in `cfg`."
  [{:keys [::db/conn ::mbus/msgbus] :as cfg} {:keys [profile-id organization-owner-id team-ids] :as params}]
  (when (= profile-id organization-owner-id)
    (ex/raise :type :validation
              :code :cant-change-organization-owner-role))

  (let [team-ids-array (db/create-array conn "uuid" team-ids)
        teams          (db/exec! conn [sql:get-member-editable-teams profile-id team-ids-array])
        owned-teams    (filterv :is-owner teams)
        owner-name     (when (seq owned-teams)
                         (:fullname (db/get conn :profile {:id organization-owner-id})))
        viewer-flags   (get types.team/permissions-for-role :viewer)]

    ;; The organization owner's sessions get no message: the dashboard
    ;; reads the team again the next time they open it.
    (doseq [{:keys [id]} owned-teams]
      (assign-team-owner cfg id organization-owner-id {:actor-id organization-owner-id
                                                       :rpc-params params
                                                       :prev-owner-id profile-id}))

    (doseq [{:keys [id]} teams]
      (db/update! conn :team-profile-rel
                  viewer-flags
                  {:team-id id :profile-id profile-id})
      (submit-membership-change-event
       cfg
       (merge viewer-flags {:team-id id :profile-id profile-id})
       {:actor-id organization-owner-id :rpc-params params}))

    (doseq [invitation (db/exec! conn [sql:downgrade-member-team-invitations profile-id team-ids-array])]
      (submit-invitation-role-event cfg params invitation))

    ;; Deferred past the commit: the member's sessions read the team
    ;; again when told, and a rolled back change must not be announced.
    ;; The former owner learns who owns the team now; everybody else
    ;; gets the plain role change.
    (db/after-commit
     (fn []
       (doseq [{:keys [id name is-owner]} teams]
         (mbus/pub! msgbus
                    :topic profile-id
                    :message (cond-> {:type :team-role-change
                                      :topic profile-id
                                      :team-id id
                                      :role :viewer}
                               is-owner
                               (assoc :team-name name
                                      :new-owner-name owner-name))))))

    (when (seq teams)
      (ntf/notify-permissions-changed cfg profile-id))

    (mapv #(select-keys % [:id :name :photo-id]) owned-teams)))

(def ^:private sql:downgrade-email-team-invitations
  "UPDATE team_invitation
      SET role = 'viewer',
          updated_at = now()
    WHERE email_to = lower(?)
      AND team_id = ANY(?)
      AND role IN ('editor', 'admin')
RETURNING team_id, email_to")

(defn limit-invitations-to-viewer
  "Turns the pending editor or admin invitations of `email` to the given
  teams of an organization into viewer invitations, for a person who is,
  or is invited to be, a Viewer of it. Expects a connection in `cfg`."
  [{:keys [::db/conn] :as cfg} {:keys [email team-ids] :as params}]
  (let [team-ids-array (db/create-array conn "uuid" team-ids)]
    (doseq [invitation (db/exec! conn [sql:downgrade-email-team-invitations email team-ids-array])]
      (submit-invitation-role-event cfg params invitation))))

;; --- Mutation: Delete Team Member

(def ^:private schema:delete-team-member
  [:map {:title "delete-team-member"}
   [:team-id ::sm/uuid]
   [:member-id ::sm/uuid]])

(sv/defmethod ::delete-team-member
  {::doc/added "1.17"
   ::sm/params schema:delete-team-member
   ::db/transaction true}
  [{:keys [::db/conn ::mbus/msgbus] :as cfg} {:keys [::rpc/profile-id team-id member-id] :as params}]
  (let [team    (get-team conn :profile-id profile-id :team-id team-id)
        perms   (get-permissions conn profile-id team-id)
        members (get-team-members conn team-id)
        member  (d/seek #(= member-id (:id %)) members)]
    ;; An owner is always an admin too, except a read-only owner, who
    ;; cannot remove members.
    (when-not (:is-admin perms)
      (ex/raise :type :validation
                :code :insufficient-permissions))

    (when (= member-id profile-id)
      (ex/raise :type :validation
                :code :cant-remove-yourself))

    (when-not member
      (ex/raise :type :not-found
                :code :member-does-not-exist))

    (when (and (:is-owner member)
               (not (:is-owner perms)))
      (ex/raise :type :validation
                :code :cant-remove-owner))

    (delete-team-rels conn member-id team-id)

    ;; A removed member that owns the organization of this team keeps
    ;; read-only access to it, so instead of kicking them out we degrade
    ;; their session to viewer, same as any other role change.
    (if (nitrate/organization-owner-of-team? cfg member-id team-id)
      (mbus/pub! msgbus
                 :topic member-id
                 :message {:type :team-role-change
                           :topic member-id
                           :team-id team-id
                           :role :viewer})
      (mbus/pub! msgbus
                 :topic member-id
                 :message {:type :team-membership-change
                           :change :removed
                           :team-id team-id
                           :team-name (:name team)}))

    ;; Whatever this member may still read through another path (an
    ;; organization owner keeps read-only access), the subscriptions they
    ;; already hold have to be re-checked, not trusted from here on.
    (ntf/notify-permissions-changed cfg member-id)

    nil))

;; --- Mutation: Update Team Photo

(declare upload-photo)
(declare ^:private update-team-photo)

(def ^:private schema:update-team-photo
  [:map {:title "update-team-photo"}
   [:team-id ::sm/uuid]
   [:file media.v/schema:upload]])

(sv/defmethod ::update-team-photo
  {::doc/added "1.17"
   ::climit/id [[:process-image/by-profile ::rpc/profile-id]
                [:process-image/global]]
   ::sm/params schema:update-team-photo
   ::rpc/multipart-only-params [:file]}
  [cfg {:keys [::rpc/profile-id file] :as params}]
  ;; Validate incoming mime type

  (media.v/check-upload-path file)
  (media.v/check-media-type file #{"image/jpeg" "image/png" "image/webp"})
  (media.v/check-media-size file)
  (update-team-photo cfg (assoc params :profile-id profile-id)))

(defn update-team-photo
  [{:keys [::db/pool ::sto/storage] :as cfg} {:keys [profile-id team-id file] :as params}]
  (let [team  (get-team pool :profile-id profile-id :team-id team-id)
        photo (profile/upload-photo cfg params)]

    (check-admin-permissions! pool profile-id team-id)

    ;; Mark object as touched for make it ellegible for tentative
    ;; garbage collection.
    (when-let [id (:photo-id team)]
      (sto/touch-object! storage id))

    ;; Save new photo
    (db/update! pool :team
                {:photo-id (:id photo)}
                {:id team-id})

    (rph/with-meta (assoc team :photo-id (:id photo))
      {::audit/replace-props
       {:team-id team-id
        :file-name (:filename file)
        :file-size (:size file)
        :file-path (str (:path file))
        :file-mtype (:mtype file)}})))
