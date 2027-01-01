;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.auth.oidc
  "OIDC client implementation."
  (:require
   [app.auth.oidc.providers :as-alias providers]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.email.blacklist :as email.blacklist]
   [app.email.whitelist :as email.whitelist]
   [app.http.client :as http]
   [app.http.errors :as errors]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.nitrate :as nitrate]
   [app.rpc.commands.profile :as profile]
   [app.setup :as-alias setup]
   [app.tokens :as tokens]
   [app.util.cache :as cache]
   [app.util.inet :as inet]
   [app.util.json :as json]
   [buddy.sign.jwk :as jwk]
   [buddy.sign.jwt :as jwt]
   [clojure.set :as set]
   [cuerdas.core :as str]
   [integrant.core :as ig]
   [yetti.response :as-alias yres]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; OIDC PROVIDER (GENERIC)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- raise-invalid-sso-config
  "Raise a controlled validation error for OIDC provider configuration failures."
  [& {:keys [hint cause] :as params}]
  (throw (ex-info (or hint "invalid-sso-config")
                  (-> params
                      (dissoc :cause)
                      (assoc :type :validation
                             :code :invalid-sso-config))
                  cause)))

(defn- discover-oidc-config
  [cfg {:keys [base-uri skip-ssrf-check?] :as provider}]
  (let [uri (u/join base-uri ".well-known/openid-configuration")]
    (try
      (let [rsp (http/req cfg {:method :get :uri (dm/str uri)} {:skip-ssrf-check? skip-ssrf-check?})]
        (if (= 200 (:status rsp))
          (let [data       (-> rsp :body json/decode)
                token-uri  (get data :token_endpoint)
                auth-uri   (get data :authorization_endpoint)
                user-uri   (get data :userinfo_endpoint)
                jwks-uri   (get data :jwks_uri)
                logout-uri (get data :end_session_endpoint)]

            (-> provider
                (assoc :token-uri token-uri)
                (assoc :auth-uri  auth-uri)
                (assoc :user-uri  user-uri)
                (assoc :jwks-uri jwks-uri)
                (assoc :logout-uri logout-uri)))

          (raise-invalid-sso-config
           :hint "unable to discover OIDC configuration"
           :discover-uri uri
           :response-status-code (:status rsp))))
      (catch Throwable cause
        ;; Controlled raises above are ExceptionInfo and would otherwise be
        ;; re-wrapped by this catch, dropping fields like :response-status-code.
        (if (and (ex/error? cause)
                 (= :invalid-sso-config (:code (ex-data cause))))
          (throw cause)
          ;; Wrap SSRF blocks, DNS failures, TLS errors, etc. — from the caller's
          ;; perspective these are all "bad/unreachable issuer URL".
          (raise-invalid-sso-config
           :hint "unable to discover OIDC configuration"
           :discover-uri uri
           :cause cause))))))

(def ^:private default-oidc-scopes
  #{"openid" "profile" "email"})

(defn- get-oidc-config
  "Get the OIDC config params from global config"
  []
  (d/without-nils
   {:base-uri         (cf/get :oidc-base-uri)
    :client-id        (cf/get :oidc-client-id)
    :client-secret    (cf/get :oidc-client-secret)
    :token-uri        (cf/get :oidc-token-uri)
    :auth-uri         (cf/get :oidc-auth-uri)
    :user-uri         (cf/get :oidc-user-uri)
    :jwks-uri         (cf/get :oidc-jwks-uri)
    :scopes           (cf/get :oidc-scopes default-oidc-scopes)
    :roles            (cf/get :oidc-roles)
    :user-info-source (cf/get :oidc-user-info-source)
    :roles-attr       (cf/get :oidc-roles-attr)
    :email-attr       (cf/get :oidc-email-attr "email")
    :name-attr        (cf/get :oidc-name-attr "name")
    :type             "oidc"
    :id               "oidc"}))

(defn- process-oidc-jwks
  [keys]
  (reduce (fn [result {:keys [kid] :as kdata}]
            (let [pkey (ex/try! (jwk/public-key kdata))]
              (if (ex/exception? pkey)
                (do
                  (l/warn :hint "unable to create public key"
                          :kid (:kid kdata)
                          :cause pkey)
                  result)
                (assoc result kid pkey))))
          {}
          keys))

(defn- fetch-oidc-jwks
  [cfg jwks-uri {:keys [skip-ssrf-check?]}]
  (try
    (let [{:keys [status body]} (http/req cfg {:method :get :uri jwks-uri} {:skip-ssrf-check? skip-ssrf-check?})]
      (if (= 200 status)
        (-> body json/decode :keys process-oidc-jwks)
        (raise-invalid-sso-config
         :hint "unable to retrieve JWKs (unexpected response status code)"
         :jwks-uri jwks-uri
         :response-status-code status)))
    (catch Throwable cause
      (if (and (ex/error? cause)
               (= :invalid-sso-config (:code (ex-data cause))))
        (throw cause)
        (raise-invalid-sso-config
         :hint "unable to retrieve JWKs"
         :jwks-uri jwks-uri
         :cause cause)))))

(defn- populate-jwks
  "Fetch and add JWKs to the OIDC provider.

  When `:strict-jwks?` is set (organization SSO), failures raise a controlled
  validation error. Otherwise JWKS is best-effort: log and continue without keys
  so global OIDC/GitLab providers can still initialize if JWKS is temporarily down."
  [cfg provider]
  (try
    (if-let [jwks (when-let [jwks-uri (:jwks-uri provider)]
                    (fetch-oidc-jwks cfg jwks-uri {:skip-ssrf-check? (:skip-ssrf-check? provider)}))]
      (assoc provider :jwks jwks)
      provider)
    (catch Throwable cause
      (if (:strict-jwks? provider)
        (if (and (ex/error? cause)
                 (= :invalid-sso-config (:code (ex-data cause))))
          (throw cause)
          (raise-invalid-sso-config
           :hint "unable to retrieve JWKs"
           :provider (:id provider)
           :cause cause))
        (do
          (l/warn :hint "unable to fetch JWKs for the OIDC provider"
                  :provider (str (:id provider))
                  :cause cause)
          provider)))))

(defn- prepare-oidc-provider
  [cfg params]
  (when-not (and (string? (:base-uri params))
                 (string? (:client-id params))
                 (string? (:client-secret params)))
    (raise-invalid-sso-config
     :hint "missing params for provider initialization"
     :provider (:id params)))

  (try
    (if (and (string? (:token-uri params))
             (string? (:user-uri params))
             (string? (:auth-uri params)))
      (populate-jwks cfg params)
      (let [provider (->> params
                          (discover-oidc-config cfg)
                          (populate-jwks cfg))]
        (with-meta provider {::discovered true})))

    (catch Throwable cause
      (if (and (ex/error? cause)
               (= :invalid-sso-config (:code (ex-data cause))))
        (throw cause)
        (raise-invalid-sso-config
         :hint "unexpected exception on configuring provider"
         :provider (:id params)
         :cause cause)))))

(defmethod ig/assert-key ::providers/generic
  [_ params]
  (assert (http/client? (::http/client params)) "expected a valid http client"))

(defmethod ig/init-key ::providers/generic
  [_ cfg]
  (when (contains? cf/flags :login-with-oidc)
    (try
      (let [provider (->> (get-oidc-config)
                          (prepare-oidc-provider cfg))]
        (l/inf :hint "provider initialized"
               :provider (:id provider)
               :client-id (:client-id provider)
               :client-secret (d/obfuscate-string (:client-secret provider)))
        provider)

      (catch Throwable cause
        (l/warn :hint "unable to initialize auth provider"
                :provider "oidc"
                :cause cause)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; GOOGLE AUTH PROVIDER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- get-google-config
  []
  (d/without-nils
   {:client-id        (cf/get :google-client-id)
    :client-secret    (cf/get :google-client-secret)
    :scopes           #{"openid" "email" "profile"}
    :auth-uri         "https://accounts.google.com/o/oauth2/v2/auth"
    :token-uri        "https://oauth2.googleapis.com/token"
    :user-uri         "https://openidconnect.googleapis.com/v1/userinfo"
    :user-info-source "userinfo"
    :type             "google"
    :id               "google"}))

(defn- prepare-google-provider
  [params]
  (when-not (and (string? (:client-id params))
                 (string? (:client-secret params)))
    (ex/raise :type ::internal
              :code :invalid-sso-config
              :hint "missing params for provider initialization"
              :provider (:id params)))

  params)

(defmethod ig/init-key ::providers/google
  [_ _]
  (when (contains? cf/flags :login-with-google)
    (try
      (let [provider (->> (get-google-config)
                          (prepare-google-provider))]
        (l/inf :hint "provider initialized"
               :provider (:id provider)
               :client-id (:client-id provider)
               :client-secret (d/obfuscate-string (:client-secret provider)))
        provider)

      (catch Throwable cause
        (l/warn :hint "unable to initialize auth provider"
                :provider "google"
                :cause cause)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; GITHUB AUTH PROVIDER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- int-in-range?
  [val start end]
  (and (<= start val) (< val end)))

(defn- lookup-github-email
  [cfg tdata props]
  (or (some-> props :github/email)
      (let [params {:uri "https://api.github.com/user/emails"
                    :headers {"Authorization" (dm/str (:token/type tdata) " " (:token/access tdata))}
                    :timeout 6000
                    :method :get}

            {:keys [status body]} (http/req cfg params)]

        (when-not (int-in-range? status 200 300)
          (ex/raise :type :internal
                    :code :unable-to-retrieve-github-emails
                    :hint "unable to retrieve github emails"
                    :request-uri (:uri params)
                    :response-status status
                    :response-body body))

        (->> body json/decode (filter :primary) first :email))))

(defn- get-github-config
  [cfg]
  (d/without-nils
   {:client-id        (cf/get :github-client-id)
    :client-secret    (cf/get :github-client-secret)
    :scopes           #{"read:user" "user:email"}
    :auth-uri         "https://github.com/login/oauth/authorize"
    :token-uri        "https://github.com/login/oauth/access_token"
    :user-uri         "https://api.github.com/user"
    :type             "github"
    :id               "github"
    :user-info-source "userinfo"

    ;; Additional hooks for provider specific way of
    ;; retrieve emails.
    ::get-email-fn  (partial lookup-github-email cfg)}))

(defn- prepare-github-provider
  [params]
  (when-not (and (string? (:client-id params))
                 (string? (:client-secret params)))
    (ex/raise :type ::internal
              :code :invalid-sso-config
              :hint "several required params for configuring GITHUB SSO are missing"
              :provider (:id params)))

  params)

(defmethod ig/assert-key ::providers/github
  [_ params]
  (assert (http/client? (::http/client params)) "expected a valid http client"))

(defmethod ig/init-key ::providers/github
  [_ cfg]
  (when (contains? cf/flags :login-with-github)
    (try
      (let [provider (->> (get-github-config cfg)
                          (prepare-github-provider))]
        (l/inf :hint "provider initialized"
               :provider (:id provider)
               :client-id (:client-id provider)
               :client-secret (d/obfuscate-string (:client-secret provider)))
        provider)

      (catch Throwable cause
        (l/warn :hint "unable to initialize auth provider"
                :provider "github"
                :cause cause)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; GITLAB AUTH PROVIDER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- get-gitlab-config
  []
  (let [base (cf/get :gitlab-base-uri "https://gitlab.com")
        opts {:base-uri      base
              :client-id     (cf/get :gitlab-client-id)
              :client-secret (cf/get :gitlab-client-secret)
              :scopes        #{"openid" "profile" "email"}
              :auth-uri      (str base "/oauth/authorize")
              :token-uri     (str base "/oauth/token")
              :user-uri      (str base "/oauth/userinfo")
              :jwks-uri      (str base "/oauth/discovery/keys")
              :type          "gitlab"
              :id            "gitlab"}]
    (d/without-nils opts)))

(defn- prepare-gitlab-provider
  [cfg params]
  (when-not (and (string? (:client-id params))
                 (string? (:client-secret params)))
    (raise-invalid-sso-config
     :hint "missing params for provider initialization"
     :provider (:id params)))

  (try
    (let [provider (populate-jwks cfg params)]
      (l/inf :hint "provider initialized"
             :provider "gitlab"
             :base-uri (:base-uri provider)
             :client-id (:client-id provider)
             :client-secret (d/obfuscate-string (:client-secret provider)))
      provider)
    (catch Throwable cause
      (if (and (ex/error? cause)
               (= :invalid-sso-config (:code (ex-data cause))))
        (throw cause)
        (raise-invalid-sso-config
         :hint "unexpected exception on configuring provider"
         :provider (:id params)
         :cause cause)))))

(defmethod ig/init-key ::providers/gitlab
  [_ cfg]

  (when (contains? cf/flags :login-with-gitlab)
    (try
      (let [provider (->> (get-gitlab-config)
                          (prepare-gitlab-provider cfg))]

        (l/inf :hint "provider initialized"
               :provider (:id provider)
               :client-id (:client-id provider)
               :client-secret (d/obfuscate-string (:client-secret provider)))
        provider)

      (catch Throwable cause
        (l/warn :hint "unable to initialize auth provider"
                :provider "gitlab"
                :cause cause)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PROVIDERS COLLECTOR
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private schema:provider
  [:map {:title "Provider"}
   [:type ::sm/text]
   [:client-id ::sm/text]
   [:client-secret ::sm/text]

   [:id [:or :string ::sm/uuid]]
   [:base-uri {:optional true} ::sm/text]
   [:token-uri {:optional true} ::sm/text]
   [:auth-uri {:optional true} ::sm/text]
   [:user-uri {:optional true} ::sm/text]
   [:scopes {:optional true}
    [::sm/set ::sm/text]]
   [:roles {:optional true}
    [::sm/set ::sm/text]]
   [:roles-attr {:optional true} ::sm/text]
   [:email-attr {:optional true} ::sm/text]
   [:name-attr {:optional true} ::sm/text]])

(def ^:private schema:providers
  [:map-of :string schema:provider])

(defmethod ig/assert-key ::providers
  [_ providers]
  (let [check-provider (sm/check-fn schema:provider)]
    (assert (every? check-provider (filter identity providers)))))

(defmethod ig/init-key ::providers
  [_ providers]
  (->> providers
       (filter identity)
       (d/index-by :id)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HANDLERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- parse-attr-path
  [provider path]
  (let [separator        (if (str/includes? path "__") "__" ".")
        [fitem & items]  (str/split path separator)]
    (into [(keyword (:type provider) (str/kebab fitem))] (map keyword) items)))

(defn- build-redirect-uri
  []
  (cf/get-public-uri "api/auth/oidc/callback"))

(defn build-auth-redirect-uri
  [provider token]
  (let [params {:client_id (:client-id provider)
                :redirect_uri (build-redirect-uri)
                :response_type "code"
                :state token
                :scope (str/join " " (:scopes provider []))}
        query  (u/map->query-string params)]
    (-> (u/uri (:auth-uri provider))
        (assoc :query query)
        (str))))

(defn- qualify-prop-key
  [provider k]
  (keyword (:type provider) (-> k name str/kebab)))

(defn- qualify-props
  [provider props]
  (reduce-kv (fn [result k v]
               (assoc result (qualify-prop-key provider k) v))
             {}
             props))

(defn- fetch-access-token
  [cfg provider code]
  (let [params {:client_id (:client-id provider)
                :client_secret (:client-secret provider)
                :code code
                :grant_type "authorization_code"
                :redirect_uri (build-redirect-uri)}
        req    {:method :post
                :headers {"content-type" "application/x-www-form-urlencoded"
                          "accept" "application/json"}
                :uri (:token-uri provider)
                :body (u/map->query-string params)}]

    (l/trc :hint "fetch access token"
           :provider (:id provider)
           :client-id (:client-id provider)
           :client-secret (d/obfuscate-string (:client-secret provider))
           :grant-type (:grant_type params)
           :redirect-uri (:redirect_uri params))

    (let [{:keys [status body]} (http/req cfg req {:skip-ssrf-check? (:skip-ssrf-check? provider)})]
      (if (= status 200)
        (let [data (json/decode body)
              data {:token/access     (get data :access_token)
                    :token/id         (get data :id_token)
                    :token/type       (get data :token_type)
                    :token/expires-in (get data :expires_in)}]
          (l/trc :hint "access token fetched"
                 :token-id (:token/id data)
                 :token-type (:token/type data)
                 :token (:token/access data))
          data)
        (ex/raise :type :internal
                  :code :unable-to-fetch-access-token
                  :hint "unable to fetch access token"
                  :request-uri (:uri req)
                  :response-status status
                  :response-body body)))))

(defn- process-user-info
  [provider tdata info]
  (letfn [(get-email [props]
            ;; Allow providers hook into this for custom email
            ;; retrieval method.
            (if-let [get-email-fn (::get-email-fn provider)]
              (get-email-fn tdata props)
              (let [attr-kw (get provider :email-attr "email")
                    attr-ph (parse-attr-path provider attr-kw)]
                (get-in props attr-ph))))

          (get-name [props]
            (or (let [attr-kw (get provider :name-attr "name")
                      attr-ph (parse-attr-path provider attr-kw)]
                  (get-in props attr-ph))
                (let [attr-ph (parse-attr-path provider "nickname")]
                  (get-in props attr-ph))))]

    (let [info    (assoc info :provider-id (str (:id provider)))
          props   (qualify-props provider info)
          email   (get-email props)]
      {:backend  (:type provider)
       :fullname (or (get-name props) email)
       :email email
       :email-verified (get info :email_verified false)
       :props props})))

(defn- fetch-user-info
  [cfg provider tdata]
  (l/trc :hint "fetch user info"
         :uri (:user-uri provider)
         :token (d/obfuscate-string (:token/access tdata)))

  (let [params   {:uri (:user-uri provider)
                  :headers {"Authorization" (str (:token/type tdata) " " (:token/access tdata))}
                  :timeout 6000
                  :method :get}
        response (http/req cfg params {:skip-ssrf-check? (:skip-ssrf-check? provider)})]

    (l/trc :hint "user info response"
           :status (:status response)
           :body   (:body response))

    (when-not (int-in-range? (:status response) 200 300)
      (ex/raise :type :internal
                :code :unable-to-retrieve-user-info
                :hint "unable to retrieve user info"
                :http-status (:status response)
                :http-body (:body response)))

    (-> response :body json/decode)))

(defn- get-id-token-claims
  [provider tdata]
  (try
    (when (:token/id tdata)
      (let [{:keys [kid alg]} (jwt/decode-header (:token/id tdata))]
        (when-let [key (if (str/starts-with? (name alg) "hs")
                         (:client-secret provider)
                         (get-in provider [:jwks kid]))]

          (jwt/unsign (:token/id tdata) key {:alg alg}))))
    (catch Throwable cause
      (l/warn :hint "unable to get user info from JWT token (unexpected exception)"
              :cause cause))))

(def ^:private schema:info
  [:map
   [:backend ::sm/text]
   [:email ::sm/email]
   [:fullname ::sm/text]
   [:email-verified :boolean]
   [:props [:map-of :keyword ::sm/any]]])

(def ^:private valid-info?
  (sm/validator schema:info))

(defn- select-user-info-source
  "Normalise the provider's configured user-info source into a keyword the
  dispatch below can match. The raw value comes from config as a string
  per the malli schema in `app.config` (`\"token\"`, `\"userinfo\"`, or
  `\"auto\"`) and from hard-coded per-provider maps as strings as well;
  any unrecognised or missing value falls back to `:auto` (prefer claims,
  use userinfo as fallback)."
  [source]
  (case source
    "token"    :token
    "userinfo" :userinfo
    :auto))

(defn- get-info
  [cfg provider state code]
  (let [tdata  (fetch-access-token cfg provider code)
        claims (get-id-token-claims provider tdata)

        info   (case (select-user-info-source (get provider :user-info-source))
                 :token    (dissoc claims :exp :iss :iat :aud :sid)
                 :userinfo (fetch-user-info cfg provider tdata)
                 :auto     (or (some-> claims (dissoc :exp :iss :iat :aud :sid))
                               (fetch-user-info cfg provider tdata)))

        info   (process-user-info provider tdata info)]

    (if (valid-info? info)
      (l/trc :hint "received valid user info object" :info info)
      (do
        (l/warn :hint "received incomplete user info object (please set correct scopes)" :info info)
        (ex/raise :type :internal
                  :code :incomplete-user-info
                  :hint "incomplete user info"
                  :info info)))

    ;; If the provider is OIDC, we can proceed to check
    ;; roles if they are defined.
    (when (and (= "oidc" (:type provider))
               (seq (:roles provider)))

      (let [expected-roles (into #{} (:roles provider))
            current-roles  (let [roles-kw (get provider :roles-attr "roles")
                                 roles-ph (parse-attr-path provider roles-kw)
                                 roles    (get-in (:props info) roles-ph)]
                             (cond
                               (string? roles) (into #{} (str/words roles))
                               (vector? roles) (into #{} roles)
                               :else #{}))]

        ;; check if profile has a configured set of roles
        (when-not (set/subset? expected-roles current-roles)
          (ex/raise :type :internal
                    :code :unable-to-auth
                    :hint "not enough permissions"))))

    (cond-> info
      (some? (:sid claims))
      (assoc :sso-session-id (:sid claims))

      (uuid? (:id provider))
      (assoc :sso-provider-id (:id provider))

      (some? (:invitation-token state))
      (assoc :invitation-token (:invitation-token state))

      (some? (:external-session-id state))
      (assoc :external-session-id (:external-session-id state))

      ;; If state token comes with props, merge them. The state token
      ;; props can contain pm_ and utm_ prefixed query params.
      (map? (:props state))
      (update :props merge (:props state)))))

(defn- get-profile
  [cfg email]
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 (some->> email
                          (profile/clean-email)
                          (profile/get-profile-by-email conn)))))

(defn- redirect-response
  [uri]
  {::yres/status 302
   ::yres/headers {"location" (str uri)}})

(defn- redirect-with-error
  ([error] (redirect-with-error error nil))
  ([error hint]
   (let [params {:screen "auth-login" :error error :hint hint}
         uri    (-> (u/uri (cf/get :public-uri))
                    (assoc :query (u/map->query-string params)))]
     (redirect-response uri))))

(defn- public-uri
  "The configured public URI, parsed, with the app base path normalized with
  a trailing slash."
  []
  (u/ensure-path-slash (u/uri (cf/get :public-uri))))

(defn- public-uri-base
  "The public URI as a string, with the app base path normalized with a
  trailing slash. Every URL the server builds starts here, so the app base
  path is never lost."
  []
  (str (public-uri)))

(defn- redirect-with-organization-sso-error
  [{:keys [dest-url organization-id organization-name]}]
  (-> (str (or dest-url (public-uri-base)))
      (u/add-query-param :sso-error true)
      (u/add-query-param :organization-id organization-id)
      (cond-> organization-name
        (u/add-query-param :organization-name organization-name))
      (redirect-response)))

(defn- routable-params?
  "True when `params` are params of a route: at least one, and no key carries
  a scheme, a path or a fragment. `screen=workspace&team-id=…` and the root
  params of the application (`template=…`) qualify; `https://evil.example/`
  does not."
  [params]
  (and (seq params)
       (every? #(nil? (re-find #"[/:?#]" (name %))) (keys params))))

(defn build-dest-url
  "Return the absolute URL for `query-string` under the current public URI.

  The query string is the route of the client (`screen=…&params`, and the root
  of the application may carry only its params, like `template=…`): it does not
  carry the `?` that separates it from the path, which is put back here, so the
  destination is always built by the server and the client only picks the route.
  A value that still comes with the separator is trimmed, so a client bundled
  before that change keeps its destination.

  The params are parsed and rendered back, so a value that is not a route never
  becomes a destination: it is ignored with a warning and the user lands on the
  public URI, which is also where a blank one lands."
  [query-string]
  (try
    (let [base   (public-uri-base)
          query  (str query-string)
          route  (if (str/starts-with? query "?")
                   (subs query 1)
                   query)
          params (u/query-string->map route)]
      (cond
        (str/blank? query)
        base

        (not (routable-params? params))
        (do (l/warn :hint "ignoring a redirect target that is not a route"
                    :query-string (subs route 0 (min 200 (count route))))
            base)

        :else
        (str base "?" (u/map->query-string params))))
    (catch Exception e
      ;; The destination must never break the SSO flow: a query string the
      ;; server cannot parse lands on the public URI instead.
      (l/warn :hint "could not build the redirect target" :cause e)
      (public-uri-base))))

(defn- same-origin?
  "True when `uri` has the same origin as `base`: scheme, host (case
  insensitive) and port, with the default port made explicit."
  [uri base]
  (let [default-port (fn [scheme] (if (= "https" (str/lower (str scheme))) 443 80))
        port         (fn [u] (or (:port u) (default-port (:scheme u))))]
    (and (= (str/lower (str (:scheme uri)))
            (str/lower (str (:scheme base))))
         (= (str/lower (str (:host uri)))
            (str/lower (str (:host base))))
         (= (port uri) (port base)))))

(defn- under-base-path?
  "True when the path of `uri` is under the base path of `base`."
  [uri base]
  (str/starts-with? (str (:path uri)) (:path base)))

(defn- trusted-dest-url
  "Return `dest-url` when it points inside the current public URI, nil
  otherwise.

  The destination is built by the server (see `build-dest-url`), but state
  tokens minted before that was the case may carry any URL, so the callback
  checks the destination before redirecting to it. The check compares the
  parsed origin, so neither a userinfo prefix
  (`https://penpot.example.com@evil.example/`) nor a look-alike host
  (`https://penpot.example.com.evil.example/`) can pass, and it requires
  the path to be under the base path of the public URI, so the destination
  stays inside the application."
  [dest-url]
  (when (some? dest-url)
    (let [dest (try (u/uri (str dest-url)) (catch Exception _ nil))
          base (public-uri)]
      (when (and (some? dest)
                 (same-origin? dest base)
                 (under-base-path? dest base))
        (str dest-url)))))

(defn- redirect-to-register
  [cfg info provider]
  (let [info   (assoc info
                      :iss :prepared-register
                      :exp (ct/in-future {:hours 48}))

        params {:screen "auth-register-validate"
                :token (tokens/generate cfg info)
                :provider (:provider (:id provider))
                :fullname (:fullname info)}]

    (redirect-response
     (-> (u/uri (cf/get :public-uri))
         (assoc :query (u/map->query-string params))))))

(defn- redirect-to-verify-token
  [token]
  (let [params {:screen "auth-verify-token" :token token}
        uri    (-> (u/uri (cf/get :public-uri))
                   (assoc :query (u/map->query-string params)))]

    (redirect-response uri)))

(defn- provider-allows-email?
  [provider email]
  (if (uuid? (:id provider))
    (let [domain (some-> (:domain provider) str/lower)]
      (and (some? domain)
           (= domain (profile/extract-domain email))))
    true))

(defn- provider-has-email-verified?
  [provider {:keys [props] :as info}]
  (let [prop (qualify-prop-key provider :email_verified)]
    (true? (get props prop))))

(defn- profile-has-provider-props?
  [provider {:keys [props] :as profile}]
  (if (and (uuid? (:id provider))
           (= "oidc" (:type provider)))
    (= (str (:id provider))
       (get props :oidc/provider-id))
    (let [prop (qualify-prop-key provider :email)]
      (contains? props prop))))

(defn- decode-row
  [{:keys [roles scopes] :as row}]
  (cond-> row
    (nil? scopes)
    (assoc :scopes default-oidc-scopes)

    (db/pgarray? scopes)
    (assoc :scopes (db/decode-pgarray scopes #{}))

    (db/pgarray? roles)
    (assoc :roles (db/decode-pgarray roles #{}))))

;; A short TTL avoids paying the OIDC discovery + JWKS fetch on every
;; login; Caffeine will not store the entry when the load fn throws,
;; so a transient failure at the provider's discovery endpoint does
;; not poison the cache.
(defonce ^:private provider-cache
  (cache/create :expire "10m" :max-size 64))

(defn- load-provider
  [cfg id]
  (when-let [params (some->> (db/get* cfg :sso-provider {:id id :is-enabled true})
                             (decode-row))]
    (case (:type params)
      "oidc" (prepare-oidc-provider cfg params))))

(defn get-provider
  [cfg id]
  (try
    (cache/get provider-cache id (partial load-provider cfg))
    (catch Throwable cause
      (l/err :hint "unable to configure custom SSO provider"
             :provider (str id)
             :cause cause))))

(defn- resolve-provider
  [{:keys [::providers] :as cfg} params]
  (let [provider (get params :provider)
        provider (if (uuid? provider)
                   provider
                   (or (uuid/parse* provider) provider))]

    (cond
      (uuid? provider)
      (or (get-provider cfg provider)
          (ex/raise :type :restriction
                    :code :sso-provider-not-configured
                    :hint "provider not configured"
                    :provider provider))

      (string? provider)
      (or (get providers provider)
          (ex/raise :type :restriction
                    :code :sso-provider-not-configured
                    :hint "provider not configured"
                    :provider provider))

      :else
      (throw (IllegalArgumentException. "invalid data for provider")))))

(defn- update-profile-with-info
  [cfg {:keys [id props] :as profile} info]
  (let [props' (merge props (:props info))]
    (if (not= props props')
      (do
        (db/update! cfg :profile
                    {:props (db/tjson props')}
                    {:id id}
                    {::db/return-keys false})
        (assoc profile :props props'))
      profile)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; ORG SSO HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- organization-sso-oauth-failure-reason
  [error]
  (case (d/name error)
    "access_denied" "access-denied"
    ("temporarily_unavailable" "server_error") "provider-unavailable"
    ("invalid_request" "unauthorized_client" "invalid_scope") "invalid-configuration"
    "provider-error"))

(defn- organization-sso-exception-failure-reason
  [cause]
  (let [data   (ex-data cause)
        status (or (:response-status data)
                   (:response-status-code data)
                   (:http-status data))
        network-error?
        (loop [current cause]
          (cond
            (nil? current)
            false

            (or (instance? java.net.ConnectException current)
                (instance? java.net.UnknownHostException current)
                (instance? java.net.http.HttpTimeoutException current)
                (instance? javax.net.ssl.SSLException current))
            true

            (identical? current (ex-cause current))
            false

            :else
            (recur (ex-cause current))))]
    (if (or network-error?
            (and (number? status) (<= 500 status 599)))
      "provider-unavailable"
      (case (:code data)
        :unable-to-fetch-access-token "token-exchange-failed"
        :unable-to-retrieve-user-info "user-info-failed"
        :incomplete-user-info "incomplete-user-info"
        :invalid-sso-config "invalid-configuration"
        :unable-to-fetch-sso-jwks "provider-unavailable"
        :unable-to-auth "access-denied"
        "unexpected-error"))))

(defn- submit-organization-sso-auth-event
  [cfg request profile-id organization-id name & {:keys [failure-reason]}]
  (audit/submit cfg {:type "action"
                     :name name
                     :profile-id profile-id
                     :ip-addr (inet/parse-request request)
                     :props (d/without-nils
                             {:organization-id organization-id
                              :failure-reason failure-reason})
                     :context (audit/prepare-context-from-request request)}))

(defn submit-organization-sso-auth-started-event
  [cfg request profile-id organization-id]
  (submit-organization-sso-auth-event
   cfg request profile-id organization-id "organization-sso-auth-started"))

(defn submit-organization-sso-auth-failed-event
  [cfg request profile-id organization-id cause]
  (submit-organization-sso-auth-event
   cfg request profile-id organization-id "organization-sso-auth-failed"
   :failure-reason (organization-sso-exception-failure-reason cause)))

(defn- submit-organization-sso-oauth-failed-event
  [cfg request state-token error]
  (try
    (let [state (tokens/verify cfg {:token state-token :iss "oidc"})]
      (when (:dest-url state)
        (submit-organization-sso-auth-event
         cfg request (some-> (session/get-session request) :profile-id)
         (:organization-id state) "organization-sso-auth-failed"
         :failure-reason (organization-sso-oauth-failure-reason error))))
    (catch Exception _ nil)))

(defn- non-blank-uri
  [value]
  (when-not (str/blank? value) value))

(defn organization-sso-discovery-uri
  "Return the OIDC discovery URI from an organization SSO config."
  [sso]
  (non-blank-uri (:issuer sso)))

(defn prepare-organization-sso-provider
  "Build an OIDC provider map dynamically from the Nitrate organization SSO config.
   Uses OIDC discovery via :issuer when token/auth/user URIs are absent."
  [cfg {:keys [client-id client-secret issuer]}]
  (prepare-oidc-provider cfg
                         {:type             "oidc"
                          :client-id        client-id
                          :client-secret    client-secret
                          :base-uri         (some-> (non-blank-uri issuer)
                                                    (str/rtrim "/")
                                                    (str "/"))
                          :scopes           default-oidc-scopes
                          ;; Organization SSO is configured by customers; discovery
                          ;; and JWKS failures must surface as controlled errors.
                          :strict-jwks?     true}))

(defn build-organization-sso-auth-redirect-uri
  "Build the OIDC authorization redirect URI for an organization SSO config.
  Raises if the config is incomplete or OIDC discovery fails.

  `query-string` is the route of the client (`screen=…&params`, the query
  string proper, without its separator): the destination is built here, so it
  can never point outside the public URI.
  `profile-id` is the profile that started the flow; it travels in the
  state token so the callback only grants the organization SSO entry to that
  very session.
  `origin` is the trusted alternate origin stamped by the http trusted-origin
  middleware; it travels in the state token so the callback, a navigation
  without Origin, can rebuild the links on the same base."
  [cfg sso & {:keys [query-string organization-id provider profile-id origin]}]
  (let [organization-id (or organization-id (:organization-id sso))
        issuer          (organization-sso-discovery-uri sso)
        dest-url        (build-dest-url query-string)]
    (when-not issuer
      (raise-invalid-sso-config
       :hint "missing issuer"
       :organization-id organization-id))
    (try
      (let [oidc-provider (or provider (prepare-organization-sso-provider cfg sso))
            state-token   (tokens/generate cfg {:iss             "oidc"
                                                :dest-url        dest-url
                                                :organization-id organization-id
                                                :profile-id      profile-id
                                                :issuer          issuer
                                                :origin          origin
                                                :exp             (ct/in-future "4h")})]
        (build-auth-redirect-uri oidc-provider state-token))
      (catch Throwable cause
        (if (and (ex/error? cause)
                 (= :invalid-sso-config (:code (ex-data cause))))
          (throw (ex-info (ex-message cause)
                          (assoc (ex-data cause) :organization-id organization-id)
                          (ex-cause cause)))
          (throw cause))))))

(def ^:private probe-auth-code "penpot-sso-config-probe")

(defn- decode-token-error-response
  [body]
  (when (and (string? body) (pos? (count body)))
    (try
      (json/decode body)
      (catch Throwable _ nil))))

(defn- token-endpoint-error
  [response]
  (some-> response :body decode-token-error-response :error d/name))

(defn- token-endpoint-error-description
  [response]
  (some-> response :body decode-token-error-response :error_description))

(defn- token-endpoint-valid-client-error?
  "Token endpoint rejected the dummy auth code but accepted the client credentials."
  [response]
  (= "invalid_grant" (token-endpoint-error response)))

(defn- token-endpoint-invalid-client-error?
  "Token endpoint rejected the client credentials."
  [{:keys [status] :as response}]
  (let [error (token-endpoint-error response)
        description (str/lower (or (token-endpoint-error-description response) ""))]
    (or (= status 401)
        (#{"invalid_client" "unauthorized_client"} error)
        (and (= error "access_denied")
             (str/includes? description "unauthorized")))))

(defn- probe-organization-sso-client-credentials
  "Probe the token endpoint with a dummy authorization code.
  Valid client credentials are expected to answer with `invalid_grant`."
  [cfg provider]
  (let [params {:client_id     (:client-id provider)
                :client_secret (:client-secret provider)
                :code          probe-auth-code
                :grant_type    "authorization_code"
                :redirect_uri  (build-redirect-uri)}
        req    {:method  :post
                :headers {"content-type" "application/x-www-form-urlencoded"
                          "accept"       "application/json"}
                :uri     (:token-uri provider)
                :body    (u/map->query-string params)}
        response (http/req cfg req {:skip-ssrf-check? (:skip-ssrf-check? provider)})]
    (cond
      (token-endpoint-valid-client-error? response) true
      (token-endpoint-invalid-client-error? response) false
      :else false)))

(defn is-organization-sso-config-valid?
  "Return true when the SSO config can be discovered, can build a login URL,
  and the client credentials are accepted by the token endpoint."
  [cfg sso]
  (try
    (if (organization-sso-discovery-uri sso)
      (let [provider (prepare-organization-sso-provider cfg sso)]
        (and (build-organization-sso-auth-redirect-uri cfg sso :provider provider)
             (probe-organization-sso-client-credentials cfg provider)))
      false)
    (catch Throwable _ false)))

(defn- auth-handler
  [cfg {:keys [params] :as request}]
  (let [provider (resolve-provider cfg params)
        props    (audit/extract-utm-params params)
        esid     (audit/get-external-session-id request)
        params   {:iss "oidc"
                  :provider (:id provider)
                  :invitation-token (:invitation-token params)
                  :external-session-id esid
                  ;; Trusted alternate origin stamped by the http
                  ;; trusted-origin middleware; carried through the signed
                  ;; state so the callback (a navigation without Origin)
                  ;; can rebuild links and the token-exchange redirect_uri.
                  :origin (:app.http/trusted-origin request)
                  :props props
                  :exp (ct/in-future "4h")}
        state  (tokens/generate cfg (d/without-nils params))
        uri    (build-auth-redirect-uri provider state)]

    {::yres/status 200
     ::yres/body {:redirect-uri uri}}))

(defn- callback-log-context
  "Error context for callback logs. The request params carry the OIDC state
  and authorization code, so they must not reach the log."
  [request]
  (dissoc (errors/request->context request) :request/params))

(defn- failure-log-props
  "Build the log props of an unexpected callback failure. Keep the cause when
  no link of the cause chain carries ex-data; otherwise copy only the
  allow-listed fields, the exception class and the OAuth error."
  [cause]
  (if (not-any? ex-data (take-while some? (iterate ex-cause cause)))
    {:cause cause}
    (let [data (ex-data cause)]
      (d/without-nils
       {:code            (:code data)
        :response-status (or (:response-status data)
                             (:http-status data))
        :exception       (.getName (class cause))
        :oauth-error     (when (= :unable-to-fetch-access-token (:code data))
                           (token-endpoint-error {:body (:response-body data)}))}))))

(defn- state-rejection
  "Classify a state verification failure as an expected callback rejection.
  Returns nil for unexpected failures, which keep their error-level log."
  [failure]
  (let [{:keys [type code reason cause]} (ex-data failure)]
    (cond
      (and (= :validation type)
           (= :invalid-token code)
           (= :missing-state reason))
      {:code :invalid-token :error "oidc-retry" :reason "missing-state"}

      (and (= :validation type)
           (= :invalid-token code)
           (or (= :token-expired reason) (= :invalid-issuer reason)))
      {:code :invalid-token :error "oidc-retry" :reason (d/name reason)}

      (and (= :validation type)
           (or (= :signature cause) (= :token cause)))
      {:code :invalid-token :error "oidc-retry" :reason "invalid-state"})))

(defn- token-rejection
  "Classify a provider rejection of the authorization code as expected,
  but only for an HTTP 400 with the `invalid_grant` OAuth error."
  [cause]
  (let [{:keys [type code response-status response-body]} (ex-data cause)]
    (when (and (= :internal type)
               (= :unable-to-fetch-access-token code)
               (= 400 response-status)
               (= "invalid_grant" (token-endpoint-error {:body response-body})))
      (d/without-nils
       {:error "oidc-retry"
        :code code
        :reason "invalid-grant"
        :response-status response-status
        :error-description (some->> (token-endpoint-error-description {:body response-body})
                                    str
                                    (take 200)
                                    (str/join))}))))

(defn- log-rejection
  [hint rejection]
  (l/wrn :hint hint
         :code (:code rejection)
         :reason (:reason rejection)
         :provider (:provider rejection)
         :organization-id (:organization-id rejection)
         :response-status (:response-status rejection)
         :error-description (:error-description rejection)))

(defn- organization-sso-callback-handler
  "Handle the organization-SSO branch of the OIDC callback: state carries
  :dest-url — exchange the authorization code with the OIDC provider to
  verify authentication actually occurred, then redirect back to dest-url.

  The state also carries the :profile-id that started the flow: only that
  session is granted the organization SSO entry, so a state prepared by
  someone else cannot mark the session of the one who completes it."
  [cfg request state code]
  (let [dest-url (trusted-dest-url (:dest-url state))]
    (try
      (let [organization-id (:organization-id state)
            sso             (nitrate/call cfg :get-organization-sso {:organization-id organization-id})
            provider        (prepare-organization-sso-provider cfg sso)
            _info           (get-info cfg provider state code)
            session         (session/get-session request)
            exp             (ct/in-future {:hours 4})
            ;; A state minted before the profile claim existed never
            ;; matches, and neither does the session of another profile.
            same-profile?   (and (some? session)
                                 (some? (:profile-id state))
                                 (= (:profile-id state) (:profile-id session)))]
        (if (and (some? session) (not same-profile?))
          (submit-organization-sso-auth-event
           cfg request (:profile-id session) organization-id "organization-sso-auth-failed"
           :failure-reason "session-mismatch")
          (do
            (when (and session organization-id)
              (let [props (-> (or (:props session) {})
                              (update :sso assoc organization-id exp))]
                (session/update-session (::session/manager cfg) (assoc session :props props))
                (submit-organization-sso-auth-event
                 cfg request (:profile-id session) organization-id "organization-sso-token-issued")))
            (submit-organization-sso-auth-event
             cfg request (:profile-id session) organization-id "organization-sso-auth-succeeded")))
        (redirect-response (or dest-url (public-uri-base))))
      (catch Throwable cause
        (let [rejection (some-> (token-rejection cause)
                                (assoc :provider (:provider state)
                                       :organization-id (:organization-id state)))]
          (binding [l/*context* (callback-log-context request)]
            (if rejection
              (log-rejection "organization sso callback rejected" rejection)
              (let [props (failure-log-props cause)]
                (l/err :hint "unexpected error on organization sso callback"
                       :organization-id (:organization-id state)
                       :cause (:cause props)
                       :code (:code props)
                       :response-status (:response-status props)
                       :exception (:exception props)
                       :oauth-error (:oauth-error props))))))
        (submit-organization-sso-auth-failed-event
         cfg request (some-> (session/get-session request) :profile-id)
         (:organization-id state) cause)
        (let [organization-id   (:organization-id state)
              organization-name (:name (nitrate/call cfg :get-organization-summary {:organization-id organization-id}))]
          (redirect-with-organization-sso-error
           {:dest-url (or dest-url (public-uri-base))
            :organization-id organization-id
            :organization-name organization-name}))))))

(def oidc-provider-types
  "Backends authenticating through an OIDC-compatible provider.
  Only these backends take the SSO registration gate."
  #{"oidc" "google" "github" "gitlab"})

(defn sso-registration-allowed?
  "SSO registration is allowed when public registration or explicit
  OIDC registration is enabled. Shared by the callback gate and the
  `register-profile` token gate — keep one definition."
  []
  (or (contains? cf/flags :registration)
      (contains? cf/flags :oidc-registration)))

(defn- valid-invitation-for?
  "Returns true when `invitation-token` is a verifiable
  `:team-invitation` JWT issued for `email`. Never throws: a garbage
  token means there is no valid invitation."
  [cfg invitation-token email]
  (try
    (boolean
     (when (and (some? invitation-token) (some? email))
       (let [invitation (tokens/verify cfg {:token invitation-token :iss :team-invitation})]
         (= (profile/clean-email (:member-email invitation))
            (profile/clean-email email)))))
    (catch Throwable _ false)))

(defn- parse-state
  "Verifies the OIDC state token once. Returns `[state failure]` where
  exactly one of the two is non-nil: the decoded claims on success, or the
  verification error when the token is missing, invalid or expired."
  [cfg params]
  (if-let [token (:state params)]
    (try
      [(tokens/verify cfg {:token token :iss "oidc"}) nil]
      (catch Throwable cause
        [nil cause]))
    [nil (ex-info "missing oidc state"
                  {:type :validation
                   :code :invalid-token
                   :reason :missing-state})]))

(defn- handle-oidc-callback
  [cfg {:keys [params] :as request} state failure]
  (if-let [error (get params :error)]
    (do
      (submit-organization-sso-oauth-failed-event cfg request (:state params) error)
      (redirect-with-error "unable-to-auth" error))
    (try
      (when (some? failure)
        (throw failure))

      (let [code (get params :code)]

        ;; Organization SSO flow: state carries :dest-url — exchange the authorization
        ;; code with the OIDC provider to verify authentication actually occurred.
        (if (:dest-url state)
          (organization-sso-callback-handler cfg request state code)

          (let [provider (resolve-provider cfg state)
                info     (get-info cfg provider state code)
                profile  (get-profile cfg (:email info))]

            (cond
              (not (provider-allows-email? provider (:email info)))
              (redirect-with-error "email-domain-not-allowed")

              (not profile)
              (cond
                (and (email.blacklist/enabled? cfg)
                     (email.blacklist/contains? cfg (:email info)))
                (redirect-with-error "email-domain-not-allowed")

                (and (email.whitelist/enabled? cfg)
                     (not (email.whitelist/contains? cfg (:email info))))
                (redirect-with-error "email-domain-not-allowed")

                :else
                (if (or (sso-registration-allowed?)
                        (valid-invitation-for? cfg (:invitation-token info) (:email info)))
                  (redirect-to-register cfg info provider)
                  (redirect-with-error "registration-disabled")))

              (:is-blocked profile)
              (redirect-with-error "profile-blocked")

              (not (or (= (:auth-backend profile) (:type provider))
                       (profile-has-provider-props? provider profile)
                       (provider-has-email-verified? provider info)))
              (redirect-with-error "auth-provider-not-allowed")

              (not (:is-active profile))
              (let [info (assoc info :profile-id (:id profile))]
                (redirect-to-register cfg info provider))

              :else
              (let [sxf     (session/create-fn cfg profile info)
                    ;; The session token is always an :auth one; the
                    ;; invitation token, when present, travels inside its
                    ;; claims so the frontend goes through the regular
                    ;; token verification path and then `logged-in`.
                    token   (tokens/generate cfg
                                             {:iss :auth
                                              :exp (ct/in-future "15m")
                                              :profile-id (:id profile)
                                              :invitation-token (:invitation-token info)})

                    ;; If proceed, update profile on the database
                    profile (update-profile-with-info cfg profile info)

                    props   (audit/profile->props profile)
                    context (d/without-nils {:external-session-id (:external-session-id info)})]

                (audit/submit cfg {:type "action"
                                   :name "login-with-oidc"
                                   :profile-id (:id profile)
                                   :ip-addr (inet/parse-request request)
                                   :props props
                                   :context context})

                (->> (redirect-to-verify-token token)
                     (sxf request)))))))

      (catch Throwable cause
        (let [rejection (or (state-rejection failure) (token-rejection cause))
              rejection (cond-> rejection
                          (and rejection (some? state))
                          (assoc :provider (:provider state)))]
          (binding [l/*context* (callback-log-context request)]
            (if rejection
              (do
                (log-rejection "oidc callback rejected" rejection)
                (redirect-with-error (:error rejection)))
              (let [props (failure-log-props cause)]
                (if (= :unable-to-retrieve-user-info (:code props))
                  (l/wrn :hint "error on process oidc callback"
                         :cause (:cause props)
                         :code (:code props)
                         :response-status (:response-status props)
                         :provider (:provider state)
                         :exception (:exception props)
                         :oauth-error (:oauth-error props))
                  (l/err :hint "error on process oidc callback"
                         :cause (:cause props)
                         :code (:code props)
                         :response-status (:response-status props)
                         :provider (:provider state)
                         :exception (:exception props)
                         :oauth-error (:oauth-error props)))
                (redirect-with-error "unable-to-auth")))))))))

(defn- callback-handler
  "Callback entrypoint. The IdP redirect is a browser navigation that
  normally carries no Origin, so the http trusted-origin middleware
  cannot help here; re-apply the trusted origin stored in the signed
  state for the whole callback (token exchange redirect_uri and every
  redirect target)."
  [cfg {:keys [params] :as request}]
  (let [[state failure] (parse-state cfg params)]
    (binding [cf/config (cf/with-public-origin (:origin state) cf/config)]
      (handle-oidc-callback cfg request state failure))))

(def ^:private schema:routes-params
  [:map
   ::session/manager
   ::http/client
   ::setup/props
   ::db/pool
   [:app.nitrate/client [:maybe :map]]
   [::providers schema:providers]])

(defmethod ig/assert-key ::routes
  [_ params]
  (assert (sm/check schema:routes-params params)))

(defmethod ig/init-key ::routes
  [_ cfg]
  (let [cfg (update cfg ::providers d/without-nils)]
    ["/api/auth/oidc" {:middleware [[session/authz cfg]]}
     [""
      {:handler (partial auth-handler cfg)
       :allowed-methods #{:post}}]
     ["/callback"
      {:handler (partial callback-handler cfg)
       :allowed-methods #{:get}}]]))
