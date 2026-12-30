;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-nitrate-test
  (:require
   [app.auth.oidc :as oidc]
   [app.common.exceptions :as ex]
   [app.common.json :as json]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.email :as eml]
   [app.http :as-alias http]
   [app.http.errors :as http-errors]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.msgbus :as mbus]
   [app.nitrate :as nitrate]
   [app.rpc :as rpc]
   [app.rpc.commands.nitrate]
   [app.rpc.commands.teams :as teams]
   [app.rpc.helpers :as rph]
   [app.tokens :as tokens]
   [backend-tests.helpers :as th]
   [buddy.core.codecs :as bc]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [yetti.response :as-alias yres]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Helpers
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private real-audit-submit audit/submit)

(defn- make-organization-summary
  [& {:keys [organization-id organization-name owner-id your-penpot-teams organization-teams]
      :or   {your-penpot-teams [] organization-teams []}}]
  {:id       organization-id
   :name     organization-name
   :owner-id owner-id
   :teams    (into
              (mapv (fn [id] {:id id :is-your-penpot true}) your-penpot-teams)
              (mapv (fn [id] {:id id :is-your-penpot false}) organization-teams))})

(defn- nitrate-call-mock
  "Creates a mock for nitrate/call that returns the given organization-summary for
  :get-organization-summary, a valid membership for :get-organization-membership, and nil for
  any other method."
  ([organization-summary]
   (nitrate-call-mock organization-summary nil))
  ([organization-summary remove-profile-params]
   (fn [_cfg method params]
     (case method
       :get-organization-summary organization-summary
       :get-organization-membership {:is-member true
                                     :organization-id (:id organization-summary)}
       :remove-profile-from-organization (when remove-profile-params
                                           (reset! remove-profile-params params))
       nil))))

(defn- nitrate-organization-summary-only-mock
  [organization-summary]
  (fn [_cfg method _params]
    (case method
      :get-organization-summary organization-summary
      :get-organization-membership {:is-member true
                                    :organization-id (:id organization-summary)
                                    :created-at (ct/inst "2026-07-17T12:00:00Z")}
      :get-organization-members [(:owner-id organization-summary)
                                 (uuid/random)]
      nil)))

(defn- active-sso-call-mock
  [team-id organization-id organization-owner-id]
  (fn [_cfg method params]
    (case method
      :get-team-organization
      (when (= team-id (:team-id params))
        {:id team-id
         :organization {:id organization-id
                        :owner-id organization-owner-id}})

      :get-organization-sso-by-team
      {:active true
       :issuer "https://idp.example.com"
       :organization-id organization-id}

      :get-organization-membership
      {:is-member true
       :organization-id organization-id}

      :get-organization-summary
      {:id organization-id
       :owner-id organization-owner-id
       :teams []}

      nil)))

(def ^:private test-oidc-provider
  {:id "oidc"
   :type "oidc"
   :client-id "client"
   :auth-uri "https://idp.example.com/authorize"
   :scopes ["openid"]})

(defn- active-organization-sso-call-mock
  [organization-id owner-id]
  (fn [_cfg method _params]
    (case method
      :get-organization-membership
      {:is-member false
       :organization-id organization-id}

      :get-organization-summary
      {:id organization-id
       :owner-id owner-id
       :teams []}

      :get-organization-sso
      {:active true
       :issuer "https://idp.example.com"
       :organization-id organization-id}

      nil)))

(defn- redirect-state-claims
  [redirect-uri]
  (let [state (-> (u/uri redirect-uri)
                  :query
                  u/query-string->map
                  :state)]
    (tokens/decode th/*system* state)))

(defn- dest-query
  [claims]
  (some-> (:dest-url claims)
          u/uri
          :query
          u/query-string->map))

(defn- with-active-sso
  [team-owner team organization-id config f]
  (binding [cf/flags (conj cf/flags :admin-console)]
    (with-redefs [nitrate/call
                  (active-sso-call-mock (:id team) organization-id (:id team-owner))
                  oidc/prepare-organization-sso-provider
                  (constantly test-oidc-provider)
                  oidc/submit-organization-sso-auth-started-event
                  (constantly nil)]
      (binding [cf/config (merge cf/config config)]
        (f)))))

(defn- with-active-organization-sso
  [profile organization-id config f]
  (binding [cf/flags (conj cf/flags :admin-console)]
    (with-redefs [nitrate/call
                  (active-organization-sso-call-mock organization-id (:id profile))
                  oidc/prepare-organization-sso-provider
                  (constantly test-oidc-provider)
                  oidc/submit-organization-sso-auth-started-event
                  (constantly nil)]
      (binding [cf/config (merge cf/config config)]
        (f)))))

(defn- url-with-length
  [length]
  (let [prefix "https://design.penpot.app/?x="]
    (str prefix (apply str (repeat (- length (count prefix)) "a")))))

(defn- assert-legacy-url-falls-back
  [url]
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        params          {::th/type :check-nitrate-sso
                         ::rpc/profile-id (:id team-owner)
                         :team-id (:id team)
                         :url url}]
    (with-active-sso team-owner team organization-id
      {:public-uri "https://penpot.example.com"}
      (fn []
        (let [out (th/command! params)]
          (t/is (th/success? out) url)
          (when (th/success? out)
            (let [claims (redirect-state-claims (-> out :result :redirect-uri))]
              (t/is (= "https://penpot.example.com/" (:dest-url claims)) url))))))))

(defn- assert-params-validation
  [params]
  (let [out (th/command! params)]
    (t/is (not (th/success? out)))
    (t/is (th/ex-of-code? (:error out) :params-validation))))

(defn- unauthorized-sso-mock
  "Creates a mock for nitrate/sso-session-authorized? that reports an active
  SSO the session does not satisfy. Pass nil to leave the organization out of
  the nitrate payload."
  [organization-id]
  (fn [_cfg _organization-id _team-id _profile-id _request]
    {:authorized false
     :sso (cond-> {:active true
                   :issuer "https://idp.example.com"}
            (some? organization-id)
            (assoc :organization-id organization-id))}))

(defn- sso-gate-error
  "Builds the SSO gate around a handler that must never be reached, and
  returns the exception it raises for `params`."
  [mdata params cfg]
  (let [handler (fn [_cfg _params] ::handler-called)
        wrapped (binding [cf/flags (conj cf/flags :admin-console)]
                  (#'rpc/wrap-nitrate-sso nil handler mdata))]
    (try
      (wrapped cfg (with-meta params {::http/request {}}))
      nil
      (catch Throwable cause
        cause))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Tests
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest check-nitrate-sso-skips-gate-without-team-access
  (let [team-owner       (th/create-profile* 1 {:is-active true})
        external-profile (th/create-profile* 2 {:is-active true})
        team             (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id  (uuid/random)
        params           (with-meta
                           {::th/type :check-nitrate-sso
                            ::rpc/profile-id (:id external-profile)
                            :team-id (:id team)
                            :query-string "screen=workspace&team-id=0e5f-1a2b"}
                           {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call
                    (active-sso-call-mock
                     (:id team)
                     organization-id
                     (:id team-owner))
                    oidc/build-organization-sso-auth-redirect-uri
                    (constantly "https://idp.example.com/authorize")]
        (let [out (th/command! params)]
          (t/is (th/success? out))
          ;; The reason tells the client this is a permission problem, not a
          ;; usable SSO session.
          (t/is (= {:authorized true :reason :no-team-access} (:result out))))))))

(t/deftest check-nitrate-sso-keeps-gate-for-team-member
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        redirect-uri    "https://idp.example.com/authorize"
        redirect-options (atom nil)
        started-event   (atom nil)
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id team-owner)
                           :team-id (:id team)
                           :query-string "screen=workspace&team-id=0e5f-1a2b"}
                          {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call
                    (active-sso-call-mock
                     (:id team)
                     organization-id
                     (:id team-owner))
                    oidc/build-organization-sso-auth-redirect-uri
                    (fn [_cfg _sso & options]
                      (reset! redirect-options (apply hash-map options))
                      redirect-uri)
                    oidc/submit-organization-sso-auth-started-event
                    (fn [_cfg _request profile-id received-organization-id]
                      (reset! started-event {:profile-id profile-id
                                             :organization-id received-organization-id}))]
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (t/is (= {:authorized false
                    :redirect-uri redirect-uri}
                   (:result out)))
          (t/is (= #{:query-string :organization-id :profile-id :origin} (set (keys @redirect-options))))
          (t/is (= "screen=workspace&team-id=0e5f-1a2b" (:query-string @redirect-options)))
          (t/is (= (:id team-owner) (:profile-id @redirect-options)))
          (t/is (nil? (:organization-id @redirect-options)))
          (t/is (nil? (:origin @redirect-options)))
          (t/is (= {:profile-id (:id team-owner)
                    :organization-id organization-id}
                   @started-event)))))))

(t/deftest check-nitrate-sso-passes-trusted-origin
  (let [team-owner       (th/create-profile* 1 {:is-active true})
        team             (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id  (uuid/random)
        redirect-options (atom nil)
        params           {::th/type :check-nitrate-sso
                          ::rpc/profile-id (:id team-owner)
                          :team-id (:id team)
                          :query-string "screen=workspace"}]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [cf/config (assoc cf/config
                                     :public-uri "http://localhost:3449"
                                     :trusted-origins #{"https://alt.example.com"})
                    nitrate/call
                    (active-sso-call-mock
                     (:id team)
                     organization-id
                     (:id team-owner))
                    oidc/build-organization-sso-auth-redirect-uri
                    (fn [_cfg _sso & options]
                      (reset! redirect-options (apply hash-map options))
                      "https://idp.example.com/authorize")
                    oidc/submit-organization-sso-auth-started-event
                    (constantly nil)]
        (let [out (th/command-through-middleware
                   params {:headers {"origin" "https://alt.example.com"}})]
          (t/is (th/success? out))
          (t/is (= "https://alt.example.com" (:origin @redirect-options))))))))

(t/deftest check-nitrate-sso-reports-redirect-failure
  (let [profile         (th/create-profile* 1 {:is-active true})
        organization-id (uuid/random)
        cause           (ex-info "provider unavailable" {:response-status-code 503})
        reported        (atom nil)
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id profile)
                           :organization-id organization-id
                           :query-string "screen=workspace&team-id=0e5f-1a2b"}
                          {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/sso-session-authorized? (unauthorized-sso-mock organization-id)
                    nitrate/call
                    (fn [_cfg method _params]
                      (case method
                        :get-organization-membership {:is-member true
                                                      :organization-id organization-id}
                        nil))
                    oidc/build-organization-sso-auth-redirect-uri (fn [& _] (throw cause))
                    oidc/submit-organization-sso-auth-failed-event
                    (fn [_cfg _request profile-id received-organization-id received-cause]
                      (reset! reported {:profile-id profile-id
                                        :organization-id received-organization-id
                                        :cause received-cause}))]
        (let [out (th/command! params)]
          (t/is (not (th/success? out)))
          (t/is (= {:profile-id (:id profile)
                    :organization-id organization-id
                    :cause cause}
                   @reported)))))))

(t/deftest check-nitrate-sso-keeps-gate-for-non-member-organization-owner
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        organization-owner       (th/create-profile* 2 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        redirect-uri    "https://idp.example.com/authorize"
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id organization-owner)
                           :team-id (:id team)
                           :query-string "screen=workspace&team-id=0e5f-1a2b"}
                          {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/organization-owner-of-team?
                    (fn [_cfg profile-id team-id]
                      (and (= (:id organization-owner) profile-id)
                           (= (:id team) team-id)))
                    nitrate/call
                    (active-sso-call-mock
                     (:id team)
                     organization-id
                     (:id organization-owner))
                    oidc/build-organization-sso-auth-redirect-uri
                    (constantly redirect-uri)]
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (t/is (= {:authorized false
                    :redirect-uri redirect-uri}
                   (:result out))))))))

(t/deftest check-nitrate-sso-reports-a-satisfied-gate-for-a-valid-session
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id team-owner)
                           :team-id (:id team)
                           :query-string "screen=workspace&team-id=0e5f-1a2b"}
                          {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/sso-session-authorized?
                    (fn [_cfg _organization-id _team-id _profile-id _request]
                      {:authorized true
                       :sso {:active true
                             :issuer "https://idp.example.com"
                             :organization-id organization-id}})]
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (t/is (= {:authorized true :reason :sso-satisfied} (:result out))))))))

(t/deftest check-nitrate-sso-checks-the-requesting-profile
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        checked-profile (atom nil)
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id team-owner)
                           :team-id (:id team)
                           :query-string "screen=workspace"}
                          {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/sso-session-authorized?
                    (fn [_cfg _organization-id _team-id profile-id _request]
                      (reset! checked-profile profile-id)
                      {:authorized true
                       :sso {:active true
                             :issuer "https://idp.example.com"
                             :exempt true}})]
        (t/is (th/success? (th/command! params)))
        (t/is (= (:id team-owner) @checked-profile))))))

(t/deftest check-nitrate-sso-denies-an-organization-the-profile-does-not-belong-to
  (let [profile         (th/create-profile* 1 {:is-active true})
        organization-id (uuid/random)
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id profile)
                           :organization-id organization-id
                           :query-string "screen=workspace"}
                          {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call
                    (fn [_cfg method _params]
                      (case method
                        :get-organization-membership {:is-member false
                                                      :organization-id organization-id}
                        :get-organization-summary {:id organization-id
                                                   :owner-id (uuid/random)
                                                   :teams []}
                        :get-organization-sso {:active true
                                               :issuer "https://idp.example.com"
                                               :organization-id organization-id}
                        nil))
                    oidc/build-organization-sso-auth-redirect-uri
                    (constantly "https://idp.example.com/authorize")]
        (let [out (th/command! params)]
          (t/is (th/success? out))
          ;; The organization id comes from the client: a profile that does
          ;; not belong to the organization must not start a flow for it.
          (t/is (= {:authorized true :reason :no-organization-access} (:result out))))))))

(t/deftest check-nitrate-sso-denies-an-organization-the-profile-does-not-belong-to-even-with-a-team
  (let [profile         (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id profile)})
        organization-id (uuid/random)
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id profile)
                           :team-id (:id team)
                           :organization-id organization-id
                           :query-string "screen=workspace"}
                          {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call
                    (fn [_cfg method _params]
                      (case method
                        :get-organization-membership {:is-member false
                                                      :organization-id organization-id}
                        :get-organization-summary {:id organization-id
                                                   :owner-id (uuid/random)
                                                   :teams []}
                        :get-organization-sso {:active true
                                               :issuer "https://idp.example.com"
                                               :organization-id organization-id}
                        nil))
                    oidc/build-organization-sso-auth-redirect-uri
                    (constantly "https://idp.example.com/authorize")]
        (let [out (th/command! params)]
          (t/is (th/success? out))
          ;; The organization id comes from the client too when the team is
          ;; also sent, so the check applies to both shapes.
          (t/is (= {:authorized true :reason :no-organization-access} (:result out))))))))

(t/deftest check-nitrate-sso-survives-an-organization-that-does-not-exist
  (let [profile         (th/create-profile* 1 {:is-active true})
        organization-id (uuid/random)
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id profile)
                           :organization-id organization-id
                           :query-string "screen=workspace"}
                          {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call
                    (fn [_cfg _method _params] nil)
                    oidc/build-organization-sso-auth-redirect-uri
                    (constantly "https://idp.example.com/authorize")]
        (let [out (th/command! params)]
          (t/is (th/success? out))
          ;; Nitrate knows nothing about the organization: that is a denial,
          ;; not a crash.
          (t/is (= {:authorized true :reason :no-organization-access} (:result out))))))))

(t/deftest check-nitrate-sso-ignores-a-value-that-is-not-a-route
  (let [profile         (th/create-profile* 1 {:is-active true})
        organization-id (uuid/random)
        redirect-uri    "https://idp.example.com/authorize"]
    (doseq [query-string ["https://evil.example/" ""]]
      (let [params (with-meta
                     {::th/type :check-nitrate-sso
                      ::rpc/profile-id (:id profile)
                      :organization-id organization-id
                      :query-string query-string}
                     {::http/request {}})]
        (binding [cf/flags (conj cf/flags :admin-console)]
          (with-redefs [nitrate/call
                        (fn [_cfg method _params]
                          (case method
                            :get-organization-membership {:is-member true
                                                          :organization-id organization-id}
                            :get-organization-summary {:id organization-id
                                                       :owner-id (:id profile)
                                                       :teams []}
                            :get-organization-sso {:active true
                                                   :issuer "https://idp.example.com"
                                                   :organization-id organization-id}
                            nil))
                        oidc/prepare-organization-sso-provider (constantly {:type "oidc"})
                        oidc/build-auth-redirect-uri           (constantly redirect-uri)]
            (let [out (th/command! params)]
              (t/is (th/success? out))
              ;; A destination the server cannot render must not break the
              ;; flow: the user lands on the public uri instead.
              (t/is (= {:authorized false
                        :redirect-uri redirect-uri}
                       (:result out))))))))))

(t/deftest check-nitrate-sso-allows-the-owner-of-the-organization
  (let [profile         (th/create-profile* 1 {:is-active true})
        organization-id (uuid/random)
        redirect-uri    "https://idp.example.com/authorize"
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id profile)
                           :organization-id organization-id
                           :query-string "screen=workspace"}
                          {::http/request {}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call
                    (fn [_cfg method _params]
                      (case method
                        :get-organization-membership {:is-member false
                                                      :organization-id organization-id}
                        :get-organization-summary {:id organization-id
                                                   :owner-id (:id profile)
                                                   :teams []}
                        :get-organization-sso {:active true
                                               :issuer "https://idp.example.com"
                                               :organization-id organization-id}
                        nil))
                    oidc/build-organization-sso-auth-redirect-uri
                    (constantly redirect-uri)]
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (t/is (= {:authorized false
                    :redirect-uri redirect-uri}
                   (:result out))))))))

(t/deftest check-nitrate-sso-accepts-the-legacy-url
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        params          {::th/type :check-nitrate-sso
                         ::rpc/profile-id (:id team-owner)
                         :team-id (:id team)
                         :url "https://design.penpot.app/?screen=workspace&team-id=0e5f-1a2b"}]
    (with-active-sso team-owner team organization-id
      {:public-uri "https://penpot.example.com"}
      (fn []
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (when (th/success? out)
            (let [claims (redirect-state-claims (-> out :result :redirect-uri))]
              (t/is (= {:screen "workspace" :team-id "0e5f-1a2b"}
                       (dest-query claims)))
              (t/is (= (:id team-owner) (:profile-id claims)))
              (t/is (= organization-id (:organization-id claims))))))))))

(t/deftest check-nitrate-sso-accepts-a-host-less-absolute-uri
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        params          {::th/type :check-nitrate-sso
                         ::rpc/profile-id (:id team-owner)
                         :team-id (:id team)
                         :url "https:/route?screen=workspace"}]
    (with-active-sso team-owner team organization-id
      {:public-uri "https://penpot.example.com"}
      (fn []
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (when (th/success? out)
            (let [claims (redirect-state-claims (-> out :result :redirect-uri))]
              (t/is (= "https://penpot.example.com/?screen=workspace"
                       (:dest-url claims))))))))))

(t/deftest check-nitrate-sso-preserves-the-legacy-query-params
  (let [profile         (th/create-profile* 1 {:is-active true})
        organization-id (uuid/random)
        params          {::th/type :check-nitrate-sso
                         ::rpc/profile-id (:id profile)
                         :organization-id organization-id
                         :url "https://design.penpot.app/?screen=workspace&pending-action-id=abc&name=a%26b"}]
    (with-active-organization-sso profile organization-id
      {:public-uri "https://penpot.example.com"}
      (fn []
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (when (th/success? out)
            (let [claims (redirect-state-claims (-> out :result :redirect-uri))]
              (t/is (= {:screen "workspace"
                        :pending-action-id "abc"
                        :name "a&b"}
                       (dest-query claims))))))))))

(t/deftest check-nitrate-sso-prefers-the-modern-query-string
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        params          {::th/type :check-nitrate-sso
                         ::rpc/profile-id (:id team-owner)
                         :team-id (:id team)
                         :query-string "screen=workspace&team-id=modern"
                         :url "https://design.penpot.app/?screen=workspace&team-id=legacy"}]
    (with-active-sso team-owner team organization-id
      {:public-uri "https://penpot.example.com"}
      (fn []
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (when (th/success? out)
            (let [claims (redirect-state-claims (-> out :result :redirect-uri))]
              (t/is (= "modern" (:team-id (dest-query claims)))))))))))

(t/deftest check-nitrate-sso-keeps-an-empty-modern-query-string
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        params          {::th/type :check-nitrate-sso
                         ::rpc/profile-id (:id team-owner)
                         :team-id (:id team)
                         :query-string ""
                         :url "https://design.penpot.app/?screen=workspace"}]
    (with-active-sso team-owner team organization-id
      {:public-uri "https://penpot.example.com"}
      (fn []
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (when (th/success? out)
            (let [claims (redirect-state-claims (-> out :result :redirect-uri))]
              (t/is (= "https://penpot.example.com/" (:dest-url claims))))))))))

(t/deftest check-nitrate-sso-falls-back-without-a-query
  (assert-legacy-url-falls-back "https://design.penpot.app/"))

(t/deftest check-nitrate-sso-falls-back-with-an-empty-query
  (assert-legacy-url-falls-back "https://design.penpot.app/?"))

(t/deftest check-nitrate-sso-falls-back-with-a-relative-path
  (assert-legacy-url-falls-back "/path?screen=workspace"))

(t/deftest check-nitrate-sso-falls-back-with-an-invalid-url
  (assert-legacy-url-falls-back "https://design penpot.app/?screen=workspace"))

(t/deftest check-nitrate-sso-requires-a-destination
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})]
    (assert-params-validation
     {::th/type :check-nitrate-sso
      ::rpc/profile-id (:id profile)
      :team-id (:id team)})))

(t/deftest check-nitrate-sso-requires-a-team-or-organization
  (let [profile (th/create-profile* 1 {:is-active true})]
    (assert-params-validation
     {::th/type :check-nitrate-sso
      ::rpc/profile-id (:id profile)
      :url "https://design.penpot.app/?screen=workspace"})))

(t/deftest check-nitrate-sso-accepts-a-url-at-the-limit
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        url             (url-with-length 4096)
        params          {::th/type :check-nitrate-sso
                         ::rpc/profile-id (:id team-owner)
                         :team-id (:id team)
                         :url url}]
    (with-active-sso team-owner team organization-id
      {:public-uri "https://penpot.example.com"}
      (fn []
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (when (th/success? out)
            (let [claims (redirect-state-claims (-> out :result :redirect-uri))
                  query  (dest-query claims)]
              (t/is (str/starts-with? (:dest-url claims)
                                      "https://penpot.example.com/?x="))
              (t/is (= 4067 (count (:x query)))))))))))

(t/deftest check-nitrate-sso-rejects-a-url-over-the-limit
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})]
    (assert-params-validation
     {::th/type :check-nitrate-sso
      ::rpc/profile-id (:id profile)
      :team-id (:id team)
      :url (url-with-length 4097)})))

(t/deftest check-nitrate-sso-rejects-a-url-over-the-limit-without-sso
  (let [profile    (th/create-profile* 1 {:is-active true})
        team       (th/create-team* 1 {:profile-id (:id profile)})
        sso-called (atom false)
        base       {::th/type :check-nitrate-sso
                    ::rpc/profile-id (:id profile)
                    :team-id (:id team)}]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/sso-session-authorized?
                    (fn [& _]
                      (reset! sso-called true)
                      {:authorized true :sso {}})]
        (let [out (th/command! (assoc base :url "https://design.penpot.app/?screen=workspace"))]
          (t/is (th/success? out))
          (t/is (true? @sso-called)))
        (reset! sso-called false)
        (assert-params-validation (assoc base :url (url-with-length 4097)))
        (t/is (false? @sso-called))))))

(t/deftest check-nitrate-sso-keeps-a-foreign-legacy-url-inside-the-public-uri
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        params          {::th/type :check-nitrate-sso
                         ::rpc/profile-id (:id team-owner)
                         :team-id (:id team)
                         :url "https://evil.example/other?screen=workspace"}]
    (with-active-sso team-owner team organization-id
      {:public-uri "https://penpot.example.com"}
      (fn []
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (when (th/success? out)
            (let [claims (redirect-state-claims (-> out :result :redirect-uri))]
              (t/is (= "https://penpot.example.com/?screen=workspace"
                       (:dest-url claims)))
              (t/is (not (str/includes? (:dest-url claims) "evil.example"))))))))))

(t/deftest check-nitrate-sso-ignores-the-request-origin-with-a-legacy-url
  ;; The destination always comes from public-uri, never from the request
  ;; origin: a legacy URL cannot move the redirect to another origin.
  (let [team-owner      (th/create-profile* 1 {:is-active true})
        team            (th/create-team* 1 {:profile-id (:id team-owner)})
        organization-id (uuid/random)
        params          (with-meta
                          {::th/type :check-nitrate-sso
                           ::rpc/profile-id (:id team-owner)
                           :team-id (:id team)
                           :url "https://design.penpot.app/?screen=workspace"}
                          {::http/request {:headers {"origin" "https://alt.example.com"}}})]
    (with-active-sso team-owner team organization-id
      {:public-uri "https://penpot.example.com"}
      (fn []
        (let [out (th/command! params)]
          (t/is (th/success? out))
          (when (th/success? out)
            (let [claims (redirect-state-claims (-> out :result :redirect-uri))]
              (t/is (= "https://penpot.example.com/?screen=workspace"
                       (:dest-url claims)))
              (t/is (not (str/includes? (:dest-url claims) "alt.example.com"))))))))))

(t/deftest nitrate-sso-required-error-resolves-the-team-from-the-file
  (t/testing "the workspace path, where the file id arrives as :id, still reports the team"
    (let [profile         (th/create-profile* 1 {:is-active true})
          file            (th/create-file* 1 {:profile-id (:id profile)
                                              :project-id (:default-project-id profile)})
          organization-id (uuid/random)]
      (with-redefs [nitrate/sso-session-authorized? (unauthorized-sso-mock organization-id)]
        (let [data (ex-data (sso-gate-error {::rpc/id-type :file}
                                            {::rpc/profile-id (:id profile)
                                             :id (:id file)}
                                            th/*system*))]
          (t/is (= :authentication (:type data)))
          (t/is (= :nitrate-sso-required (:code data)))
          (t/is (= organization-id (:organization-id data)))
          (t/is (= (:default-team-id profile) (:team-id data))))))))

(t/deftest nitrate-sso-required-error-keeps-the-team-known-by-the-request
  (t/testing "an explicit team-id is not dropped by an explicit organization-id"
    (let [profile-id      (uuid/random)
          team-id         (uuid/random)
          organization-id (uuid/random)]
      ;; The nitrate payload carries no organization-id here, so the one from
      ;; the request params is the only one left to report.
      (with-redefs [nitrate/sso-session-authorized? (unauthorized-sso-mock nil)]
        (let [data (ex-data (sso-gate-error {}
                                            {::rpc/profile-id profile-id
                                             :team-id team-id
                                             :organization-id organization-id}
                                            {}))]
          (t/is (= organization-id (:organization-id data)))
          (t/is (= team-id (:team-id data))))))))

(t/deftest nitrate-sso-required-error-resolves-the-team-with-a-known-organization
  (t/testing "knowing the organization does not stop the team lookup"
    (let [profile         (th/create-profile* 1 {:is-active true})
          file            (th/create-file* 1 {:profile-id (:id profile)
                                              :project-id (:default-project-id profile)})
          organization-id (uuid/random)]
      (with-redefs [nitrate/sso-session-authorized? (unauthorized-sso-mock nil)]
        (let [data (ex-data (sso-gate-error {}
                                            {::rpc/profile-id (:id profile)
                                             :organization-id organization-id
                                             :file-id (:id file)}
                                            th/*system*))]
          (t/is (= organization-id (:organization-id data)))
          (t/is (= (:default-team-id profile) (:team-id data))))))))

(t/deftest nitrate-sso-required-error-reaches-the-client-in-the-401-body
  (t/testing "the ids survive the http error response, not only the exception"
    (let [profile-id      (uuid/random)
          team-id         (uuid/random)
          organization-id (uuid/random)]
      (with-redefs [nitrate/sso-session-authorized? (unauthorized-sso-mock organization-id)]
        (let [cause    (sso-gate-error {}
                                       {::rpc/profile-id profile-id
                                        :team-id team-id}
                                       {})
              response (http-errors/handle cause {})
              body     (::yres/body response)]
          (t/is (= 401 (::yres/status response)))
          (t/is (= :nitrate-sso-required (:code body)))
          (t/is (= organization-id (:organization-id body)))
          (t/is (= team-id (:team-id body))))))))

(defn- sso-gate
  "Builds the SSO gate around a handler that answers ::handler-called."
  []
  (binding [cf/flags (conj cf/flags :admin-console)]
    (#'rpc/wrap-nitrate-sso nil (fn [_cfg _params] ::handler-called) {})))

(defn- sso-gate-params
  "Request params for `profile-id` in `organization-id`, with a session that
  holds no organization SSO entry."
  [profile-id organization-id]
  (with-meta {::rpc/profile-id profile-id
              :organization-id organization-id}
    {::http/request {::session/session {:profile-id profile-id}}}))

(t/deftest sso-gate-lets-a-profile-on-the-exceptions-list-through
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        lookups         (atom [])
        events          (atom [])
        gate            (sso-gate)
        params          (sso-gate-params profile-id organization-id)]
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (= method :get-organization-sso)
                                   (swap! lookups conj params)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt true}))
                  audit/submit (fn [_cfg event] (swap! events conj event) nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      ;; The second request is served from the cache.
      (t/is (= ::handler-called (gate th/*system* params)))
      ;; Nitrate needs the profile to tell whether it is on the list.
      (t/is (= [profile-id] (map ::rpc/profile-id @lookups)))
      (t/is (= [{:name "organization-sso-exception-access"
                 :profile-id profile-id
                 :props {:organization-id organization-id}}]
               (map #(select-keys % [:name :profile-id :props]) @events))))))

(t/deftest sso-gate-checks-a-profile-again-after-it-leaves-the-exceptions-list
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        exempt          (atom true)
        gate            (sso-gate)
        params          (sso-gate-params profile-id organization-id)]
    (with-redefs [nitrate/call (fn [_cfg method _params]
                                 (when (= method :get-organization-sso)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt @exempt}))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      (reset! exempt false)
      (rpc/invalidate-organization-sso-cache-for-profile organization-id profile-id)
      (let [cause (try (gate th/*system* params) nil
                       (catch Throwable cause cause))]
        (t/is (= :nitrate-sso-required (:code (ex-data cause))))))))

(t/deftest sso-gate-keeps-other-profiles-cached-when-one-leaves-the-exceptions-list
  (let [profile-id      (uuid/random)
        other-id        (uuid/random)
        organization-id (uuid/random)
        lookups         (atom 0)
        gate            (sso-gate)]
    (with-redefs [nitrate/call (fn [_cfg method _params]
                                 (when (= method :get-organization-sso)
                                   (swap! lookups inc)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt true}))
                  audit/submit (constantly nil)]
      (gate th/*system* (sso-gate-params other-id organization-id))
      (rpc/invalidate-organization-sso-cache-for-profile organization-id profile-id)
      (gate th/*system* (sso-gate-params other-id organization-id))
      (t/is (= 1 @lookups)))))

(defn- sso-gate-token-params
  "Request params for `profile-id` in `organization-id` authenticated by an
  access token: the profile is known but the request has no session."
  [profile-id organization-id]
  (with-meta {::rpc/profile-id profile-id
              :organization-id organization-id}
    {::http/request {}}))

(t/deftest sso-gate-lets-an-exempt-profile-through-with-an-access-token
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        lookups         (atom [])
        gate            (sso-gate)]
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (= method :get-organization-sso)
                                   (swap! lookups conj params)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt (= profile-id (::rpc/profile-id params))}))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called
               (gate th/*system* (sso-gate-token-params profile-id organization-id))))
      (t/is (= [profile-id] (map ::rpc/profile-id @lookups))))))

(t/deftest sso-gate-blocks-a-non-exempt-profile-with-an-access-token
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        gate            (sso-gate)]
    (with-redefs [nitrate/call (fn [_cfg method _params]
                                 (when (= method :get-organization-sso)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt false}))
                  audit/submit (constantly nil)]
      (let [cause (try (gate th/*system* (sso-gate-token-params profile-id organization-id)) nil
                       (catch Throwable cause cause))]
        (t/is (= :nitrate-sso-required (:code (ex-data cause))))))))

(t/deftest sso-gate-records-no-exception-access-when-the-profile-passed-sso
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        events          (atom [])
        gate            (sso-gate)
        params          (with-meta {::rpc/profile-id profile-id
                                    :organization-id organization-id}
                          {::http/request {::session/session
                                           {:profile-id profile-id
                                            :props {:sso {organization-id (ct/in-future {:hours 1})}}}}})]
    (with-redefs [nitrate/call (fn [_cfg method _params]
                                 (when (= method :get-organization-sso)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt true}))
                  audit/submit (fn [_cfg event] (swap! events conj event) nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      (t/is (empty? @events)))))

(t/deftest sso-gate-records-exception-access-once-per-organization
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        events          (atom [])
        gate            (sso-gate)
        params-for-team (fn [team-id]
                          (with-meta {::rpc/profile-id profile-id
                                      :team-id team-id}
                            {::http/request {::session/session {:profile-id profile-id}}}))]
    (with-redefs [nitrate/call (fn [_cfg method _params]
                                 (when (= method :get-organization-sso-by-team)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt true}))
                  audit/submit (fn [_cfg event] (swap! events conj event) nil)]
      (t/is (= ::handler-called (gate th/*system* (params-for-team (uuid/random)))))
      (t/is (= ::handler-called (gate th/*system* (params-for-team (uuid/random)))))
      (t/is (= ["organization-sso-exception-access"] (map :name @events))))))

(t/deftest sso-gate-denies-when-the-exceptions-lookup-fails
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        available       (atom false)
        gate            (sso-gate)
        params          (sso-gate-params profile-id organization-id)]
    (with-redefs [nitrate/call (fn [_cfg method _params]
                                 (when (= method :get-organization-sso)
                                   (when-not @available
                                     (ex/raise :type :nitrate-unavailable
                                               :hint "nitrate is unavailable"))
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt false}))
                  audit/submit (constantly nil)]
      (let [cause (try (gate th/*system* params) nil
                       (catch Throwable cause cause))]
        (t/is (= :nitrate-unavailable (:type (ex-data cause)))))
      ;; Nothing was cached: once Nitrate answers, the profile is checked again.
      (reset! available true)
      (let [cause (try (gate th/*system* params) nil
                       (catch Throwable cause cause))]
        (t/is (= :nitrate-sso-required (:code (ex-data cause))))))))

(t/deftest leaving-the-organization-drops-the-cached-sso-pass
  (let [profile-owner             (th/create-profile* 1 {:is-active true})
        profile-user              (th/create-profile* 2 {:is-active true})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})
        organization-id           (uuid/random)
        organization-summary      (make-organization-summary
                                   :organization-id    organization-id
                                   :organization-name  "Test Org"
                                   :owner-id           (:id profile-owner)
                                   :your-penpot-teams  [(:id organization-default-team)]
                                   :organization-teams [])
        exempt                    (atom true)
        call-mock                 (nitrate-call-mock organization-summary)
        gate                      (sso-gate)
        params                    (sso-gate-params (:id profile-user) organization-id)]
    (with-redefs [nitrate/call (fn [cfg method params]
                                 (if (= method :get-organization-sso)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt @exempt}
                                   (call-mock cfg method params)))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      (t/is (th/success? (th/command! {::th/type        :leave-organization
                                       ::rpc/profile-id (:id profile-user)
                                       :id              organization-id
                                       :name            "Test Org"
                                       :default-team-id (:id organization-default-team)
                                       :teams-to-delete []
                                       :teams-to-leave  []})))
      ;; Invited back, but no longer on the list.
      (reset! exempt false)
      (let [cause (try (gate th/*system* params) nil
                       (catch Throwable cause cause))]
        (t/is (= :nitrate-sso-required (:code (ex-data cause))))))))

(t/deftest leave-organization-happy-path-no-extra-teams
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})

        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})
        project          (th/create-project* 99 {:profile-id (:id profile-user)
                                                 :team-id (:id organization-default-team)})
        _                (th/create-file* 99 {:profile-id (:id profile-user)
                                              :project-id (:id project)})

        organization-id         (uuid/random)
        ;; The user's personal penpot team in the organization context
        your-penpot-id (:id organization-default-team)

        organization-summary          (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Test Org"
                                       :owner-id          (:id profile-owner)
                                       :your-penpot-teams [your-penpot-id]
                                       :organization-teams         [])
        remove-profile-params (atom nil)]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary remove-profile-params)]
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  []}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (th/success? out))
        (t/is (nil? (:result out)))

        ;; The personal team must be renamed with the organization prefix and
        ;; unset as a default team.
        (let [team (th/db-get :team {:id your-penpot-id})]
          (t/is (str/starts-with? (:name team) "[Test Org] "))
          (t/is (false? (:is-default team))))

        (t/is (= (:id profile-user)
                 (:user-who-delete-member @remove-profile-params)))
        (t/is (= "organization-member"
                 (:deleted-by-role @remove-profile-params)))
        (t/is (false? (:throw-on-error? @remove-profile-params)))))))

(t/deftest leave-organization-deletes-organization-default-team-when-empty
  (let [profile-owner   (th/create-profile* 1 {:is-active true})
        profile-user    (th/create-profile* 2 {:is-active true})
        organization-default-team (th/create-team* 98 {:profile-id (:id profile-user)})

        organization-id          (uuid/random)
        your-penpot-id  (:id organization-default-team)

        organization-summary     (make-organization-summary
                                  :organization-id            organization-id
                                  :organization-name          "Test Org"
                                  :owner-id          (:id profile-owner)
                                  :your-penpot-teams [your-penpot-id]
                                  :organization-teams         [])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  []}
            out  (th/command! data)]

        (t/is (th/success? out))

        ;; Empty organization default team should be soft-deleted.
        (let [team (th/db-get :team {:id your-penpot-id} {::db/remove-deleted false})]
          (t/is (some? (:deleted-at team))))))))

(t/deftest leave-organization-keeps-and-renames-organization-default-team-when-has-files
  (let [profile-owner    (th/create-profile* 1 {:is-active true})
        profile-user     (th/create-profile* 2 {:is-active true})
        organization-default-team (th/create-team* 97 {:profile-id (:id profile-user)})
        project          (th/create-project* 97 {:profile-id (:id profile-user)
                                                 :team-id (:id organization-default-team)})
        _                (th/create-file* 97 {:profile-id (:id profile-user)
                                              :project-id (:id project)})

        organization-id           (uuid/random)
        your-penpot-id   (:id organization-default-team)

        organization-summary      (make-organization-summary
                                   :organization-id            organization-id
                                   :organization-name          "Test Org"
                                   :owner-id          (:id profile-owner)
                                   :your-penpot-teams [your-penpot-id]
                                   :organization-teams         [])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  []}
            out  (th/command! data)]

        (t/is (th/success? out))

        ;; Non-empty organization default team should remain and be renamed.
        (let [team (th/db-get :team {:id your-penpot-id})]
          (t/is (str/starts-with? (:name team) "[Test Org] "))
          (t/is (false? (:is-default team)))
          (t/is (nil? (:deleted-at team))))))))

(t/deftest leave-organization-emits-update-team-when-keeping-default
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-user         (th/create-profile* 2 {:is-active true})
        team                 (th/create-team* 97 {:profile-id (:id profile-user)})
        _                    (th/db-update! :team {:is-default true} {:id (:id team)})
        project              (th/create-project* 97 {:profile-id (:id profile-user)
                                                     :team-id (:id team)})
        _                    (th/create-file* 97 {:profile-id (:id profile-user)
                                                  :project-id (:id project)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id    organization-id
                              :organization-name  "Test Org"
                              :owner-id           (:id profile-owner)
                              :your-penpot-teams  [(:id team)]
                              :organization-teams [])]
    (with-redefs [audit/submit      real-audit-submit
                  cf/audit-persist? true]
      (th/db-exec! ["DELETE FROM audit_log"])
      (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
        (let [out (th/command! {::th/type        :leave-organization
                                ::rpc/profile-id (:id profile-user)
                                :id             organization-id
                                :name           "Test Org"
                                :default-team-id (:id team)
                                :teams-to-delete []
                                :teams-to-leave  []})]
          (t/is (th/success? out))
          (let [events (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name = 'update-team'"])
                            (mapv #(update % :props db/decode-transit-pgobject)))]
            (t/is (= 1 (count events)))
            (let [event (first events)]
              (t/is (= (:id profile-user) (:profile-id event)))
              (t/is (= (:id team) (get-in event [:props :id])))
              (t/is (= (:id team) (get-in event [:props :team-id])))
              (t/is (= (str "[Test Org] " (:name team))
                       (get-in event [:props :name])))
              (t/is (false? (get-in event [:props :is-default]))))))))))

(t/deftest leave-organization-gives-a-kept-read-only-personal-projects-back
  ;; A Viewer keeps their Personal Projects as a read-only owner; once it
  ;; leaves the organization with them it is theirs again.
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-user         (th/create-profile* 2 {:is-active true})
        personal-team        (th/create-team* 97 {:profile-id (:id profile-user)})
        project              (th/create-project* 97 {:profile-id (:id profile-user)
                                                     :team-id (:id personal-team)})
        _                    (th/create-file* 97 {:profile-id (:id profile-user)
                                                  :project-id (:id project)})
        _                    (th/db-update! :team-profile-rel
                                            {:is-owner true :is-admin false :can-edit false}
                                            {:team-id (:id personal-team) :profile-id (:id profile-user)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id    organization-id
                              :organization-name  "Test Org"
                              :owner-id           (:id profile-owner)
                              :your-penpot-teams  [(:id personal-team)]
                              :organization-teams [])]
    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [out (th/command! {::th/type        :leave-organization
                              ::rpc/profile-id (:id profile-user)
                              :id              organization-id
                              :name            "Test Org"
                              :default-team-id (:id personal-team)
                              :teams-to-delete []
                              :teams-to-leave  []})]
        (t/is (th/success? out))
        (t/is (= {:is-owner true :is-admin true :can-edit true :can-read true}
                 (teams/get-permissions th/*pool* (:id profile-user) (:id personal-team))))))))

(t/deftest leave-organization-keeps-a-read-only-personal-projects-when-nitrate-rejects-it
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-user         (th/create-profile* 2 {:is-active true})
        personal-team        (th/create-team* 97 {:profile-id (:id profile-user)})
        project              (th/create-project* 97 {:profile-id (:id profile-user)
                                                     :team-id (:id personal-team)})
        _                    (th/create-file* 97 {:profile-id (:id profile-user)
                                                  :project-id (:id project)})
        _                    (th/db-update! :team-profile-rel
                                            {:is-owner true :is-admin false :can-edit false}
                                            {:team-id (:id personal-team) :profile-id (:id profile-user)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id    organization-id
                              :organization-name  "Test Org"
                              :owner-id           (:id profile-owner)
                              :your-penpot-teams  [(:id personal-team)]
                              :organization-teams [])
        call-mock            (nitrate-call-mock organization-summary)
        rejecting-mock       (fn [cfg method params]
                               (if (= :remove-profile-from-organization method)
                                 (when (:throw-on-error? params)
                                   (ex/raise :type :nitrate-http-error
                                             :status 403
                                             :hint "nitrate HTTP 403"))
                                 (call-mock cfg method params)))]
    (with-redefs [nitrate/call rejecting-mock]
      (let [out (th/command! {::th/type        :leave-organization
                              ::rpc/profile-id (:id profile-user)
                              :id              organization-id
                              :name            "Test Org"
                              :default-team-id (:id personal-team)
                              :teams-to-delete []
                              :teams-to-leave  []})]
        (t/is (not (th/success? out)))
        (t/is (= {:is-owner true :is-admin false :can-edit false :can-read true}
                 (teams/get-permissions th/*pool* (:id profile-user) (:id personal-team))))
        (let [team (th/db-get :team {:id (:id personal-team)})]
          (t/is (= (:name personal-team) (:name team))))))))

(t/deftest leave-organization-of-an-editor-goes-on-when-nitrate-rejects-it
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-user         (th/create-profile* 2 {:is-active true})
        personal-team        (th/create-team* 97 {:profile-id (:id profile-user)})
        project              (th/create-project* 97 {:profile-id (:id profile-user)
                                                     :team-id (:id personal-team)})
        _                    (th/create-file* 97 {:profile-id (:id profile-user)
                                                  :project-id (:id project)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id    organization-id
                              :organization-name  "Test Org"
                              :owner-id           (:id profile-owner)
                              :your-penpot-teams  [(:id personal-team)]
                              :organization-teams [])
        call-mock            (nitrate-call-mock organization-summary)
        rejecting-mock       (fn [cfg method params]
                               (if (= :remove-profile-from-organization method)
                                 (when (:throw-on-error? params)
                                   (ex/raise :type :nitrate-http-error
                                             :status 403
                                             :hint "nitrate HTTP 403"))
                                 (call-mock cfg method params)))]
    (with-redefs [nitrate/call rejecting-mock]
      (let [out (th/command! {::th/type        :leave-organization
                              ::rpc/profile-id (:id profile-user)
                              :id              organization-id
                              :name            "Test Org"
                              :default-team-id (:id personal-team)
                              :teams-to-delete []
                              :teams-to-leave  []})]
        (t/is (th/success? out))
        (let [team (th/db-get :team {:id (:id personal-team)})]
          (t/is (str/starts-with? (:name team) "[Test Org] ")))))))

(t/deftest leave-organization-deletes-the-empty-personal-projects-of-a-read-only-owner
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-user         (th/create-profile* 2 {:is-active true})
        personal-team        (th/create-team* 98 {:profile-id (:id profile-user)})
        _                    (th/db-update! :team-profile-rel
                                            {:is-owner true :is-admin false :can-edit false}
                                            {:team-id (:id personal-team) :profile-id (:id profile-user)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id    organization-id
                              :organization-name  "Test Org"
                              :owner-id           (:id profile-owner)
                              :your-penpot-teams  [(:id personal-team)]
                              :organization-teams [])]
    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [out (th/command! {::th/type        :leave-organization
                              ::rpc/profile-id (:id profile-user)
                              :id              organization-id
                              :name            "Test Org"
                              :default-team-id (:id personal-team)
                              :teams-to-delete []
                              :teams-to-leave  []})]
        (t/is (th/success? out))
        (t/is (some? (:deleted-at (th/db-get :team {:id (:id personal-team)}
                                             {::db/remove-deleted false}))))))))

(t/deftest add-team-to-organization-refuses-a-read-only-owner
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})
        _       (th/db-update! :team-profile-rel
                               {:is-owner true :is-admin false :can-edit false}
                               {:team-id (:id team) :profile-id (:id profile)})
        out     (with-redefs [nitrate/call (constantly nil)]
                  (th/command! {::th/type        :add-team-to-organization
                                ::rpc/profile-id (:id profile)
                                :team-id         (:id team)
                                :organization-id (uuid/random)}))]
    (t/is (not (th/success? out)))
    (t/is (= :insufficient-permissions (th/ex-code (:error out))))))

(t/deftest leave-organization-with-teams-to-delete
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        ;; profile-user is the sole owner/member of team1
        team1          (th/create-team* 1 {:profile-id (:id profile-user)})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete [(:id team1)]
                  :teams-to-leave  []}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (th/success? out))

        ;; team1 should be scheduled for deletion (deleted-at set)
        (let [team (th/db-get :team {:id (:id team1)} {::db/remove-deleted false})]
          (t/is (some? (:deleted-at team))))))))

(t/deftest leave-organization-with-ownership-transfer
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        ;; profile-user owns team1; profile-owner is also a member
        team1          (th/create-team* 1 {:profile-id (:id profile-user)})
        _              (th/create-team-role* {:team-id    (:id team1)
                                              :profile-id (:id profile-owner)
                                              :role       :editor})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  [{:id (:id team1) :reassign-to (:id profile-owner)}]}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (th/success? out))

        ;; profile-user should no longer be a member of team1
        (let [rel (th/db-get :team-profile-rel
                             {:team-id    (:id team1)
                              :profile-id (:id profile-user)})]
          (t/is (nil? rel)))

        ;; profile-owner should have been promoted to owner
        (let [rel (th/db-get :team-profile-rel
                             {:team-id    (:id team1)
                              :profile-id (:id profile-owner)})]
          (t/is (true? (:is-owner rel))))))))

(t/deftest leave-organization-gives-a-team-of-viewers-to-the-organization-owner
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        profile-viewer (th/create-profile* 3 {:is-active true})
        ;; profile-user owns team1; its only other member is a Viewer of
        ;; the organization, and the organization owner is not a member
        team1          (th/create-team* 1 {:profile-id (:id profile-user)})
        _              (th/create-team-role* {:team-id    (:id team1)
                                              :profile-id (:id profile-viewer)
                                              :role       :viewer})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id      (uuid/random)
        your-penpot-id       (:id organization-default-team)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [your-penpot-id]
                              :organization-teams [(:id team1)])
        summary-mock         (nitrate-call-mock organization-summary)]

    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (fn [cfg method params]
                                 (case method
                                   :get-team-organization
                                   {:id (:team-id params)
                                    :is-your-penpot false
                                    :organization {:id organization-id
                                                   :name "Test Org"
                                                   :slug "test-org"
                                                   :owner-id (:id profile-owner)
                                                   :avatar-bg-url "https://example.com/avatar.svg"}}

                                   :get-team-organization-viewers
                                   [(:id profile-viewer)]

                                   (summary-mock cfg method params)))]
      (let [out (th/command! {::th/type        :leave-organization
                              ::rpc/profile-id (:id profile-user)
                              :id              organization-id
                              :name            "Test Org"
                              :default-team-id your-penpot-id
                              :teams-to-delete []
                              :teams-to-leave  [{:id (:id team1) :reassign-to (:id profile-owner)}]})]
        (t/is (th/success? out))
        (t/is (nil? (th/db-get :team-profile-rel {:team-id    (:id team1)
                                                  :profile-id (:id profile-user)})))
        (t/is (true? (:is-owner (th/db-get :team-profile-rel {:team-id    (:id team1)
                                                              :profile-id (:id profile-owner)}))))))))

(t/deftest leave-organization-exit-as-non-owner
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        ;; profile-owner owns team1; profile-user is a non-owner member
        team1          (th/create-team* 1 {:profile-id (:id profile-owner)})
        _              (th/create-team-role* {:team-id    (:id team1)
                                              :profile-id (:id profile-user)
                                              :role       :editor})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  [{:id (:id team1)}]}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (th/success? out))

        ;; profile-user should no longer be a member of team1
        (let [rel (th/db-get :team-profile-rel
                             {:team-id    (:id team1)
                              :profile-id (:id profile-user)})]
          (t/is (nil? rel)))

        ;; The team itself should still exist
        (let [team (th/db-get :team {:id (:id team1)})]
          (t/is (nil? (:deleted-at team))))))))

(t/deftest leave-organization-emits-leave-team-for-internal-exits
  ;; The internal leave bypasses the public RPC wrapper, so the
  ;; internal path emits the event itself, exactly once per team left,
  ;; with the leaver as :member-id separate from the actor.
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        team1          (th/create-team* 1 {:profile-id (:id profile-owner)})
        _              (th/create-team-role* {:team-id    (:id team1)
                                              :profile-id (:id profile-user)
                                              :role       :editor})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})
        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)
        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1)])]
    (with-redefs [audit/submit      real-audit-submit
                  cf/audit-persist? true]
      (th/db-exec! ["DELETE FROM audit_log"])
      (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
        (let [out (th/command! {::th/type        :leave-organization
                                ::rpc/profile-id (:id profile-user)
                                :id          organization-id
                                :name        "Test Org"
                                :default-team-id your-penpot-id
                                :teams-to-delete []
                                :teams-to-leave  [{:id (:id team1)}]})]
          (t/is (th/success? out))
          (let [events (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name = 'leave-team'"])
                            (mapv #(update % :props db/decode-transit-pgobject)))]
            (t/is (= 1 (count events)))
            (let [event (first events)]
              (t/is (= (:id profile-user) (:profile-id event)))
              (t/is (= (:id team1) (get-in event [:props :id])))
              (t/is (= (:id team1) (get-in event [:props :team-id])))
              (t/is (= (:id profile-user) (get-in event [:props :member-id]))))))))))

(t/deftest leave-organization-does-not-notify-if-leave-team-audit-fails
  (let [owner   (th/create-profile* 1 {:is-active true})
        member  (th/create-profile* 2 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id owner)})
        _       (th/create-team-role* {:team-id (:id team)
                                       :profile-id (:id member)
                                       :role :editor})
        default-team (th/create-team* 99 {:profile-id (:id member)})
        organization-id (uuid/random)
        summary (make-organization-summary
                 :organization-id organization-id
                 :organization-name "Test Org"
                 :owner-id (:id owner)
                 :your-penpot-teams [(:id default-team)]
                 :organization-teams [(:id team)])
        messages (atom [])
        audit-called (atom false)]
    (with-redefs [cf/audit-persist? true
                  nitrate/call (nitrate-call-mock summary)
                  audit/submit (fn [_ event]
                                 (when (= "leave-team" (:name event))
                                   (reset! audit-called true)
                                   (throw (ex-info "audit failed" {}))))
                  mbus/pub! (fn [_ & {:keys [message]}]
                              (swap! messages conj message))]
      (let [out (th/command! {::th/type :leave-organization
                              ::rpc/profile-id (:id member)
                              :id organization-id
                              :name "Test Org"
                              :default-team-id (:id default-team)
                              :teams-to-delete []
                              :teams-to-leave [{:id (:id team)}]})]
        (t/is @audit-called)
        (t/is (some? (:error out)))
        (t/is (some? (th/db-get :team-profile-rel {:team-id (:id team)
                                                   :profile-id (:id member)})))
        (t/is (not-any? #(= :team-membership-change (:type %)) @messages))))))

(t/deftest get-leave-organization-summary-counts-default-team-as-delete-when-empty
  (let [profile-owner    (th/create-profile* 1 {:is-active true})
        profile-user     (th/create-profile* 2 {:is-active true})
        organization-default-team (th/create-team* 97 {:profile-id (:id profile-user)})

        organization-id  (uuid/random)
        your-penpot-id   (:id organization-default-team)
        organization-summary      (make-organization-summary
                                   :organization-id organization-id
                                   :organization-name "Test Org"
                                   :owner-id (:id profile-owner)
                                   :your-penpot-teams [your-penpot-id]
                                   :organization-teams [])]

    (with-redefs [nitrate/call (nitrate-organization-summary-only-mock organization-summary)]
      (let [out (th/command! {::th/type :get-leave-organization-summary
                              ::rpc/profile-id (:id profile-user)
                              :id organization-id
                              :default-team-id your-penpot-id})]
        (t/is (th/success? out))
        (t/is (= {:teams-to-delete 0
                  :teams-to-transfer 0
                  :teams-to-exit 0
                  :teams-to-detach 0
                  :team-ids-to-delete []
                  :transferable-teams []
                  :member-added-at (ct/inst "2026-07-17T12:00:00Z")
                  :organization-member-count-before 2}
                 (:result out)))))))

(t/deftest get-leave-organization-summary-counts-default-team-as-keep-when-has-files
  (let [profile-owner    (th/create-profile* 1 {:is-active true})
        profile-user     (th/create-profile* 2 {:is-active true})
        organization-default-team (th/create-team* 96 {:profile-id (:id profile-user)})
        project          (th/create-project* 96 {:profile-id (:id profile-user)
                                                 :team-id (:id organization-default-team)})
        _                (th/create-file* 96 {:profile-id (:id profile-user)
                                              :project-id (:id project)})
        extra-team       (th/create-team* 95 {:profile-id (:id profile-user)})

        organization-id  (uuid/random)
        your-penpot-id   (:id organization-default-team)
        organization-summary      (make-organization-summary
                                   :organization-id organization-id
                                   :organization-name "Test Org"
                                   :owner-id (:id profile-owner)
                                   :your-penpot-teams [your-penpot-id]
                                   :organization-teams [(:id extra-team)])]

    (with-redefs [nitrate/call (nitrate-organization-summary-only-mock organization-summary)]
      (let [out (th/command! {::th/type :get-leave-organization-summary
                              ::rpc/profile-id (:id profile-user)
                              :id organization-id
                              :default-team-id your-penpot-id})]
        (t/is (th/success? out))
        ;; extra-team is deletable, default team has files and is preserved.
        (t/is (= {:teams-to-delete 1
                  :teams-to-transfer 0
                  :teams-to-exit 0
                  :teams-to-detach 1
                  :team-ids-to-delete [(:id extra-team)]
                  :transferable-teams []
                  :member-added-at (ct/inst "2026-07-17T12:00:00Z")
                  :organization-member-count-before 2}
                 (:result out)))))))

(t/deftest get-leave-organization-summary-lists-transferable-teams-with-members
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        ;; profile-user owns both; only pair-team has another member
        solo-team      (th/create-team* 1 {:profile-id (:id profile-user)})
        pair-team      (th/create-team* 2 {:profile-id (:id profile-user)})
        _              (th/create-team-role* {:team-id    (:id pair-team)
                                              :profile-id (:id profile-owner)
                                              :role       :admin})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id (uuid/random)
        your-penpot-id  (:id organization-default-team)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [your-penpot-id]
                              :organization-teams [(:id solo-team) (:id pair-team)])]

    (with-redefs [nitrate/call (nitrate-organization-summary-only-mock organization-summary)]
      (let [out    (th/command! {::th/type :get-leave-organization-summary
                                 ::rpc/profile-id (:id profile-user)
                                 :id organization-id
                                 :default-team-id your-penpot-id})
            result (:result out)]
        (t/is (th/success? out))
        (t/is (= 1 (:teams-to-transfer result)))
        (t/is (= [(:id solo-team)] (:team-ids-to-delete result)))
        ;; The members that can take over pair-team, without profile-user
        (t/is (= [{:id      (:id pair-team)
                   :name    (:name pair-team)
                   :members [{:id       (:id profile-owner)
                              :name     (:fullname profile-owner)
                              :email    (:email profile-owner)
                              :is-admin true}]}]
                 (:transferable-teams result)))))))

(t/deftest get-leave-organization-summary-flags-organization-viewers
  ;; A Viewer of the organization cannot take a team over: the leave
  ;; modal must not offer them.
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        profile-viewer (th/create-profile* 3 {:is-active true})
        team           (th/create-team* 1 {:profile-id (:id profile-user)})
        _              (th/create-team-role* {:team-id    (:id team)
                                              :profile-id (:id profile-owner)
                                              :role       :editor})
        _              (th/create-team-role* {:team-id    (:id team)
                                              :profile-id (:id profile-viewer)
                                              :role       :viewer})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id (uuid/random)
        your-penpot-id  (:id organization-default-team)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [your-penpot-id]
                              :organization-teams [(:id team)])
        summary-mock   (nitrate-organization-summary-only-mock organization-summary)]

    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (fn [cfg method params]
                                 (if (= method :get-team-organization-viewers)
                                   [(:id profile-viewer)]
                                   (summary-mock cfg method params)))]
      (let [out    (th/command! {::th/type :get-leave-organization-summary
                                 ::rpc/profile-id (:id profile-user)
                                 :id organization-id
                                 :default-team-id your-penpot-id})
            result (:result out)]
        (t/is (th/success? out))
        (t/is (= {(:id profile-owner)  false
                  (:id profile-viewer) true}
                 (->> (:transferable-teams result)
                      (mapcat :members)
                      (into {} (map (juxt :id :is-organization-viewer))))))))))

(t/deftest get-leave-organization-summary-error-non-personal-default-team-id
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-attacker     (th/create-profile* 2 {:is-active true})
        profile-victim       (th/create-profile* 3 {:is-active true})
        victim-team          (th/create-team* 3 {:profile-id (:id profile-victim)})
        _                    (th/create-team-role* {:team-id    (:id victim-team)
                                                    :profile-id (:id profile-attacker)
                                                    :role       :editor})
        personal-team        (th/create-team* 4 {:profile-id (:id profile-attacker)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [(:id personal-team)]
                              :organization-teams [(:id victim-team)])]

    (with-redefs [nitrate/call (nitrate-organization-summary-only-mock organization-summary)]
      (let [out (th/command! {::th/type :get-leave-organization-summary
                              ::rpc/profile-id (:id profile-attacker)
                              :id organization-id
                              :default-team-id (:id victim-team)})]
        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))))))

(t/deftest get-leave-organization-summary-error-non-owned-personal-default-team-id
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-attacker     (th/create-profile* 2 {:is-active true})
        profile-victim       (th/create-profile* 3 {:is-active true})
        victim-team          (th/create-team* 3 {:profile-id (:id profile-victim)})
        _                    (th/create-team-role* {:team-id    (:id victim-team)
                                                    :profile-id (:id profile-attacker)
                                                    :role       :editor})
        personal-team        (th/create-team* 4 {:profile-id (:id profile-attacker)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [(:id victim-team) (:id personal-team)]
                              :organization-teams [])]

    (with-redefs [nitrate/call (nitrate-organization-summary-only-mock organization-summary)]
      (let [out (th/command! {::th/type :get-leave-organization-summary
                              ::rpc/profile-id (:id profile-attacker)
                              :id organization-id
                              :default-team-id (:id victim-team)})]
        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))))))

(t/deftest leave-organization-error-organization-owner-cannot-leave
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-owner)})
        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        ;; profile-owner IS the organization owner in the organization-summary
        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-owner)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  []}
            out  (th/command! data)]

        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :organization-owner-cannot-leave (th/ex-code (:error out))))))))

(t/deftest leave-organization-error-invalid-default-team-id
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})
        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      ;; Pass a random UUID that is not in the your-penpot-teams list
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id (uuid/random)
                  :teams-to-delete []
                  :teams-to-leave  []}
            out  (th/command! data)]

        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))))))

(t/deftest leave-organization-error-non-personal-default-team-id
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-attacker     (th/create-profile* 2 {:is-active true})
        profile-victim       (th/create-profile* 3 {:is-active true})
        victim-team          (th/create-team* 3 {:profile-id (:id profile-victim)})
        _                    (th/create-team-role* {:team-id    (:id victim-team)
                                                    :profile-id (:id profile-attacker)
                                                    :role       :editor})
        project              (th/create-project* 3 {:profile-id (:id profile-victim)
                                                    :team-id (:id victim-team)})
        _                    (th/create-file* 3 {:profile-id (:id profile-victim)
                                                 :project-id (:id project)})
        _                    (th/db-update! :team {:is-default true} {:id (:id victim-team)})
        victim-name          (:name (th/db-get :team {:id (:id victim-team)}))
        personal-team        (th/create-team* 4 {:profile-id (:id profile-attacker)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [(:id personal-team)]
                              :organization-teams [(:id victim-team)])
        calls                (atom [])]

    (with-redefs [nitrate/call (fn [_ method params]
                                 (case method
                                   :get-organization-summary organization-summary
                                   :get-organization-membership {:is-member true
                                                                 :organization-id organization-id}
                                   (do (swap! calls conj [method params])
                                       nil)))]
      (let [out (th/command! {::th/type :leave-organization
                              ::rpc/profile-id (:id profile-attacker)
                              :id organization-id
                              :name "Test Org"
                              :default-team-id (:id victim-team)
                              :teams-to-delete [(:id personal-team)]
                              :teams-to-leave []})]
        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))

        (let [team (th/db-get :team {:id (:id victim-team)})]
          (t/is (= victim-name (:name team)))
          (t/is (true? (:is-default team)))
          (t/is (nil? (:deleted-at team))))

        (let [team (th/db-get :team {:id (:id personal-team)} {::db/remove-deleted false})]
          (t/is (some? team))
          (t/is (nil? (:deleted-at team))))

        (t/is (empty? @calls))))))

(t/deftest leave-organization-error-non-owned-personal-default-team-id
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-attacker     (th/create-profile* 2 {:is-active true})
        profile-victim       (th/create-profile* 3 {:is-active true})
        victim-team          (th/create-team* 3 {:profile-id (:id profile-victim)})
        _                    (th/create-team-role* {:team-id    (:id victim-team)
                                                    :profile-id (:id profile-attacker)
                                                    :role       :editor})
        project              (th/create-project* 3 {:profile-id (:id profile-victim)
                                                    :team-id (:id victim-team)})
        _                    (th/create-file* 3 {:profile-id (:id profile-victim)
                                                 :project-id (:id project)})
        _                    (th/db-update! :team {:is-default true} {:id (:id victim-team)})
        victim-name          (:name (th/db-get :team {:id (:id victim-team)}))
        personal-team        (th/create-team* 4 {:profile-id (:id profile-attacker)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [(:id victim-team) (:id personal-team)]
                              :organization-teams [])
        calls                (atom [])]

    (with-redefs [nitrate/call (fn [_ method params]
                                 (case method
                                   :get-organization-summary organization-summary
                                   :get-organization-membership {:is-member true
                                                                 :organization-id organization-id}
                                   (do (swap! calls conj [method params])
                                       nil)))]
      (let [out (th/command! {::th/type :leave-organization
                              ::rpc/profile-id (:id profile-attacker)
                              :id organization-id
                              :name "Test Org"
                              :default-team-id (:id victim-team)
                              :teams-to-delete []
                              :teams-to-leave []})]
        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))

        (let [team (th/db-get :team {:id (:id victim-team)})]
          (t/is (= victim-name (:name team)))
          (t/is (true? (:is-default team)))
          (t/is (nil? (:deleted-at team))))

        (let [rel (th/db-get :team-profile-rel {:team-id (:id victim-team)
                                                :profile-id (:id profile-attacker)})]
          (t/is (some? rel)))

        (let [team (th/db-get :team {:id (:id personal-team)} {::db/remove-deleted false})]
          (t/is (some? team))
          (t/is (nil? (:deleted-at team))))

        (t/is (empty? @calls))))))

(t/deftest leave-organization-error-foreign-personal-team-not-listed
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-attacker     (th/create-profile* 2 {:is-active true})
        profile-victim       (th/create-profile* 3 {:is-active true})
        victim-team          (th/create-team* 3 {:profile-id (:id profile-victim)})
        _                    (th/create-team-role* {:team-id    (:id victim-team)
                                                    :profile-id (:id profile-attacker)
                                                    :role       :editor})
        personal-team        (th/create-team* 4 {:profile-id (:id profile-attacker)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [(:id victim-team) (:id personal-team)]
                              :organization-teams [])
        victim-name          (:name (th/db-get :team {:id (:id victim-team)}))
        calls                (atom [])]

    (with-redefs [nitrate/call (fn [_ method params]
                                 (case method
                                   :get-organization-summary organization-summary
                                   :get-organization-membership {:is-member true
                                                                 :organization-id organization-id}
                                   (do (swap! calls conj [method params])
                                       nil)))]
      (let [out (th/command! {::th/type :leave-organization
                              ::rpc/profile-id (:id profile-attacker)
                              :id organization-id
                              :name "Test Org"
                              :default-team-id (:id personal-team)
                              :teams-to-delete []
                              :teams-to-leave []})]
        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))

        (let [rel (th/db-get :team-profile-rel {:team-id (:id victim-team)
                                                :profile-id (:id profile-attacker)})]
          (t/is (some? rel)))

        (let [team (th/db-get :team {:id (:id victim-team)})]
          (t/is (= victim-name (:name team))))

        (t/is (empty? @calls))))))

(t/deftest leave-organization-leaves-foreign-personal-team
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-attacker     (th/create-profile* 2 {:is-active true})
        profile-victim       (th/create-profile* 3 {:is-active true})
        victim-team          (th/create-team* 3 {:profile-id (:id profile-victim)})
        _                    (th/create-team-role* {:team-id    (:id victim-team)
                                                    :profile-id (:id profile-attacker)
                                                    :role       :editor})
        personal-team        (th/create-team* 4 {:profile-id (:id profile-attacker)})
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [(:id victim-team) (:id personal-team)]
                              :organization-teams [])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [out (th/command! {::th/type :leave-organization
                              ::rpc/profile-id (:id profile-attacker)
                              :id organization-id
                              :name "Test Org"
                              :default-team-id (:id personal-team)
                              :teams-to-delete []
                              :teams-to-leave [{:id (:id victim-team)}]})]
        (t/is (th/success? out))

        (let [rel (th/db-get :team-profile-rel {:team-id (:id victim-team)
                                                :profile-id (:id profile-attacker)})]
          (t/is (nil? rel)))

        (let [team (th/db-get :team {:id (:id victim-team)})]
          (t/is (some? team))
          (t/is (nil? (:deleted-at team))))

        (let [rel (th/db-get :team-profile-rel {:team-id (:id victim-team)
                                                :profile-id (:id profile-victim)})]
          (t/is (true? (:is-owner rel))))))))

(t/deftest leave-organization-rejects-injected-skip-validation
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-attacker     (th/create-profile* 2 {:is-active true})
        profile-victim       (th/create-profile* 3 {:is-active true})
        victim-team          (th/create-team* 3 {:profile-id (:id profile-victim)})
        project              (th/create-project* 3 {:profile-id (:id profile-victim)
                                                    :team-id (:id victim-team)})
        _                    (th/create-file* 3 {:profile-id (:id profile-victim)
                                                 :project-id (:id project)})
        _                    (th/db-update! :team {:is-default true} {:id (:id victim-team)})
        victim-name          (:name (th/db-get :team {:id (:id victim-team)}))
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams []
                              :organization-teams [(:id victim-team)])
        calls                (atom [])]

    (with-redefs [nitrate/call (fn [_ method params]
                                 (case method
                                   :get-organization-summary organization-summary
                                   :get-organization-membership {:is-member true
                                                                 :organization-id organization-id}
                                   (do (swap! calls conj [method params])
                                       nil)))]
      (let [out (th/command! {::th/type        :leave-organization
                              ::rpc/profile-id (:id profile-attacker)
                              :id          organization-id
                              :name        "Test Org"
                              :default-team-id (:id victim-team)
                              :teams-to-delete []
                              :teams-to-leave  []
                              :skip-validation true})]
        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :params-validation (th/ex-code (:error out))))

        (let [team (th/db-get :team {:id (:id victim-team)})]
          (t/is (= victim-name (:name team)))
          (t/is (true? (:is-default team)))
          (t/is (nil? (:deleted-at team))))

        (t/is (empty? @calls))))))

(t/deftest leave-organization-rejects-injected-keep-default-team-requested
  (let [profile-owner        (th/create-profile* 1 {:is-active true})
        profile-user         (th/create-profile* 2 {:is-active true})
        organization-team    (th/create-team* 4 {:profile-id (:id profile-user)})
        _                    (th/db-update! :team {:is-default true} {:id (:id organization-team)})
        team-name            (:name (th/db-get :team {:id (:id organization-team)}))
        organization-id      (uuid/random)
        organization-summary (make-organization-summary
                              :organization-id organization-id
                              :organization-name "Test Org"
                              :owner-id (:id profile-owner)
                              :your-penpot-teams [(:id organization-team)]
                              :organization-teams [])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [out (th/command! {::th/type        :leave-organization
                              ::rpc/profile-id (:id profile-user)
                              :id          organization-id
                              :name        "Test Org"
                              :default-team-id (:id organization-team)
                              :teams-to-delete []
                              :teams-to-leave  []
                              :keep-default-team-requested? true})]
        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :params-validation (th/ex-code (:error out))))

        (let [team (th/db-get :team {:id (:id organization-team)})]
          (t/is (= team-name (:name team)))
          (t/is (true? (:is-default team)))
          (t/is (nil? (:deleted-at team))))))))

  ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Unit Tests for calculate-valid-teams
  ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private calculate-valid-teams
  (or (ns-resolve 'app.rpc.commands.nitrate 'calculate-valid-teams)
      (throw (ex-info "Unable to resolve calculate-valid-teams"
                      {:ns 'app.rpc.commands.nitrate
                       :symbol 'calculate-valid-teams}))))

(defn- make-team [id & {:keys [is-owner is-your-penpot num-members member-ids]
                        :or   {is-owner false is-your-penpot false num-members 1 member-ids []}}]
  {:id id :is-owner is-owner :is-your-penpot is-your-penpot :num-members num-members :member-ids member-ids})

(t/deftest calculate-valid-teams-no-organization-teams
  (let [default-id (uuid/random)
        default-team (make-team default-id :is-owner true :is-your-penpot true)
        result (calculate-valid-teams [default-team] default-id)]
    (t/is (= default-team (:valid-default-team result)))
    (t/is (empty? (:valid-teams-to-delete-ids result)))
    (t/is (empty? (:valid-teams-to-transfer result)))
    (t/is (empty? (:valid-teams-to-exit result)))))

(t/deftest calculate-valid-teams-default-not-found
  (let [default-id   (uuid/random)
        other-id     (uuid/random)
        other-team   (make-team other-id)
        ;; default-id is not in organization-teams at all
        result (calculate-valid-teams [other-team] default-id)]
    (t/is (nil? (:valid-default-team result)))))

(t/deftest calculate-valid-teams-sole-owner-team
  (let [default-id (uuid/random)
        team-id    (uuid/random)
        default    (make-team default-id :is-owner true :is-your-penpot true)
        solo-team  (make-team team-id :is-owner true :num-members 1)
        result     (calculate-valid-teams [default solo-team] default-id)]
    (t/is (contains? (:valid-teams-to-delete-ids result) team-id))
    (t/is (empty? (:valid-teams-to-transfer result)))
    (t/is (empty? (:valid-teams-to-exit result)))))

(t/deftest calculate-valid-teams-owned-multi-member-team
  (let [default-id (uuid/random)
        team-id    (uuid/random)
        default    (make-team default-id :is-owner true :is-your-penpot true)
        ;; owner of a team with 3 members — must be transferred
        multi-team (make-team team-id :is-owner true :num-members 3)
        result     (calculate-valid-teams [default multi-team] default-id)]
    (t/is (empty? (:valid-teams-to-delete-ids result)))
    (t/is (= [team-id] (map :id (:valid-teams-to-transfer result))))
    (t/is (empty? (:valid-teams-to-exit result)))))

(t/deftest calculate-valid-teams-non-owner-multi-member-team
  (let [default-id (uuid/random)
        team-id    (uuid/random)
        default    (make-team default-id :is-owner true :is-your-penpot true)
        ;; non-owner member of a team with 2 members — can just exit
        exit-team  (make-team team-id :is-owner false :num-members 2)
        result     (calculate-valid-teams [default exit-team] default-id)]
    (t/is (empty? (:valid-teams-to-delete-ids result)))
    (t/is (empty? (:valid-teams-to-transfer result)))
    (t/is (= [team-id] (map :id (:valid-teams-to-exit result))))))

(t/deftest calculate-valid-teams-mixed
  (let [default-id   (uuid/random)
        solo-id      (uuid/random)
        transfer-id  (uuid/random)
        exit-id      (uuid/random)
        default      (make-team default-id :is-owner true :is-your-penpot true)
        solo-team    (make-team solo-id     :is-owner true  :num-members 1)
        transfer-team (make-team transfer-id :is-owner true  :num-members 2)
        exit-team    (make-team exit-id     :is-owner false :num-members 3)
        result       (calculate-valid-teams [default solo-team transfer-team exit-team] default-id)]
    (t/is (= #{solo-id} (:valid-teams-to-delete-ids result)))
    (t/is (= [transfer-id] (map :id (:valid-teams-to-transfer result))))
    (t/is (= [exit-id] (map :id (:valid-teams-to-exit result))))
    (t/is (= default-id (:id (:valid-default-team result))))))

(t/deftest calculate-valid-teams-rejects-non-personal-default-team
  (let [default-id  (uuid/random)
        team-id     (uuid/random)
        default     (make-team default-id :is-owner true :is-your-penpot true :num-members 1)
        normal-team (make-team team-id :is-owner false :is-your-penpot false :num-members 2)
        result      (calculate-valid-teams [default normal-team] team-id)]
    (t/is (nil? (:valid-default-team result)))
    (t/is (contains? (:valid-teams-to-delete-ids result) default-id))
    (t/is (empty? (:valid-teams-to-transfer result)))
    (t/is (= [team-id] (map :id (:valid-teams-to-exit result))))))

(t/deftest calculate-valid-teams-rejects-non-owned-personal-default-team
  (let [own-id       (uuid/random)
        foreign-id   (uuid/random)
        own-team     (make-team own-id :is-owner true :is-your-penpot true :num-members 1)
        foreign-team (make-team foreign-id :is-owner false :is-your-penpot true :num-members 2)
        result       (calculate-valid-teams [own-team foreign-team] foreign-id)]
    (t/is (nil? (:valid-default-team result)))
    (t/is (contains? (:valid-teams-to-delete-ids result) own-id))
    (t/is (empty? (:valid-teams-to-transfer result)))
    (t/is (= [foreign-id] (map :id (:valid-teams-to-exit result))))))

(t/deftest calculate-valid-teams-accepts-owned-personal-default-team
  (let [own-id       (uuid/random)
        foreign-id   (uuid/random)
        own-team     (make-team own-id :is-owner true :is-your-penpot true :num-members 1)
        foreign-team (make-team foreign-id :is-owner false :is-your-penpot true :num-members 2)
        result       (calculate-valid-teams [own-team foreign-team] own-id)]
    (t/is (= own-team (:valid-default-team result)))
    (t/is (empty? (:valid-teams-to-delete-ids result)))
    (t/is (empty? (:valid-teams-to-transfer result)))
    (t/is (= [foreign-id] (map :id (:valid-teams-to-exit result))))))

  ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Integration: combined delete + leave
  ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest leave-organization-combined-delete-and-leave
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        ;; team1: profile-user is sole owner — must delete
        team1          (th/create-team* 1 {:profile-id (:id profile-user)})
        ;; team2: profile-user owns it, profile-owner is also member — must transfer
        team2          (th/create-team* 2 {:profile-id (:id profile-user)})
        _              (th/create-team-role* {:team-id    (:id team2)
                                              :profile-id (:id profile-owner)
                                              :role       :editor})
        ;; team3: profile-owner owns it, profile-user is non-owner member — can exit
        team3          (th/create-team* 3 {:profile-id (:id profile-owner)})
        _              (th/create-team-role* {:team-id    (:id team3)
                                              :profile-id (:id profile-user)
                                              :role       :editor})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1) (:id team2) (:id team3)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete [(:id team1)]
                  :teams-to-leave  [{:id (:id team2) :reassign-to (:id profile-owner)}
                                    {:id (:id team3)}]}
            out  (th/command! data)]

        (t/is (th/success? out))

        ;; team1 should be soft-deleted
        (let [team (th/db-get :team {:id (:id team1)} {::db/remove-deleted false})]
          (t/is (some? (:deleted-at team))))

        ;; profile-user should no longer be a member of team2
        (let [rel (th/db-get :team-profile-rel {:team-id (:id team2) :profile-id (:id profile-user)})]
          (t/is (nil? rel)))

        ;; profile-owner should now own team2
        (let [rel (th/db-get :team-profile-rel {:team-id (:id team2) :profile-id (:id profile-owner)})]
          (t/is (true? (:is-owner rel))))

        ;; profile-user should no longer be a member of team3
        (let [rel (th/db-get :team-profile-rel {:team-id (:id team3) :profile-id (:id profile-user)})]
          (t/is (nil? rel)))

        ;; team3 itself should still exist (profile-owner is still there)
        (let [team (th/db-get :team {:id (:id team3)})]
          (t/is (some? team)))))))
(t/deftest leave-organization-error-teams-to-delete-incomplete
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        ;; profile-user is the sole owner/member of both team1 and team2
        team1          (th/create-team* 1 {:profile-id (:id profile-user)})
        team2          (th/create-team* 2 {:profile-id (:id profile-user)})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1) (:id team2)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      ;; Only team1 is listed; team2 is also a sole-owner team and must be included
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete [(:id team1)]
                  :teams-to-leave  []}
            out  (th/command! data)]

        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))))))

(t/deftest leave-organization-error-cannot-delete-multi-member-team
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        ;; team1 has two members: profile-user (owner) and profile-owner (editor)
        team1          (th/create-team* 1 {:profile-id (:id profile-user)})
        _              (th/create-team-role* {:team-id    (:id team1)
                                              :profile-id (:id profile-owner)
                                              :role       :editor})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      ;; team1 has 2 members so it is not a valid deletion candidate
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete [(:id team1)]
                  :teams-to-leave  []}
            out  (th/command! data)]

        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))))))

(t/deftest leave-organization-error-teams-to-leave-incomplete
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        ;; profile-user owns team1, which also has profile-owner as editor
        team1          (th/create-team* 1 {:profile-id (:id profile-user)})
        _              (th/create-team-role* {:team-id    (:id team1)
                                              :profile-id (:id profile-owner)
                                              :role       :editor})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      ;; team1 must be transferred (owner + multiple members) but is absent
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  []}
            out  (th/command! data)]

        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))))))

(t/deftest leave-organization-error-reassign-to-self
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        team1          (th/create-team* 1 {:profile-id (:id profile-user)})
        _              (th/create-team-role* {:team-id    (:id team1)
                                              :profile-id (:id profile-owner)
                                              :role       :editor})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      ;; reassign-to points to the profile that is leaving — not allowed
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  [{:id (:id team1) :reassign-to (:id profile-user)}]}
            out  (th/command! data)]

        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))))))

(t/deftest leave-organization-error-reassign-to-non-member
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        profile-other  (th/create-profile* 3 {:is-active true})
        ;; team1 has profile-user (owner) and profile-owner (editor) — NOT profile-other
        team1          (th/create-team* 1 {:profile-id (:id profile-user)})
        _              (th/create-team-role* {:team-id    (:id team1)
                                              :profile-id (:id profile-owner)
                                              :role       :editor})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      ;; profile-other is not a member of team1
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  [{:id (:id team1) :reassign-to (:id profile-other)}]}
            out  (th/command! data)]

        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))))))

(t/deftest all-team-members-in-organizations-returns-organization-id->boolean-map
  (let [profile-user  (th/create-profile* 201 {:is-active true})
        profile-other (th/create-profile* 202 {:is-active true})
        team          (th/create-team* 201 {:profile-id (:id profile-user)})
        _             (th/create-team-role* {:team-id (:id team)
                                             :profile-id (:id profile-other)
                                             :role :editor})
        team-member-ids (->> (th/db-query :team-profile-rel {:team-id (:id team)})
                             (map :profile-id)
                             (into #{}))
        organization-id-1      (uuid/random)
        organization-id-2      (uuid/random)
        calls         (atom [])]
    (with-redefs [cf/flags (conj cf/flags :admin-console)
                  nitrate/call (fn [_cfg method params]
                                 (swap! calls conj [method params])
                                 (case method
                                   :get-organization-membership {:is-member true
                                                                 :organization-id (:organization-id params)}
                                   :get-organization-members (get {organization-id-1 (vec team-member-ids)
                                                                   organization-id-2 [(:id profile-user)]}
                                                                  (:organization-id params)
                                                                  [])
                                   nil))]
      (let [out (th/command! {::th/type :all-team-members-in-organizations
                              ::rpc/profile-id (:id profile-user)
                              :team-id (:id team)
                              :organization-ids [organization-id-1 organization-id-2]})
            methods (map first @calls)
            membership-calls (count (filter #(= :get-organization-membership %) methods))
            get-members-calls (count (filter #(= :get-organization-members %) methods))]
        (t/is (th/success? out))
        (t/is (= {organization-id-1 true
                  organization-id-2 false}
                 (:result out)))
        (t/is (= 2 membership-calls))
        (t/is (= 2 get-members-calls))))))

(t/deftest all-team-members-in-organizations-fails-before-fetching-organization-members
  (let [profile-user  (th/create-profile* 203 {:is-active true})
        team          (th/create-team* 203 {:profile-id (:id profile-user)})
        organization-id-1      (uuid/random)
        organization-id-2      (uuid/random)
        calls         (atom [])]
    (with-redefs [cf/flags (conj cf/flags :admin-console)
                  nitrate/call (fn [_cfg method params]
                                 (swap! calls conj [method params])
                                 (case method
                                   :get-organization-membership (if (= (:organization-id params) organization-id-2)
                                                                  {:is-member false
                                                                   :organization-id (:organization-id params)}
                                                                  {:is-member true
                                                                   :organization-id (:organization-id params)})
                                   :get-organization-members []
                                   nil))]
      (let [out (th/command! {::th/type :all-team-members-in-organizations
                              ::rpc/profile-id (:id profile-user)
                              :team-id (:id team)
                              :organization-ids [organization-id-1 organization-id-2]})
            methods (map first @calls)]
        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :user-doesnt-belong-organization (th/ex-code (:error out))))
        (t/is (= 0 (count (filter #(= :get-organization-members %) methods))))))))

(t/deftest leave-organization-error-reassign-on-non-owned-team
  (let [profile-owner  (th/create-profile* 1 {:is-active true})
        profile-user   (th/create-profile* 2 {:is-active true})
        ;; profile-owner owns team1; profile-user is just a non-owner member
        team1          (th/create-team* 1 {:profile-id (:id profile-owner)})
        _              (th/create-team-role* {:team-id    (:id team1)
                                              :profile-id (:id profile-user)
                                              :role       :editor})
        organization-default-team (th/create-team* 99 {:profile-id (:id profile-user)})

        organization-id         (uuid/random)
        your-penpot-id (:id organization-default-team)

        organization-summary    (make-organization-summary
                                 :organization-id            organization-id
                                 :organization-name          "Test Org"
                                 :owner-id          (:id profile-owner)
                                 :your-penpot-teams [your-penpot-id]
                                 :organization-teams         [(:id team1)])]

    (with-redefs [nitrate/call (nitrate-call-mock organization-summary)]
      ;; profile-user is not the owner so providing reassign-to is invalid
      (let [data {::th/type        :leave-organization
                  ::rpc/profile-id (:id profile-user)
                  :id          organization-id
                  :name        "Test Org"
                  :default-team-id your-penpot-id
                  :teams-to-delete []
                  :teams-to-leave  [{:id (:id team1) :reassign-to (:id profile-owner)}]}
            out  (th/command! data)]

        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :not-valid-teams (th/ex-code (:error out))))))))

(defn- add-team-to-organization-nitrate-mock
  [{:keys [organization-id organization-summary organization-perms owner-id team-id sso-active? set-team-params viewer-ids]}]
  (fn [_cfg method params]
    (case method
      :get-organization-membership (if (= (:profile-id params) owner-id)
                                     {:is-member true :organization-id organization-id}
                                     {:is-member false :organization-id organization-id})
      :get-organization-members [owner-id]
      :get-team-organization {:organization nil}
      :get-organization-permissions organization-perms
      :set-team-organization (do
                               (when set-team-params
                                 (reset! set-team-params params))
                               {:id team-id})
      :get-organization-sso {:active sso-active?}
      :get-organization-summary (assoc organization-summary :teams [{:id team-id}])
      :add-profile-to-organization {:is-member true}
      :get-team-organization-viewers (vec viewer-ids)
      nil)))

(t/deftest add-team-to-organization-limits-organization-viewers
  (let [owner           (th/create-profile* 311 {:is-active true})
        org-owner       (th/create-profile* 312 {:is-active true})
        viewer          (th/create-profile* 313 {:is-active true})
        editor          (th/create-profile* 314 {:is-active true})
        team            (th/create-team* 311 {:profile-id (:id owner)})
        _               (th/create-team-role* {:team-id (:id team) :profile-id (:id viewer) :role :admin})
        _               (th/create-team-role* {:team-id (:id team) :profile-id (:id editor) :role :editor})
        organization-id (uuid/random)
        initializations (atom [])
        get-rel         (fn [profile]
                          (db/get th/*pool* :team-profile-rel {:team-id (:id team)
                                                               :profile-id (:id profile)}))]

    (with-redefs [cf/flags (conj cf/flags :admin-console)
                  nitrate/call (add-team-to-organization-nitrate-mock
                                {:organization-id organization-id
                                 :organization-summary {:id organization-id
                                                        :name "Moringa"
                                                        :owner-id (:id org-owner)
                                                        :teams []}
                                 :organization-perms {:owner-id (:id org-owner)
                                                      :permissions {:create-teams "any"
                                                                    :move-teams "always"
                                                                    :new-team-members "anyone"}}
                                 :owner-id (:id owner)
                                 :team-id (:id team)
                                 :sso-active? false
                                 :viewer-ids [(:id viewer)]})
                  teams/initialize-user-in-organization (fn [_ & args]
                                                          (swap! initializations conj (vec args)))]
      (let [out (th/command! {::th/type :add-team-to-organization
                              ::rpc/profile-id (:id owner)
                              :team-id (:id team)
                              :organization-id organization-id})]
        (t/is (th/success? out))
        (t/is (= #{[(:id viewer) organization-id nil nil (:id owner)]
                   [(:id editor) organization-id nil nil (:id owner)]}
                 (set @initializations)))
        (t/is (= 2 (count @initializations)))))

    (t/testing "the Viewer of the organization becomes viewer in the team"
      (let [rel (get-rel viewer)]
        (t/is (false? (:is-admin rel)))
        (t/is (false? (:can-edit rel)))))

    (t/testing "the Editor of the organization keeps their role"
      (t/is (true? (:can-edit (get-rel editor)))))

    (t/testing "the team owner keeps the team"
      (t/is (true? (:is-owner (get-rel owner)))))))

(def ^:private real-audit-submit audit/submit)

(defn- add-viewers-team-to-organization
  "Adds `team` to a new organization owned by `org-owner` where
  `viewer-ids` are Viewers, as `owner`. Answers the audit events named
  `event-name` it leaves, with their props decoded."
  [{:keys [owner org-owner team viewer-ids event-name]}]
  (let [organization-id (uuid/random)]
    (with-redefs [cf/flags          (conj cf/flags :admin-console)
                  audit/submit      real-audit-submit
                  cf/audit-persist? true
                  nitrate/call      (add-team-to-organization-nitrate-mock
                                     {:organization-id organization-id
                                      :organization-summary {:id organization-id
                                                             :name "Moringa"
                                                             :owner-id (:id org-owner)
                                                             :teams []}
                                      :organization-perms {:owner-id (:id org-owner)
                                                           :permissions {:create-teams "any"
                                                                         :move-teams "always"
                                                                         :new-team-members "anyone"}}
                                      :owner-id (:id owner)
                                      :team-id (:id team)
                                      :sso-active? false
                                      :viewer-ids viewer-ids})
                  teams/initialize-user-in-organization (fn [& _] nil)]
      (let [out (th/command! {::th/type :add-team-to-organization
                              ::rpc/profile-id (:id owner)
                              :team-id (:id team)
                              :organization-id organization-id})]
        (t/is (th/success? out))
        {:organization-id organization-id
         :events          (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name = ?" event-name])
                               (mapv #(update % :props db/decode-transit-pgobject)))}))))

(t/deftest add-team-to-organization-records-the-invitations-of-organization-viewers
  ;; The pending editor invitation of a Viewer becomes a viewer invitation,
  ;; recorded as the change made by hand by who brings the team in.
  (let [owner     (th/create-profile* 321 {:is-active true})
        org-owner (th/create-profile* 322 {:is-active true})
        viewer    (th/create-profile* 323 {:is-active true :email "viewer323@example.com"})
        team      (th/create-team* 321 {:profile-id (:id owner)})
        _         (th/create-team-role* {:team-id (:id team) :profile-id (:id viewer) :role :editor})
        _         (th/db-insert! :team-invitation
                                 {:id (uuid/random)
                                  :team-id (:id team)
                                  :org-id nil
                                  :email-to "viewer323@example.com"
                                  :created-by (:id owner)
                                  :role "editor"
                                  :valid-until (ct/in-future "48h")})

        {:keys [organization-id events]}
        (add-viewers-team-to-organization {:owner      owner
                                           :org-owner  org-owner
                                           :team       team
                                           :viewer-ids [(:id viewer)]
                                           :event-name "update-team-invitation-role"})]

    (t/is (= "viewer" (:role (th/db-get :team-invitation {:team-id (:id team)
                                                          :email-to "viewer323@example.com"}))))
    (t/is (= 1 (count events)))
    (t/is (= (:id owner) (:profile-id (first events))))
    (t/is (= {:organization-id organization-id
              :team-id (:id team)
              :email "viewer323@example.com"
              :role :viewer}
             (:props (first events))))))

(t/deftest add-team-to-organization-leaves-the-audit-entry-to-nitrate
  ;; Nitrate writes the complete `add-team-to-organization` entry when Penpot
  ;; calls its add-team endpoint; an RPC event of the same name would be a
  ;; second, bare entry in the organization's audit log.
  (let [[mdata _] (get-in th/*system* [:app.rpc/methods :add-team-to-organization])]
    (t/is (true? (::audit/skip mdata)))))

(t/deftest add-team-to-organization-gives-a-viewer-owned-team-to-the-organization-owner
  (let [owner     (th/create-profile* 331 {:is-active true})
        org-owner (th/create-profile* 332 {:is-active true})
        team      (th/create-team* 331 {:profile-id (:id owner)})

        {:keys [organization-id events]}
        (add-viewers-team-to-organization {:owner      owner
                                           :org-owner  org-owner
                                           :team       team
                                           :viewer-ids [(:id owner)]
                                           :event-name "transfer-team-ownership"})]

    (t/is (true? (:is-owner (th/db-get :team-profile-rel {:team-id (:id team)
                                                          :profile-id (:id org-owner)}))))
    (t/is (false? (:can-edit (th/db-get :team-profile-rel {:team-id (:id team)
                                                           :profile-id (:id owner)}))))
    (t/is (= 1 (count events)))
    (t/is (= (:id owner) (:profile-id (first events))))
    (t/is (= {:organization-id organization-id
              :team-id (:id team)
              :team-name (:name team)
              :previous-owner-id (:id owner)
              :new-owner-id (:id org-owner)}
             (:props (first events))))))

(t/deftest add-team-to-organization-sends-sso-emails-to-new-members-and-invitees
  (let [owner      (th/create-profile* 301 {:is-active true
                                            :fullname "Owner"
                                            :email "owner301@example.com"})
        member     (th/create-profile* 302 {:is-active true
                                            :fullname "Member"
                                            :email "member302@example.com"})
        team       (th/create-team* 301 {:profile-id (:id owner)})
        _          (th/create-team-role* {:team-id (:id team)
                                          :profile-id (:id member)
                                          :role :editor})
        organization-id     (uuid/random)
        organization-name   "SSO Org"
        organization-summary {:id organization-id
                              :name organization-name
                              :owner-id (:id owner)
                              :teams []}
        organization-perms  {:owner-id (:id owner)
                             :permissions {:create-teams "any"
                                           :move-teams "always"
                                           :new-team-members "members"}}
        sent       (atom [])
        set-team-params (atom nil)]

    (th/db-insert! :team-invitation
                   {:id (uuid/random)
                    :team-id (:id team)
                    :org-id nil
                    :email-to "external301@example.com"
                    :created-by (:id owner)
                    :role "editor"
                    :valid-until (ct/in-future "48h")})

    (with-redefs [cf/flags (conj cf/flags :admin-console)
                  nitrate/call (add-team-to-organization-nitrate-mock
                                {:organization-id organization-id
                                 :organization-summary organization-summary
                                 :organization-perms organization-perms
                                 :owner-id (:id owner)
                                 :team-id (:id team)
                                 :sso-active? true
                                 :set-team-params set-team-params})
                  teams/initialize-user-in-organization (fn [& _] nil)
                  eml/send-template (fn [_cfg params] (swap! sent conj params))]
      (let [out (th/command! {::th/type :add-team-to-organization
                              ::rpc/profile-id (:id owner)
                              :team-id (:id team)
                              :organization-id organization-id})]
        (t/is (th/success? out))))

    (t/is (= {:team-id (:id team)
              :organization-id organization-id
              :is-default false}
             @set-team-params))

    (let [emails (->> @sent (map :to) set)]
      (t/is (= 1 (count @sent)))
      (t/is (= #{"member302@example.com"} emails))
      (doseq [email-params @sent]
        (t/is (= organization-name (:organization-name email-params)))
        (t/is (= "organization-setup-sso" (::eml/template email-params)))))))

(t/deftest add-team-to-organization-deletes-external-invitations-for-unregistered-users
  (let [owner      (th/create-profile* 305 {:is-active true
                                            :fullname "Owner"
                                            :email "owner305@example.com"})
        member     (th/create-profile* 306 {:is-active true
                                            :fullname "Member"
                                            :email "member306@example.com"})
        team       (th/create-team* 305 {:profile-id (:id owner)})
        _          (th/create-team-role* {:team-id (:id team)
                                          :profile-id (:id member)
                                          :role :editor})
        organization-id     (uuid/random)
        organization-summary {:id organization-id
                              :name "Test Org"
                              :owner-id (:id owner)
                              :teams []}
        organization-perms  {:owner-id (:id owner)
                             :permissions {:create-teams "any"
                                           :move-teams "always"
                                           :new-team-members "members"}}]

    (th/db-insert! :team-invitation
                   {:id (uuid/random)
                    :team-id (:id team)
                    :org-id nil
                    :email-to "unregistered@example.com"
                    :created-by (:id owner)
                    :role "editor"
                    :valid-until (ct/in-future "48h")})
    (th/db-insert! :team-invitation
                   {:id (uuid/random)
                    :team-id (:id team)
                    :org-id nil
                    :email-to "unregistered2@example.com"
                    :created-by (:id owner)
                    :role "editor"
                    :valid-until (ct/in-future "48h")})

    (with-redefs [cf/flags (conj cf/flags :admin-console)
                  nitrate/call (add-team-to-organization-nitrate-mock
                                {:organization-id organization-id
                                 :organization-summary organization-summary
                                 :organization-perms organization-perms
                                 :owner-id (:id owner)
                                 :team-id (:id team)
                                 :sso-active? false})
                  teams/initialize-user-in-organization (fn [& _] nil)]
      (let [out (th/command! {::th/type :add-team-to-organization
                              ::rpc/profile-id (:id owner)
                              :team-id (:id team)
                              :organization-id organization-id})]
        (t/is (th/success? out))))

    (let [remaining (th/db-query :team-invitation {:team-id (:id team)})]
      (t/is (empty? remaining) "Both external invitations should be deleted"))))

(t/deftest create-team-in-organization-passes-association-to-nitrate
  (let [organization-id (uuid/random)
        team            {:id (uuid/random)
                         :created-at (ct/now)}
        params*         (atom nil)]
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (= method :set-team-organization)
                                   (reset! params* params))
                                 {:id (:id team)})]
      (nitrate/set-team-organization
       {}
       team
       {:organization-id organization-id
        :is-default false}))

    (t/is (= {:team-id (:id team)
              :organization-id organization-id
              :is-default false}
             @params*))))

(t/deftest add-team-to-organization-skips-sso-emails-when-sso-inactive
  (let [owner      (th/create-profile* 303 {:is-active true :email "owner303@example.com"})
        member     (th/create-profile* 304 {:is-active true :email "member304@example.com"})
        team       (th/create-team* 303 {:profile-id (:id owner)})
        _          (th/create-team-role* {:team-id (:id team)
                                          :profile-id (:id member)
                                          :role :editor})
        organization-id     (uuid/random)
        organization-summary {:id organization-id
                              :name "No SSO Org"
                              :owner-id (:id owner)
                              :teams []}
        organization-perms  {:owner-id (:id owner)
                             :permissions {:create-teams "any"
                                           :move-teams "always"
                                           :new-team-members "members"}}
        sent       (atom [])]

    (th/db-insert! :team-invitation
                   {:id (uuid/random)
                    :team-id (:id team)
                    :org-id nil
                    :email-to "external303@example.com"
                    :created-by (:id owner)
                    :role "editor"
                    :valid-until (ct/in-future "48h")})

    (with-redefs [cf/flags (conj cf/flags :admin-console)
                  nitrate/call (add-team-to-organization-nitrate-mock
                                {:organization-id organization-id
                                 :organization-summary organization-summary
                                 :organization-perms organization-perms
                                 :owner-id (:id owner)
                                 :team-id (:id team)
                                 :sso-active? false})
                  teams/initialize-user-in-organization (fn [& _] nil)
                  eml/send-template (fn [_cfg params] (swap! sent conj params))]
      (let [out (th/command! {::th/type :add-team-to-organization
                              ::rpc/profile-id (:id owner)
                              :team-id (:id team)
                              :organization-id organization-id})]
        (t/is (th/success? out))
        (t/is (empty? @sent))))))

;; The move-teams tests below simulate a second session: Nitrate answers
;; with the permissions as they are at the moment of the call, as if the
;; organization owner had changed them after the user opened the modal.

(defn- move-team-nitrate-mock
  [{:keys [owner-id team-id source-organization perms-by-organization-id calls]}]
  (fn [_cfg method params]
    (swap! calls conj method)
    (case method
      :get-organization-membership {:is-member true :organization-id (:organization-id params)}
      :get-organization-members [owner-id]
      :get-team-organization {:organization source-organization}
      :get-organization-permissions (get perms-by-organization-id (:organization-id params))
      :set-team-organization {:id team-id}
      :get-organization-sso {:active false}
      :get-organization-summary {:id (:organization-id params) :teams [{:id team-id}]}
      :get-team-organization-viewers []
      nil)))

(t/deftest remove-team-from-organization-follows-move-teams
  (doseq [[i move-teams allowed?] [[401 "always" true]
                                   [402 "myOrganizations" false]
                                   [403 "never" false]]]
    (t/testing move-teams
      (let [owner           (th/create-profile* i {:is-active true})
            team            (th/create-team* i {:profile-id (:id owner)})
            organization-id (uuid/random)
            calls           (atom [])]
        (with-redefs [cf/flags (conj cf/flags :admin-console)
                      nitrate/call (move-team-nitrate-mock
                                    {:owner-id (:id owner)
                                     :team-id (:id team)
                                     :perms-by-organization-id
                                     {organization-id {:owner-id (uuid/random)
                                                       :permissions {:move-teams move-teams}}}
                                     :calls calls})]
          (let [out (th/command! {::th/type :remove-team-from-organization
                                  ::rpc/profile-id (:id owner)
                                  :team-id (:id team)
                                  :organization-id organization-id
                                  :organization-name "Org"})]
            (if allowed?
              (t/is (th/success? out))
              (t/is (= :not-allowed (th/ex-code (:error out)))))
            (t/is (= allowed?
                     (contains? (set @calls) :remove-team-from-organization)))))))))

(t/deftest add-team-to-organization-move-follows-move-teams
  (doseq [[i desc move-teams same-owner? requester-owns-organization? allowed?]
          [[411 "myOrganizations, same owner" "myOrganizations" true false true]
           [412 "myOrganizations, other owner" "myOrganizations" false false false]
           [413 "never" "never" true false false]
           [414 "never, organization owner" "never" true true false]]]
    (t/testing desc
      (let [owner              (th/create-profile* i {:is-active true})
            team               (th/create-team* i {:profile-id (:id owner)})
            source-id          (uuid/random)
            target-id          (uuid/random)
            source-owner-id    (if requester-owns-organization? (:id owner) (uuid/random))
            target-owner-id    (if same-owner? source-owner-id (uuid/random))
            calls              (atom [])]
        (with-redefs [cf/flags (conj cf/flags :admin-console)
                      nitrate/call (move-team-nitrate-mock
                                    {:owner-id (:id owner)
                                     :team-id (:id team)
                                     :source-organization {:id source-id}
                                     :perms-by-organization-id
                                     {source-id {:owner-id source-owner-id
                                                 :permissions {:create-teams "any"
                                                               :move-teams move-teams}}
                                      target-id {:owner-id target-owner-id
                                                 :permissions {:create-teams "any"
                                                               :move-teams "always"}}}
                                     :calls calls})
                      teams/initialize-user-in-organization (fn [& _] nil)]
          (let [out (th/command! {::th/type :add-team-to-organization
                                  ::rpc/profile-id (:id owner)
                                  :team-id (:id team)
                                  :organization-id target-id})]
            (if allowed?
              (t/is (th/success? out))
              (t/is (= :not-allowed (th/ex-code (:error out)))))
            (t/is (= allowed?
                     (contains? (set @calls) :set-team-organization)))))))))

(t/deftest remove-team-from-organization-follows-move-team-restriction
  (doseq [[i restrictions-met allowed?] [[431 {:move-teams false} false]
                                         [432 {:move-teams true} true]]]
    (t/testing (str "move-teams restriction met=" (:move-teams restrictions-met))
      (let [owner           (th/create-profile* i {:is-active true})
            team            (th/create-team* i {:profile-id (:id owner)})
            organization-id (uuid/random)
            perms-params    (atom nil)
            calls           (atom [])]
        (with-redefs [cf/flags (conj cf/flags :admin-console)
                      nitrate/call
                      (fn [_cfg method params]
                        (swap! calls conj method)
                        (case method
                          :get-organization-membership {:is-member true :organization-id (:organization-id params)}
                          :get-organization-members [(:id owner)]
                          :get-team-organization {:organization nil}
                          :get-organization-permissions
                          (do
                            (reset! perms-params params)
                            {:owner-id (uuid/random)
                             :permissions {:move-teams "always"}
                             :restrictions-met restrictions-met})
                          :remove-team-from-organization nil
                          nil))]
          (let [out (th/command! {::th/type :remove-team-from-organization
                                  ::rpc/profile-id (:id owner)
                                  :team-id (:id team)
                                  :organization-id organization-id
                                  :organization-name "Org"})]
            (if allowed?
              (t/is (th/success? out))
              (t/is (= :not-allowed (th/ex-code (:error out)))))
            ;; the caller's profile-id travels to the permissions lookup
            (t/is (= (:id owner) (::rpc/profile-id @perms-params)))
            (t/is (= allowed?
                     (contains? (set @calls) :remove-team-from-organization)))))))))

(t/deftest add-team-to-organization-follows-move-and-create-restrictions
  (doseq [[i desc source-met target-met allowed?]
          [[441 "source move restriction not met" {:move-teams false} {:create-teams true} false]
           [442 "target create restriction not met" {:move-teams true} {:create-teams false} false]
           [443 "both met" {:move-teams true} {:create-teams true} true]]]
    (t/testing desc
      (let [owner           (th/create-profile* i {:is-active true})
            team            (th/create-team* i {:profile-id (:id owner)})
            source-id       (uuid/random)
            target-id       (uuid/random)
            org-owner-id    (uuid/random)
            perms-params    (atom [])
            calls           (atom [])]
        (with-redefs [cf/flags (conj cf/flags :admin-console)
                      nitrate/call
                      (fn [_cfg method params]
                        (swap! calls conj method)
                        (case method
                          :get-organization-membership {:is-member true :organization-id (:organization-id params)}
                          :get-organization-members [(:id owner)]
                          :get-team-organization
                          (do
                            (swap! perms-params conj params)
                            {:organization {:id source-id}})
                          :get-organization-permissions
                          (do
                            (swap! perms-params conj params)
                            (cond
                              (= (:organization-id params) source-id)
                              {:owner-id org-owner-id
                               :permissions {:create-teams "any" :move-teams "always"}
                               :restrictions-met source-met}
                              (= (:organization-id params) target-id)
                              {:owner-id org-owner-id
                               :permissions {:create-teams "any" :move-teams "always"}
                               :restrictions-met target-met}))
                          :set-team-organization {:id (:id team)}
                          :get-organization-sso {:active false}
                          :get-organization-summary {:id (:organization-id params) :teams [{:id (:id team)}]}
                          :get-team-organization-viewers []
                          nil))
                      teams/initialize-user-in-organization (fn [& _] nil)]
          (let [out (th/command! {::th/type :add-team-to-organization
                                  ::rpc/profile-id (:id owner)
                                  :team-id (:id team)
                                  :organization-id target-id})]
            (if allowed?
              (t/is (th/success? out))
              (t/is (= :not-allowed (th/ex-code (:error out)))))
            ;; every gating lookup carries the caller's profile-id
            (t/is (every? #(= (:id owner) (::rpc/profile-id %)) @perms-params))
            (t/is (= allowed?
                     (contains? (set @calls) :set-team-organization)))))))))

(t/deftest get-nitrate-activation-code-request
  (let [profile    (th/create-profile* 1 {:is-active true})
        nitrate-id "nitrate-instance-1"
        public-key "-----BEGIN PUBLIC KEY-----\nMIIB\n-----END PUBLIC KEY-----"
        now        (ct/now)]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  ct/now       (constantly now)
                  nitrate/call (fn [_cfg method _params]
                                 (t/is (= :get-identity method))
                                 {:nitrate-id nitrate-id
                                  :public-key public-key})]
      (let [out  (th/command! {::th/type :get-nitrate-activation-code-request
                               ::rpc/profile-id (:id profile)})
            body (-> (:result out)
                     (bc/b64->str)
                     (json/decode :key-fn json/read-kebab-key))]
        (t/is (th/success? out))
        (t/is (= {:nitrate-id nitrate-id
                  :public-key public-key
                  :email      (:email profile)
                  :iat        (ct/seconds now)}
                 body))

        (let [[_ method-fn] (get-in th/*system* [:app.rpc/methods :get-nitrate-activation-code-request])
              request       (assoc (th/make-dummy-request) :params {})
              params        (-> {::rpc/profile-id (:id profile)
                                 ::rpc/request-at now}
                                (with-meta {:app.http/request request}))
              result        (method-fn params)
              headers       (::http/headers (meta result))]
          (t/is (rph/wrapped? result))
          (t/is (= "text/plain" (get headers "content-type")))
          (t/is (= "attachment; filename=\"penpot-activation-code-request.txt\""
                   (get headers "content-disposition"))))))))

(t/deftest get-nitrate-activation-code-request-identity-unavailable
  (let [profile (th/create-profile* 1 {:is-active true})]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (fn [_cfg _method _params] nil)]
      (let [out (th/command! {::th/type :get-nitrate-activation-code-request
                              ::rpc/profile-id (:id profile)})]
        (t/is (not (th/success? out)))
        (t/is (th/ex-of-code? (:error out) :nitrate-identity-unavailable))))))

(t/deftest redeem-nitrate-activation-code-used
  (let [profile (th/create-profile* 1 {:is-active true})]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (fn [_cfg method _params]
                                 (t/is (= :redeem-activation-code method))
                                 (ex/raise :type :nitrate-http-error
                                           :status 409
                                           :hint "activation code already used"))]
      (let [out (th/command! {::th/type :redeem-nitrate-activation-code
                              ::rpc/profile-id (:id profile)
                              :activation-code "already-used-code"})]
        (t/is (not (th/success? out)))
        (t/is (th/ex-of-code? (:error out) :used-activation-code))))))

(t/deftest redeem-nitrate-activation-code-expired
  (let [profile (th/create-profile* 1 {:is-active true})]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (fn [_cfg method _params]
                                 (t/is (= :redeem-activation-code method))
                                 (ex/raise :type :nitrate-http-error
                                           :status 410
                                           :hint "activation code expired"))]
      (let [out (th/command! {::th/type :redeem-nitrate-activation-code
                              ::rpc/profile-id (:id profile)
                              :activation-code "expired-code"})]
        (t/is (not (th/success? out)))
        (t/is (th/ex-of-code? (:error out) :expired-activation-code))))))

(t/deftest redeem-nitrate-activation-code-invalid
  (let [profile (th/create-profile* 1 {:is-active true})]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (fn [_cfg method _params]
                                 (t/is (= :redeem-activation-code method))
                                 (ex/raise :type :nitrate-http-error
                                           :status 422
                                           :hint "invalid activation code"))]
      (let [out (th/command! {::th/type :redeem-nitrate-activation-code
                              ::rpc/profile-id (:id profile)
                              :activation-code "invalid-code"})]
        (t/is (not (th/success? out)))
        (t/is (th/ex-of-code? (:error out) :invalid-activation-code))))))
