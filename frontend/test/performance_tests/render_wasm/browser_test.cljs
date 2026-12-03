;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns performance-tests.render-wasm.browser-test
  (:require
   ["fs" :as fs]
   ["node:timers/promises" :as timers]
   ["os" :as os]
   ["path" :as path]
   ["playwright" :as playwright]
   [app.common.transit :as transit]
   [benches.render-wasm.errors :as errors]
   [benches.render-wasm.identity :as identity]
   [benches.render-wasm.node.process :as process]
   [benches.render-wasm.node.runner.browser :as browser]
   [benches.render-wasm.node.runner.server :as server]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]))

(def ^:private temporary-root (atom nil))
(def ^:private build-id "compiled-test-build")
(def ^:private viewport {:width 320 :height 240 :dpr 2})

(t/use-fixtures :each
  {:before #(reset! temporary-root (fs/mkdtempSync (path/join (os/tmpdir) "penpot-browser-test-")))
   :after #(fs/rmSync @temporary-root #js {:recursive true :force true})})

(defn- ^:async open-host
  [facts ready]
  (let [identity-text (.stringify js/JSON (transit/encode-str facts))]
    (fs/writeFileSync (path/join @temporary-root "index.html")
                      (str "<!doctype html><title>Benchmark fixture</title><script>"
                           "window.__benchBridge={buildIdentity:()=>" identity-text "};"
                           "window.__benchReady=" ready ";</script>")))
  (await (server/open {:id build-id :dir @temporary-root})))

(defn- ^:async rejected
  [promise]
  (try
    (await promise)
    (t/is false "expected browser work to reject")
    nil
    (catch :default cause cause)))

(t/deftest ^:async page-and-context-close-failures-both-survive
  (let [page-error    (js/Error. "page disposal failed")
        context-error (js/Error. "context disposal failed")
        owner         {:page #js {:isClosed (constantly false)
                                  :close #(js/Promise.reject page-error)}
                       :context #js {:close #(js/Promise.reject context-error)}}
        cause         (await (rejected (browser/close-page owner)))]
    (t/is (= [page-error context-error] (mapv :error (errors/get-errors cause))))))

(t/deftest ^:async headless-browsers-open-a-page-with-the-requested-viewport
  (doseq [engine [:chromium :firefox]]
    (let [host (await (open-host {:build-id build-id :browser-engine engine} true))
          owner (atom nil)]
      (try
        (reset! owner (await (browser/launch {:engine engine})))
        (let [{:keys [page] :as opened} (await (browser/new-page @owner host {:viewport viewport}))
              facts (js->clj (await (.evaluate ^js page
                                               "({width:innerWidth,height:innerHeight,dpr:devicePixelRatio,firefox:navigator.userAgent.includes('Firefox/')})"))
                             :keywordize-keys true)]
          (t/is (= (assoc viewport :firefox (= :firefox engine)) facts))
          (await (browser/close-page opened)))
        (finally
          (try
            (when @owner (await (browser/close @owner)))
            (finally
              (await (server/close host)))))))))

(t/deftest ^:async the-browser-bundle-must-match-the-selected-build-and-engine
  (doseq [[engine facts type]
          [[:chromium {:build-id "wrong-compiled-build"} ::identity/mismatch]
           [:firefox {:build-id build-id} ::browser/incompatible-build]]]
    (let [host (await (open-host facts true))
          owner (atom nil)]
      (try
        (reset! owner (await (browser/launch {:engine engine})))
        (let [cause (await (rejected (browser/new-page @owner host {:viewport viewport})))]
          (t/is (= type (:type (ex-data cause)))))
        (finally
          (try
            (when @owner (await (browser/close @owner)))
            (finally
              (await (server/close host)))))))))

(t/deftest ^:async launch-rejects-environment-settings-that-override-a-local-headless-browser
  (let [settings {"SELENIUM_REMOTE_URL" "http://127.0.0.1:1"
                  "PWDEBUG" "1"
                  "npm_config_pwdebug" "console"
                  "npm_package_config_pwdebug" "1"}
        env      (.-env js/process)
        previous (into {} (map #(vector % (aget env %))) (keys settings))]
    (try
      (doseq [[setting value] settings]
        (doseq [key (keys settings)]
          (js-delete env key))
        (aset env setting value)
        (let [cause (await (rejected (.then (browser/launch {}) browser/close)))]
          (t/is (str/includes? (ex-message cause) (str "unset " setting)))))
      (finally
        (doseq [[setting value] previous]
          (if (undefined? value)
            (js-delete env setting)
            (aset env setting value)))))))

(t/deftest ^:async first-close-after-disconnect-reports-unresolved-shutdown
  (let [{:keys [browser] :as owner} (await (browser/launch {}))]
    (await (.close ^js browser))
    (t/is (process/unresolved? (await (rejected (browser/close owner)))))))

(t/deftest ^:async cancellation-during-launch-waits-for-the-late-browser-to-close
  (doseq [engine [:chromium :firefox]]
    (let [^js type    (case engine :chromium (.-chromium playwright) :firefox (.-firefox playwright))
          launch      (.-launch type)
          ^js browser (:browser (await (browser/launch {:engine engine})))
          close       (.-close browser)
          ^js pending (js/Promise.withResolvers)
          ^js entered (js/Promise.withResolvers)
          ^js closed  (js/Promise.withResolvers)
          ^js release (js/Promise.withResolvers)
          controller  (js/AbortController.)
          signal      (.-signal controller)
          reason      (ex-info "caller cancelled browser startup" {:type ::caller-abort})
          settled     (volatile! false)]
      (try
        (set! (.-launch type)
              (fn [_]
                (.resolve entered nil)
                (.-promise pending)))
        (set! (.-close browser)
              (^:async fn [options]
                (await (.call close browser options))
                (.resolve closed nil)
                (await (.-promise release))))
        (let [opening (-> (browser/launch {:engine engine :signal signal})
                          (.then browser/close)
                          (.finally #(vreset! settled true))
                          (rejected))
              bounds  {:deadline (process/deadline 30000) :phase :test-launch-cancellation}]
          (await (browser/within #(js/Promise.race #js [(.-promise entered) opening]) bounds))
          (.abort controller reason)
          (await (timers/setImmediate))
          (t/is (false? @settled))
          (.resolve pending browser)
          (await (browser/within #(js/Promise.race #js [opening (.-promise closed)]) bounds))
          (await (timers/setImmediate))
          (t/is (false? @settled))
          (.resolve release nil)
          (let [cause (await opening)]
            (t/is (= ::caller-abort (:type (ex-data cause)))))
          (t/is (not (.isConnected browser))))
        (finally
          (set! (.-launch type) launch)
          (set! (.-close browser) close)
          (await (.close browser)))))))

(t/deftest ^:async cancellation-during-page-startup-preserves-the-callers-reason
  (let [host       (await (open-host {:build-id build-id} false))
        owner-ref  (atom nil)
        controller (js/AbortController.)
        signal     (.-signal controller)
        requested  (js/Promise.
                    (fn [resolve _]
                      (.once ^js (:server host) "request" (fn [_] (resolve nil)))))]
    (try
      (let [owner (await (browser/launch {:signal signal}))
            _     (reset! owner-ref owner)
            page  (browser/new-page owner host {:viewport viewport :signal signal})]
        (.catch page (fn [_] nil))
        (await (browser/within (fn [] requested)
                               {:deadline (process/deadline 30000) :phase :test-host-request}))
        (.abort controller (ex-info "caller cancelled browser readiness" {:type ::caller-abort}))
        (let [cause (await (rejected page))]
          (t/is (= ::caller-abort (:type (ex-data cause))))))
      (finally
        (try
          (when @owner-ref (await (browser/close @owner-ref)))
          (finally
            (await (server/close host))))))))
