;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.browser
  "The browser pool service and the page API its pages speak.

  The pool is a system component (`:exporter.browser/pool`): `init-key`
  builds a `generic-pool` of Chromium browsers, `halt-key` drains it.
  Everything else here is the plain page API the renderers use; none of
  it touches the pool, so none of it needs the system.

  There are no promesa chains in this namespace: Playwright and
  `generic-pool` already speak native promises, and `await` covers the
  rest."
  (:refer-clojure :exclude [eval])
  (:require
   ["generic-pool" :as gp]
   ["generic-pool/lib/errors.js" :as gpe]
   ["playwright" :as pw]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [exporter.util.object :as obj]
   [exporter.utils.system :as system]))

(l/set-level! :trace)

(def ^:private TimeoutError gpe/TimeoutError)

;; --- PAGE API

(def default-timeout 30000)
(def default-viewport-width 1920)
(def default-viewport-height 1080)
(def default-user-agent
  (str "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
       "(KHTML, like Gecko) Chrome/99.0.3729.169 Safari/537.36"))

(defn create-cookies
  [uri {:keys [name token] :or {name "auth-token"}}]
  (let [domain (str (:host uri)
                    (when (:port uri)
                      (str ":" (:port uri))))]
    #js [#js {:domain domain
              :path "/"
              :name name
              :value token}]))

(defn nav
  ([page url] (nav page url nil))
  ([page url {:keys [wait-until timeout] :or {wait-until "networkidle" timeout 20000}}]
   (.goto ^js page (str url) #js {:waitUntil wait-until :timeout timeout})))

(defn sleep
  [page ms]
  (.waitForTimeout ^js page ms))

(defn- ^:async wait-for-fonts-async
  [page timeout]
  (try
    (await (.waitForFunction ^js page
                             "async () => {
                                if (!document.fonts) return true;
                                try {
                                  await Promise.all(Array.from(document.fonts, (face) => face.load()));
                                } catch (e) {}
                                await document.fonts.ready;
                                return document.fonts.status === 'loaded';
                              }"
                             nil
                             #js {:timeout timeout}))
    (catch :default cause
      (l/warn :hint "wait-for-fonts timed out; continuing anyway"
              :cause (ex-message cause))
      nil)))

(defn wait-for-fonts
  "Wait until the browser has finished loading all fonts.

  Checking `document.fonts.status === 'loaded'` on its own is not enough:
  the render page injects its `@font-face` rules asynchronously and the
  browser only loads a face lazily, when some painted text actually uses
  it. A face that is declared but not yet requested stays in the `unloaded`
  state, which does NOT keep `document.fonts.status` at `loading`, so the
  check can pass before any real font glyphs are available. The export is
  then captured with a (usually wider) fallback font, and auto-width text
  laid out with the real font metrics overflows its bounds and gets clipped.

  To avoid that we explicitly request every declared face and await
  `document.fonts.ready` before checking the status."
  ([page] (wait-for-fonts page nil))
  ([page {:keys [timeout] :or {timeout 15000}}]
   (wait-for-fonts-async page timeout)))

(defn- ^:async wait-for-images-async
  [page]
  (try
    (let [result (await (.evaluate ^js page
                                   (js* "() => {
   const hrefOf = (node) => {
     if (node.currentSrc) return node.currentSrc;
     if (node.src) return node.src;
     const href = node.getAttribute && (node.getAttribute('href') || node.getAttribute('xlink:href'));
     return href || '';
   };
   const urls = Array.from(document.querySelectorAll('img, image'))
     .map(hrefOf)
     .filter((href) => href && !href.startsWith('data:'));
   return Promise.all(urls.map((url) => new Promise((resolve) => {
     const img = new Image();
     img.onload = () => resolve(true);
     img.onerror = () => resolve(false);
     img.src = url;
   }))).then((results) => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve(results.every(Boolean))))));
  }")))]
      (when (false? result)
        (l/warn :hint "wait-for-images failed to load an image; continuing anyway")))
    (catch :default _
      (l/warn :hint "wait-for-images evaluation failed; continuing anyway"))))

(defn ^:async wait-for-images
  "Best-effort wait for the non-data images present when the page is scanned.
  A slow or broken image never blocks a capture: the probe is raced against
  `timeout`, and every failure is warned and swallowed. The two animation
  frames after the loads give the browser time to paint the images."
  ([page] (wait-for-images page nil))
  ([page {:keys [timeout] :or {timeout 15000}}]
   (let [result (await (js/Promise.race
                        #js [(wait-for-images-async page)
                             (js/Promise. (fn [resolve]
                                            (js/setTimeout #(resolve ::timeout) timeout)))]))]
     (when (= result ::timeout)
       (l/warn :hint "wait-for-images timed out; continuing anyway"))
     result)))

(defn wait-for
  ([locator] (wait-for locator nil))
  ([locator {:keys [state timeout] :or {state "visible" timeout 10000}}]
   (.waitFor ^js locator #js {:state state :timeout timeout})))

(defn screenshot
  ([frame] (screenshot frame {}))
  ([frame {:keys [full-page? omit-background? type quality path]
           :or {type "png" full-page? false omit-background? false quality 95}}]
   (let [options (-> (obj/new)
                     (obj/set! "type" (name type))
                     (obj/set! "omitBackground" omit-background?)
                     (cond-> path (obj/set! "path" path))
                     (cond-> (= "jpeg" type) (obj/set! "quality" quality))
                     (cond-> full-page?      (-> (obj/set! "fullPage" true)
                                                 (obj/set! "clip" nil))))]
     (.screenshot ^js frame options))))

(defn emulate-media
  [page {:keys [media]}]
  (.emulateMedia ^js page #js {:media media})
  page)

(defn pdf
  ([page] (pdf page {}))
  ([page {:keys [scale path page-ranges]
          :or {page-ranges "1"
               scale 1}}]
   (.pdf ^js page #js {:path path
                       :scale scale
                       :pageRanges page-ranges
                       :printBackground true
                       :preferCSSPageSize true})))

(defn eval
  [frame f]
  (.evaluate ^js frame f))

(defn select
  [frame selector]
  (.locator ^js frame selector))

(defn select-all
  [frame selector]
  (.$$ ^js frame selector))

;; --- POOL SERVICE

(def defaults
  "Static pool defaults. The sizing (`:max`) mirrors the worker
  concurrency default; the wiring layer passes the env-derived value."
  {:max             2
   :acquire-timeout 10000
   :idle-timeout    10000
   :launch-args     ["--allow-insecure-localhost" "--font-render-hinting=none"]})

(defn- default-create-browser
  [launch-args]
  (fn []
    (.launch pw/chromium #js {:args (clj->js launch-args)
                              :handleSIGINT false
                              :handleSIGTERM false
                              :handleSIGHUP false})))

(declare destroy-instance)

(defn- ^:async create-instance
  [create-browser id-counter state]
  (let [browser (await (create-browser))
        id      (swap! id-counter inc)]
    (l/info :origin "factory" :action "create" :browser-id id)
    (unchecked-set browser "__id" id)
    (unchecked-set browser "__shutdownState" state)
    (swap! (:resources state) conj browser)
    (swap! (:known state) conj browser)
    (when @(:closing state)
      (.catch (destroy-instance browser) (fn [_] nil)))
    browser))

(defn- destroy-instance
  [browser]
  (if (unchecked-get browser "__shutdownSentinel")
    (js/Promise.resolve nil)
    (or (unchecked-get browser "__closePromise")
        (let [state   (unchecked-get browser "__shutdownState")
              resolve (atom nil)
              reject  (atom nil)
              attempt (js/Promise. (fn [res rej]
                                     (reset! resolve res)
                                     (reset! reject rej)))
              result  (.then attempt
                             (fn [value]
                               (when state (swap! (:resources state) disj browser))
                               value)
                             (fn [cause]
                               (when state (swap! (:resources state) disj browser))
                               (throw cause)))]
          (unchecked-set browser "__closePromise" result)
          (try
            (.then (js/Promise.resolve (.close ^js browser)) @resolve @reject)
            (catch :default cause
              (@reject cause)))
          result))))

(defn- validate-instance
  [browser]
  (l/info :origin "factory" :action "validate"
          :browser-id (unchecked-get browser "__id"))
  (or (unchecked-get browser "__shutdownSentinel")
      (.isConnected ^js browser)))

(defn- make-factory
  [create-browser state]
  (let [id-counter (atom 0)]
    #js {:create   (fn []
                     (if @(:closing state)
                       (js/Promise.resolve #js {:__shutdownSentinel true})
                       (create-instance create-browser id-counter state)))
         :destroy  (fn [browser]
                     (swap! (:known state) disj browser)
                     (destroy-instance browser))
         :validate validate-instance}))

(defmethod system/init-key ::pool
  [_ cfg]
  (let [opts           (merge defaults (d/without-nils cfg))
        state          (assoc (system/make-pool-state (:max opts)) :known (atom #{}))
        create-browser (or (:create-browser opts)
                           (default-create-browser (:launch-args opts)))]
    (l/info :hint "initializing browser pool" :max (:max opts))
    (let [pool (gp/createPool (make-factory create-browser state)
                              #js {:max                       (:max opts)
                                   :min                       0
                                   :testOnBorrow              true
                                   :evictionRunIntervalMillis 5000
                                   :numTestsPerEvictionRun    5
                                   :idleTimeoutMillis         (:idle-timeout opts)})]
      (unchecked-set pool "__acquireTimeout" (:acquire-timeout opts))
      (unchecked-set pool "__shutdownState" state)
      (system/guard-pool-acquire pool state)
      pool)))

(defn force-close
  "Stop intake and request closure of every known browser without waiting."
  [pool]
  (when-let [state (some-> pool (unchecked-get "__shutdownState"))]
    (when (compare-and-set! (:closing state) false true)
      (.catch (.drain ^js pool) (fn [_] nil))
      (system/cancel-pool-acquires state)
      (system/retire-pool-leases pool state)
      (doseq [browser @(:known state)]
        (when (.isBorrowedResource ^js pool browser)
          (try
            (.catch (js/Promise.resolve (system/return-pool-resource pool state browser true))
                    (fn [_] nil))
            (catch :default cause
              (l/warn :hint "browser force close failed" :cause cause)))))
      (doseq [browser @(:resources state)]
        (try
          (.catch (destroy-instance browser) (fn [_] nil))
          (catch :default cause
            (l/warn :hint "browser force close failed" :cause cause)))))))

(defn- ^:async drain-pool
  [pool]
  (await (.drain ^js pool))
  (await (.clear ^js pool))
  nil)

(defmethod system/halt-key ::pool
  [_ pool]
  (when pool
    (l/info :hint "finalizing browser pool")
    (drain-pool pool)))

(defn- throw-browser-error
  [cause]
  (if (instance? TimeoutError cause)
    (ex/raise :type :internal
              :code :timeout
              :hint (ex-message cause)
              :cause cause)
    (throw cause)))

(defn ^:async exec
  "Check out a browser, run `handle` with a fresh page, and put the
  browser back. `handle` takes the page and may return a plain value or
  a promise. Acquisition timeouts include pool and export diagnostics.
  On failure after acquisition the browser is destroyed instead of reused."
  ([pool context-opts handle]
   (await (exec pool context-opts handle nil)))
  ([pool context-opts handle diagnostics]
   (when-not pool
     (throw (ex-info "browser pool is not started" {:reason ::not-started})))
   (let [browser (try
                   (await (system/acquire-pool
                           pool (unchecked-get pool "__shutdownState")
                           (unchecked-get pool "__acquireTimeout")
                           #(new TimeoutError "ResourceRequest timed out")))
                   (catch :default cause
                     (if (instance? TimeoutError cause)
                       (throw (ex-info "browser pool acquisition timed out"
                                       (merge (select-keys diagnostics [:job-id :file-id :page-id])
                                              {:type :internal
                                               :code :timeout
                                               :export-type (:type diagnostics)
                                               :operation :browser-pool-acquire
                                               :timeout-ms (unchecked-get pool "__acquireTimeout")
                                               :pool {:size (.-size ^js pool)
                                                      :available (.-available ^js pool)
                                                      :borrowed (.-borrowed ^js pool)
                                                      :pending (.-pending ^js pool)
                                                      :max (.-max ^js pool)}})
                                       cause))
                       (throw cause))))]
     (try
       (when (some-> (unchecked-get pool "__shutdownState") :closing deref)
         (throw (ex-info "browser pool is closing" {})))
       (let [context (await (.newContext ^js browser context-opts))
             _       (l/trace :hint "exec:handle:start" :browser-id (unchecked-get browser "__id"))
             page    (await (.newPage ^js context))
             result  (await (handle page))]
         (await (.close ^js context))
         (l/trace :hint "exec:handle:end" :browser-id (unchecked-get browser "__id"))
         (await (system/return-pool-resource pool (unchecked-get pool "__shutdownState") browser false))
         result)
       (catch :default cause
         (try
           (await (system/return-pool-resource pool (unchecked-get pool "__shutdownState") browser true))
           (catch :default destroy-cause
             (l/warn :hint "browser destroy failed"
                     :cause (ex-message destroy-cause))))
         (throw-browser-error cause))))))
