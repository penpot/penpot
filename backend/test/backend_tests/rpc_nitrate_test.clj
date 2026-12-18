;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-nitrate-test
  (:require
   [app.auth.oidc :as oidc]
   [app.common.exceptions :as ex]
   [app.common.geom.point :as gpt]
   [app.common.json :as json]
   [app.common.schema :as sm]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.email :as eml]
   [app.http :as-alias http]
   [app.http.client :as http.client]
   [app.http.errors :as http-errors]
   [app.http.session :as session]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.nitrate :as nitrate]
   [app.nitrate.sso :as sso]
   [app.rpc :as rpc]
   [app.rpc.climit :as climit]
   [app.rpc.commands.nitrate]
   [app.rpc.commands.teams :as teams]
   [app.rpc.cond :as cond]
   [app.rpc.helpers :as rph]
   [app.rpc.permissions :as perms]
   [app.rpc.prepare :as prepare]
   [app.rpc.rlimit :as rlimit]
   [app.setup :as-alias setup]
   [app.storage :as sto]
   [app.util.cache :as cache]
   [app.util.services :as-alias sv]
   [backend-tests.helpers :as th]
   [buddy.core.codecs :as bc]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [integrant.core :as ig]
   [yetti.response :as-alias yres])
  (:import
   java.io.InputStream
   java.util.zip.ZipInputStream))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Helpers
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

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
                                     :organization-id (:id organization-summary)
                                     :default-team-id (->> (:teams organization-summary)
                                                           (filter :is-your-penpot)
                                                           first
                                                           :id)}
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

(defn- unauthorized-sso-policy-mock
  "Creates a mock for nitrate/get-sso-policy that reports an active SSO the
  session does not satisfy. Pass nil to leave the organization out of the
  nitrate payload."
  [organization-id]
  (fn [_cfg _organization-id _team-id _profile-id]
    {:organization-id organization-id
     :active          true
     :has-issuer      true
     :exempt          false}))

(defn- as-organization-member
  "Wraps `call-mock` so Nitrate reports the profile as a member of every
  organization, which lets the SSO gate check the organizations a request
  names."
  [call-mock]
  (fn [cfg method params]
    (if (= method :get-organization-membership)
      {:is-member       true
       :organization-id (:organization-id params)}
      (call-mock cfg method params))))

(def ^:private team-and-organization-mdata
  "Metadata of a method that takes a team and an organization."
  {::sv/name   "team-and-organization"
   ::sm/params [:map
                [:team-id ::sm/uuid]
                [:organization-id ::sm/uuid]]})

(defn- wrap-sso-pipeline
  "Builds the production preparation and SSO gate pipeline around `handler`
  for method metadata `mdata`."
  [handler mdata]
  (let [gate (#'sso/wrap-nitrate-sso nil handler mdata)]
    (#'prepare/wrap-prepare nil gate mdata)))

(defn- sso-gate-error
  "Builds the SSO gate around a handler that must never be reached, and
  returns the exception it raises for `params`."
  [mdata params cfg]
  (let [handler (fn [_cfg _params] ::handler-called)
        wrapped (binding [cf/flags (conj cf/flags :admin-console)]
                  (wrap-sso-pipeline handler mdata))]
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

(t/deftest nitrate-sso-required-error-resolves-the-team-from-the-file
  (t/testing "the workspace path, where the file id arrives as :id, still reports the team"
    (let [profile         (th/create-profile* 1 {:is-active true})
          file            (th/create-file* 1 {:profile-id (:id profile)
                                              :project-id (:default-project-id profile)})
          organization-id (uuid/random)]
      (with-redefs [nitrate/get-sso-policy (unauthorized-sso-policy-mock organization-id)]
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
    (let [profile         (th/create-profile* 601 {:is-active true})
          team-id         (:default-team-id profile)
          organization-id (uuid/random)]
      ;; The nitrate payload carries no organization-id here, so the one from
      ;; the request params is the only one left to report.
      (with-redefs [nitrate/call           (as-organization-member (constantly nil))
                    nitrate/get-sso-policy (unauthorized-sso-policy-mock nil)]
        (let [data (ex-data (sso-gate-error team-and-organization-mdata
                                            {::rpc/profile-id (:id profile)
                                             :team-id team-id
                                             :organization-id organization-id}
                                            th/*system*))]
          (t/is (= organization-id (:organization-id data)))
          (t/is (= team-id (:team-id data))))))))

(t/deftest nitrate-sso-required-error-resolves-the-team-with-a-known-organization
  (t/testing "knowing the organization does not stop the team lookup"
    (let [profile         (th/create-profile* 1 {:is-active true})
          file            (th/create-file* 1 {:profile-id (:id profile)
                                              :project-id (:default-project-id profile)})
          organization-id (uuid/random)]
      (with-redefs [nitrate/call           (as-organization-member (constantly nil))
                    nitrate/get-sso-policy (unauthorized-sso-policy-mock nil)]
        (let [data (ex-data (sso-gate-error {::sm/params [:map
                                                          [:organization-id ::sm/uuid]
                                                          [:file-id ::sm/uuid]]}
                                            {::rpc/profile-id (:id profile)
                                             :organization-id organization-id
                                             :file-id (:id file)}
                                            th/*system*))]
          (t/is (= organization-id (:organization-id data)))
          (t/is (= (:default-team-id profile) (:team-id data))))))))

(t/deftest nitrate-sso-required-error-reaches-the-client-in-the-401-body
  (t/testing "the ids survive the http error response, not only the exception"
    (let [profile         (th/create-profile* 602 {:is-active true})
          team-id         (:default-team-id profile)
          organization-id (uuid/random)]
      (with-redefs [nitrate/get-sso-policy (unauthorized-sso-policy-mock organization-id)]
        (let [cause    (sso-gate-error team-and-organization-mdata
                                       {::rpc/profile-id (:id profile)
                                        :team-id team-id}
                                       th/*system*)
              response (http-errors/handle cause {})
              body     (::yres/body response)]
          (t/is (= 401 (::yres/status response)))
          (t/is (= :nitrate-sso-required (:code body)))
          (t/is (= organization-id (:organization-id body)))
          (t/is (= team-id (:team-id body))))))))

(defn- sso-gate
  "Builds the SSO gate of a method that takes a team and an organization,
  around a handler that answers ::handler-called."
  []
  (binding [cf/flags (conj cf/flags :admin-console)]
    (wrap-sso-pipeline (fn [_cfg _params] ::handler-called) team-and-organization-mdata)))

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
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method params]
                                  (when (= method :get-organization-sso)
                                    (swap! lookups conj params)
                                    {:active true
                                     :issuer "https://idp.example.com"
                                     :organization-id organization-id
                                     :exempt true})))
                  audit/submit (fn [_cfg event] (swap! events conj event) nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      ;; The second request is served from the cache.
      (t/is (= ::handler-called (gate th/*system* params)))
      ;; Nitrate needs the profile to tell whether it is on the list.
      (t/is (= [profile-id] (map ::rpc/profile-id @lookups)))
      (t/is (empty? @events)))))

(t/deftest sso-gate-checks-a-profile-again-after-it-leaves-the-exceptions-list
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        exempt          (atom true)
        gate            (sso-gate)
        params          (sso-gate-params profile-id organization-id)]
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method _params]
                                  (when (= method :get-organization-sso)
                                    {:active true
                                     :issuer "https://idp.example.com"
                                     :organization-id organization-id
                                     :exempt @exempt})))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      (reset! exempt false)
      (sso/invalidate-organization-sso-cache-for-profile organization-id profile-id)
      (let [cause (try (gate th/*system* params) nil
                       (catch Throwable cause cause))]
        (t/is (= :nitrate-sso-required (:code (ex-data cause))))))))

(t/deftest sso-gate-keeps-other-profiles-cached-when-one-leaves-the-exceptions-list
  (let [profile-id      (uuid/random)
        other-id        (uuid/random)
        organization-id (uuid/random)
        lookups         (atom 0)
        gate            (sso-gate)]
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method _params]
                                  (when (= method :get-organization-sso)
                                    (swap! lookups inc)
                                    {:active true
                                     :issuer "https://idp.example.com"
                                     :organization-id organization-id
                                     :exempt true})))
                  audit/submit (constantly nil)]
      (gate th/*system* (sso-gate-params other-id organization-id))
      (sso/invalidate-organization-sso-cache-for-profile organization-id profile-id)
      (gate th/*system* (sso-gate-params other-id organization-id))
      (t/is (= 1 @lookups)))))

(defn- sso-gate-token-params
  "Request params for `profile-id` in `organization-id` authenticated by an
  access token: the profile is known but the request has no session."
  [profile-id organization-id]
  (with-meta {::rpc/profile-id profile-id
              :organization-id organization-id}
    {::http/request {}}))

(defn- audited-prepared-gate
  [handler mdata]
  (binding [cf/flags (conj cf/flags :admin-console)
            cf/audit-persist? true]
    (#'rpc/wrap-audit nil (#'sso/wrap-nitrate-sso nil handler mdata) mdata)))

(defn- prepared-audit-params
  [profile-id refs]
  (with-meta {::rpc/profile-id profile-id}
    {::http/request {}
     ::rpc/prepared true
     ::rpc/sso-refs refs}))

(t/deftest move-audit-scope-uses-the-policy-for-each-handler-team
  (let [profile-id (uuid/random)
        source     (uuid/random)
        dest       (uuid/random)
        source-org (uuid/random)
        dest-org   (uuid/random)
        refs       [{:type :team :id source :team-id source}
                    {:type :team :id dest :team-id dest}]
        events     (atom [])
        calls      (atom 0)
        gate       (audited-prepared-gate
                    (fn [_ _]
                      (with-meta {:ok true}
                        {::audit/props {:source-team-id source :dest-team-id dest}}))
                    {::sv/name "move-files"})
        params     (assoc (prepared-audit-params profile-id refs)
                          :move-audit-scope :forged)]
    (with-redefs [nitrate/get-sso-policy (fn [_ _ team-id _]
                                           (swap! calls inc)
                                           {:active false
                                            :organization-id (if (= team-id source) source-org dest-org)})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (gate {::rpc/module "main"} params)
      ;; The second request uses the cached policies, even if Nitrate is down.
      (with-redefs [nitrate/get-sso-policy (fn [& _] (throw (ex-info "unavailable" {})))]
        (gate {::rpc/module "main"} params))
      (t/is (= 2 @calls))
      (t/is (= 2 (count @events)))
      (t/is (every? #(= {:source {:team-id source :organization-id source-org :status "known"}
                         :destination {:team-id dest :organization-id dest-org :status "known"}}
                        (get-in % [:props :move-audit-scope]))
                    @events)))))

(t/deftest move-audit-scope-does-not-associate-a-changed-team-or-absent-config
  (let [profile-id (uuid/random)
        prepared   (uuid/random)
        actual     (uuid/random)
        dest       (uuid/random)
        events     (atom [])
        gate       (audited-prepared-gate
                    (fn [_ _]
                      (with-meta {:ok true}
                        {::audit/props {:source-team-id actual :dest-team-id dest}}))
                    {::sv/name "move-files"})
        params     (prepared-audit-params profile-id
                                          [{:type :team :id prepared :team-id prepared}
                                           {:type :team :id dest :team-id dest}])]
    (with-redefs [nitrate/get-sso-policy (fn [_ _ team-id _]
                                           {:active false
                                            :organization-id (when (= team-id prepared) (uuid/random))})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (gate {::rpc/module "main"} params)
      (t/is (= {:source {:team-id actual :organization-id nil :status "unknown"}
                :destination {:team-id dest :organization-id nil :status "unknown"}}
               (get-in (first @events) [:props :move-audit-scope]))))))

(t/deftest move-audit-scope-can-name-the-same-organization-on-both-sides
  (let [profile-id (uuid/random)
        source     (uuid/random)
        dest       (uuid/random)
        org        (uuid/random)
        events     (atom [])
        gate       (audited-prepared-gate
                    (fn [_ _]
                      (with-meta {:ok true}
                        {::audit/props {:source-team-id source :dest-team-id dest}}))
                    {::sv/name "move-files"})
        params     (prepared-audit-params profile-id
                                          [{:type :team :id source :team-id source}
                                           {:type :team :id dest :team-id dest}])]
    (with-redefs [nitrate/get-sso-policy (fn [& _] {:active false :organization-id org})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (gate {::rpc/module "main"} params)
      (t/is (= {:source {:team-id source :organization-id org :status "known"}
                :destination {:team-id dest :organization-id org :status "known"}}
               (get-in (first @events) [:props :move-audit-scope]))))))

(t/deftest move-audit-policy-outage-preserves-gate-failure
  (let [profile-id (uuid/random)
        team-id    (uuid/random)
        events     (atom [])
        gate       (audited-prepared-gate (fn [_ _] :unexpected) {::sv/name "move-files"})
        params     (prepared-audit-params profile-id [{:type :team :id team-id :team-id team-id}])]
    (with-redefs [nitrate/get-sso-policy (fn [& _] (ex/raise :type :nitrate-unavailable))
                  audit/submit (fn [_ event] (swap! events conj event))]
      (t/is (= :nitrate-unavailable
               (:type (ex-data (try (gate {::rpc/module "main"} params)
                                    (catch Exception e e))))))
      (t/is (empty? @events)))))

(t/deftest operation-audit-includes-exemptions-from-initial-and-rechecked-references
  (let [profile-id (uuid/random)
        org-a      (uuid/random)
        org-b      (uuid/random)
        team-a     (uuid/random)
        team-b     (uuid/random)
        file-id    (uuid/random)
        gained-id  (uuid/random)
        refs       [{:type :team :id team-a :team-id team-a}
                    {:type :file :id file-id :team-id team-b}]
        params     (vary-meta (prepared-audit-params profile-id refs)
                              assoc ::rpc/recheck
                              (fn [_] [(first refs) (second refs)
                                       {:type :file :id gained-id :team-id team-b}]))
        events     (atom [])
        gate       (audited-prepared-gate
                    (fn [_ params]
                      (t/is (nil? (::audit/sso-exemptions (meta params))))
                      (with-meta {:ok true} {::audit/replace-props {:business true
                                                                    :sso-exemptions :forged}}))
                    {::sv/name "test-exemptions"})]
    (with-redefs [nitrate/get-sso-policy (fn [_ _ team-id _]
                                           {:active true :has-issuer true :exempt true
                                            :organization-id (if (= team-id team-a) org-a org-b)})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (t/is (= {:ok true} (gate {::rpc/module "main"} params)))
      (t/is (= 1 (count @events)))
      (t/is (= {:business true
                :sso-exemptions [{:organization-id org-a :team-id team-a
                                  :resource {:type :team :id team-a}}
                                 {:organization-id org-b :team-id team-b
                                  :resource {:type :file :id file-id}}
                                 {:organization-id org-b :team-id team-b
                                  :resource {:type :file :id gained-id}}]}
               (:props (first @events)))))))

(t/deftest operation-audit-does-not-trust-exemption-params-or-share-request-state
  (let [profile-id (uuid/random)
        org-id     (uuid/random)
        team-id    (uuid/random)
        ref        {:type :team :id team-id :team-id team-id}
        events     (atom [])
        gate       (audited-prepared-gate (fn [_ _] {:ok true})
                                          {::sv/name "test-isolation"})
        params     (assoc (prepared-audit-params profile-id [ref]) :sso-exemptions :forged)
        granted    (vary-meta params assoc ::http/request
                              {::session/session {:profile-id profile-id
                                                  :props {:sso {org-id (ct/in-future {:hours 1})}}}})]
    (with-redefs [nitrate/get-sso-policy (fn [& _] {:active true :has-issuer true :exempt true
                                                    :organization-id org-id})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (gate {::rpc/module "main"} params)
      (gate {::rpc/module "main"} granted)
      (t/is (= 2 (count @events)))
      (t/is (= [{:organization-id org-id :team-id team-id
                 :resource {:type :team :id team-id}}]
               (get-in (first @events) [:props :sso-exemptions])))
      (t/is (= "rpc-v1" (get-in (first @events) [:context :sso-audit-provenance])))
      (t/is (nil? (get-in (second @events) [:context :sso-audit-provenance])))
      (t/is (not (contains? (:props (second @events)) :sso-exemptions))))))

(t/deftest operation-audit-does-not-emit-on-denial-or-handler-failure
  (let [profile-id (uuid/random)
        org-id     (uuid/random)
        team-id    (uuid/random)
        params     (prepared-audit-params profile-id [{:type :team :id team-id :team-id team-id}])
        events     (atom [])
        denied     (audited-prepared-gate (fn [_ _] :unexpected) {::sv/name "denied"})
        failing    (audited-prepared-gate (fn [_ _] (throw (ex-info "failure" {})))
                                          {::sv/name "failing"})]
    (with-redefs [nitrate/get-sso-policy (fn [& _] {:active true :has-issuer true :exempt false
                                                    :organization-id org-id})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (t/is (thrown? Exception (denied {::rpc/module "main"} params))))
    (sso/invalidate-organization-sso-cache-for-profile org-id profile-id)
    (with-redefs [nitrate/get-sso-policy (fn [& _] {:active true :has-issuer true :exempt true
                                                    :organization-id org-id})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (t/is (thrown? Exception (failing {::rpc/module "main"} params))))
    (t/is (empty? @events))))

(t/deftest operation-audit-respects-skip-and-disabled-audit
  (let [profile-id (uuid/random)
        org-id     (uuid/random)
        team-id    (uuid/random)
        params     (prepared-audit-params profile-id [{:type :team :id team-id :team-id team-id}])
        events     (atom [])
        handler    (fn [_ params]
                     (t/is (nil? (::audit/sso-exemptions (meta params))))
                     :ok)
        skip       (audited-prepared-gate handler {::sv/name "skip" ::audit/skip true})
        disabled   (binding [cf/flags (conj cf/flags :admin-console)
                             cf/audit-persist? false
                             cf/webhooks-enabled? false
                             cf/telemetry-enabled? false]
                     (#'rpc/wrap-audit nil
                                       (#'sso/wrap-nitrate-sso nil handler {::sv/name "disabled"})
                                       {::sv/name "disabled"}))]
    (with-redefs [nitrate/get-sso-policy (fn [& _] {:active true :has-issuer true :exempt true
                                                    :organization-id org-id})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (t/is (= :ok (skip {::rpc/module "main"} params)))
      (t/is (= :ok (disabled {::rpc/module "main"} params)))
      (t/is (empty? @events)))))

(t/deftest concurrent-requests-keep-exemptions-isolated
  (let [profile-id (uuid/random)
        org-id     (uuid/random)
        team-id    (uuid/random)
        ref        {:type :team :id team-id :team-id team-id}
        params     (prepared-audit-params profile-id [ref])
        granted    (vary-meta params assoc ::http/request
                              {::session/session {:profile-id profile-id
                                                  :props {:sso {org-id (ct/in-future {:hours 1})}}}})
        events     (atom [])
        gate       (audited-prepared-gate (fn [_ _] {:ok true}) {::sv/name "concurrent"})]
    (with-redefs [nitrate/get-sso-policy (fn [& _] {:active true :has-issuer true :exempt true
                                                    :organization-id org-id})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (let [first-request  (future (gate {::rpc/module "main"} params))
            second-request (future (gate {::rpc/module "main"} granted))]
        @first-request
        @second-request)
      (t/is (= 2 (count @events)))
      (t/is (= 1 (count (filter #(contains? (:props %) :sso-exemptions) @events)))))))

(t/deftest inactive-sso-policy-does-not-add-an-exemption
  (let [profile-id (uuid/random)
        team-id    (uuid/random)
        params     (prepared-audit-params profile-id [{:type :team :id team-id :team-id team-id}])
        events     (atom [])
        gate       (audited-prepared-gate (fn [_ _] :ok) {::sv/name "inactive"})]
    (with-redefs [nitrate/get-sso-policy (fn [& _] {:active false :exempt true
                                                    :organization-id (uuid/random)})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (t/is (= :ok (gate {::rpc/module "main"} params)))
      (t/is (= 1 (count @events)))
      (t/is (not (contains? (:props (first @events)) :sso-exemptions))))))

(t/deftest explicit-organization-rejects-a-mismatched-cached-policy
  (let [profile-id (uuid/random)
        org-a      (uuid/random)
        org-b      (uuid/random)
        entry      {:organization-id org-b
                    :profile-id profile-id
                    :policy {:organization-id org-b :active false}}
        gate       (audited-prepared-gate (fn [_ _] :unexpected) {::sv/name "cached-organization"})
        params     (prepared-audit-params profile-id [{:type :organization :id org-a}])]
    (cache/get @#'sso/organization-sso-policy-cache [profile-id [:organization org-a]]
               (constantly entry))
    (t/is (= :nitrate-unavailable
             (:type (ex-data (try (gate {::rpc/module "main"} params)
                                  (catch Exception e e))))))))

(t/deftest strict-organization-policy-rejects-a-different-organization
  (let [org-a (uuid/random)
        org-b (uuid/random)]
    (with-redefs [nitrate/call (fn [& _] {:organization-id org-b :active false})]
      (t/is (= :nitrate-unavailable
               (:type (ex-data (try (nitrate/get-sso-policy {} org-a nil (uuid/random))
                                    (catch Exception e e)))))))))

(t/deftest strict-organization-policy-preserves-confirmed-absence
  (with-redefs [nitrate/call (constantly nil)]
    (t/is (= {:organization-id nil :active false :has-issuer false :exempt false}
             (nitrate/get-sso-policy {} (uuid/random) nil (uuid/random))))))

(t/deftest sso-gate-lets-an-exempt-profile-through-with-an-access-token
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        lookups         (atom [])
        gate            (sso-gate)]
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method params]
                                  (when (= method :get-organization-sso)
                                    (swap! lookups conj params)
                                    {:active true
                                     :issuer "https://idp.example.com"
                                     :organization-id organization-id
                                     :exempt (= profile-id (::rpc/profile-id params))})))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called
               (gate th/*system* (sso-gate-token-params profile-id organization-id))))
      (t/is (= [profile-id] (map ::rpc/profile-id @lookups))))))

(t/deftest sso-gate-blocks-a-non-exempt-profile-with-an-access-token
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        gate            (sso-gate)]
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method _params]
                                  (when (= method :get-organization-sso)
                                    {:active true
                                     :issuer "https://idp.example.com"
                                     :organization-id organization-id
                                     :exempt false})))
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
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method _params]
                                  (when (= method :get-organization-sso)
                                    {:active true
                                     :issuer "https://idp.example.com"
                                     :organization-id organization-id
                                     :exempt true})))
                  audit/submit (fn [_cfg event] (swap! events conj event) nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      (t/is (empty? @events)))))

(t/deftest sso-gate-does-not-emit-separate-exception-events
  (let [profile         (th/create-profile* 603 {:is-active true})
        profile-id      (:id profile)
        team            (th/create-team* 603 {:profile-id profile-id})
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
      (t/is (= ::handler-called (gate th/*system* (params-for-team (:default-team-id profile)))))
      (t/is (= ::handler-called (gate th/*system* (params-for-team (:id team)))))
      (t/is (empty? @events)))))

(t/deftest sso-gate-does-not-emit-separate-events-for-multiple-resources
  (let [profile         (th/create-profile* 701 {:is-active true})
        profile-id      (:id profile)
        other-team      (th/create-team* 702 {:profile-id profile-id})
        other-project   (th/create-project* 702 {:profile-id profile-id
                                                 :team-id (:id other-team)})
        other-file      (th/create-file* 702 {:profile-id profile-id
                                              :project-id (:id other-project)})
        organization-id (uuid/random)
        share-id        (uuid/random)
        secret          "must-not-be-audited"
        events          (atom [])
        gate            (binding [cf/flags (conj cf/flags :admin-console)]
                          (wrap-sso-pipeline
                           (fn [_cfg _params] ::handler-called)
                           {::sv/name   "update-file"
                            ::sm/params [:map
                                         [:team-id ::sm/uuid]
                                         [:file-id ::sm/uuid]
                                         [:share-id {:optional true} ::sm/uuid]]}))
        params          (with-meta {::rpc/profile-id profile-id
                                    :team-id (:default-team-id profile)
                                    :file-id (:id other-file)
                                    :share-id share-id
                                    :secret secret}
                          {::http/request {::session/session {:profile-id profile-id}}})]
    (with-redefs [nitrate/call (fn [_cfg method _params]
                                 (when (= method :get-organization-sso-by-team)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id organization-id
                                    :exempt true}))
                  audit/submit (fn [_cfg event] (swap! events conj event) nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      (t/is (empty? @events)))))

(t/deftest sso-gate-does-not-emit-separate-events-for-multiple-organizations
  (let [profile         (th/create-profile* 703 {:is-active true})
        profile-id      (:id profile)
        first-team      (:default-team-id profile)
        second-team     (th/create-team* 704 {:profile-id profile-id})
        third-team      (th/create-team* 705 {:profile-id profile-id})
        first-org-id    (uuid/random)
        second-org-id   (uuid/random)
        events          (atom [])
        gate            (fn [method-name]
                          (binding [cf/flags (conj cf/flags :admin-console)]
                            (wrap-sso-pipeline
                             (fn [_cfg _params] ::handler-called)
                             {::sv/name   method-name
                              ::sm/params [:map [:team-id ::sm/uuid]]})))
        params          (fn [team-id]
                          (with-meta {::rpc/profile-id profile-id
                                      :team-id team-id}
                            {::http/request {::session/session {:profile-id profile-id}}}))]
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (= method :get-organization-sso-by-team)
                                   (if (#{first-team (:id second-team)} (:team-id params))
                                     {:active true
                                      :issuer "https://idp.example.com"
                                      :organization-id first-org-id
                                      :exempt true}
                                     {:active true
                                      :issuer "https://idp.example.com"
                                      :organization-id second-org-id
                                      :exempt true})))
                  audit/submit (fn [_cfg event] (swap! events conj event) nil)]
      (t/is (= ::handler-called ((gate "method-a") th/*system* (params first-team))))
      (t/is (= ::handler-called ((gate "method-b") th/*system* (params (:id second-team)))))
      (t/is (= ::handler-called ((gate "method-b") th/*system* (params (:id third-team)))))
      (t/is (empty? @events)))))

(t/deftest sso-gate-does-not-emit-separate-events-after-profile-invalidation
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        events          (atom [])
        gate            (sso-gate)
        params          (sso-gate-params profile-id organization-id)]
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method _params]
                                  (when (= method :get-organization-sso)
                                    {:active true
                                     :issuer "https://idp.example.com"
                                     :organization-id organization-id
                                     :exempt true})))
                  audit/submit (fn [_cfg event] (swap! events conj event) nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      (t/is (= ::handler-called (gate th/*system* params)))
      (t/is (empty? @events))
      (sso/invalidate-organization-sso-cache-for-profile organization-id profile-id)
      (t/is (= ::handler-called (gate th/*system* params)))
      (t/is (empty? @events)))))

(t/deftest sso-gate-does-not-submit-an-independent-audit-event
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        attempts        (atom 0)
        events          (atom [])
        gate            (sso-gate)
        params          (sso-gate-params profile-id organization-id)]
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method _params]
                                  (when (= method :get-organization-sso)
                                    {:active true
                                     :issuer "https://idp.example.com"
                                     :organization-id organization-id
                                     :exempt true})))
                  audit/submit (fn [_cfg event]
                                 (when (= 1 (swap! attempts inc))
                                   (ex/raise :type :internal
                                             :hint "audit unavailable"))
                                 (swap! events conj event)
                                 nil)]
      (t/is (= ::handler-called (gate th/*system* params)))
      (t/is (= ::handler-called (gate th/*system* params)))
      (t/is (zero? @attempts))
      (t/is (empty? @events)))))

(t/deftest sso-gate-denies-when-the-exceptions-lookup-fails
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        available       (atom false)
        gate            (sso-gate)
        params          (sso-gate-params profile-id organization-id)]
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method _params]
                                  (when (= method :get-organization-sso)
                                    (when-not @available
                                      (ex/raise :type :nitrate-unavailable
                                                :hint "nitrate is unavailable"))
                                    {:active true
                                     :issuer "https://idp.example.com"
                                     :organization-id organization-id
                                     :exempt false})))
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

;; The organization of the team, project, or file a request reaches decides
;; its SSO check, whatever organization id the client adds to the request.

(defn- method-sso-gate
  "Builds the SSO gate the way the registry builds it for the RPC method
  `type`, around a handler that answers ::handler-called."
  [type]
  (let [[mdata _] (get-in th/*system* [:app.rpc/methods type])]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (wrap-sso-pipeline (fn [_cfg _params] ::handler-called) mdata))))

(defn- organization-sso-mock
  "Nitrate where `team-sso` answers for the organization of `team-id`, and
  `organizations` maps an organization id to its SSO. Any other team or
  organization is unknown to it."
  [team-id team-sso organizations]
  (fn [_cfg method params]
    (case method
      :get-organization-sso-by-team (when (= team-id (:team-id params)) team-sso)
      :get-organization-sso         (get organizations (:organization-id params))
      nil)))

(defn- active-sso
  [organization-id]
  {:active true
   :issuer "https://idp.example.com"
   :organization-id organization-id})

(defn- sso-gate-call
  "Runs `gate` for `profile-id` with `params`, from a session that holds no
  organization SSO entry. Returns the exception it raises, or its result."
  [gate profile-id params]
  (try
    (gate th/*system* (with-meta (assoc params ::rpc/profile-id profile-id)
                        {::http/request {::session/session {:profile-id profile-id}}}))
    (catch Throwable cause
      cause)))

(defn- organization-sso-fixture
  "A profile whose default team belongs to an organization with active SSO,
  with a file in that team and an organization without active SSO."
  []
  (let [profile                  (th/create-profile* 1 {:is-active true})
        team-id                  (:default-team-id profile)
        project-id               (:default-project-id profile)
        file                     (th/create-file* 1 {:profile-id (:id profile)
                                                     :project-id project-id})
        organization-id          (uuid/random)
        inactive-organization-id (uuid/random)]
    {:profile-id               (:id profile)
     :team-id                  team-id
     :project-id               project-id
     :file-id                  (:id file)
     :page-id                  (get-in file [:data :pages 0])
     :organization-id          organization-id
     :inactive-organization-id inactive-organization-id
     :nitrate-call             (organization-sso-mock team-id
                                                      (active-sso organization-id)
                                                      {organization-id          (active-sso organization-id)
                                                       inactive-organization-id {:active false
                                                                                 :organization-id inactive-organization-id}})}))

(defn- sso-required-for-the-owning-organization?
  "True when `type` with `params` plus `organization-id` is refused for the SSO
  of the organization that owns the team of `fixture`."
  [{:keys [profile-id team-id nitrate-call] :as fixture} type params organization-id]
  (with-redefs [nitrate/call nitrate-call
                audit/submit (constantly nil)]
    (let [data (ex-data (sso-gate-call (method-sso-gate type) profile-id
                                       (assoc params :organization-id organization-id)))]
      (and (= :nitrate-sso-required (:code data))
           (= (:organization-id fixture) (:organization-id data))
           (= team-id (:team-id data))))))

(t/deftest sso-gate-get-team-ignores-an-unknown-organization-id
  (let [{:keys [team-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-owning-organization?
           fixture :get-team {:id team-id} (uuid/random)))))

(t/deftest sso-gate-get-team-ignores-an-organization-without-active-sso
  (let [{:keys [team-id inactive-organization-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-owning-organization?
           fixture :get-team {:id team-id} inactive-organization-id))))

(t/deftest sso-gate-get-projects-ignores-an-unknown-organization-id
  (let [{:keys [team-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-owning-organization?
           fixture :get-projects {:team-id team-id} (uuid/random)))))

(t/deftest sso-gate-get-projects-ignores-an-organization-without-active-sso
  (let [{:keys [team-id inactive-organization-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-owning-organization?
           fixture :get-projects {:team-id team-id} inactive-organization-id))))

(t/deftest sso-gate-get-file-ignores-an-unknown-organization-id
  (let [{:keys [file-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-owning-organization?
           fixture :get-file {:id file-id} (uuid/random)))))

(t/deftest sso-gate-get-file-ignores-an-organization-without-active-sso
  (let [{:keys [file-id inactive-organization-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-owning-organization?
           fixture :get-file {:id file-id} inactive-organization-id))))

(t/deftest sso-gate-get-file-is-refused-for-the-owning-organization-id
  (let [{:keys [file-id organization-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-owning-organization?
           fixture :get-file {:id file-id} organization-id))))

(t/deftest sso-gate-get-file-ignores-another-team-id
  (let [{:keys [profile-id team-id file-id organization-id nitrate-call]} (organization-sso-fixture)
        ;; A team of the same member outside any organization with SSO.
        other-team                                                       (th/create-team* 1 {:profile-id profile-id})]
    (with-redefs [nitrate/call nitrate-call
                  audit/submit (constantly nil)]
      (let [data (ex-data (sso-gate-call (method-sso-gate :get-file) profile-id
                                         {:id file-id :team-id (:id other-team)}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= team-id (:team-id data)))))))

(t/deftest sso-gate-get-file-ignores-a-project-of-another-team
  (let [{:keys [profile-id team-id file-id organization-id nitrate-call]} (organization-sso-fixture)
        other-team                                                       (th/create-team* 1 {:profile-id profile-id})
        other-project                                                    (th/create-project* 1 {:profile-id profile-id
                                                                                                :team-id (:id other-team)})]
    (with-redefs [nitrate/call nitrate-call
                  audit/submit (constantly nil)]
      (let [data (ex-data (sso-gate-call (method-sso-gate :get-file) profile-id
                                         {:id file-id :project-id (:id other-project)}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= team-id (:team-id data)))))))

(t/deftest sso-gate-does-not-reuse-a-pass-cached-for-another-organization
  (let [{:keys [profile-id team-id organization-id inactive-organization-id nitrate-call]} (organization-sso-fixture)
        gate                                                                              (method-sso-gate :check-team-external-invitations)]
    (with-redefs [nitrate/call (as-organization-member nitrate-call)
                  audit/submit (constantly nil)]
      ;; A request for the organization alone passes and is cached.
      (t/is (= ::handler-called
               (sso-gate-call gate profile-id {:organization-id inactive-organization-id})))
      (let [data (ex-data (sso-gate-call gate profile-id {:organization-id inactive-organization-id
                                                          :team-id team-id}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))))))

(t/deftest sso-gate-checks-the-organization-a-team-is-added-to
  (let [profile                (th/create-profile* 1 {:is-active true})
        team-id                (:default-team-id profile)
        target-organization-id (uuid/random)]
    ;; The team belongs to no organization; the organization it moves into
    ;; has active SSO.
    (with-redefs [nitrate/call (as-organization-member
                                (organization-sso-mock team-id nil
                                                       {target-organization-id (active-sso target-organization-id)}))
                  audit/submit (constantly nil)]
      (let [data (ex-data (sso-gate-call (method-sso-gate :add-team-to-organization) (:id profile)
                                         {:team-id team-id
                                          :organization-id target-organization-id}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= target-organization-id (:organization-id data)))
        (t/is (= team-id (:team-id data)))))))

;; The gate checks access to what a request reaches before it reveals the
;; organization that owns it, and only takes the references a method
;; declares.

(defn- gated-command
  "Runs `data` as an RPC command with the admin-console flag on, through a
  method registry that includes the organization SSO gate, which the test
  system leaves out."
  [data]
  (binding [cf/flags (conj cf/flags :admin-console)]
    (let [methods (#'rpc/resolve-methods th/*system*)]
      (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
        (th/command! data)))))

(defn- hidden-sso-team-fixture
  "Profile `n`, and a team of profile `n + 1` in an organization with
  active SSO, with a file in it. Nitrate reports any other team outside
  organizations with SSO, and records the teams the gate looks up."
  [n]
  (let [profile         (th/create-profile* n {:is-active true})
        owner           (th/create-profile* (inc n) {:is-active true})
        sso-team        (th/create-team* n {:profile-id (:id owner)})
        project         (th/create-project* n {:profile-id (:id owner)
                                               :team-id (:id sso-team)})
        file            (th/create-file* n {:profile-id (:id owner)
                                            :project-id (:id project)})
        organization-id (uuid/random)
        lookups         (atom [])]
    {:profile-id      (:id profile)
     :owner-id        (:id owner)
     :team-id         (:default-team-id profile)
     :project-id      (:default-project-id profile)
     :sso-team-id     (:id sso-team)
     :sso-project-id  (:id project)
     :file-id         (:id file)
     :organization-id organization-id
     :lookups         lookups
     :nitrate-call    (fn [_cfg method params]
                        (when (= method :get-organization-sso-by-team)
                          (swap! lookups conj (:team-id params))
                          (when (= (:id sso-team) (:team-id params))
                            (active-sso organization-id))))}))

(t/deftest get-team-ignores-an-unknown-file-id
  (let [{:keys [profile-id team-id nitrate-call]} (hidden-sso-team-fixture 611)]
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :get-team
                                ::rpc/profile-id profile-id
                                :id team-id
                                :file-id (uuid/random)})]
        (t/is (th/success? out))
        (t/is (= team-id (-> out :result :id)))))))

(t/deftest get-team-ignores-a-file-id-the-profile-cannot-see
  (let [{:keys [profile-id team-id sso-team-id file-id lookups nitrate-call]} (hidden-sso-team-fixture 613)]
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :get-team
                                ::rpc/profile-id profile-id
                                :id team-id
                                :file-id file-id})]
        (t/is (th/success? out))
        (t/is (= team-id (-> out :result :id)))
        (t/is (not-any? #{sso-team-id} @lookups))))))

(t/deftest get-team-checks-the-organization-of-a-file-id-the-profile-can-see
  (let [{:keys [profile-id team-id sso-team-id file-id organization-id nitrate-call]} (hidden-sso-team-fixture 615)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out  (gated-command {::th/type :get-team
                                 ::rpc/profile-id profile-id
                                 :id team-id
                                 :file-id file-id})
            data (ex-data (:error out))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))))))

(defn- trash-file
  [file-id]
  (th/db-update! :file {:deleted-at (ct/now)} {:id file-id}))

;; A file in the trash still names its team to the handlers that resolve
;; the team through it and check only the team.

(t/deftest get-team-users-checks-the-organization-of-a-file-in-the-trash
  (let [{:keys [profile-id sso-team-id file-id organization-id nitrate-call]} (hidden-sso-team-fixture 951)]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :viewer})
    (trash-file file-id)
    (with-redefs [nitrate/call nitrate-call]
      (let [out  (gated-command {::th/type        :get-team-users
                                 ::rpc/profile-id profile-id
                                 :file-id         file-id})
            data (ex-data (:error out))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))))))

(t/deftest get-team-checks-the-organization-of-a-file-in-the-trash
  (let [{:keys [profile-id sso-team-id file-id organization-id nitrate-call]} (hidden-sso-team-fixture 953)]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :viewer})
    (trash-file file-id)
    (with-redefs [nitrate/call nitrate-call]
      (let [out  (gated-command {::th/type        :get-team
                                 ::rpc/profile-id profile-id
                                 :file-id         file-id})
            data (ex-data (:error out))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))))))

(t/deftest get-team-ignores-a-file-in-the-trash-of-a-team-the-profile-cannot-read
  (let [{:keys [profile-id team-id sso-team-id file-id lookups nitrate-call]} (hidden-sso-team-fixture 955)]
    (trash-file file-id)
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type        :get-team
                                ::rpc/profile-id profile-id
                                :id              team-id
                                :file-id         file-id})]
        (t/is (th/success? out))
        (t/is (= team-id (-> out :result :id)))
        (t/is (not-any? #{sso-team-id} @lookups))))))

(t/deftest sso-gate-checks-a-team-the-profile-joins-while-another-team-is-looked-up
  (let [{:keys [profile-id team-id project-id sso-team-id organization-id lookups nitrate-call]} (hidden-sso-team-fixture 973)
        file                                                                                     (th/create-file* 975 {:profile-id profile-id
                                                                                                                       :project-id project-id})]
    (t/is (nil? (perms/get-team-permissions th/*system* profile-id sso-team-id)))
    (with-redefs [nitrate/call (fn [cfg method params]
                                 (when (and (= method :get-organization-sso-by-team)
                                            (= team-id (:team-id params)))
                                   ;; The profile joins the SSO team while the
                                   ;; gate looks up its own team.
                                   (th/create-team-role* {:team-id    sso-team-id
                                                          :profile-id profile-id
                                                          :role       :editor}))
                                 (nitrate-call cfg method params))
                  audit/submit (constantly nil)]
      (let [out  (gated-command {::th/type        :get-team-users
                                 ::rpc/profile-id profile-id
                                 :team-id         sso-team-id
                                 :file-id         (:id file)})
            data (ex-data (:error out))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))
        (t/is (= [team-id sso-team-id] @lookups))
        (t/is (some? (perms/get-team-permissions th/*system* profile-id sso-team-id)))))))

(t/deftest sso-gate-get-projects-ignores-an-organization-id-it-does-not-declare
  (let [profile         (th/create-profile* 621 {:is-active true})
        team-id         (:default-team-id profile)
        organization-id (uuid/random)]
    ;; The profile belongs to an organization with active SSO that does not
    ;; own the team.
    (with-redefs [nitrate/call (as-organization-member
                                (organization-sso-mock team-id nil
                                                       {organization-id (active-sso organization-id)}))]
      (t/is (= ::handler-called
               (sso-gate-call (method-sso-gate :get-projects) (:id profile)
                              {:team-id team-id
                               :organization-id organization-id}))))))

(t/deftest sso-gate-checks-an-organization-id-the-method-declares
  (let [profile         (th/create-profile* 622 {:is-active true})
        team-id         (:default-team-id profile)
        organization-id (uuid/random)]
    (with-redefs [nitrate/call (as-organization-member
                                (organization-sso-mock team-id nil
                                                       {organization-id (active-sso organization-id)}))]
      (let [data (ex-data (sso-gate-call (method-sso-gate :check-team-external-invitations) (:id profile)
                                         {:team-id team-id
                                          :organization-id organization-id}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= team-id (:team-id data)))))))

(t/deftest sso-gate-leaves-an-organization-the-profile-cannot-reach-to-the-handler
  (let [profile         (th/create-profile* 623 {:is-active true})
        organization-id (uuid/random)
        lookups         (atom 0)]
    ;; Neither a member nor the owner of an organization with active SSO.
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (case method
                                   :get-organization-membership {:is-member false
                                                                 :organization-id (:organization-id params)}
                                   :get-organization-summary    {:id organization-id
                                                                 :owner-id (uuid/random)
                                                                 :teams []}
                                   :get-organization-sso        (do (swap! lookups inc)
                                                                    (active-sso organization-id))
                                   nil))]
      (let [out  (gated-command {::th/type :check-organization-members
                                 ::rpc/profile-id (:id profile)
                                 :organization-id organization-id
                                 :emails ["someone@example.com"]})
            data (ex-data (:error out))]
        (t/is (= :validation (:type data)))
        (t/is (= :user-doesnt-belong-organization (:code data)))
        (t/is (nil? (:organization-id data)))
        (t/is (zero? @lookups))))))

(defn- other-team-fixture
  "A team of the member of `fixture` outside any organization with SSO, with
  a project and a file in it."
  [{:keys [profile-id]}]
  (let [team    (th/create-team* 2 {:profile-id profile-id})
        project (th/create-project* 2 {:profile-id profile-id
                                       :team-id (:id team)})
        file    (th/create-file* 3 {:profile-id profile-id
                                    :project-id (:id project)})]
    {:project-id (:id project)
     :file-id    (:id file)
     :page-id    (get-in file [:data :pages 0])}))

(defn- sso-required-for-the-fixture-team?
  "True when `type` with `params` is refused for the SSO of the organization
  that owns the team of `fixture`."
  [{:keys [profile-id team-id organization-id nitrate-call]} type params]
  (with-redefs [nitrate/call nitrate-call
                audit/submit (constantly nil)]
    (let [data (ex-data (sso-gate-call (method-sso-gate type) profile-id params))]
      (and (= :nitrate-sso-required (:code data))
           (= organization-id (:organization-id data))
           (= team-id (:team-id data))))))

(defn- reaches-the-handler?
  "True when the gate lets `type` with `params` through for the member of
  `fixture`."
  [{:keys [profile-id nitrate-call]} type params]
  (with-redefs [nitrate/call nitrate-call
                audit/submit (constantly nil)]
    (= ::handler-called (sso-gate-call (method-sso-gate type) profile-id params))))

(defn- refused-before-any-lookup
  "Runs the gate of `type` with `params` for the member of `fixture`, and
  returns the exception it raises when it makes no SSO lookup, or nil."
  [{:keys [profile-id nitrate-call]} type params]
  (let [lookups (atom 0)]
    (with-redefs [nitrate/call (fn [cfg method params]
                                 (when (contains? #{:get-organization-sso :get-organization-sso-by-team} method)
                                   (swap! lookups inc))
                                 (nitrate-call cfg method params))
                  audit/submit (constantly nil)]
      (let [cause (sso-gate-call (method-sso-gate type) profile-id params)]
        (when (and (instance? Throwable cause)
                   (zero? @lookups))
          cause)))))

(defn- refused-with-the-handler-error?
  "True when the gate refuses `type` with `params` for the member of
  `fixture` before any SSO lookup, with the `code` error of the handler
  and no SSO data."
  [fixture type params code]
  (let [data (ex-data (refused-before-any-lookup fixture type params))]
    (and (= code (:code data))
         (nil? (:organization-id data))
         (nil? (:team-id data)))))

(t/deftest sso-gate-move-files-checks-the-files-it-moves
  (let [{:keys [file-id] :as fixture} (organization-sso-fixture)
        other                         (other-team-fixture fixture)]
    (t/is (sso-required-for-the-fixture-team?
           fixture :move-files {:ids #{file-id} :project-id (:project-id other)}))))

(t/deftest sso-gate-move-files-looks-up-each-team-once
  (let [{:keys [profile-id team-id project-id file-id] :as fixture} (organization-sso-fixture)
        second-file                                                (th/create-file* 2 {:profile-id profile-id
                                                                                       :project-id project-id})
        other                                                      (other-team-fixture fixture)
        team-lookups                                               (atom 0)]
    ;; The organization of the team has no active SSO, so every reference
    ;; of the request is checked.
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (and (= method :get-organization-sso-by-team)
                                            (= team-id (:team-id params)))
                                   (swap! team-lookups inc)
                                   {:active false}))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called
               (sso-gate-call (method-sso-gate :move-files) profile-id
                              {:ids #{file-id (:id second-file)}
                               :project-id (:project-id other)})))
      (t/is (= 1 @team-lookups)))))

(t/deftest move-files-checks-the-moved-files-against-their-new-team
  (let [profile         (th/create-profile* 421 {:is-active true})
        file            (th/create-file* 421 {:profile-id (:id profile)
                                              :project-id (:default-project-id profile)})
        sso-team        (th/create-team* 422 {:profile-id (:id profile)})
        sso-project     (th/create-project* 422 {:profile-id (:id profile)
                                                 :team-id (:id sso-team)})
        organization-id (uuid/random)
        gate            (method-sso-gate :get-file)]
    (with-redefs [nitrate/call (organization-sso-mock (:id sso-team) (active-sso organization-id) {})
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (sso-gate-call gate (:id profile) {:id (:id file)})))
      (t/is (th/success? (th/command! {::th/type :move-files
                                       ::rpc/profile-id (:id profile)
                                       :ids #{(:id file)}
                                       :project-id (:id sso-project)})))
      (let [data (ex-data (sso-gate-call gate (:id profile) {:id (:id file)}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= (:id sso-team) (:team-id data)))))))

(t/deftest move-project-checks-the-moved-project-against-its-new-team
  (let [profile         (th/create-profile* 431 {:is-active true})
        project         (th/create-project* 431 {:profile-id (:id profile)
                                                 :team-id (:default-team-id profile)})
        sso-team        (th/create-team* 432 {:profile-id (:id profile)})
        organization-id (uuid/random)
        gate            (method-sso-gate :get-project)]
    (with-redefs [nitrate/call (organization-sso-mock (:id sso-team) (active-sso organization-id) {})
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (sso-gate-call gate (:id profile) {:id (:id project)})))
      (t/is (th/success? (th/command! {::th/type :move-project
                                       ::rpc/profile-id (:id profile)
                                       :project-id (:id project)
                                       :team-id (:id sso-team)})))
      (let [data (ex-data (sso-gate-call gate (:id profile) {:id (:id project)}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= (:id sso-team) (:team-id data)))))))

(t/deftest sso-gate-checks-a-file-moved-during-a-lookup-against-its-new-team
  (let [profile         (th/create-profile* 641 {:is-active true})
        file            (th/create-file* 641 {:profile-id (:id profile)
                                              :project-id (:default-project-id profile)})
        sso-team        (th/create-team* 642 {:profile-id (:id profile)})
        sso-project     (th/create-project* 642 {:profile-id (:id profile)
                                                 :team-id (:id sso-team)})
        organization-id (uuid/random)
        started         (promise)
        release         (promise)
        gate            (method-sso-gate :get-file)]
    ;; The source team belongs to no organization, and its lookup waits
    ;; until the file has moved to a team with active SSO.
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (= method :get-organization-sso-by-team)
                                   (if (= (:id sso-team) (:team-id params))
                                     (active-sso organization-id)
                                     (do
                                       (deliver started true)
                                       (deref release 10000 nil)
                                       nil))))
                  audit/submit (constantly nil)]
      (let [in-flight (future (sso-gate-call gate (:id profile) {:id (:id file)}))]
        (t/is (true? (deref started 10000 false)))
        ;; The move commits on its own connection while the lookup waits.
        (t/is (th/success? (th/command! {::th/type :move-files
                                         ::rpc/profile-id (:id profile)
                                         :ids #{(:id file)}
                                         :project-id (:id sso-project)})))
        (deliver release true)
        ;; The request began before the move and answers for the source team.
        (t/is (= ::handler-called (deref in-flight 10000 ::timeout)))
        (let [data (ex-data (sso-gate-call gate (:id profile) {:id (:id file)}))]
          (t/is (= :nitrate-sso-required (:code data)))
          (t/is (= organization-id (:organization-id data)))
          (t/is (= (:id sso-team) (:team-id data))))))))

(defn- moved-file-fixture
  "Profile `n`, a file of profile `owner-n` in the default team of that
  profile, a team of profile `n` in an organization with active SSO with a
  project of it, and another team of profile `n`, whose SSO lookup waits.
  Profile `owner-n` may edit the SSO team, so it can move the file there."
  [n owner-n]
  (let [profile         (th/create-profile* n {:is-active true})
        owner           (if (= n owner-n)
                          profile
                          (th/create-profile* owner-n {:is-active true}))
        file            (th/create-file* owner-n {:profile-id (:id owner)
                                                  :project-id (:default-project-id owner)})
        sso-team        (th/create-team* n {:profile-id (:id profile)})
        sso-project     (th/create-project* n {:profile-id (:id profile)
                                               :team-id (:id sso-team)})
        waiting-team    (th/create-team* (inc n) {:profile-id (:id profile)})
        organization-id (uuid/random)
        started         (promise)
        release         (promise)]
    (when-not (= n owner-n)
      (th/create-team-role* {:team-id (:id sso-team)
                             :profile-id (:id owner)
                             :role :editor}))
    {:profile-id      (:id profile)
     :owner-id        (:id owner)
     :organization-id organization-id
     :file-id         (:id file)
     :sso-team-id     (:id sso-team)
     :sso-project-id  (:id sso-project)
     :waiting-team-id (:id waiting-team)
     :started         started
     :release         release
     :nitrate-call    (fn [_cfg method params]
                        (when (= method :get-organization-sso-by-team)
                          (condp = (:team-id params)
                            (:id sso-team)     (active-sso organization-id)
                            (:id waiting-team) (do
                                                 (deliver started true)
                                                 (deref release 10000 nil)
                                                 nil)
                            nil)))}))

(defn- move-file-during-the-waiting-lookup
  "Runs `params` through `gate` for the profile of `fixture`, and moves its
  file to the SSO team while the lookup of the waiting team runs. Returns
  the exception the gate raises, or its result."
  [{:keys [profile-id owner-id file-id sso-project-id started release nitrate-call]} gate params]
  (with-redefs [nitrate/call nitrate-call
                audit/submit (constantly nil)]
    (let [in-flight (future (sso-gate-call gate profile-id params))]
      (t/is (true? (deref started 10000 false)))
      (t/is (th/success? (th/command! {::th/type :move-files
                                       ::rpc/profile-id owner-id
                                       :ids #{file-id}
                                       :project-id sso-project-id})))
      (deliver release true)
      (deref in-flight 10000 ::timeout))))

;; A file that moves after access is accepted completes against the team
;; resolved by that check; the next request resolves the new team.

(t/deftest sso-gate-answers-for-the-team-resolved-before-a-file-moved-to-another-team
  (let [{:keys [profile-id file-id waiting-team-id] :as fixture} (moved-file-fixture 1005 1005)
        ;; The team param is checked before the file, which the profile
        ;; reaches in both teams.
        gate (method-sso-gate :get-comment-threads)
        params {:team-id waiting-team-id :file-id file-id}]
    (with-redefs [nitrate/call (:nitrate-call fixture)
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (move-file-during-the-waiting-lookup fixture gate params)))
      (let [{:keys [organization-id sso-team-id]} fixture
            data (ex-data (sso-gate-call gate profile-id params))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))))))

(t/deftest sso-gate-checks-the-team-of-a-file-that-becomes-accessible-after-moving
  (let [{:keys [profile-id file-id waiting-team-id sso-team-id organization-id nitrate-call] :as fixture}
        (moved-file-fixture 1007 1009)
        ;; The file is initially unreachable. Rechecking after the move must
        ;; authorize it and resolve its team together.
        gate (binding [cf/flags (conj cf/flags :admin-console)]
               (wrap-sso-pipeline (fn [_cfg _params] ::handler-called)
                                  {::sm/params [:map
                                                [:team-id ::sm/uuid]
                                                [:file-id ::sm/uuid]]}))
        params {:team-id waiting-team-id
                :file-id file-id}
        lookups (atom [])
        tracked-call (fn [cfg method params]
                       (when (= method :get-organization-sso-by-team)
                         (swap! lookups conj (:team-id params)))
                       (nitrate-call cfg method params))
        fixture (assoc fixture :nitrate-call tracked-call)]
    (sso/invalidate-organization-sso-cache-by-team waiting-team-id)
    (sso/invalidate-organization-sso-cache-by-team sso-team-id)
    (with-redefs [nitrate/call tracked-call
                  audit/submit (constantly nil)]
      (t/is (nil? (perms/get-file-read-permissions th/*system* profile-id file-id)))
      (t/is (not= sso-team-id (perms/get-team-id-for-file th/*system* file-id)))
      (let [data (ex-data (move-file-during-the-waiting-lookup fixture gate params))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))
        (t/is (= [waiting-team-id sso-team-id] @lookups)))
      (let [data (ex-data (sso-gate-call gate profile-id params))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))))))

(t/deftest sso-gate-answers-for-the-team-resolved-before-a-second-file-moved-to-another-team
  (let [{:keys [profile-id file-id waiting-team-id] :as fixture} (moved-file-fixture 1011 1011)
        other-file                                               (th/create-file* 1013 {:profile-id profile-id
                                                                                        :project-id (:project-id (th/db-get :file {:id file-id}))})
        ;; The waiting team is checked first. Another file of the team
        ;; of the moved file stays there, and comes before it.
        gate (binding [cf/flags (conj cf/flags :admin-console)]
               (wrap-sso-pipeline
                (fn [_cfg _params] ::handler-called)
                {::sm/params   [:map [:file-ids [:vector ::sm/uuid]]]
                 ::rpc/prepare (fn [cfg {:keys [file-ids] :as params}]
                                 (let [team-ids (perms/get-team-ids-for-files
                                                 cfg file-ids
                                                 :include-deleted? true)]
                                   {:params   params
                                    :sso-refs (into [{:type    :team
                                                      :id      waiting-team-id
                                                      :team-id waiting-team-id}]
                                                    (map (fn [file-id]
                                                           {:type    :file
                                                            :id      file-id
                                                            :team-id (get team-ids file-id)}))
                                                    file-ids)}))}))
        params                                                   {:file-ids [(:id other-file) file-id]}]
    (with-redefs [nitrate/call (:nitrate-call fixture)
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (move-file-during-the-waiting-lookup fixture gate params)))
      (let [{:keys [organization-id sso-team-id]} fixture
            data (ex-data (sso-gate-call gate profile-id params))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))))))

(defn- session-sso-params
  "Request params for `profile-id` in `organization-id` from the session
  `session-id`, which holds an SSO grant for the organization that expires
  at `expires-at`."
  [profile-id organization-id session-id expires-at]
  (with-meta {::rpc/profile-id profile-id
              :organization-id organization-id}
    {::http/request {::session/session {:id         session-id
                                        :profile-id profile-id
                                        :props      {:sso {organization-id expires-at}}}}}))

(defn- sso-gate-result
  "Runs `gate` with `params`, and returns the exception it raises, or its
  result."
  [gate params]
  (try
    (gate th/*system* params)
    (catch Throwable cause
      cause)))

(defn- active-organization-sso-mock
  "Nitrate where `organization-id` has active SSO, the profile is not on its
  exceptions list, and every profile belongs to every organization."
  [organization-id]
  (as-organization-member
   (fn [_cfg method _params]
     (when (= method :get-organization-sso)
       (assoc (active-sso organization-id) :exempt false)))))

(t/deftest sso-gate-does-not-share-a-grant-between-sessions-of-a-profile
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        gate            (sso-gate)]
    (with-redefs [nitrate/call (active-organization-sso-mock organization-id)
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called
               (sso-gate-result gate (session-sso-params profile-id organization-id (uuid/random)
                                                         (ct/in-future {:hours 1})))))
      ;; Another session of the same profile, without a grant.
      (t/is (= :nitrate-sso-required
               (:code (ex-data (sso-gate-result gate (sso-gate-params profile-id organization-id)))))))))

(t/deftest sso-gate-does-not-reuse-an-expired-grant
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        gate            (sso-gate)
        params          (session-sso-params profile-id organization-id (uuid/random)
                                            (ct/in-future {:hours 1}))]
    (with-redefs [nitrate/call (active-organization-sso-mock organization-id)
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (sso-gate-result gate params)))
      ;; The same session once its grant has expired.
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 2}))]
        (t/is (= :nitrate-sso-required
                 (:code (ex-data (sso-gate-result gate params)))))))))

(t/deftest sso-gate-does-not-let-an-access-token-use-a-session-grant
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        gate            (sso-gate)]
    (with-redefs [nitrate/call (active-organization-sso-mock organization-id)
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called
               (sso-gate-result gate (session-sso-params profile-id organization-id (uuid/random)
                                                         (ct/in-future {:hours 1})))))
      (t/is (= :nitrate-sso-required
               (:code (ex-data (sso-gate-result gate (sso-gate-token-params profile-id organization-id)))))))))

(t/deftest sso-gate-does-not-use-a-session-of-another-profile
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        gate            (sso-gate)
        ;; A session of another profile, with a grant for the organization.
        session         (meta (session-sso-params (uuid/random) organization-id (uuid/random)
                                                  (ct/in-future {:hours 1})))
        params          (with-meta {::rpc/profile-id profile-id
                                    :organization-id organization-id}
                          session)]
    (with-redefs [nitrate/call (active-organization-sso-mock organization-id)
                  audit/submit (constantly nil)]
      (t/is (= :nitrate-sso-required
               (:code (ex-data (sso-gate-result gate params))))))))

(t/deftest sso-gate-lets-an-exempt-profile-through-from-any-session
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        lookups         (atom 0)
        gate            (sso-gate)]
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method _params]
                                  (when (= method :get-organization-sso)
                                    (swap! lookups inc)
                                    (assoc (active-sso organization-id) :exempt true))))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (sso-gate-result gate (sso-gate-params profile-id organization-id))))
      (t/is (= ::handler-called (sso-gate-result gate (sso-gate-token-params profile-id organization-id))))
      ;; The exemption belongs to the profile, so the cached policy serves both.
      (t/is (= 1 @lookups)))))

(t/deftest sso-gate-fails-as-temporary-while-the-policy-keeps-changing
  (let [profile-id      (uuid/random)
        organization-id (uuid/random)
        changing        (atom true)
        gate            (sso-gate)
        params          (sso-gate-params profile-id organization-id)]
    ;; Each lookup sees the organization change while it runs.
    (with-redefs [nitrate/call (as-organization-member
                                (fn [_cfg method _params]
                                  (when (= method :get-organization-sso)
                                    (when @changing
                                      (sso/invalidate-organization-sso-cache-by-organization! organization-id))
                                    {:active false
                                     :organization-id organization-id})))]
      (t/is (= :nitrate-unavailable (:type (ex-data (sso-gate-result gate params)))))
      (reset! changing false)
      (t/is (= ::handler-called (sso-gate-result gate params))))))

(t/deftest leave-organization-checks-a-detached-team-again-for-other-profiles
  (let [owner                (th/create-profile* 643 {:is-active true})
        leaving              (th/create-profile* 644 {:is-active true})
        member               (th/create-profile* 645 {:is-active true})
        kept-team            (th/create-team* 644 {:profile-id (:id leaving)})
        project              (th/create-project* 644 {:profile-id (:id leaving)
                                                      :team-id (:id kept-team)})
        _                    (th/create-file* 644 {:profile-id (:id leaving)
                                                   :project-id (:id project)})
        _                    (th/create-team-role* {:team-id (:id kept-team)
                                                    :profile-id (:id member)
                                                    :role :editor})
        organization-id      (uuid/random)
        fallback-id          (uuid/random)
        team-sso             (atom {:active false
                                    :organization-id organization-id})
        organization-summary (make-organization-summary
                              :organization-id    organization-id
                              :organization-name  "Test Org"
                              :owner-id           (:id owner)
                              :your-penpot-teams  [(:id kept-team)]
                              :organization-teams [])
        call-mock            (nitrate-call-mock organization-summary)
        gate                 (method-sso-gate :get-team)]
    (with-redefs [nitrate/call (fn [cfg method params]
                                 (case method
                                   :get-organization-sso-by-team  @team-sso
                                   ;; Nitrate rehomes the team to an
                                   ;; organization with active SSO.
                                   :remove-team-from-organization (reset! team-sso (active-sso fallback-id))
                                   (call-mock cfg method params)))
                  audit/submit (constantly nil)]
      ;; Another member reads the team while its organization has no SSO.
      (t/is (= ::handler-called (sso-gate-call gate (:id member) {:id (:id kept-team)})))
      ;; Leaving keeps the team, which has files, and detaches it.
      (t/is (th/success? (th/command! {::th/type        :leave-organization
                                       ::rpc/profile-id (:id leaving)
                                       :id              organization-id
                                       :name            "Test Org"
                                       :default-team-id (:id kept-team)
                                       :teams-to-delete []
                                       :teams-to-leave  []})))
      (let [data (ex-data (sso-gate-call gate (:id member) {:id (:id kept-team)}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= fallback-id (:organization-id data)))
        (t/is (= (:id kept-team) (:team-id data)))))))

(defn- object-id
  [file-id]
  (thc/fmt-object-id file-id (uuid/random) (uuid/random) "frame"))

(t/deftest sso-gate-delete-file-object-thumbnails-checks-the-files-of-the-objects
  (let [{:keys [file-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-fixture-team?
           fixture :delete-file-object-thumbnails {:object-ids [(object-id file-id)]}))))

(t/deftest sso-gate-delete-file-object-thumbnails-checks-every-file
  (let [{:keys [file-id] :as fixture} (organization-sso-fixture)
        other                         (other-team-fixture fixture)]
    (t/is (sso-required-for-the-fixture-team?
           fixture :delete-file-object-thumbnails {:object-ids [(object-id (:file-id other))
                                                                (object-id file-id)]}))))

(t/deftest sso-gate-delete-file-object-thumbnails-refuses-a-malformed-object-id
  (let [{:keys [file-id] :as fixture} (organization-sso-fixture)]
    ;; With the error the handler raises for the malformed id.
    (t/is (some? (refused-before-any-lookup fixture :delete-file-object-thumbnails
                                            {:object-ids ["not-an-object-id"
                                                          (object-id file-id)]})))))

(defn- create-thread*
  "Creates a comment thread on `file-id` and returns the command result: the
  thread id as :id and its first comment as :comment-id."
  [profile-id file-id page-id]
  (:result (th/command! {::th/type :create-comment-thread
                         ::rpc/profile-id profile-id
                         :file-id file-id
                         :page-id page-id
                         :position (gpt/point 0)
                         :content "hello world"
                         :frame-id uuid/zero})))

(defn- create-thread
  [profile-id file-id page-id]
  (:id (create-thread* profile-id file-id page-id)))

(t/deftest sso-gate-mark-all-threads-as-read-checks-the-files-of-the-threads
  (let [{:keys [profile-id file-id page-id] :as fixture} (organization-sso-fixture)
        thread-id                                        (create-thread profile-id file-id page-id)]
    (t/is (sso-required-for-the-fixture-team?
           fixture :mark-all-threads-as-read {:threads [thread-id]}))))

(t/deftest sso-gate-mark-all-threads-as-read-checks-every-file
  (let [{:keys [profile-id file-id page-id] :as fixture} (organization-sso-fixture)
        other                                            (other-team-fixture fixture)
        other-thread-id                                  (create-thread profile-id (:file-id other) (:page-id other))
        thread-id                                        (create-thread profile-id file-id page-id)]
    (t/is (sso-required-for-the-fixture-team?
           fixture :mark-all-threads-as-read {:threads [other-thread-id thread-id]}))))

(t/deftest sso-gate-mark-all-threads-as-read-leaves-no-threads-to-the-handler
  (t/is (reaches-the-handler? (organization-sso-fixture) :mark-all-threads-as-read {:threads []})))

(t/deftest sso-gate-mark-all-threads-as-read-refuses-an-unknown-thread
  (let [{:keys [profile-id file-id page-id] :as fixture} (organization-sso-fixture)
        thread-id                                        (create-thread profile-id file-id page-id)]
    (t/is (refused-with-the-handler-error? fixture :mark-all-threads-as-read
                                           {:threads [thread-id (uuid/random)]}
                                           :object-not-found))))

;; Every method that reaches a team through an id of its own is gated by
;; the organization of that team.

(t/deftest sso-gate-get-comments-checks-the-file-of-the-thread
  (let [fixture   (organization-sso-fixture)
        thread-id (create-thread (:profile-id fixture) (:file-id fixture) (:page-id fixture))]
    (t/is (sso-required-for-the-fixture-team? fixture :get-comments {:thread-id thread-id}))))

(t/deftest sso-gate-create-comment-checks-the-file-of-the-thread
  (let [fixture   (organization-sso-fixture)
        thread-id (create-thread (:profile-id fixture) (:file-id fixture) (:page-id fixture))]
    (t/is (sso-required-for-the-fixture-team? fixture :create-comment {:thread-id thread-id :content "hi"}))))

(t/deftest sso-gate-update-comment-thread-checks-the-file-of-the-thread
  (let [fixture   (organization-sso-fixture)
        thread-id (create-thread (:profile-id fixture) (:file-id fixture) (:page-id fixture))]
    (t/is (sso-required-for-the-fixture-team? fixture :update-comment-thread {:id thread-id :is-resolved true}))))

(t/deftest sso-gate-update-comment-thread-status-checks-the-file-of-the-thread
  (let [fixture   (organization-sso-fixture)
        thread-id (create-thread (:profile-id fixture) (:file-id fixture) (:page-id fixture))]
    (t/is (sso-required-for-the-fixture-team? fixture :update-comment-thread-status {:id thread-id}))))

(t/deftest sso-gate-update-comment-thread-position-checks-the-file-of-the-thread
  (let [fixture   (organization-sso-fixture)
        thread-id (create-thread (:profile-id fixture) (:file-id fixture) (:page-id fixture))]
    (t/is (sso-required-for-the-fixture-team? fixture :update-comment-thread-position {:id thread-id :position (gpt/point 10) :frame-id uuid/zero}))))

(t/deftest sso-gate-update-comment-thread-frame-checks-the-file-of-the-thread
  (let [fixture   (organization-sso-fixture)
        thread-id (create-thread (:profile-id fixture) (:file-id fixture) (:page-id fixture))]
    (t/is (sso-required-for-the-fixture-team? fixture :update-comment-thread-frame {:id thread-id :frame-id uuid/zero}))))

(t/deftest sso-gate-delete-comment-thread-checks-the-file-of-the-thread
  (let [fixture   (organization-sso-fixture)
        thread-id (create-thread (:profile-id fixture) (:file-id fixture) (:page-id fixture))]
    (t/is (sso-required-for-the-fixture-team? fixture :delete-comment-thread {:id thread-id}))))

(t/deftest sso-gate-update-comment-checks-the-file-of-the-comment
  (let [fixture    (organization-sso-fixture)
        comment-id (:comment-id (create-thread* (:profile-id fixture) (:file-id fixture) (:page-id fixture)))]
    (t/is (sso-required-for-the-fixture-team? fixture :update-comment {:id comment-id :content "edited"}))))

(t/deftest sso-gate-delete-comment-checks-the-file-of-the-comment
  (let [fixture    (organization-sso-fixture)
        comment-id (:comment-id (create-thread* (:profile-id fixture) (:file-id fixture) (:page-id fixture)))]
    (t/is (sso-required-for-the-fixture-team? fixture :delete-comment {:id comment-id}))))

(defn- share-link-comment-fixture
  "A file of profile `n`, in a team of an organization with active SSO, with
  a comment thread and a share link that lets anyone comment on its first
  page, and profile `n + 1`, who reaches it only through the link."
  [n]
  (let [owner           (th/create-profile* n {:is-active true})
        outsider        (th/create-profile* (inc n) {:is-active true})
        file            (th/create-file* n {:profile-id (:id owner)
                                            :project-id (:default-project-id owner)})
        page-id         (get-in file [:data :pages 0])
        _               (create-thread (:id owner) (:id file) page-id)
        share           (:result (th/command! {::th/type :create-share-link
                                               ::rpc/profile-id (:id owner)
                                               :file-id (:id file)
                                               :pages #{page-id}
                                               :who-comment "all"
                                               :who-inspect "all"}))
        organization-id (uuid/random)]
    {:outsider-id     (:id outsider)
     :owner-id        (:id owner)
     :file-id         (:id file)
     :page-id         page-id
     :share-id        (:id share)
     :organization-id organization-id
     :nitrate-call    (organization-sso-mock (:default-team-id owner) (active-sso organization-id) {})}))

;; A method that checks no page ignores a :page-id the request adds: the
;; page is not part of the access check of its handler.

(t/deftest share-link-viewer-ignores-an-undeclared-page-id
  (let [{:keys [outsider-id file-id page-id share-id nitrate-call]} (share-link-comment-fixture 1021)
        policies (atom 0)]
    (with-redefs [nitrate/call nitrate-call
                  nitrate/get-sso-policy (fn [& _] (swap! policies inc) nil)]
      (let [out (gated-command {::th/type :get-view-only-bundle
                                ::rpc/profile-id outsider-id
                                :file-id file-id :share-id share-id
                                :page-id (uuid/random)})]
        (t/is (th/success? out))
        (t/is (= [page-id] (get-in out [:result :file :data :pages])))
        (t/is (zero? @policies))))))

(t/deftest share-link-font-variants-ignore-an-undeclared-page-id
  (let [{:keys [outsider-id file-id share-id nitrate-call]} (share-link-comment-fixture 1023)
        policies (atom 0)]
    (with-redefs [nitrate/call nitrate-call
                  nitrate/get-sso-policy (fn [& _] (swap! policies inc) nil)]
      (let [out (gated-command {::th/type :get-font-variants
                                ::rpc/profile-id outsider-id
                                :file-id file-id :share-id share-id
                                :page-id (uuid/random)})]
        (t/is (th/success? out))
        (t/is (empty? (:result out)))
        (t/is (zero? @policies))))))

(t/deftest share-link-get-page-enforces-its-declared-page-id
  (let [{:keys [outsider-id file-id page-id share-id nitrate-call]} (share-link-comment-fixture 1025)
        policies (atom 0)]
    (with-redefs [nitrate/call nitrate-call
                  nitrate/get-sso-policy (fn [& _] (swap! policies inc) nil)]
      (let [params {::th/type :get-page ::rpc/profile-id outsider-id
                    :file-id file-id :share-id share-id}
            allowed (gated-command (assoc params :page-id page-id))
            denied (gated-command (assoc params :page-id (uuid/random)))]
        (t/is (th/success? allowed))
        (t/is (= page-id (get-in allowed [:result :id])))
        (t/is (= :not-found (:type (ex-data (:error denied)))))
        (t/is (zero? @policies))))))

(t/deftest sso-gate-get-comment-threads-ignores-a-page-id-it-does-not-take
  (let [{:keys [outsider-id file-id page-id share-id nitrate-call]} (share-link-comment-fixture 1001)
        policies (atom 0)]
    (with-redefs [nitrate/call nitrate-call
                  nitrate/get-sso-policy (fn [& _] (swap! policies inc) nil)
                  audit/submit (constantly nil)]
      (let [out (gated-command {::th/type :get-comment-threads
                                ::rpc/profile-id outsider-id
                                :file-id file-id
                                :share-id share-id
                                :page-id (uuid/random)})]
        (t/is (th/success? out))
        (t/is (= [page-id] (mapv :page-id (:result out))))
        (t/is (zero? @policies))))))

(t/deftest sso-gate-get-profiles-for-file-comments-ignores-a-page-id-it-does-not-take
  (let [{:keys [outsider-id owner-id file-id share-id nitrate-call]} (share-link-comment-fixture 1003)
        policies (atom 0)]
    (with-redefs [nitrate/call nitrate-call
                  nitrate/get-sso-policy (fn [& _] (swap! policies inc) nil)
                  audit/submit (constantly nil)]
      (let [out (gated-command {::th/type :get-profiles-for-file-comments
                                ::rpc/profile-id outsider-id
                                :file-id file-id
                                :share-id share-id
                                :page-id (uuid/random)})]
        (t/is (th/success? out))
        (t/is (= #{owner-id outsider-id} (into #{} (map :id) (:result out))))
        (t/is (zero? @policies))))))

(t/deftest sso-gate-get-comments-leaves-an-unknown-thread-to-the-handler
  (t/is (reaches-the-handler? (organization-sso-fixture) :get-comments {:thread-id (uuid/random)})))

(t/deftest sso-gate-update-comment-leaves-an-unknown-comment-to-the-handler
  (t/is (reaches-the-handler? (organization-sso-fixture) :update-comment {:id (uuid/random) :content "edited"})))

(t/deftest sso-gate-delete-webhook-leaves-an-unknown-webhook-to-the-handler
  (t/is (reaches-the-handler? (organization-sso-fixture) :delete-webhook {:id (uuid/random)})))

(t/deftest sso-gate-delete-share-link-leaves-an-unknown-link-to-the-handler
  (t/is (reaches-the-handler? (organization-sso-fixture) :delete-share-link {:id (uuid/random)})))

(t/deftest sso-gate-create-export-binfile-job-refuses-an-unknown-file
  (let [{:keys [file-id] :as fixture} (organization-sso-fixture)]
    (t/is (refused-with-the-handler-error? fixture :create-export-binfile-job
                                           {:params {:file-ids #{file-id (uuid/random)}
                                                     :export-type :detach-libraries}}
                                           :object-not-found))))

(t/deftest sso-gate-refuses-an-unknown-prepared-reference-type
  (let [{:keys [profile-id]} (organization-sso-fixture)
        gate                 (binding [cf/flags (conj cf/flags :admin-console)]
                               (wrap-sso-pipeline
                                (fn [_cfg _params] ::handler-called)
                                {::sm/params   [:map]
                                 ::rpc/prepare (fn [_cfg _params]
                                                 {:params   {}
                                                  :sso-refs [{:type    :thread
                                                              :id      (uuid/random)
                                                              :team-id (uuid/random)}]})}))
        cause                (sso-gate-call gate profile-id {})]
    (t/is (= :invalid-prepare-ref (:code (ex-data cause))))))

;; The preparation phase reads the direct references of a method from the
;; keys of its params schema, so a schema whose keys it cannot read stops
;; the request before the gate.

(t/deftest sso-gate-refuses-to-prepare-a-params-schema-it-cannot-read
  (let [profile-id (uuid/random)
        gate       (binding [cf/flags (conj cf/flags :admin-console)]
                     (wrap-sso-pipeline (fn [_cfg _params] ::handler-called)
                                        {::sm/params [:multi {:dispatch :kind}
                                                      [:team [:map
                                                              [:kind :keyword]
                                                              [:team-id ::sm/uuid]]]]}))
        cause      (sso-gate-call gate profile-id {})]
    (t/is (= :unknown-params-schema (:code (ex-data cause))))))

(t/deftest sso-gate-wraps-every-method-of-the-registry
  (binding [cf/flags (conj cf/flags :admin-console)]
    (doseq [[type [mdata _]] (:app.rpc/methods th/*system*)]
      (t/is (fn? (wrap-sso-pipeline (fn [_cfg _params] ::handler-called) mdata))
            (str "wraps " (name type))))))

(t/deftest sso-gate-get-file-plugin-data-checks-the-file
  (let [{:keys [file-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-fixture-team? fixture :get-file-plugin-data {:id file-id}))))

(t/deftest sso-gate-delete-share-link-checks-the-file-of-the-link
  (let [{:keys [profile-id file-id] :as fixture} (organization-sso-fixture)
        slink                                    (:result (th/command! {::th/type :create-share-link
                                                                        ::rpc/profile-id profile-id
                                                                        :file-id file-id
                                                                        :pages #{}
                                                                        :who-comment "team"
                                                                        :who-inspect "all"}))]
    (t/is (sso-required-for-the-fixture-team? fixture :delete-share-link {:id (:id slink)}))))

(t/deftest sso-gate-update-webhook-checks-the-team-of-the-webhook
  (let [{:keys [team-id] :as fixture} (organization-sso-fixture)
        webhook                       (th/create-webhook* {:team-id team-id})]
    (t/is (sso-required-for-the-fixture-team? fixture :update-webhook {:id (:id webhook)
                                                                       :uri "http://example.com/other"
                                                                       :mtype "application/json"
                                                                       :is-active true}))))

(t/deftest sso-gate-delete-webhook-checks-the-team-of-the-webhook
  (let [{:keys [team-id] :as fixture} (organization-sso-fixture)
        webhook                       (th/create-webhook* {:team-id team-id})]
    (t/is (sso-required-for-the-fixture-team? fixture :delete-webhook {:id (:id webhook)}))))

(defn- create-font-variant*
  [team-id font-id]
  (th/db-insert! :team-font-variant {:id (uuid/random)
                                     :team-id team-id
                                     :font-id font-id
                                     :font-family "Sample"
                                     :font-weight 400
                                     :font-style "normal"}))

(t/deftest sso-gate-download-font-checks-the-team-of-the-font
  (let [{:keys [team-id] :as fixture} (organization-sso-fixture)
        variant                       (create-font-variant* team-id (uuid/random))]
    (t/is (sso-required-for-the-fixture-team? fixture :download-font {:id (:id variant)}))))

(t/deftest sso-gate-download-font-family-checks-the-team-of-the-family
  (let [{:keys [team-id] :as fixture} (organization-sso-fixture)
        font-id                       (uuid/random)]
    (create-font-variant* team-id font-id)
    (t/is (sso-required-for-the-fixture-team? fixture :download-font-family {:font-id font-id}))))

(t/deftest sso-gate-download-font-family-refuses-a-deleted-family
  (let [{:keys [team-id] :as fixture} (organization-sso-fixture)
        font-id                       (uuid/random)
        variant                       (create-font-variant* team-id font-id)]
    (th/db-update! :team-font-variant {:deleted-at (ct/now)} {:id (:id variant)})
    (t/is (refused-with-the-handler-error? fixture :download-font-family {:font-id font-id}
                                           :object-not-found))))

(t/deftest sso-gate-create-export-binfile-job-checks-its-files
  (let [{:keys [file-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-fixture-team? fixture :create-export-binfile-job
                                              {:params {:file-ids #{file-id}
                                                        :export-type :detach-libraries}}))))

(t/deftest sso-gate-create-import-binfile-job-checks-its-project
  (let [{:keys [project-id] :as fixture} (organization-sso-fixture)]
    (t/is (sso-required-for-the-fixture-team? fixture :create-import-binfile-job
                                              {:params {:project-id project-id
                                                        :name "imported"}
                                               :upload-id (uuid/random)}))))

;; A method that reaches a team through an id of its own checks the
;; permission its handler requires before the gate reveals the organization
;; of that team.

(defn- refused-by-the-handler?
  "True when `out` failed with the handler's own `code` error, without the
  organization or the team in it, and the gate never looked up the SSO of
  the team of `fixture`."
  [{:keys [sso-team-id lookups]} out code]
  (let [data (ex-data (:error out))]
    (and (= code (:code data))
         (nil? (:organization-id data))
         (nil? (:team-id data))
         (not-any? #{sso-team-id} @lookups))))

(defn- sso-required-for-the-hidden-team?
  "True when `out` failed for the SSO of the organization that owns the
  team of `fixture`."
  [{:keys [sso-team-id organization-id]} out]
  (let [data (ex-data (:error out))]
    (and (= :nitrate-sso-required (:code data))
         (= organization-id (:organization-id data))
         (= sso-team-id (:team-id data)))))

;; A font family keeps its id when its team is duplicated. Its download
;; reads one team, and checks the permissions and the SSO of that team.

(defn- create-stored-font-variant*
  "Creates a variant of `font-id` in `team-id`, of `weight`, with a TTF
  file in the storage. Returns the variant."
  [team-id font-id weight]
  (let [storage (::sto/storage th/*system*)
        sobject (sto/put-object! storage {::sto/content (sto/content "font data")
                                          :bucket "team-font-variant"
                                          :content-type "font/ttf"})]
    (th/db-insert! :team-font-variant {:id (uuid/random)
                                       :team-id team-id
                                       :font-id font-id
                                       :font-family "Sample"
                                       :font-weight weight
                                       :font-style "normal"
                                       :ttf-file-id (:id sobject)})))

(defn- zip-entry-names
  "Returns the names of the entries of the zip that a font download
  `result` points to."
  [result]
  (let [storage (::sto/storage th/*system*)
        sobject (sto/get-object storage (:id result))]
    (with-open [input (ZipInputStream. ^InputStream (sto/get-object-data storage sobject))]
      (loop [names []]
        (if-let [entry (.getNextEntry input)]
          (recur (conj names (.getName entry)))
          names)))))

(t/deftest download-font-family-checks-the-sso-of-the-requested-team
  (let [{:keys [profile-id team-id sso-team-id nitrate-call] :as fixture} (hidden-sso-team-fixture 861)
        font-id                                                          (uuid/random)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (create-stored-font-variant* team-id font-id 400)
    (create-stored-font-variant* sso-team-id font-id 700)
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :download-font-family
                                ::rpc/profile-id profile-id
                                :font-id font-id
                                :team-id sso-team-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))))))

(t/deftest download-font-family-zips-the-requested-team-without-the-sso-of-another
  (let [{:keys [profile-id team-id sso-team-id lookups nitrate-call]} (hidden-sso-team-fixture 863)
        font-id                                                      (uuid/random)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (create-stored-font-variant* sso-team-id font-id 700)
    (create-stored-font-variant* team-id font-id 400)
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :download-font-family
                                ::rpc/profile-id profile-id
                                :font-id font-id
                                :team-id team-id})]
        (t/is (th/success? out))
        (t/is (= ["Sample-400.ttf"] (zip-entry-names (:result out))))
        (t/is (not-any? #{sso-team-id} @lookups))))))

(t/deftest download-font-family-without-team-id-zips-the-only-team-the-profile-can-read
  (let [{:keys [profile-id team-id sso-team-id lookups nitrate-call]} (hidden-sso-team-fixture 865)
        font-id                                                      (uuid/random)]
    (create-stored-font-variant* sso-team-id font-id 700)
    (create-stored-font-variant* team-id font-id 400)
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :download-font-family
                                ::rpc/profile-id profile-id
                                :font-id font-id})]
        (t/is (th/success? out))
        (t/is (= ["Sample-400.ttf"] (zip-entry-names (:result out))))
        (t/is (not-any? #{sso-team-id} @lookups))))))

(t/deftest download-font-family-leaves-a-team-the-profile-cannot-read-to-the-handler
  (let [{:keys [profile-id team-id sso-team-id nitrate-call] :as fixture} (hidden-sso-team-fixture 867)
        font-id                                                          (uuid/random)]
    (create-stored-font-variant* team-id font-id 400)
    (create-stored-font-variant* sso-team-id font-id 700)
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :download-font-family
                                ::rpc/profile-id profile-id
                                :font-id font-id
                                :team-id sso-team-id})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))))))

(t/deftest download-font-family-without-team-id-refuses-a-family-of-several-teams
  (let [{:keys [profile-id team-id sso-team-id nitrate-call] :as fixture} (hidden-sso-team-fixture 869)
        font-id                                                          (uuid/random)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (create-stored-font-variant* team-id font-id 400)
    (create-stored-font-variant* sso-team-id font-id 700)
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :download-font-family
                                ::rpc/profile-id profile-id
                                :font-id font-id})]
        (t/is (refused-by-the-handler? fixture out :font-family-in-several-teams))))))

(t/deftest download-font-family-zips-the-prepared-variants-after-a-change-during-sso-lookup
  (let [profile (th/create-profile* 2001 {:is-active true})
        team-id (:default-team-id profile)
        font-id (uuid/random)
        variant (create-stored-font-variant* team-id font-id 400)]
    (with-redefs [nitrate/call (fn [_cfg method _params]
                                 (when (= method :get-organization-sso-by-team)
                                   (th/db-update! :team-font-variant
                                                  {:font-weight 900}
                                                  {:id (:id variant)})
                                   {:active false
                                    :organization-id (uuid/random)}))]
      (let [out (gated-command {::th/type :download-font-family
                                ::rpc/profile-id (:id profile)
                                :font-id font-id
                                :team-id team-id})]
        (t/is (th/success? out))
        (t/is (= ["Sample-400.ttf"] (zip-entry-names (:result out))))))))

(t/deftest download-font-leaves-a-variant-the-profile-cannot-read-to-the-handler
  (let [{:keys [profile-id sso-team-id nitrate-call] :as fixture} (hidden-sso-team-fixture 871)
        variant                                                  (create-stored-font-variant* sso-team-id (uuid/random) 400)]
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :download-font
                                ::rpc/profile-id profile-id
                                :id (:id variant)})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))))))

(defn- create-share-link*
  "Creates a share link on `file-id` as `profile-id` and returns it."
  [profile-id file-id]
  (:result (th/command! {::th/type :create-share-link
                         ::rpc/profile-id profile-id
                         :file-id file-id
                         :pages #{}
                         :who-comment "team"
                         :who-inspect "all"})))

(t/deftest delete-share-link-leaves-a-viewer-to-the-handler
  (let [{:keys [profile-id owner-id sso-team-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 711)
        slink                                                                     (create-share-link* owner-id file-id)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :delete-share-link
                                ::rpc/profile-id profile-id
                                :id (:id slink)})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))))))

(t/deftest delete-share-link-checks-the-organization-for-an-editor-who-did-not-create-the-link
  (let [{:keys [profile-id owner-id sso-team-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 713)
        slink                                                                     (create-share-link* owner-id file-id)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :delete-share-link
                                ::rpc/profile-id profile-id
                                :id (:id slink)})]
        (t/is (sso-required-for-the-hidden-team? fixture out))))))

(t/deftest delete-share-link-checks-the-organization-for-an-admin-who-did-not-create-the-link
  (let [{:keys [profile-id owner-id sso-team-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 715)
        slink                                                                     (create-share-link* owner-id file-id)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :admin})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :delete-share-link
                                ::rpc/profile-id profile-id
                                :id (:id slink)})]
        (t/is (sso-required-for-the-hidden-team? fixture out))))))

(t/deftest delete-file-object-thumbnails-leaves-a-viewer-to-the-handler
  (let [{:keys [profile-id sso-team-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 723)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :delete-file-object-thumbnails
                                ::rpc/profile-id profile-id
                                :object-ids [(object-id file-id)]})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))))))

(t/deftest get-file-plugin-data-leaves-a-file-the-profile-cannot-read-to-the-handler
  (let [{:keys [profile-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 725)]
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :get-file-plugin-data
                                ::rpc/profile-id profile-id
                                :id file-id})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))))))

(t/deftest update-webhook-leaves-a-viewer-to-the-handler
  (let [{:keys [profile-id sso-team-id nitrate-call] :as fixture} (hidden-sso-team-fixture 727)
        webhook                                                  (th/create-webhook* {:team-id sso-team-id})]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :update-webhook
                                ::rpc/profile-id profile-id
                                :id (:id webhook)
                                :uri "http://example.com/other"
                                :mtype "application/json"
                                :is-active true})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))))))

(t/deftest delete-webhook-leaves-a-viewer-to-the-handler
  (let [{:keys [profile-id sso-team-id nitrate-call] :as fixture} (hidden-sso-team-fixture 729)
        webhook                                                  (th/create-webhook* {:team-id sso-team-id})]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :delete-webhook
                                ::rpc/profile-id profile-id
                                :id (:id webhook)})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))))))

(t/deftest delete-webhook-checks-the-organization-for-an-editor
  (let [{:keys [profile-id sso-team-id nitrate-call] :as fixture} (hidden-sso-team-fixture 731)
        webhook                                                  (th/create-webhook* {:team-id sso-team-id})]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :delete-webhook
                                ::rpc/profile-id profile-id
                                :id (:id webhook)})]
        (t/is (sso-required-for-the-hidden-team? fixture out))))))

;; A move and the creation of an import or export job check the permission
;; that the handler requires on each source and destination before the gate
;; reveals the organization that owns it, and a refusal leaves nothing
;; behind.

(defn- project-of-file
  [file-id]
  (:project-id (th/db-get :file {:id file-id})))

(defn- team-of-project
  [project-id]
  (:team-id (th/db-get :project {:id project-id})))

(defn- count-jobs
  []
  (count (th/db-exec! ["SELECT id FROM job"])))

(defn- upload-package*
  "Uploads a `.penpot` package in one chunk as `profile-id` and returns
  the id of its upload session."
  [profile-id]
  (let [session-id (-> (th/command! {::th/type :create-upload-session
                                     ::rpc/profile-id profile-id
                                     :total-chunks 1})
                       :result
                       :session-id)
        path       (th/tempfile "backend_tests/test_files/svg-attrs-camel-case.penpot")]
    (th/multipart-command! {::th/type :upload-chunk
                            ::rpc/profile-id profile-id
                            :session-id session-id
                            :index 0
                            :content {:filename "package.penpot"
                                      :path     path
                                      :mtype    "application/zip"
                                      :size     (fs/size path)}})
    session-id))

(defn- upload-assembled?
  [session-id]
  (some? (:deleted-at (th/db-get :upload-session {:id session-id} {::db/remove-deleted false}))))

(t/deftest move-files-leaves-a-viewer-of-a-source-to-the-handler
  (let [{:keys [profile-id project-id sso-team-id sso-project-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 741)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :move-files
                                ::rpc/profile-id profile-id
                                :ids #{file-id}
                                :project-id project-id})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))
        (t/is (= sso-project-id (project-of-file file-id)))))))

(t/deftest move-files-leaves-a-viewer-of-the-destination-to-the-handler
  (let [{:keys [profile-id project-id sso-team-id sso-project-id nitrate-call] :as fixture} (hidden-sso-team-fixture 743)
        file                                                                                (th/create-file* 744 {:profile-id profile-id
                                                                                                                  :project-id project-id})]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :move-files
                                ::rpc/profile-id profile-id
                                :ids #{(:id file)}
                                :project-id sso-project-id})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))
        (t/is (= project-id (project-of-file (:id file))))))))

(t/deftest move-files-checks-the-organization-for-an-editor-of-a-source
  (let [{:keys [profile-id project-id sso-team-id sso-project-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 745)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :move-files
                                ::rpc/profile-id profile-id
                                :ids #{file-id}
                                :project-id project-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))
        (t/is (= sso-project-id (project-of-file file-id)))))))

(t/deftest move-files-checks-the-organization-for-an-editor-of-the-destination
  (let [{:keys [profile-id project-id sso-team-id sso-project-id nitrate-call] :as fixture} (hidden-sso-team-fixture 747)
        file                                                                                (th/create-file* 748 {:profile-id profile-id
                                                                                                                  :project-id project-id})]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :move-files
                                ::rpc/profile-id profile-id
                                :ids #{(:id file)}
                                :project-id sso-project-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))
        (t/is (= project-id (project-of-file (:id file))))))))

(t/deftest move-project-leaves-a-viewer-of-the-source-to-the-handler
  (let [{:keys [profile-id team-id sso-team-id sso-project-id nitrate-call] :as fixture} (hidden-sso-team-fixture 749)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :move-project
                                ::rpc/profile-id profile-id
                                :project-id sso-project-id
                                :team-id team-id})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))
        (t/is (= sso-team-id (team-of-project sso-project-id)))))))

(t/deftest move-project-leaves-a-viewer-of-the-destination-to-the-handler
  (let [{:keys [profile-id team-id sso-team-id nitrate-call] :as fixture} (hidden-sso-team-fixture 751)
        project                                                           (th/create-project* 752 {:profile-id profile-id
                                                                                                   :team-id team-id})]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :move-project
                                ::rpc/profile-id profile-id
                                :project-id (:id project)
                                :team-id sso-team-id})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))
        (t/is (= team-id (team-of-project (:id project))))))))

(t/deftest move-project-checks-the-organization-for-an-editor-of-the-source
  (let [{:keys [profile-id team-id sso-team-id sso-project-id nitrate-call] :as fixture} (hidden-sso-team-fixture 753)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :move-project
                                ::rpc/profile-id profile-id
                                :project-id sso-project-id
                                :team-id team-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))
        (t/is (= sso-team-id (team-of-project sso-project-id)))))))

(t/deftest move-project-checks-the-organization-for-an-editor-of-the-destination
  (let [{:keys [profile-id team-id sso-team-id nitrate-call] :as fixture} (hidden-sso-team-fixture 755)
        project                                                           (th/create-project* 756 {:profile-id profile-id
                                                                                                   :team-id team-id})]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :move-project
                                ::rpc/profile-id profile-id
                                :project-id (:id project)
                                :team-id sso-team-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))
        (t/is (= team-id (team-of-project (:id project))))))))

(t/deftest move-project-challenges-before-rejecting-the-same-team
  (let [{:keys [profile-id sso-team-id sso-project-id nitrate-call] :as fixture} (hidden-sso-team-fixture 1101)]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :move-project
                                ::rpc/profile-id profile-id
                                :project-id sso-project-id
                                :team-id sso-team-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))
        (t/is (= sso-team-id (team-of-project sso-project-id)))))))

(t/deftest create-import-binfile-job-leaves-a-viewer-to-the-handler
  (let [{:keys [profile-id sso-team-id sso-project-id nitrate-call] :as fixture} (hidden-sso-team-fixture 757)
        upload-id                                                               (upload-package* profile-id)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :create-import-binfile-job
                                ::rpc/profile-id profile-id
                                :params {:project-id sso-project-id
                                         :name "imported"}
                                :upload-id upload-id})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))
        (t/is (not (upload-assembled? upload-id)))
        (t/is (zero? (count-jobs)))))))

(t/deftest create-import-binfile-job-checks-the-organization-for-an-editor
  (let [{:keys [profile-id sso-team-id sso-project-id nitrate-call] :as fixture} (hidden-sso-team-fixture 759)
        upload-id                                                               (upload-package* profile-id)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :create-import-binfile-job
                                ::rpc/profile-id profile-id
                                :params {:project-id sso-project-id
                                         :name "imported"}
                                :upload-id upload-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))
        (t/is (not (upload-assembled? upload-id)))
        (t/is (zero? (count-jobs)))))))

(t/deftest create-export-binfile-job-leaves-a-file-the-profile-cannot-read-to-the-handler
  (let [{:keys [profile-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 761)]
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :create-export-binfile-job
                                ::rpc/profile-id profile-id
                                :params {:file-ids #{file-id}
                                         :export-type :detach-libraries}})]
        (t/is (refused-by-the-handler? fixture out :object-not-found))
        (t/is (zero? (count-jobs)))))))

(t/deftest create-export-binfile-job-checks-the-organization-for-a-viewer
  (let [{:keys [profile-id sso-team-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 763)]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :create-export-binfile-job
                                ::rpc/profile-id profile-id
                                :params {:file-ids #{file-id}
                                         :export-type :detach-libraries}})]
        (t/is (sso-required-for-the-hidden-team? fixture out))
        (t/is (zero? (count-jobs)))))))

;; A finished job answers with what it produced, so reading it checks the
;; teams of the files it exports, or of the project it imports into.

(defn- completed-export-job*
  "An export job of `file-id` that `profile-id` created, completed with a
  package to download."
  [profile-id file-id]
  (let [job-id (-> (th/command! {::th/type :create-export-binfile-job
                                 ::rpc/profile-id profile-id
                                 :params {:file-ids #{file-id}
                                          :export-type :detach-libraries}})
                   :result
                   :id)]
    (th/db-exec! ["UPDATE job SET status = 'completed', result = ?::jsonb WHERE id = ?"
                  (json/encode {:resource-uri "http://localhost/assets/by-id/package"
                                :filename     "export.penpot"
                                :mtype        "application/zip"
                                :size         1})
                  job-id])
    job-id))

(defn- granted-session-request
  "The request of a session of `profile-id` that holds an unexpired SSO
  grant for `organization-id`."
  [profile-id organization-id]
  {::http/request {::session/session {:id         (uuid/random)
                                      :profile-id profile-id
                                      :props      {:sso {organization-id (ct/in-future {:hours 1})}}}}})

(t/deftest get-job-checks-the-organization-of-the-files-of-an-export
  (let [{:keys [owner-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 981)
        job-id                                              (completed-export-job* owner-id file-id)]
    (with-redefs [nitrate/call nitrate-call]
      ;; A request without an SSO grant, as one an access token authenticates.
      (let [out (gated-command {::th/type :get-job
                                ::rpc/profile-id owner-id
                                :id job-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))))))

(t/deftest get-job-checks-the-organization-of-the-project-of-an-import
  (let [{:keys [owner-id sso-project-id nitrate-call] :as fixture} (hidden-sso-team-fixture 983)
        job-id                                                     (-> (th/command! {::th/type :create-import-binfile-job
                                                                                     ::rpc/profile-id owner-id
                                                                                     :params {:project-id sso-project-id
                                                                                              :name "imported"}
                                                                                     :upload-id (upload-package* owner-id)})
                                                                       :result
                                                                       :id)]
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :get-job
                                ::rpc/profile-id owner-id
                                :id job-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))))))

(t/deftest get-job-leaves-a-job-of-another-profile-to-the-handler
  (let [{:keys [profile-id owner-id file-id lookups nitrate-call] :as fixture} (hidden-sso-team-fixture 985)
        job-id                                                              (completed-export-job* owner-id file-id)]
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :get-job
                                ::rpc/profile-id profile-id
                                :id job-id})]
        (t/is (refused-by-the-handler? fixture out :job-not-found))
        (t/is (empty? @lookups))))))

(t/deftest get-job-answers-the-owner-with-an-sso-grant
  (let [{:keys [owner-id file-id organization-id nitrate-call]} (hidden-sso-team-fixture 987)
        job-id                                                  (completed-export-job* owner-id file-id)]
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command (with-meta {::th/type :get-job
                                           ::rpc/profile-id owner-id
                                           :id job-id}
                                 (granted-session-request owner-id organization-id)))]
        (t/is (th/success? out))
        (t/is (= "completed" (-> out :result :status)))
        (t/is (= "export.penpot" (-> out :result :result :filename)))))))

(t/deftest get-job-skips-a-file-moved-to-a-team-the-owner-cannot-reach
  (let [{:keys [profile-id project-id sso-team-id sso-project-id lookups nitrate-call]} (hidden-sso-team-fixture 989)
        file                                                                          (th/create-file* 990 {:profile-id profile-id
                                                                                                            :project-id project-id})
        job-id                                                                        (completed-export-job* profile-id (:id file))]
    (th/db-update! :file {:project-id sso-project-id} {:id (:id file)})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :get-job
                                ::rpc/profile-id profile-id
                                :id job-id})]
        (t/is (th/success? out))
        (t/is (= "completed" (-> out :result :status)))
        (t/is (not-any? #{sso-team-id} @lookups))))))

(defn- job-gains-file-during-policy-check
  [method n]
  (let [{:keys [profile-id project-id team-id sso-team-id file-id organization-id nitrate-call lookups]}
        (hidden-sso-team-fixture n)
        file   (th/create-file* (inc n) {:profile-id profile-id :project-id project-id})
        job-id (completed-export-job* profile-id (:id file))
        gate   (method-sso-gate method)]
    ;; Stored params are server-owned, and JSON UUIDs are decoded as strings.
    (th/db-exec! ["UPDATE job SET params = jsonb_set(params, '{file-ids}', ?::jsonb) WHERE id = ?"
                  (json/encode [(str (:id file)) (str file-id) (str file-id)])
                  job-id])
    (t/is (= [(str (:id file)) (str file-id) (str file-id)]
             (-> (jobs/get-job th/*system* job-id) :params :file-ids)))
    (with-redefs [nitrate/call (fn [cfg operation params]
                                 (when (and (= :get-organization-sso-by-team operation)
                                            (= team-id (:team-id params)))
                                   (th/create-team-role* {:team-id sso-team-id
                                                          :profile-id profile-id
                                                          :role :viewer}))
                                 (nitrate-call cfg operation params))
                  audit/submit (constantly nil)]
      (let [data (ex-data (sso-gate-call gate profile-id {:id job-id}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))
        (t/is (= [team-id sso-team-id] @lookups))))))

(t/deftest get-job-audits-a-file-gained-in-an-already-checked-team
  (let [{:keys [profile-id project-id team-id file-id organization-id]}
        (hidden-sso-team-fixture 16021)
        accessible (th/create-file* 16023 {:profile-id profile-id :project-id project-id})
        job-id     (completed-export-job* profile-id (:id accessible))
        events     (atom [])
        calls      (atom 0)]
    (th/db-exec! ["UPDATE job SET params = jsonb_set(params, '{file-ids}', ?::jsonb) WHERE id = ?"
                  (json/encode [(str (:id accessible)) (str file-id) (str file-id)])
                  job-id])
    (binding [cf/audit-persist? true]
      (with-redefs [nitrate/get-sso-policy
                    (fn [_ _ checked-team _]
                      (swap! calls inc)
                      (t/is (= team-id checked-team))
                      (th/db-update! :file {:project-id project-id} {:id file-id})
                      {:organization-id organization-id :active true :has-issuer true :exempt true})
                    nitrate/call (constantly nil)
                    audit/submit (fn [_ event] (swap! events conj event))]
        (t/is (th/success? (gated-command {::th/type :get-job
                                           ::rpc/profile-id profile-id
                                           :id job-id})))
        (t/is (= 1 @calls))
        (t/is (= 1 (count @events)))
        (t/is (= #{{:organization-id organization-id :team-id team-id
                    :resource {:type :file :id (:id accessible)}}
                   {:organization-id organization-id :team-id team-id
                    :resource {:type :file :id file-id}}}
                 (set (get-in (first @events) [:props :sso-exemptions]))))
        (t/is (= 2 (count (get-in (first @events) [:props :sso-exemptions]))))))))

(defn- get-job-recheck-audit-scenario
  [n {:keys [active grant move]}]
  (let [{:keys [profile-id project-id team-id file-id organization-id]}
        (hidden-sso-team-fixture n)
        accessible    (th/create-file* (+ n 2) {:profile-id profile-id :project-id project-id})
        job-id        (completed-export-job* profile-id (:id accessible))
        events        (atom [])
        lookups       (atom [])
        snapshots     (atom [])
        read-snapshot prepare/get-resource-read-snapshot
        request       {::th/type :get-job ::rpc/profile-id profile-id :id job-id}
        request       (if grant
                        (with-meta request (granted-session-request profile-id organization-id))
                        request)]
    (th/db-exec! ["UPDATE job SET params = jsonb_set(params, '{file-ids}', ?::jsonb) WHERE id = ?"
                  (json/encode [(str (:id accessible)) (str file-id)])
                  job-id])
    (binding [cf/audit-persist? true]
      (with-redefs [prepare/get-resource-read-snapshot
                    (fn [cfg profile-id ref share-id]
                      (let [snapshot (read-snapshot cfg profile-id ref share-id)]
                        (swap! snapshots conj [ref (:team-id snapshot)])
                        snapshot))
                    nitrate/get-sso-policy
                    (fn [_ _ checked-team _]
                      (swap! lookups conj checked-team)
                      (when move
                        (th/db-update! :file {:project-id project-id} {:id file-id}))
                      {:organization-id organization-id :active active :has-issuer true :exempt true})
                    nitrate/call (constantly nil)
                    audit/submit (fn [_ event] (swap! events conj event))]
        (let [out (gated-command request)]
          {:out out
           :events @events
           :lookups @lookups
           :snapshots @snapshots
           :team-id team-id
           :file-id file-id
           :accessible-id (:id accessible)
           :organization-id organization-id})))))

(t/deftest get-job-recheck-with-session-grant-does-not-audit-exemptions
  (let [{:keys [out events lookups snapshots team-id file-id]}
        (get-job-recheck-audit-scenario 16031 {:active true :grant true :move true})]
    (t/is (th/success? out))
    (t/is (= [team-id] lookups))
    (t/is (= [[[:file file-id] nil] [[:file file-id] team-id]]
             (filterv #(= [:file file-id] (first %)) snapshots)))
    (t/is (= 1 (count events)))
    (t/is (not (contains? (:props (first events)) :sso-exemptions)))))

(t/deftest get-job-recheck-with-inactive-policy-does-not-audit-exemptions
  (let [{:keys [out events lookups snapshots team-id file-id]}
        (get-job-recheck-audit-scenario 16041 {:active false :move true})]
    (t/is (th/success? out))
    (t/is (= [team-id] lookups))
    (t/is (= [[[:file file-id] nil] [[:file file-id] team-id]]
             (filterv #(= [:file file-id] (first %)) snapshots)))
    (t/is (= 1 (count events)))
    (t/is (not (contains? (:props (first events)) :sso-exemptions)))))

(t/deftest get-job-recheck-does-not-audit-an-inaccessible-file
  (let [{:keys [out events lookups snapshots team-id file-id accessible-id organization-id]}
        (get-job-recheck-audit-scenario 16051 {:active true})]
    (t/is (th/success? out))
    (t/is (= [team-id] lookups))
    (t/is (= [[[:file file-id] nil] [[:file file-id] nil]]
             (filterv #(= [:file file-id] (first %)) snapshots)))
    (t/is (= 1 (count events)))
    (t/is (= [{:organization-id organization-id :team-id team-id
               :resource {:type :file :id accessible-id}}]
             (get-in (first events) [:props :sso-exemptions])))
    (t/is (not (str/includes? (pr-str (first events)) (str file-id))))))

(t/deftest get-job-rechecks-file-access-gained-during-policy-check
  (job-gains-file-during-policy-check :get-job 16001))

(t/deftest cancel-job-rechecks-file-access-gained-during-policy-check
  (job-gains-file-during-policy-check :cancel-job 16003))

(t/deftest cancel-job-checks-the-organization-of-the-files-of-an-export
  (let [{:keys [owner-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 991)
        job-id                                              (completed-export-job* owner-id file-id)]
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :cancel-job
                                ::rpc/profile-id owner-id
                                :id job-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))))))

(t/deftest get-file-checks-the-organization-of-its-project-id
  (let [{:keys [profile-id project-id sso-team-id sso-project-id nitrate-call] :as fixture} (hidden-sso-team-fixture 993)
        file                                                                               (th/create-file* 994 {:profile-id profile-id
                                                                                                                 :project-id project-id})]
    (th/create-team-role* {:team-id sso-team-id
                           :profile-id profile-id
                           :role :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type :get-file
                                ::rpc/profile-id profile-id
                                :id (:id file)
                                :project-id sso-project-id})]
        (t/is (sso-required-for-the-hidden-team? fixture out))))))

(defn- team-sso-switch-mock
  "Wraps `call-mock` so the SSO of the organization of a team is whatever
  `team-sso` holds when the gate asks for it."
  [call-mock team-sso]
  (fn [cfg method params]
    (if (= method :get-organization-sso-by-team)
      @team-sso
      (call-mock cfg method params))))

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
                  :teams-to-leave  []
                  :keep-default-team-requested? true}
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
                  :teams-to-leave  []
                  :skip-validation true
                  :keep-default-team-requested? true}
            out  (th/command! data)]

        (t/is (not (th/success? out)))
        (t/is (= :validation (th/ex-type (:error out))))
        (t/is (= :organization-owner-cannot-leave (th/ex-code (:error out))))))))

(t/deftest leave-organization-cannot-delete-an-unrelated-read-only-owner-team
  (let [owner       (th/create-profile* 1 {:is-active true})
        profile     (th/create-profile* 2 {:is-active true})
        personal    (th/create-team* 98 {:profile-id (:id profile)})
        other       (th/create-team* 99 {:profile-id (:id profile)})
        org-id      (uuid/random)
        summary     (make-organization-summary :organization-id org-id
                                               :organization-name "Test Org"
                                               :owner-id (:id owner)
                                               :your-penpot-teams [(:id personal)]
                                               :organization-teams [(:id other)])]
    (th/db-update! :team-profile-rel
                   {:is-owner true :is-admin false :can-edit false}
                   {:team-id (:id other) :profile-id (:id profile)})
    (with-redefs [nitrate/call (nitrate-call-mock summary)]
      (let [out (th/command! {::th/type :leave-organization
                              ::rpc/profile-id (:id profile)
                              :id org-id
                              :name "Test Org"
                              :default-team-id (:id personal)
                              :teams-to-delete [(:id other)]
                              :teams-to-leave []})]
        (t/is (not (th/success? out)))
        (t/is (nil? (:deleted-at (th/db-get :team {:id (:id other)}
                                            {::db/remove-deleted false}))))))))

(t/deftest leave-organization-does-not-trust-a-forged-personal-team
  (let [owner    (th/create-profile* 1 {:is-active true})
        profile  (th/create-profile* 2 {:is-active true})
        personal (th/create-team* 98 {:profile-id (:id profile)})
        other    (th/create-team* 99 {:profile-id (:id profile)})
        org-id   (uuid/random)
        summary  (make-organization-summary :organization-id org-id
                                            :organization-name "Test Org"
                                            :owner-id (:id owner)
                                            :your-penpot-teams [(:id personal)]
                                            :organization-teams [(:id other)])]
    (th/db-update! :team-profile-rel
                   {:is-owner true :is-admin false :can-edit false}
                   {:team-id (:id other) :profile-id (:id profile)})
    (with-redefs [nitrate/call (nitrate-call-mock summary)]
      (let [out (th/command! {::th/type :leave-organization
                              ::rpc/profile-id (:id profile)
                              :id org-id
                              :name "Test Org"
                              :default-team-id (:id other)
                              :teams-to-delete [(:id personal)]
                              :teams-to-leave []})]
        (t/is (not (th/success? out)))
        (t/is (nil? (:deleted-at (th/db-get :team {:id (:id other)}
                                            {::db/remove-deleted false}))))))))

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

  ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Unit Tests for calculate-valid-teams
  ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private calculate-valid-teams
  (or (ns-resolve 'app.rpc.commands.nitrate 'calculate-valid-teams)
      (throw (ex-info "Unable to resolve calculate-valid-teams"
                      {:ns 'app.rpc.commands.nitrate
                       :symbol 'calculate-valid-teams}))))

(defn- make-team [id & {:keys [is-owner num-members member-ids]
                        :or   {is-owner false num-members 1 member-ids []}}]
  {:id id :is-owner is-owner :num-members num-members :member-ids member-ids})

(t/deftest calculate-valid-teams-no-organization-teams
  (let [default-id (uuid/random)
        default-team (make-team default-id)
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
        default    (make-team default-id)
        solo-team  (make-team team-id :is-owner true :num-members 1)
        result     (calculate-valid-teams [default solo-team] default-id)]
    (t/is (contains? (:valid-teams-to-delete-ids result) team-id))
    (t/is (empty? (:valid-teams-to-transfer result)))
    (t/is (empty? (:valid-teams-to-exit result)))))

(t/deftest calculate-valid-teams-owned-multi-member-team
  (let [default-id (uuid/random)
        team-id    (uuid/random)
        default    (make-team default-id)
        ;; owner of a team with 3 members — must be transferred
        multi-team (make-team team-id :is-owner true :num-members 3)
        result     (calculate-valid-teams [default multi-team] default-id)]
    (t/is (empty? (:valid-teams-to-delete-ids result)))
    (t/is (= [team-id] (map :id (:valid-teams-to-transfer result))))
    (t/is (empty? (:valid-teams-to-exit result)))))

(t/deftest calculate-valid-teams-non-owner-multi-member-team
  (let [default-id (uuid/random)
        team-id    (uuid/random)
        default    (make-team default-id)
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
        default      (make-team default-id)
        solo-team    (make-team solo-id     :is-owner true  :num-members 1)
        transfer-team (make-team transfer-id :is-owner true  :num-members 2)
        exit-team    (make-team exit-id     :is-owner false :num-members 3)
        result       (calculate-valid-teams [default solo-team transfer-team exit-team] default-id)]
    (t/is (= #{solo-id} (:valid-teams-to-delete-ids result)))
    (t/is (= [transfer-id] (map :id (:valid-teams-to-transfer result))))
    (t/is (= [exit-id] (map :id (:valid-teams-to-exit result))))
    (t/is (= default-id (:id (:valid-default-team result))))))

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
                  teams/initialize-user-in-organization (fn [& _] nil)]
      (let [out (th/command! {::th/type :add-team-to-organization
                              ::rpc/profile-id (:id owner)
                              :team-id (:id team)
                              :organization-id organization-id})]
        (t/is (th/success? out))))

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

(t/deftest add-team-to-organization-drops-the-cached-sso-passes-of-the-team
  (let [owner           (th/create-profile* 341 {:is-active true})
        org-owner       (th/create-profile* 342 {:is-active true})
        team            (th/create-team* 341 {:profile-id (:id owner)})
        organization-id (uuid/random)
        team-sso        (atom nil)
        gate            (method-sso-gate :get-team)]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (team-sso-switch-mock
                                (add-team-to-organization-nitrate-mock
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
                                  :sso-active? true})
                                team-sso)
                  audit/submit (constantly nil)
                  teams/initialize-user-in-organization (fn [& _] nil)]
      ;; Read while the team belongs to no organization: the pass is cached.
      (t/is (= ::handler-called (sso-gate-call gate (:id owner) {:id (:id team)})))
      (reset! team-sso (active-sso organization-id))
      (t/is (th/success? (th/command! {::th/type :add-team-to-organization
                                       ::rpc/profile-id (:id owner)
                                       :team-id (:id team)
                                       :organization-id organization-id})))
      (let [data (ex-data (sso-gate-call gate (:id owner) {:id (:id team)}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))))))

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

(t/deftest remove-team-from-organization-drops-the-cached-sso-passes-of-the-team
  (let [owner           (th/create-profile* 411 {:is-active true})
        team            (th/create-team* 411 {:profile-id (:id owner)})
        organization-id (uuid/random)
        team-lookups    (atom 0)
        gate            (method-sso-gate :get-team)
        call-mock       (move-team-nitrate-mock
                         {:owner-id (:id owner)
                          :team-id (:id team)
                          :perms-by-organization-id
                          {organization-id {:owner-id (uuid/random)
                                            :permissions {:move-teams "always"}}}
                          :calls (atom [])})]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (fn [cfg method params]
                                 (if (= method :get-organization-sso-by-team)
                                   (do (swap! team-lookups inc)
                                       {:active false :organization-id organization-id})
                                   (call-mock cfg method params)))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (sso-gate-call gate (:id owner) {:id (:id team)})))
      (t/is (th/success? (th/command! {::th/type :remove-team-from-organization
                                       ::rpc/profile-id (:id owner)
                                       :team-id (:id team)
                                       :organization-id organization-id
                                       :organization-name "Org"})))
      ;; The pass cached before the team left is not reused.
      (reset! team-lookups 0)
      (t/is (= ::handler-called (sso-gate-call gate (:id owner) {:id (:id team)})))
      (t/is (= 1 @team-lookups)))))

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

;; The SSO gate runs inside the limits of the request and before its
;; conditional response, with one time budget for all its Nitrate calls,
;; and it decides only on a conclusive answer from Nitrate.

(defn- registry-wrapped
  "Wraps a handler that answers ::handler-called the way the registry wraps
  the RPC method `type`, with `mdata` merged into its metadata and `cfg` as
  the registry config."
  [cfg type mdata]
  (let [[method-mdata _] (get-in th/*system* [:app.rpc/methods type])]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (#'rpc/wrap (assoc cfg
                         ::rpc/module "main"
                         ::rpc/metrics-id :rpc-main-timing)
                  (fn [_cfg _params] ::handler-called)
                  (merge method-mdata mdata)))))

(defn- request-params
  "The params of a request of `profile-id` with `body`, from a session that
  holds no organization SSO entry."
  [profile-id body]
  (with-meta (assoc body ::rpc/profile-id profile-id)
    {::http/request {:params           body
                     ::session/session {:profile-id profile-id}}}))

(defn- call-or-cause
  "Calls `f` and returns its result, or the exception it raises."
  [f]
  (try
    (f)
    (catch Throwable cause
      cause)))

(defn- recording-sso-mock
  "Nitrate where the organization of every team has active SSO. It records
  in `lookups` the teams the gate looks up."
  [lookups]
  (fn [_cfg method params]
    (when (= method :get-organization-sso-by-team)
      (swap! lookups conj (:team-id params))
      (active-sso (uuid/random)))))

(t/deftest sso-gate-makes-no-lookup-for-a-request-the-concurrency-limit-refuses
  (let [profile (th/create-profile* 801 {:is-active true})
        lookups (atom [])
        entered (promise)
        release (promise)]
    (th/with-climit [climit {:sso-gate-test/global {:permits 1 :queue 0 :timeout 3000}}]
      (let [cfg     (assoc th/*system* ::rpc/climit climit)
            holder  (climit/wrap cfg
                                 (fn [_cfg _params]
                                   (deliver entered true)
                                   @release
                                   :held)
                                 {::sv/name "holder" ::climit/id :sso-gate-test/global})
            held    (future (holder cfg {}))
            wrapped (registry-wrapped cfg :get-projects {::climit/id :sso-gate-test/global})]
        (t/is (true? (deref entered 5000 false)))
        (with-redefs [nitrate/call (recording-sso-mock lookups)]
          (let [cause (call-or-cause
                       #(wrapped cfg (request-params (:id profile) {:team-id (:default-team-id profile)})))]
            (t/is (= :concurrency-limit (:type (ex-data cause))))
            (t/is (empty? @lookups))))
        (deliver release true)
        (t/is (= :held (deref held 5000 :timeout)))))))

(t/deftest sso-gate-makes-no-lookup-for-a-request-the-rate-limit-refuses
  (let [profile (th/create-profile* 802 {:is-active true})
        lookups (atom [])
        ;; A rate limiter, whose every request is refused below
        cfg     (assoc th/*system* ::rpc/rlimit (agent {}))
        wrapped (registry-wrapped cfg :get-projects {})]
    (with-redefs [nitrate/call                   (recording-sso-mock lookups)
                  app.rpc.rlimit/process-request (constantly {::rlimit/enabled true
                                                              ::rlimit/allowed false})]
      (let [cause (call-or-cause
                   #(wrapped cfg (request-params (:id profile) {:team-id (:default-team-id profile)})))]
        (t/is (= :rate-limit (:type (ex-data cause))))
        (t/is (empty? @lookups))))))

(t/deftest sso-gate-runs-before-a-conditional-response
  (let [profile (th/create-profile* 803 {:is-active true})
        lookups (atom [])
        wrapped (registry-wrapped th/*system* :get-projects
                                  {::cond/get-object (fn [_cfg _params] {:version "v1"})
                                   ::cond/key-fn     (fn [_params object] (:version object))})
        params  (-> (request-params (:id profile) {:team-id (:default-team-id profile)})
                    (assoc ::cond/key (#'cond/fmt-key "v1")))]
    (with-redefs [nitrate/call (recording-sso-mock lookups)]
      (let [cause (binding [cond/*enabled* true]
                    (call-or-cause #(wrapped th/*system* params)))]
        (t/is (= :nitrate-sso-required (:code (ex-data cause))))
        (t/is (= [(:default-team-id profile)] @lookups))))))

(defn- management-wrapped
  "Wraps a handler that answers ::handler-called the way the registry wraps
  a management method that takes a team and allows the :exporter key."
  []
  (binding [cf/flags (conj cf/flags :admin-console)]
    (#'rpc/wrap-management (assoc th/*system* ::rpc/module "management"
                                  ::rpc/metrics-id :rpc-management-timing)
                           (fn [_cfg _params] ::handler-called)
                           {::sv/name                 "sso-gate-test"
                            ::rpc/allowed-shared-keys #{:exporter}
                            ::sm/params               [:map [:team-id ::sm/uuid]]})))

(t/deftest sso-gate-is-not-reached-with-a-refused-shared-key
  (let [profile (th/create-profile* 804 {:is-active true})
        lookups (atom [])
        wrapped (management-wrapped)]
    (with-redefs [nitrate/call (recording-sso-mock lookups)]
      (let [cause (call-or-cause
                   #(wrapped th/*system* (-> (request-params (:id profile) {:team-id (:default-team-id profile)})
                                             (assoc ::rpc/auth-key-id :nexus))))]
        (t/is (= :shared-key-not-allowed (:code (ex-data cause))))
        (t/is (empty? @lookups))))))

(t/deftest sso-gate-is-reached-with-an-allowed-shared-key
  (let [profile (th/create-profile* 805 {:is-active true})
        lookups (atom [])
        wrapped (management-wrapped)]
    (with-redefs [nitrate/call (recording-sso-mock lookups)]
      (let [cause (call-or-cause
                   #(wrapped th/*system* (-> (request-params (:id profile) {:team-id (:default-team-id profile)})
                                             (assoc ::rpc/auth-key-id :exporter))))]
        (t/is (= :nitrate-sso-required (:code (ex-data cause))))
        (t/is (= [(:default-team-id profile)] @lookups))))))

(defn- sso-gate-of
  "Builds the SSO gate of a method with `mdata`, around a handler that
  answers ::handler-called."
  [mdata]
  (binding [cf/flags (conj cf/flags :admin-console)]
    (wrap-sso-pipeline (fn [_cfg _params] ::handler-called) mdata)))

(t/deftest sso-gate-looks-up-a-team-once-for-two-of-its-resources
  (let [profile (th/create-profile* 806 {:is-active true})
        lookups (atom [])
        gate    (sso-gate-of {::sm/params [:map
                                           [:team-id ::sm/uuid]
                                           [:project-id ::sm/uuid]]})]
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (= method :get-organization-sso-by-team)
                                   (swap! lookups conj (:team-id params))
                                   (assoc (active-sso (uuid/random)) :exempt true)))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called
               (gate th/*system* (request-params (:id profile) {:team-id    (:default-team-id profile)
                                                                :project-id (:default-project-id profile)}))))
      (t/is (= [(:default-team-id profile)] @lookups)))))

;; Nitrate over HTTP: the time budget and the answers of the policy
;; endpoints.

(defn- with-nitrate-http
  "Calls `f` with the system config plus a Nitrate client, with the
  admin-console flag on. `respond` answers each HTTP request to Nitrate,
  and the monotonic clock of the time budget reads `clock`, in
  nanoseconds."
  [respond clock f]
  (binding [cf/flags  (conj cf/flags :admin-console)
            cf/config (assoc cf/config :admin-console-uri "http://nitrate.test/")]
    (with-redefs [http.client/req   (fn [_cfg request _options] (respond request))
                  nitrate/now-nanos (fn [] @clock)
                  audit/submit      (constantly nil)]
      (let [client (ig/init-key :app.nitrate/client
                                {::http.client/client (Object.)
                                 ::setup/shared-keys  {:admin-console "test-shared-key"}})]
        (f (assoc th/*system* :app.nitrate/client client))))))

(defn- json-response
  [status body]
  {:status status
   :body   (json/encode body :key-fn json/write-camel-key)})

(defn- sso-request?
  [request]
  (str/ends-with? (str (:uri request)) "/sso"))

(defn- seconds->nanos
  [seconds]
  (* seconds 1000 1000000))

(def ^:private team-mdata
  "Metadata of a method that takes a team."
  {::sm/params [:map [:team-id ::sm/uuid]]})

(t/deftest sso-gate-fails-when-the-retries-spend-the-time-budget
  (let [profile  (th/create-profile* 807 {:is-active true})
        clock    (atom 0)
        timeouts (atom [])
        gate     (sso-gate-of team-mdata)]
    (with-nitrate-http
      (fn [request]
        ;; Each attempt takes 20 seconds and fails.
        (swap! timeouts conj (:timeout request))
        (swap! clock + (seconds->nanos 20))
        (throw (java.io.IOException. "connection reset")))
      clock
      (fn [cfg]
        (let [cause (call-or-cause
                     #(gate cfg (request-params (:id profile) {:team-id (:default-team-id profile)})))]
          (t/is (= :nitrate-unavailable (:type (ex-data cause))))
          ;; The second attempt gets the 10 seconds left, and no third one
          ;; starts.
          (t/is (= [30000 10000] @timeouts)))))))

(t/deftest sso-gate-gives-a-named-organization-and-its-policy-one-time-budget
  (let [profile         (th/create-profile* 808 {:is-active true})
        organization-id (uuid/random)
        clock           (atom 0)
        timeouts        (atom [])
        gate            (sso-gate-of {::sm/params [:map [:organization-id ::sm/uuid]]})]
    (with-nitrate-http
      (fn [request]
        (swap! timeouts conj (:timeout request))
        (if (sso-request? request)
          (json-response 200 {:organization-id (str organization-id)
                              :active          false})
          ;; The membership answers after 25 seconds.
          (do
            (swap! clock + (seconds->nanos 25))
            (json-response 200 {:is-member       true
                                :organization-id (str organization-id)}))))
      clock
      (fn [cfg]
        (t/is (= ::handler-called
                 (gate cfg (request-params (:id profile) {:organization-id organization-id}))))
        (t/is (= [30000 5000] @timeouts))))))

(defn- with-fresh-owner-cache
  "Runs `f` with an empty cache of organization owners, so the test reads
  no owner another test left and, under cloverage, gets a cache built
  from the instrumented `app.util.cache`."
  [f]
  (with-redefs-fn {#'nitrate/team-organization-owner-cache
                   (cache/create :expire "30s" :max-size 2048)}
    f))

(t/deftest sso-gate-gives-the-organization-owner-fallback-and-the-policy-one-time-budget
  (let [owner    (th/create-profile* 809 {:is-active true})
        profile  (th/create-profile* 810 {:is-active true})
        team-id  (:default-team-id owner)
        clock    (atom 0)
        requests (atom [])
        gate     (sso-gate-of team-mdata)]
    (with-fresh-owner-cache
      (fn []
        (with-nitrate-http
          (fn [request]
            (swap! requests conj (str (:uri request)))
            ;; The organization of the team, which says that the profile
            ;; owns it, answers after the whole budget.
            (swap! clock + (seconds->nanos 30))
            (json-response 200 {:id             (str team-id)
                                :is-your-penpot false
                                :organization   {:id            (str (uuid/random))
                                                 :name          "Organization"
                                                 :slug          "organization"
                                                 :owner-id      (str (:id profile))
                                                 :avatar-bg-url "https://example.com/avatar.png"}}))
          clock
          (fn [cfg]
            (let [cause (call-or-cause
                         #(gate cfg (request-params (:id profile) {:team-id team-id})))]
              (t/is (= :nitrate-unavailable (:type (ex-data cause))))
              (t/is (= 1 (count @requests)))
              (t/is (not-any? #(str/ends-with? % "/sso") @requests)))))))))

(defn- get-policy-from
  "Reads the policy of team `team-id` from a Nitrate that answers
  `response`, and returns it or the exception it raises."
  [team-id response]
  (with-nitrate-http
    (constantly response)
    (atom 0)
    (fn [cfg]
      (call-or-cause #(nitrate/get-sso-policy cfg nil team-id (uuid/random))))))

(defn- get-strict-organization-access
  [organization-id profile-id handler]
  (with-nitrate-http
    handler
    (atom 0)
    (fn [cfg]
      (call-or-cause #(nitrate/strict-organization-access? cfg profile-id organization-id)))))

(t/deftest strict-organization-access-accepts-a-valid-member
  (let [org-id (uuid/random)]
    (t/is (true? (get-strict-organization-access
                  org-id (uuid/random)
                  (constantly (json-response 200 {:organization-id (str org-id)
                                                  :is-member true})))))))

(t/deftest strict-organization-access-checks-owner-after-valid-nonmembership
  (let [org-id  (uuid/random)
        profile (uuid/random)]
    (t/is (true? (get-strict-organization-access
                  org-id profile
                  (fn [request]
                    (if (str/ends-with? (str (:uri request)) "/summary")
                      (json-response 200 {:id (str org-id) :name "Organization"
                                          :owner-id (str profile) :teams []})
                      (json-response 200 {:organization-id (str org-id) :is-member false}))))))))

(t/deftest strict-organization-access-rejects-a-valid-nonmember-and-nonowner
  (let [org-id (uuid/random)]
    (t/is (false? (get-strict-organization-access
                   org-id (uuid/random)
                   (fn [request]
                     (if (str/ends-with? (str (:uri request)) "/summary")
                       (json-response 200 {:id (str org-id) :name "Organization"
                                           :owner-id (str (uuid/random)) :teams []})
                       (json-response 200 {:organization-id (str org-id) :is-member false}))))))))

(t/deftest strict-organization-access-accepts-confirmed-absence
  (t/is (false? (get-strict-organization-access
                 (uuid/random) (uuid/random)
                 (constantly (json-response 404 {:error "Organization not found"}))))))

(defn- strict-access-error-type
  [response]
  (let [result (get-strict-organization-access (uuid/random) (uuid/random) (constantly response))]
    (:type (ex-data result))))

(t/deftest strict-organization-access-rejects-proxy-404
  (t/is (= :nitrate-unavailable (strict-access-error-type {:status 404 :body "<html>Not Found</html>"}))))

(t/deftest strict-organization-access-rejects-no-content
  (t/is (= :nitrate-unavailable (strict-access-error-type {:status 204 :body ""}))))

(t/deftest strict-organization-access-rejects-unexpected-success-status
  (t/is (= :nitrate-unavailable (strict-access-error-type (json-response 201 {})))))

(t/deftest strict-organization-access-rejects-malformed-json
  (t/is (= :nitrate-unavailable (strict-access-error-type {:status 200 :body "{"}))))

(t/deftest strict-organization-access-rejects-missing-membership
  (t/is (= :nitrate-unavailable (strict-access-error-type (json-response 200 {})))))

(t/deftest strict-organization-access-rejects-nonboolean-membership
  (let [org-id (uuid/random)
        result (get-strict-organization-access
                org-id (uuid/random)
                (constantly (json-response 200 {:organization-id (str org-id)
                                                :is-member nil})))]
    (t/is (= :nitrate-unavailable (:type (ex-data result))))))

(t/deftest strict-organization-access-rejects-wrong-organization
  (t/is (= :nitrate-unavailable
           (strict-access-error-type (json-response 200 {:organization-id (str (uuid/random))
                                                         :is-member true})))))

(t/deftest strict-organization-access-rejects-client-error
  (t/is (= :nitrate-unavailable (strict-access-error-type (json-response 403 {:error "Forbidden"})))))

(t/deftest strict-organization-access-rejects-server-error
  (t/is (= :nitrate-unavailable (strict-access-error-type (json-response 503 {:error "Unavailable"})))))

(t/deftest strict-organization-access-rejects-mismatched-owner-summary
  (let [org-id (uuid/random)
        result (get-strict-organization-access
                org-id (uuid/random)
                (fn [request]
                  (if (str/ends-with? (str (:uri request)) "/summary")
                    (json-response 200 {:id (str (uuid/random)) :name "Organization"
                                        :owner-id (str (uuid/random)) :teams []})
                    (json-response 200 {:organization-id (str org-id) :is-member false}))))]
    (t/is (= :nitrate-unavailable (:type (ex-data result))))))

(t/deftest strict-organization-access-accepts-absence-after-nonmembership
  (let [org-id (uuid/random)]
    (t/is (false? (get-strict-organization-access
                   org-id (uuid/random)
                   (fn [request]
                     (if (str/ends-with? (str (:uri request)) "/summary")
                       (json-response 404 {:error "Organization not found"})
                       (json-response 200 {:organization-id (str org-id)
                                           :is-member false}))))))))

(t/deftest strict-organization-access-rejects-invalid-owner-summary
  (let [org-id (uuid/random)
        result (get-strict-organization-access
                org-id (uuid/random)
                (fn [request]
                  (if (str/ends-with? (str (:uri request)) "/summary")
                    {:status 204 :body ""}
                    (json-response 200 {:organization-id (str org-id)
                                        :is-member false}))))]
    (t/is (= :nitrate-unavailable (:type (ex-data result))))))

(t/deftest organization-preparation-fails-closed-and-recovers-after-an-invalid-response
  (let [profile (th/create-profile* 813 {:is-active true})
        org-id  (uuid/random)
        valid?  (atom false)
        gate    (sso-gate-of {::sm/params [:map [:organization-id ::sm/uuid]]})
        params  (request-params (:id profile) {:organization-id org-id})]
    (with-nitrate-http
      (fn [request]
        (if (sso-request? request)
          (json-response 200 {:organization-id (str org-id) :active false})
          (if @valid?
            (json-response 200 {:organization-id (str org-id) :is-member true})
            {:status 204 :body ""})))
      (atom 0)
      (fn [cfg]
        (t/is (= :nitrate-unavailable
                 (:type (ex-data (call-or-cause #(gate cfg params))))))
        (reset! valid? true)
        (t/is (= ::handler-called (gate cfg params)))))))

(t/deftest sso-policy-of-an-inactive-config-is-inactive
  (let [policy (get-policy-from (uuid/random)
                                (json-response 200 {:organization-id (str (uuid/random))
                                                    :active          false}))]
    (t/is (false? (:active policy)))))

(t/deftest sso-policy-of-a-team-without-a-config-is-inactive
  (let [policy (get-policy-from (uuid/random)
                                (json-response 404 {:error "Team not found"}))]
    (t/is (false? (:active policy)))))

(t/deftest sso-policy-of-an-organization-without-a-config-is-inactive
  (let [policy (with-nitrate-http
                 (constantly (json-response 404 {:error "Organization not found"}))
                 (atom 0)
                 (fn [cfg]
                   (nitrate/get-sso-policy cfg (uuid/random) nil (uuid/random))))]
    (t/is (false? (:active policy)))))

(t/deftest sso-policy-fails-on-a-404-of-another-origin
  (let [cause (get-policy-from (uuid/random)
                               {:status 404 :body "<html>Not Found</html>"})]
    (t/is (= :nitrate-unavailable (:type (ex-data cause))))))

(t/deftest sso-policy-fails-on-a-404-of-the-organization-endpoint-for-a-team
  (let [cause (get-policy-from (uuid/random)
                               (json-response 404 {:error "Organization not found"}))]
    (t/is (= :nitrate-unavailable (:type (ex-data cause))))))

(t/deftest sso-policy-fails-on-a-403
  (let [cause (get-policy-from (uuid/random)
                               (json-response 403 {:error "Forbidden"}))]
    (t/is (= :nitrate-unavailable (:type (ex-data cause))))))

(t/deftest sso-policy-fails-on-an-invalid-response
  (let [cause (get-policy-from (uuid/random)
                               (json-response 200 {:active true}))]
    (t/is (= :nitrate-unavailable (:type (ex-data cause))))))

(t/deftest sso-policy-fails-on-a-200-that-is-not-json
  (let [cause (get-policy-from (uuid/random)
                               {:status 200 :body "<html>Sign in</html>"})]
    (t/is (= :nitrate-unavailable (:type (ex-data cause))))))

(t/deftest sso-policy-fails-without-active
  (let [cause (get-policy-from (uuid/random)
                               (json-response 200 {:organization-id (str (uuid/random))
                                                   :issuer          "https://idp.example.com"}))]
    (t/is (= :nitrate-unavailable (:type (ex-data cause))))))

(t/deftest sso-policy-fails-with-a-nil-active
  (let [cause (get-policy-from (uuid/random)
                               {:status 200
                                :body   (str "{\"organizationId\":\"" (uuid/random) "\",\"active\":null}")})]
    (t/is (= :nitrate-unavailable (:type (ex-data cause))))))

(t/deftest sso-gate-lets-a-request-through-an-inactive-config
  (let [profile (th/create-profile* 811 {:is-active true})
        gate    (sso-gate-of team-mdata)]
    (with-nitrate-http
      (constantly (json-response 200 {:organization-id (str (uuid/random))
                                      :active          false}))
      (atom 0)
      (fn [cfg]
        (t/is (= ::handler-called
                 (gate cfg (request-params (:id profile) {:team-id (:default-team-id profile)}))))))))

(t/deftest sso-gate-lets-a-request-through-a-confirmed-absence
  (let [profile (th/create-profile* 812 {:is-active true})
        gate    (sso-gate-of team-mdata)]
    (with-nitrate-http
      (constantly (json-response 404 {:error "Team not found"}))
      (atom 0)
      (fn [cfg]
        (t/is (= ::handler-called
                 (gate cfg (request-params (:id profile) {:team-id (:default-team-id profile)}))))))))

(t/deftest sso-gate-caches-nothing-from-an-inconclusive-answer
  (let [profile  (th/create-profile* 813 {:is-active true})
        response (atom (json-response 403 {:error "Forbidden"}))
        gate     (sso-gate-of team-mdata)
        params   (request-params (:id profile) {:team-id (:default-team-id profile)})]
    (with-nitrate-http
      (fn [_request] @response)
      (atom 0)
      (fn [cfg]
        (t/is (= :nitrate-unavailable (:type (ex-data (call-or-cause #(gate cfg params))))))
        (reset! response (json-response 200 (active-sso (str (uuid/random)))))
        (t/is (= :nitrate-sso-required (:code (ex-data (call-or-cause #(gate cfg params))))))))))

;; A request that reaches several teams checks each of them, and a batch
;; that the handler refuses makes no lookup.

(defn- two-teams-threads-fixture
  "Profile `n` with a thread in a file of its default team and another in a
  file of a second team of its own."
  [n]
  (let [profile    (th/create-profile* n {:is-active true})
        other-team (th/create-team* n {:profile-id (:id profile)})
        project    (th/create-project* n {:profile-id (:id profile)
                                          :team-id    (:id other-team)})
        file       (th/create-file* n {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)})
        other-file (th/create-file* (inc n) {:profile-id (:id profile)
                                             :project-id (:id project)})]
    {:profile-id    (:id profile)
     :team-id       (:default-team-id profile)
     :other-team-id (:id other-team)
     :threads       [(create-thread (:id profile) (:id file) (get-in file [:data :pages 0]))
                     (create-thread (:id profile) (:id other-file) (get-in other-file [:data :pages 0]))]}))

(t/deftest mark-all-threads-as-read-looks-up-every-team-it-reaches
  (let [{:keys [profile-id team-id other-team-id threads]} (two-teams-threads-fixture 821)
        lookups                                            (atom #{})]
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (= method :get-organization-sso-by-team)
                                   (swap! lookups conj (:team-id params))
                                   {:active          false
                                    :organization-id (uuid/random)}))]
      (t/is (th/success? (gated-command {::th/type        :mark-all-threads-as-read
                                         ::rpc/profile-id profile-id
                                         :threads         threads})))
      (t/is (= #{team-id other-team-id} @lookups)))))

(t/deftest mark-all-threads-as-read-checks-the-organization-of-each-team
  (let [{:keys [profile-id other-team-id threads]} (two-teams-threads-fixture 823)
        organization-id                            (uuid/random)]
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (= method :get-organization-sso-by-team)
                                   (if (= other-team-id (:team-id params))
                                     (active-sso organization-id)
                                     {:active          false
                                      :organization-id (uuid/random)})))]
      (let [data (ex-data (:error (gated-command {::th/type        :mark-all-threads-as-read
                                                  ::rpc/profile-id profile-id
                                                  :threads         threads})))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= other-team-id (:team-id data)))))))

(t/deftest create-export-binfile-job-looks-up-nothing-when-a-file-is-out-of-reach
  (let [{:keys [profile-id sso-team-id file-id lookups nitrate-call]} (hidden-sso-team-fixture 831)
        stranger                                                    (th/create-profile* 833 {:is-active true})
        hidden-file                                                 (th/create-file* 833 {:profile-id (:id stranger)
                                                                                          :project-id (:default-project-id stranger)})]
    ;; The profile can read the file of the team with SSO, but not the
    ;; other one, so the handler refuses the export.
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :viewer})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type        :create-export-binfile-job
                                ::rpc/profile-id profile-id
                                :params          {:file-ids    #{file-id (:id hidden-file)}
                                                  :export-type :detach-libraries}})]
        (t/is (= :object-not-found (:code (ex-data (:error out)))))
        (t/is (empty? @lookups))
        (t/is (zero? (count-jobs)))))))

(t/deftest create-export-binfile-job-challenges-over-the-export-quota
  (let [{:keys [profile-id sso-team-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 971)]
    ;; The profile can read the file, but has no export jobs left.
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :viewer})
    (with-redefs [nitrate/call nitrate-call
                  cf/get       (th/config-get-mock {:quotes-export-jobs-per-profile 0})]
      (let [out (gated-command {::th/type        :create-export-binfile-job
                                ::rpc/profile-id profile-id
                                :params          {:file-ids    #{file-id}
                                                  :export-type :detach-libraries}})]
        (t/is (sso-required-for-the-hidden-team? fixture out))
        (t/is (zero? (count-jobs)))))))

(t/deftest create-export-binfile-job-enforces-the-quote-after-the-grant
  (let [{:keys [profile-id sso-team-id file-id organization-id nitrate-call]} (hidden-sso-team-fixture 973)]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :viewer})
    (with-redefs [nitrate/call nitrate-call
                  cf/get       (th/config-get-mock {:quotes-export-jobs-per-profile 0})]
      (let [out (gated-command
                 (with-meta {::th/type        :create-export-binfile-job
                             ::rpc/profile-id profile-id
                             :params          {:file-ids    #{file-id}
                                               :export-type :detach-libraries}}
                   (granted-session-request profile-id organization-id)))]
        (t/is (= :max-quote-reached (th/ex-code (:error out))))
        (t/is (zero? (count-jobs)))))))

(t/deftest move-files-challenges-before-rejecting-files-of-two-teams
  (let [{:keys [profile-id project-id sso-team-id file-id nitrate-call] :as fixture} (hidden-sso-team-fixture 841)
        own-file                                                                       (th/create-file* 843 {:profile-id profile-id
                                                                                                             :project-id project-id})
        destination                                                                    (th/create-project* 843 {:profile-id profile-id
                                                                                                                :team-id (team-of-project project-id)})]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :editor})
    (with-redefs [nitrate/call nitrate-call]
      (let [out (gated-command {::th/type        :move-files
                                ::rpc/profile-id profile-id
                                :ids             #{file-id (:id own-file)}
                                :project-id      (:id destination)})]
        (t/is (sso-required-for-the-hidden-team? fixture out))
        (t/is (= (:sso-project-id fixture) (project-of-file file-id)))))))

;; A batch is refused by the checks of its handler before any lookup, so
;; no reference out of reach at the gate leaves the others unchecked.

(t/deftest create-export-binfile-job-refuses-a-file-out-of-reach-that-comes-back-after-the-gate
  (let [{:keys [profile-id project-id sso-team-id file-id lookups nitrate-call]} (hidden-sso-team-fixture 901)
        own-file                                                               (th/create-file* 903 {:profile-id profile-id
                                                                                                     :project-id project-id})
        data                                                                   {::th/type        :create-export-binfile-job
                                                                                ::rpc/profile-id profile-id
                                                                                :params          {:file-ids    #{file-id (:id own-file)}
                                                                                                  :export-type :detach-libraries}}
        [mdata _]                                                              (get-in th/*system* [:app.rpc/methods :create-export-binfile-job])
        ;; The file of the profile is restored once the gate is done, and
        ;; the method runs after it.
        gate                                                                   (binding [cf/flags (conj cf/flags :admin-console)]
                                                                                 (wrap-sso-pipeline
                                                                                  (fn [_cfg _params]
                                                                                    (th/db-update! :file {:deleted-at nil} {:id (:id own-file)})
                                                                                    (th/command! data))
                                                                                  mdata))]
    ;; A viewer of the team with SSO, whose own file is deleted.
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :viewer})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id own-file)})
    (with-redefs [nitrate/call nitrate-call]
      (let [cause (sso-gate-call gate profile-id (select-keys data [:params]))]
        (t/is (= :object-not-found (:code (ex-data cause))))
        (t/is (empty? @lookups))
        (t/is (zero? (count-jobs)))))))

(t/deftest sso-gate-move-files-challenges-files-of-two-teams
  (let [{:keys [profile-id project-id sso-team-id file-id organization-id nitrate-call]} (hidden-sso-team-fixture 905)
        own-file                                                                          (th/create-file* 907 {:profile-id profile-id
                                                                                                                :project-id project-id})
        destination                                                                       (th/create-project* 907 {:profile-id profile-id
                                                                                                                   :team-id (team-of-project project-id)})]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :editor})
    (with-redefs [nitrate/call nitrate-call
                  audit/submit (constantly nil)]
      (let [data (ex-data (sso-gate-call (method-sso-gate :move-files) profile-id
                                         {:ids        #{file-id (:id own-file)}
                                          :project-id (:id destination)}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))))))

(t/deftest sso-gate-move-files-challenges-a-file-already-in-the-destination
  (let [{:keys [profile-id sso-team-id sso-project-id file-id organization-id nitrate-call]} (hidden-sso-team-fixture 909)]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :editor})
    (with-redefs [nitrate/call nitrate-call
                  audit/submit (constantly nil)]
      (let [data (ex-data (sso-gate-call (method-sso-gate :move-files) profile-id
                                         {:ids        #{file-id}
                                          :project-id sso-project-id}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= sso-team-id (:team-id data)))))))

(t/deftest sso-gate-delete-file-object-thumbnails-refuses-a-file-out-of-reach-before-any-lookup
  (let [{:keys [profile-id sso-team-id file-id] :as fixture} (hidden-sso-team-fixture 911)
        stranger                                             (th/create-profile* 913 {:is-active true})
        hidden-file                                          (th/create-file* 913 {:profile-id (:id stranger)
                                                                                   :project-id (:default-project-id stranger)})]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :editor})
    (t/is (refused-with-the-handler-error? fixture :delete-file-object-thumbnails
                                           {:object-ids [(object-id file-id)
                                                         (object-id (:id hidden-file))]}
                                           :object-not-found))))

(t/deftest sso-gate-mark-all-threads-as-read-refuses-a-thread-out-of-reach-before-any-lookup
  (let [{:keys [profile-id owner-id sso-team-id sso-project-id] :as fixture} (hidden-sso-team-fixture 915)
        sso-file                                                           (th/create-file* 916 {:profile-id owner-id
                                                                                                 :project-id sso-project-id})
        stranger                                                           (th/create-profile* 917 {:is-active true})
        hidden-file                                                        (th/create-file* 917 {:profile-id (:id stranger)
                                                                                                 :project-id (:default-project-id stranger)})]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :editor})
    (t/is (refused-with-the-handler-error? fixture :mark-all-threads-as-read
                                           {:threads [(create-thread owner-id (:id sso-file)
                                                                     (get-in sso-file [:data :pages 0]))
                                                      (create-thread (:id stranger) (:id hidden-file)
                                                                     (get-in hidden-file [:data :pages 0]))]}
                                           :object-not-found))))

(t/deftest sso-gate-download-font-family-refuses-a-family-of-several-teams-before-any-lookup
  (let [{:keys [profile-id team-id sso-team-id] :as fixture} (hidden-sso-team-fixture 919)
        font-id                                              (uuid/random)]
    (th/create-team-role* {:team-id    sso-team-id
                           :profile-id profile-id
                           :role       :viewer})
    (create-font-variant* sso-team-id font-id)
    (create-font-variant* team-id font-id)
    (t/is (refused-with-the-handler-error? fixture :download-font-family {:font-id font-id}
                                           :font-family-in-several-teams))))

;; A request whose references come in reach of the profile after the gate
;; is refused by the gate, and one whose team the handler would choose acts
;; on the team the gate checked.

(defn- gate-before
  "Builds the SSO gate of the RPC method `type` around a handler that
  runs `change` and then the method with the params the gate passes on,
  as when the change happens between the gate and the handler."
  [type change]
  (let [[mdata _] (get-in th/*system* [:app.rpc/methods type])]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (wrap-sso-pipeline
       (fn [_cfg params]
         (change)
         (th/command! (-> params (with-meta nil) (assoc ::th/type type))))
       mdata))))

(t/deftest move-project-refuses-a-destination-that-comes-in-reach-after-the-gate
  (let [{:keys [profile-id team-id sso-team-id lookups nitrate-call]} (hidden-sso-team-fixture 965)
        project                                                     (th/create-project* 967 {:profile-id profile-id
                                                                                             :team-id    team-id})
        ;; The profile becomes an editor of the destination once the gate
        ;; is done.
        gate                                                        (gate-before :move-project
                                                                                 #(th/create-team-role* {:team-id    sso-team-id
                                                                                                         :profile-id profile-id
                                                                                                         :role       :editor}))]
    (with-redefs [nitrate/call nitrate-call]
      (let [cause (sso-gate-call gate profile-id {:project-id (:id project)
                                                  :team-id    sso-team-id})]
        (t/is (= :object-not-found (:code (ex-data cause))))
        (t/is (not-any? #{sso-team-id} @lookups))
        (t/is (= team-id (team-of-project (:id project))))))))

(t/deftest download-font-family-without-team-id-zips-the-team-the-gate-checked
  (let [{:keys [profile-id team-id sso-team-id lookups nitrate-call]} (hidden-sso-team-fixture 969)
        font-id                                                     (uuid/random)
        ;; Once the gate is done, the profile leaves the only team of the
        ;; family it could read, and joins the other one.
        gate                                                        (gate-before :download-font-family
                                                                                 (fn []
                                                                                   (th/db-delete! :team-profile-rel {:team-id    team-id
                                                                                                                     :profile-id profile-id})
                                                                                   (th/create-team-role* {:team-id    sso-team-id
                                                                                                          :profile-id profile-id
                                                                                                          :role       :viewer})))]
    (create-stored-font-variant* team-id font-id 400)
    (create-stored-font-variant* sso-team-id font-id 700)
    (with-redefs [nitrate/call nitrate-call]
      (let [out (sso-gate-call gate profile-id {:font-id font-id})]
        (t/is (= :object-not-found (th/ex-code (:error out))))
        (t/is (not-any? #{sso-team-id} @lookups))))))

;; The cached policies of a team, an organization, or a profile are
;; dropped and read again when they change, and only those.

(t/deftest sso-gate-checks-a-team-again-when-its-organization-first-configures-sso
  (let [profile         (th/create-profile* 921 {:is-active true})
        team-id         (:default-team-id profile)
        organization-id (uuid/random)
        team-sso        (atom nil)
        gate            (method-sso-gate :get-projects)]
    ;; Nitrate reports the team in no organization with SSO until the
    ;; organization configures it.
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (and (= method :get-organization-sso-by-team)
                                            (= team-id (:team-id params)))
                                   @team-sso))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (sso-gate-call gate (:id profile) {:team-id team-id})))
      (reset! team-sso (active-sso organization-id))
      (sso/invalidate-organization-sso-cache-by-organization! organization-id)
      (let [data (ex-data (sso-gate-call gate (:id profile) {:team-id team-id}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))))))

(t/deftest sso-gate-is-not-failed-by-invalidations-of-other-teams
  (let [profile (th/create-profile* 923 {:is-active true})
        team-id (:default-team-id profile)
        gate    (method-sso-gate :get-projects)]
    ;; Every read of the team overlaps the invalidation of another team.
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (and (= method :get-organization-sso-by-team)
                                            (= team-id (:team-id params)))
                                   (sso/invalidate-organization-sso-cache-by-team (uuid/random))
                                   nil))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (sso-gate-call gate (:id profile) {:team-id team-id}))))))

(t/deftest sso-gate-serves-uncached-a-policy-read-during-changes-of-other-organizations
  (let [profile (th/create-profile* 957 {:is-active true})
        team-id (:default-team-id profile)
        reads   (atom 0)
        clock   (atom 0)
        gate    (method-sso-gate :get-projects)]
    ;; The team is in no organization with SSO, and every read of its
    ;; policy overlaps a change of another organization, and takes a second.
    (with-redefs [nitrate/call      (fn [_cfg method params]
                                      (when (and (= method :get-organization-sso-by-team)
                                                 (= team-id (:team-id params)))
                                        (swap! reads inc)
                                        (swap! clock + (seconds->nanos 1))
                                        (sso/invalidate-organization-sso-cache-by-organization! (uuid/random))
                                        nil))
                  nitrate/now-nanos (fn [] @clock)
                  audit/submit      (constantly nil)]
      (t/is (= ::handler-called (sso-gate-call gate (:id profile) {:team-id team-id})))
      (t/is (= 1 @reads))
      ;; The next request reads the policy again: the first read was not
      ;; cached.
      (t/is (= ::handler-called (sso-gate-call gate (:id profile) {:team-id team-id})))
      (t/is (= 2 @reads)))))

(t/deftest sso-gate-applies-a-first-sso-configuration-made-during-a-read-on-the-next-request
  (let [profile         (th/create-profile* 959 {:is-active true})
        team-id         (:default-team-id profile)
        organization-id (uuid/random)
        team-sso        (atom nil)
        gate            (method-sso-gate :get-projects)]
    ;; The organization of the team configures SSO for the first time while
    ;; the first read, which reports the team in no organization with SSO,
    ;; is in flight.
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (and (= method :get-organization-sso-by-team)
                                            (= team-id (:team-id params)))
                                   (let [current @team-sso]
                                     (when (nil? current)
                                       (reset! team-sso (active-sso organization-id))
                                       (sso/invalidate-organization-sso-cache-by-organization! organization-id))
                                     current)))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (sso-gate-call gate (:id profile) {:team-id team-id})))
      (let [data (ex-data (sso-gate-call gate (:id profile) {:team-id team-id}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))))))

(t/deftest sso-gate-reads-a-policy-again-after-a-change-of-its-organization
  (let [profile         (th/create-profile* 977 {:is-active true})
        team-id         (:default-team-id profile)
        organization-id (uuid/random)
        reads           (atom 0)
        gate            (method-sso-gate :get-projects)]
    ;; The organization of the team, whose SSO is inactive, changes while
    ;; the first read is in flight.
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (and (= method :get-organization-sso-by-team)
                                            (= team-id (:team-id params)))
                                   (when (= 1 (swap! reads inc))
                                     (sso/invalidate-organization-sso-cache-by-organization! organization-id))
                                   {:active          false
                                    :organization-id organization-id}))
                  audit/submit (constantly nil)]
      (t/is (= ::handler-called (sso-gate-call gate (:id profile) {:team-id team-id})))
      (t/is (= 2 @reads))
      ;; The next request is served from the cache: the second read was
      ;; cached.
      (t/is (= ::handler-called (sso-gate-call gate (:id profile) {:team-id team-id})))
      (t/is (= 2 @reads)))))

(t/deftest sso-gate-reads-a-policy-again-after-an-invalidation-of-its-team
  (let [profile         (th/create-profile* 927 {:is-active true})
        team-id         (:default-team-id profile)
        organization-id (uuid/random)
        team-sso        (atom nil)
        lookups         (atom 0)
        gate            (method-sso-gate :get-projects)]
    ;; The team joins an organization with active SSO while the first
    ;; read is in flight.
    (with-redefs [nitrate/call (fn [_cfg method params]
                                 (when (and (= method :get-organization-sso-by-team)
                                            (= team-id (:team-id params)))
                                   (swap! lookups inc)
                                   (let [current @team-sso]
                                     (when (nil? current)
                                       (reset! team-sso (active-sso organization-id))
                                       (sso/invalidate-organization-sso-cache-by-team team-id))
                                     current)))
                  audit/submit (constantly nil)]
      (let [data (ex-data (sso-gate-call gate (:id profile) {:team-id team-id}))]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (= organization-id (:organization-id data)))
        (t/is (= 2 @lookups))))))

(t/deftest sso-gate-never-shows-another-request-a-policy-read-before-an-invalidation
  (let [profile         (th/create-profile* 925 {:is-active true})
        team-id         (:default-team-id profile)
        organization-id (uuid/random)
        team-sso        (atom nil)
        other           (atom nil)
        gate            (method-sso-gate :get-projects)
        ;; The cache is wrapped to start the other request at the exact
        ;; moment a read stores a policy, an interleaving no public call
        ;; can force.
        inner           @#'sso/organization-sso-policy-cache]
    (with-redefs [nitrate/call                      (fn [_cfg method params]
                                                      (when (and (= method :get-organization-sso-by-team)
                                                                 (= team-id (:team-id params)))
                                                        (let [current @team-sso]
                                                          ;; The team joins an organization with active SSO
                                                          ;; while the first read is in flight.
                                                          (when (nil? current)
                                                            (reset! team-sso (active-sso organization-id))
                                                            (sso/invalidate-organization-sso-cache-by-team team-id))
                                                          current)))
                  sso/organization-sso-policy-cache (reify cache/ICache
                                                      (get [_ k]
                                                        (cache/get inner k))
                                                      (get [_ k f]
                                                        (let [entry (cache/get inner k f)]
                                                          ;; Another request of the profile arrives as soon
                                                          ;; as a read stores a policy.
                                                          (when (nil? @other)
                                                            (reset! other ::started)
                                                            (reset! other (sso-gate-call gate (:id profile) {:team-id team-id})))
                                                          entry))
                                                      (invalidate [_]
                                                        (cache/invalidate inner))
                                                      (invalidate [_ k]
                                                        (cache/invalidate inner k))
                                                      (invalidate-if [_ pred]
                                                        (cache/invalidate-if inner pred)))
                  audit/submit                      (constantly nil)]
      (sso-gate-call gate (:id profile) {:team-id team-id})
      (t/is (= :nitrate-sso-required (:code (ex-data @other)))))))

;; The wait of the gate for the organization owner of a team, which another
;; caller may be loading, ends with the time budget of the gate. That wait
;; is a timed get on a task, which no fake clock ends, so the test leaves
;; it the shortest budget, one real millisecond.

(t/deftest organization-owner-lookup-with-a-budget-does-not-wait-past-it
  (let [team-id  (uuid/random)
        owner-id (uuid/random)
        started  (promise)
        release  (promise)
        cfg      (assoc th/*system* :app.nitrate/client {})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-fresh-owner-cache
        (fn []
          (with-redefs [nitrate/call      (fn [_cfg method _params]
                                            (when (= method :get-team-organization)
                                              (deliver started true)
                                              (deref release 10000 nil)
                                              {:organization {:owner-id owner-id}}))
                        nitrate/now-nanos (constantly 0)]
            ;; A lookup without a budget, as a handler makes, loads the team.
            (let [unbounded (future (nitrate/organization-owner-of-team? cfg owner-id team-id))]
              (t/is (true? (deref started 10000 false)))
              ;; 1 millisecond of budget left
              (let [bounded (future
                              (call-or-cause
                               #(nitrate/organization-owner-of-team? (assoc cfg ::nitrate/deadline 1000000)
                                                                     owner-id team-id)))]
                (t/is (= :nitrate-unavailable (:type (ex-data (deref bounded 5000 ::timeout))))))
              (deliver release true)
              (t/is (true? (deref unbounded 10000 ::timeout))))))))))

(t/deftest nitrate-call-is-interrupted-with-the-caller-that-waits-for-it
  (let [started     (promise)
        interrupted (promise)
        ;; The caller waits for a call that only an interrupt ends, as the
        ;; owner lookup of the gate waits for its HTTP attempt.
        caller      (future
                      (#'nitrate/run-within (fn []
                                              (deliver started true)
                                              (try
                                                (deref (promise) 60000 nil)
                                                (catch InterruptedException _
                                                  (deliver interrupted true))))
                                            60000))]
    (t/is (true? (deref started 10000 false)))
    ;; The time of an outer wait runs out, which interrupts the caller.
    (future-cancel caller)
    (t/is (true? (deref interrupted 10000 false)))))

(t/deftest nitrate-call-is-interrupted-when-its-budget-expires
  (let [started     (promise)
        interrupted (promise)
        release     (promise)
        caller      (future
                      (call-or-cause
                       #(#'nitrate/run-within
                         (fn []
                           (deliver started true)
                           (try
                             (deref release 10000 nil)
                             (catch InterruptedException _
                               (deliver interrupted true))))
                         2000)))]
    (try
      (t/is (true? (deref started 10000 false)))
      (t/is (= :nitrate-unavailable
               (:type (ex-data (deref caller 10000 ::timeout)))))
      (t/is (true? (deref interrupted 10000 false)))
      (finally
        (deliver release true)
        (future-cancel caller)))))
