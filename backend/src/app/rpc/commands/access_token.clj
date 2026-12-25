;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.access-token
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http.access-token :as actoken]
   [app.main :as-alias main]
   [app.rpc :as-alias rpc]
   [app.rpc.admin.perms :as admin.perms]
   [app.rpc.commands.profile :as profile]
   [app.rpc.doc :as-alias doc]
   [app.rpc.quotes :as quotes]
   [app.setup :as-alias setup]
   [app.tokens :as tokens]
   [app.util.services :as sv]))

(defn- decode-row
  [row]
  (dissoc row :perms))

(def ^:private sql:clean-old-mcp-tokens
  "DELETE FROM access_token
    WHERE profile_id = ?
      AND id != ?
      AND type = 'mcp'")

(def ^:private sql:get-valid-mcp-token
  "SELECT * FROM access_token
    WHERE profile_id = ?
      AND type = 'mcp'
      AND (expires_at IS NULL OR expires_at > now())
    ORDER BY created_at DESC
    LIMIT 1")

(defn create-access-token
  "Create an access token in the caller's transaction. Permissions default
  to empty; only trusted callers may pass an explicit permission list."
  ([cfg profile-id name expiration type]
   (create-access-token cfg profile-id name expiration type []))
  ([{:keys [::db/conn] :as cfg} profile-id name expiration type perms]
   ;; Serialize regeneration with OAuth provisioning for the same profile.
   (when (= type "mcp")
     (db/get-by-id conn :profile profile-id {::db/for-update true}))
   (let [token-id   (uuid/next)
         expires-at (some-> expiration (ct/in-future))
         created-at (ct/now)
         token-iss  (actoken/issuer-for-type type)
         token      (tokens/generate cfg {:iss token-iss
                                          :uid profile-id
                                          :iat created-at
                                          :tid token-id})

         token      (db/insert! conn :access-token
                                {:id token-id
                                 :name name
                                 :token token
                                 :type type
                                 :profile-id profile-id
                                 :created-at created-at
                                 :updated-at created-at
                                 :expires-at expires-at
                                 :perms (db/create-array conn "text" perms)})]

     ;; If the created token is of mcp type, we should proceed to
     ;; delete all other mcp tokens on the table for the current
     ;; profile.
     (when (= type "mcp")
       (db/exec! conn [sql:clean-old-mcp-tokens profile-id (:id token)]))

     (decode-row token))))

(defn ensure-mcp-access!
  "Enable MCP and return the profile's unexpired token, creating it if absent.
  Must run in a transaction. Lock the profile even when no token exists, so
  concurrent approvals and settings regeneration use the same lock. Enabling
  MCP must not regenerate a token already held by a connected client; an
  expired token is replaced because no client can use it, and so is a token
  issued before MCP tokens had their own issuer, or one this instance cannot
  decrypt, because the backend rejects both."
  [{:keys [::db/conn] :as cfg} profile-id]
  (let [profile (profile/get-profile conn profile-id ::db/for-update true)
        token   (db/exec-one! conn [sql:get-valid-mcp-token profile-id])
        ;; A token this instance cannot decrypt is as unusable as an expired one
        token   (when (= actoken/mcp-token-issuer
                         (ex/ignoring (:iss (tokens/decode cfg (:token token)))))
                  token)]
    (when-not (:mcp-enabled (:props profile))
      (profile/update-profile-props cfg profile-id {:mcp-enabled true}))
    (if token
      (decode-row token)
      (create-access-token cfg profile-id "MCP" nil "mcp"))))

(defn get-token-permissions
  "Return the grantable permission set for a token type from the running RPC registry."
  [system type]
  (if (= type "admin")
    (admin.perms/grantable-perms (map first (vals (::rpc/admin-methods system))))
    (into #{}
          (comp (map first)
                (filter (fn [mdata]
                          (= (::rpc/token-type mdata)
                             (when (= type "mcp") "mcp"))))
                (mapcat ::rpc/perms))
          (vals (::rpc/methods system)))))

(defn- check-permissions
  [grantable requested]
  (when-not (every? grantable requested)
    (ex/raise :type :validation
              :code :unknown-permission
              :hint "unknown permission for this token type")))

(defn create-admin-access-token
  "Issue an admin token in the caller's transaction using the registered permissions."
  [cfg owner-id name expiration requested grantable]
  (when-not (contains? cf/flags :access-tokens)
    (ex/raise :type :restriction
              :code :access-tokens-disabled
              :hint "access tokens are disabled"))
  (let [requested (set requested)]
    (when (empty? requested)
      (ex/raise :type :validation
                :code :missing-perms
                :hint "admin tokens require at least one permission"))
    (when (contains? requested "superuser")
      (ex/raise :type :validation
                :code :superuser-not-grantable
                :hint "the superuser scope cannot be granted on a token"))
    (check-permissions grantable requested)
    (let [owner (db/get* cfg :profile {:id owner-id}
                         {::db/for-share true
                          :columns [:id :is-active :is-blocked :deleted-at]})]
      (cond
        (nil? owner)
        (ex/raise :type :not-found
                  :code :profile-not-found
                  :hint "owner profile not found")

        (:is-blocked owner)
        (ex/raise :type :authorization
                  :code :profile-blocked
                  :hint "token owner profile is marked as blocked")

        (not (:is-active owner))
        (ex/raise :type :authorization
                  :code :profile-inactive
                  :hint "token owner profile is not active")))
    (quotes/check! cfg {::quotes/id ::quotes/access-tokens-per-profile
                        ::quotes/profile-id owner-id})
    (let [perms (vec (sort requested))]
      (-> (create-access-token cfg owner-id name expiration "admin" perms)
          (d/without-nils)
          (assoc :perms perms)))))

(defn repl:create-access-token
  "Issue a personal or admin token from the running system."
  ([system profile-id name expiration]
   (repl:create-access-token system profile-id name expiration {}))
  ([system profile-id name expiration {:keys [type perms]}]
   (when-not (contains? #{nil "personal" "admin"} type)
     (ex/raise :type :validation
               :code :unsupported-token-type
               :hint "the REPL can issue personal and admin tokens"))
   (let [grantable (get-token-permissions system type)]
     (if (= type "admin")
       (db/tx-run! system create-admin-access-token profile-id name expiration perms grantable)
       (do
         (check-permissions grantable perms)
         (db/tx-run! system create-access-token profile-id name expiration nil (into [] (distinct) perms)))))))

(def ^:private sql:grant-access-token-perm
  "UPDATE access_token
      SET perms = (
            SELECT ARRAY(
              SELECT DISTINCT unnest(perms || ARRAY[?]::text[])
            )
          ),
          updated_at = now()
    WHERE id = ?
RETURNING id, perms")

(defn repl:grant-access-token-perm
  "Append a registered permission to a token of the matching type.

  Example: (repl:grant-access-token-perm cfg token-id \"error-reports:read\")"
  [system token-id perm]
  (db/tx-run! system
              (fn [{:keys [::db/conn]}]
                (if-let [token (db/get* conn :access-token {:id token-id}
                                        {::db/for-update true :columns [:type]})]
                  (do
                    (check-permissions (get-token-permissions system (:type token)) [perm])
                    (-> (db/exec-one! conn [sql:grant-access-token-perm perm token-id])
                        (update :perms db/decode-pgarray #{})))
                  (ex/raise :type :not-found
                            :code :access-token-not-found
                            :hint "access token not found")))))

(def ^:private schema:create-access-token
  [:map {:title "create-access-token"}
   [:name [:string {:max 250 :min 1}]]
   [:expiration {:optional true} ::ct/duration]
   [:type {:optional true} :string]])

(sv/defmethod ::create-access-token
  {::doc/added "1.18"
   ::sm/params schema:create-access-token}
  [cfg {:keys [::rpc/profile-id name expiration type]}]

  (when (= type "admin")
    (ex/raise :type :validation
              :code :reserved-token-type
              :hint "admin tokens must be issued through the admin API"))

  (quotes/check! cfg {::quotes/id ::quotes/access-tokens-per-profile
                      ::quotes/profile-id profile-id})

  (db/tx-run! cfg create-access-token profile-id name expiration type))

(def ^:private schema:delete-access-token
  [:map {:title "delete-access-token"}
   [:id ::sm/uuid]])

(sv/defmethod ::delete-access-token
  {::doc/added "1.18"
   ::sm/params schema:delete-access-token}
  [{:keys [::db/pool]} {:keys [::rpc/profile-id id]}]
  (db/delete! pool :access-token ["id = ? AND profile_id = ? AND type IS DISTINCT FROM 'admin'"
                                  id profile-id])
  nil)

(def ^:private schema:get-access-tokens
  [:map {:title "get-access-tokens"}])

(sv/defmethod ::get-access-tokens
  {::doc/added "1.18"
   ::sm/params schema:get-access-tokens}
  [{:keys [::db/pool]} {:keys [::rpc/profile-id]}]
  (->> (db/query pool :access-token
                 ["profile_id = ? AND type IS DISTINCT FROM 'admin'" profile-id]
                 {:order-by [[:expires-at :asc] [:created-at :asc]]
                  :columns [:id :name :perms :type :created-at :updated-at :expires-at :token]})
       (map decode-row)
       (map (fn [{:keys [type] :as row}]
              (if (not= type "mcp")
                (dissoc row :token)
                row)))
       (vec)))

(def ^:private schema:get-current-mcp-token
  [:map {:title "get-current-mcp-token"}])

(sv/defmethod ::get-current-mcp-token
  {::doc/added "2.15"
   ::doc/deprecated true
   ::sm/params schema:get-current-mcp-token}
  [{:keys [::db/pool]} {:keys [::rpc/profile-id ::rpc/request-at]}]
  (->> (db/query pool :access-token
                 {:profile-id profile-id
                  :type "mcp"}
                 {:order-by [[:expires-at :asc] [:created-at :asc]]
                  :columns [:token :expires-at]})
       (remove #(and (some? (:expires-at %))
                     (ct/is-after? request-at (:expires-at %))))
       (map decode-row)
       (first)))
