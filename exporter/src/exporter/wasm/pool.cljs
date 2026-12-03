;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.wasm.pool
  "Pool of headless render workers.

  Mirrors `exporter.browser`: a `generic-pool` whose objects are
  `worker_threads` instead of browsers, so acquisition and eviction
  behave the same way for both render backends. A worker is expensive
  to build (it boots its own render-wasm module), hence the pooling.

  Acquisition is not capped beyond the pool maximum: the K pollers of
  the worker are the real concurrency, and a worker that stops answering
  is cut by the silence watchdog of `exporter.wasm.scope`, which
  terminates it and frees the slot.

  Workers run the same bundle as the main thread. There is always at
  least one worker, since a headless render has nowhere else to go.

  Unlike the browser service, the running instance is a map: the pool
  plus the silence timeout the renders await on it. There are no
  promesa chains in this namespace: the pool speaks native promises,
  and `await` covers the rest."
  (:require
   ["generic-pool" :as gp]
   ["node:path" :as path]
   ["node:process" :as proc]
   ["node:worker_threads" :as wt]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [exporter.utils.system :as system]
   [exporter.wasm :as-alias wasm]))

(l/set-level! :info)

(def defaults
  "Static pool defaults. The sizing (`:max`) mirrors the worker
  concurrency default; the wiring layer passes the env-derived values."
  {:max               2
   :min               1
   :timeout-ms        300000
   :ready-timeout-ms  60000
   :eviction-interval 30000
   :eviction-batch    2
   :idle-timeout      300000})

(declare terminate)

(defn- forget-unborrowed
  [state worker]
  (when-let [pool @(:pool state)]
    (when-not (.isBorrowedResource ^js pool worker)
      (swap! (:known state) disj worker))))

(defn await-ready
  "Resolves the worker once it posts its ready handshake. A worker
  that stays silent too long is terminated and rejected with
  `:worker-not-ready`; a boot error rejects with its own cause."
  [worker timeout-ms]
  (js/Promise.
   (fn [resolve reject]
     (let [timer (js/setTimeout
                  (fn []
                    (l/error :hint "render worker did not become ready")
                    (try
                      (.catch (js/Promise.resolve (terminate worker))
                              (fn [cause]
                                (l/warn :hint "render worker termination failed" :cause cause)))
                      (catch :default cause
                        (l/warn :hint "render worker termination failed" :cause cause)))
                    (reject (ex/error :type :internal
                                      :code :worker-not-ready
                                      :hint "render worker did not become ready")))
                  timeout-ms)]
       (.on ^js worker "error"
            (fn [cause]
              (l/error :hint "render worker error" :cause cause)
              (unchecked-set worker "__alive" false)
              ;; Rejecting after `resolve` is a no-op, so this is safe
              ;; for the errors that arrive once the worker is pooled.
              (js/clearTimeout timer)
              (reject cause)))
       (.on ^js worker "exit"
            (fn [code]
              (l/info :hint "render worker exited" :code code)
              (unchecked-set worker "__alive" false)
              (js/clearTimeout timer)
              (when-let [state (unchecked-get worker "__shutdownState")]
                (swap! (:resources state) disj worker)
                (forget-unborrowed state worker))
              (reject (ex-info "render worker exited before ready" {:code code}))))
       ;; Not `.once`: a stray message before the handshake would
       ;; consume the listener and hang the worker until the timeout.
       (letfn [(on-ready [data]
                 (when (= "ready" (unchecked-get data "type"))
                   (js/clearTimeout timer)
                   (.off ^js worker "message" on-ready)
                   (resolve worker)))]
         (.on ^js worker "message" on-ready))))))

(defn- default-script
  []
  (path/resolve (aget (.-argv proc/default) 1)))

(defn- default-create-worker
  [script ready-timeout-ms state]
  (fn []
    (let [worker (new wt/Worker script)]
      (unchecked-set worker "__shutdownState" state)
      (swap! (:resources state) conj worker)
      (await-ready worker ready-timeout-ms))))

(defn- ^:async create-instance
  [create-worker id-counter state]
  (let [worker (await (create-worker))
        id     (swap! id-counter inc)]
    (l/info :origin "factory" :action "create" :worker-id id)
    (unchecked-set worker "__id" id)
    (unchecked-set worker "__alive" true)
    (unchecked-set worker "__shutdownState" state)
    (swap! (:resources state) conj worker)
    (swap! (:known state) conj worker)
    (when @(:closing state)
      (.catch (js/Promise.resolve (terminate worker)) (fn [_] nil)))
    worker))

(defn- destroy-instance
  [worker]
  (l/info :origin "factory" :action "destroy"
          :worker-id (unchecked-get worker "__id"))
  (if (unchecked-get worker "__shutdownSentinel")
    (js/Promise.resolve nil)
    (let [state (unchecked-get worker "__shutdownState")]
      (.then (js/Promise.resolve (terminate worker))
             (fn [value]
               (when state (swap! (:known state) disj worker))
               value)))))

(defn- validate-instance
  [worker]
  (or (unchecked-get worker "__shutdownSentinel")
      (true? (unchecked-get worker "__alive"))))

(defn- make-factory
  [create-worker state]
  (let [id-counter (atom 0)]
    #js {:create   (fn []
                     (if @(:closing state)
                       (js/Promise.resolve #js {:__shutdownSentinel true})
                       (create-instance create-worker id-counter state)))
         :destroy  destroy-instance
         :validate validate-instance}))

(defn register-force
  "Register a lease callback with the worker's pool generation."
  [worker callback]
  (when-let [state (unchecked-get worker "__shutdownState")]
    (swap! (:force-listeners state) conj callback)
    (when @(:closing state) (callback))
    (fn [] (swap! (:force-listeners state) disj callback))))

(defmethod system/init-key ::wasm/pool
  [_ cfg]
  (let [opts          (merge defaults (d/without-nils cfg))
        state         (assoc (system/make-pool-state (:max opts))
                             :known (atom #{}) :pool (atom nil) :force-listeners (atom #{}))
        max-workers   (:max opts)
        script        (or (:script opts) (default-script))
        create-worker (or (:create-worker opts)
                          (default-create-worker script (:ready-timeout-ms opts) state))]
    (l/info :hint "initializing render worker pool" :max max-workers)
    (let [pool (gp/createPool (make-factory create-worker state)
                              #js {:max max-workers
                                   :min (min max-workers (:min opts))
                                   :testOnBorrow true
                                   :evictionRunIntervalMillis (:eviction-interval opts)
                                   :numTestsPerEvictionRun (:eviction-batch opts)
                                   :idleTimeoutMillis (:idle-timeout opts)})]
      (unchecked-set pool "__shutdownState" state)
      (reset! (:pool state) pool)
      (system/guard-pool-acquire pool state)
      {:pool pool
       :timeout-ms (:timeout-ms opts)
       :shutdown-state state})))

(defn force-close
  "Stop intake and request termination of every known worker without waiting."
  [{:keys [pool shutdown-state]}]
  (when (and pool shutdown-state)
    (when (compare-and-set! (:closing shutdown-state) false true)
      (.catch (.drain ^js pool) (fn [_] nil))
      (system/cancel-pool-acquires shutdown-state))
    (doseq [notify @(:force-listeners shutdown-state)]
      (try
        (notify)
        (catch :default cause
          (l/warn :hint "render lease force notification failed" :cause cause))))
    (system/retire-pool-leases pool shutdown-state)
    (doseq [worker @(:known shutdown-state)]
      (when (.isBorrowedResource ^js pool worker)
        (try
          (.catch (js/Promise.resolve (system/return-pool-resource pool shutdown-state worker true))
                  (fn [_] nil))
          (catch :default cause
            (l/warn :hint "render worker force removal failed" :cause cause)))))
    (doseq [worker @(:resources shutdown-state)]
      (try
        (.catch (js/Promise.resolve (terminate worker)) (fn [_] nil))
        (catch :default cause
          (l/warn :hint "render worker force termination failed" :cause cause))))))

(defn- ^:async drain-pool
  [{:keys [pool shutdown-state]}]
  (await (.drain ^js pool))
  (await (.clear ^js pool))
  ;; generic-pool reflects factory failures when clearing. Retained workers
  ;; still need a confirmed exit, or the halt must report failure.
  (let [results (await (js/Promise.allSettled
                        (mapv (^:async fn [worker] (await (terminate worker)))
                              @(:resources shutdown-state))))]
    (when (some #(= "rejected" (unchecked-get % "status")) (array-seq results))
      (throw (ex-info "unable to terminate render workers" {:reason ::termination-failed}))))
  nil)

(defmethod system/halt-key ::wasm/pool
  [_ instance]
  (when (:pool instance)
    (l/info :hint "finalizing render worker pool")
    (drain-pool instance)))

(defn- pool?
  "A raw generic-pool: anything lendable through acquire and release."
  [x]
  (and (some? x)
       (fn? (unchecked-get x "acquire"))
       (fn? (unchecked-get x "release"))))

(defn ^:async run
  "Lends one worker: resolves the pool from `cfg` (the `::wasm/pool`
  service instance, or a raw pool), acquires a worker, applies `f` to
  the cfg carrying it under `::worker` plus any extra `args`, and
  returns the worker — or destroys it when `f` fails, the way a failed
  transaction rolls back instead of returning its connection: a failed
  worker may be aborted or mid-write, and a terminated worker cannot
  come back."
  [cfg f & args]
  (let [cfg  (if (pool? cfg) {::wasm/pool {:pool cfg}} cfg)
        pool (:pool (::wasm/pool cfg))]
    (when-not (pool? pool)
      (throw (ex/error :type :assertion
                       :code :invalid-pool-cfg
                       :hint "no pool in cfg")))
    (let [state  (or (:shutdown-state (::wasm/pool cfg))
                     (unchecked-get pool "__shutdownState"))
          worker (await (system/acquire-pool pool state nil nil))]
      (try
        (when (some-> state :closing deref)
          (throw (ex-info "render worker pool is closing" {})))
        (let [result (await (apply f (assoc cfg ::worker worker) args))]
          (await (system/return-pool-resource pool state worker false))
          result)
        (catch :default cause
          (try
            (await (system/return-pool-resource pool state worker true))
            (catch :default cause'
              (l/warn :hint "render worker destroy failed"
                      :cause cause')))
          (throw cause))))))

(defn termination-failure
  "Return the first termination failure observed for the worker, if any."
  [worker]
  (unchecked-get worker "__terminationFailure"))

(defn terminate
  "Request worker termination. Concurrent callers share the promise.
  A rejected request retains ownership and a later call may retry."
  [worker]
  (when worker
    (unchecked-set worker "__alive" false)
    (or (unchecked-get worker "__terminatePromise")
        (let [state   (unchecked-get worker "__shutdownState")
              attempt (try
                        (.terminate worker)
                        (catch :default cause (js/Promise.reject cause)))
              result (.then (js/Promise.resolve attempt)
                            (fn [value]
                              (when state
                                (swap! (:resources state) disj worker)
                                (forget-unborrowed state worker))
                              value)
                            (fn [cause]
                              (when-not (termination-failure worker)
                                (unchecked-set worker "__terminationFailure" cause))
                              (unchecked-set worker "__terminatePromise" nil)
                              (throw cause)))]
          (unchecked-set worker "__terminatePromise" result)
          result))))
