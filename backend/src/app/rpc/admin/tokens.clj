;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.admin.tokens
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.schema :as-alias sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.loggers.audit :as-alias audit]
   [app.rpc :as-alias rpc]
   [app.rpc.admin.perms :as-alias perms]
   [app.rpc.commands.access-token :as access-token]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.rpc.quotes :as quotes]
   [app.util.services :as sv]))

(def ^:private schema:create-admin-token-params
  [:map {:title "create-admin-token-params" :closed true}
   [:name [:string {:min 1 :max 250}]]
   [:profile-id {:optional true} ::sm/uuid]
   [:expiration {:optional true} ::ct/duration]
   [:perms [:vector {:min 1} [:string {:min 1 :max 200}]]]])

(def ^:private schema:admin-token
  [:map
   [:id ::sm/uuid]
   [:profile-id ::sm/uuid]
   [:name ::sm/text]
   [:perms [:vector ::sm/text]]
   [:type [:= "admin"]]
   [:created-at ct/schema:inst]
   [:updated-at ct/schema:inst]
   [:expires-at {:optional true} ct/schema:inst]])

(def ^:private schema:admin-token-created
  [:merge schema:admin-token
   [:map [:token ::sm/text]]])

(defn- check-owner
  [cfg id]
  (let [owner (db/get* cfg :profile {:id id}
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
                :hint "token owner profile is not active"))))

(sv/defmethod ::create-admin-token
  {::doc/added "2.20"
   ::perms/session-only true
   ::db/transaction true
   ::sm/params schema:create-admin-token-params
   ::sm/result schema:admin-token-created}
  [cfg {actor-id ::rpc/profile-id :keys [profile-id name expiration perms]}]
  (when-not (contains? cf/flags :access-tokens)
    (ex/raise :type :restriction
              :code :access-tokens-disabled
              :hint "access tokens are disabled"))
  (let [owner-id  (or profile-id actor-id)
        grantable (::perms/grantable cfg)
        requested (set perms)]
    (when (contains? requested "superuser")
      (ex/raise :type :validation
                :code :superuser-not-grantable
                :hint "the superuser scope cannot be granted on a token"))
    (when-not (every? grantable requested)
      (ex/raise :type :validation
                :code :unknown-permission
                :hint "unknown admin permission"))
    (check-owner cfg owner-id)
    (quotes/check! cfg {::quotes/id ::quotes/access-tokens-per-profile
                        ::quotes/profile-id owner-id})
    (let [perms (vec (sort requested))
          token (access-token/create-access-token cfg owner-id name expiration "admin" perms)]
      (-> (assoc (d/without-nils token) :perms perms)
          (rph/with-meta {::audit/replace-props {:access-token-id (:id token)
                                                 :owner-id owner-id
                                                 :perms perms}})
          (rph/with-header "cache-control" "no-store")))))

(sv/defmethod ::get-admin-permissions
  {::doc/added "2.20"
   ::perms/session-only true
   ::sm/params [:map {:title "get-admin-permissions-params" :closed true}]
   ::sm/result [:vector ::sm/text]}
  [cfg _]
  (-> (vec (sort (::perms/grantable cfg)))
      (rph/with-meta {::audit/replace-props {}})))

(def ^:private schema:get-admin-tokens-params
  [:map {:title "get-admin-tokens-params" :closed true}
   [:profile-id {:optional true} ::sm/uuid]])

(sv/defmethod ::get-admin-tokens
  {::doc/added "2.20"
   ::perms/session-only true
   ::sm/params schema:get-admin-tokens-params
   ::sm/result [:vector schema:admin-token]}
  [cfg {:keys [profile-id]}]
  (let [where (cond-> {:type "admin"}
                (some? profile-id) (assoc :profile-id profile-id))]
    (-> (into []
              (map (fn [row]
                     (-> row
                         (update :perms #(vec (sort (db/decode-pgarray % #{}))))
                         (d/without-nils))))
              (db/query cfg :access-token where
                        {:columns [:id :profile-id :name :type :perms :created-at :updated-at :expires-at]
                         :order-by [[:created-at :desc] [:id :desc]]}))
        (rph/with-meta {::audit/replace-props (cond-> {}
                                                (some? profile-id) (assoc :owner-id profile-id))}))))

(def ^:private schema:revoke-admin-token-params
  [:map {:title "revoke-admin-token-params" :closed true}
   [:id ::sm/uuid]])

(sv/defmethod ::revoke-admin-token
  {::doc/added "2.20"
   ::perms/session-only true
   ::sm/params schema:revoke-admin-token-params}
  [cfg {:keys [id]}]
  (when (zero? (db/get-update-count (db/delete! cfg :access-token {:id id :type "admin"})))
    (ex/raise :type :not-found
              :code :admin-token-not-found
              :hint "admin token not found"))
  (rph/wrap nil {::audit/replace-props {:access-token-id id}}))
