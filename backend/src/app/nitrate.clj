;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.nitrate
  "Module that make calls to the external nitrate aplication"
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.json :as json]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.time :as ct]
   [app.common.types.organization :as cto
    :refer [schema:nitrate-sso schema:nitrate-sso-exceptions]]
   [app.config :as cf]
   [app.http.client :as http]
   [app.http.session :as session]
   [app.rpc :as-alias rpc]
   [app.setup :as-alias setup]
   [app.util.cache :as cache]
   [clojure.core :as c]
   [clojure.string :as str]
   [integrant.core :as ig])
  (:import
   java.lang.Thread$Builder
   java.util.concurrent.ExecutionException
   java.util.concurrent.FutureTask
   java.util.concurrent.TimeoutException
   java.util.concurrent.TimeUnit))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- generate-nitrate-uri
  "Joins relative path segments to the Nitrate backend URI.
   Segments must not start with `/`"
  [& segments]
  (apply cf/join-uri (cf/get :admin-console-uri) segments))

(defn- generate-public-uri
  "Joins relative path segments to the public backend URI.
   Segments must not start with `/`"
  [& segments]
  (apply cf/get-public-uri segments))

(defn- now-nanos
  "The monotonic clock that measures the time budget of Nitrate calls."
  []
  (System/nanoTime))

(defn with-request-budget
  "Returns `cfg` with one time budget for every Nitrate call made with it:
  the calls, their retries and the wait for each response share the
  default request timeout of the HTTP client, measured on a monotonic
  clock. A call that finds the budget spent fails as :nitrate-unavailable."
  [cfg]
  (assoc cfg ::deadline (+ (now-nanos)
                           (* http/default-request-timeout 1000000))))

(defn- get-remaining-ms
  "The milliseconds left until `deadline`, a value of `now-nanos`."
  [deadline]
  (quot (- deadline (now-nanos)) 1000000))

(defn- run-within
  "Runs `f` on a virtual thread and returns its result, waiting at most
  `ms` milliseconds. When the time runs out, the thread is interrupted,
  which cancels the HTTP exchange in flight, and the call fails as
  :nitrate-unavailable. When the caller is interrupted while it waits, as
  an outer `run-within` does when its own time runs out, the thread of `f`
  is interrupted too, and the interrupt is kept for the caller."
  [f ms]
  ;; px/invoke cancels a CompletableFuture, which does not interrupt its task.
  (let [task (FutureTask. ^Callable f)]
    (.start ^Thread$Builder (Thread/ofVirtual) ^Runnable task)
    (try
      (.get task (long ms) TimeUnit/MILLISECONDS)
      (catch TimeoutException _
        (.cancel task true)
        (ex/raise :type :nitrate-unavailable
                  :hint "nitrate did not answer within the time budget"))
      (catch InterruptedException cause
        (.cancel task true)
        (.interrupt (Thread/currentThread))
        (throw cause))
      (catch ExecutionException cause
        (throw (or (ex-cause cause) cause))))))

(defn- request-builder
  "Builds the function that sends one request to Nitrate. With a
  `deadline`, each attempt waits for the whole response at most the time
  left until it."
  [cfg method uri shared-key profile-id request-params deadline]
  (let [request      (cond-> {:method method
                              :headers {"content-type" "application/json"
                                        "accept" "application/json"
                                        "x-shared-key" shared-key
                                        "x-profile-id" (str profile-id)}
                              :uri uri
                              :version :http1.1}
                       (= method :post) (assoc :body (json/encode request-params :key-fn json/write-camel-key)))
        send-request (fn [request]
                       (http/req cfg request {:skip-ssrf-check? true}))]
    (if (some? deadline)
      (fn []
        (let [ms (max 1 (get-remaining-ms deadline))]
          (run-within #(send-request (assoc request :timeout ms)) ms)))
      (fn []
        (send-request request)))))

(defn- check-budget
  "Fails as :nitrate-unavailable when no time is left until `deadline`."
  [deadline uri]
  (when (and (some? deadline)
             (not (pos? (get-remaining-ms deadline))))
    (l/wrn :hint "nitrate request ran out of its time budget" :uri uri)
    (ex/raise :type :nitrate-unavailable
              :hint (str "nitrate did not answer within the time budget at " uri))))

(defn- with-retries
  [handler max-retries deadline uri]
  (fn []
    (loop [attempt 1]
      ;; A retry only starts while the budget of the request lasts
      (check-budget deadline uri)
      (let [result (try
                     (handler)
                     (catch Exception e
                       (if (< attempt max-retries)
                         ::retry
                         (do
                           ;; TODO Error handling
                           (l/error :hint "request fail after multiple retries" :cause e)
                           nil))))]
        (if (= result ::retry)
          (recur (inc attempt))
          result)))))

(defn- absent-response?
  "True when the body of `response` is the JSON error `absent-error`, the
  one a Nitrate endpoint answers when what it looks up does not exist."
  [response absent-error]
  (try
    (= absent-error
       (-> response :body (json/decode :key-fn json/read-kebab-key) :error))
    (catch Throwable _
      false)))

(defn- with-validate [handler uri schema & {:keys [throw-on-error? absent-error expected-status]}]
  (fn []
    (let [response (handler)
          status (:status response)]
      (cond
        (nil? status)
        (do
          (l/error :hint "couldn't do the nitrate request, it is probably down"
                   :uri uri)
          (ex/raise :type :nitrate-unavailable
                    :hint (str "nitrate is unreachable at " uri)))

        (>= status 500)
        ;; Nitrate is up enough to answer (or the proxy is) but the
        ;; service itself is failing; treat as unavailable so callers
        ;; surface the static error page.
        (do
          (l/error :hint "nitrate request failed with server error status"
                   :uri uri
                   :status status
                   :body (:body response))
          (ex/raise :type :nitrate-unavailable
                    :status status
                    :hint (str "nitrate is unavailable, HTTP " status " at " uri)))

        ;; The 404 that the endpoint answers when what it looks up does not
        ;; exist: a confirmed absence, unlike a 404 of any other origin
        (and (= status 404)
             (some? absent-error)
             (absent-response? response absent-error))
        ::absent

        (and expected-status (not= status expected-status))
        (ex/raise :type :nitrate-unavailable
                  :status status
                  :hint (str "unexpected nitrate response at " uri))

        (>= status 400)
        ;; For client error status codes (4xx), fail immediately without validation
        (do
          (when (not= status 404) ;; Don't need to log 404
            (l/error :hint "nitrate request failed with error status"
                     :uri uri
                     :status status
                     :body (:body response)))
          (if throw-on-error?
            (ex/raise :type :nitrate-http-error
                      :status status
                      :hint (str "nitrate HTTP " status " at " uri))
            nil))
        ;; A 2xx with no expected body is success: 204 by contract, and any
        ;; other 2xx for the methods that never return a body. Building a
        ;; coercer from a nil schema throws before the try below can catch it.
        (and (<= 200 status 299)
             (or (= status 204) (nil? schema)))
        nil
        ;; A redirect is a configuration error (a proxy normalising the url,
        ;; a trailing slash, an auth hop), never a success: raise a typed
        ;; error so the caller does not read it as an empty or confirmed
        ;; response. This sits outside `with-retries` on purpose.
        (<= 300 status 399)
        (do
          (l/error :hint "nitrate request was redirected" :uri uri :status status)
          (ex/raise :type :nitrate-http-error
                    :status status
                    :hint (str "nitrate redirected, HTTP " status " at " uri)))
        :else ;; For success status codes, validate the response
        (let [coercer-http (sm/coercer schema
                                       :type :validation
                                       :hint (str "invalid data received calling " uri))
              data (-> response :body (json/decode :key-fn json/read-kebab-key))]
          (try
            (coercer-http data)
            (catch Exception e
              ;; TODO Error handling
              (l/error :hint "error validating json response" :cause e)
              nil)))))))

(defn- request-to-nitrate
  [cfg method uri schema {:keys [::rpc/profile-id ::deadline request-params throw-on-error? absent-error expected-status] :as params}]
  (let [shared-key     (-> cfg ::setup/shared-keys :admin-console)
        full-http-call (-> (request-builder cfg method uri shared-key profile-id request-params deadline)
                           (with-retries 3 deadline uri)
                           (with-validate uri schema
                             :throw-on-error? throw-on-error?
                             :absent-error absent-error
                             :expected-status expected-status))]
    (full-http-call)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; API
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn call
  "Calls the Nitrate client `method` with `params`. A `cfg` built with
  `with-request-budget` passes its time budget on to the call."
  [cfg method params]
  (when (contains? cf/flags :admin-console)
    (let [uri (cf/get :admin-console-uri)]
      (if (nil? uri)
        (ex/raise :type :nitrate-not-configured
                  :hint "admin console is not configured; refer to the documentation to complete the setup")
        (let [client   (get cfg ::client)
              method   (get client method)
              deadline (get cfg ::deadline)]
          (method (cond-> params
                    (some? deadline) (assoc ::deadline deadline))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private schema:organization-summary
  [:map
   [:id ::sm/uuid]
   [:name ::sm/text]
   [:owner-id ::sm/uuid]
   [:logo-id {:optional true} [:maybe ::sm/uuid]]
   [:avatar-bg-url {:optional true} [:maybe ::sm/uri]]
   [:sso-active {:optional true} [:maybe ::sm/boolean]]
   [:teams
    [:vector
     [:map
      [:id ::sm/uuid]
      [:is-your-penpot :boolean]]]]])

;; TODO Unify with schemas on backend/src/app/http/management.clj
(def ^:private schema:timestamp
  (sm/type-schema
   {:type ::timestamp
    :pred ct/inst?
    :type-properties
    {:title "inst"
     :description "The same as :app.common.time/inst but encodes to epoch"
     :error/message "should be an instant"
     :gen/gen (->> (sg/small-int)
                   (sg/fmap (fn [v] (ct/inst v))))
     :decode/string ct/inst
     :encode/string inst-ms
     :decode/json ct/inst
     :encode/json inst-ms}}))

(def ^:private schema:profile-organization
  [:map
   [:is-member :boolean]
   [:organization-id {:optional true} [:maybe ::sm/uuid]]
   [:default-team-id {:optional true} [:maybe ::sm/uuid]]
   [:created-at {:optional true} [:maybe schema:timestamp]]])

(def ^:private schema:subscription
  [:map {:title "Subscription"}
   [:id ::sm/text]
   [:customer-id ::sm/text]
   [:type [:enum
           "unlimited"
           "professional"
           "enterprise"
           "nitrate"]]
   [:status [:enum
             "active"
             "canceled"
             "incomplete"
             "incomplete_expired"
             "past_due"
             "paused"
             "trialing"
             "unpaid"]]

   [:billing-period [:enum
                     "month"
                     "day"
                     "week"
                     "year"]]
   [:manual :boolean]
   [:quantity :int]
   [:description [:maybe ::sm/text]]
   [:created-at schema:timestamp]
   [:start-date [:maybe schema:timestamp]]
   [:ended-at [:maybe schema:timestamp]]
   [:trial-end [:maybe schema:timestamp]]
   [:trial-start [:maybe schema:timestamp]]
   [:cancel-at [:maybe schema:timestamp]]
   [:canceled-at [:maybe schema:timestamp]]
   [:current-period-end [:maybe schema:timestamp]]
   [:current-period-start [:maybe schema:timestamp]]
   [:cancel-at-period-end :boolean]

   [:cancellation-details
    [:map {:title "CancellationDetails"}
     [:comment [:maybe ::sm/text]]
     [:reason [:maybe ::sm/text]]
     [:feedback [:maybe
                 [:enum
                  "customer_service"
                  "low_quality"
                  "missing_features"
                  "other"
                  "switched_service"
                  "too_complex"
                  "too_expensive"
                  "unused"]]]]]])

(def ^:private schema:connectivity
  [:map
   [:licenses ::sm/boolean]])

(defn- get-team-organization-api
  [cfg {:keys [team-id] :as params}]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri "api/teams/" team-id)
                      cto/schema:team-with-organization params))

(defn- get-teams-organizations-api
  [cfg {:keys [team-ids] :as params}]
  (let [params (assoc params :request-params {:team-ids team-ids})]
    (request-to-nitrate cfg :post
                        (generate-nitrate-uri "api/teams/organizations")
                        [:vector cto/schema:team-with-organization]
                        params)))

(defn- get-organization-membership-api
  [cfg {:keys [profile-id organization-id] :as params}]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri
                       "api/organizations/"
                       (str organization-id "/")
                       "members/"
                       profile-id)
                      schema:profile-organization
                      (cond-> params
                        (::strict params) (assoc :expected-status 200
                                                 :absent-error "Organization not found"))))

(defn- get-organization-membership-by-team-api
  [cfg {:keys [profile-id team-id] :as params}]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri
                       "api/teams/"
                       (str team-id "/")
                       "users/"
                       profile-id)
                      schema:profile-organization params))

(defn- get-organization-summary-api
  [cfg {:keys [organization-id] :as params}]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri
                       "api/organizations/"
                       (str organization-id "/")
                       "summary")
                      schema:organization-summary
                      (cond-> params
                        (::strict params) (assoc :expected-status 200
                                                 :absent-error "Organization not found"))))

(defn- get-owned-organizations-api
  [cfg {:keys [profile-id] :as params}]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri
                       "api/users/"
                       (str profile-id "/")
                       "owned-organizations")
                      [:vector schema:organization-summary]
                      params))

(def ^:private schema:organization-summary-counts
  [:map
   [:id ::sm/uuid]
   [:name ::sm/text]
   [:slug ::sm/text]
   [:team-count ::sm/int]
   [:member-count ::sm/int]
   [:avatar-bg-url {:optional true} [:maybe ::sm/uri]]
   [:logo-id {:optional true} [:maybe ::sm/uuid]]])

(defn- get-owned-organizations-summary-api
  [cfg {:keys [profile-id] :as params}]
  (let [organizations (request-to-nitrate cfg :get
                                          (generate-nitrate-uri
                                           "api/users/"
                                           (str profile-id "/")
                                           "owned-organizations-summary")
                                          [:vector schema:organization-summary-counts]
                                          params)]
    (mapv (fn [organization]
            (if-let [logo-id (:logo-id organization)]
              (assoc organization :custom-photo (generate-public-uri "assets/by-id/" logo-id))
              organization))
          organizations)))

(defn- cleanup-deleted-penpot-user-api
  [cfg {:keys [profile-id] :as params}]
  (request-to-nitrate cfg :post
                      (generate-nitrate-uri
                       "api/users/"
                       (str profile-id "/")
                       "cleanup-after-deletion")
                      nil params))

(defn- set-team-organization-api
  [cfg {:keys [organization-id team-id is-default] :as params}]
  (let [params (assoc params :request-params {:team-id team-id
                                              :is-your-penpot (true? is-default)})
        team (request-to-nitrate cfg :post
                                 (generate-nitrate-uri
                                  "api/organizations/"
                                  (str organization-id "/")
                                  "add-team")
                                 cto/schema:team-with-organization params)
        custom-photo (when-let [logo-id (dm/get-in team [:organization :logo-id])]
                       (generate-public-uri "assets/by-id/" logo-id))]
    (cond-> team
      custom-photo
      (assoc-in [:organization :custom-photo] custom-photo))))

(defn- add-profile-to-organization-api
  [cfg {:keys [profile-id organization-id team-id email role] :as params}]
  (let [request-params (cond-> {:user-id profile-id :team-id team-id}
                         (some? email) (assoc :email email)
                         (some? role) (assoc :role role))
        params (assoc params :request-params request-params)]
    (request-to-nitrate cfg :post
                        (generate-nitrate-uri
                         "api/organizations/"
                         (str organization-id "/")
                         "add-user")
                        schema:profile-organization params)))

(defn- remove-profile-from-organization-api
  [cfg {:keys [profile-id organization-id user-who-delete-member deleted-by-role] :as params}]
  (let [request-params (cond-> {:user-id profile-id}
                         (some? user-who-delete-member)
                         (assoc :user-who-delete-member user-who-delete-member)
                         (some? deleted-by-role)
                         (assoc :deleted-by-role deleted-by-role))
        params (assoc params :request-params request-params)]
    (request-to-nitrate cfg :post
                        (generate-nitrate-uri
                         "api/organizations/"
                         (str organization-id "/")
                         "remove-user")
                        nil params)))

(defn- remove-team-from-organization-api
  [cfg {:keys [team-id organization-id] :as params}]
  (let [params (assoc params :request-params {:team-id team-id})]
    (request-to-nitrate cfg :post
                        (generate-nitrate-uri
                         "api/organizations/"
                         (str organization-id "/")
                         "remove-team")
                        nil params)))

(defn- delete-team-api
  [cfg {:keys [team-id] :as params}]
  (request-to-nitrate cfg :delete
                      (generate-nitrate-uri "api/teams/" team-id)
                      nil params))

(defn- get-subscription-api
  [cfg {:keys [profile-id] :as params}]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri "api/subscriptions/" profile-id)
                      schema:subscription params))

(def ^:private schema:profile-subscription
  [:map {:title "ProfileSubscription"}
   [:profile-id ::sm/uuid]
   [:type ::sm/text]
   [:status ::sm/text]])

(defn- get-subscriptions-api
  [cfg {:keys [profile-ids] :as params}]
  (let [params (assoc params :request-params {:profile-ids profile-ids})]
    (request-to-nitrate cfg :post
                        (generate-nitrate-uri "api/subscriptions/bulk")
                        [:vector schema:profile-subscription]
                        params)))

(def ^:private schema:subscription-warning
  [:maybe
   [:map {:title "SubscriptionWarning"}
    [:type {:optional true} ::sm/text]
    [:days-from-expiry {:optional true} ::sm/int]
    [:days-until-expiry {:optional true} ::sm/int]
    [:expiration-date {:optional true} schema:timestamp]]])

(defn- get-subscription-warning-api
  [cfg {:keys [penpot-id profile-id] :as params}]
  (let [penpot-id (or penpot-id profile-id)]
    (request-to-nitrate cfg :get
                        (generate-nitrate-uri "api/subscription-warning/" penpot-id)
                        schema:subscription-warning params)))

(defn- get-connectivity-api
  [cfg params]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri "api/connectivity")
                      schema:connectivity params))

(def ^:private schema:identity
  [:map
   [:nitrate-id ::sm/text]
   [:public-key ::sm/text]])

(defn- get-identity-api
  [cfg params]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri "api/identity")
                      schema:identity params))

(def ^:private schema:redeem-result
  [:map
   [:cancel-at [:maybe schema:timestamp]]])

(defn- get-organization-permissions-api
  [cfg {:keys [organization-id] :as params}]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri
                       "api/organizations/"
                       (str organization-id "/")
                       "permissions")
                      [:map
                       [:organization-id ::sm/uuid]
                       [:owner-id ::sm/uuid]
                       [:permissions [:map-of :keyword :string]]
                       [:restrictions-met {:optional true} [:maybe [:map-of :keyword :boolean]]]
                       [:org-role {:optional true} [:maybe :string]]]
                      params))

(defn- fetch-organization-sso
  "Reads the organization-SSO config at `uri`. Without ::strict in
  `params`, a failed read answers nil. With it, as the RPC gate reads a
  policy, the answer is the config only when it is valid and says whether
  SSO is :active, and nil only when the endpoint confirms that there is
  none: a 404 whose JSON error is `absent-error`. Any other answer is
  inconclusive and fails as :nitrate-unavailable."
  [cfg uri absent-error {:keys [::strict] :as params}]
  (if-not strict
    (request-to-nitrate cfg :get uri schema:nitrate-sso params)
    (let [sso (try
                (request-to-nitrate cfg :get uri schema:nitrate-sso
                                    (assoc params
                                           :throw-on-error? true
                                           :absent-error absent-error))
                (catch Exception cause
                  (let [{:keys [type status]} (ex-data cause)]
                    (cond
                      (= :nitrate-http-error type)
                      (ex/raise :type :nitrate-unavailable
                                :status status
                                :hint (str "nitrate did not return an organization SSO policy at " uri)
                                :cause cause)

                      ;; Only the parse of a body that is not JSON fails
                      ;; without error data
                      (nil? (ex-data cause))
                      (ex/raise :type :nitrate-unavailable
                                :hint (str "nitrate answered an organization SSO policy that is not JSON at " uri)
                                :cause cause)

                      :else
                      (throw cause)))))]
      (cond
        (= ::absent sso)
        nil

        (boolean? (:active sso))
        sso

        :else
        (ex/raise :type :nitrate-unavailable
                  :hint (str "nitrate did not return a valid organization SSO policy at " uri))))))

(defn- get-organization-sso-api
  "Fetches the SSO configuration for an organization from Nitrate. The
  endpoint answers 404 with \"Organization not found\" when the
  organization has no SSO configuration or does not exist."
  [cfg {:keys [organization-id] :as params}]
  (fetch-organization-sso cfg
                          (generate-nitrate-uri
                           "api/organizations/"
                           (str organization-id "/")
                           "sso")
                          "Organization not found"
                          params))

(defn- get-organization-sso-by-team-api
  "Fetches the SSO configuration of the organization of a team from
  Nitrate. The endpoint answers 404 with \"Team not found\" when the team
  belongs to no organization with an SSO configuration."
  [cfg {:keys [team-id] :as params}]
  (fetch-organization-sso cfg
                          (generate-nitrate-uri "api/teams/" (str team-id "/") "sso")
                          "Team not found"
                          params))

(defn- get-organization-sso-exceptions-api
  "Fetches the people on an organization's SSO exceptions list from Nitrate."
  [cfg {:keys [organization-id] :as params}]
  (request-to-nitrate cfg :post
                      (generate-nitrate-uri
                       "api/organizations/"
                       (str organization-id "/")
                       "sso-exceptions")
                      schema:nitrate-sso-exceptions
                      params))

(defn- get-organization-members-api
  [cfg {:keys [organization-id] :as params}]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri
                       "api/organizations/"
                       (str organization-id "/")
                       "members-list")
                      [:vector ::sm/uuid]
                      params))

(defn- get-team-organization-viewers-api
  [cfg {:keys [team-id] :as params}]
  (request-to-nitrate cfg :get
                      (generate-nitrate-uri "api/teams/" (str team-id "/") "viewers")
                      [:vector ::sm/uuid]
                      params))

(defn- redeem-activation-code-api
  [cfg params]
  (request-to-nitrate cfg :post
                      (generate-nitrate-uri "api/activation-codes/redeem")
                      schema:redeem-result
                      (assoc params :throw-on-error? true)))

(def ^:private audit-event-keys
  [:id :name :type :profile-id :profile-email :profile-name
   :props :context :created-at :tracked-at :source :ip-addr])

(defn- ->audit-event
  [event]
  (-> (select-keys event audit-event-keys)
      (d/without-nils)))

(defn- ingest-audit-log-api
  "POST a batch of audit events to Admin Console `/api/audit-log`.
  Any 2xx is success and returns nil (the endpoint answers 204 by
  contract). 4xx raises when `:throw-on-error?` is set."
  [cfg {:keys [events] :as params}]
  (let [request-params {:events (mapv ->audit-event events)}
        params (assoc params
                      :request-params request-params
                      :throw-on-error? true)]
    (request-to-nitrate cfg :post
                        (generate-nitrate-uri "api/audit-log")
                        nil
                        params)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; INITIALIZATION
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defmethod ig/init-key ::client
  [_ cfg]
  (when (contains? cf/flags :admin-console)
    (when (nil? (cf/get :admin-console-uri))
      (l/warn :hint "admin console is not configured; nitrate calls will fail until the setup is complete"))
    {:get-team-organization               (partial get-team-organization-api cfg)
     :get-teams-organizations             (partial get-teams-organizations-api cfg)
     :set-team-organization               (partial set-team-organization-api cfg)
     :get-organization-membership         (partial get-organization-membership-api cfg)
     :get-organization-membership-by-team (partial get-organization-membership-by-team-api cfg)
     :get-organization-summary            (partial get-organization-summary-api cfg)
     :get-owned-organizations             (partial get-owned-organizations-api cfg)
     :get-owned-organizations-summary     (partial get-owned-organizations-summary-api cfg)
     :get-organization-members            (partial get-organization-members-api cfg)
     :get-team-organization-viewers       (partial get-team-organization-viewers-api cfg)
     :cleanup-deleted-penpot-user         (partial cleanup-deleted-penpot-user-api cfg)
     :add-profile-to-organization         (partial add-profile-to-organization-api cfg)
     :remove-profile-from-organization    (partial remove-profile-from-organization-api cfg)
     :get-organization-permissions        (partial get-organization-permissions-api cfg)
     :get-organization-sso-by-team        (partial get-organization-sso-by-team-api cfg)
     :get-organization-sso                (partial get-organization-sso-api cfg)
     :get-organization-sso-exceptions     (partial get-organization-sso-exceptions-api cfg)
     :delete-team                         (partial delete-team-api cfg)
     :remove-team-from-organization       (partial remove-team-from-organization-api cfg)
     :get-subscription                    (partial get-subscription-api cfg)
     :get-subscriptions                   (partial get-subscriptions-api cfg)
     :get-subscription-warning            (partial get-subscription-warning-api cfg)
     :connectivity                        (partial get-connectivity-api cfg)
     :get-identity                        (partial get-identity-api cfg)
     :redeem-activation-code              (partial redeem-activation-code-api cfg)
     :ingest-audit-log                    (partial ingest-audit-log-api cfg)}))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; UTILS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defonce ^:private team-organization-owner-cache
  ;; Short TTL: permission checks run on the read path, so we avoid an
  ;; HTTP call to nitrate per check. The organization owner of a team rarely
  ;; changes, and stale entries only grant read access for a few seconds.
  (cache/create :expire "30s" :max-size 2048))

(defn- nitrate-client?
  "True when `cfg` is a config map carrying the nitrate client (i.e. not
  a raw db connection/pool passed by an internal caller)."
  [cfg]
  (and (map? cfg) (some? (get cfg ::client))))

(def ^:private cache-miss ::no-organization-owner)

(defn- get-team-organization-owner-id
  "Returns the organization owner-id for `team-id`, or nil. Cached
  briefly, including negative results (teams with no organization) so
  repeated unauthorized probes don't each hit nitrate.

  A caller that loads a team waits for a load of the same team that
  another caller has in flight. With the time budget of
  `with-request-budget`, that wait ends with the budget, and the call
  fails as :nitrate-unavailable, as its own lookup would."
  [cfg team-id]
  (let [deadline (get cfg ::deadline)
        get-id   (fn []
                   (cache/get team-organization-owner-cache team-id
                              (fn [team-id]
                                (let [team-with-organization (call cfg :get-team-organization {:team-id team-id})]
                                  (or (get-in team-with-organization [:organization :owner-id])
                                      cache-miss)))))
        owner-id (or (cache/get team-organization-owner-cache team-id)
                     (if (some? deadline)
                       (run-within (bound-fn* get-id) (max 1 (get-remaining-ms deadline)))
                       (get-id)))]
    (when-not (= owner-id cache-miss)
      owner-id)))

(defn organization-owner-of-team?
  "True if `profile-id` is the owner of the organization that owns
  `team-id`. Used to grant non-member organization owners read-only access to the
  teams of their organizations. `cfg` must be a config map with the
  nitrate client; raw db connections/pools yield false so internal
  callers are unaffected. Returns false when the :nitrate flag is off."
  [cfg profile-id team-id]
  (boolean
   (when (and (contains? cf/flags :admin-console)
              (nitrate-client? cfg)
              (some? team-id)
              (some? profile-id))
     (= profile-id (get-team-organization-owner-id cfg team-id)))))

(defn- get-organization-sso
  "Fetches the organization-SSO config for the given organization, or for the
  organization of the given team, as Nitrate reports it to `profile-id`.
  With `strict`, the read of `fetch-organization-sso` that only answers
  a valid config or a confirmed absence."
  ([cfg organization-id team-id profile-id]
   (get-organization-sso cfg organization-id team-id profile-id false))
  ([cfg organization-id team-id profile-id strict]
   (let [params (cond-> {::rpc/profile-id profile-id}
                  strict (assoc ::strict true))]
     (if organization-id
       (call cfg :get-organization-sso (assoc params :organization-id organization-id))
       (call cfg :get-organization-sso-by-team (assoc params :team-id team-id))))))

(defn- sso->policy
  "Keeps the facts of an organization-SSO config that decide whether a
  request may go on, and none of the provider's credentials."
  [sso]
  {:organization-id (:organization-id sso)
   :active          (boolean (:active sso))
   :has-issuer      (not (str/blank? (:issuer sso)))
   :exempt          (true? (:exempt sso))})

(defn get-sso-policy
  "Fetches the organization-SSO policy that applies to `profile-id` in the
  given organization, or in the organization of the given team. It holds
  :organization-id, whether SSO is :active, :has-issuer, whether the
  config names an issuer, and whether the profile is :exempt as one of
  the organization's SSO exceptions. It depends on the profile, not on how
  it authenticated, so it can be decided again for each request with
  `authorize-sso-policy`.

  Only a valid config, or the absence of one that the endpoint confirms,
  makes a policy; an absent one is inactive. Any other answer, a config
  that does not say whether SSO is :active included, fails as
  :nitrate-unavailable."
  [cfg organization-id team-id profile-id]
  (let [sso (get-organization-sso cfg organization-id team-id profile-id true)]
    (when (and organization-id sso (not= organization-id (:organization-id sso)))
      (ex/raise :type :nitrate-unavailable
                :hint "organization SSO policy identifies a different organization"))
    (sso->policy sso)))

(defn- sso-session-granted?
  "True when `session` holds an SSO grant for `organization-id` that has not
  expired yet."
  [session organization-id]
  (let [exp (get-in session [:props :sso organization-id])]
    (and (ct/inst? exp)
         (ct/is-after? exp (ct/now)))))

(defn authorize-sso-policy
  "Decides whether a request may go on under an organization-SSO `policy`
  (see `get-sso-policy`). `session` is the session that authenticated the
  request, or nil when an access token did: only that session's unexpired
  grant for the organization counts. Returns a map with :authorized, plus
  :exception true when only the organization's SSO exceptions list
  authorized the request."
  [{:keys [organization-id active has-issuer exempt]} session]
  (cond
    (or (not active)
        (and has-issuer (sso-session-granted? session organization-id)))
    {:authorized true}

    exempt
    {:authorized true :exception true}

    :else
    {:authorized false}))

(defn sso-session-authorized?
  "Fetches the organization-SSO config for the given organization or team and checks
  whether the HTTP request has a valid session entry for it. Returns a map
  with :authorized and :sso keys, plus :exception true when only the
  organization's SSO exceptions list authorized the request.

  `profile-id` is the authenticated profile, whether a session or an access
  token authenticated the request. It goes with the lookup, so Nitrate can
  report it as exempt when it is on the organization's SSO exceptions list. An
  exempt profile is authorized without an SSO session entry."
  [cfg organization-id team-id profile-id request]
  (let [sso (get-organization-sso cfg organization-id team-id profile-id)]
    (-> (sso->policy sso)
        (authorize-sso-policy (session/get-session request))
        (assoc :sso sso))))

(defn add-nitrate-licence-to-profile
  "Enriches a profile map with subscription information from Nitrate.
  Adds a :subscription field containing the user's license details.
  Returns the original profile unchanged if the request fails for a reason
  other than Nitrate being unreachable or unconfigured. When Nitrate is
  unreachable or unconfigured the exception propagates so the request is rejected."
  [cfg profile]
  (try
    (let [subscription (call cfg :get-subscription {:profile-id (:id profile)})]
      (assoc profile :subscription subscription))
    (catch Throwable cause
      (if (contains? #{:nitrate-unavailable :nitrate-not-configured} (-> cause ex-data :type))
        (throw cause)
        (do
          (l/error :hint "failed to get nitrate licence"
                   :profile-id (:id profile)
                   :cause cause)
          profile)))))

(defn- apply-organization-info-to-team
  [team team-with-organization]
  (let [organization (:organization team-with-organization)]
    (if (some? organization)
      (-> (cto/apply-organization team (assoc organization :custom-photo
                                              (when-let [logo-id (:logo-id organization)]
                                                (generate-public-uri "assets/by-id/" logo-id))))
          (assoc :is-default (or (:is-default team) (true? (:is-your-penpot team-with-organization)))))
      team)))

(defn add-organization-info-to-team
  "Enriches a team map with organization information from Nitrate.
  Returns the original team unchanged if the request fails or organization data is nil.
  Propagates `:nitrate-unavailable` so the request is rejected when Nitrate is unreachable."
  [cfg team params]
  (try
    (let [params                 (assoc (or params {}) :team-id (:id team))
          team-with-organization (call cfg :get-team-organization params)]
      (apply-organization-info-to-team team team-with-organization))
    (catch Throwable cause
      (if (= :nitrate-unavailable (-> cause ex-data :type))
        (throw cause)
        (do
          (l/error :hint "failed to get team organization info"
                   :team-id (:id team)
                   :cause cause)
          team)))))

(defn add-organization-info-to-team-strict
  "Like `add-organization-info-to-team`, but fails closed for authorization
  checks: the team is returned unchanged only when Nitrate answers 404 (the
  team belongs to no organization). Any other failure, including a 4xx or an
  invalid response body, raises instead of looking like a team without an
  organization."
  [cfg team params]
  (let [params (assoc (or params {})
                      :team-id (:id team)
                      :throw-on-error? true)
        team-with-organization
        (try
          (call cfg :get-team-organization params)
          (catch Throwable cause
            (let [{:keys [type status]} (ex-data cause)]
              (if (and (= :nitrate-http-error type) (= 404 status))
                ::no-organization
                (throw cause)))))]
    (cond
      (= ::no-organization team-with-organization)
      team

      (nil? team-with-organization)
      (ex/raise :type :nitrate-unavailable
                :hint "nitrate did not return a valid team organization response")

      :else
      (apply-organization-info-to-team team team-with-organization))))

(defn get-team-organization-viewer-ids
  "The ids of the profiles that are Viewers in the organization of the
  team: they can only be viewers in it. Empty when the team belongs to no
  organization. Only to show information: a failed lookup is logged and
  answers no Viewers. Checks use `get-team-organization-viewer-ids-strict`."
  [cfg team-id]
  (try
    (into #{} (call cfg :get-team-organization-viewers {:team-id team-id}))
    (catch Throwable cause
      (l/error :hint "failed to get team organization viewers"
               :team-id team-id
               :cause cause)
      #{})))

(defn get-team-organization-viewer-ids-strict
  "Like `get-team-organization-viewer-ids`, but fails closed: any failed
  lookup raises instead of looking like a team without Viewers."
  [cfg team-id]
  (if (contains? cf/flags :admin-console)
    (let [viewer-ids (call cfg :get-team-organization-viewers {:team-id team-id
                                                               :throw-on-error? true})]
      (when (nil? viewer-ids)
        (ex/raise :type :nitrate-unavailable
                  :hint "nitrate did not return a valid team viewers response"))
      (into #{} viewer-ids))
    #{}))

(defn add-organization-info-to-teams
  "Enriches teams with organization information using one batched Nitrate request.
  Teams absent from the Nitrate response are returned unchanged.
  Rejects the request when Nitrate does not return a valid batch response."
  [cfg teams params]
  (let [request-params          (assoc (or params {}) :team-ids (mapv :id teams))
        teams-with-organization (call cfg :get-teams-organizations request-params)]
    (when (nil? teams-with-organization)
      (ex/raise :type :nitrate-unavailable
                :hint "nitrate did not return a valid teams organization response"))
    (let [organizations-by-team (into {} (map (juxt :id identity)) teams-with-organization)]
      (mapv (fn [{:keys [id] :as team}]
              (if-let [team-with-organization (get organizations-by-team id)]
                (apply-organization-info-to-team team team-with-organization)
                team))
            teams))))

(def ^:private valid-licence-statuses
  "The statuses `app.main.data.nitrate/is-valid-license?` accepts on the
  frontend."
  #{"active" "past_due" "trialing"})

(defn- get-valid-licence-statuses
  "Returns a map of profile id to the status of its valid Nitrate licence.
  Returns an empty map when Nitrate does not answer: the licences of team
  owners only decide which plan a team shows."
  [cfg profile-ids params]
  (try
    (let [params        (assoc (or params {}) :profile-ids (vec profile-ids))
          subscriptions (call cfg :get-subscriptions params)]
      (into {}
            (comp (filter #(contains? valid-licence-statuses (:status %)))
                  (map (juxt :profile-id :status)))
            subscriptions))
    (catch Throwable cause
      (l/wrn :hint "failed to get team owner licences"
             :cause cause)
      {})))

(defn add-owner-licence-to-teams
  "Sets type \"nitrate\" in the `:subscription` of each team outside an
  organization whose owner has a valid Nitrate licence, so every member
  sees the plan of the owner, not only the owner. The database only knows
  the Stripe subscription of the owner, which teams keep when Nitrate does
  not answer. Teams in an organization take their plan from it."
  [cfg teams params]
  (let [owner-id  #(when (nil? (:organization %))
                     (get-in % [:subscription :owner-id]))
        owner-ids (into #{} (keep owner-id) teams)]
    (if (empty? owner-ids)
      teams
      (let [statuses (get-valid-licence-statuses cfg owner-ids params)]
        (mapv (fn [team]
                (if-let [status (get statuses (owner-id team))]
                  (update team :subscription assoc :type "nitrate" :status status)
                  team))
              teams)))))

(defn set-team-organization
  "Associates a team with an organization in Nitrate.
  Requires organization-id and is-default in params.
  Throws an exception if the request fails."
  [cfg team params]
  (let [params (assoc (or params {})
                      :team-id (:id team)
                      :organization-id (:organization-id params)
                      :is-default (:is-default params))
        result (call cfg :set-team-organization params)]
    (when (nil? result)
      (ex/raise :type :internal
                :code :failed-to-set-team-organization
                :context {:team-id (:id team)
                          :organization-id (:organization-id params)}))
    team))

(defn- organization-membership
  "The membership of `profile-id` in `organization-id`, as Nitrate reports it.
  The profile travels in the path of the Nitrate endpoint, so no acting
  profile is sent."
  [cfg profile-id organization-id]
  (call cfg :get-organization-membership {:profile-id      profile-id
                                          :organization-id organization-id}))

(defn assert-membership
  "Verifies that the user is a member of the organization.
  Raises an exception if the organization doesn't exist or the user is not a member."
  [cfg profile-id organization-id]
  (let [membership (organization-membership cfg profile-id organization-id)]
    (when-not (:organization-id membership)
      (ex/raise :type :validation
                :code :organization-does-not-exist))

    (when-not (:is-member membership)
      (ex/raise :type :validation
                :code :user-doesnt-belong-organization))
    membership))

(defn organization-access?
  "True when `profile-id` may act for `organization-id`: it is a member of
  the organization or its owner.

  The organization id reaches the backend from the client, so the flows that
  take one have to check it: without this check any authenticated profile
  could start a flow for an organization it does not belong to."
  [cfg profile-id organization-id]
  (let [membership (organization-membership cfg profile-id organization-id)]
    (if (:is-member membership)
      true
      (= (:owner-id (call cfg :get-organization-summary {:organization-id organization-id
                                                         ::rpc/profile-id profile-id}))
         profile-id))))

(defn- fetch-strict-organization-response
  [cfg method params]
  (try
    (call cfg method (assoc params ::strict true))
    (catch Exception cause
      (if (or (nil? (ex-data cause))
              (= :nitrate-http-error (:type (ex-data cause))))
        (ex/raise :type :nitrate-unavailable
                  :hint "invalid organization access response from nitrate"
                  :cause cause)
        (throw cause)))))

(defn- get-strict-organization-membership
  [cfg profile-id organization-id]
  (let [membership (fetch-strict-organization-response
                    cfg :get-organization-membership
                    {:profile-id profile-id :organization-id organization-id})]
    (cond
      (= ::absent membership) ::absent
      (or (not= organization-id (:organization-id membership))
          (not (boolean? (:is-member membership))))
      (ex/raise :type :nitrate-unavailable
                :hint "invalid organization membership response from nitrate")
      :else membership)))

(defn assert-strict-membership
  "Checks membership for RPC preparation and fails closed on inconclusive replies."
  [cfg profile-id organization-id]
  (let [membership (get-strict-organization-membership cfg profile-id organization-id)]
    (when (= ::absent membership)
      (ex/raise :type :validation :code :organization-does-not-exist))
    (when-not (:is-member membership)
      (ex/raise :type :validation :code :user-doesnt-belong-organization))
    membership))

(defn strict-organization-access?
  "Checks organization access for RPC preparation, rejecting inconclusive replies."
  [cfg profile-id organization-id]
  (let [membership (get-strict-organization-membership cfg profile-id organization-id)]
    (cond
      (= ::absent membership) false
      (:is-member membership) true
      :else
      (let [summary (fetch-strict-organization-response
                     cfg :get-organization-summary
                     {:organization-id organization-id ::rpc/profile-id profile-id})]
        (cond
          (= ::absent summary) false
          (or (not= organization-id (:id summary))
              (not (uuid? (:owner-id summary))))
          (ex/raise :type :nitrate-unavailable
                    :hint "invalid organization summary response from nitrate")
          :else (= profile-id (:owner-id summary)))))))
