;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.metrics.gc-pauses
  "Publishes individual JVM garbage collection pause durations from the
  in-process JFR event stream."
  (:require
   [app.common.logging :as l]
   [app.config :as cf]
   [app.metrics :as mtx]
   [clojure.string :as cstr]
   [cuerdas.core :as str]
   [integrant.core :as ig]
   [promesa.exec :as px])
  (:import
   [java.time Duration]
   [java.util.function Consumer]
   [jdk.jfr.consumer RecordedEvent RecordingStream]))

(set! *warn-on-reflection* true)

(def ^:private pause-event "jdk.GCPhasePause")
(def ^:private collection-event "jdk.GarbageCollection")
(def ^:private max-entries 128)

(defprotocol IPauseSource
  (enable-event [this event-name])
  (on-event [this event-name handler])
  (start-source [this])
  (close-source [this]))

(deftype JfrSource [^RecordingStream stream]
  IPauseSource
  (enable-event [_ event-name]
    (.enable stream ^String event-name)
    nil)

  (on-event [_ event-name handler]
    (.onEvent stream ^String event-name
              (reify Consumer
                (accept [_ event] (handler event))))
    nil)

  (start-source [_]
    (.start stream))

  (close-source [_]
    (.close stream)))

(defn- new-source []
  (JfrSource. (RecordingStream.)))

(def ^:private jfr-event-reader
  {:gc-id (fn [^RecordedEvent event] (long (.getValue event "gcId")))
   :name (fn [^RecordedEvent event]
           (if-let [value (.getValue event "name")]
             (str value)
             "unknown"))
   :millis (fn [^RecordedEvent event]
             (/ (double (.toNanos ^Duration (.getDuration event))) 1000000.0))})

(defn new-state
  "The initial correlation state. `names` and `pending` are both bounded by
  `max-entries`; `name-order` tracks insertion for eviction."
  []
  {:names {}
   :name-order []
   :pending []
   :next-seq 0})

(defn- kebab-name
  [value]
  (let [name (str value)
        name (if (cstr/starts-with? name "ZGC")
               (cstr/replace-first name "ZGC" "Z")
               name)]
    (str/kebab name)))

(defn- trim-names
  [state gc-id name]
  (let [names (assoc (:names state) gc-id name)]
    (if (contains? (:names state) gc-id)
      (assoc state :names names)
      (let [order (conj (:name-order state) gc-id)]
        (if (> (count order) max-entries)
          (-> state
              (assoc :names (dissoc names (nth order 0)))
              (assoc :name-order (subvec order 1)))
          (assoc state :names names :name-order order))))))

(defn- trim-pending
  [pending]
  (if (> (count pending) max-entries)
    (subvec pending (- (count pending) max-entries))
    pending))

(defn handle-collection
  "Remember the kebab-case GC name for `gc-id` and emit every pause that was
  buffered for that id."
  [state gc-id jvm-name]
  (locking state
    (let [name (kebab-name jvm-name)
          [old _] (swap-vals! state
                              (fn [current]
                                (-> current
                                    (trim-names gc-id name)
                                    (update :pending
                                            (fn [pending]
                                              (into [] (remove #(= gc-id (:id %))) pending))))))]
      (mapv (fn [pending] [name (:millis pending)])
            (filter #(= gc-id (:id %)) (:pending old))))))

(defn handle-pause
  "Record a pause when its GC name is known, otherwise buffer it by `gc-id`.
  A pending pause waits for its collection event, buffer overflow or halt:
  an overfull buffer emits its oldest entry with the `unknown` label."
  [state gc-id millis]
  (locking state
    (let [[old new] (swap-vals! state
                                (fn [current]
                                  (if (contains? (:names current) gc-id)
                                    current
                                    (let [entry {:id gc-id
                                                 :millis millis
                                                 :seq (:next-seq current)}]
                                      (-> current
                                          (assoc :pending
                                                 (trim-pending (conj (:pending current) entry)))
                                          (update :next-seq inc))))))]
      (if-let [name (get (:names new) gc-id)]
        [[name millis]]
        (let [kept (set (map :seq (:pending new)))
              dropped (remove #(contains? kept (:seq %)) (:pending old))]
          (mapv (fn [pending] ["unknown" (:millis pending)]) dropped))))))

(defn drain-pending
  "Emit every remaining buffered pause once, for use on halt."
  [state]
  (locking state
    (let [[old new] (swap-vals! state #(assoc % :pending []))
          kept (set (map :seq (:pending new)))
          pending (remove #(contains? kept (:seq %)) (:pending old))]
      (mapv (fn [entry] ["unknown" (:millis entry)]) pending))))

(defn- make-reporter
  []
  (let [seen (atom #{})]
    (fn [hint cause]
      (if (contains? @seen hint)
        (l/dbg :hint hint :cause cause)
        (do
          (swap! seen conj hint)
          (l/wrn :hint hint :cause cause))))))

(defmethod ig/assert-key ::listener
  [_ params]
  (assert (mtx/metrics? (::mtx/metrics params)) "expect valid metrics instance"))

(defmethod ig/init-key ::listener
  [_ {:keys [::mtx/metrics ::source ::event-reader ::enabled]
      :or {event-reader jfr-event-reader
           enabled (contains? cf/flags :gc-pause-metrics)}}]
  (if-not enabled
    {::mtx/metrics metrics}
    (let [state (atom (new-state))
          source (or source (new-source))
          reader (merge jfr-event-reader event-reader)
          report (make-reporter)
          emit (fn [observations]
                 (doseq [[name millis] observations]
                   (mtx/run! metrics
                             :id :gc-pause
                             :val millis
                             :labels [name])))
          guarded (fn [hint f]
                    (try
                      (emit (f))
                      (catch Throwable cause
                        (report hint cause))))
          on-collection
          (fn [event]
            (guarded "unable to record gc collection"
                     #(handle-collection state
                                         ((:gc-id reader) event)
                                         ((:name reader) event))))

          on-pause
          (fn [event]
            (guarded "unable to record gc pause"
                     #(handle-pause state
                                    ((:gc-id reader) event)
                                    ((:millis reader) event))))]

      (enable-event source pause-event)
      (enable-event source collection-event)
      (on-event source collection-event on-collection)
      (on-event source pause-event on-pause)

      (let [thread (px/thread
                     {:name "penpot/gc-pause-stream"}
                     (try
                       (start-source source)
                       (catch Throwable cause
                         (report "unable to start gc pause stream" cause))))]
        {::mtx/metrics metrics
         ::source source
         ::thread thread
         ::state state
         ::emit emit
         ::report report}))))

(defmethod ig/halt-key! ::listener
  [_ {:keys [::source ::thread ::state ::emit ::report]}]
  (when source
    (try
      (close-source source)
      (catch Throwable cause
        (report "unable to close gc pause stream" cause)))
    (try
      (emit (drain-pending state))
      (catch Throwable cause
        (report "unable to flush gc pauses on halt" cause)))
    (when thread
      (px/interrupt! thread))))
