;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.main-test
  "The entry point of the new tree: the namespace loads, and
  start/stop/restart manage the running system."
  (:require
   ["node:events" :as events]
   ["node:os" :as os]
   ["node:path" :as path]
   ["node:process" :as proc]
   [app.common.logging :as l]
   [app.common.transit :as transit]
   [cljs.test :as t :include-macros true]
   [exporter.browser :as browser]
   [exporter.config :as cf]
   [exporter.consumer.api :as api]
   [exporter.consumer.config :as ccfg]
   [exporter.main :as main]
   [exporter.utils.system :as system]
   [exporter.wasm.pool :as wasm.pool]
   [exporter.wasm.scope :as scope]))

(t/deftest new-tree-loads
  (t/testing "exporter.main resolves once required"
    (t/is (some? (find-ns 'exporter.main)))))

(t/deftest entry-logger-allows-info
  (t/testing "the entry point leaves info logging enabled for the new tree"
    (t/is (true? (l/enabled? "exporter.main" :info)))))

(defn- stub-context
  [calls]
  #js {:newPage (fn [] (swap! calls conj :new-page) (js/Promise.resolve #js {}))
       :close   (fn [] (swap! calls conj :close-context) (js/Promise.resolve nil))})

(defn- stub-browser
  [calls]
  #js {:newContext  (fn [_opts]
                      (swap! calls conj :new-context)
                      (js/Promise.resolve (stub-context calls)))
       :isConnected (fn [] true)
       :close       (fn []
                      (swap! calls conj :close-browser)
                      (js/Promise.resolve nil))})

(defn- fake-config
  [calls]
  {:exporter.browser/pool {:max            1
                           :create-browser (fn []
                                             (swap! calls conj :create-browser)
                                             (js/Promise.resolve (stub-browser calls)))}
   :exporter.wasm/pool    {:max           1
                           :min           0
                           :create-worker (fn []
                                            (swap! calls conj :create-worker)
                                            (js/Promise.resolve #js {}))}
   :exporter/renderer     {:exporter.browser/pool (system/ref :exporter.browser/pool)
                           :exporter.wasm/pool    (system/ref :exporter.wasm/pool)
                           :exporter/tmpdir      (system/ref :exporter/tmpdir)
                           :base-uri              "http://internal/"
                           :public-uri            "http://public/"
                           :svgo?                 false}
   :exporter/tmpdir      {:path    (path/join (os/tmpdir) "penpot-exporter-test")
                          :job-ttl 3600}})

(defn- pool-of
  []
  (:exporter.browser/pool @main/system))

(defn- wasm-pool-of
  []
  (:exporter.wasm/pool @main/system))

(defmethod system/init-key :main-test/resource
  [_ {:keys [entered gate calls id halted]}]
  (swap! calls conj [:init id])
  (entered nil)
  (.then gate (fn [_] {:id id :calls calls :halted halted})))

(defmethod system/halt-key :main-test/resource
  [_ {:keys [id calls halted]}]
  (swap! calls conj [:halt id])
  (when halted (halted nil)))

(defmethod system/init-key :main-test/first
  [_ {:keys [calls halt-gate halt-entered force-called]}]
  (swap! calls conj :first-started)
  {:calls calls :halt-gate halt-gate :halt-entered halt-entered :force-called force-called})

(defmethod system/halt-key :main-test/first
  [_ {:keys [calls halt-gate halt-entered]}]
  (swap! calls conj :first-stopped)
  (when halt-entered (halt-entered nil))
  halt-gate)

(defmethod system/force-halt-key :main-test/first
  [_ {:keys [force-called]}]
  (when force-called (force-called nil)))

(defmethod system/init-key :main-test/second
  [_ {:keys [entered gate calls late-halted halt-gate force-called]}]
  (entered nil)
  (.then gate (fn [_] {:calls calls :late-halted late-halted
                       :halt-gate halt-gate :force-called force-called})))

(defmethod system/halt-key :main-test/second
  [_ {:keys [calls late-halted halt-gate]}]
  (swap! calls conj :second-stopped)
  (late-halted nil)
  halt-gate)

(defmethod system/force-halt-key :main-test/second
  [_ {:keys [force-called]}]
  (when force-called (force-called nil)))

(defmethod system/init-key :main-test/fail
  [_ {:keys [error generation destroy]}]
  (when generation
    (reset! generation (api/current-generation)))
  (when destroy
    (set! (.-destroy (api/get-client)) destroy))
  (throw (or error (ex-info "init failed" {}))))

(defmethod system/init-key :main-test/fragile
  [_ {:keys [forced]}]
  {:forced forced})

(defmethod system/halt-key :main-test/fragile
  [_ _]
  (js/Promise.reject (js/Error. "halt failed")))

(defmethod system/force-halt-key :main-test/fragile
  [_ {:keys [forced]}]
  (forced nil))

(defmethod system/init-key :main-test/pool-barrier
  [_ {:keys [pool entered gate]}]
  (-> (.acquire ^js (:pool pool))
      (.then (fn [worker] (.release ^js (:pool pool) worker)))
      (.then (fn [_] (entered nil) gate))))

(defn- deferred
  []
  (let [resolve (atom nil)
        promise (js/Promise. (fn [res] (reset! resolve res)))]
    {:promise promise :resolve @resolve}))

(t/deftest ^:async stop-during-init-halts-the-late-system
  (let [entered (deferred)
        gate    (deferred)
        halted  (deferred)
        calls   (atom [])
        start   (main/start-custom {:main-test/resource {:id :first :calls calls
                                                         :entered (:resolve entered)
                                                         :halted (:resolve halted)
                                                         :gate (:promise gate)}})]
    (await (:promise entered))
    (let [stop (main/stop)]
      ((:resolve gate) nil)
      (t/is (= :cancelled (await start)))
      (t/is (= :stopped (await stop)))
      (await (:promise halted))
      (t/is (= [[:init :first] [:halt :first]] @calls))
      (t/is (nil? @main/system)))))

(t/deftest ^:async concurrent-starts-do-not-overlap
  (let [entered (deferred)
        gate    (deferred)
        calls   (atom [])
        first   (main/start-custom {:main-test/resource {:id :first :calls calls
                                                         :entered (:resolve entered)
                                                         :gate (:promise gate)}})]
    (await (:promise entered))
    (let [second (main/start-custom {:main-test/resource {:id :second :calls calls
                                                          :entered (fn [_] nil)
                                                          :gate (js/Promise.resolve nil)}})]
      (t/is (= [[:init :first]] @calls))
      ((:resolve gate) nil)
      (t/is (= :started (await first)))
      (t/is (= :started (await second)))
      (t/is (= [[:init :first] [:halt :first] [:init :second]] @calls))
      (await (main/stop))
      (t/is (= [:halt :second] (last @calls))))))

(t/deftest ^:async timed-out-stop-cleans-the-system-when-init-eventually-finishes
  (let [entered (deferred)
        gate    (deferred)
        halted  (deferred)
        calls   (atom [])
        start   (main/start-custom {:main-test/resource {:id :late :calls calls
                                                         :entered (:resolve entered)
                                                         :halted (:resolve halted)
                                                         :gate (:promise gate)}})]
    (await (:promise entered))
    (t/is (= :stopped (await (main/stop {:timeout-ms 0}))))
    (t/is (nil? @main/system))
    ((:resolve gate) nil)
    (t/is (= :cancelled (await start)))
    (await (:promise halted))
    (t/is (= [[:init :late] [:halt :late]] @calls))
    (t/is (nil? @main/system))))

(t/deftest ^:async stop-cancels-partial-init-and-allows-a-later-start
  (let [entered     (deferred)
        gate        (deferred)
        late-halted (deferred)
        calls       (atom [])
        start       (main/start-custom
                     {:main-test/first {:calls calls}
                      :main-test/second {:calls calls
                                         :dep (system/ref :main-test/first)
                                         :entered (:resolve entered)
                                         :gate (:promise gate)
                                         :late-halted (:resolve late-halted)}})]
    (await (:promise entered))
    (t/is (= :stopped (await (main/stop))))
    (t/is (= :cancelled (await start)))
    (t/is (= [:first-started :first-stopped] @calls))
    (t/is (= :started (await (main/start-custom
                              {:main-test/first {:calls calls}}))))
    (t/is (= [:first-started :first-stopped :first-started] @calls))
    ((:resolve gate) nil)
    (await (:promise late-halted))
    (t/is (= 1 (count (filter #{:second-stopped} @calls))))
    (t/is (= 1 (count (filter #{:first-stopped} @calls))))
    (await (main/stop))
    (t/is (= 2 (count (filter #{:first-stopped} @calls))))))

(t/deftest ^:async blocked-partial-cleanup-does-not-block-a-later-start
  (let [entered     (deferred)
        gate        (deferred)
        halt-gate   (deferred)
        late-halted (deferred)
        calls       (atom [])
        start       (main/start-custom
                     {:main-test/first {:calls calls :halt-gate (:promise halt-gate)}
                      :main-test/second {:calls calls
                                         :dep (system/ref :main-test/first)
                                         :entered (:resolve entered)
                                         :gate (:promise gate)
                                         :late-halted (:resolve late-halted)}})]
    (await (:promise entered))
    (t/is (= :stopped (await (main/stop {:timeout-ms 0}))))
    (t/is (= :cancelled (await start)))
    (t/is (= [:first-started :first-stopped] @calls))
    (t/is (= :started (await (main/start-custom {:main-test/first {:calls calls}}))))
    ((:resolve halt-gate) nil)
    ((:resolve gate) nil)
    (await (:promise late-halted))
    (t/is (= 1 (count (filter #{:first-stopped} @calls))))
    (await (main/stop))
    (t/is (= 2 (count (filter #{:first-stopped} @calls))))))

(t/deftest ^:async failed-init-with-blocked-cleanup-respects-stop-deadline
  (let [halt-entered (deferred)
        halt-gate    (deferred)
        generation   (atom nil)
        original     (js/Error. "original init failure")
        calls        (atom [])
        start        (main/start-custom
                      {:main-test/first {:calls calls :halt-gate (:promise halt-gate)
                                         :halt-entered (:resolve halt-entered)}
                       :main-test/fail {:dep (system/ref :main-test/first)
                                        :generation generation :error original}})
        observed     (.catch start identity)]
    (await (:promise halt-entered))
    (t/is (false? (api/generation-open? @generation)))
    (t/is (nil? @main/system))
    (t/is (= :stopped (await (main/stop {:timeout-ms 0}))))
    (let [cause (await observed)]
      (t/is (= ::system/init-failed (:reason (ex-data cause))))
      (t/is (identical? original (ex-cause cause))))
    (t/is (= :started (await (main/start-custom {:main-test/first {:calls calls}}))))
    (let [new-generation (api/current-generation)]
      ((:resolve halt-gate) nil)
      (await (js/Promise.resolve nil))
      (t/is (api/generation-open? new-generation)))
    (await (main/stop))
    (t/is (= 2 (count (filter #{:first-stopped} @calls))))))

(t/deftest ^:async failed-init-retires-client-and-preserves-original-error
  (let [generation (atom nil)
        original   (js/Error. "original init failure")
        calls      (atom [])
        cause      (await (.catch (main/start-custom
                                   {:main-test/first {:calls calls}
                                    :main-test/fail {:dep (system/ref :main-test/first)
                                                     :generation generation :error original}})
                                  identity))]
    (t/is (= ::system/init-failed (:reason (ex-data cause))))
    (t/is (identical? original (ex-cause cause)))
    (t/is (false? (api/generation-open? @generation)))
    (t/is (nil? @main/system))
    (t/is (= [:first-started :first-stopped] @calls))))

(t/deftest ^:async failed-init-observes-client-destroy-rejection
  (let [generation (atom nil)
        original   (js/Error. "original init failure")
        called     (atom 0)
        cause      (await (.catch (main/start-custom
                                   {:main-test/fail {:generation generation
                                                     :error original
                                                     :destroy (fn []
                                                                (swap! called inc)
                                                                (js/Promise.reject (js/Error. "destroy failed")))}})
                                  identity))]
    (t/is (= ::system/init-failed (:reason (ex-data cause))))
    (t/is (identical? original (ex-cause cause)))
    (t/is (false? (api/generation-open? @generation)))
    (t/is (= 1 @called))
    (t/is (nil? @main/system))))

(t/deftest ^:async failed-init-preserves-error-when-partial-halt-fails
  (let [generation (atom nil)
        original   (js/Error. "original init failure")
        forced     (deferred)
        cause      (await (.catch (main/start-custom
                                   {:main-test/fragile {:forced (:resolve forced)}
                                    :main-test/fail {:dep (system/ref :main-test/fragile)
                                                     :generation generation :error original}})
                                  identity))]
    (await (:promise forced))
    (t/is (= ::system/init-failed (:reason (ex-data cause))))
    (t/is (identical? original (ex-cause cause)))
    (t/is (false? (api/generation-open? @generation)))
    (t/is (nil? @main/system))))

(t/deftest ^:async invalid-config-retires-client
  (let [cause (await (.catch (main/start-custom {:invalid {}}) identity))
        generation (api/current-generation)]
    (t/is (= ::system/invalid-config (:reason (ex-data cause))))
    (t/is (false? (api/generation-open? generation)))
    (t/is (nil? @main/system))))

(t/deftest ^:async late-failed-partial-halt-does-not-retire-restart-client
  (let [halt-entered (deferred)
        forced       (deferred)
        forces       (atom 0)
        reject-halt  (atom nil)
        halt-gate    (js/Promise. (fn [_ reject] (reset! reject-halt reject)))
        calls        (atom [])
        start        (main/start-custom
                      {:main-test/first {:calls calls :halt-gate halt-gate
                                         :halt-entered (:resolve halt-entered)
                                         :force-called (fn [_]
                                                         (when (= 2 (swap! forces inc))
                                                           ((:resolve forced) nil)))}
                       :main-test/fail {:dep (system/ref :main-test/first)}})
        observed     (.catch start identity)]
    (await (:promise halt-entered))
    (t/is (= :stopped (await (main/stop {:timeout-ms 0}))))
    (t/is (= ::system/init-failed (:reason (ex-data (await observed)))))
    (t/is (= :started (await (main/start-custom {:main-test/first {:calls calls}}))))
    (let [generation (api/current-generation)]
      (@reject-halt (js/Error. "late halt failure"))
      (await (:promise forced))
      (t/is (api/generation-open? generation)))
    (await (main/stop))))

(t/deftest ^:async cancelled-init-forces-a-component-whose-halt-fails
  (let [forced  (deferred)
        entered (deferred)
        gate    (deferred)
        start   (main/start-custom
                 {:main-test/fragile {:forced (:resolve forced)}
                  :main-test/second {:dep (system/ref :main-test/fragile)
                                     :entered (:resolve entered)
                                     :gate (:promise gate)
                                     :calls (atom [])
                                     :late-halted (fn [_] nil)}})]
    (await (:promise entered))
    (t/is (= :stopped (await (main/stop))))
    (t/is (= :cancelled (await start)))
    (await (:promise forced))
    (t/is (nil? @main/system))))

(t/deftest ^:async cancelled-init-retries-a-wasm-worker-after-halt-fails
  (let [entered (deferred)
        gate    (deferred)
        forced  (deferred)
        calls   (atom 0)
        worker  #js {:terminate (fn []
                                  (if (<= (swap! calls inc) 2)
                                    (js/Promise.reject (js/Error. "termination failed"))
                                    (do ((:resolve forced) nil)
                                        (js/Promise.resolve 0))))}
        start   (main/start-custom
                 {:exporter.wasm/pool {:max 1 :min 0
                                       :create-worker (fn [] (js/Promise.resolve worker))}
                  :main-test/pool-barrier {:pool (system/ref :exporter.wasm/pool)
                                           :entered (:resolve entered)
                                           :gate (:promise gate)}})]
    (await (:promise entered))
    (t/is (= :stopped (await (main/stop))))
    (t/is (= :cancelled (await start)))
    (await (:promise forced))
    (t/is (= 3 @calls))))

(t/deftest ^:async late-component-blocked-in-halt-is-forced-without-touching-new-generation
  (let [entered     (deferred)
        gate        (deferred)
        late-halted (deferred)
        force-called (deferred)
        halt-gate   (deferred)
        calls       (atom [])
        start       (main/start-custom
                     {:main-test/first {:calls calls}
                      :main-test/second {:calls calls
                                         :dep (system/ref :main-test/first)
                                         :entered (:resolve entered)
                                         :gate (:promise gate)
                                         :late-halted (:resolve late-halted)
                                         :force-called (:resolve force-called)
                                         :halt-gate (:promise halt-gate)}})]
    (await (:promise entered))
    (t/is (= :stopped (await (main/stop {:timeout-ms 0}))))
    (t/is (= :cancelled (await start)))
    (t/is (= :started (await (main/start-custom {:main-test/first {:calls calls}}))))
    (let [generation (api/current-generation)]
      ((:resolve gate) nil)
      (await (:promise late-halted))
      (await (:promise force-called))
      (t/is (api/generation-open? generation))
      (t/is (= 1 (count (filter #{:second-stopped} @calls)))))
    ((:resolve halt-gate) nil)
    (await (main/stop))))

(t/deftest ^:async late-component-with-rejected-halt-is-forced-before-deadline
  (let [entered      (deferred)
        gate         (deferred)
        late-halted  (deferred)
        force-called (deferred)
        reject-halt  (atom nil)
        failed-halt  (js/Promise. (fn [_ reject] (reset! reject-halt reject)))
        calls        (atom [])
        start        (main/start-custom
                      {:main-test/first {:calls calls}
                       :main-test/second {:calls calls
                                          :dep (system/ref :main-test/first)
                                          :entered (:resolve entered)
                                          :gate (:promise gate)
                                          :late-halted (:resolve late-halted)
                                          :force-called (:resolve force-called)
                                          :halt-gate failed-halt}})]
    (await (:promise entered))
    (t/is (= :stopped (await (main/stop))))
    (t/is (= :cancelled (await start)))
    (t/is (= :started (await (main/start-custom {:main-test/first {:calls calls}}))))
    (let [generation (api/current-generation)]
      ((:resolve gate) nil)
      (await (:promise late-halted))
      (@reject-halt (js/Error. "late halt failed"))
      (await (:promise force-called))
      (t/is (api/generation-open? generation))
      (t/is (= 1 (count (filter #{:second-stopped} @calls)))))
    (await (main/stop))))

(t/deftest ^:async install-process-handlers-registers-handlers
  (try
    (let [listeners (fn [event] (.listenerCount proc/default event))
          current   (fn [] (mapv listeners ["uncaughtException" "SIGTERM" "SIGINT"]))
          before    (current)]
      (main/install-process-handlers)
      (t/is (= (mapv inc before) (current)))
      (t/testing "a second install adds nothing: reloads must not pile listeners"
        (main/install-process-handlers)
        (t/is (= (mapv inc before) (current)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async hot-reload-stop-halts-through-done
  (try
    (let [calls (atom [])]
      (await (main/start-custom (fake-config calls)))
      (await (browser/exec (pool-of) {} (fn [_] :ok)))
      (let [stopped (js/Promise. (fn [resolve _] (main/on-before-load (fn [] (resolve :done)))))]
        (t/is (= :done (await stopped))))
      (t/is (nil? @main/system))
      (t/is (some #{:close-browser} @calls))
      (t/is (= :stopped (await (main/stop)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest system-config-is-built-at-start-not-at-load
  ;; The wiring reads the knobs when it is built, so a reboot picks up
  ;; configuration changes without reloading namespaces: with a def
  ;; this test would see the load-time values instead.
  (with-redefs [ccfg/concurrency (fn ([] 7) ([_] 7))]
    (t/is (= {:max 7}
             (:exporter.browser/pool (main/system-config))))
    (t/is (= 7 (:concurrency (:exporter.consumer/worker (main/system-config)))))))

(t/deftest production-wiring-declares-both-pools
  (t/testing "the wiring names the browser and the wasm pools, sized to the worker concurrency"
    (t/is (= {:max (ccfg/concurrency)}
             (:exporter.browser/pool (main/system-config))))
    (t/testing "and the wasm pool carries the knobs operators keep warm"
      (t/is (= {:max          (ccfg/concurrency)
                :min          (cf/get :wasm-worker-pool-min)
                :idle-timeout (* 1000 (cf/get :wasm-worker-idle-timeout))}
               (:exporter.wasm/pool (main/system-config))))))
  (t/testing "the renderer owns the render config, pools by ref"
    (let [renderer (:exporter/renderer (main/system-config))]
      (t/is (= {:exporter.browser/pool (system/ref :exporter.browser/pool)
                :exporter.wasm/pool    (system/ref :exporter.wasm/pool)}
               (select-keys renderer
                            [:exporter.browser/pool :exporter.wasm/pool])))
      (t/is (= (cf/get-internal-uri) (:base-uri renderer)))
      (t/is (= (cf/get :public-uri) (:public-uri renderer)))
      (t/is (= (cf/get :wasm-worker-image-cache-size) (:image-cache-size renderer)))))
  (t/testing "the queue consumer names the renderer it renders through"
    (let [worker (:exporter.consumer/worker (main/system-config))]
      (t/is (= (ccfg/concurrency) (:concurrency worker)))
      (t/is (= (ccfg/queue-key) (:queue-key worker)))
      (t/is (= (system/ref :exporter/renderer) (:renderer worker)))
      (t/is (= (system/ref :exporter/tmpdir) (:exporter/tmpdir worker)))))
  (t/testing "the temp area is wired from the environment"
    (t/is (= {:path    (cf/get :tempdir)
              :job-ttl (cf/get :exporter-job-ttl 3600)}
             (:exporter/tmpdir (main/system-config))))))

;; NOTE: no test boots the production wiring: the wasm pool warms one
;; worker eagerly (min 1), and in this process the worker script would
;; be the test bundle itself. The hook path stays covered through the
;; fake configs below; the production map above is data, asserted
;; without booting it.

(t/deftest ^:async start-boots-and-stop-halts
  (try
    (let [calls (atom [])]
      (t/is (= :started (await (main/start-custom (fake-config calls)))))
      (t/is (some? (pool-of)))
      (t/testing "the renderer boots as a render fn over the resolved pools"
        (t/is (fn? (:exporter/renderer @main/system))))
      (t/testing "the temp area boots before anything that writes to it"
        (t/is (= (path/join (os/tmpdir) "penpot-exporter-test")
                 (:exporter/tmpdir @main/system))))
      (t/testing "the wasm pool rides the same lifecycle"
        (t/is (some? (:pool (wasm-pool-of))))
        (t/is (= 300000 (:timeout-ms (wasm-pool-of)))))
      (await (browser/exec (pool-of) {} (fn [_] :ok)))
      (t/is (= :stopped (await (main/stop))))
      (t/is (nil? @main/system))
      (t/is (some #{:close-browser} @calls)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async restart-reboots-the-same-config
  (try
    (let [calls (atom [])]
      (await (main/start-custom (fake-config calls)))
      (await (browser/exec (pool-of) {} (fn [_] :ok)))
      (t/is (= :restarted (await (main/restart))))
      (t/is (some #{:close-browser} @calls))
      (t/is (= :ok (await (browser/exec (pool-of) {} (fn [_] :ok)))))
      (t/is (= 2 (count (filter #{:create-browser} @calls))))
      (await (main/stop)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async second-start-replaces-the-running-system
  (try
    (let [calls (atom [])]
      (await (main/start-custom (fake-config calls)))
      (await (browser/exec (pool-of) {} (fn [_] :ok)))
      (t/is (= :started (await (main/start-custom (fake-config calls)))))
      (t/is (some #{:close-browser} @calls))
      (t/is (= :ok (await (browser/exec (pool-of) {} (fn [_] :ok)))))
      (await (main/stop)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async shutdown-halts-the-system-then-exits
  (try
    (let [calls  (atom [])
          exited (atom nil)]
      (try
        (await (main/start-custom (fake-config calls)))
        (await (browser/exec (pool-of) {} (fn [_] :ok)))
        (await (main/shutdown (fn [code] (reset! exited code))))
        (t/is (= 0 @exited))
        (t/is (nil? @main/system))
        (t/is (some #{:close-browser} @calls))
        (catch :default cause
          (throw cause))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async stop-forces-a-borrowed-browser-after-the-deadline
  (let [calls (atom [])]
    (await (main/start-custom (fake-config calls)))
    (let [pool    (pool-of)
          browser (await (.acquire ^js pool))
          stopped (main/stop {:timeout-ms 0})]
      (t/is (= :stopped (await stopped)))
      (t/is (nil? @main/system))
      (t/is (= 1 (count (filter #{:close-browser} @calls))))
      (t/is (some? browser)))))

(t/deftest ^:async stop-forces-all-blocked-resources-with-one-deadline
  (let [calls  (atom [])
        never  (js/Promise. (fn [_ _]))
        conn   #js {:blpop (fn [_ _] never)
                    :quit (fn [] never)
                    :disconnect (fn [] (swap! calls conj :disconnect))}
        wasm   (events/EventEmitter.)
        _      (unchecked-set wasm "terminate"
                              (fn []
                                (swap! calls conj :terminate-worker)
                                (.emit wasm "exit" 1)
                                (js/Promise.resolve 1)))
        config (-> (fake-config calls)
                   (assoc-in [:exporter.wasm/pool :create-worker]
                             (fn [] (js/Promise.resolve wasm)))
                   (assoc :exporter.consumer/worker
                          {:renderer (system/ref :exporter/renderer)
                           :exporter/tmpdir (system/ref :exporter/tmpdir)
                           :concurrency 1 :queue-key "test"
                           :connect (constantly conn)}))]
    (await (main/start-custom config))
    (await (.acquire ^js (pool-of)))
    (await (.acquire ^js (:pool (wasm-pool-of))))
    (t/is (= :stopped (await (main/stop {:timeout-ms 0}))))
    (t/is (= 1 (count (filter #{:disconnect} @calls))))
    (t/is (= 1 (count (filter #{:terminate-worker} @calls))))
    (t/is (= 1 (count (filter #{:close-browser} @calls))))))

(t/deftest ^:async forced-stop-retires-active-leases-before-restart
  (let [calls           (atom [])
        browser-entered (deferred)
        browser-gate    (deferred)
        wasm-entered    (deferred)
        wasm-gate       (deferred)
        posted          (deferred)
        interval        (atom nil)
        original-timer  (.-setInterval js/globalThis)
        workers         (atom [])
        create-worker   (fn []
                          (let [worker (events/EventEmitter.)]
                            (unchecked-set worker "postMessage" (fn [_] ((:resolve posted) nil)))
                            (unchecked-set worker "terminate"
                                           (fn []
                                             (.emit worker "exit" 1)
                                             (js/Promise.resolve 1)))
                            (swap! workers conj worker)
                            (js/Promise.resolve worker)))
        config          (assoc-in (fake-config calls)
                                  [:exporter.wasm/pool :create-worker] create-worker)
        browser-result  (atom nil)
        wasm-result     (atom nil)
        runs            (atom [])]
    (set! (.-setInterval js/globalThis)
          (fn [f ms]
            (let [id (original-timer f ms)]
              (reset! interval id)
              id)))
    (try
      (await (main/start-custom config))
      (let [old-browser (pool-of)
            old-wasm    (wasm-pool-of)
            browser-run (browser/exec old-browser {}
                                      (fn [_]
                                        ((:resolve browser-entered) nil)
                                        (:promise browser-gate)))
            wasm-run    (scope/run {:exporter.wasm/pool old-wasm
                                    :exporter.renderer/check-cancelled (fn [] nil)
                                    :exporter.renderer/on-object
                                    (fn [_]
                                      ((:resolve wasm-entered) nil)
                                      (:promise wasm-gate))}
                                   (fn [render] (render {:type :png :objects [{:id "o1"}]})))]
        (reset! runs [browser-run wasm-run])
        (.then browser-run #(reset! browser-result [:resolved %])
               #(reset! browser-result [:rejected %]))
        (.then wasm-run #(reset! wasm-result [:resolved %])
               #(reset! wasm-result [:rejected %]))
        (await (:promise browser-entered))
        (await (:promise posted))
        (let [worker (first @workers)]
          (.emit worker "message" #js {:type "object" :payload (transit/encode-str {:id "o1"})})
          (.emit worker "message" #js {:type "done"}))
        (await (:promise wasm-entered))
        (t/is (= :stopped (await (main/stop {:timeout-ms 0}))))
        (t/is (true? (unchecked-get @interval "_destroyed")))
        (t/is (nil? @browser-result))
        (t/is (nil? @wasm-result))
        (t/is (zero? (.-borrowed ^js old-browser)))
        (t/is (zero? (.-borrowed ^js (:pool old-wasm))))
        (t/is (= :started (await (main/start-custom config))))
        (let [new-browser (pool-of)
              new-wasm    (wasm-pool-of)]
          (t/is (not (identical? old-browser new-browser)))
          (t/is (not (identical? old-wasm new-wasm)))
          (t/is (= :ok (await (browser/exec new-browser {} (fn [_] :ok)))))
          (t/is (= :ok (await (wasm.pool/run {:exporter.wasm/pool new-wasm} (fn [_] :ok)))))
          ((:resolve browser-gate) :old-browser)
          ((:resolve wasm-gate) nil)
          (t/is (= :old-browser (await browser-run)))
          (let [cause (await (.catch wasm-run identity))]
            (t/is (= :worker-forced (:code (ex-data cause)))))
          (t/is (= :ok (await (browser/exec new-browser {} (fn [_] :ok)))))
          (t/is (= :ok (await (wasm.pool/run {:exporter.wasm/pool new-wasm} (fn [_] :ok)))))
          (t/is (zero? (.-borrowed ^js new-browser)))
          (t/is (zero? (.-borrowed ^js (:pool new-wasm))))))
      (finally
        ((:resolve browser-gate) nil)
        ((:resolve wasm-gate) nil)
        (set! (.-setInterval js/globalThis) original-timer)
        (await (main/stop {:timeout-ms 0}))
        (await (js/Promise.allSettled (clj->js @runs)))))))

(t/deftest ^:async failed-second-connect-retires-original-agent-before-restart
  (let [pop          (deferred)
        opens        (atom 0)
        disconnects  (atom 0)
        generation   (atom nil)
        agent        (atom nil)
        failure      (js/Error. "second connection failed")
        conn         #js {:blpop (fn [_ _] (:promise pop))
                          :disconnect (fn [] (swap! disconnects inc) ((:resolve pop) nil))}
        config       {:exporter.consumer/worker
                      {:concurrency 2 :queue-key "test"
                       :connect (fn []
                                  (if (= 1 (swap! opens inc))
                                    (do (reset! generation (api/current-generation))
                                        (reset! agent (api/get-client))
                                        conn)
                                    (throw failure)))}}
        new-pop      (deferred)
        new-entered  (deferred)
        new-conn     #js {:blpop (fn [_ _] ((:resolve new-entered) nil) (:promise new-pop))
                          :disconnect (fn [] ((:resolve new-pop) nil))
                          :quit (fn [] ((:resolve new-pop) nil) (js/Promise.resolve nil))}]
    (try
      (let [cause (await (.catch (main/start-custom config) identity))]
        (t/is (= ::system/init-failed (:reason (ex-data cause))))
        (t/is (identical? failure (ex-cause cause)))
        (t/is (= 1 @disconnects))
        (t/is (identical? @generation (api/client-generation @agent)))
        (t/is (false? (api/generation-open? @generation)))
        (t/is (nil? @main/system)))
      (t/is (= :started
               (await (main/start-custom
                       {:exporter.consumer/worker
                        {:concurrency 1 :queue-key "test" :connect (constantly new-conn)}}))))
      (await (:promise new-entered))
      (let [new-generation (api/current-generation)
            handle (:exporter.consumer/worker @main/system)]
        (t/is (not (identical? @generation new-generation)))
        (t/is (api/generation-open? new-generation))
        (t/is @(:running handle))
        (t/is (identical? new-generation (api/client-generation (api/get-client)))))
      (finally
        ((:resolve pop) nil)
        ((:resolve new-pop) nil)
        (await (main/stop {:timeout-ms 0}))))))
