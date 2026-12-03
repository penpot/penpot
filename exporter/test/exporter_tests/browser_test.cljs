;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.browser-test
  "The browser pool service: lifecycle through the system, and the
  acquire/use/release contract of exec, against a fake browser factory."
  (:require
   ["generic-pool/lib/errors.js" :as gpe]
   ["node:vm" :as vm]
   [app.common.logging :as l]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]
   [exporter.browser :as browser]
   [exporter.utils.system :as system]))

(defn- stub-page
  []
  #js {:marker :stub-page})

(defn- stub-context
  [calls page]
  #js {:newPage (fn [] (swap! calls conj :new-page) (js/Promise.resolve page))
       :close   (fn [] (swap! calls conj :close-context) (js/Promise.resolve nil))})

(defn- stub-browser
  [calls]
  (let [page (stub-page)]
    #js {:newContext  (fn [_opts]
                        (swap! calls conj :new-context)
                        (js/Promise.resolve (stub-context calls page)))
         :isConnected (fn [] true)
         :close       (fn []
                        (swap! calls conj :close-browser)
                        (js/Promise.resolve nil))}))

(defn- fake-create-browser
  [calls]
  (fn []
    (swap! calls conj :create-browser)
    (js/Promise.resolve (stub-browser calls))))

(defn- test-config
  [calls]
  {:exporter.browser/pool {:max            1
                           :create-browser (fake-create-browser calls)}})

(t/deftest ^:async force-close-closes-a-borrowed-browser-once
  (let [calls   (atom [])
        sys     (await (system/init (test-config calls)))
        pool    (:exporter.browser/pool sys)
        browser (await (.acquire ^js pool))]
    (browser/force-close pool)
    (browser/force-close pool)
    (await (js/Promise.resolve nil))
    (t/is (zero? (.-borrowed ^js pool)))
    (when (.isBorrowedResource ^js pool browser)
      (await (.release ^js pool browser)))
    (t/is (= 1 (count (filter #{:close-browser} @calls))))
    (t/is (some? browser))))

(t/deftest ^:async force-close-cancels-a-pending-acquisition
  (let [calls   (atom [])
        sys     (await (system/init (test-config calls)))
        pool    (:exporter.browser/pool sys)
        browser (await (.acquire ^js pool))
        pending (browser/exec pool {} (fn [_] (t/is false "closed pool ran work")))]
    (browser/force-close pool)
    (let [cause (try (await pending) nil (catch :default cause cause))]
      (t/is (some? cause)))
    (when (.isBorrowedResource ^js pool browser)
      (await (.release ^js pool browser)))
    (await (js/Promise.resolve nil))
    (t/is (= 1 (count (filter #{:create-browser} @calls))))))

(t/deftest ^:async browser-created-after-force-is-closed
  (let [resolve (atom nil)
        closed  (atom nil)
        start   (atom nil)
        created (js/Promise. (fn [res] (reset! resolve res)))
        done    (js/Promise. (fn [res] (reset! closed res)))
        started (js/Promise. (fn [res] (reset! start res)))
        calls   (atom [])
        browser (stub-browser calls)
        _       (set! (.-close browser)
                      (fn []
                        (swap! calls conj :close-browser)
                        (@closed nil)
                        (js/Promise.resolve nil)))
        sys     (await (system/init {:exporter.browser/pool
                                     {:max 1 :create-browser (fn [] (@start nil) created)}}))
        pool    (:exporter.browser/pool sys)
        pending (browser/exec pool {} (fn [_] (t/is false "closed pool ran work")))]
    (await started)
    (browser/force-close pool)
    (let [cause (try (await pending) nil (catch :default cause cause))]
      (t/is (some? cause)))
    (@resolve browser)
    (await done)
    (t/is (= 1 (count (filter #{:close-browser} @calls))))))

(t/deftest ^:async raw-pending-acquire-rejects-shutdown-sentinel
  (let [calls   (atom [])
        sys     (await (system/init (test-config calls)))
        pool    (:exporter.browser/pool sys)
        held    (await (.acquire ^js pool))
        pending (.then (.acquire ^js pool) (fn [_] nil) identity)]
    (browser/force-close pool)
    (t/is (some? (await pending)))
    (t/is (not (.isBorrowedResource ^js pool held)))
    (t/is (zero? (.-borrowed ^js pool)))
    (await (system/halt sys))
    (t/is (= 1 (count (filter #{:create-browser} @calls))))
    (t/is (= 1 (count (filter #{:close-browser} @calls))))))

(t/deftest ^:async raw-pending-acquire-rejects-late-created-browser
  (let [deliver (atom nil)
        start   (atom nil)
        created (js/Promise. (fn [resolve] (reset! deliver resolve)))
        started (js/Promise. (fn [resolve] (reset! start resolve)))
        calls   (atom [])
        late    (stub-browser calls)
        sys     (await (system/init {:exporter.browser/pool
                                     {:max 1 :create-browser (fn [] (@start nil) created)}}))
        pool    (:exporter.browser/pool sys)
        pending (.then (.acquire ^js pool) (fn [_] nil) identity)]
    (await started)
    (browser/force-close pool)
    (let [new-calls (atom [])
          new-sys   (await (system/init (test-config new-calls)))
          new-pool  (:exporter.browser/pool new-sys)]
      (@deliver late)
      (t/is (some? (await pending)))
      (t/is (not (.isBorrowedResource ^js pool late)))
      (t/is (zero? (.-borrowed ^js pool)))
      (t/is (= :new-generation (await (browser/exec new-pool {} (fn [_] :new-generation)))))
      (await (system/halt new-sys)))
    (await (system/halt sys))
    (t/is (= 1 (count (filter #{:close-browser} @calls))))))

(t/deftest ^:async synchronous-browser-close-failure-is-not-retried
  (let [calls   (atom [])
        fake    (stub-browser calls)
        _       (set! (.-close fake)
                      (fn [] (swap! calls conj :close-browser)
                        (throw (js/Error. "close failed"))))
        sys     (await (system/init {:exporter.browser/pool
                                     {:max 1 :create-browser #(js/Promise.resolve fake)}}))
        pool    (:exporter.browser/pool sys)
        held    (await (.acquire ^js pool))]
    (browser/force-close pool)
    (browser/force-close pool)
    (await (system/halt sys))
    (t/is (not (.isBorrowedResource ^js pool held)))
    (t/is (= 1 (count (filter #{:close-browser} @calls))))))

(t/deftest ^:async force-retires-externally-destroyed-wrapper-lease
  (let [calls    (atom [])
        instance (atom nil)
        enter    (atom nil)
        release  (atom nil)
        entered  (js/Promise. (fn [resolve] (reset! enter resolve)))
        gate     (js/Promise. (fn [resolve] (reset! release resolve)))
        sys      (await (system/init
                         {:exporter.browser/pool
                          {:max 1 :create-browser
                           (fn []
                             (let [browser (stub-browser calls)]
                               (reset! instance browser)
                               (js/Promise.resolve browser)))}}))
        pool     (:exporter.browser/pool sys)
        state    (unchecked-get pool "__shutdownState")
        result   (browser/exec pool {} (fn [_] (@enter nil) gate))]
    (await entered)
    (await (.destroy ^js pool @instance))
    (t/is (= 1 @(:used state)))
    (browser/force-close pool)
    (t/is (zero? @(:used state)))
    (t/is (zero? (.-borrowed ^js pool)))
    (@release :done)
    (t/is (= :done (await result)))
    (await (system/halt sys))
    (t/is (zero? @(:used state)))
    (t/is (= 1 (count (filter #{:close-browser} @calls))))))

(defn- ^:async exercise-return-race
  [force-first failure]
  (let [calls   (atom [])
        release (atom nil)
        enter   (atom nil)
        gate    (js/Promise. (fn [resolve reject]
                               (reset! release (if failure (fn [_] (reject failure)) resolve))))
        entered (js/Promise. (fn [resolve] (reset! enter resolve)))
        sys     (await (system/init (test-config calls)))
        pool    (:exporter.browser/pool sys)
        state   (unchecked-get pool "__shutdownState")
        result  (browser/exec pool {} (fn [_] (@enter nil) gate))
        outcome (.then result (fn [value] {:value value}) (fn [cause] {:cause cause}))]
    (await entered)
    (t/is (= 1 (.-borrowed ^js pool)))
    (when force-first
      (browser/force-close pool)
      (browser/force-close pool)
      (t/is (zero? (.-borrowed ^js pool)))
      (t/is (zero? @(:used state))))
    (@release :done)
    (let [actual (await outcome)]
      (if failure
        (t/is (identical? failure (:cause actual)))
        (t/is (= :done (:value actual)))))
    (when-not force-first
      (browser/force-close pool))
    (await (system/halt sys))
    (t/is (zero? (.-borrowed ^js pool)))
    (t/is (zero? @(:used state)))
    (t/is (= 1 (count (filter #{:close-browser} @calls))))))

(t/deftest ^:async force-before-successful-return
  (await (exercise-return-race true nil)))

(t/deftest ^:async force-before-failed-return
  (await (exercise-return-race true (js/Error. "render failed"))))

(t/deftest ^:async successful-return-before-force
  (await (exercise-return-race false nil)))

(t/deftest ^:async failed-return-before-force
  (await (exercise-return-race false (js/Error. "render failed"))))

(t/deftest ^:async force-retires-closed-browser-still-borrowed
  (let [calls    (atom [])
        instance (atom nil)
        enter    (atom nil)
        release  (atom nil)
        entered  (js/Promise. (fn [resolve] (reset! enter resolve)))
        gate     (js/Promise. (fn [resolve] (reset! release resolve)))
        sys      (await (system/init
                         {:exporter.browser/pool
                          {:max 1
                           :create-browser (fn []
                                             (let [browser (stub-browser calls)]
                                               (reset! instance browser)
                                               (js/Promise.resolve browser)))}}))
        pool     (:exporter.browser/pool sys)
        state    (unchecked-get pool "__shutdownState")
        result   (browser/exec pool {} (fn [_] (@enter nil) gate))]
    (await entered)
    ;; Exercise the same close path as shutdown while the callback owns the lease.
    ^{:clj-kondo/ignore [:private-call]}
    (await (browser/destroy-instance @instance))
    (t/is (empty? @(:resources state)))
    (t/is (.isBorrowedResource ^js pool @instance))
    (browser/force-close pool)
    (t/is (zero? (.-borrowed ^js pool)))
    (@release :done)
    (t/is (= :done (await result)))
    (await (system/halt sys))
    (t/is (= 1 (count (filter #{:close-browser} @calls))))))

(t/deftest ^:async pool-starts-and-stops-through-the-system
  (try
    (let [calls (atom [])
          sys   (await (system/init (test-config calls)))]
      (t/is (some? (:exporter.browser/pool sys)))
      (t/is (nil? (await (system/halt sys)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async exec-acquires-runs-handle-and-releases
  (try
    (let [calls  (atom [])
          sys    (await (system/init (test-config calls)))
          pool   (:exporter.browser/pool sys)
          seen   (atom nil)
          result (await (browser/exec pool {} (fn [page] (reset! seen page) :handle-result)))]
      (t/is (= :handle-result result))
      (t/is (= :stub-page (.-marker @seen)))
      (t/is (= [:create-browser :new-context :new-page :close-context] @calls))
      (t/is (not (some #{:close-browser} @calls)))
      (t/testing "a second exec reuses the released browser: nothing is created again"
        (await (browser/exec pool {} (fn [_] :again)))
        (t/is (= 1 (count (filter #{:create-browser} @calls)))))
      (await (system/halt sys)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async exec-destroys-the-browser-on-failure
  (try
    (let [calls (atom [])
          sys   (await (system/init (test-config calls)))
          pool  (:exporter.browser/pool sys)]
      (try
        (await (browser/exec pool {} (fn [_] (js/Promise.reject (ex-info "render broke" {})))))
        (t/is false "exec should have rejected when the handle fails")
        (catch :default cause
          (t/is (= "render broke" (ex-message cause)))
          (t/is (some #{:close-browser} @calls))))
      (await (system/halt sys)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async exec-without-pool-fails-fast
  (try
    (await (browser/exec nil {} (fn [_] :never)))
    (t/is false "exec should have rejected without a pool")
    (catch :default cause
      (t/is (= ::browser/not-started (-> cause ex-data :reason))))))

(t/deftest ^:async exec-describes-pool-acquisition-timeouts
  (let [original (gpe/TimeoutError. "ResourceRequest timed out")
        pool #js {:acquire (fn [] (js/Promise.reject original))
                  :size 2 :available 0 :borrowed 2 :pending 3 :max 2
                  :__acquireTimeout 100}
        context {:job-id "job" :file-id "file" :page-id "page" :type :png
                 :token "secret" :share-id "share-secret" :url "https://secret.test"}]
    (try
      (await (browser/exec pool {} (fn [_] nil) context))
      (t/is false "exec should reject on a pool acquisition timeout")
      (catch :default cause
        (t/is (= :timeout (:code (ex-data cause))))
        (t/is (= :browser-pool-acquire (:operation (ex-data cause))))
        (t/is (= (select-keys context [:job-id :file-id :page-id])
                 (select-keys (ex-data cause) [:job-id :file-id :page-id])))
        (t/is (= :png (:export-type (ex-data cause))))
        (t/is (= :internal (:type (ex-data cause))))
        (t/is (= 100 (:timeout-ms (ex-data cause))))
        (t/is (not (contains? (ex-data cause) :token)))
        (t/is (not (contains? (ex-data cause) :share-id)))
        (t/is (not (contains? (ex-data cause) :url)))
        (t/is (= {:size 2 :available 0 :borrowed 2 :pending 3 :max 2}
                 (:pool (ex-data cause))))
        (t/is (identical? original (ex-cause cause)))))))

(t/deftest ^:async exec-preserves-other-acquisition-errors
  (let [original (js/Error. "factory failed")
        pool #js {:acquire (fn [] (js/Promise.reject original))}]
    (try
      (await (browser/exec pool {} (fn [_] nil)))
      (t/is false "exec should reject on an acquisition error")
      (catch :default cause
        (t/is (identical? original cause))))))

(t/deftest ^:async exhausted-pool-reports-configured-timeout
  (let [calls (atom [])
        sys   (await (system/init {:exporter.browser/pool
                                   {:max 1 :acquire-timeout 20
                                    :create-browser (fake-create-browser calls)}}))
        pool  (:exporter.browser/pool sys)
        held  (await (.acquire ^js pool))]
    (try
      (try
        (await (browser/exec pool {} (fn [_] nil)))
        (t/is false "exec should reject when the pool remains exhausted")
        (catch :default cause
          (t/is (= :browser-pool-acquire (:operation (ex-data cause))))
          (t/is (= 20 (:timeout-ms (ex-data cause))))
          (t/is (= 1 (get-in (ex-data cause) [:pool :borrowed])))
          (t/is (= 1 (get-in (ex-data cause) [:pool :max])))
          (t/is (= 1 (get-in (ex-data cause) [:pool :size])))
          (t/is (= 0 (get-in (ex-data cause) [:pool :available])))
          (t/is (number? (get-in (ex-data cause) [:pool :pending])))
          (t/is (nil? (:job-id (ex-data cause))))))
      (finally
        (await (.release ^js pool held))
        (await (system/halt sys))))))

(t/deftest ^:async exec-translates-playwright-timeouts
  (try
    (let [calls (atom [])
          sys   (await (system/init (test-config calls)))
          pool  (:exporter.browser/pool sys)]
      (try
        (await (browser/exec pool {} (fn [_] (js/Promise.reject (gpe/TimeoutError. "timeout exceeded")))))
        (t/is false "exec should have rejected on a playwright timeout")
        (catch :default cause
          (t/is (= :timeout (-> cause ex-data :code)))))
      (await (system/halt sys)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

;; --- PAGE IMAGE PROBE

(defn- harness
  "A page whose `evaluate` runs the probe body in a VM with fake images."
  [urls]
  (let [state ((js* "(urls) => {
    const state = {images: [], frames: 0};
    state.context = {
      document: {querySelectorAll: () => urls.map(src => ({src}))},
      Image: class {
        constructor() { state.images.push(this); }
        set src(value) { this.url = value; }
      },
      requestAnimationFrame: (fn) => { state.frames++; fn(); }
    };
    return state;
  }") urls)
        page #js {:evaluate (fn [callback]
                              (js/Promise.resolve
                               (vm/runInNewContext (str "(" (.toString callback) ")()")
                                                   (.-context state))))}]
    [state page]))

(t/deftest ^:async image-probes-wait-and-flush
  (try
    (let [[state page] (harness #js ["https://example.test/image" "data:image/png;base64,AA"])
          result (browser/wait-for-images page)]
      (t/is (= 1 (alength (.-images state))))
      (t/is (undefined? (.-crossOrigin (aget (.-images state) 0))))
      (t/is (= 0 (.-frames state)))
      ((.-onload (aget (.-images state) 0)))
      (await result)
      (t/is (= 2 (.-frames state))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async empty-and-data-only-pages-flush
  (try
    (let [[state page] (harness #js ["data:image/png;base64,AA"])]
      (await (browser/wait-for-images page))
      (t/is (= 0 (alength (.-images state))))
      (t/is (= 2 (.-frames state))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async image-probe-failures-are-warned-without-sensitive-details
  (let [records (atom [])
        old-emit l/emit-log
        [state page] (harness #js ["https://secret.test/image"])
        stalled #js {:evaluate (fn [_] (js/Promise. (fn [_ _])))}
        broken #js {:evaluate (fn [_] (js/Promise.reject (js/Error. "https://secret.test/token")))}]
    (try
      (set! l/emit-log
            (fn [props cause context logger level _]
              (when (and (= logger "exporter.browser") (= level :warn))
                (swap! records conj {:props (into {} @props)
                                     :cause cause
                                     :context context}))))
      (let [failure (browser/wait-for-images page)]
        ((.-onerror (aget (.-images state) 0)))
        (await failure)
        (await (browser/wait-for-images stalled {:timeout 0}))
        (await (browser/wait-for-images broken))
        (t/is (= #{"wait-for-images failed to load an image; continuing anyway"
                   "wait-for-images timed out; continuing anyway"
                   "wait-for-images evaluation failed; continuing anyway"}
                 (set (map #(get-in % [:props :hint]) @records))))
        (t/is (not-any? #(str/includes? (str %) "secret.test") @records)))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (set! l/emit-log old-emit)))))
