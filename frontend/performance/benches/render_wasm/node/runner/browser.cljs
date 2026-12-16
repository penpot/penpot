;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.runner.browser
  "Manages headless browsers and benchmark pages through Playwright."
  (:require-macros
   [app.common.exceptions :as ex])
  (:require
   ["playwright" :as playwright]
   [app.common.transit :as transit]
   [benches.render-wasm.errors :as errors :refer [attempt]]
   [benches.render-wasm.identity :as identity]
   [benches.render-wasm.node.process :as process]
   [benches.render-wasm.node.settings :as settings]
   [clojure.string :as str]))

(defn gpu-active?
  "Returns whether the development container enables GPU access."
  []
  (= "1" (.-PENPOT_GPU (.-env js/process))))

(def ^:private chromium-ignored-args
  ["--allow-pre-commit-input"
   "--blink-settings=primaryHoverType=2,availableHoverTypes=2,primaryPointerType=4,availablePointerTypes=4"
   "--disable-back-forward-cache"
   "--disable-backgrounding-occluded-windows"
   "--disable-breakpad"
   "--disable-client-side-phishing-detection"
   "--disable-component-extensions-with-background-pages"
   "--disable-component-update"
   "--disable-default-apps"
   "--disable-edgeupdater"
   "--disable-extensions"
   (str "--disable-features="
        (str/join "," ["AvoidUnnecessaryBeforeUnloadCheckSync"
                       "BoundaryEventDispatchTracksNodeRemoval"
                       "DestroyProfileOnBrowserClose"
                       "DialMediaRouteProvider"
                       "GlobalMediaControls"
                       "HttpsUpgrades"
                       "LensOverlay"
                       "MediaRouter"
                       "PaintHolding"
                       "ThirdPartyStoragePartitioning"
                       "BlockOriginHeaderModificationOnRedirect"
                       "Translate"
                       "AutoDeElevate"
                       "OptimizationHints"
                       "msForceBrowserSignIn"
                       "msEdgeUpdateLaunchServicesPreferredVersion"]))
   "--disable-field-trial-config"
   "--disable-hang-monitor"
   "--disable-infobars"
   "--disable-ipc-flooding-protection"
   "--disable-popup-blocking"
   "--disable-prompt-on-repost"
   "--disable-search-engine-choice-screen"
   "--disable-sync"
   "--disable-updater-scheduler"
   "--edge-skip-compat-layer-relaunch"
   "--enable-features=CDPScreenshotNewSurface"
   "--export-tagged-pdf"
   "--force-color-profile=srgb"
   "--metrics-recording-only"
   "--no-service-autorun"
   "--password-store=basic"
   "--unsafely-disable-devtools-self-xss-warnings"
   "--use-mock-keychain"])

(defn launch-settings
  "Returns the requested settings for a headless browser."
  [engine]
  (case engine
    :chromium {:headless true
               :transport :playwright
               :channel "chromium"
               :args (if (gpu-active?)
                       ["--enable-gpu" "--use-gl=angle" "--use-angle=vulkan"]
                       [])
               :ignore-default-args chromium-ignored-args}
    :firefox {:headless true
              :transport :playwright
              :env {"MOZ_WEBGL_FORCE_EGL" "1"}
              :firefox-user-prefs {"webgl.force-enabled" true
                                   "privacy.resistFingerprinting.reduceTimerPrecision.microseconds" 100}}))

(defn within
  "Calls work while its absolute deadline and optional AbortSignal allow it.
  Clears the timer/listener on every outcome and handles late rejections.
  The caller owns shutdown of the browser running the work."
  [work {:keys [deadline signal phase]}]
  (js/Promise.
   (fn [resolve reject]
     (let [settled (atom false)
           timer   (atom nil)]
       (letfn [(cleanup []
                 (js/clearTimeout @timer)
                 (when signal
                   (.removeEventListener ^js signal "abort" aborted)))
               (succeeded [value]
                 (when (compare-and-set! settled false true)
                   (cleanup)
                   (resolve value)))
               (failed [cause]
                 (when (compare-and-set! settled false true)
                   (cleanup)
                   (reject cause)))
               (aborted []
                 (failed (or (.-reason ^js signal)
                             (ex-info "browser work aborted" {:type ::aborted :phase phase}))))
               (expired []
                 (failed (ex-info "browser work timed out" {:type ::timeout :phase phase})))]
         (when signal
           (.addEventListener ^js signal "abort" aborted #js {:once true}))
         (cond
           (and signal (.-aborted ^js signal))
           (aborted)

           (zero? (process/remaining deadline))
           (expired)

           :else
           (do
             (reset! timer (js/setTimeout expired (process/remaining deadline)))
             (try
               (.then (js/Promise.resolve (work)) succeeded failed)
               (catch :default cause
                 (failed cause))))))))))

(defn- deadline-failure
  [cause deadline]
  (if (contains? (ex-data cause) ::deadline-exceeded)
    cause
    (errors/with-context cause (errors/message-of cause)
      {::deadline-exceeded (or (= ::timeout (:type (ex-data cause)))
                               (zero? (process/remaining deadline)))})))

(defn evaluate
  "Calls a fixed bridge method, optionally with a Transit string.
  JSON quoting embeds the argument; descriptors and results remain Transit."
  ([^js page method]
   (.evaluate page (str "window.__benchBridge." method "()")))
  ([^js page method text]
   (.evaluate page (str "window.__benchBridge." method "(" (.stringify js/JSON text) ")"))))

(defn ^:async close-page
  "Closes an owned page and its context within one termination grace.
  Repeated or already-closed pages resolve without work."
  [{:keys [page context]}]
  (when (or page context)
    (let [deadline (process/deadline process/default-termination-grace-ms)
          page-failure
          (attempt :catch-fatal
                   (when (and page (not (.isClosed ^js page)))
                     (await (within #(.close ^js page)
                                    {:deadline deadline :phase :browser-page-close})))
                   nil)
          context-failure
          (attempt :catch-fatal
                   (when context
                     (await (within #(.close ^js context)
                                    {:deadline deadline :phase :browser-context-close})))
                   nil)]
      (when-let [cause (errors/combine
                        [{:phase "cleanup" :operation :close-page :error page-failure}
                         {:phase "cleanup" :operation :close-context :error context-failure}])]
        (throw cause)))))

(defn- ^:async close-browser
  [^js browser]
  (try
    (when-not (.isConnected browser)
      (throw (js/Error. "browser disconnected before shutdown")))
    (await (.close browser))
    (catch :default cause
      (throw (errors/fatal-error "could not confirm browser shutdown"
                                 {:type ::shutdown-failed :unresolved-process true} cause)))))

(defn close
  "Closes the browser and returns its shutdown promise."
  [{:keys [browser shutdown signal abort-listener]}]
  (or @shutdown
      (do
        (when signal
          (.removeEventListener ^js signal "abort" abort-listener))
        (let [closing (close-browser browser)]
          (reset! shutdown closing)
          closing))))

(defn- get-launch-budget
  [^js signal deadline]
  (when (and signal (.-aborted signal))
    (throw (or (.-reason signal) (ex-info "browser startup aborted" {:type ::aborted}))))
  (let [remaining (process/remaining deadline)]
    (when (zero? remaining)
      (throw (ex-info "browser startup timed out" {:type ::timeout :phase :browser-startup})))
    remaining))

(defn- check-launch-environment
  []
  (let [env     (.-env js/process)
        setting (some #(when (some? (aget env %)) %)
                      ["PWDEBUG" "npm_config_pwdebug" "npm_package_config_pwdebug"])
        debug   (when setting (aget env setting))]
    (when (seq (.-SELENIUM_REMOTE_URL env))
      (throw (ex-info "unset SELENIUM_REMOTE_URL to run a local benchmark browser"
                      {:type ::invalid-environment :phase :browser-startup})))
    (when (and (seq debug) (not (contains? #{"0" "false"} debug)))
      (throw (ex-info (str "unset " setting " to run a headless benchmark browser")
                      {:type ::invalid-environment :phase :browser-startup})))))

(defn- get-launch-options
  [{:keys [headless channel args ignore-default-args env firefox-user-prefs]} budget]
  (clj->js (cond-> {:headless headless :timeout budget
                    :handleSIGINT false :handleSIGTERM false :handleSIGHUP false}
             channel (assoc :channel channel)
             args (assoc :args args)
             ignore-default-args (assoc :ignoreDefaultArgs ignore-default-args)
             env (assoc :env (js/Object.assign #js {} (.-env js/process) (clj->js env)))
             firefox-user-prefs (assoc :firefoxUserPrefs firefox-user-prefs))))

(defn ^:async launch
  "Launches a headless browser within the remaining startup budget.
  Waits for launch to settle and closes any browser delivered after cancellation."
  [{:keys [engine signal startup-timeout-ms deadline]
    :or {engine settings/default-browser startup-timeout-ms settings/default-startup-timeout-ms}}]
  (check-launch-environment)
  (let [deadline (or deadline (process/deadline startup-timeout-ms))
        budget   (get-launch-budget signal deadline)
        ^js type (case engine
                   :chromium (.-chromium playwright)
                   :firefox (.-firefox playwright))
        launched (try
                   (await (.launch type (get-launch-options (launch-settings engine) budget)))
                   (catch :default cause
                     (let [failure (deadline-failure cause deadline)]
                       (throw
                        (if (or (= "TimeoutError" (.-name ^js cause))
                                (::deadline-exceeded (ex-data failure)))
                          (errors/fatal-error "browser launch timed out before shutdown could be confirmed"
                                              {:type ::startup-cleanup :phase :browser-startup
                                               :unresolved-process true ::deadline-exceeded true}
                                              failure)
                          failure)))))
        owner    {:browser launched :engine engine :version (.version ^js launched)
                  :shutdown (atom nil) :signal signal}
        abort    (fn [] (.catch (close owner) (fn [_] nil)))
        owner    (assoc owner :abort-listener abort)]
    (try
      (get-launch-budget signal deadline)
      (when signal
        (.addEventListener ^js signal "abort" abort #js {:once true}))
      owner
      (catch :default cause
        (let [cleanup (attempt :catch-fatal (await (close owner)) nil)]
          (if (errors/failure? cleanup)
            (throw (errors/combine [{:phase "browser-startup" :error cause}
                                    {:phase "cleanup" :operation :close-browser :error cleanup}]))
            (throw (deadline-failure cause deadline))))))))

(defn ^:async new-page
  "Creates a context and page, navigates to the host, waits for the bridge
  and checks its compiled build identity. Releases the page and context on
  startup failure."
  [owner host {:keys [viewport signal startup-timeout-ms deadline]
               :or {startup-timeout-ms settings/default-startup-timeout-ms}}]
  (let [deadline (or deadline (process/deadline startup-timeout-ms))
        bounds   {:deadline deadline :signal signal :phase :browser-page-startup}
        ^js browser (:browser owner)
        ^js context (await (within #(.newContext browser
                                                 #js {:viewport #js {:width (:width viewport)
                                                                     :height (:height viewport)}
                                                      :deviceScaleFactor (:dpr viewport)})
                                   bounds))
        page-ref (volatile! nil)]
    (try
      (let [^js page (await (within #(.newPage context) bounds))]
        (vreset! page-ref page)
        (await (within #(.goto page (str (:base-url host) "/")
                               #js {:timeout (max 1 (process/remaining deadline))})
                       bounds))
        (await (within #(.waitForFunction page "window.__benchReady === true" nil
                                          #js {:timeout (max 1 (process/remaining deadline))})
                       bounds))
        (let [facts  (transit/decode-str (await (within #(evaluate page "buildIdentity") bounds)))
              engine (:engine owner)]
          (identity/check (get-in host [:build :id]) facts)
          (when (and (= :firefox engine) (not= engine (:browser-engine facts)))
            (throw (ex-info "the browser bundle does not support Firefox; prepare a new renderer build"
                            {:type ::incompatible-build :phase :browser-page-startup}))))
        {:page page :context context})
      (catch :default cause
        (let [cause (deadline-failure cause deadline)]
          (ex/ignoring (await (close-page {:page @page-ref :context context})))
          (throw cause))))))

(defn connected?
  "Returns true while the browser is connected."
  [{:keys [browser]}]
  (boolean (and browser (.isConnected ^js browser))))

(defn prepare-scene
  "Calls prepareScene and decodes its Transit response under bounds."
  [page request bounds]
  (.then (within #(evaluate page "prepareScene" request) bounds)
         transit/decode-str))

(defn run-prepared
  "Calls runPrepared and decodes its Transit response under bounds."
  [page request bounds]
  (.then (within #(evaluate page "runPrepared" request) bounds)
         transit/decode-str))

(defn screenshot
  "Writes one PNG under bounds. The timeout belongs to Playwright's call."
  [page file {:keys [deadline] :as bounds}]
  (.then (within #(.screenshot ^js page
                               #js {:path file
                                    :timeout (max 1 (process/remaining deadline))})
                 bounds)
         (fn [_] nil)))

(def service
  "Interface to the browser used by the serial runner.

  Tests can replace this map with mocks."
  {:launch launch
   :new-page new-page
   :close-page close-page
   :close close
   :connected? connected?
   :prepare prepare-scene
   :run run-prepared
   :screenshot screenshot})
