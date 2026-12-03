;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.consumer-redis-shutdown-test
  (:require
   [app.common.uuid :as uuid]
   [cljs.test :as t :include-macros true]
   [exporter.consumer :as consumer]
   [exporter.consumer.api :as api]
   [exporter.consumer.worker :as worker]))

(defn- deferred
  []
  (let [resolve (atom nil)
        reject  (atom nil)
        promise (js/Promise. (fn [res rej]
                               (reset! resolve res)
                               (reset! reject rej)))]
    {:promise promise :resolve @resolve :reject @reject}))

(t/deftest ^:async force-disconnect-unblocks-a-pending-quit
  (let [pop          (deferred)
        quit         (deferred)
        quit-started (deferred)
        disconnected (atom 0)
        conn         #js {:blpop (fn [_ _] (:promise pop))
                          :quit (fn []
                                  ((:resolve quit-started) nil)
                                  (:promise quit))
                          :disconnect (fn []
                                        (swap! disconnected inc)
                                        ((:reject pop) (js/Error. "disconnected")))}
        handle       (await (worker/start {:concurrency 1
                                           :queue-key "test"
                                           :connect (constantly conn)}))
        stopping     (worker/stop handle {:turn-ms 0})
        again        (worker/stop handle {:turn-ms 0})]
    (await (:promise quit-started))
    (t/is (identical? stopping again))
    (worker/force-disconnect handle)
    (worker/force-disconnect handle)
    (await stopping)
    (await (js/Promise.allSettled (clj->js @(:loops handle))))
    (t/is (= 1 @disconnected))
    (t/is (false? @(:running handle)))))

(t/deftest ^:async force-disconnect-interrupts-the-turn-wait
  (let [pop          (deferred)
        quits        (atom 0)
        disconnected (atom 0)
        conn         #js {:blpop (fn [_ _] (:promise pop))
                          :quit (fn []
                                  (swap! quits inc)
                                  (js/Promise.resolve nil))
                          :disconnect (fn []
                                        (swap! disconnected inc)
                                        ((:reject pop) (js/Error. "disconnected")))}
        handle       (await (worker/start {:concurrency 1
                                           :queue-key "test"
                                           :connect (constantly conn)}))
        stopping     (worker/stop handle)]
    (worker/force-disconnect handle)
    (await stopping)
    (await (js/Promise.allSettled (clj->js @(:loops handle))))
    (t/is (= 1 @disconnected))
    (t/is (zero? @quits))))

(t/deftest ^:async stop-cancels-a-poller-retry
  (let [failed (deferred)
        calls  (atom 0)
        conn   #js {:blpop (fn [_ _]
                             (swap! calls inc)
                             (:promise failed))
                    :quit (fn [] (js/Promise.resolve nil))
                    :disconnect (fn [])}
        handle (await (worker/start {:concurrency 1
                                     :queue-key "test"
                                     :connect (constantly conn)}))]
    ((:reject failed) (js/Error. "redis unavailable"))
    ;; Let the poller install its retry before stopping it.
    (await (js/Promise.resolve nil))
    (await (worker/stop handle {:turn-ms 100}))
    (await (js/Promise.allSettled (clj->js @(:loops handle))))
    (t/is (= 1 @calls))
    (t/is (empty? @(:retries handle)))))

(t/deftest ^:async force-disconnect-interrupts-the-inflight-drain
  (let [pop      (deferred)
        conn     #js {:blpop (fn [_ _] (:promise pop))
                      :quit (fn [] (js/Promise.resolve nil))
                      :disconnect (fn []
                                    ((:reject pop) (js/Error. "disconnected")))}
        handle   (await (worker/start {:concurrency 1
                                       :queue-key "test"
                                       :connect (constantly conn)}))
        _        (reset! (:inflight handle) 1)
        stopping (worker/stop handle {:turn-ms 0})]
    (worker/force-disconnect handle)
    (await stopping)
    (await (js/Promise.allSettled (clj->js @(:loops handle))))
    (t/is (= 1 @(:inflight handle)))))

(t/deftest ^:async force-callbacks-run-once-and-can-unregister
  (let [pop    (deferred)
        conn   #js {:blpop (fn [_ _] (:promise pop))
                    :quit (fn [] (js/Promise.resolve nil))
                    :disconnect (fn [] ((:reject pop) (js/Error. "disconnected")))}
        handle (await (worker/start {:concurrency 1 :queue-key "test"
                                     :connect (constantly conn)}))
        calls  (atom [])
        remove (worker/register-force handle #(swap! calls conj :removed))
        _      (worker/register-force handle #(swap! calls conj :active))
        stop   (worker/stop handle)]
    (remove)
    (worker/force-disconnect handle)
    (worker/force-disconnect handle)
    (worker/register-force handle #(swap! calls conj :late))
    (await stop)
    (t/is (= [:active :late] @calls))
    (t/is (empty? @(:force-handlers handle)))))

(t/deftest ^:async first-connection-failure-preserves-the-error
  (let [failure (js/Error. "first connection failed")
        result  (try
                  (await (worker/start {:concurrency 2 :queue-key "test"
                                        :connect #(throw failure)}))
                  nil
                  (catch :default cause cause))]
    (t/is (identical? failure result))))

(t/deftest ^:async partial-start-disconnects-and-ignores-a-late-pop
  (let [pop          (deferred)
        disconnected (atom 0)
        pushed       (atom 0)
        claimed      (atom 0)
        failure      (js/Error. "second connection failed")
        opens        (atom 0)
        original     api/claim-job
        original-pop worker/poll-once
        old-handle   (atom nil)
        conn         #js {:blpop (fn [_ _] (:promise pop))
                          :lpush (fn [& _] (swap! pushed inc))
                          :disconnect (fn [] (swap! disconnected inc))}
        payload      (js/JSON.stringify #js [(str (uuid/next)) "2026-10-07T09:00:00Z"])]
    (set! api/claim-job (fn [& _] (swap! claimed inc)))
    (set! worker/poll-once (fn [handle conn key on-payload]
                             (compare-and-set! old-handle nil handle)
                             (original-pop handle conn key on-payload)))
    (try
      (let [result (try
                     (await (worker/start {:concurrency 2 :queue-key "test"
                                           :connect (fn []
                                                      (if (= 1 (swap! opens inc))
                                                        conn
                                                        (throw failure)))}))
                     nil
                     (catch :default cause cause))]
        (t/is (identical? failure result))
        (t/is (= 1 @disconnected))
        (let [new-pop (deferred)
              new-conn #js {:blpop (fn [_ _] (:promise new-pop))
                            :disconnect (fn [] ((:resolve new-pop) nil))}
              restarted (await (worker/start {:concurrency 1 :queue-key "test"
                                              :connect (constantly new-conn)}))]
          ((:resolve pop) #js ["test" payload])
          (await (js/Promise.allSettled (clj->js @(:loops @old-handle))))
          (t/is (zero? @claimed))
          (t/is (zero? @pushed))
          (t/is (= 2 @opens))
          (t/is (empty? @(:retries @old-handle)))
          (t/is @(:running restarted))
          (let [stopping (worker/stop restarted)]
            (worker/force-disconnect restarted)
            (await stopping)
            (await (js/Promise.allSettled (clj->js @(:loops restarted)))))))
      (finally
        (set! api/claim-job original)
        (set! worker/poll-once original-pop)))))

(t/deftest ^:async partial-start-observes-disconnect-failures
  (let [pop        (deferred)
        failure    (js/Error. "third connection failed")
        opens      (atom 0)
        closed     (atom [])
        unhandled  (atom [])
        listener   (fn [cause _promise] (swap! unhandled conj cause))
        original   worker/poll-once
        old-handle (atom nil)]
    (.on js/process "unhandledRejection" listener)
    (set! worker/poll-once (fn [handle conn key on-payload]
                             (compare-and-set! old-handle nil handle)
                             (original handle conn key on-payload)))
    (try
      (let [result (try
                     (await (worker/start
                             {:concurrency 3 :queue-key "test"
                              :connect (fn []
                                         (case (swap! opens inc)
                                           1 #js {:blpop (fn [_ _] (:promise pop))
                                                  :disconnect (fn []
                                                                (swap! closed conj :throw)
                                                                (throw (js/Error. "disconnect failed")))}
                                           2 #js {:blpop (fn [_ _] (:promise pop))
                                                  :disconnect (fn []
                                                                (swap! closed conj :reject)
                                                                (js/Promise.reject (js/Error. "disconnect rejected")))}
                                           (throw failure)))}))
                     nil
                     (catch :default cause cause))]
        (t/is (identical? failure result))
        (t/is (= [:throw :reject] @closed))
        ((:resolve pop) nil)
        (await (js/Promise.allSettled (clj->js @(:loops @old-handle))))
        ;; Node reports unhandled rejections before the next event-loop turn.
        (await (js/Promise. (fn [resolve] (js/setImmediate resolve))))
        (t/is (empty? @unhandled)))
      (finally
        (set! worker/poll-once original)
        (.removeListener js/process "unhandledRejection" listener)))))

(t/deftest ^:async late-claim-after-force-never-renders
  (let [claim    (deferred)
        entered  (deferred)
        original api/claim-job
        run      consumer/run-export
        rendered (atom 0)
        pushed   (atom 0)
        payload  (js/JSON.stringify #js [(str (uuid/next)) "2026-10-07T09:00:00Z"])
        conn     #js {:blpop (fn [_ _] (js/Promise.resolve #js ["test" payload]))
                      :lpush (fn [& _] (swap! pushed inc))
                      :disconnect (fn [])}]
    (set! api/claim-job (fn [& _]
                          ((:resolve entered) nil)
                          (:promise claim)))
    (set! consumer/run-export (fn [& _] (swap! rendered inc)))
    (try
      ;; A partial start opens all connections synchronously, before a BLPOP
      ;; continuation can claim. Exercise the same force on a live poller.
      (let [handle (await (worker/start {:concurrency 1 :queue-key "test"
                                         :connect (constantly conn)}))]
        (await (:promise entered))
        (let [stopping (worker/stop handle)]
          (worker/force-disconnect handle)
          ((:resolve claim) {:action :run :name "export-assets"})
          (await stopping)
          (await (js/Promise.allSettled (clj->js @(:loops handle))))
          (t/is (zero? @rendered))
          (t/is (zero? @pushed))
          (t/is (zero? @(:inflight handle)))))
      (finally
        (set! api/claim-job original)
        (set! consumer/run-export run)))))
