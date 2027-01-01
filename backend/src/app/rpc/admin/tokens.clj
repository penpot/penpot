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
   [app.db :as db]
   [app.loggers.audit :as-alias audit]
   [app.rpc :as-alias rpc]
   [app.rpc.admin.perms :as-alias perms]
   [app.rpc.commands.access-token :as access-token]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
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

(sv/defmethod ::create-admin-token
  {::doc/added "2.20"
   ::perms/session-only true
   ::db/transaction true
   ::sm/params schema:create-admin-token-params
   ::sm/result schema:admin-token-created}
  [cfg {actor-id ::rpc/profile-id :keys [profile-id name expiration perms]}]
  (let [owner-id  (or profile-id actor-id)
        token     (access-token/create-admin-access-token cfg owner-id name expiration perms
                                                          (::perms/grantable cfg))]
    (-> token
        (rph/with-meta {::audit/replace-props {:access-token-id (:id token)
                                               :owner-id owner-id
                                               :perms (:perms token)}})
        (rph/with-header "cache-control" "no-store"))))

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
