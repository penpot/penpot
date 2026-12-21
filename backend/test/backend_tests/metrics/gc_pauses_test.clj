;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.metrics.gc-pauses-test
  (:require
   [app.config :as cf]
   [app.main :as main]
   [app.metrics :as mtx]
   [app.metrics.gc-pauses :as gc]
   [clojure.test :as t]
   [integrant.core :as ig])
  (:import
   io.prometheus.client.CollectorRegistry))

(defrecord FakeSource [events handlers starts ready closed]
  gc/IPauseSource
  (enable-event [_ name]
    (swap! events conj name))

  (on-event [_ name handler]
    (swap! handlers assoc name handler))

  (start-source [_]
    (swap! starts inc)
    (deliver ready true))

  (close-source [_]
    (reset! closed true)))

(defrecord FailingStartSource [events handlers attempted]
  gc/IPauseSource
  (enable-event [_ name]
    (swap! events conj name))

  (on-event [_ name handler]
    (swap! handlers assoc name handler))

  (start-source [_]
    (deliver attempted true)
    (throw (ex-info "start failed" {})))

  (close-source [_]
    nil))

(defrecord ClosingSource [events handlers fired]
  gc/IPauseSource
  (enable-event [_ name]
    (swap! events conj name))

  (on-event [_ name handler]
    (swap! handlers assoc name handler))

  (start-source [_]
    nil)

  (close-source [_]
    (when (compare-and-set! fired false true)
      (when-let [handler (get @handlers "jdk.GCPhasePause")]
        (handler {:gc-id 9 :millis 3.0})))))

(def ^:private event-reader
  {:gc-id :gc-id
   :name :name
   :millis :millis})

(def ^:private failing-reader
  {:gc-id (fn [event]
            (if (:bad event)
              (throw (ex-info "bad gc id" {}))
              (:gc-id event)))
   :name :name
   :millis :millis})

(defn- make-source
  []
  (->FakeSource (atom []) (atom {}) (atom 0) (promise) (atom false)))

(defn- make-metrics
  []
  (ig/init-key :app.metrics/metrics {:default main/default-metrics}))

(defn- wait-for
  [promise-value]
  (boolean (deref promise-value 2000 false)))

(defn- sample-count
  [metrics gc-name]
  (.getSampleValue ^CollectorRegistry (mtx/get-registry metrics)
                   "penpot_jvm_gc_pause_milliseconds_count"
                   (into-array String ["gc"])
                   (into-array String [gc-name])))

(defn- sample-bucket
  [metrics gc-name le]
  (.getSampleValue ^CollectorRegistry (mtx/get-registry metrics)
                   "penpot_jvm_gc_pause_milliseconds_bucket"
                   (into-array String ["gc" "le"])
                   (into-array String [gc-name (str le)])))

(defn- start-listener
  ([metrics source]
   (start-listener metrics source event-reader))

  ([metrics source reader]
   (ig/init-key ::gc/listener
                {::mtx/metrics metrics
                 ::gc/enabled true
                 ::gc/source source
                 ::gc/event-reader reader})))

(defn- fire
  [source event-name event]
  ((get @(:handlers source) event-name) event))

(defn- label-for
  [jvm-name]
  (let [state (atom (gc/new-state))]
    (gc/handle-collection state 1 jvm-name)
    (ffirst (gc/handle-pause state 1 1.0))))

(t/deftest known-gc-name-records-the-pause-immediately
  (let [state (atom (gc/new-state))]
    (gc/handle-collection state 1 "G1New")
    (t/is (= [["g1-new" 2.5]] (gc/handle-pause state 1 2.5)))
    (t/is (empty? (:pending @state)))))

(t/deftest pause-waits-for-the-collection-event-instead-of-expiring
  (let [state (atom (gc/new-state))]
    (t/is (empty? (gc/handle-pause state 7 1.25)))
    (t/is (= 1 (count (:pending @state))))
    (t/is (= [["g1-old" 1.25]] (gc/handle-collection state 7 "G1Old")))
    (t/is (empty? (:pending @state)))))

(t/deftest pending-buffer-is-bounded
  (let [state (atom (gc/new-state))
        observations (vec (mapcat #(gc/handle-pause state % 1.0)
                                  (range 129)))]
    (t/is (= 1 (count observations)))
    (t/is (= "unknown" (ffirst observations)))
    (t/is (= 128 (count (:pending @state))))))

(t/deftest gc-name-cache-is-bounded
  (let [state (atom (gc/new-state))]
    (doseq [id (range 129)]
      (gc/handle-collection state id "G1New"))
    (t/is (= 128 (count (:names @state))))
    (t/is (empty? (gc/handle-pause state 0 1.0)))
    (t/is (= [["g1-new" 1.0]] (gc/handle-pause state 128 1.0)))))

(t/deftest gc-labels-are-kebab-case-and-keep-the-gc-letter
  (t/is (= "g1-old" (label-for "G1Old")))
  (t/is (= "shenandoah" (label-for "Shenandoah")))
  (t/is (= "z-minor" (label-for "ZGC Minor")))
  (t/is (= "z-major" (label-for "ZGC Major")))
  (t/is (= "parallel-scavenge" (label-for "ParallelScavenge")))
  (t/is (= "def-new" (label-for "DefNew")))
  (t/is (= "serial-old" (label-for "SerialOld"))))

(t/deftest disabled-listener-does-not-open-a-stream
  (let [source (make-source)
        metrics (make-metrics)
        component (ig/init-key ::gc/listener
                               {::mtx/metrics metrics
                                ::gc/enabled false
                                ::gc/source source})]
    (t/is (empty? @(:events source)))
    (t/is (zero? @(:starts source)))
    (ig/halt-key! ::gc/listener component)))

(t/deftest default-flag-absent-does-not-open-a-stream
  (let [source (make-source)
        metrics (make-metrics)]
    (binding [cf/flags #{}]
      (let [component (ig/init-key ::gc/listener
                                   {::mtx/metrics metrics
                                    ::gc/source source})]
        (t/is (empty? @(:events source)))
        (t/is (zero? @(:starts source)))
        (ig/halt-key! ::gc/listener component)))))

(t/deftest default-flag-present-opens-a-stream
  (let [source (make-source)
        metrics (make-metrics)]
    (binding [cf/flags #{:gc-pause-metrics}]
      (let [component (ig/init-key ::gc/listener
                                   {::mtx/metrics metrics
                                    ::gc/source source})]
        (try
          (t/is (wait-for (:ready source)))
          (t/is (= 1 @(:starts source)))
          (t/is (= #{"jdk.GCPhasePause" "jdk.GarbageCollection"}
                   (set @(:events source))))
          (finally
            (ig/halt-key! ::gc/listener component)))))))

(t/deftest enabled-listener-records-fractional-milliseconds-and-stops
  (let [source (make-source)
        metrics (make-metrics)
        component (start-listener metrics source)]
    (try
      (t/is (wait-for (:ready source)))
      (t/is (= #{"jdk.GCPhasePause" "jdk.GarbageCollection"}
               (set @(:events source))))
      (t/is (= 1 @(:starts source)))

      (fire source "jdk.GarbageCollection" {:gc-id 1 :name "ShenandoahG1"})
      (fire source "jdk.GCPhasePause" {:gc-id 1 :millis 0.75})

      (t/is (= 0.0 (sample-bucket metrics "shenandoah-g1" 0.5)))
      (t/is (= 1.0 (sample-bucket metrics "shenandoah-g1" 1.0)))
      (finally
        (ig/halt-key! ::gc/listener component)))))

(t/deftest halting-flushes-pending-pauses-once
  (let [source (make-source)
        metrics (make-metrics)
        component (start-listener metrics source)]
    (fire source "jdk.GCPhasePause" {:gc-id 9 :millis 3.0})
    (ig/halt-key! ::gc/listener component)
    (t/is (= 1.0 (sample-count metrics "unknown")))))

(t/deftest halting-flushes-pauses-delivered-during-close
  (let [source (->ClosingSource (atom []) (atom {}) (atom false))
        metrics (make-metrics)
        component (start-listener metrics source)]
    (try
      (ig/halt-key! ::gc/listener component)
      (t/is (= 1.0 (sample-count metrics "unknown")))
      (finally
        (ig/halt-key! ::gc/listener component)))))

(t/deftest a-bad-event-does-not-stop-later-observations
  (let [source (make-source)
        metrics (make-metrics)
        component (start-listener metrics source failing-reader)]
    (try
      (fire source "jdk.GCPhasePause" {:bad true})
      (fire source "jdk.GarbageCollection" {:gc-id 2 :name "G1New"})
      (fire source "jdk.GCPhasePause" {:gc-id 2 :millis 2.0})
      (t/is (= 1.0 (sample-count metrics "g1-new")))
      (t/is (nil? (sample-count metrics "unknown")))
      (finally
        (ig/halt-key! ::gc/listener component)))))

(t/deftest a-failing-start-source-does-not-break-halt
  (let [source (->FailingStartSource (atom []) (atom {}) (promise))
        metrics (make-metrics)
        component (start-listener metrics source)]
    (t/is (wait-for (:attempted source)))
    (t/is (nil? (ig/halt-key! ::gc/listener component)))))
