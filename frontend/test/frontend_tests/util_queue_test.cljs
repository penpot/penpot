;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util-queue-test
  (:require
   [app.util.queue :as q]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]))

(defn- same-key?
  [request item]
  (= (unchecked-get request "key")
     (unchecked-get item "key")))

(defn- new-queue
  []
  ;; A high threshold lets queued items run back to back.
  (q/create same-key? 10000))

(defn- request
  [key tag]
  #js {:key key :tag tag})

(defn- work
  "Returns a render fn that records `id` in `calls` and emits it."
  [calls id]
  (fn []
    (swap! calls conj id)
    (rx/of id)))

(defn- collect
  "Returns a promise resolving with the values `ob` emitted."
  [ob]
  (let [values (atom [])]
    (-> (async/observe ob :on-next #(swap! values conj %) :timeout-ms 5000)
        (.then (fn [_] @values)))))

(defn- pending
  [queue]
  (.-length (unchecked-get queue "items")))

(defn- never-work
  "Returns a work fn that records `id` and returns a stream that stays
  open with no values."
  [calls id]
  (fn []
    (swap! calls conj id)
    (rx/subject)))

(defn- track
  "Subscribes synchronously and records emitted values and termination.
  The returned `:dispose` fn releases the subscription on every path."
  [ob]
  (let [values (atom [])
        state  (atom nil)
        sub    (atom nil)]
    (reset! sub (rx/subs! #(swap! values conj %)
                          #(reset! state :error)
                          #(reset! state :complete)
                          ob))
    {:values values
     :state  state
     :dispose #(when-let [s @sub] (rx/dispose! s))}))

(t/deftest ^:async matching-requests-share-one-run-of-the-latest-work
  ;; Scenario: two requests for the same key are queued before the queue
  ;; runs. Proves: one item is queued, only the latest work runs, and
  ;; both callers receive its result.
  (let [queue (new-queue)
        calls (atom [])
        req-1 (q/enqueue-unique queue (request "a" "component") (work calls :first))
        req-2 (q/enqueue-unique queue (request "a" "component") (work calls :second))]
    (t/is (= 1 (pending queue)))
    (let [results (await (js/Promise.all #js [(collect req-1) (collect req-2)]))]
      (t/is (= [[:second] [:second]] (js->clj results)))
      (t/is (= [:second] @calls)))
    (q/clear! queue)))

(t/deftest ^:async different-requests-run-separately
  ;; Scenario: two requests with different keys. Proves: both are queued
  ;; and each caller receives its own result.
  (let [queue (new-queue)
        calls (atom [])
        a     (q/enqueue-unique queue (request "a" "component") (work calls :a))
        b     (q/enqueue-unique queue (request "b" "component") (work calls :b))]
    (t/is (= 2 (pending queue)))
    (let [results (await (js/Promise.all #js [(collect a) (collect b)]))]
      (t/is (= [[:a] [:b]] (js->clj results)))
      (t/is (= [:a :b] @calls)))
    (q/clear! queue)))

(t/deftest ^:async frame-requests-run-first-and-merge
  ;; Scenario: a component request, then two frame requests for the same
  ;; key. Proves: the frames merge into one item that runs before the
  ;; component, using the latest frame work.
  (let [queue     (new-queue)
        calls     (atom [])
        component (q/enqueue-unique queue (request "a" "component") (work calls :component))
        frame-1   (q/enqueue-unique queue (request "b" "frame") (work calls :frame-1))
        frame-2   (q/enqueue-unique queue (request "b" "frame") (work calls :frame-2))]
    (t/is (= 2 (pending queue)))
    (let [results (await (js/Promise.all #js [(collect component)
                                              (collect frame-1)
                                              (collect frame-2)]))]
      (t/is (= [[:component] [:frame-2] [:frame-2]] (js->clj results)))
      (t/is (= [:frame-2 :component] @calls)))
    (q/clear! queue)))

(t/deftest ^:async request-after-run-starts-is-queued-again
  ;; Scenario: a second matching request arrives once the first one has
  ;; left the queue. Proves: it is queued as new work, not merged into
  ;; work that already ran.
  (let [queue (new-queue)
        calls (atom [])
        req-1 (q/enqueue-unique queue (request "a" "component") (work calls :first))]
    (t/is (= [:first] (await (collect req-1))))
    (let [req-2 (q/enqueue-unique queue (request "a" "component") (work calls :second))]
      (t/is (= 1 (pending queue)))
      (t/is (= [:second] (await (collect req-2))))
      (t/is (= [:first :second] @calls)))
    (q/clear! queue)))

(t/deftest clearing-a-pending-request-completes-it-without-value
  ;; Scenario: a request is queued with work that never runs, then the
  ;; queue is cleared. Proves: the caller terminates with no value and
  ;; the discarded work never starts.
  (let [queue (new-queue)
        calls (atom [])
        req   (q/enqueue-unique queue (request "a" "component")
                                (never-work calls :a))
        obs   (track req)]
    (t/is (= 1 (pending queue)))
    (q/clear! queue)
    (t/is (= :complete @(:state obs)))
    (t/is (empty? @(:values obs)))
    (t/is (empty? @calls))
    (t/is (= 0 (pending queue)))
    ((:dispose obs))))

(t/deftest clearing-completes-every-pending-request
  ;; Scenario: two requests with different keys are queued, then the
  ;; queue is cleared. Proves: both callers terminate.
  (let [queue (new-queue)
        calls (atom [])
        a     (q/enqueue-unique queue (request "a" "component")
                                (never-work calls :a))
        b     (q/enqueue-unique queue (request "b" "component")
                                (never-work calls :b))
        oa    (track a)
        ob    (track b)]
    (t/is (= 2 (pending queue)))
    (q/clear! queue)
    (t/is (= :complete @(:state oa)))
    (t/is (= :complete @(:state ob)))
    (t/is (empty? @calls))
    ((:dispose oa))
    ((:dispose ob))))

(t/deftest clearing-completes-merged-callers
  ;; Scenario: two requests for the same key merge into one pending item,
  ;; then the queue is cleared. Proves: both callers terminate.
  (let [queue (new-queue)
        calls (atom [])
        a     (q/enqueue-unique queue (request "a" "component")
                                (never-work calls :first))
        b     (q/enqueue-unique queue (request "a" "component")
                                (never-work calls :second))
        oa    (track a)
        ob    (track b)]
    (t/is (= 1 (pending queue)))
    (q/clear! queue)
    (t/is (= :complete @(:state oa)))
    (t/is (= :complete @(:state ob)))
    ((:dispose oa))
    ((:dispose ob))))

(t/deftest ^:async enqueue-after-clear-still-runs
  ;; Scenario: a request is cleared, then a new request arrives. Proves:
  ;; the queue keeps working after it is emptied.
  (let [queue (new-queue)
        calls (atom [])
        stale (q/enqueue-unique queue (request "a" "component")
                                (never-work calls :a))
        obs   (track stale)]
    (q/clear! queue)
    (let [fresh (q/enqueue-unique queue (request "b" "component") (work calls :b))]
      (t/is (= [:b] (await (collect fresh))))
      (t/is (= [:b] @calls)))
    ((:dispose obs))))

(t/deftest ^:async clearing-leaves-started-work-running
  ;; Scenario: one request has started rendering while another is still
  ;; pending, then the queue is cleared. Proves: the pending caller
  ;; terminates and the started render keeps delivering its result.
  (let [queue       (new-queue)
        calls       (atom [])
        started?    (atom false)
        started-s   (rx/subject)
        result-s    (rx/subject)
        started     (q/enqueue-unique
                     queue (request "a" "component")
                     (fn []
                       (swap! calls conj :a)
                       (reset! started? true)
                       (rx/push! started-s :started)
                       result-s))
        pending-req (q/enqueue-unique queue (request "b" "component")
                                      (never-work calls :b))
        obs-a       (track started)
        obs-b       (track pending-req)]
    (await (async/wait-for #(true? @started?) "queue started the render"
                           {:signal started-s :timeout-ms 5000}))
    (t/is (true? @started?))
    (t/is (= 1 (pending queue)))
    (q/clear! queue)
    (t/is (= :complete @(:state obs-b)))
    (t/is (nil? @(:state obs-a)))
    (rx/push! result-s :late)
    (rx/end! result-s)
    (t/is (= [:late] @(:values obs-a)))
    (t/is (= :complete @(:state obs-a)))
    ((:dispose obs-a))
    ((:dispose obs-b))))

(t/deftest ^:async enqueue-from-completion-survives-clear
  ;; Scenario: a completion callback enqueues new work while `clear!`
  ;; runs. Proves: the detached items are notified after the queue is
  ;; emptied, so the new request is not discarded.
  (let [queue   (new-queue)
        calls   (atom [])
        values  (atom [])
        state   (atom nil)
        fresh   (atom nil)
        sub     (atom nil)
        stale   (q/enqueue-unique queue (request "a" "component")
                                  (never-work calls :a))]
    (reset! sub (rx/subs! #(swap! values conj %)
                          #(reset! state :error)
                          (fn []
                            (reset! state :complete)
                            (reset! fresh (q/enqueue-unique
                                           queue (request "b" "component")
                                           (work calls :b))))
                          stale))
    (q/clear! queue)
    (t/is (= :complete @state))
    (t/is (= 1 (pending queue)))
    (t/is (some? @fresh))
    (t/is (empty? @values))
    (t/is (empty? @calls))
    (t/is (= [:b] (await (collect @fresh))))
    (rx/dispose! @sub)))

(t/deftest ^:async enqueue-from-completion-with-same-key-survives-clear
  ;; Scenario: a completion callback enqueues work with the same key as the
  ;; discarded item. Proves: the discarded item is already detached, so the
  ;; new request does not merge into a finished subject and runs its work.
  (let [queue   (new-queue)
        calls   (atom [])
        values  (atom [])
        state   (atom nil)
        fresh   (atom nil)
        sub     (atom nil)
        stale   (q/enqueue-unique queue (request "a" "component")
                                  (never-work calls :stale))]
    (reset! sub (rx/subs! #(swap! values conj %)
                          #(reset! state :error)
                          (fn []
                            (reset! state :complete)
                            (reset! fresh (q/enqueue-unique
                                           queue (request "a" "component")
                                           (work calls :fresh))))
                          stale))
    (q/clear! queue)
    (t/is (= :complete @state))
    (t/is (empty? @values))
    (t/is (= 1 (pending queue)))
    (t/is (some? @fresh))
    (t/is (= [:fresh] (await (collect @fresh))))
    (t/is (= [:fresh] @calls))
    (rx/dispose! @sub)))

(t/deftest clearing-twice-is-harmless
  ;; Scenario: `clear!` runs twice on the same queue. Proves: a second
  ;; clear does not fail and the first clear still terminated its caller.
  (let [queue (new-queue)
        calls (atom [])
        req   (q/enqueue-unique queue (request "a" "component")
                                (never-work calls :a))
        obs   (track req)]
    (q/clear! queue)
    (q/clear! queue)
    (t/is (= :complete @(:state obs)))
    (t/is (= 0 (pending queue)))
    ((:dispose obs))))
