;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.setup.buffer-pool
  "Fixed scratch buffers for synchronous, exclusive use."
  (:require
   [app.metrics :as mtx]
   [app.util.blob :as blob]
   [integrant.core :as ig])
  (:import
   java.lang.foreign.Arena
   java.util.Arrays
   java.util.concurrent.atomic.AtomicBoolean
   java.util.concurrent.atomic.AtomicIntegerArray
   java.util.concurrent.CountDownLatch))

(def miss
  "Identity sentinel returned when no slot can be used."
  (Object.))

(deftype ^:private BufferPool
         [^ints capacities
          ^objects buffers
          ^AtomicIntegerArray states
          ^AtomicBoolean closing
          ^CountDownLatch drained
          ^CountDownLatch closed
          ^Arena arena])

(defn- positive-integer-within?
  [x limit]
  (and (integer? x) (<= 1 x limit)))

(defn- validate-config
  [{:keys [backend classes max-bytes]}]
  (when-not (#{:heap :native} backend)
    (throw (IllegalArgumentException. "Buffer pool backend must be :heap or :native")))
  (when-not (positive-integer-within? max-bytes Long/MAX_VALUE)
    (throw (IllegalArgumentException. "Buffer pool budget must be a positive long")))
  (when-not (and (vector? classes) (seq classes))
    (throw (IllegalArgumentException. "Buffer pool requires at least one size class")))
  (doseq [{:keys [capacity slots]} classes]
    (when-not (and (positive-integer-within? capacity Integer/MAX_VALUE)
                   (positive-integer-within? slots Integer/MAX_VALUE))
      (throw (IllegalArgumentException. "Buffer pool capacities and slot counts must be positive ints"))))
  (when (> (transduce (map (fn [{:keys [capacity slots]}] (*' capacity slots))) +' 0 classes) max-bytes)
    (throw (IllegalArgumentException. "Buffer pool exceeds its output byte budget")))
  (let [slots (transduce (map :slots) +' 0 classes)]
    (when (> slots Integer/MAX_VALUE)
      (throw (IllegalArgumentException. "Buffer pool has too many slots")))
    (int slots)))

(defn- allocate-slot
  [^Arena arena capacity]
  (if arena
    (.allocate arena (long capacity))
    (byte-array (int capacity))))

(defn create
  "Build a pool and reserve every output slot. A nil config disables the pool."
  [config]
  (when (some? config)
    (let [slots      (validate-config config)
          capacities (int-array slots)
          buffers    (object-array slots)
          arena      (when (= :native (:backend config)) (Arena/ofShared))]
      (try
        (loop [classes (seq (sort-by :capacity (:classes config)))
               start   0]
          (when-let [{:keys [capacity slots]} (first classes)]
            (let [end (+ start (long slots))]
              (loop [index start]
                (when (< index end)
                  (aset-int capacities index (int capacity))
                  (aset buffers (int index) (allocate-slot arena capacity))
                  (recur (inc index))))
              (recur (next classes) end))))
        (BufferPool. capacities buffers (AtomicIntegerArray. (int slots))
                     (AtomicBoolean.) (CountDownLatch. slots) (CountDownLatch. 1) arena)
        (catch Throwable cause
          (when arena
            (try
              (.close arena)
              (catch Throwable cleanup
                (.addSuppressed cause cleanup))))
          (throw cause))))))

(defn- get-first-fit
  ^long [^ints capacities ^long size]
  (loop [lo 0
         hi (long (alength capacities))]
    (if (< lo hi)
      (let [mid (+ lo (unsigned-bit-shift-right (- hi lo) 1))]
        (if (< (aget capacities (int mid)) size)
          (recur (inc mid) hi)
          (recur lo mid)))
      lo)))

;; Each slot is free (0), owned (1), or retired by halt (2).
(defn- claim-slot
  [^AtomicIntegerArray states ^long index]
  (.compareAndSet states (int index) 0 1))

(defn- release-slot
  [^BufferPool pool ^long index]
  (when-not (.compareAndSet ^AtomicIntegerArray (.-states pool) (int index) 1 0)
    ;; Halt retired this slot while it was owned; only its owner can drain it.
    (.countDown ^CountDownLatch (.-drained pool))))

(defn try-use-with-capacity
  "Like `try-use`, but passes the claimed slot capacity to the callback."
  [^BufferPool pool size use-slot]
  (if (and pool (not (.get ^AtomicBoolean (.-closing pool))))
    (let [^ints capacities (.-capacities pool)
          end              (alength capacities)]
      (loop [index (get-first-fit capacities (long size))]
        (if (< index end)
          (if (claim-slot (.-states pool) index)
            (try
              ;; Register the claim before checking admission again. Halt first
              ;; closes admission, then drains any registered claims.
              (if (.get ^AtomicBoolean (.-closing pool))
                miss
                (use-slot (aget ^objects (.-buffers pool) (int index))
                          (aget capacities (int index))))
              (finally
                (release-slot pool index)))
            (recur (inc index)))
          miss)))
    miss))

(defn try-use
  "Call use-slot with an exclusive byte array or MemorySegment and return its
  result, including nil. The callback must not retain or expose the buffer or
  any view of it. Return miss without waiting if no fitting slot can be used."
  [pool size use-slot]
  (try-use-with-capacity pool size (fn [scratch _] (use-slot scratch))))

(defn get-borrower
  "Adapt a pool to the blob decoder callback. With metrics, observe the
  requested size even if the pool is disabled. Without either, return nil."
  ([pool]
   (get-borrower pool nil))
  ([^BufferPool pool metrics]
   (if pool
     (let [^ints capacities (.-capacities pool)
           max-capacity    (aget capacities (dec (alength capacities)))]
       (fn [size decode]
         (let [result (try-use-with-capacity
                       pool size
                       (if metrics
                         (fn [scratch capacity]
                           (mtx/run! metrics :id :blob-buffer-pool-hits
                                     :labels [(str capacity)] :inc 1)
                           (mtx/run! metrics :id :blob-v4-scratch-bytes
                                     :labels ["pool" "none"] :val size)
                           (decode scratch))
                         (fn [scratch _] (decode scratch))))]
           (if (identical? result miss)
             (do
               (when metrics
                 (let [^AtomicBoolean closing (.-closing pool)
                       reason (cond
                                (> size max-capacity) "size"
                                (.get closing) "closing"
                                :else "contention")]
                   (mtx/run! metrics :id :blob-v4-scratch-bytes
                             :labels ["temporary" reason] :val size)))
               blob/buffer-miss)
             result))))
     (when metrics
       (fn [size _]
         (mtx/run! metrics :id :blob-v4-scratch-bytes
                   :labels ["temporary" "disabled"] :val size)
         blob/buffer-miss)))))

(defn- await-completion
  [^CountDownLatch gate]
  (loop [interrupted false]
    (if (try
          (.await gate)
          true
          (catch InterruptedException _
            false))
      (when interrupted
        (.interrupt (Thread/currentThread)))
      (recur true))))

(defn- halt
  [^BufferPool pool]
  (when pool
    (if (.compareAndSet ^AtomicBoolean (.-closing pool) false true)
      (let [^AtomicIntegerArray states  (.-states pool)
            ^CountDownLatch     drained (.-drained pool)]
        (try
          (dotimes [index (.length states)]
            (when (zero? (.getAndSet states index 2))
              (.countDown drained)))
          (await-completion drained)
          (when-let [^Arena arena (.-arena pool)]
            (.close arena))
          (finally
            (Arrays/fill ^objects (.-buffers pool) nil)
            (.countDown ^CountDownLatch (.-closed pool)))))
      (await-completion (.-closed pool)))))

(defmethod ig/init-key ::pool
  [_ config]
  (create config))

(defmethod ig/halt-key! ::pool
  [_ pool]
  (halt pool))
