;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.main
  "Entry point of the new exporter tree, modeled on the backend's
  `app.main`: a `system-config` map wired with refs, and `start`,
  `stop` and `restart` managing the running system.

  Render workers run this same bundle, so the thread decides what gets
  booted: one render worker (`exporter.wasm.worker`, owning the
  headless module), or the system of the main thread. Without the guard a
  warmed pool worker would boot pools and pollers of its own and never
  post its `ready` handshake."
  (:require
   ["node:process" :as proc]
   ["node:worker_threads" :as wt]
   [app.common.logging :as l]
   [exporter.browser :as browser]
   [exporter.config :as cf]
   [exporter.consumer :as-alias consumer]
   [exporter.consumer.api :as api]
   [exporter.consumer.config :as ccfg]
   [exporter.consumer.worker :as worker]
   [exporter.shell :as shell]
   [exporter.tmpdir]
   [exporter.utils.system :as system]
   [exporter.wasm :as-alias wasm]
   [exporter.wasm.pool :as wasm.pool]
   [exporter.wasm.worker :as wasm.worker]))

(l/setup! {:exporter :info})

(defn system-config
  "The production wiring, built at every call so a reboot picks up
  configuration changes without reloading namespaces. Env-derived
  values are read here, at the wiring layer; the components themselves
  take plain data. The render service owns the render config (pools by
  ref plus the static config); the worker only names the renderer it
  renders through."
  []
  {::browser/pool
   {:max (ccfg/concurrency)}

   ::wasm/pool
   {:max          (ccfg/concurrency)
    :min          (cf/get :wasm-worker-pool-min)
    ;; the knob is in seconds, the pool wants milliseconds
    :idle-timeout (* 1000 (cf/get :wasm-worker-idle-timeout))}

   :exporter/tmpdir
   {:path    (cf/get :tempdir)
    :job-ttl (cf/get :exporter-job-ttl 3600)}

   :exporter/renderer
   {::browser/pool  (system/ref :exporter.browser/pool)
    ::wasm/pool     (system/ref :exporter.wasm/pool)
    :exporter/tmpdir (system/ref :exporter/tmpdir)
    :base-uri       (cf/get-internal-uri)
    :public-uri     (cf/get :public-uri)
    :image-cache-size (cf/get :wasm-worker-image-cache-size)
    :svgo?          (contains? cf/flags :exporter-svgo)}

   ::consumer/worker
   {:renderer       (system/ref :exporter/renderer)
    :exporter/tmpdir (system/ref :exporter/tmpdir)
    :concurrency    (ccfg/concurrency)
    :queue-key      (ccfg/queue-key)}})

;; The running system map, or nil when nothing is started.
;; Counterpart of the backend's `app.system/system` var.
(defonce system
  (atom nil))

;; The config the running system booted with. `restart` reboots it,
;; so tests can cycle a fake config without touching production.
(defonce ^:private config-used
  (atom nil))

(defonce ^:private exiting (atom nil))

(defonce ^:private lifecycle-tail (atom (js/Promise.resolve nil)))
(defonce ^:private stop-epoch (atom 0))
(defonce ^:private initializing (atom nil))

(declare stop stop-current stop-system ignore-failure force-system monitor-late)

(defn- enqueue-lifecycle
  [operation]
  (let [result (.then @lifecycle-tail (fn [_] (operation)) (fn [_] (operation)))]
    (reset! lifecycle-tail (.then result (fn [_] nil) (fn [_] nil)))
    result))

(defn- ^:async boot-system
  [config epoch]
  (await (stop-current 30000))
  (if (not= epoch @stop-epoch)
    :cancelled
    (do
      (api/open-generation)
      (reset! exiting nil)
      (reset! config-used config)
      (let [controller (js/AbortController.)
            cleanup    (js/AbortController.)
            client     (api/get-client)
            state      {:controller controller :cleanup cleanup
                        :client client :partial (atom nil) :deadline (atom nil)}]
        (reset! initializing state)
        (try
          (let [sys (await (system/init config (keys config)
                                        {:signal (.-signal controller)
                                         :cleanup-signal (.-signal cleanup)
                                         :on-partial #(reset! (:partial state) %)
                                         :on-init-failure (fn [_]
                                                            (ignore-failure #(api/destroy-client client)))
                                         :on-cleanup-failure (fn [partial _]
                                                               (force-system partial client))
                                         :on-late #(monitor-late state %1 %2 %3)}))]
            (if (not= epoch @stop-epoch)
              (do (await (stop-system sys 0)) :cancelled)
              (do (reset! system sys) :started)))
          (catch :default cause
            (if (= ::system/init-cancelled (:reason (ex-data cause)))
              (do
                (ignore-failure #(api/destroy-client client))
                :cancelled)
              (do
                (when (api/generation-open? (api/client-generation client))
                  (ignore-failure #(api/destroy-client client)))
                (throw cause))))
          (finally
            (compare-and-set! initializing state nil)))))))

(defn start-custom
  "Boot the given config, halting the running system first, like the
  backend's `start-custom`. Resolves to `:started`."
  [config]
  (let [epoch @stop-epoch]
    (enqueue-lifecycle #(boot-system config epoch))))

(declare shutdown)

;; Install-once guard: `start` runs on every hot reload, and piling
;; process listeners would end in MaxListenersExceeded warnings.
(defonce ^:private handlers-installed? (atom false))

(defn install-process-handlers
  "Register the process-level handlers: log uncaught exceptions instead
  of dying silently, and drain on SIGTERM/SIGINT. Signals only reach the
  main thread; exiting in a render worker would take down that worker
  rather than the process. Runs on `start`, never on namespace load,
  and only the first call takes effect."
  []
  (when (compare-and-set! handlers-installed? false true)
    (.on proc/default "uncaughtException"
         (fn [cause]
           (js/console.error cause)))
    (when ^boolean wt/isMainThread
      (.on proc/default "SIGTERM" (fn [] (shutdown)))
      (.on proc/default "SIGINT" (fn [] (shutdown))))))

(defn ^:async start
  "Boot the production wiring. Resolves to `:started`. On a render
  worker thread boots the render worker instead: it runs this same
  bundle and owns no pools or pollers."
  []
  (install-process-handlers)
  (if ^boolean wt/isMainThread
    (do
      (l/info :msg "starting exporter"
              :workers (ccfg/concurrency)
              :version (:full cf/version))
      (await (start-custom (system-config))))
    (do
      (wasm.worker/main)
      :started)))

(defonce ^:private stopping (atom nil))
(defonce ^:private stopping-instance (atom nil))

(defn- ignore-failure
  [f]
  (try
    (let [result (f)]
      (when (some? result)
        (.catch (js/Promise.resolve result)
                (fn [cause] (l/warn :hint "forced cleanup failed" :cause cause)))))
    (catch :default cause
      (l/warn :hint "forced cleanup failed" :cause cause))))

(defmethod system/force-halt-key :exporter.consumer/worker
  [_ handle]
  (ignore-failure #(worker/stop handle))
  (ignore-failure #(worker/force-disconnect handle)))

(defmethod system/force-halt-key :exporter.browser/pool
  [_ pool]
  (browser/force-close pool))

(defmethod system/force-halt-key :exporter.wasm/pool
  [_ pool]
  (wasm.pool/force-close pool))

(defn- force-system
  [sys client]
  (when-let [instance (:exporter.consumer/worker sys)]
    (ignore-failure #(system/force-halt-key :exporter.consumer/worker instance)))
  (when-let [instance (:exporter.browser/pool sys)]
    (ignore-failure #(system/force-halt-key :exporter.browser/pool instance)))
  (when-let [instance (:exporter.wasm/pool sys)]
    (ignore-failure #(system/force-halt-key :exporter.wasm/pool instance)))
  (doseq [[k instance] (dissoc sys :exporter.consumer/worker :exporter.browser/pool :exporter.wasm/pool)]
    (ignore-failure #(system/force-halt-key k instance)))
  (ignore-failure #(api/destroy-client client))
  (ignore-failure #(shell/terminate-processes (api/client-generation client))))

(defn- monitor-late
  [{:keys [deadline client]} k instance halt]
  (let [forced   (atom false)
        timer    (atom nil)
        force    (fn []
                   (when (compare-and-set! forced false true)
                     (force-system {k instance} client)))
        remaining (max 0 (- (or @deadline (.now js/performance)) (.now js/performance)))]
    (.then halt
           (fn [_] (js/clearTimeout @timer))
           (fn [cause]
             (js/clearTimeout @timer)
             (l/warn :hint "late component halt failed" :key k :cause cause)
             (force)))
    (if (zero? remaining)
      (force)
      (reset! timer (js/setTimeout force remaining)))))

(defn- ^:async stop-system
  [sys timeout-ms]
  (let [client  (api/get-client)
        instance {:system sys :client client}
        timer   (atom nil)
        expired (js/Promise. (fn [resolve]
                               (reset! timer (js/setTimeout #(resolve :expired) timeout-ms))))
        halt    ((^:async fn []
                   (await (system/halt sys))
                   (await (api/close-client client))
                   :completed))]
    (reset! stopping-instance instance)
    (try
      (let [result (await (js/Promise.race #js [halt expired]))]
        (when (= :expired result)
          (l/warn :hint "shutdown deadline expired")
          (force-system sys client))
        :stopped)
      (catch :default cause
        (force-system sys client)
        (throw cause))
      (finally
        (js/clearTimeout @timer)
        (compare-and-set! stopping-instance instance nil)
        (compare-and-set! system sys nil)))))

(defn- ^:async stop-current
  [timeout-ms]
  (when-let [sys @system]
    (await (stop-system sys timeout-ms)))
  :stopped)

(defn- ^:async wait-for-stop
  [work timeout-ms]
  (let [timer   (atom nil)
        expired (js/Promise. (fn [resolve]
                               (reset! timer
                                       (js/setTimeout
                                        (fn []
                                          (when-let [{sys :system client :client} @stopping-instance]
                                            (force-system sys client)
                                            (compare-and-set! system sys nil))
                                          (when-let [{:keys [partial client cleanup]} @initializing]
                                            (force-system @partial client)
                                            (.abort ^js cleanup))
                                          (resolve :stopped))
                                        timeout-ms))))]
    (try
      (await (js/Promise.race #js [work expired]))
      (finally
        (js/clearTimeout @timer)))))

(defn stop
  "Halt the running system within one total timeout without exiting."
  ([] (stop nil))
  ([{:keys [timeout-ms] :or {timeout-ms 30000}}]
   (or @stopping
       (let [deadline (+ (.now js/performance) timeout-ms)
             _        (do
                        (swap! stop-epoch inc)
                        (when-let [state @initializing]
                          (reset! (:deadline state) deadline)
                          (.abort ^js (:controller state))))
             work     (enqueue-lifecycle
                       #(stop-current (max 0 (- deadline (.now js/performance)))))
             result   (.finally (wait-for-stop work timeout-ms)
                                (fn [] (reset! stopping nil)))]
         (reset! stopping result)
         result))))

(defn shutdown
  "Graceful shutdown: halt the running system (the worker stops
  intake first, in-flight runs drain within their grace period, then
  the pools halt in reverse dependency order) and exit. A halt
  failure still exits, so a deploy never leaves the process behind.
  `exit` is a seam for the tests, which cannot stub the process."
  ([] (shutdown proc/exit))
  ([exit]
   (or @exiting
       (let [result ((^:async fn []
                       (try
                         (await (stop))
                         (catch :default cause
                           (l/warn :hint "graceful shutdown halt failed" :cause cause)))
                       (exit 0)))]
         (reset! exiting result)
         result))))

(defn restart
  "Halt and reboot whatever config is running (or the production
  wiring when nothing ever started). Resolves to `:restarted`."
  []
  (let [epoch @stop-epoch]
    (enqueue-lifecycle
     (^:async fn []
       (let [result (await (boot-system (or @config-used (system-config)) epoch))]
         (if (= :cancelled result) :cancelled :restarted))))))

(defn ^:dev/before-load-async on-before-load
  "Hot reload hook: halt the running system before shadow swaps the
  code. `done` always runs, so a halt failure is logged, never a
  stuck reload."
  [done]
  (-> (stop)
      (.then (fn [_] (done)))
      (.catch (fn [cause]
                (l/warn :hint "hot reload stop failed"
                        :cause (ex-message cause))
                (done)))))

(defn ^:dev/after-load-async on-after-load
  "Hot reload hook: boot the production wiring after shadow swaps the
  code. `done` always runs, so a boot failure is logged, never a
  stuck reload."
  [done]
  (-> (start)
      (.then (fn [_] (done)))
      (.catch (fn [cause]
                (l/warn :hint "hot reload start failed"
                        :cause (ex-message cause))
                (done)))))

(def main start)
