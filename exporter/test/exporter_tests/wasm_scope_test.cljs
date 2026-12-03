;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.wasm-scope-test
  "The headless lease: one shared worker, sequential renders, failure
  isolation and driver-owned cancel, against a stub pool and stub
  workers. Task keys ride in cfg under `:exporter.renderer/*`."
  (:require
   ["node:events" :as events]
   [app.common.transit :as transit]
   [cljs.test :as t :include-macros true]
   [exporter.utils.system :as system]
   [exporter.wasm.pool :as pool]
   [exporter.wasm.scope :as scope]))

(defn- stub-worker
  [calls behavior]
  (let [^js emitter (events/EventEmitter.)]
    (unchecked-set emitter "postMessage"
                   (fn [msg]
                     (swap! calls conj [:post (unchecked-get msg "type")])
                     (behavior emitter msg)))
    (unchecked-set emitter "terminate"
                   (fn []
                     (swap! calls conj :terminate)
                     (.emit emitter "exit" 1)
                     (js/Promise.resolve nil)))
    emitter))

(defn- render-behavior
  [payload]
  (fn [^js emitter _msg]
    (js/setTimeout
     (fn []
       (.emit emitter "message" #js {:type "object" :payload (transit/encode-str payload)})
       (.emit emitter "message" #js {:type "done"}))
     0)))

(defn- silent-behavior
  [_emitter _msg])

(defn- stub-pool
  [calls worker]
  #js {:acquire (fn [] (js/Promise.resolve worker))
       :release (fn [_] (swap! calls conj :release) (js/Promise.resolve nil))
       :destroy (fn [_] (swap! calls conj :destroy) (js/Promise.resolve nil))})

(defn- stub-check
  [calls cancelled?]
  (fn []
    (swap! calls conj :check-cancelled)
    (when @cancelled?
      (throw (ex-info "export job was cancelled"
                      {:type :internal
                       :code :job-cancelled
                       :hint "export job was cancelled"})))))

(defn- test-cfg
  ([calls worker on-object cancelled?]
   (test-cfg calls worker on-object cancelled? nil))
  ([calls worker on-object cancelled? watch-interval]
   (cond-> {:exporter.wasm/pool {:pool (stub-pool calls worker) :timeout-ms 5000}
            :exporter.renderer/on-object on-object
            :exporter.renderer/check-cancelled (stub-check calls cancelled?)}
     watch-interval (assoc :exporter.wasm.scope/watch-interval watch-interval))))

(defn- test-params
  []
  {:type    :png
   :objects [{:id "o1"}]})

(defn- posted?
  [calls]
  (some #(and (vector? %) (= :post (first %))) calls))

(defn- multi-behavior
  "Posts every object back to back and then the settle, the way the real
  worker does: nothing waits for the main thread between messages."
  [payloads]
  (fn [^js emitter _msg]
    (js/setTimeout
     (fn []
       (doseq [payload payloads]
         (.emit emitter "message" #js {:type "object" :payload (transit/encode-str payload)}))
       (.emit emitter "message" #js {:type "done"}))
     0)))

(defn- deferred
  []
  (let [resolver (atom nil)
        promise  (js/Promise. (fn [resolve] (reset! resolver resolve)))]
    {:promise promise :resolve @resolver}))

(defn- tick
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- controlled-worker
  [calls posted termination]
  (let [^js worker (events/EventEmitter.)]
    (unchecked-set worker "postMessage"
                   (fn [_]
                     (swap! calls conj :post)
                     ((:resolve posted) nil)))
    (unchecked-set worker "terminate"
                   (fn []
                     (swap! calls conj :terminate)
                     (:promise termination)))
    worker))

(defn- observe
  [promise state]
  (.then promise
         (fn [value] (reset! state [:resolved value]))
         (fn [cause] (reset! state [:rejected cause]))))

(defn- emit-object
  [^js worker id]
  (.emit worker "message" #js {:type "object" :payload (transit/encode-str {:id id})}))

(defn- ^:async check-failure-disarms-held-callback
  [kind]
  (let [calls       (atom [])
        posted      (deferred)
        started     (deferred)
        callback    (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        cancelled   (atom false)
        cfg         (test-cfg calls worker
                              (fn [_] ((:resolve started) nil) (:promise callback))
                              cancelled)
        original    (.-setInterval js/globalThis)
        interval    (atom nil)
        tick-fn     (atom nil)
        state       (atom nil)]
    (set! (.-setInterval js/globalThis)
          (fn [f ms]
            (reset! tick-fn f)
            (let [id (original f ms)]
              (reset! interval id)
              id)))
    (try
      (let [result (scope/run cfg (fn [render] (render (test-params))))]
        (observe result state)
        (await (:promise posted))
        (emit-object worker "first")
        (await (:promise started))
        (if (= kind :error)
          (.emit worker "error" (js/Error. "worker failed"))
          (do (reset! cancelled true) (@tick-fn)))
        (t/is (true? (unchecked-get @interval "_destroyed")))
        (t/is (nil? @state))
        ((:resolve callback) nil)
        (.emit worker "exit" 1)
        ((:resolve termination) 1)
        (try
          (await result)
          (t/is false "failed scope must reject")
          (catch :default cause
            (if (= kind :error)
              (t/is (= "worker failed" (ex-message cause)))
              (t/is (= :job-cancelled (-> cause ex-data :code)))))))
      (finally
        (set! (.-setInterval js/globalThis) original)))))

(t/deftest ^:async worker-error-disarms-held-callback
  (await (check-failure-disarms-held-callback :error)))

(t/deftest ^:async cancellation-disarms-held-callback
  (await (check-failure-disarms-held-callback :cancel)))

(t/deftest ^:async success-waits-for-active-callback
  (let [calls       (atom [])
        posted      (deferred)
        started     (deferred)
        callback    (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        cfg         (test-cfg calls worker
                              (fn [_] ((:resolve started) nil) (:promise callback))
                              (atom false))
        state       (atom nil)
        result      (scope/run cfg (fn [render] (render (test-params))))]
    (observe result state)
    (await (:promise posted))
    (emit-object worker "first")
    (.emit worker "message" #js {:type "done"})
    (await (:promise started))
    (await (tick))
    (t/is (nil? @state))
    (t/is (not-any? #{:release :terminate} @calls))
    ((:resolve callback) nil)
    (await result)
    (t/is (some #{:release} @calls))
    (t/is (not-any? #{:terminate} @calls))))

(t/deftest ^:async force-disarms-lease-before-a-retained-callback-finishes
  (let [calls       (atom [])
        posted      (deferred)
        started     (deferred)
        callback    (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        original    (.-setInterval js/globalThis)
        interval    (atom nil)
        cfg         (test-cfg calls worker
                              (fn [_] ((:resolve started) nil) (:promise callback))
                              (atom false))
        state       (atom nil)]
    (set! (.-setInterval js/globalThis)
          (fn [f ms]
            (let [id (original f ms)]
              (reset! interval id)
              id)))
    (try
      (let [result (scope/run cfg (fn [render] (render (test-params))))]
        (observe result state)
        (await (:promise posted))
        (emit-object worker "first")
        (.emit worker "message" #js {:type "done"})
        (await (:promise started))
        (.emit worker "exporter.wasm.pool/force")
        (.emit worker "exporter.wasm.pool/force")
        (t/is (true? (unchecked-get @interval "_destroyed")))
        (t/is (nil? @state))
        ((:resolve callback) nil)
        (.emit worker "exit" 1)
        ((:resolve termination) 1)
        (try
          (await result)
          (t/is false "forced scope must reject")
          (catch :default cause
            (t/is (= :worker-forced (-> cause ex-data :code)))))
        (t/is (zero? (.listenerCount worker "exporter.wasm.pool/force"))))
      (finally
        (set! (.-setInterval js/globalThis) original)))))

(t/deftest ^:async force-disarms-a-lease-even-when-termination-rejects-without-exit
  (let [calls      (atom [])
        posted     (deferred)
        entered    (deferred)
        gate       (deferred)
        worker     (controlled-worker calls posted (deferred))
        failure    (js/Error. "termination failed")
        original   (.-setInterval js/globalThis)
        interval   (atom nil)
        state      (atom nil)
        cfg        (test-cfg calls worker (fn [_] nil) (atom false))
        _          (unchecked-set worker "terminate" (fn [] (js/Promise.reject failure)))]
    (set! (.-setInterval js/globalThis)
          (fn [f ms]
            (let [id (original f ms)]
              (reset! interval id)
              id)))
    (try
      (let [result (scope/run cfg (fn [_] ((:resolve entered) nil) (:promise gate)))]
        (observe result state)
        (await (:promise entered))
        (.emit worker "exporter.wasm.pool/force")
        (await (tick))
        (t/is (true? (unchecked-get @interval "_destroyed")))
        (t/is (nil? @state))
        ((:resolve gate) nil)
        (await (tick))
        (t/is (nil? @state) "termination rejection does not confirm exit")
        (.emit worker "exit" 1)
        (try
          (await result)
          (t/is false "termination failure must reject")
          (catch :default cause
            (t/is (identical? failure (-> cause ex-data :termination-cause))))))
      (finally
        (set! (.-setInterval js/globalThis) original)))))

(t/deftest ^:async force-signals-a-lease-after-pool-destroy-starts
  (let [calls       (atom [])
        posted      (deferred)
        entered     (deferred)
        gate        (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        sys         (await (system/init {:exporter.wasm/pool
                                         {:max 1 :min 0 :timeout-ms 5000
                                          :create-worker (fn [] (js/Promise.resolve worker))}}))
        instance    (:exporter.wasm/pool sys)
        cfg         (assoc sys :exporter.renderer/check-cancelled (fn [] nil))
        original    (.-setInterval js/globalThis)
        interval    (atom nil)
        state       (atom nil)]
    (set! (.-setInterval js/globalThis)
          (fn [f ms]
            (let [id (original f ms)]
              (reset! interval id)
              id)))
    (try
      (let [result (scope/run cfg (fn [_] ((:resolve entered) nil) (:promise gate)))]
        (observe result state)
        (await (:promise entered))
        (await (.destroy ^js (:pool instance) worker))
        (pool/force-close instance)
        (t/is (true? (unchecked-get @interval "_destroyed")))
        (t/is (nil? @state))
        ((:resolve gate) nil)
        (.emit worker "exit" 1)
        ((:resolve termination) 1)
        (try
          (await result)
          (t/is false "forced lease must reject")
          (catch :default cause
            (t/is (= :worker-forced (-> cause ex-data :code)))))
        (t/is (= 1 (count (filter #{:terminate} @calls)))))
      (finally
        (set! (.-setInterval js/globalThis) original)))))

(t/deftest ^:async already-forced-lease-disarms-after-cleanup-registration
  (let [calls       (atom [])
        posted      (deferred)
        entered     (deferred)
        gate        (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        state       {:closing (atom true) :force-listeners (atom #{})
                     :resources (atom #{worker}) :known (atom #{worker}) :pool (atom nil)}
        cfg         (test-cfg calls worker (fn [_] nil) (atom false))
        original    (.-setInterval js/globalThis)
        interval    (atom nil)]
    (unchecked-set worker "__shutdownState" state)
    (set! (.-setInterval js/globalThis)
          (fn [f ms]
            (let [id (original f ms)]
              (reset! interval id)
              id)))
    (try
      (let [result (scope/run cfg (fn [_] ((:resolve entered) nil) (:promise gate)))]
        (observe result (atom nil))
        (await (:promise entered))
        (t/is (true? (unchecked-get @interval "_destroyed")))
        ((:resolve gate) nil)
        (.emit worker "exit" 1)
        ((:resolve termination) 1)
        (try (await result) (catch :default _ nil))
        (t/is (empty? @(:force-listeners state))))
      (finally
        (set! (.-setInterval js/globalThis) original)))))

(t/deftest ^:async old-pool-force-does-not-cancel-a-new-generation-lease
  (let [calls       (atom [])
        old-stop    (deferred)
        new-stop    (deferred)
        old-worker  (controlled-worker calls (deferred) old-stop)
        new-worker  (controlled-worker calls (deferred) new-stop)
        old-gate    (deferred)
        new-gate    (deferred)
        old-started (deferred)
        new-started (deferred)
        config      (fn [worker]
                      {:exporter.wasm/pool {:max 1 :min 0 :timeout-ms 5000
                                            :create-worker (fn [] (js/Promise.resolve worker))}})
        old-sys     (await (system/init (config old-worker)))
        new-sys     (await (system/init (config new-worker)))
        with-check  #(assoc % :exporter.renderer/check-cancelled (fn [] nil))
        old-result  (scope/run (with-check old-sys)
                               (fn [_] ((:resolve old-started) nil) (:promise old-gate)))
        new-result  (scope/run (with-check new-sys)
                               (fn [_] ((:resolve new-started) nil) (:promise new-gate)))
        new-state   (atom nil)]
    (observe old-result (atom nil))
    (observe new-result new-state)
    (await (:promise old-started))
    (await (:promise new-started))
    (pool/force-close (:exporter.wasm/pool old-sys))
    (pool/force-close (:exporter.wasm/pool old-sys))
    (t/is (nil? @new-state))
    (t/is (= 1 (count (filter #{:terminate} @calls))))
    ((:resolve new-gate) :new)
    (t/is (= :new (await new-result)))
    (.emit old-worker "exit" 1)
    ((:resolve old-gate) nil)
    ;; A real worker terminates at exit; resolve the controlled termination too.
    ((:resolve old-stop) 1)
    (try (await old-result) (catch :default _ nil))
    ((:resolve new-stop) 0)
    (await (system/halt new-sys))))

(t/deftest ^:async successful-renders-remove-their-failure-listeners
  (let [calls  (atom [])
        active (atom [])
        after  (atom [])
        ^js worker (stub-worker calls
                                (fn [^js worker _]
                                  (swap! active conj (.listenerCount worker "exporter.wasm.scope/failure"))
                                  (.emit worker "message" #js {:type "done"})))
        cfg    (test-cfg calls worker (fn [_] nil) (atom false))]
    (await (scope/run cfg
                      (fn [render]
                        (reduce (fn [previous _]
                                  (.then previous
                                         (^:async fn []
                                           (await (render (test-params)))
                                           (swap! after conj
                                                  (.listenerCount worker "exporter.wasm.scope/failure")))))
                                (js/Promise.resolve nil)
                                (range 200)))))
    (t/is (= 200 (count @active) (count @after)))
    (t/is (every? #(= 1 %) @active))
    (t/is (every? zero? @after))
    (t/is (zero? (.listenerCount worker "exporter.wasm.scope/failure")))))

(t/deftest ^:async worker-error-waits-for-active-callback-and-termination
  (let [calls       (atom [])
        posted      (deferred)
        started     (deferred)
        callback    (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        cfg         (test-cfg calls worker
                              (fn [_] ((:resolve started) nil) (:promise callback))
                              (atom false))
        state       (atom nil)
        result      (scope/run cfg (fn [render] (render (test-params))))]
    (observe result state)
    (await (:promise posted))
    (emit-object worker "first")
    (await (:promise started))
    (.emit worker "error" (js/Error. "worker broke"))
    (await (tick))
    (t/is (nil? @state))
    ((:resolve callback) nil)
    (await (tick))
    (t/is (nil? @state) "termination is not confirmed")
    (.emit worker "exit" 1)
    ((:resolve termination) 1)
    (try
      (await result)
      (t/is false "worker error must reject")
      (catch :default cause
        (t/is (= "worker broke" (ex-message cause)))))
    (t/is (not-any? #{:release} @calls))))

(t/deftest ^:async cancellation-after-done-rejects-after-callback
  (let [calls       (atom [])
        posted      (deferred)
        started     (deferred)
        callback    (deferred)
        termination (deferred)
        stopping    (deferred)
        cancelled   (atom false)
        worker      (controlled-worker calls posted termination)
        cfg         (test-cfg calls worker
                              (fn [_] ((:resolve started) nil) (:promise callback))
                              cancelled 1)
        state       (atom nil)
        result      (scope/run cfg (fn [render] (render (test-params))))]
    (observe result state)
    (await (:promise posted))
    (emit-object worker "first")
    (.emit worker "message" #js {:type "done"})
    (await (:promise started))
    (add-watch calls ::stopping
               (fn [_ _ _ new-calls]
                 (when (some #{:terminate} new-calls)
                   ((:resolve stopping) nil))))
    (reset! cancelled true)
    (await (:promise stopping))
    (remove-watch calls ::stopping)
    (t/is (nil? @state))
    (.emit worker "exit" 1)
    ((:resolve termination) 1)
    (await (tick))
    (t/is (nil? @state) "an active callback still owns the artifact")
    ((:resolve callback) nil)
    (try
      (await result)
      (t/is false "cancellation must reject")
      (catch :default cause
        (t/is (= :job-cancelled (-> cause ex-data :code)))))))

(t/deftest ^:async failure-discards-callbacks-that-have-not-started
  (let [calls       (atom [])
        posted      (deferred)
        started     (deferred)
        callback    (deferred)
        termination (deferred)
        seen        (atom [])
        worker      (controlled-worker calls posted termination)
        cfg         (test-cfg calls worker
                              (fn [object]
                                (swap! seen conj (:id object))
                                ((:resolve started) nil)
                                (:promise callback))
                              (atom false))
        result      (scope/run cfg (fn [render] (render (test-params))))]
    (observe result (atom nil))
    (await (:promise posted))
    (emit-object worker "first")
    (await (:promise started))
    (emit-object worker "second")
    (.emit worker "message" #js {:type "error" :message "render broke"})
    ((:resolve callback) nil)
    (.emit worker "exit" 1)
    ((:resolve termination) 1)
    (try (await result) (catch :default _ nil))
    (t/is (= ["first"] @seen))))

(t/deftest ^:async failed-termination-waits-for-exit-and-preserves-both-errors
  (let [calls       (atom [])
        posted      (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        cfg         (test-cfg calls worker (fn [_] nil) (atom false))
        state       (atom nil)
        result      (scope/run cfg (fn [render] (render (test-params))))
        cause       (js/Error. "render broke")
        stop-cause  (js/Error. "termination broke")]
    (observe result state)
    (await (:promise posted))
    ;; Resolve the controlled promise to a rejecting promise so the failure
    ;; arrives independently of the worker's exit event.
    (.emit worker "error" cause)
    ((:resolve termination) (js/Promise.reject stop-cause))
    (await (tick))
    (t/is (nil? @state))
    (.emit worker "exit" 1)
    (try
      (await result)
      (t/is false "termination failure must reject")
      (catch :default failure
        (t/is (identical? cause (-> failure ex-data :render-cause)))
        (t/is (identical? stop-cause (-> failure ex-data :termination-cause)))))))

(t/deftest ^:async externally-terminated-worker-does-not-settle-before-callback
  (let [calls       (atom [])
        posted      (deferred)
        started     (deferred)
        callback    (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        cfg         (test-cfg calls worker
                              (fn [_] ((:resolve started) nil) (:promise callback))
                              (atom false))
        state       (atom nil)
        result      (scope/run cfg (fn [render] (render (test-params))))]
    (observe result state)
    (await (:promise posted))
    (emit-object worker "first")
    (.emit worker "message" #js {:type "done"})
    (await (:promise started))
    (pool/terminate worker)
    (.emit worker "exit" 1)
    ((:resolve termination) 1)
    (await (tick))
    (t/is (nil? @state))
    ((:resolve callback) nil)
    (try
      (await result)
      (t/is false "worker exit must reject")
      (catch :default cause
        (t/is (= :worker-exited (-> cause ex-data :code)))))))

(t/deftest ^:async external-termination-failure-survives-a-successful-retry
  (let [calls      (atom [])
        posted     (deferred)
        started    (deferred)
        callback   (deferred)
        attempts   (atom 0)
        stop-cause (js/Error. "first termination failed")
        ^js worker (controlled-worker calls posted (deferred))
        _          (unchecked-set worker "terminate"
                                  (fn []
                                    (if (= 1 (swap! attempts inc))
                                      (js/Promise.reject stop-cause)
                                      (js/Promise.resolve 0))))
        cfg        (test-cfg calls worker
                             (fn [_] ((:resolve started) nil) (:promise callback))
                             (atom false))
        state      (atom nil)
        result     (scope/run cfg (fn [render] (render (test-params))))]
    (observe result state)
    (await (:promise posted))
    (emit-object worker "first")
    (.emit worker "message" #js {:type "done"})
    (await (:promise started))
    (try
      (await (pool/terminate worker))
      (t/is false "the first termination must reject")
      (catch :default cause
        (t/is (identical? stop-cause cause))))
    (await (pool/terminate worker))
    (.emit worker "exit" 0)
    (await (tick))
    (t/is (nil? @state) "the active callback must finish first")
    ((:resolve callback) nil)
    (try
      (await result)
      (t/is false "the first termination failure must be reported")
      (catch :default cause
        (t/is (= :worker-termination-failed (-> cause ex-data :code)))
        (t/is (= :worker-exited (-> cause ex-data :render-cause ex-data :code)))
        (t/is (identical? stop-cause (-> cause ex-data :termination-cause)))))
    (t/is (= 2 @attempts))))

(t/deftest ^:async queued-renders-do-not-post-after-worker-failure
  (let [calls       (atom [])
        posted      (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        cfg         (test-cfg calls worker (fn [_] nil) (atom false))
        result      (scope/run cfg
                               (fn [render]
                                 (js/Promise.all
                                  #js [(render (test-params)) (render (test-params))])))]
    (observe result (atom nil))
    (await (:promise posted))
    (.emit worker "error" (js/Error. "worker broke"))
    (.emit worker "exit" 1)
    ((:resolve termination) 1)
    (try (await result) (catch :default _ nil))
    (t/is (= 1 (count (filter #{:post} @calls))))))

(t/deftest ^:async scope-drains-render-started-before-early-return
  (let [calls       (atom [])
        posted      (deferred)
        termination (deferred)
        worker      (controlled-worker calls posted termination)
        cfg         (test-cfg calls worker (fn [_] nil) (atom false))
        state       (atom nil)
        result      (scope/run cfg
                               (fn [render]
                                 (render (test-params))
                                 nil))]
    (observe result state)
    (await (:promise posted))
    (await (tick))
    (t/is (nil? @state))
    (.emit worker "message" #js {:type "done"})
    (await result)
    (t/is (some #{:release} @calls))))

(t/deftest ^:async scope-rejects-if-an-unawaited-render-fails-before-posting
  (let [calls  (atom [])
        worker (stub-worker calls silent-behavior)
        cfg    (assoc-in (test-cfg calls worker (fn [_] nil) (atom false))
                         [:exporter.wasm/pool :timeout-ms] nil)]
    (try
      (await (scope/run cfg
                        (fn [render]
                          (render (test-params))
                          nil)))
      (t/is false "an accepted render failure must reject the scope")
      (catch :default cause
        (t/is (= :timeout-ms-missing (-> cause ex-data :code)))
        (t/is (not (posted? @calls)))
        (t/is (some #{:terminate} @calls))))))

(t/deftest ^:async run-shares-one-worker-across-renders
  (try
    (let [calls  (atom [])
          worker (stub-worker calls (render-behavior {:id "o1" :path "/tmp/o1.png"}))
          seen   (atom [])
          cfg    (test-cfg calls worker
                           (fn [object] (swap! seen conj object) nil)
                           (atom false))]
      (await (scope/run cfg
                        (^:async fn [render-fn]
                          (await (render-fn (test-params)))
                          (await (render-fn (test-params))))))
      (t/is (= [{:id "o1" :path "/tmp/o1.png"}
                {:id "o1" :path "/tmp/o1.png"}]
               @seen))
      (t/is (= 1 (count (filter #{:release} @calls))))
      (t/testing "the check runs as each render's turn comes up"
        (t/is (<= 2 (count (filter #{:check-cancelled} @calls)))))
      (t/testing "a quiet lease leaves its worker alone"
        (t/is (not-any? #{:terminate} @calls))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async cancelled-render-rejects-before-posting
  (try
    (let [calls  (atom [])
          worker (stub-worker calls (render-behavior {:id "o1"}))
          cfg    (test-cfg calls worker (fn [_] nil) (atom true))]
      (try
        (await (scope/run cfg (fn [render-fn] (render-fn (test-params)))))
        (t/is false "run should have rejected a cancelled render")
        (catch :default cause
          (t/is (= :job-cancelled (-> cause ex-data :code)))
          (t/is (not (posted? @calls))))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async cancel-aborts-the-leased-worker-mid-render
  (try
    (let [calls     (atom [])
          worker    (stub-worker calls silent-behavior)
          cancelled (atom false)
          cfg       (test-cfg calls worker (fn [_] nil) cancelled 20)]
      (try
        (await (scope/run cfg
                          (fn [render-fn]
                            ;; the cancel lands mid-render, once
                            ;; the worker is listening
                            (js/setTimeout #(reset! cancelled true) 10)
                            (render-fn (test-params)))))
        (t/is false "run should have rejected an aborted render")
        (catch :default cause
          (t/is (= :job-cancelled (-> cause ex-data :code)))
          (t/is (some #{:terminate} @calls)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async failed-render-retires-the-worker
  (try
    (let [calls  (atom [])
          worker (stub-worker calls (render-behavior {:id "o1"}))
          seen   (atom [])
          thrown (atom false)
          cfg    (test-cfg calls worker
                           (fn [object]
                             (if (compare-and-set! thrown false true)
                               (throw (ex-info "on-object broke" {}))
                               (do (swap! seen conj object) nil)))
                           (atom false))]
      (try
        (await (scope/run cfg
                          (^:async fn [render-fn]
                            (try
                              (await (render-fn (test-params)))
                              (catch :default _cause
                                (swap! calls conj :first-failed)))
                            (await (render-fn (test-params))))))
        (t/is false "a failed worker cannot be reused")
        (catch :default cause
          (t/is (= "on-object broke" (ex-message cause)))))
      (t/is (some #{:first-failed} @calls))
      (t/is (empty? @seen)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async a-slow-on-object-settles-before-the-render
  ;; The worker posts every object and `done` in one burst; the settle
  ;; must wait for the callbacks, or a multi-object export can close its
  ;; artifact with entries still pending.
  (try
    (let [calls  (atom [])
          worker (stub-worker calls (multi-behavior [{:id "o1"} {:id "o2"}]))
          seen   (atom [])
          cfg    (test-cfg calls worker
                           (fn [object]
                             ;; resolves on a later tick, like a beat does
                             (js/Promise.
                              (fn [resolve]
                                (js/setTimeout
                                 (fn []
                                   (swap! seen conj (:id object))
                                   (resolve nil))
                                 5))))
                           (atom false))]
      (await (scope/run cfg (fn [render-fn] (render-fn (test-params)))))
      (t/testing "every object landed before the render resolved"
        (t/is (= ["o1" "o2"] @seen))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async a-rejected-on-object-rejects-the-render
  (try
    (let [calls  (atom [])
          worker (stub-worker calls (multi-behavior [{:id "o1"}]))
          cfg    (test-cfg calls worker
                           (fn [_object]
                             (js/Promise.reject (ex-info "append broke" {})))
                           (atom false))]
      (try
        (await (scope/run cfg (fn [render-fn] (render-fn (test-params)))))
        (t/is false "a rejected on-object must reject the render")
        (catch :default cause
          (t/is (= "append broke" (ex-message cause))))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-on-without-lease-raises
  (try
    (try
      (await (scope/render-on {:exporter.renderer/on-object (fn [_] nil)
                               :exporter.renderer/check-cancelled (fn [] nil)
                               :exporter.wasm/pool {:pool nil :timeout-ms 50}}
                              (test-params)))
      (t/is false "render-on should have rejected a missing lease")
      (catch :default cause
        (t/is (= :worker-not-leased (-> cause ex-data :code)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async render-on-without-timeout-raises
  (try
    (try
      (await (scope/render-on {:exporter.wasm.pool/worker #js {}
                               :exporter.renderer/on-object (fn [_] nil)
                               :exporter.renderer/check-cancelled (fn [] nil)
                               :exporter.wasm/pool {:pool nil}}
                              (test-params)))
      (t/is false "render-on should have rejected a missing timeout")
      (catch :default cause
        (t/is (= :assertion (-> cause ex-data :type)))
        (t/is (= :timeout-ms-missing (-> cause ex-data :code)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async silent-worker-times-out-and-is-terminated
  (try
    (let [calls  (atom [])
          worker (stub-worker calls silent-behavior)
          cfg    (-> (test-cfg calls worker (fn [_] nil) (atom false))
                     (assoc-in [:exporter.wasm/pool :timeout-ms] 50))]
      (try
        (await (scope/run cfg (fn [render-fn] (render-fn (test-params)))))
        (t/is false "run should have rejected a silent worker")
        (catch :default cause
          (t/is (= :render-timeout (-> cause ex-data :code)))
          (t/is (some #{:terminate} @calls)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))
