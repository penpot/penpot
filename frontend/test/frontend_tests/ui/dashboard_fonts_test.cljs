;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-fonts-test
  "Uploading custom fonts from the dashboard. A family name the backend
  would reject is never sent, and its notice tells which characters are
  allowed. A family is downloaded from the team of the dashboard."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.fonts :as df]
   [app.main.errors :as errors]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.dashboard.fonts :as fonts]
   [app.util.http :as http]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private upload-error-message
  @#'fonts/upload-error-message)

(def ^:private handle-font-upload
  @#'fonts/handle-font-upload)

(def ^:private upload-fonts
  @#'fonts/upload-fonts)

(def ^:private download-font
  @#'fonts/download-font)

(def ^:private download-font-with-error-handling
  @#'fonts/download-font-with-error-handling)

(defn- font-item
  [font-family]
  {:id          (uuid/next)
   :font-family font-family
   :names       ["font.ttf"]})

(t/deftest upload-error-message-tells-the-allowed-characters
  (t/is (= (tr "errors.font-family-invalid-chars")
           (upload-error-message (font-item "Bad \"Name\"")))))

(t/deftest upload-error-message-is-generic-for-a-valid-name
  (t/is (= (tr "errors.bad-font" "font.ttf")
           (upload-error-message (font-item "Suisse Int'l")))))

(t/deftest ^:async handle-font-upload-sends-no-invalid-family
  (let [uploads (atom 0)
        error   (atom nil)]
    (await (mock/with-mocks*
             {df/upload-font-variant (mock/stub (fn [_] (swap! uploads inc) (rx/empty)))}
             (await (async/observe (handle-font-upload (font-item "Bad \\ Name"))
                                   :on-error #(reset! error %)))))
    (t/is (some? @error))
    (t/is (= 0 @uploads))))

(t/deftest ^:async upload-fonts-reports-a-failed-font-without-a-font
  (let [item    (font-item "Bad \"Name\"")
        emitted (atom [])
        results (atom [])]
    (await (mock/with-mocks*
             {st/emit! (mock/stub (fn [& evts] (swap! emitted into evts) nil))}
             (await (async/observe (upload-fonts [item])
                                   :on-next #(swap! results conj %)))))
    (t/is (= [[(:id item) nil]] @results))
    (t/is (= [:app.main.data.notifications/show] (map ptk/type @emitted)))))

(defn- font-variant
  [font-id font-weight]
  {:id          (uuid/next)
   :font-id     font-id
   :font-family "Sample"
   :font-weight font-weight
   :font-style  "normal"})

(defn- ^:async download-requests
  "Downloads `variants` of `font-id` from `team-id`, and returns the
  commands it sends with their params."
  [team-id font-id variants]
  (let [requests (atom [])]
    (await (mock/with-mocks*
             {rp/cmd!      (mock/stub (fn [cmd params]
                                        (swap! requests conj [cmd params])
                                        (rx/of {:name "Sample.zip" :uri "http://localhost/sample"})))
              http/send!   (mock/stub (fn [_] (rx/of {:body "blob"})))}
             (await (async/observe (download-font team-id font-id variants)))))
    @requests))

(t/deftest ^:async download-font-sends-the-team-of-a-family
  (let [team-id  (uuid/next)
        font-id  (uuid/next)
        requests (await (download-requests team-id font-id [(font-variant font-id 400)
                                                            (font-variant font-id 700)]))]
    (t/is (= [[:download-font-family {:font-id font-id :team-id team-id}]] requests))))

(t/deftest ^:async download-font-sends-the-id-of-a-single-variant
  (let [font-id  (uuid/next)
        variant  (font-variant font-id 400)
        requests (await (download-requests (uuid/next) font-id [variant]))]
    (t/is (= [[:download-font {:id (:id variant)}]] requests))))

(t/deftest ^:async font-download-sends-the-original-sso-error-to-global-handler
  (let [body    {:type :authentication :code :nitrate-sso-required
                 :team-id (uuid/next) :organization-id (uuid/next)}
        handled (atom [])
        emitted (atom [])
        font-id (uuid/next)]
    (await (mock/with-mocks*
             {rp/cmd!        (mock/stub (fn [_ _] (rp/handle-response {:status 403 :body body})))
              errors/on-error (mock/stub #(swap! handled conj %))
              st/emit!        (mock/stub (fn [& evts] (swap! emitted into evts)))}
             (await (async/observe (download-font-with-error-handling (uuid/next) font-id [(font-variant font-id 400)])))))
    (t/is (= 1 (count @handled)))
    (t/is (= body (select-keys (ex-data (first @handled)) (keys body))))
    (t/is (empty? @emitted))))

(t/deftest ^:async font-download-keeps-the-generic-error-notice
  (let [handled (atom [])
        emitted (atom [])
        font-id (uuid/next)]
    (await (mock/with-mocks*
             {rp/cmd!        (mock/stub (fn [_ _] (rp/handle-response {:status 400 :body {:type :validation}})))
              errors/on-error (mock/stub #(swap! handled conj %))
              st/emit!        (mock/stub (fn [& evts] (swap! emitted into evts)))}
             (await (async/observe (download-font-with-error-handling (uuid/next) font-id [(font-variant font-id 400)])))))
    (t/is (empty? @handled))
    (t/is (= [:app.main.data.notifications/show] (map ptk/type @emitted)))))

(t/deftest ^:async font-download-emits-the-file-on-success
  (let [font-id (uuid/next)
        results (atom [])]
    (await (mock/with-mocks*
             {rp/cmd!    (mock/stub (fn [_ _] (rx/of {:name "Sample.zip" :uri "http://localhost/sample"})))
              http/send! (mock/stub (fn [_] (rx/of {:body "blob"})))}
             (await (async/observe (download-font-with-error-handling (uuid/next) font-id [(font-variant font-id 400)])
                                   :on-next #(swap! results conj %)))))
    (t/is (= [["Sample.zip" "blob"]] @results))))
