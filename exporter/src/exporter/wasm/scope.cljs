;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.wasm.scope
  "A batch of renders sharing one leased worker."
  (:require
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.transit :as t]
   [exporter.wasm.pool :as pool]))

(defn- deferred
  []
  (let [resolve (volatile! nil)
        promise (js/Promise. (fn [f] (vreset! resolve f)))]
    {:promise promise :resolve @resolve}))

(defn- serializer
  []
  (let [queue (atom (js/Promise.resolve nil))]
    {:submit (fn [thunk]
               (let [result (.then @queue (fn [_] (thunk)))]
                 (reset! queue (.then result (fn [_] nil) (fn [_] nil)))
                 result))
     :drain (fn [] @queue)}))

(defn- worker-exited
  [code]
  (ex/error :type :internal
            :code :worker-exited
            :hint (str "render worker exited with code " code)))

(def ^:private failure-event "exporter.wasm.scope/failure")

(defn- make-lease
  [^js worker signal]
  (let [exited      (deferred)
        error       (atom nil)
        termination (atom nil)
        closed      (atom false)
        has-exited  (atom false)
        cleanup     (atom nil)]
    (letfn [(terminate []
              (or @termination
                  (let [result (.then (js/Promise.resolve nil)
                                      (fn [_] (pool/terminate worker)))]
                    (reset! termination result)
                    ;; Observe rejection immediately, even when a callback is
                    ;; still running and the finalizer has not awaited it yet.
                    (.catch result (fn [_] nil))
                    result)))
            (fail [cause]
              (let [cause (or cause (ex-info "render failed without an error" {}))]
                (when (compare-and-set! error nil cause)
                  (reset! closed true)
                  (when-let [f @cleanup] (f))
                  (js/Atomics.store signal 0 1)
                  (terminate)
                  (.emit worker failure-event))))
            (on-error [cause]
              (fail cause))
            (on-force []
              (fail (ex/error :type :internal
                              :code :worker-forced
                              :hint "render worker pool was forced closed")))
            (on-exit [code]
              (reset! has-exited true)
              ((:resolve exited) nil)
              (fail (worker-exited code)))]
      (.on worker "error" on-error)
      (.on worker "exit" on-exit)
      (.on worker "exporter.wasm.pool/force" on-force)
      (let [unregister (pool/register-force worker on-force)]
        {:error error
         :closed closed
         :subscribe (fn [f] (.on worker failure-event f))
         :unsubscribe (fn [f] (.off worker failure-event f))
         :fail fail
         :set-cleanup (fn [f]
                        (reset! cleanup f)
                        (when @error (f)))
         :check (fn [check-cancelled]
                  (when-not @error
                    (try
                      (when check-cancelled (check-cancelled))
                      (when (false? (unchecked-get worker "__alive"))
                        (throw (worker-exited "unknown")))
                      (catch :default cause
                        (fail cause)))))
         :finish (fn []
                   (.off worker "error" on-error)
                   (.off worker "exit" on-exit)
                   (.off worker "exporter.wasm.pool/force" on-force)
                   (when unregister (unregister)))
         :await-termination
         (^:async fn []
           (when-let [result @termination]
             (try
               (await result)
               (catch :default cause
                 ;; A rejected terminate call does not prove that the worker
                 ;; stopped. Preserve its error, but wait for an actual exit.
                 (when-not @has-exited
                   (await (:promise exited)))
                 (throw (or (pool/termination-failure worker) cause))))
             (when-let [cause (pool/termination-failure worker)]
               (throw cause))))}))))

(defn- ^:async await-lease-failure
  [lease]
  (let [cause @(:error lease)]
    (try
      (await ((:await-termination lease)))
      (catch :default termination-cause
        (throw (ex-info "render worker termination failed"
                        {:type :internal
                         :code :worker-termination-failed
                         :render-cause cause
                         :termination-cause termination-cause}
                        termination-cause))))
    (throw cause)))

(defn- render-on-worker
  [^js worker params cancel-buffer on-object timeout-ms check-cancelled lease]
  (js/Promise.
   (fn [resolve reject]
     (let [callbacks (serializer)
           timer     (atom nil)
           finishing (atom false)
           finished  (atom false)]
       (letfn [(disarm []
                 (when-let [t @timer]
                   (js/clearTimeout t)
                   (reset! timer nil)))
               (cleanup []
                 (disarm)
                 (.off worker "message" on-message)
                 ((:unsubscribe lease) on-failure))
               (on-failure []
                 (when-not @finished (finish)))
               (finish []
                 (when (compare-and-set! finishing false true)
                   (disarm)
                   (-> ((^:async fn []
                          (await ((:drain callbacks)))
                          ((:check lease) check-cancelled)
                          (when @(:error lease)
                            (await (await-lease-failure lease)))
                          nil))
                       (.then (fn [_]
                                ((:check lease) check-cancelled)
                                (if @(:error lease)
                                  (-> (await-lease-failure lease)
                                      (.catch (fn [cause]
                                                (reset! finished true)
                                                (cleanup)
                                                (reject cause))))
                                  (do
                                    (reset! finished true)
                                    (cleanup)
                                    (resolve nil))))
                              (fn [cause]
                                (reset! finished true)
                                (cleanup)
                                (reject cause))))))
               (fail [cause]
                 ((:fail lease) cause)
                 (finish))
               (rearm []
                 (disarm)
                 (reset! timer
                         (js/setTimeout
                          (fn []
                            (l/error :hint "render worker went silent, terminating"
                                     :worker-id (unchecked-get worker "__id"))
                            (fail (ex/error :type :internal
                                            :code :render-timeout
                                            :hint "render worker stopped responding")))
                          timeout-ms)))
               (on-message [data]
                 (when-not (or @finishing @(:error lease))
                   (rearm)
                   (case (unchecked-get data "type")
                     "object"
                     (let [result ((:submit callbacks)
                                   (fn []
                                     (when-not @(:error lease)
                                       (on-object (t/decode-str (unchecked-get data "payload"))))))]
                       (.catch result fail))
                     "done" (finish)
                     "error" (fail (ex/error :type :internal
                                             :code (or (some-> (unchecked-get data "code") keyword)
                                                       :wasm-render-error)
                                             :hint (unchecked-get data "message")))
                     nil)))]
         (.on worker "message" on-message)
         ((:subscribe lease) on-failure)
         ((:check lease) check-cancelled)
         (if @(:error lease)
           (finish)
           (try
             (rearm)
             (.postMessage worker #js {:type "render"
                                       :params (t/encode-str params)
                                       :cancel cancel-buffer})
             (catch :default cause
               (fail cause)))))))))

(defn ^:async render-on
  "Render on a leased worker, waiting for callbacks and worker termination."
  [cfg params]
  (let [worker     (::pool/worker cfg)
        timeout-ms (or (:timeout-ms (:exporter.wasm/pool cfg))
                       (throw (ex/error :type :assertion
                                        :code :timeout-ms-missing
                                        :hint "render-on needs :timeout-ms in cfg")))]
    (when-not worker
      (throw (ex/error :type :assertion
                       :code :worker-not-leased
                       :hint "render-on needs a leased worker in cfg")))
    (let [signal (js/Int32Array. (or (::cancel-buffer cfg) (js/SharedArrayBuffer. 4)))
          own?   (nil? (::lease cfg))
          lease  (or (::lease cfg) (make-lease worker signal))]
      (try
        (await (render-on-worker worker params (.-buffer signal)
                                 (:exporter.renderer/on-object cfg)
                                 timeout-ms
                                 (:exporter.renderer/check-cancelled cfg)
                                 lease))
        (finally
          (when own? ((:finish lease))))))))

(defn ^:async run
  "Lease one worker for a batch, draining all accepted work before returning."
  [cfg on-scope]
  (let [check-cancelled (:exporter.renderer/check-cancelled cfg)]
    (when-not (fn? check-cancelled)
      (throw (ex/error :type :assertion
                       :code :check-cancelled-missing
                       :hint "scope/run needs a zero-arg check-cancelled in cfg")))
    (await
     (pool/run cfg
               (^:async fn [cfg]
                 (let [worker     (::pool/worker cfg)
                       chain      (serializer)
                       signal     (js/Int32Array. (js/SharedArrayBuffer. 4))
                       lease      (make-lease worker signal)
                       render-cfg (assoc cfg ::cancel-buffer (.-buffer signal) ::lease lease)
                       timer      (atom (js/setInterval #((:check lease) check-cancelled)
                                                        (::watch-interval cfg 1000)))
                       disarm     (fn []
                                    (when-let [id @timer]
                                      (js/clearInterval id)
                                      (reset! timer nil)))
                       result     (atom nil)]
                   ((:set-cleanup lease) disarm)
                   (try
                     (try
                       (reset! result
                               (await (on-scope
                                       (fn [params]
                                         (if @(:closed lease)
                                           (js/Promise.reject
                                            (or @(:error lease)
                                                (ex-info "render scope is closed" {})))
                                           ((:submit chain)
                                            (^:async fn []
                                              (try
                                                (when @(:error lease)
                                                  (throw @(:error lease)))
                                                (await (render-on render-cfg params))
                                                (catch :default cause
                                                  ((:fail lease) cause)
                                                  (throw cause))))))))))
                       (catch :default cause
                         ((:fail lease) cause)))
                     (reset! (:closed lease) true)
                     (await ((:drain chain)))
                     ((:check lease) check-cancelled)
                     (when @(:error lease)
                       (await (await-lease-failure lease)))
                     @result
                     (finally
                       (disarm)
                       ((:finish lease))))))))))
