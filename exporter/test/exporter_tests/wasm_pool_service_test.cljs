;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.wasm-pool-service-test
  "The wasm worker pool service: lifecycle through the system, the
  lend protocol analogy to a transaction (return on success, destroy
  on failure), and the creation handshake, against fake workers."
  (:require
   ["generic-pool" :as gp]
   ["node:events" :as events]
   ["node:worker_threads" :as wt]
   [cljs.test :as t :include-macros true]
   [exporter.utils.system :as system]
   [exporter.wasm.pool :as pool]))

(defn- fake-worker
  [calls behavior]
  (let [emitter (events/EventEmitter.)]
    (unchecked-set emitter "postMessage"
                   (fn [msg]
                     (swap! calls conj [:post (unchecked-get msg "type")])
                     (behavior emitter msg)))
    (unchecked-set emitter "terminate"
                   (fn []
                     (swap! calls conj :terminate)
                     (js/Promise.resolve nil)))
    emitter))

(defn- fake-create-worker
  [calls behavior]
  (fn []
    (swap! calls conj :create)
    (js/Promise.resolve (fake-worker calls behavior))))

(defn- silent-behavior
  [_emitter _msg])

(defn- test-config
  [calls behavior timeout-ms]
  {:exporter.wasm/pool {:max           1
                        :min           0
                        :timeout-ms    timeout-ms
                        :create-worker (fake-create-worker calls behavior)}})

(defn- pool-of
  [sys]
  (:pool (:exporter.wasm/pool sys)))

(defn- ^:async check-force-between-acquire-and-callback
  [input]
  (let [calls      (atom [])
        entered    (atom nil)
        proceed    (atom nil)
        acquired   (js/Promise. (fn [resolve] (reset! entered resolve)))
        gate       (js/Promise. (fn [resolve] (reset! proceed resolve)))
        sys        (await (system/init (test-config calls silent-behavior 5000)))
        instance   (:exporter.wasm/pool sys)
        raw        (:pool instance)
        state      (:shutdown-state instance)
        acquire    system/acquire-pool
        destroy    (.bind (.-destroy ^js raw) raw)
        release    (.bind (.-release ^js raw) raw)
        destroys   (atom 0)
        releases   (atom 0)
        called     (atom false)
        cfg        (case input
                     :raw raw
                     :service sys
                     :fallback {:exporter.wasm/pool {:pool raw}})]
    (set! (.-destroy ^js raw) (fn [worker] (swap! destroys inc) (destroy worker)))
    (set! (.-release ^js raw) (fn [worker] (swap! releases inc) (release worker)))
    (try
      (with-redefs [system/acquire-pool
                    (fn [pool state timeout-ms timeout-error]
                      (.then (acquire pool state timeout-ms timeout-error)
                             (^:async fn [worker]
                               (@entered worker)
                               (await gate)
                               worker)))]
        (let [result (pool/run cfg (fn [_] (reset! called true) :ran))
              worker (await acquired)]
          (t/is (= 1 (.-borrowed ^js raw)))
          (t/is (= 1 @(:used state)))
          (t/is (.has ^js (:leases state) worker))
          (pool/force-close instance)
          (t/is (zero? (.-borrowed ^js raw)))
          (t/is (zero? @(:used state)))
          (t/is (not (.has ^js (:leases state) worker)))
          (@proceed nil)
          (let [cause (try (await result) nil (catch :default cause cause))]
            (t/is (= "render worker pool is closing" (some-> cause ex-message)))
            (t/is (false? @called)))
          (t/is (zero? (.-borrowed ^js raw)))
          (t/is (zero? @(:used state)))
          (t/is (not (.has ^js (:leases state) worker)))
          (pool/force-close instance)
          (await (unchecked-get worker "__terminatePromise"))
          (t/is (zero? (.-borrowed ^js raw)))
          (t/is (zero? @(:used state)))
          (t/is (not (.has ^js (:leases state) worker)))
          (t/is (= 1 @destroys))
          (t/is (zero? @releases))
          (t/is (= 1 (count (filter #{:terminate} @calls))))))
      (finally
        (@proceed nil)
        (await (system/halt sys))))))

(t/deftest ^:async force-after-lease-rejects-raw-pool
  (await (check-force-between-acquire-and-callback :raw)))

(t/deftest ^:async force-after-lease-rejects-service-instance
  (await (check-force-between-acquire-and-callback :service)))

(t/deftest ^:async force-after-lease-rejects-config-with-pool-state-fallback
  (await (check-force-between-acquire-and-callback :fallback)))

(t/deftest ^:async run-accepts-pool-without-shutdown-state
  (let [worker  #js {}
        failure (js/Error. "body failed")
        raw     (gp/createPool #js {:create (fn [] (js/Promise.resolve worker))
                                    :destroy (fn [_] (js/Promise.resolve nil))}
                               #js {:min 0 :max 1})]
    (try
      (t/is (= :used (await (pool/run raw (fn [cfg]
                                            (t/is (identical? worker (:exporter.wasm.pool/worker cfg)))
                                            :used)))))
      (t/is (zero? (.-borrowed ^js raw)))
      (let [cause (try
                    (await (pool/run raw (fn [_] (throw failure))))
                    nil
                    (catch :default cause cause))]
        (t/is (identical? failure cause))
        (t/is (zero? (.-borrowed ^js raw))))
      (finally
        (await (.drain ^js raw))
        (await (.clear ^js raw))))))

(t/deftest ^:async force-close-terminates-a-borrowed-worker-once
  (let [calls    (atom [])
        sys      (await (system/init (test-config calls silent-behavior 5000)))
        instance (:exporter.wasm/pool sys)
        worker   (await (.acquire ^js (:pool instance)))]
    (pool/force-close instance)
    (pool/force-close instance)
    (await (js/Promise.resolve nil))
    (t/is (zero? (.-borrowed ^js (:pool instance))))
    (t/is (= 1 (count (filter #{:terminate} @calls))))
    (t/is (some? worker))))

(t/deftest ^:async force-close-terminates-a-real-worker-thread
  (let [worker (new wt/Worker "setInterval(() => {}, 1000)" #js {:eval true})
        exited (js/Promise. (fn [resolve] (.once worker "exit" resolve)))
        sys    (await (system/init {:exporter.wasm/pool
                                    {:max 1 :min 0
                                     :create-worker (fn [] (js/Promise.resolve worker))}}))
        pool   (:exporter.wasm/pool sys)]
    (await (.acquire ^js (:pool pool)))
    (pool/force-close pool)
    (await exited)
    (t/is (= -1 (.-threadId worker)))))

(t/deftest ^:async rejected-termination-retains-worker-and-can-be-retried
  (let [calls    (atom 0)
        worker   (fake-worker (atom []) silent-behavior)
        _        (unchecked-set worker "terminate"
                                (fn []
                                  (if (= 1 (swap! calls inc))
                                    (js/Promise.reject (js/Error. "termination failed"))
                                    (js/Promise.resolve 0))))
        sys      (await (system/init {:exporter.wasm/pool
                                      {:max 1 :min 0
                                       :create-worker (fn [] (js/Promise.resolve worker))}}))
        instance (:exporter.wasm/pool sys)]
    (await (.acquire ^js (:pool instance)))
    (pool/force-close instance)
    (let [first-attempt (unchecked-get worker "__terminatePromise")]
      (try (await first-attempt) (catch :default _ nil)))
    (t/is (contains? @(:resources (:shutdown-state instance)) worker))
    (t/is (= 1 @calls))
    (t/is (= "termination failed" (ex-message (pool/termination-failure worker))))
    (pool/force-close instance)
    (await (unchecked-get worker "__terminatePromise"))
    (t/is (= 2 @calls))
    (t/is (= "termination failed" (ex-message (pool/termination-failure worker))))
    (t/is (not (contains? @(:resources (:shutdown-state instance)) worker)))))

(t/deftest ^:async halt-retries-a-termination-rejected-by-clear
  (let [calls    (atom 0)
        worker   (fake-worker (atom []) silent-behavior)
        _        (unchecked-set worker "terminate"
                                (fn []
                                  (if (= 1 (swap! calls inc))
                                    (js/Promise.reject (js/Error. "termination failed"))
                                    (js/Promise.resolve 0))))
        sys      (await (system/init {:exporter.wasm/pool
                                      {:max 1 :min 0
                                       :create-worker (fn [] (js/Promise.resolve worker))}}))
        instance (:exporter.wasm/pool sys)
        raw      (:pool instance)
        leased   (await (.acquire ^js raw))]
    (await (.release ^js raw leased))
    (await (system/halt sys))
    (t/is (= 2 @calls))
    (t/is (empty? @(:resources (:shutdown-state instance))))))

(t/deftest ^:async halt-rejects-when-retained-worker-cannot-terminate
  (let [worker (fake-worker (atom []) silent-behavior)
        _      (unchecked-set worker "terminate"
                              (fn [] (js/Promise.reject (js/Error. "still running"))))
        sys    (await (system/init {:exporter.wasm/pool
                                    {:max 1 :min 0
                                     :create-worker (fn [] (js/Promise.resolve worker))}}))
        pool   (:exporter.wasm/pool sys)
        leased (await (.acquire ^js (:pool pool)))]
    (await (.release ^js (:pool pool) leased))
    (let [cause (try (await (system/halt sys)) nil (catch :default cause cause))]
      (t/is (= ::system/halt-failed (:reason (ex-data cause))))
      (t/is (contains? @(:resources (:shutdown-state pool)) worker)))))

(t/deftest ^:async force-close-cancels-a-pending-acquisition
  (let [calls    (atom [])
        sys      (await (system/init (test-config calls silent-behavior 5000)))
        instance (:exporter.wasm/pool sys)
        raw      (:pool instance)
        worker   (await (.acquire ^js raw))
        pending  (pool/run raw (fn [_] (t/is false "closed pool ran work")))]
    (pool/force-close instance)
    (let [cause (try (await pending) nil (catch :default cause cause))]
      (t/is (some? cause)))
    (when (.isBorrowedResource ^js raw worker)
      (await (.release ^js raw worker)))
    (await (js/Promise.resolve nil))
    (t/is (= 1 (count (filter #{:create} @calls))))))

(t/deftest ^:async force-removes-a-worker-already-terminated-while-borrowed
  (let [calls    (atom [])
        sys      (await (system/init (test-config calls silent-behavior 5000)))
        instance (:exporter.wasm/pool sys)
        raw      (:pool instance)
        worker   (await (.acquire ^js raw))]
    (await (pool/terminate worker))
    (t/is (not (contains? @(:resources (:shutdown-state instance)) worker)))
    (pool/force-close instance)
    (t/is (zero? (.-borrowed ^js raw)))
    (t/is (= 1 (count (filter #{:terminate} @calls))))))

(t/deftest ^:async force-removes-borrow-before-failed-termination-is-retried
  (let [worker   (fake-worker (atom []) silent-behavior)
        attempts (atom 0)
        failure  (js/Error. "termination failed")
        _        (unchecked-set worker "terminate"
                                (fn []
                                  (if (= 1 (swap! attempts inc))
                                    (js/Promise.reject failure)
                                    (js/Promise.resolve nil))))
        sys      (await (system/init {:exporter.wasm/pool
                                      {:max 1 :min 0
                                       :create-worker (fn [] (js/Promise.resolve worker))}}))
        instance (:exporter.wasm/pool sys)
        raw      (:pool instance)]
    (await (.acquire ^js raw))
    (pool/force-close instance)
    (t/is (zero? (.-borrowed ^js raw)))
    (try (await (unchecked-get worker "__terminatePromise")) (catch :default _ nil))
    (t/is (identical? failure (pool/termination-failure worker)))
    (t/is (contains? @(:resources (:shutdown-state instance)) worker))
    (pool/force-close instance)
    (await (unchecked-get worker "__terminatePromise"))
    (t/is (= 2 @attempts))
    (t/is (not (contains? @(:resources (:shutdown-state instance)) worker)))))

(t/deftest ^:async force-retires-wrapper-checkout-before-its-body-returns
  (let [calls    (atom [])
        entered  (atom nil)
        release  (atom nil)
        started  (js/Promise. (fn [resolve] (reset! entered resolve)))
        gate     (js/Promise. (fn [resolve] (reset! release resolve)))
        sys      (await (system/init (test-config calls silent-behavior 5000)))
        instance (:exporter.wasm/pool sys)
        result   (pool/run sys (fn [_] (@entered nil) gate))]
    (await started)
    (pool/force-close instance)
    (t/is (zero? (.-borrowed ^js (:pool instance))))
    (t/is (zero? @(:used (:shutdown-state instance))))
    (@release :done)
    (t/is (= :done (await result)))
    (t/is (zero? @(:used (:shutdown-state instance))))
    (t/is (= 1 (count (filter #{:terminate} @calls))))))

(t/deftest ^:async force-retires-wrapper-after-external-termination
  (let [calls    (atom [])
        entered  (atom nil)
        release  (atom nil)
        started  (js/Promise. (fn [resolve] (reset! entered resolve)))
        gate     (js/Promise. (fn [resolve] (reset! release resolve)))
        sys      (await (system/init (test-config calls silent-behavior 5000)))
        instance (:exporter.wasm/pool sys)
        result   (pool/run sys (fn [cfg] (@entered (:exporter.wasm.pool/worker cfg)) gate))
        worker   (await started)]
    (await (pool/terminate worker))
    (pool/force-close instance)
    (t/is (zero? (.-borrowed ^js (:pool instance))))
    (t/is (zero? @(:used (:shutdown-state instance))))
    (@release :done)
    (t/is (= :done (await result)))
    (t/is (= 1 (count (filter #{:terminate} @calls))))))

(t/deftest ^:async wrapper-error-after-force-does-not-destroy-twice
  (let [calls    (atom [])
        entered  (atom nil)
        reject   (atom nil)
        started  (js/Promise. (fn [resolve] (reset! entered resolve)))
        gate     (js/Promise. (fn [_ reject-fn] (reset! reject reject-fn)))
        sys      (await (system/init (test-config calls silent-behavior 5000)))
        instance (:exporter.wasm/pool sys)
        result   (pool/run sys (fn [_] (@entered nil) gate))
        failure  (js/Error. "late body failure")]
    (await started)
    (pool/force-close instance)
    (@reject failure)
    (try
      (await result)
      (t/is false "body failure must reject")
      (catch :default cause
        (t/is (identical? failure cause))))
    (t/is (zero? @(:used (:shutdown-state instance))))
    (t/is (= 1 (count (filter #{:terminate} @calls))))))

(defn- ^:async check-destroyed-wrapper-slot
  [outcome]
  (let [calls      (atom 0)
        entered    (atom nil)
        release    (atom nil)
        finish     (atom nil)
        reject     (atom nil)
        started    (js/Promise. (fn [resolve] (reset! entered resolve)))
        body       (js/Promise. (fn [resolve] (reset! release resolve)))
        termination (js/Promise. (fn [resolve reject-fn]
                                   (reset! finish resolve)
                                   (reset! reject reject-fn)))
        failure    (js/Error. "termination failed")
        worker     (fake-worker (atom []) silent-behavior)
        _          (unchecked-set worker "terminate"
                                  (fn [] (swap! calls inc) termination))
        sys        (await (system/init {:exporter.wasm/pool
                                        {:max 1 :min 0
                                         :create-worker (fn [] (js/Promise.resolve worker))}}))
        instance   (:exporter.wasm/pool sys)
        state      (:shutdown-state instance)
        raw        (:pool instance)
        result     (pool/run sys (fn [_] (@entered nil) body))]
    (await started)
    (await (.destroy ^js raw worker))
    (t/is (zero? (.-borrowed ^js raw)))
    (t/is (= 1 @(:used state)))
    (t/is (.has ^js (:leases state) worker))
    (case outcome
      :resolved (do (@finish nil) (await (unchecked-get worker "__terminatePromise")))
      :rejected (do
                  (@reject failure)
                  (try (await (unchecked-get worker "__terminatePromise"))
                       (catch :default _ nil)))
      nil)
    (pool/force-close instance)
    (t/is (zero? @(:used state)) "force must retire the wrapper slot before the body returns")
    (t/is (not (.has ^js (:leases state) worker)))
    (pool/force-close instance)
    (t/is (zero? @(:used state)))
    (@release :done)
    (t/is (= :done (await result)))
    (t/is (zero? @(:used state)) "late return must not decrement the slot again")
    (when (= :pending outcome)
      (@finish nil)
      (await (unchecked-get worker "__terminatePromise")))
    (when (= :rejected outcome)
      (try (await (unchecked-get worker "__terminatePromise"))
           (catch :default _ nil))
      (t/is (identical? failure (pool/termination-failure worker))))
    (t/is (= (if (= :rejected outcome) 2 1) @calls))))

(t/deftest ^:async force-retires-wrapper-slot-while-external-destroy-is-pending
  (await (check-destroyed-wrapper-slot :pending)))

(t/deftest ^:async force-retires-wrapper-slot-after-external-destroy-resolves
  (await (check-destroyed-wrapper-slot :resolved)))

(t/deftest ^:async force-retires-wrapper-slot-after-external-destroy-rejects
  (await (check-destroyed-wrapper-slot :rejected)))

(t/deftest ^:async worker-created-after-force-is-terminated
  (let [resolve (atom nil)
        ended   (atom nil)
        start   (atom nil)
        created (js/Promise. (fn [res] (reset! resolve res)))
        done    (js/Promise. (fn [res] (reset! ended res)))
        started (js/Promise. (fn [res] (reset! start res)))
        calls   (atom [])
        worker  (fake-worker calls silent-behavior)
        _       (unchecked-set worker "terminate"
                               (fn []
                                 (swap! calls conj :terminate)
                                 (@ended nil)
                                 (js/Promise.resolve nil)))
        sys     (await (system/init {:exporter.wasm/pool
                                     {:max 1 :min 0 :create-worker (fn [] (@start nil) created)}}))
        pool    (:exporter.wasm/pool sys)
        pending (pool/run sys (fn [_] (t/is false "closed pool ran work")))]
    (await started)
    (pool/force-close pool)
    (let [cause (try (await pending) nil (catch :default cause cause))]
      (t/is (some? cause)))
    (@resolve worker)
    (await done)
    (t/is (= 1 (count (filter #{:terminate} @calls))))))

(t/deftest ^:async raw-acquire-replacement-after-force-is-retired
  (let [deliver  (atom nil)
        entered  (atom nil)
        creation (js/Promise. (fn [resolve] (reset! deliver resolve)))
        started  (js/Promise. (fn [resolve] (reset! entered resolve)))
        worker   (fake-worker (atom []) silent-behavior)
        sys      (await (system/init {:exporter.wasm/pool
                                      {:max 1 :min 0
                                       :create-worker (fn [] (@entered nil) creation)}}))
        instance (:exporter.wasm/pool sys)
        raw      (:pool instance)
        pending  (.acquire ^js raw)
        settled  (atom false)]
    (.then pending (fn [_] (reset! settled true)) (fn [_] (reset! settled true)))
    (await started)
    (pool/force-close instance)
    (await (js/Promise. (fn [resolve] (js/setImmediate resolve))))
    (t/is (false? @settled) "an unfinished factory cannot expose its worker")
    (t/is (zero? (.-borrowed ^js raw)))
    (@deliver worker)
    (let [cause (try (await pending) nil (catch :default cause cause))]
      (t/is (= "pool is closing" (ex-message cause)))
      (t/is (zero? (.-borrowed ^js raw)))
      (await (system/halt sys)))))

(t/deftest ^:async raw-worker-delivered-after-force-is-rejected-and-retired
  (let [calls    (atom [])
        sys      (await (system/init (test-config calls silent-behavior 5000)))
        instance (:exporter.wasm/pool sys)
        raw      (:pool instance)
        worker   (await (.acquire ^js raw))]
    (await (.release ^js raw worker))
    ;; Validation starts synchronously; its delivery is a later promise turn.
    (let [pending (.acquire ^js raw)]
      (pool/force-close instance)
      (let [cause (try (await pending) nil (catch :default cause cause))]
        (t/is (= "pool is closing" (ex-message cause))))
      (t/is (zero? (.-borrowed ^js raw)))
      (t/is (= 1 (count (filter #{:terminate} @calls))))
      (await (system/halt sys)))))

(t/deftest ^:async late-raw-worker-with-failed-termination-retains-ownership
  (let [attempts (atom 0)
        failure  (js/Error. "termination failed")
        reject   (atom nil)
        stopping (js/Promise. (fn [_ reject-fn] (reset! reject reject-fn)))
        worker   (fake-worker (atom []) silent-behavior)
        _        (unchecked-set worker "terminate"
                                (fn []
                                  (if (= 1 (swap! attempts inc))
                                    stopping
                                    (js/Promise.resolve nil))))
        sys      (await (system/init {:exporter.wasm/pool
                                      {:max 1 :min 0
                                       :create-worker (fn [] (js/Promise.resolve worker))}}))
        instance (:exporter.wasm/pool sys)
        raw      (:pool instance)]
    (await (.release ^js raw (await (.acquire ^js raw))))
    (let [pending (.acquire ^js raw)]
      (pool/force-close instance)
      (try (await pending) (catch :default _ nil))
      (@reject failure)
      (try (await (unchecked-get worker "__terminatePromise")) (catch :default _ nil))
      (t/is (zero? (.-borrowed ^js raw)))
      (t/is (contains? @(:resources (:shutdown-state instance)) worker))
      (t/is (identical? failure (pool/termination-failure worker)))
      (await (pool/terminate worker))
      (t/is (= 2 @attempts))
      (t/is (not (contains? @(:resources (:shutdown-state instance)) worker)))
      (await (system/halt sys)))))

(t/deftest ^:async pool-starts-and-stops-through-the-system
  (try
    (let [calls (atom [])
          sys   (await (system/init (test-config calls silent-behavior 5000)))]
      (t/is (some? (:exporter.wasm/pool sys)))
      (t/is (= 5000 (:timeout-ms (:exporter.wasm/pool sys))))
      (t/is (nil? (await (system/halt sys)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async run-lends-and-reclaims
  (try
    (let [calls  (atom [])
          sys    (await (system/init (test-config calls silent-behavior 5000)))
          pool   (pool-of sys)
          seen   (atom nil)
          result (await (pool/run pool (fn [cfg] (reset! seen cfg) :used)))]
      (t/is (= :used result))
      (t/is (some? (unchecked-get (:exporter.wasm.pool/worker @seen) "__id")))
      (t/testing "a second use reuses the returned worker: nothing is created again"
        (await (pool/run pool (fn [_] :again)))
        (t/is (= 1 (count (filter #{:create} @calls)))))
      (await (system/halt sys)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async run-reads-the-pool-from-cfg
  (try
    (let [calls  (atom [])
          sys    (await (system/init (test-config calls silent-behavior 5000)))
          seen   (atom nil)
          result (await (pool/run sys
                                  (fn [cfg] (reset! seen cfg) :used)))]
      (t/is (= :used result))
      (t/is (some? (unchecked-get (:exporter.wasm.pool/worker @seen) "__id")))
      (await (system/halt sys)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async run-threads-extra-args-to-the-body
  (try
    (let [calls (atom [])
          sys   (await (system/init (test-config calls silent-behavior 5000)))]
      (t/is (= [:a :b] (await (pool/run (pool-of sys)
                                        (fn [_ x y] [x y])
                                        :a :b))))
      (await (system/halt sys)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async run-rejects-cfg-without-pool
  (try
    (try
      (await (pool/run {:timeout-ms 5000} (fn [_] :used)))
      (t/is false "run should have rejected a cfg without pool")
      (catch :default cause
        (t/is (= :invalid-pool-cfg (-> cause ex-data :code)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async run-destroys-the-worker-on-body-failure
  (try
    (let [calls (atom [])
          sys   (await (system/init (test-config calls silent-behavior 5000)))]
      (try
        (await (pool/run (pool-of sys)
                         (fn [_] (throw (ex-info "body broke" {})))))
        (t/is false "run should have rejected a failed body")
        (catch :default cause
          (t/is (= "body broke" (ex-message cause)))
          (t/is (some #{:terminate} @calls))
          (t/is (not-any? #{:release} @calls))))
      (await (system/halt sys)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async creation-handshake-resolves-on-ready
  (try
    (let [worker ^js (events/EventEmitter.)
          ready  (pool/await-ready worker 500)]
      (js/setTimeout #(.emit worker "message" #js {:type "ready"}) 5)
      (t/is (identical? worker (await ready))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async silent-handshake-rejects-and-terminates
  (try
    (let [calls  (atom [])
          worker (fake-worker calls silent-behavior)]
      (try
        (await (pool/await-ready worker 20))
        (t/is false "await-ready should have rejected a silent worker")
        (catch :default cause
          (t/is (= :worker-not-ready (-> cause ex-data :code)))
          (t/is (some #{:terminate} @calls)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async errored-handshake-rejects-with-the-cause
  (try
    (let [worker ^js (events/EventEmitter.)
          ready  (pool/await-ready worker 500)]
      (js/setTimeout #(.emit worker "error" (ex-info "boot broke" {})) 5)
      (try
        (await ready)
        (t/is false "await-ready should have rejected a broken worker")
        (catch :default cause
          (t/is (= "boot broke" (ex-message cause))))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async terminate-marks-and-kills
  (try
    (let [calls  (atom [])
          worker (fake-worker calls silent-behavior)]
      (t/is (nil? (pool/terminate nil)))
      (pool/terminate worker)
      (t/is (false? (unchecked-get worker "__alive")))
      (t/is (some #{:terminate} @calls)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))
