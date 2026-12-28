;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.routes-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.team :as dtm]
   [app.main.errors :as errors]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.routes :as routes]
   [app.util.storage :as storage]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- workspace-match
  [team-id]
  {:data {:name :workspace}
   :params {:path {}}
   :query-params {:team-id (str team-id)}})

(t/deftest sso-check-is-cached-for-five-minutes
  (t/async done
    (let [team-id   (uuid/next)
          match     (workspace-match team-id)
          now       (atom (ct/inst "2026-08-11T10:00:00Z"))
          rpc-calls (atom 0)
          events    (atom [])]
      (mock/with-mocks
        {cf/flags (conj cf/flags :admin-console)
         ct/now   (mock/stub (fn [] @now))
         rp/cmd!  (mock/stub
                   (fn [command params]
                     (t/is (= :check-nitrate-sso command))
                     (t/is (= team-id (:team-id params)))
                     (t/is (= "screen=workspace&team-id=1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d"
                              (:query-string params)))
                     (swap! rpc-calls inc)
                     (rx/of {:authorized true})))
         st/emit! (mock/stub
                   (fn [& emitted]
                     (swap! events into emitted)))}
        (fn [done']
          (#'routes/check-sso-and-navigate match true "screen=workspace&team-id=1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d")
          (reset! now (ct/plus @now #js {:minutes 4 :seconds 59}))
          (#'routes/check-sso-and-navigate match true "screen=workspace&team-id=1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d")
          (t/is (= 1 @rpc-calls))
          (t/is (= 2 (count @events)))
          (done'))
        done))))

(t/deftest sso-check-is-refreshed-after-five-minutes
  (t/async done
    (let [team-id   (uuid/next)
          match     (workspace-match team-id)
          now       (atom (ct/inst "2026-08-11T10:00:00Z"))
          rpc-calls (atom 0)]
      (mock/with-mocks
        {cf/flags (conj cf/flags :admin-console)
         ct/now   (mock/stub (fn [] @now))
         rp/cmd!  (mock/stub
                   (fn [_ _]
                     (swap! rpc-calls inc)
                     (rx/of {:authorized true})))
         st/emit! mock/noop}
        (fn [done']
          (#'routes/check-sso-and-navigate match true "screen=workspace&team-id=1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d")
          (reset! now (ct/plus @now #js {:minutes 5}))
          (#'routes/check-sso-and-navigate match true "screen=workspace&team-id=1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d")
          (t/is (= 2 @rpc-calls))
          (done'))
        done))))

(t/deftest sso-redirect-result-is-not-cached
  (t/async done
    (let [team-id   (uuid/next)
          match     (workspace-match team-id)
          rpc-calls (atom 0)
          events    (atom [])]
      (mock/with-mocks
        {cf/flags (conj cf/flags :admin-console)
         rp/cmd!  (mock/stub
                   (fn [_ _]
                     (swap! rpc-calls inc)
                     (rx/of {:authorized false
                             :redirect-uri "https://idp.example.com/authorize"})))
         st/emit! (mock/stub
                   (fn [& emitted]
                     (swap! events into emitted)))}
        (fn [done']
          (#'routes/check-sso-and-navigate match true "screen=workspace&team-id=1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d")
          (#'routes/check-sso-and-navigate match true "screen=workspace&team-id=1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d")
          (t/is (= 2 @rpc-calls))
          (t/is (= 2 (count @events)))
          (done'))
        done))))

(defn- check-sso-with-error
  "Navigate to the workspace of a team when the SSO check fails with an error
  of `error-type`, six minutes after a successful check when `authorized?`.
  Calls `on-result` with the navigations and the errors reported since the
  failure, and the number of checks made."
  [{:keys [error-type authorized?]} on-result done]
  (let [match     (workspace-match (uuid/next))
        cause     (ex-info "sso check failed" {:type error-type})
        now       (atom (ct/inst "2026-08-11T10:00:00Z"))
        response  (atom (rx/of {:authorized true}))
        rpc-calls (atom 0)
        events    (atom [])
        errors    (atom [])]
    (mock/with-mocks
      {cf/flags        (conj cf/flags :admin-console)
       ct/now          (mock/stub (fn [] @now))
       rp/cmd!         (mock/stub (fn [_ _]
                                    (swap! rpc-calls inc)
                                    @response))
       errors/on-error (mock/stub (fn [error] (swap! errors conj error)))
       st/emit!        (mock/stub (fn [& emitted] (swap! events into emitted)))}
      (fn [done']
        (when authorized?
          (#'routes/check-sso-and-navigate match true "screen=workspace")
          (reset! now (ct/plus @now #js {:minutes 6}))
          (reset! events []))
        (reset! response (rx/throw cause))
        (#'routes/check-sso-and-navigate match true "screen=workspace")
        (on-result {:navigations (filterv (ptk/type? ::rt/navigated) @events)
                    :errors @errors
                    :cause cause
                    :rpc-calls @rpc-calls})
        (done'))
      done)))

(t/deftest sso-retryable-error-navigates-to-a-team-authorized-before
  (t/async done
    (check-sso-with-error
     {:error-type :network :authorized? true}
     (fn [{:keys [navigations errors rpc-calls]}]
       (t/is (= 2 rpc-calls) "the cached check expired")
       (t/is (= 1 (count navigations)))
       (t/is (empty? errors)))
     done)))

(t/deftest sso-retryable-error-is-reported-for-a-team-not-authorized-before
  (t/async done
    (check-sso-with-error
     {:error-type :network :authorized? false}
     (fn [{:keys [navigations errors cause]}]
       (t/is (empty? navigations))
       (t/is (= [cause] errors)))
     done)))

(t/deftest sso-non-retryable-error-is-reported-for-a-team-authorized-before
  (t/async done
    (check-sso-with-error
     {:error-type :authorization :authorized? true}
     (fn [{:keys [navigations errors cause]}]
       (t/is (empty? navigations))
       (t/is (= [cause] errors)))
     done)))

;; Template links (`#?template=<url>`) predate query-string routing: the
;; params live in a bare `#?…` fragment and there is no `screen` (#12127).

(def ^:private template-url
  "https://penpot.github.io/penpot-files/tutorial-for-beginners%20v.2.0.penpot")

(def ^:private template-param
  "The query param as the router decodes it."
  "https://penpot.github.io/penpot-files/tutorial-for-beginners v.2.0.penpot")

(t/deftest legacy-query-hash-becomes-a-query-token
  (t/is (= (str "?template=" template-url)
           (#'routes/legacy-query-token (str "#?template=" template-url))))
  (t/is (nil? (#'routes/legacy-query-token "#/workspace?team-id=1")))
  (t/is (nil? (#'routes/legacy-query-token ""))))

(t/deftest query-without-screen-goes-to-dashboard-with-its-params
  (t/async done
    (let [team-id (uuid/next)
          events  (atom [])]
      (mock/with-mocks
        {rp/cmd!               (mock/stub
                                (fn [command _]
                                  (case command
                                    :get-profile (rx/of {:id (uuid/next) :default-team-id team-id})
                                    :get-teams   (rx/of [{:id team-id}]))))
         dtm/get-last-team-id  (mock/stub (fn [] nil))
         st/emit!              (mock/stub (fn [& emitted] (swap! events into emitted)))}
        (fn [done']
          (#'routes/on-query-navigate #{:dashboard-recent} (str "?template=" template-url) false)
          (let [{:keys [id params]} (some-> (first @events) deref)]
            (t/is (= :dashboard-recent id))
            (t/is (= template-param (:template params)))
            (t/is (= team-id (:team-id params))))
          (done'))
        done))))

(t/deftest query-without-screen-keeps-template-for-after-login
  (t/async done
    (let [events (atom [])]
      (mock/with-mocks
        {rp/cmd!  (mock/stub
                   (fn [command _]
                     (case command
                       :get-profile (rx/of {:id uuid/zero})
                       ;; The backend requires a session for get-teams.
                       :get-teams   (rx/throw (ex-info "authentication required"
                                                       {:type :authentication})))))
         st/emit! (mock/stub (fn [& emitted] (swap! events into emitted)))}
        (fn [done']
          (#'routes/on-query-navigate #{:auth-login} (str "?template=" template-url) false)
          (t/is (= template-param (:template @storage/session)))
          (t/is (= :auth-login (:id (some-> (first @events) deref))))
          (binding [storage/*sync* true]
            (swap! storage/session dissoc :template))
          (done'))
        done))))

;; --- Legacy hash table -----------------------------------------------------
;; The router built from `legacy-routes` is a `defonce`, so its entries are
;; fixed when the namespace loads. These tests only reach the unconditional
;; ones; a flag cannot add or remove routes here.

(t/deftest legacy-match-resolves-a-top-level-path
  (let [match (#'routes/legacy-match "/auth/login")]
    (t/is (= :auth-login (:name match)))
    (t/is (= {} (:params match)))))

(t/deftest legacy-match-resolves-a-nested-path
  (let [match (#'routes/legacy-match "/dashboard/files")]
    (t/is (= :dashboard-files (:name match)))
    (t/is (= {} (:params match)))))

(t/deftest legacy-match-keeps-the-query-string-params
  (let [team-id (str (uuid/next))
        match   (#'routes/legacy-match (str "/workspace?team-id=" team-id))]
    (t/is (= :workspace (:name match)))
    (t/is (= team-id (:team-id (:params match))))))

(t/deftest legacy-match-returns-nil-for-an-unknown-path
  (t/is (nil? (#'routes/legacy-match "/nope"))))

(t/deftest legacy-match-keeps-the-path-params
  ;; /render-sprite is the only legacy route with a path param.
  (let [file-id (str (uuid/next))
        match   (#'routes/legacy-match (str "/render-sprite/" file-id))]
    (t/is (= :render-sprite (:name match)))
    (t/is (= file-id (:file-id (:params match))))))
