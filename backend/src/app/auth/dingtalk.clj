;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.auth.dingtalk
  (:require
   [app.auth.oidc.providers :as-alias providers]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.types.profile :as ctp]
   [app.common.uri :as u]
   [app.config :as cf]
   [app.db :as db]
   [app.http.client :as http]
   [app.rpc.commands.profile :as profile]
   [app.util.cache :as cache]
   [app.util.json :as json]
   [buddy.core.codecs :as bc]
   [buddy.core.hash :as bh]
   [cuerdas.core :as str]
   [integrant.core :as ig]))

(defn placeholder-email
  "Hash the UTF-8 JSON pair so both case and the boundary between IDs are preserved."
  [{:keys [dingtalk/client-id dingtalk/open-id]}]
  (when (or (str/blank? client-id) (str/blank? open-id))
    (ex/raise :type :validation :code :invalid-token :hint "missing DingTalk identity"))
  (let [digest (-> [client-id open-id] json/encode bh/sha256 bc/bytes->hex)]
    (str digest "@" ctp/dingtalk-email-domain)))

(defmethod ig/init-key ::providers/dingtalk
  [_ _]
  (when (contains? cf/flags :login-with-dingtalk)
    (let [client-id     (cf/get :dingtalk-client-id)
          client-secret (cf/get :dingtalk-client-secret)]
      (if (or (str/blank? client-id) (str/blank? client-secret))
        (do (l/warn :hint "missing credentials for DingTalk login") nil)
        {:id            "dingtalk"
         :type          "dingtalk"
         :client-id     client-id
         :client-secret client-secret
         ;; DingTalk application tokens are valid for two hours.
         :token-cache   (cache/create :expire "1h")
         :auth-uri      "https://login.dingtalk.com/oauth2/auth"
         :auth-params   {:prompt "consent"}
         :scopes        #{"openid"}}))))

(def ^:private sql:profile-by-identity
  "SELECT p.* FROM profile AS p
   WHERE p.auth_backend = 'dingtalk'
     AND (p.deleted_at IS NULL OR p.deleted_at > now())
     AND p.props->>'~:dingtalk/client-id' = ?
     AND p.props->>'~:dingtalk/open-id' = ?")

(defn get-profile
  [cfg props]
  (some-> (db/exec-one! cfg [sql:profile-by-identity
                             (:dingtalk/client-id props)
                             (:dingtalk/open-id props)])
          (profile/decode-row)))

(defn email-taken-by-other?
  "A provider email can veto a binding, but can never identify the account."
  [cfg profile-id email]
  (when-let [owner (and (some? email) (profile/get-profile-by-email cfg email))]
    (not= (:id owner) profile-id)))

(defn resolve-email
  "Prefer the provider address once it is free. A shared mailbox must never
  merge two accounts, so a taken address leaves the account on its internal
  placeholder instead of failing the login."
  [cfg profile provider-email props]
  (let [placeholder (placeholder-email props)
        current     (:email profile)]
    (cond
      ;; An address the account already owns wins over the provider one.
      (and (some? current) (not (ctp/dingtalk-placeholder-email? current)))
      current

      (or (str/blank? provider-email)
          (email-taken-by-other? cfg (:id profile) provider-email))
      (or current placeholder)

      :else
      (profile/clean-email provider-email))))

(defn rebind-email
  "Upgrade an internal placeholder to the provider address on login. The
  address is only adopted while no other account holds it."
  [cfg profile info]
  (let [address (resolve-email cfg profile (:dingtalk-email info) (:props profile))]
    (if (= address (:email profile))
      profile
      (do
        (db/update! cfg :profile
                    {:email address}
                    {:id (:id profile)}
                    {::db/return-keys false})
        (assoc profile :email address)))))

(defn- response-fields
  [data]
  (when (map? data)
    (cond-> (select-keys data [:errcode :request_id :requestId :expireIn :expiresIn
                               :email :orgEmail :org_email :openId :unionId :accessToken])
      (map? (:result data))
      (assoc :result (select-keys (:result data) [:userid :email :org_email :orgEmail])))))

(defn- request-user-data
  [cfg {:keys [method uri] :as request}]
  ;; Directory request URLs carry the application token in their query string.
  (let [endpoint (first (str/split uri #"\?" 2))]
    (l/inf :hint "DingTalk API request" :method method :url endpoint)
    (let [{:keys [status body]} (http/req cfg request)
          data (try
                 (json/decode body)
                 (catch Exception cause
                   (l/wrn :hint "DingTalk response is not JSON" :url endpoint :http-status status)
                   (when (= 200 status) (throw cause))))]
      (l/inf :hint "DingTalk API response" :url endpoint :http-status status
             :response (cond-> (response-fields data)
                         (and (not= 200 status) (:code data)) (assoc :code (:code data))))
      {:status status :data data})))

(defn- fetch-access-token
  [cfg provider code]
  (let [request {:method  :post
                 :uri     "https://api.dingtalk.com/v1.0/oauth2/userAccessToken"
                 :headers {"content-type" "application/json"}
                 :body    (json/encode-str {:clientId     (:client-id provider)
                                            :clientSecret (:client-secret provider)
                                            :code         code
                                            :grantType    "authorization_code"})}
        {:keys [status data]} (request-user-data cfg request)
        token   (when (= status 200) (:accessToken data))]
    (when (str/blank? token)
      (ex/raise :type :internal :code :unable-to-fetch-access-token
                :hint "unable to fetch DingTalk access token" :http-status status))
    token))

(defn- post-directory-request
  [cfg endpoint params & [token]]
  (let [uri     (if token (str endpoint "?" (u/map->query-string {:access_token token})) endpoint)
        request {:method  :post
                 :uri     uri
                 :timeout 6000
                 :headers {"content-type" "application/json"}
                 :body    (json/encode-str params)}
        {:keys [status data]} (request-user-data cfg request)
        errcode (:errcode data)]
    (if (and (= 200 status) data (or (nil? errcode) (= "0" (str errcode))))
      data
      (do
        (l/wrn :hint "unable to query DingTalk directory" :endpoint endpoint :http-status status :code errcode)
        nil))))

(defn- fetch-app-token
  [cfg client-secret client-id]
  (:accessToken (post-directory-request cfg "https://api.dingtalk.com/v1.0/oauth2/accessToken"
                                        {:appKey client-id :appSecret client-secret})))

(defn- fetch-org-email
  [cfg {:keys [client-id client-secret token-cache]} union-id]
  (try
    (when-let [token (cache/get token-cache client-id (partial fetch-app-token cfg client-secret))]
      (let [lookup (post-directory-request cfg "https://oapi.dingtalk.com/topapi/user/getbyunionid"
                                           {:unionid union-id} token)]
        (when-let [user-id (get-in lookup [:result :userid])]
          (let [details (post-directory-request cfg "https://oapi.dingtalk.com/topapi/v2/user/get"
                                                {:userid user-id} token)
                result  (:result details)]
            ;; Some tenants answer with `org_email`, others with `email`.
            (or (:org_email result) (:email result))))))
    (catch InterruptedException cause
      (.interrupt (Thread/currentThread))
      (throw cause))
    (catch Exception _
      ;; Transport errors can include the application token in the request URI.
      (l/wrn :hint "unable to retrieve DingTalk organization email")
      nil)))

(defn- get-user-info
  [cfg provider code]
  (let [token   (fetch-access-token cfg provider code)
        request {:method  :get
                 :uri     "https://api.dingtalk.com/v1.0/contact/users/me"
                 :timeout 6000
                 :headers {"x-acs-dingtalk-access-token" token}}
        {:keys [status data]} (request-user-data cfg request)]
    (when-not (= status 200)
      (ex/raise :type :internal :code :unable-to-retrieve-user-info
                :hint "unable to retrieve DingTalk user info" :http-status status))
    (let [{:keys [email nick openId orgEmail unionId]} data
          props   {:dingtalk/client-id (:client-id provider) :dingtalk/open-id openId}
          org     (if (and (str/blank? orgEmail) (not (str/blank? unionId)))
                    (fetch-org-email cfg provider unionId)
                    orgEmail)
          address (if (str/blank? org) email org)]
      (l/inf :hint "DingTalk login email" :open-id openId :email address
             :source (cond
                       (not (str/blank? orgEmail)) :orgEmail
                       (not (str/blank? org))      :directory-org-email
                       (not (str/blank? email))    :email
                       :else                       :placeholder))
      (cond-> {:backend        "dingtalk"
               :fullname       (if (str/blank? nick) "DingTalk" nick)
               :email          (placeholder-email props)
               :email-verified false
               :props          props}
        (not (str/blank? address))
        (assoc :dingtalk-email (profile/clean-email (str/trim address)))))))

(defn fetch-user-info
  [cfg provider code]
  (try
    (get-user-info cfg provider code)
    (catch Exception cause
      (throw (ex-info "unable to authenticate with DingTalk"
                      {:type :internal :code :dingtalk-auth-failed}
                      cause)))))
