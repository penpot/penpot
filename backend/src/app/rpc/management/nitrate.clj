;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.management.nitrate
  "Internal Nitrate HTTP RPC API. Provides authenticated access to
  organization management and token validation endpoints."
  (:require
   [app.auth :as aauth]
   [app.auth.oidc :as oidc]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.media :as cm]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.organization :as cto]
   [app.common.types.profile :refer [schema:profile, schema:basic-profile]]
   [app.common.types.team :as ctt :refer [schema:team]]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.email :as eml]
   [app.http :as-alias http]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.media.svg :as svg]
   [app.media.validation :as media.v]
   [app.msgbus :as mbus]
   [app.nitrate :as nitrate]
   [app.rpc :as rpc]
   [app.rpc.commands.auth :as auth]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.nitrate :as cnit]
   [app.rpc.commands.profile :as profile]
   [app.rpc.commands.teams :as teams]
   [app.rpc.commands.teams-invitations :as ti]
   [app.rpc.doc :as doc]
   [app.rpc.nitrate.emails-helper :as neh]
   [app.rpc.nitrate.organization-helper :as noh]
   [app.rpc.notifications :as notifications]
   [app.storage :as sto]
   [app.util.services :as sv]
   [app.util.ssrf :as ssrf]
   [cuerdas.core :as str]))


(def ^:private allowed-shared-key-ids
  "The Nitrate admin-console is the only caller of this API."
  #{:admin-console})

(defn- profile-to-map [profile]
  {:id            (:id profile)
   :name          (:fullname profile)
   :email         (:email profile)
   :created-at    (:created-at profile)
   :photo-url     (files/resolve-public-uri (get profile :photo-id))})

;; ---- API: authenticate

(sv/defmethod ::authenticate
  "Authenticate the current user"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map]
   ::sm/result schema:profile
   ::nitrate/sso false}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (let [profile            (profile/get-profile cfg profile-id)]
    (-> (profile-to-map profile)
        (assoc :theme (:theme profile))
        (assoc :lang (:lang profile)))))

;; ---- API: get-teams

(def ^:private sql:get-teams
  "SELECT t.*
     FROM team AS t
     JOIN team_profile_rel AS tpr ON t.id = tpr.team_id
    WHERE tpr.profile_id = ?
      AND tpr.is_owner IS TRUE
      AND t.is_default IS FALSE
      AND t.deleted_at IS NULL;")

(def ^:private sql:get-member-teams
  "SELECT t.id, t.name, t.is_default
     FROM team AS t
     JOIN team_profile_rel AS tpr ON t.id = tpr.team_id
    WHERE tpr.profile_id = ?
      AND t.deleted_at IS NULL;")

;; ---- API: get-penpot-version

(def ^:private schema:get-penpot-version-result
  [:map
   [:version
    [:map
     [:full [:maybe ::sm/text]]
     [:branch [:maybe ::sm/text]]
     [:base [:maybe ::sm/text]]
     [:main [:maybe ::sm/text]]
     [:major [:maybe ::sm/text]]
     [:minor [:maybe ::sm/text]]
     [:patch [:maybe ::sm/text]]
     [:modifier [:maybe ::sm/text]]
     [:commit [:maybe ::sm/text]]
     [:commit-hash [:maybe ::sm/text]]]]])

(sv/defmethod ::get-penpot-version
  "Get the current Penpot version"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map]
   ::sm/result schema:get-penpot-version-result
   ::rpc/auth false}
  [_cfg _params]
  {:version cf/version})

(def ^:private schema:get-teams-result
  [:vector schema:team])

(def ^:private schema:get-member-teams-result
  [:vector
   [:map
    [:id ::sm/uuid]
    [:name ::sm/text]
    [:is-default ::sm/boolean]]])

(sv/defmethod ::get-teams
  "List teams for which current user is owner"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map]
   ::sm/result schema:get-teams-result
   ::nitrate/sso false}
  [cfg {:keys [::rpc/profile-id]}]
  (let [current-user-id (-> (profile/get-profile cfg profile-id) :id)]
    (->> (db/exec! cfg [sql:get-teams current-user-id])
         (map #(select-keys % [:id :name])))))

(sv/defmethod ::get-member-teams
  "List all active teams where the current user is a member"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map]
   ::sm/result schema:get-member-teams-result
   ::nitrate/sso false}
  [cfg {:keys [::rpc/profile-id]}]
  (let [current-user-id (-> (profile/get-profile cfg profile-id) :id)]
    (db/exec! cfg [sql:get-member-teams current-user-id])))

;; ---- API: update-profile-theme

(def ^:private schema:update-profile-theme
  [:map {:title "update-profile-theme"}
   [:theme [:enum "light" "dark" "system"]]])

(sv/defmethod ::update-profile-theme
  "Update the current user's theme"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:update-profile-theme
   ::db/transaction true
   ::nitrate/sso false}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id theme]}]
  (profile/get-profile conn profile-id ::db/for-update true)
  (db/update! conn :profile
              {:theme theme}
              {:id profile-id}
              {::db/return-keys false})
  nil)

;; ---- API: update-profile-props

(def ^:private schema:update-profile-props
  [:map {:title "update-profile-props"}
   [:props profile/schema:props-writeable]])

(sv/defmethod ::update-profile-props
  "Merge writable properties into the current user's profile"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:update-profile-props
   ::db/transaction true
   ::nitrate/sso false}
  [cfg {:keys [::rpc/profile-id props]}]
  (profile/update-profile-props cfg profile-id props))

;; ---- API: upload-organization-logo

(def ^:private schema:upload-organization-logo
  [:map
   [:content media.v/schema:upload]
   [:organization-id ::sm/uuid]
   [:previous-id {:optional true} ::sm/uuid]])

(def ^:private schema:upload-organization-logo-result
  [:map [:id ::sm/uuid]])

(sv/defmethod ::upload-organization-logo
  "Store an organization logo in penpot storage and return its ID.
  Accepts an optional previous-id to mark the old logo for garbage
  collection when replacing an existing one."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:upload-organization-logo
   ::rpc/multipart-only-params [:content]
   ::sm/result schema:upload-organization-logo-result
   ::nitrate/sso false}
  [{:keys [::sto/storage]} {:keys [content organization-id previous-id]}]
  (media.v/check-upload-path content)
  (media.v/check-media-type content cm/image-types)
  (media.v/check-media-size content)
  (when previous-id
    (sto/touch-object! storage previous-id))
  (let [{:keys [path mtype]} (svg/sanitize-svg-upload content)
        hash (sto/calculate-hash path)
        data (-> (sto/content path)
                 (sto/wrap-with-hash hash))
        obj  (sto/put-object! storage {::sto/content      data
                                       ::sto/deduplicate? true
                                       :bucket            "organization"
                                       :content-type      mtype
                                       :organization-id   organization-id})]
    {:id (:id obj)}))

;; ---- API: notify-team-change

(def ^:private schema:notify-team-change
  [:or
   cto/schema:team-with-organization
   [:map
    [:id ::sm/uuid]
    [:organization
     [:map
      [:name ::sm/text]]]]])

(sv/defmethod ::notify-team-change
  "Notify to Penpot a team change from nitrate"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:notify-team-change
   ::rpc/auth false}
  [cfg team]
  (let [team         (select-keys team [:id :is-your-penpot :organization])
        notification (when-not (get-in team [:organization :id])
                       "dashboard.team-no-longer-belong-organization")]
    (notifications/notify-team-change cfg team notification))
  nil)

;; ---- API: notify-user-added-to-organization

(def ^:private schema:notify-user-added-to-organization
  [:map
   [:profile-id ::sm/uuid]
   [:organization-id ::sm/uuid]
   [:role ::sm/text]])

(sv/defmethod ::notify-user-added-to-organization
  "Notify to Penpot that an user has joined an organization from nitrate"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:notify-user-added-to-organization
   ::rpc/auth false}
  [cfg {:keys [profile-id organization-id]}]
  (db/tx-run! cfg teams/create-default-organization-team profile-id organization-id uuid/zero))


;; ---- API: get-managed-profiles

(def ^:private sql:get-managed-profiles
  "SELECT DISTINCT p.id, p.fullname as name, p.email
     FROM profile p
     JOIN team_profile_rel tpr_member
       ON tpr_member.profile_id = p.id
    WHERE p.id <> ?
      AND EXISTS (
        SELECT 1
          FROM team_profile_rel tpr_owner
          JOIN team t
            ON t.id = tpr_owner.team_id
         WHERE tpr_owner.profile_id = ?
           AND tpr_owner.team_id = tpr_member.team_id
           AND tpr_owner.is_owner IS TRUE
           AND t.is_default IS FALSE
           AND t.deleted_at IS NULL);")

(def schema:managed-profile-result
  [:vector schema:basic-profile])

(sv/defmethod ::get-managed-profiles
  "List profiles that belong to teams for which current user is owner"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map]
   ::sm/result schema:managed-profile-result
   ::nitrate/sso false}
  [cfg {:keys [::rpc/profile-id]}]
  (let [current-user-id (-> (profile/get-profile cfg profile-id) :id)]
    (db/exec! cfg [sql:get-managed-profiles current-user-id current-user-id])))

;; ---- API: get-teams-summary

(def ^:private sql:get-teams-summary
  "SELECT t.id, t.name, t.is_default
     FROM team AS t
    WHERE t.id = ANY(?)
      AND t.deleted_at IS NULL;")

(def ^:private sql:get-files-count
  "SELECT COUNT(f.*) AS count
     FROM file AS f
     JOIN project AS p ON f.project_id = p.id
     JOIN team AS t ON t.id = p.team_id
    WHERE p.team_id = ANY(?)
      AND t.deleted_at IS NULL
      AND p.deleted_at IS NULL
      AND f.deleted_at IS NULL;")

(def ^:private schema:get-teams-summary-params
  [:map
   [:ids [:or ::sm/uuid [:vector ::sm/uuid]]]])

(def ^:private schema:get-teams-summary-result
  [:map
   [:teams [:vector [:map
                     [:id ::sm/uuid]
                     [:name ::sm/text]
                     [:is-default ::sm/boolean]]]]
   [:num-files ::sm/int]])

(sv/defmethod ::get-teams-summary
  "Get summary information for a list of teams"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:get-teams-summary-params
   ::sm/result schema:get-teams-summary-result
   ::nitrate/sso false}
  [cfg {:keys [ids]}]
  (let [;; Handle one or multiple params
        ids (cond
              (uuid? ids)
              [ids]

              (and (vector? ids) (every? uuid? ids))
              ids

              :else
              [])]
    (db/run! cfg (fn [{:keys [::db/conn]}]
                   (let [ids-array     (db/create-array conn "uuid" ids)
                         teams         (db/exec! conn [sql:get-teams-summary ids-array])
                         files-count   (-> (db/exec-one! conn [sql:get-files-count ids-array]) :count)]
                     {:teams teams
                      :num-files files-count})))))


;; ---- API: delete-teams-keeping-your-penpot-projects

(def ^:private sql:prefix-teams-name-and-unset-default
  "UPDATE team
      SET name = ? || name,
          is_default = FALSE
    WHERE id = ANY(?)
RETURNING id, name;")

(def ^:private sql:get-teams-files-counts
  "SELECT p.team_id, COUNT(f.*) AS total
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
     JOIN team AS t ON (t.id = p.team_id)
    WHERE t.id = ANY(?)
      AND t.deleted_at IS NULL
      AND p.deleted_at IS NULL
      AND f.deleted_at IS NULL
 GROUP BY p.team_id;")

(def ^:private sql:soft-delete-teams
  "WITH previous AS MATERIALIZED (
     SELECT id, deleted_at FROM team WHERE id = ANY(?) ORDER BY id FOR UPDATE
   )
   UPDATE team AS t
      SET deleted_at = LEAST(t.deleted_at, ?)
     FROM previous AS p
    WHERE t.id = p.id
RETURNING t.id, t.deleted_at, p.deleted_at AS previous_deleted_at;")


;; ---- API: notify-organization-deletion

(def ^:private schema:notify-organization-deletion
  [:map
   [:organization-id ::sm/uuid]])


(defn- soft-delete-teams!
  "Soft-delete the provided teams without extending existing deadlines."
  [{:keys [::db/conn]} team-ids]
  (when (seq team-ids)
    (let [delay      (cf/get-deletion-delay)
          deleted-at (ct/in-future delay)]
      (db/exec! conn [sql:soft-delete-teams
                      (db/create-array conn "uuid" team-ids)
                      deleted-at])))
  nil)

(defn manage-deleted-organization-teams
  "For a deleted organization, preserve organization teams unchanged and only prefix or
  delete member Personal Projects teams depending on whether they still contain files."
  [cfg {:keys [organization-id organization-name teams event]}]
  (let [all-team-ids (->> teams
                          (map :id)
                          (filter uuid?)
                          distinct
                          (into []))
        your-penpot-team-ids (->> teams
                                  (filter :is-your-penpot)
                                  (map :id)
                                  (filter uuid?)
                                  distinct
                                  (into []))]
    (when (seq all-team-ids)
      (let [organization-prefix (str "[" (d/sanitize-string organization-name) "] ")]
        (db/tx-run!
         cfg
         (fn [{:keys [::db/conn] :as cfg}]
           (let [teams-with-files (if (seq your-penpot-team-ids)
                                    (->> (db/exec! conn [sql:get-teams-files-counts
                                                         (db/create-array conn "uuid" your-penpot-team-ids)])
                                         (filter (fn [{:keys [total]}] (pos? total)))
                                         (map :team-id)
                                         (into #{}))
                                    #{})
                 teams-to-prefix  (->> your-penpot-team-ids (filter teams-with-files) (into []))
                 teams-to-delete  (->> your-penpot-team-ids (remove teams-with-files) (into []))]

             ;; Organization teams move to the fallback organization unchanged. Only imported
             ;; Personal Projects teams keep the organization prefix when they still have files.
             (when (seq teams-to-prefix)
               (let [updated-teams (db/exec! conn [sql:prefix-teams-name-and-unset-default
                                                   organization-prefix
                                                   (db/create-array conn "uuid" teams-to-prefix)])]
                 (when cf/audit-persist?
                   (doseq [team updated-teams]
                     (audit/submit
                      cfg
                      (-> event
                          (assoc :name "update-team"
                                 :type "action")
                          (assoc :props (d/without-nils
                                         {:id (:id team)
                                          :team-id (:id team)
                                          :name (:name team)
                                          :is-default false}))))))
                 ;; Without the organization nobody is a Viewer in it.
                 (teams/restore-read-only-owners cfg teams-to-prefix)))

             ;; Empty imported Personal Projects teams disappear entirely.
             (soft-delete-teams! cfg teams-to-delete)

             (notifications/notify-organization-deletion cfg organization-id organization-name all-team-ids teams-to-delete)
             nil)))))))


(sv/defmethod ::notify-organization-deletion
  "For a deleted organization, preserve organization teams and only prefix or delete
   imported Personal Projects before notifying connected users."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:notify-organization-deletion
   ::rpc/auth false}
  [cfg {:keys [organization-id] :as params}]
  (let [organization-summary (nitrate/call cfg :get-organization-summary {:organization-id organization-id})
        teams       (:teams organization-summary)]
    (manage-deleted-organization-teams cfg {:organization-name (:name organization-summary)
                                            :organization-id (:id organization-summary)
                                            :teams teams
                                            :event (audit/event-from-rpc-params params)})
    nil))

;; ---- API: notify-user-organizations-deletion

(def ^:private schema:notify-user-organizations-deletion
  [:map
   [:profile-id ::sm/uuid]])

(sv/defmethod ::notify-user-organizations-deletion
  "For a given user, find all owned organizations and apply the deleted-organization
   transfer rules to their imported Personal Projects teams."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:notify-user-organizations-deletion
   ::nitrate/sso false}
  [cfg {:keys [profile-id] :as params}]
  (let [owned-organizations (nitrate/call cfg :get-owned-organizations {:profile-id profile-id})]
    (doseq [organization owned-organizations]
      (let [organization-name (:name organization)
            teams             (:teams organization)]
        (manage-deleted-organization-teams cfg {:organization-name organization-name
                                                :organization-id (:id organization)
                                                :teams teams
                                                :event (audit/event-from-rpc-params params)}))))
  nil)




;; ---- API: get-profile-by-email

(def ^:private sql:get-profile-by-email
  "SELECT DISTINCT id, fullname, email, photo_id
     FROM profile
    WHERE email = ?
      AND deleted_at IS NULL;")

(sv/defmethod ::get-profile-by-email
  "Get profile by email"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map [:email ::sm/email]]
   ::sm/result schema:profile
   ::nitrate/sso false}
  [cfg {:keys [email]}]
  (let [profile (db/exec-one! cfg [sql:get-profile-by-email email])]
    (when-not profile
      (ex/raise :type :not-found
                :code :profile-not-found
                :hint "profile does not exist"
                :email email))
    (profile-to-map profile)))


;; ---- API: get-profile-by-id

(def ^:private sql:get-profile-by-id
  "SELECT DISTINCT id, fullname, email, photo_id
     FROM profile
    WHERE id = ?
      AND deleted_at IS NULL;")

(sv/defmethod ::get-profile-by-id
  "Get profile by email"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map [:id ::sm/uuid]]
   ::sm/result schema:profile
   ::nitrate/sso false}
  [cfg {:keys [id]}]
  (let [profile (db/exec-one! cfg [sql:get-profile-by-id id])]
    (when-not profile
      (ex/raise :type :not-found
                :code :profile-not-found
                :hint "profile does not exist"
                :id id))
    (profile-to-map profile)))


;; ---- API: get-profiles-by-ids

(def ^:private sql:get-profiles-by-ids
  "SELECT DISTINCT id, fullname, email, photo_id
     FROM profile
    WHERE id = ANY(?)
      AND deleted_at IS NULL;")

(def ^:private schema:get-profiles-by-ids-params
  [:map [:ids [:vector ::sm/uuid]]])

(sv/defmethod ::get-profiles-by-ids
  "Get multiple profiles by id. Unknown ids are simply absent from the result."
  {::doc/added "2.20"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:get-profiles-by-ids-params
   ::sm/result [:vector schema:profile]
   ::nitrate/sso false}
  [cfg {:keys [ids]}]
  (if (empty? ids)
    []
    (db/run! cfg (fn [{:keys [::db/conn]}]
                   (let [ids-array (db/create-array conn "uuid" ids)]
                     (->> (db/exec! conn [sql:get-profiles-by-ids ids-array])
                          (mapv profile-to-map)))))))


;; ---- API: get-organization-member-team-counts

(def ^:private sql:get-organization-member-team-counts
  "SELECT tpr.profile_id, COUNT(DISTINCT t.id) AS team_count
     FROM team_profile_rel AS tpr
     JOIN team AS t ON t.id = tpr.team_id
    WHERE t.id = ANY(?)
      AND t.deleted_at IS NULL
      AND t.is_default IS FALSE
    GROUP BY tpr.profile_id;")

(def ^:private schema:get-organization-member-team-counts-params
  [:map [:team-ids [:or ::sm/uuid [:vector ::sm/uuid]]]])

(def ^:private schema:get-organization-member-team-counts-result
  [:vector [:map
            [:profile-id ::sm/uuid]
            [:team-count ::sm/int]]])

(sv/defmethod ::get-organization-member-team-counts
  "Get the number of non-default teams each profile belongs to within a set of teams."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:get-organization-member-team-counts-params
   ::sm/result schema:get-organization-member-team-counts-result
   ::rpc/auth false}
  [cfg {:keys [team-ids]}]
  (let [team-ids (cond
                   (uuid? team-ids)
                   [team-ids]

                   (and (vector? team-ids) (every? uuid? team-ids))
                   team-ids

                   :else
                   [])]
    (if (empty? team-ids)
      []
      (db/run! cfg (fn [{:keys [::db/conn]}]
                     (let [ids-array (db/create-array conn "uuid" team-ids)]
                       (db/exec! conn [sql:get-organization-member-team-counts ids-array])))))))


;; ---- API: get-organization-team-roles

(def ^:private sql:get-organization-team-roles
  "SELECT t.id AS team_id, t.name AS team_name, tpr.profile_id,
          CASE WHEN tpr.is_owner THEN 'owner' ELSE 'admin' END AS role
     FROM team_profile_rel AS tpr
     JOIN team AS t ON t.id = tpr.team_id
     JOIN profile AS p ON p.id = tpr.profile_id
    WHERE t.id = ANY(?)
      AND t.deleted_at IS NULL
      AND t.is_default IS FALSE
      AND p.deleted_at IS NULL
      AND (tpr.is_owner OR tpr.is_admin);")

(def ^:private schema:get-organization-team-roles-params
  [:map [:team-ids [:vector ::sm/uuid]]])

(def ^:private schema:get-organization-team-roles-result
  [:vector [:map
            [:team-id ::sm/uuid]
            [:team-name ::sm/text]
            [:profile-id ::sm/uuid]
            [:role [:enum :owner :admin]]]])

(sv/defmethod ::get-organization-team-roles
  "Get the owner and admin profiles of each non-default team within a set of teams."
  {::doc/added "2.20"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:get-organization-team-roles-params
   ::sm/result schema:get-organization-team-roles-result
   ::rpc/auth false}
  [cfg {:keys [team-ids]}]
  (if (empty? team-ids)
    []
    (db/run! cfg (fn [{:keys [::db/conn]}]
                   (let [ids-array (db/create-array conn "uuid" team-ids)]
                     (->> (db/exec! conn [sql:get-organization-team-roles ids-array])
                          (mapv (fn [{:keys [role] :as row}]
                                  (assoc row :role (keyword role))))))))))


;; ---- API: get-organization-member-teams

(def ^:private sql:get-organization-member-teams
  "SELECT t.id, t.name, t.photo_id,
          CASE WHEN tpr.is_owner THEN 'owner'
               WHEN tpr.is_admin THEN 'admin'
               WHEN tpr.can_edit THEN 'editor'
               ELSE 'viewer'
           END AS role
     FROM team_profile_rel AS tpr
     JOIN team AS t ON t.id = tpr.team_id
    WHERE tpr.profile_id = ?
      AND t.id = ANY(?)
      AND t.deleted_at IS NULL
      AND t.is_default IS FALSE;")

(def ^:private schema:get-organization-member-teams-params
  [:map
   [:profile-id ::sm/uuid]
   [:team-ids [:or ::sm/uuid [:vector ::sm/uuid]]]])

(def ^:private schema:get-organization-member-teams-result
  [:vector [:map
            [:id ::sm/uuid]
            [:name ::sm/text]
            [:photo-url {:optional true} ::sm/uri]
            [:role ctt/schema:role]]])

(sv/defmethod ::get-organization-member-teams
  "Get the non-default teams a profile belongs to within a set of teams,
  with the profile's role in each one."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:get-organization-member-teams-params
   ::sm/result schema:get-organization-member-teams-result
   ::nitrate/sso false}
  [cfg {:keys [profile-id team-ids]}]
  (let [team-ids (if (uuid? team-ids) [team-ids] team-ids)]
    (if (empty? team-ids)
      []
      (db/run! cfg (fn [{:keys [::db/conn]}]
                     (let [ids-array (db/create-array conn "uuid" team-ids)]
                       (->> (db/exec! conn [sql:get-organization-member-teams profile-id ids-array])
                            (mapv (fn [{:keys [photo-id role] :as row}]
                                    (cond-> (-> row
                                                (dissoc :photo-id)
                                                (assoc :role (keyword role)))
                                      photo-id (assoc :photo-url (files/resolve-public-uri photo-id))))))))))))


;; API: invite-to-organization

(defn- get-owned-organization-summary
  "The summary of the organization, when `profile-id` owns it."
  [cfg profile-id organization-id]
  (let [summary (nitrate/call cfg :get-organization-summary {:organization-id organization-id})]
    (when-not (= profile-id (:owner-id summary))
      (ex/raise :type :not-found
                :code :object-not-found
                :hint "not found"))
    summary))

(defn- get-invitation-organization
  [{:keys [id name logo-id avatar-bg-url sso-active]}]
  {:id            id
   :name          name
   :initials      (if logo-id "" (d/get-initials name))
   :logo          (when logo-id (u/uri (files/resolve-public-uri logo-id)))
   :avatar-bg-url (when-not logo-id avatar-bg-url)
   :sso-active    (true? sso-active)})

(def ^:private schema:organization-role
  [:enum :editor :viewer])

(sv/defmethod ::invite-to-organization
  "Invite to organization with an org role, Editor by default."
  {::doc/added "2.18"
   ::doc/changes [["3.0" "Accepts the optional org `:role` of the invitation"]]
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map
                [:email ::sm/email]
                [:organization cto/schema:organization-with-avatar]
                ;; Optional so an older Nitrate keeps inviting Editors.
                [:role {:optional true} schema:organization-role]]
   ::nitrate/sso false}
  [cfg {profile-id ::rpc/profile-id
        :keys [organization]
        :as params}]
  (let [summary (get-owned-organization-summary cfg profile-id (:id organization))]
    (db/tx-run! cfg ti/create-organization-invitation
                (assoc params
                       :organization (get-invitation-organization summary)
                       :team-ids (noh/get-organization-team-ids summary))))
  nil)


;; API: get-organization-invitations

(def ^:private schema:get-organization-invitations-params
  [:map
   [:organization-id ::sm/uuid]])

(def ^:private schema:get-organization-invitations-result
  [:vector
   [:map
    [:id ::sm/uuid]
    [:organization-id {:optional true} [:maybe ::sm/uuid]]
    [:email ::sm/email]
    [:sent-at ::sm/inst]
    [:name {:optional true} [:maybe ::sm/text]]
    [:profile-id {:optional true} [:maybe ::sm/uuid]]
    [:photo-url {:optional true} ::sm/uri]
    [:org-role schema:organization-role]]])

(sv/defmethod ::get-organization-invitations
  "Get valid invitations for an organization, returning at most one
  invitation per email, with the org role the person would join with."
  {::doc/added "2.18"
   ::doc/changes [["3.0" "Each invitation carries its `:org-role`"]]
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:get-organization-invitations-params
   ::sm/result schema:get-organization-invitations-result
   ::nitrate/sso false}
  [cfg {:keys [organization-id]}]
  (let [team-ids (noh/get-organization-team-ids cfg organization-id)]
    (db/run! cfg (fn [{:keys [::db/conn]}]
                   (->> (noh/get-organization-invitations conn organization-id team-ids)
                        (mapv (fn [{:keys [photo-id] :as invitation}]
                                (cond-> (dissoc invitation :photo-id)
                                  photo-id
                                  (assoc :photo-url (files/resolve-public-uri photo-id))))))))))


;; API: update-organization-invitation-role

(def ^:private sql:update-organization-invitation-role
  "UPDATE team_invitation
      SET role = ?
    WHERE org_id = ?
      AND team_id IS NULL
      AND email_to = lower(?)
      AND valid_until >= now()
RETURNING id")

(def ^:private sql:update-team-invitations-organization-role
  "UPDATE team_invitation
      SET org_role = ?
    WHERE team_id = ANY(?)
      AND email_to = lower(?)
      AND valid_until >= now()")

(def ^:private schema:update-organization-invitation-role-params
  [:map
   [:organization-id ::sm/uuid]
   [:email ::sm/email]
   [:role schema:organization-role]])

(def ^:private schema:update-organization-invitation-role-result
  [:map
   [:previous-role schema:organization-role]])

(sv/defmethod ::update-organization-invitation-role
  "Changes the org role a pending invitation to the organization, or to
  one of its teams, lets the person join with. Sends no email. Pending
  editor or admin team invitations of a person who becomes a Viewer
  become viewer invitations. Answers the previous org role."
  {::doc/added "3.0"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:update-organization-invitation-role-params
   ::sm/result schema:update-organization-invitation-role-result
   ::audit/skip true
   ::nitrate/sso false}
  [cfg {profile-id ::rpc/profile-id
        :keys [organization-id email role]
        :as params}]
  (let [summary  (get-owned-organization-summary cfg profile-id organization-id)
        team-ids (noh/get-organization-team-ids summary)]
    (db/tx-run!
     cfg
     (fn [{:keys [::db/conn] :as cfg}]
       (let [previous-role (noh/get-pending-organization-role conn organization-id team-ids email)]
         (when-not previous-role
           (ex/raise :type :not-found
                     :code :object-not-found
                     :hint "no pending invitation for this email"))

         (when (not= previous-role role)
           (when-not (db/exec-one! conn [sql:update-organization-invitation-role
                                         (name role) organization-id email])
             (db/exec-one! conn [sql:update-team-invitations-organization-role
                                 (name role) (db/create-array conn "uuid" team-ids) email]))

           (when (= :viewer role)
             (teams/limit-invitations-to-viewer cfg {::rpc/profile-id profile-id
                                                     :organization-id organization-id
                                                     :email email
                                                     :team-ids team-ids}))

           (audit/submit cfg (-> (audit/event-from-rpc-params params)
                                 (assoc :name "update-organization-invitation-role"
                                        :props {:organization-id organization-id
                                                :email (profile/clean-email email)
                                                :previous-value previous-role
                                                :new-value role}))))

         {:previous-role previous-role})))))


;; API: delete-organization-invitations

(def ^:private sql:delete-organization-invitations
  "DELETE FROM team_invitation AS ti
    WHERE ti.email_to = ?
      AND (ti.org_id = ? OR ti.team_id = ANY(?));")

(def ^:private schema:delete-organization-invitations-params
  [:map
   [:organization-id ::sm/uuid]
   [:email ::sm/email]])

(sv/defmethod ::delete-organization-invitations
  "Delete all invitations for one email in an organization scope (organization + organization teams)."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:delete-organization-invitations-params
   ::nitrate/sso false}
  [cfg {:keys [organization-id email]}]
  (let [clean-email (profile/clean-email email)
        team-ids    (noh/get-organization-team-ids cfg organization-id)]
    (db/run! cfg (fn [{:keys [::db/conn]}]
                   (let [ids-array (db/create-array conn "uuid" team-ids)]
                     (db/exec! conn [sql:delete-organization-invitations clean-email organization-id ids-array]))))
    nil))


;; API: delete-all-organization-invitations

(def ^:private sql:delete-all-organization-invitations
  "DELETE FROM team_invitation AS ti
    WHERE ti.org_id = ?
       OR ti.team_id = ANY(?);")

(def ^:private schema:delete-all-organization-invitations-params
  [:map
   [:organization-id ::sm/uuid]])

(sv/defmethod ::delete-all-organization-invitations
  "Delete every pending invitation associated with an organization (organization-level + team-level).
   Called from Nitrate when an organization is about to be deleted, so users that click
   their invitation token hit the existing invalid-token landing page."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:delete-all-organization-invitations-params
   ::rpc/auth false}
  [cfg {:keys [organization-id]}]
  (let [team-ids (noh/get-organization-team-ids cfg organization-id)]
    (db/run! cfg (fn [{:keys [::db/conn]}]
                   (let [ids-array (db/create-array conn "uuid" team-ids)]
                     (db/exec! conn [sql:delete-all-organization-invitations organization-id ids-array]))))
    nil))


;; API: remove-from-organization

(def ^:private sql:get-reassign-candidates
  "Skip marked members before ranking. The transfer locks the chosen profile."
  "SELECT tpr.profile_id
     FROM team_profile_rel AS tpr
     JOIN profile AS p ON p.id = tpr.profile_id
    WHERE tpr.team_id = ?
      AND p.deleted_at IS NULL
      AND tpr.profile_id <> ?
      AND tpr.is_owner IS NOT TRUE
    ORDER BY CASE
               WHEN tpr.is_admin IS TRUE THEN 1
               WHEN tpr.can_edit IS TRUE THEN 2
               ELSE 3
             END,
             tpr.created_at,
             tpr.profile_id")

(defn add-reassign-to
  "Picks who takes over the team: an admin first, then an editor, then
  anybody else, but never a Viewer of the organization, who cannot own
  its teams. With only Viewers left, the organization owner takes it
  over, as when the owner of a team becomes a Viewer."
  [cfg profile-id organization-owner-id team-to-transfer]
  (let [team-id     (:id team-to-transfer)
        viewer-ids  (nitrate/get-team-organization-viewer-ids-strict cfg team-id)
        reassign-to (->> (db/exec! cfg [sql:get-reassign-candidates team-id profile-id])
                         (map :profile-id)
                         (remove viewer-ids)
                         (first))]
    (assoc team-to-transfer :reassign-to (or reassign-to organization-owner-id))))

(sv/defmethod ::remove-from-organization
  "Remove an user from an organization"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map
                [:profile-id ::sm/uuid]
                [:organization-id ::sm/uuid]
                [:organization-name ::sm/text]
                [:default-team-id ::sm/uuid]]
   ::db/transaction true
   ::nitrate/sso false}
  [cfg {actor-profile-id ::rpc/profile-id
        :keys [profile-id organization-id organization-name default-team-id]
        :as params}]
  (let [actor-profile-id (when-not (= actor-profile-id uuid/zero)
                           actor-profile-id)
        {:keys [valid-teams-to-delete-ids
                valid-teams-to-transfer
                valid-teams-to-exit
                organization-owner-id]} (cnit/get-valid-teams cfg organization-id profile-id default-team-id)
        add-reassign-to (partial add-reassign-to cfg profile-id organization-owner-id)

        teams-to-transfer    (mapv add-reassign-to valid-teams-to-transfer)
        valid-teams-to-leave (into valid-teams-to-exit teams-to-transfer)]

    ;; `leave-team` only hands a team to one of its members: the
    ;; organization owner joins the teams it takes over and is not in.
    (doseq [{:keys [id reassign-to]} teams-to-transfer
            :when (= reassign-to organization-owner-id)]
      (teams/assign-team-owner cfg id organization-owner-id {:actor-id actor-profile-id
                                                             :rpc-params params
                                                             :prev-owner-id profile-id}))

    (cnit/leave-organization cfg (assoc params
                                        :id organization-id
                                        :name organization-name
                                        :teams-to-delete valid-teams-to-delete-ids
                                        :teams-to-leave valid-teams-to-leave
                                        :skip-validation true
                                        :user-who-delete-member actor-profile-id
                                        :deleted-by-role (when actor-profile-id
                                                           "organization-owner")))
    (notifications/notify-user-organization-change cfg profile-id organization-id organization-name "dashboard.user-no-longer-belong-organization")
    nil))

;; API: get-remove-from-organization-summary

(def ^:private schema:get-remove-from-organization-summary-result
  [:map
   [:teams-to-delete ::sm/int]
   [:teams-to-transfer ::sm/int]
   [:teams-to-exit ::sm/int]
   [:teams-to-detach ::sm/int]])

(sv/defmethod ::get-remove-from-organization-summary
  "Get a summary of the teams that would be deleted, transferred, or exited
   if the user were removed from the organization"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map
                [:profile-id ::sm/uuid]
                [:organization-id ::sm/uuid]
                [:default-team-id ::sm/uuid]]
   ::sm/result schema:get-remove-from-organization-summary-result
   ::db/transaction true
   ::nitrate/sso false}
  [cfg {:keys [profile-id organization-id default-team-id]}]
  (let [{:keys [valid-teams-to-delete-ids
                valid-teams-to-transfer
                valid-teams-to-exit
                valid-default-team]} (cnit/get-valid-teams cfg organization-id profile-id default-team-id)]
    (when-not valid-default-team
      (ex/raise :type :validation
                :code :not-valid-teams))
    (cnit/get-leave-organization-summary cfg
                                         default-team-id
                                         valid-teams-to-delete-ids
                                         (count valid-teams-to-transfer)
                                         (count valid-teams-to-exit))))

;; API: set-organization-member-viewer

(def ^:private schema:set-organization-member-viewer-params
  [:map
   [:profile-id ::sm/uuid]
   [:organization-owner-id ::sm/uuid]
   ;; Optional so an older Nitrate keeps working; its events then reach
   ;; the organization the team is in when they are archived.
   [:organization-id {:optional true} ::sm/uuid]
   [:team-ids [:vector ::sm/uuid]]
   ;; The member's Personal Projects team in the organization. Optional so
   ;; an older Nitrate keeps working; then that team stays as it was.
   [:default-team-id {:optional true} ::sm/uuid]])

(def ^:private schema:set-organization-member-viewer-result
  [:map
   [:transferred-teams
    [:vector [:map
              [:id ::sm/uuid]
              [:name ::sm/text]
              [:photo-url {:optional true} ::sm/uri]]]]])

(def ^:private sql:get-member-team-flags-for-update
  "SELECT tpr.is_owner, tpr.is_admin, tpr.can_edit
     FROM team_profile_rel AS tpr
     JOIN team AS t ON t.id = tpr.team_id
    WHERE tpr.team_id = ?
      AND tpr.profile_id = ?
      AND t.deleted_at IS NULL
      FOR UPDATE OF tpr")

(defn- update-default-team-flags
  "Sets the membership flags of `profile-id` in its Personal Projects team
  `team-id` to `flags` when `change?` holds for the current ones, and
  tells the member's sessions the permissions they get once the change
  commits. Does nothing when the profile is not a member of the team."
  [{:keys [::db/conn ::mbus/msgbus] :as cfg} profile-id team-id change? flags]
  (let [current (db/exec-one! conn [sql:get-member-team-flags-for-update team-id profile-id])]
    (when (and (some? current) (change? current))
      (db/update! conn :team-profile-rel
                  flags
                  {:team-id team-id :profile-id profile-id})
      (teams/submit-membership-change-event
       cfg
       (merge flags {:team-id team-id :profile-id profile-id})
       {:actor-id profile-id})
      (db/after-commit
       (fn []
         (mbus/pub! msgbus
                    :topic profile-id
                    :message {:type :team-permissions-change
                              :topic profile-id
                              :team-id team-id
                              :permissions (ctt/derive-role-flags [flags])})))
      (notifications/notify-permissions-changed cfg profile-id))))

(defn- full-owner-row?
  [{:keys [is-owner] :as flags}]
  (and (true? is-owner)
       (not (ctt/read-only-owner? flags))))

(sv/defmethod ::set-organization-member-viewer
  "Limits a member of an organization to viewer in every team of the
  organization: their team roles drop to viewer, the teams they own pass
  to the organization owner and their pending editor or admin team
  invitations become viewer invitations. Answers the teams whose
  ownership moved.

  The member keeps owning their Personal Projects team
  (`default-team-id`), as a read-only owner: viewer rules, but they can
  still delete its projects and files."
  {::doc/added "2.20"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:set-organization-member-viewer-params
   ::sm/result schema:set-organization-member-viewer-result
   ::db/transaction true
   ::nitrate/sso false}
  [cfg {:keys [profile-id team-ids default-team-id] :as params}]
  (let [;; The Personal Projects team is never handed to the
        ;; organization owner, even if it comes in `team-ids`.
        team-ids    (cond->> team-ids
                      (some? default-team-id) (filterv #(not= default-team-id %)))
        owned-teams (teams/limit-member-to-viewer cfg (assoc params :team-ids team-ids))]
    (when (some? default-team-id)
      (update-default-team-flags cfg profile-id default-team-id
                                 full-owner-row?
                                 ctt/read-only-owner-flags))
    {:transferred-teams
     (mapv (fn [{:keys [id name photo-id]}]
             (cond-> {:id id :name name}
               photo-id (assoc :photo-url (files/resolve-public-uri photo-id))))
           owned-teams)}))

;; API: set-organization-member-editor

(def ^:private schema:set-organization-member-editor-params
  [:map
   [:profile-id ::sm/uuid]
   [:organization-id ::sm/uuid]
   [:default-team-id ::sm/uuid]])

(sv/defmethod ::set-organization-member-editor
  "Gives a member who stops being a Viewer of an organization full
  ownership of their Personal Projects team (`default-team-id`) back.
  Their roles in the other teams of the organization stay as they are.
  Does nothing when the member is not a read-only owner of that team."
  {::doc/added "3.0"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:set-organization-member-editor-params
   ::db/transaction true
   ::nitrate/sso false}
  [cfg {:keys [profile-id default-team-id]}]
  (update-default-team-flags cfg profile-id default-team-id
                             ctt/read-only-owner?
                             (get ctt/permissions-for-role :owner))
  nil)

;; API: send-renewal-email

(def ^:private schema:send-renewal-email-params
  [:map
   [:profile-id ::sm/uuid]
   [:user-email ::sm/email]
   [:user-name [:maybe :string]]
   [:renewal-date :string]
   [:estimated-amount :double]
   [:organizations [:vector cto/schema:organization-with-avatar]]])

(sv/defmethod ::send-renewal-email
  "Send an Enterprise subscription renewal notice email to a user."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:send-renewal-email-params
   ::rpc/auth false}
  [cfg {:keys [profile-id user-email user-name renewal-date estimated-amount organizations]}]
  (let [amount-str (format "$%.2f" estimated-amount)
        ;; `nil` means the caller has no name override (e.g. no distinct
        ;; billing email was set) and wants the account owner's real name.
        ;; An explicit "" means the caller deliberately wants no name shown
        ;; (e.g. a billing email was set but no company name was provided);
        ;; a blank string is trimmed and treated the same as "".
        user-name  (if (nil? user-name)
                     (:fullname (profile/get-profile cfg profile-id))
                     (str/trim user-name))]
    (db/tx-run! cfg (fn [tx-cfg]
                      (eml/send-template tx-cfg {::eml/reuse-conn true
                                                 ::eml/template "renewal-notice"
                                                 :public-uri   (cf/get :public-uri)
                                                 :to           user-email
                                                 :user-name    user-name
                                                 :renewal-date renewal-date
                                                 :estimated-amount amount-str
                                                 :organizations organizations}))))
  nil)

;; API: exists-organization-team-invitations-for-non-members /
;;      delete-organization-team-invitations-for-non-members

(def ^:private sql:get-profile-emails-by-ids
  "SELECT email
     FROM profile
    WHERE id = ANY(?)
      AND deleted_at IS NULL")

(def ^:private sql:exists-non-member-organization-team-invitations
  "SELECT EXISTS (
            SELECT 1
              FROM team_invitation
             WHERE team_id = ANY(?)
               AND email_to <> ALL(?)
         ) AS non_member")

(def ^:private sql:count-non-member-organization-team-invitations
  "SELECT team_id, COUNT(*) AS count
     FROM team_invitation
    WHERE team_id = ANY(?)
      AND email_to <> ALL(?)
      AND valid_until > now()
    GROUP BY team_id")

(def ^:private sql:delete-non-member-organization-team-invitations
  "DELETE FROM team_invitation
    WHERE team_id = ANY(?)
      AND email_to <> ALL(?)
   RETURNING email_to")

(def ^:private schema:organization-team-invitations-for-non-members-params
  [:map
   [:team-ids [:vector ::sm/uuid]]
   [:member-ids [:vector ::sm/uuid]]])

(def ^:private schema:exists-organization-team-invitations-for-non-members-result
  [:map [:exists ::sm/boolean]])

(defn- organization-team-invitations-for-non-members-arrays
  "Member emails and PG arrays used by exists/delete organization team invitation endpoints."
  [conn {:keys [team-ids member-ids]}]
  (let [member-ids-array (db/create-array conn "uuid" member-ids)
        member-emails    (->> (db/exec! conn [sql:get-profile-emails-by-ids member-ids-array])
                              (map :email)
                              (into #{}))]
    {:emails-array (db/create-array conn "text" (vec member-emails))
     :teams-array  (db/create-array conn "uuid" team-ids)}))

(defn- non-member-organization-team-invitations-exist?
  [conn params]
  (let [{:keys [emails-array teams-array]}
        (organization-team-invitations-for-non-members-arrays conn params)]
    (-> (db/exec-one! conn [sql:exists-non-member-organization-team-invitations
                            teams-array
                            emails-array])
        :non-member)))

(sv/defmethod ::exists-organization-team-invitations-for-non-members
  "Return if there are any team invitations for emails that are not organization members."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:organization-team-invitations-for-non-members-params
   ::sm/result schema:exists-organization-team-invitations-for-non-members-result
   ::nitrate/sso false}
  [cfg params]
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 {:exists (boolean (non-member-organization-team-invitations-exist? conn params))})))

(def ^:private schema:count-organization-team-invitations-for-non-members-result
  [:vector
   [:map
    [:team-id ::sm/uuid]
    [:count ::sm/int]]])

(sv/defmethod ::count-organization-team-invitations-for-non-members
  "Count, per team, the pending (not expired) team invitations for
  emails that are not organization members. Teams without any are left
  out."
  {::doc/added "3.0"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:organization-team-invitations-for-non-members-params
   ::sm/result schema:count-organization-team-invitations-for-non-members-result
   ::nitrate/sso false}
  [cfg params]
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 (let [{:keys [emails-array teams-array]}
                       (organization-team-invitations-for-non-members-arrays conn params)]
                   (db/exec! conn [sql:count-non-member-organization-team-invitations
                                   teams-array
                                   emails-array])))))

(sv/defmethod ::delete-organization-team-invitations-for-non-members
  "Delete team invitations for emails that are not organization members."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:organization-team-invitations-for-non-members-params
   ::db/transaction true
   ::nitrate/sso false}
  [cfg params]
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 (let [{:keys [emails-array teams-array]}
                       (organization-team-invitations-for-non-members-arrays conn params)]
                   (db/exec! conn [sql:delete-non-member-organization-team-invitations
                                   teams-array
                                   emails-array])
                   nil))))

;; ---- API: push-audit-events

(def ^:private schema:nitrate-audit-event
  [:map {:title "NitrateAuditEvent"}
   [:name [:and [:string {:max 250}]
           [:re #"[\d\w-]{1,50}"]]]
   [:type {:optional true} ::sm/text]
   [:profile-id ::sm/uuid]
   [:props {:optional true} [:map-of :keyword :any]]
   [:context {:optional true} [:map-of :keyword :any]]])

(def ^:private schema:push-audit-events-params
  [:map {:title "PushAuditEventsParams"}
   [:events [:vector schema:nitrate-audit-event]]])

(sv/defmethod ::push-audit-events
  "Push audit events from nitrate (strictly for nitrate backend
  events)"

  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::audit/skip true
   ::sm/params schema:push-audit-events-params
   ::rpc/auth false}
  [cfg {:keys [::rpc/request-at events] :as params}]
  (let [request  (-> params meta ::http/request)
        context' (-> (audit/prepare-context-from-request request)
                     (assoc :request-id (::rpc/request-id params)))

        ip-addr  (::rpc/ip-addr params)]

    (run! (fn [{:keys [type name profile-id props context] :as event}]
            (let [context (-> (merge context (d/without-nils context'))
                              (d/without-nils))]
              (audit/submit cfg {:type (d/nilv type "action")
                                 :name name
                                 :profile-id profile-id
                                 :props (or props {})
                                 :context context
                                 :tracked-at request-at
                                 :ip-addr ip-addr})))
          events)

    nil))


;; ---- API: get-teams-detail

(def ^:private sql:get-teams-detail
  "SELECT
     t.id,
     t.name,
     t.photo_id,
     t.created_at,
       (SELECT MAX(activity.modified_at)
          FROM (
            SELECT p2.modified_at
              FROM project AS p2
             WHERE p2.team_id = t.id
               AND p2.deleted_at IS NULL
               AND p2.is_default IS FALSE
            UNION ALL
            SELECT f.modified_at
              FROM file AS f
              JOIN project AS p ON p.id = f.project_id
             WHERE p.team_id = t.id
               AND p.deleted_at IS NULL
               AND f.deleted_at IS NULL
            UNION ALL
            SELECT tpr2.created_at
              FROM team_profile_rel AS tpr2
             WHERE tpr2.team_id = t.id
               AND tpr2.is_owner IS NOT TRUE
            UNION ALL
            SELECT ti.updated_at
              FROM team_invitation AS ti
             WHERE ti.team_id = t.id
          ) AS activity) AS last_activity_at,
     owner_tpr.profile_id AS owner_profile_id,
     owner_p.fullname AS owner_name,
     owner_p.photo_id AS owner_photo_id,
     (SELECT COUNT(*)
        FROM project AS p3
       WHERE p3.team_id = t.id
         AND p3.deleted_at IS NULL
         AND p3.is_default IS FALSE) AS num_projects,
     (SELECT COUNT(*)
        FROM file AS f
        JOIN project AS p4 ON p4.id = f.project_id
       WHERE p4.team_id = t.id
         AND f.deleted_at IS NULL
         AND p4.deleted_at IS NULL) AS num_files,
     (SELECT COUNT(*)
        FROM team_profile_rel AS tpr
       WHERE tpr.team_id = t.id) AS num_members
   FROM team AS t
   LEFT JOIN team_profile_rel AS owner_tpr
     ON owner_tpr.team_id = t.id AND owner_tpr.is_owner IS TRUE
   LEFT JOIN profile AS owner_p
     ON owner_p.id = owner_tpr.profile_id
   WHERE t.id = ANY(?)
     AND t.deleted_at IS NULL
     AND t.is_default IS FALSE
   ORDER BY last_activity_at DESC NULLS LAST")

(def ^:private schema:get-teams-detail-params
  [:map
   [:organization-id ::sm/uuid]])

(def ^:private schema:team-detail
  [:map
   [:id ::sm/uuid]
   [:name ::sm/text]
   [:photo-url {:optional true} ::sm/uri]
   [:created-at ::sm/inst]
   [:last-activity-at {:optional true} [:maybe ::sm/inst]]
   [:owner-profile-id {:optional true} [:maybe ::sm/uuid]]
   [:owner-name {:optional true} [:maybe ::sm/text]]
   [:owner-photo-url {:optional true} ::sm/uri]
   [:num-projects ::sm/int]
   [:num-files ::sm/int]
   [:num-members ::sm/int]])

(def ^:private schema:get-teams-detail-result
  [:vector schema:team-detail])

(defn- get-teams-detail-rows
  "Detail rows of the given non-empty team ids, with their photo ids
  resolved to public URLs."
  [conn team-ids]
  (let [ids-array (db/create-array conn "uuid" team-ids)]
    (->> (db/exec! conn [sql:get-teams-detail ids-array])
         (mapv (fn [{:keys [photo-id owner-photo-id] :as row}]
                 (cond-> (dissoc row :photo-id :owner-photo-id)
                   photo-id       (assoc :photo-url       (files/resolve-public-uri photo-id))
                   owner-photo-id (assoc :owner-photo-url (files/resolve-public-uri owner-photo-id))))))))

(sv/defmethod ::get-teams-detail
  "Get detailed information for all non-deleted teams in an organization,
   including owner info and project/file/member counts."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:get-teams-detail-params
   ::sm/result schema:get-teams-detail-result
   ::nitrate/sso false}
  [cfg {:keys [organization-id]}]
  (let [organization-summary (nitrate/call cfg :get-organization-summary {:organization-id organization-id})
        team-ids    (into [] (comp d/xf:map-id (filter uuid?)) (:teams organization-summary))]
    (if (empty? team-ids)
      []
      (db/run! cfg
               (fn [{:keys [::db/conn]}]
                 (get-teams-detail-rows conn team-ids))))))

;; ---- API: get-owned-teams-detail

(def ^:private sql:get-teams-members
  "SELECT team_id, profile_id
     FROM team_profile_rel
    WHERE team_id = ANY(?)")

(def ^:private schema:get-owned-teams-detail-result
  [:vector
   (conj schema:team-detail [:member-ids [:vector ::sm/uuid]])])

(defn- get-teams-member-ids
  "Map of team id to the ids of its members, for the given non-empty
  team ids."
  [conn team-ids]
  (let [ids-array (db/create-array conn "uuid" team-ids)]
    (reduce (fn [result {:keys [team-id profile-id]}]
              (update result team-id (fnil conj []) profile-id))
            {}
            (db/exec! conn [sql:get-teams-members ids-array]))))

(sv/defmethod ::get-owned-teams-detail
  "List the non-default, non-deleted teams the current profile owns,
  with the same details as get-teams-detail plus the ids of their
  members. Nitrate uses it to offer the teams an organization owner can
  bring into an organization."
  {::doc/added "3.0"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map]
   ::sm/result schema:get-owned-teams-detail-result
   ::nitrate/sso false}
  [cfg {:keys [::rpc/profile-id]}]
  (let [current-user-id (-> (profile/get-profile cfg profile-id) :id)]
    (db/run! cfg
             (fn [{:keys [::db/conn]}]
               (let [team-ids (->> (db/exec! conn [sql:get-teams current-user-id])
                                   (mapv :id))]
                 (if (empty? team-ids)
                   []
                   (let [member-ids (get-teams-member-ids conn team-ids)]
                     (mapv (fn [{:keys [id] :as team}]
                             (assoc team :member-ids (get member-ids id [])))
                           (get-teams-detail-rows conn team-ids)))))))))

;; ---- API: check-organization-sso

(def ^:private schema:check-organization-sso-result
  [:map
   [:valid ::sm/boolean]])

(sv/defmethod ::check-organization-sso
  "Validate an organization SSO configuration by generating a login redirect URL.
  Nitrate calls this while configuring SSO to verify client credentials and OIDC
  discovery before saving the settings. The issuer URL is nitrate-supplied
  (customer-configured), so it is checked against the SSRF blocklist before
  any outbound request is attempted."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params cto/schema:nitrate-sso
   ::sm/result schema:check-organization-sso-result
   ::rpc/auth false}
  [cfg params]
  (let [issuer (oidc/organization-sso-discovery-uri params)]
    {:valid (boolean (and issuer
                          (ssrf/safe-url? issuer)
                          (oidc/is-organization-sso-config-valid? cfg params)))}))

;; ---- API: notify-organization-sso-change
(sv/defmethod ::notify-organization-sso-change
  "Nitrate notifies that an organization sso values have changed"
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map
                [:organization-id ::sm/uuid]
                [:updated-props ::sm/boolean]
                [:announce-activation ::sm/boolean]]
   ::rpc/auth false}
  [{:keys [::db/pool] :as cfg}
   {:keys [organization-id updated-props announce-activation] :as params}]
  (when updated-props
    (rpc/invalidate-organization-sso-cache-by-organization! organization-id)
    (session/clear-organization-sso-sessions! pool organization-id)
    (let [request (-> params meta ::http/request)
          context (-> (audit/prepare-context-from-request request)
                      (assoc :request-id (::rpc/request-id params)))]
      (audit/submit cfg {:type "action"
                         :name "organization-sso-token-revoked"
                         :profile-id uuid/zero
                         :ip-addr (::rpc/ip-addr params)
                         :props {:organization-id organization-id}
                         :context (d/without-nils context)})))
  (notifications/notify-organization-change-sso cfg organization-id)
  (when announce-activation
    (neh/send-organization-setup-sso-emails! cfg organization-id))
  nil)

;; ---- API: notify-organization-member-role-change

(def ^:private schema:notify-organization-member-role-change
  [:map
   [:organization-id ::sm/uuid]
   [:profile-id ::sm/uuid]
   [:role [:enum :editor :viewer]]])

(sv/defmethod ::notify-organization-member-role-change
  "Nitrate notifies that the organization owner changed a member between
  Editor and Viewer. Nitrate has already stored the new org role, so the
  dashboards that read the team again see it."
  {::doc/added "3.0"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:notify-organization-member-role-change
   ::rpc/auth false}
  [cfg {:keys [organization-id profile-id role]}]
  (notifications/notify-organization-member-role-change cfg organization-id profile-id role)
  nil)

;; ---- API: notify-organization-sso-exception-removed

(def ^:private schema:notify-organization-sso-exception-removed
  [:and
   [:map
    [:organization-id ::sm/uuid]
    [:profile-id {:optional true} [:maybe ::sm/uuid]]
    [:email {:optional true} [:maybe ::sm/email]]]
   [:fn {:error/message "one of :profile-id or :email is required"}
    (fn [{:keys [profile-id email]}]
      (or (some? profile-id) (some? email)))]])

(sv/defmethod ::notify-organization-sso-exception-removed
  "Nitrate notifies that a person left an organization's SSO exceptions list.
  A member's cached SSO authorization is dropped, so their next request in the
  organization's teams and files goes through SSO. While SSO is active, the
  person gets the email saying the organization uses SSO. A member is sent
  by `profile-id`, with `email` optional; a pending invitee, who has no
  session yet, by `email` alone."
  {::doc/added "3.0"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:notify-organization-sso-exception-removed
   ::rpc/auth false}
  [cfg {:keys [organization-id profile-id email]}]
  (when profile-id
    (rpc/invalidate-organization-sso-cache-for-profile organization-id profile-id))
  (when-let [email (or email
                       (when profile-id
                         (:email (db/get-by-id cfg :profile profile-id {:columns [:id :email :deleted-at]
                                                                        ::db/check-deleted false}))))]
    (neh/send-organization-setup-sso-email-to-person cfg organization-id email))
  nil)

;; ---- API: send-organization-setup-sso-emails-for-team

(def ^:private schema:send-organization-setup-sso-emails-for-team
  [:map
   [:organization-id ::sm/uuid]
   [:team-id ::sm/uuid]
   [:organization-member-ids [:vector ::sm/uuid]]])

(sv/defmethod ::send-organization-setup-sso-emails-for-team
  "Send the SSO email to the people a team brings into an organization:
  the team members missing from `organization-member-ids` (the members
  before the team joined) and the pending team invitees. Does nothing
  when the organization has no active SSO. Nitrate calls it after adding
  a team, as add-team-to-organization does when Penpot adds one."
  {::doc/added "3.0"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:send-organization-setup-sso-emails-for-team
   ::rpc/auth false}
  [cfg {:keys [organization-id team-id organization-member-ids]}]
  (neh/send-organization-setup-sso-emails-for-team!
   cfg organization-id team-id (set organization-member-ids))
  nil)

;; ---- API: bulk-create-profiles

(def ^:private schema:bulk-create-profiles-params
  [:map
   [:password [::sm/word-string {:max 500}]]
   [:emails [:vector ::sm/email]]])

(def ^:private schema:bulk-create-profiles-result
  [:map
   [:created [:vector ::sm/email]]
   [:skipped [:vector ::sm/email]]])

(defn- create-active-profile!
  "Create a single already-active profile (email pre-verified, onboarding
   skipped) plus its default team. Returns nil; existence checks happen in the
   caller so duplicates are skipped instead of aborting the whole batch."
  [cfg email password]
  (let [fullname (-> (str/split email "@") first)]
    (auth/create-profile-rels cfg
                              (auth/create-profile cfg {:email email
                                                        :fullname fullname
                                                        :password password
                                                        :is-active true
                                                        :props {:onboarding-viewed true}})
                              {:actor-id uuid/zero})
    nil))

(sv/defmethod ::bulk-create-profiles
  "Create multiple already-active profiles that share a single password. The
   created users skip email verification and onboarding. Emails that already
   belong to an existing profile are skipped. Intended for the Nitrate admin
   bulk-creation screen; access is gated by the shared key and, in Nitrate, an
   email allow-list. Requires the `admin-console-bulk-create-profiles` flag, disabled
   by default so it is only available on test environments."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params schema:bulk-create-profiles-params
   ::sm/result schema:bulk-create-profiles-result
   ::rpc/auth false}
  [cfg {:keys [password emails]}]

  (when-not (contains? cf/flags :admin-console-bulk-create-profiles)
    (ex/raise :type :restriction
              :code :bulk-create-profiles-not-allowed
              :hint "Bulk profile creation is disabled by config."))

  (let [derived (aauth/derive-password password)]
    (db/tx-run!
     cfg
     (fn [{:keys [::db/conn] :as cfg}]
       (reduce
        (fn [acc email]
          (let [email (eml/clean email)]
            (if (profile/get-profile-by-email conn email)
              (update acc :skipped conj email)
              (do
                (create-active-profile! cfg email derived)
                (update acc :created conj email)))))
        {:created [] :skipped []}
        emails)))))

;; ---- API: get-air-gapped

(def ^:private schema:get-air-gapped-result
  [:map
   [:air-gapped ::sm/boolean]])

(sv/defmethod ::get-air-gapped
  "Returns whether this Penpot instance runs in air-gapped mode."
  {::doc/added "2.18"
   ::rpc/allowed-shared-keys allowed-shared-key-ids
   ::sm/params [:map]
   ::sm/result schema:get-air-gapped-result
   ::rpc/auth false}
  [_cfg _params]
  {:air-gapped (contains? cf/flags :air-gapped-conf)})
