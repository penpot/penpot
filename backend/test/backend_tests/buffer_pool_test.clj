;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.buffer-pool-test
  (:require
   [app.config :as cf]
   [app.main :as main]
   [app.setup.buffer-pool :as pool]
   [app.util.blob :as blob]
   [clojure.test :as t]
   [integrant.core :as ig])
  (:import
   java.lang.foreign.MemorySegment
   java.lang.foreign.ValueLayout
   java.util.concurrent.CountDownLatch
   java.util.concurrent.TimeUnit))

(def ^:private single-class
  {:backend :native :classes [{:capacity 64 :slots 1}] :max-bytes 64})

(defn- wait-for
  [^CountDownLatch gate]
  (when-not (.await gate 10 TimeUnit/SECONDS)
    (throw (ex-info "Timed out waiting for test gate" {}))))

(defn- get-result
  [task]
  (let [result (deref task 10000 ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "Timed out waiting for test task" {})))
    result))

(defn- halt
  [p]
  (ig/halt-key! ::pool/pool p))

(defn- get-byte
  [^MemorySegment slot]
  (.get slot ValueLayout/JAVA_BYTE 0))

(t/deftest system-config-builds-the-pool-from-one-variable
  (with-redefs [cf/config (assoc cf/config :blob-buffer-pool "native:1MiB:2")]
    (t/is (= {:backend :native
              :classes [{:capacity 1048576 :slots 2}]
              :max-bytes 2097152}
             (#'main/get-buffer-pool-config)))))

(t/deftest system-config-disables-the-pool-without-the-variable
  (with-redefs [cf/config (dissoc cf/config :blob-buffer-pool)]
    (t/is (nil? (#'main/get-buffer-pool-config)))))

(t/deftest disabled-component
  (let [system (ig/init {::pool/pool nil})]
    (try
      (t/is (nil? (::pool/pool system)))
      (t/is (nil? (pool/get-borrower (::pool/pool system))))
      (t/is (identical? pool/miss (pool/try-use (::pool/pool system) 1 (constantly :unexpected))))
      (finally
        (ig/halt! system)))))

(t/deftest integrant-resume-replaces-the-suspended-native-pool
  (let [config {::pool/pool single-class}
        system (ig/init config)
        old    (::pool/pool system)]
    (try
      (ig/suspend! system)
      (t/is (identical? pool/miss (pool/try-use old 1 (constantly :unexpected))))
      (let [resumed (ig/resume config system)
            new     (::pool/pool resumed)]
        (try
          (t/is (not (identical? old new)))
          (t/is (= 64 (pool/try-use new 1 (fn [^MemorySegment slot] (.byteSize slot)))))
          (finally
            (ig/halt! resumed))))
      (finally
        (ig/halt! system)))))

(defmethod ig/init-key ::dependent
  [_ {:keys [pool observed]}]
  (when observed
    (vreset! observed pool)
    (throw (ex-info "Dependent failed to resume" {}))))

(t/deftest failed-resume-closes-the-partially-built-native-pool
  (let [config   {::pool/pool single-class
                  ::dependent {:pool (ig/ref ::pool/pool)}}
        started  (ig/init config)
        observed (volatile! nil)
        failing  (assoc-in config [::dependent :observed] observed)]
    (try
      (ig/suspend! started)
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (#'main/build-system-with-buffer-cleanup #(ig/resume failing started) started)))
      (t/is (some? @observed))
      (t/is (identical? pool/miss (pool/try-use @observed 1 (constantly :unexpected))))
      (finally
        (ig/halt! started)))))

(t/deftest blob-borrower-translates-only-the-miss-sentinel
  (let [p      (pool/create single-class)
        borrow (pool/get-borrower p)]
    (try
      (t/is (identical? blob/buffer-miss (borrow 65 (constantly :unexpected))))
      (t/is (= ::pool/miss (borrow 64 (constantly ::pool/miss))))
      (t/is (nil? (borrow 64 (constantly nil))))
      (finally
        (halt p)))))

(t/deftest invalid-backend
  (t/is (thrown? IllegalArgumentException
                 (pool/create (assoc single-class :backend :unknown))))
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (ig/init {::pool/pool (assoc single-class :backend nil)}))))

(t/deftest invalid-capacity
  (t/is (thrown? IllegalArgumentException
                 (pool/create (assoc single-class :classes [{:capacity (inc Integer/MAX_VALUE) :slots 1}])))))

(t/deftest invalid-slot-count
  (t/is (thrown? IllegalArgumentException
                 (pool/create (assoc single-class :classes [{:capacity 64 :slots 0}])))))

(t/deftest invalid-budget
  (t/is (thrown? IllegalArgumentException
                 (pool/create (assoc single-class :max-bytes 63)))))

(t/deftest aggregate-slot-count-overflow
  (let [classes (vec (repeat 2 {:capacity 1 :slots Integer/MAX_VALUE}))]
    (t/is (thrown? IllegalArgumentException
                   (pool/create (assoc single-class :classes classes :max-bytes Long/MAX_VALUE))))))

(t/deftest aggregate-byte-budget-overflow
  (let [classes (vec (repeat 3 {:capacity Integer/MAX_VALUE :slots Integer/MAX_VALUE}))]
    (t/is (thrown? IllegalArgumentException
                   (pool/create (assoc single-class :classes classes :max-bytes Long/MAX_VALUE))))))

(t/deftest heap-slots-use-smallest-fitting-capacity-and-preserve-nil-results
  (let [p    (pool/create {:backend :heap
                           :classes [{:capacity 32 :slots 1} {:capacity 8 :slots 1}]
                           :max-bytes 40})
        seen (volatile! nil)]
    (try
      (t/is (nil? (pool/try-use p 8 (fn [^bytes slot]
                                      (vreset! seen (alength slot))
                                      nil))))
      (t/is (= 8 @seen))
      (t/is (= 32 (pool/try-use p 9 (fn [^bytes slot] (alength slot)))))
      (t/is (identical? pool/miss (pool/try-use p 33 (constantly :unexpected))))
      (finally
        (halt p)))))

(t/deftest contending-borrowers-scan-other-slots-and-classes-without-waiting
  (let [p             (pool/create {:backend :native
                                    :classes [{:capacity 8 :slots 2} {:capacity 16 :slots 1}]
                                    :max-bytes 32})
        attempting    (CountDownLatch. 2)
        claimed       (CountDownLatch. 2)
        release       (CountDownLatch. 1)
        claim-slot    @#'pool/claim-slot
        use-slot      (fn [^MemorySegment slot]
                        (.countDown claimed)
                        (wait-for release)
                        [(.byteSize slot) (.address slot)])
        start         #(future (pool/try-use p 8 use-slot))]
    (try
      (with-redefs-fn {#'pool/claim-slot
                       (fn [states ^long index]
                         (when (zero? index)
                           (.countDown attempting)
                           (wait-for attempting))
                         (claim-slot states index))}
        (fn []
          (let [a (start)
                b (start)]
            (try
              (wait-for claimed)
              (t/is (= 16 (get-result (future (pool/try-use p 8 (fn [^MemorySegment slot]
                                                                  (.byteSize slot)))))))
              (t/is (identical? pool/miss
                                (get-result (future (pool/try-use p 17 (constantly :unexpected))))))
              (finally
                (.countDown release)))
            (let [[size-a address-a] (get-result a)
                  [size-b address-b] (get-result b)]
              (t/is (= 8 size-a size-b))
              (t/is (not= address-a address-b))))))
      (finally
        (halt p)))))

(t/deftest saturated-pool-returns-miss-and-reuses-the-same-slot
  (let [p       (pool/create single-class)
        claimed (CountDownLatch. 1)
        release (CountDownLatch. 1)
        address (fn [^MemorySegment slot] (.address slot))
        result  (future (pool/try-use p 64 (fn [slot]
                                             (.countDown claimed)
                                             (wait-for release)
                                             (address slot))))]
    (try
      (try
        (wait-for claimed)
        (t/is (identical? pool/miss (get-result (future (pool/try-use p 64 (constantly :unexpected))))))
        (finally
          (.countDown release)))
      (t/is (= (get-result result) (pool/try-use p 64 address)))
      (finally
        (halt p)))))

(t/deftest callback-failure-returns-the-slot
  (let [p (pool/create single-class)]
    (try
      (t/is (thrown? IllegalStateException
                     (pool/try-use p 64 (fn [_] (throw (IllegalStateException.))))))
      (t/is (= :reused (pool/try-use p 64 (constantly :reused))))
      (finally
        (halt p)))))

(t/deftest interrupted-callback-returns-the-slot
  (let [p         (pool/create single-class)
        claimed   (CountDownLatch. 1)
        blocked   (CountDownLatch. 1)
        borrower  (promise)
        result    (future
                    (try
                      (pool/try-use p 64 (fn [_]
                                           (deliver borrower (Thread/currentThread))
                                           (.countDown claimed)
                                           (wait-for blocked)))
                      (catch InterruptedException _
                        :interrupted)))]
    (try
      (wait-for claimed)
      (.interrupt ^Thread (get-result borrower))
      (t/is (= :interrupted (get-result result)))
      (t/is (= :reused (pool/try-use p 64 (constantly :reused))))
      (finally
        (.countDown blocked)
        (halt p)))))

(t/deftest halt-before-slot-claim-prevents-access
  (let [p          (pool/create single-class)
        attempting (CountDownLatch. 1)
        proceed    (CountDownLatch. 1)
        claim-slot @#'pool/claim-slot]
    (try
      (with-redefs-fn {#'pool/claim-slot
                       (fn [states ^long index]
                         (.countDown attempting)
                         (wait-for proceed)
                         (claim-slot states index))}
        (fn []
          (let [borrow (future (pool/try-use p 64 (constantly :unexpected)))]
            (try
              (wait-for attempting)
              (get-result (future (halt p)))
              (finally
                (.countDown proceed)))
            (t/is (identical? pool/miss (get-result borrow))))))
      (finally
        (halt p)))))

(t/deftest slot-claimed-before-halt-misses-if-admission-is-already-closed
  (let [p                (pool/create single-class)
        claimed          (CountDownLatch. 1)
        draining         (CountDownLatch. 1)
        proceed          (CountDownLatch. 1)
        claim-slot       @#'pool/claim-slot
        await-completion @#'pool/await-completion]
    (try
      (with-redefs-fn {#'pool/claim-slot
                       (fn [states ^long index]
                         (let [owner (claim-slot states index)]
                           (.countDown claimed)
                           (wait-for proceed)
                           owner))
                       #'pool/await-completion
                       (fn [gate]
                         (.countDown draining)
                         (await-completion gate))}
        (fn []
          (let [borrow (future (pool/try-use p 64 (constantly :unexpected)))]
            (wait-for claimed)
            (let [closing (future (halt p))]
              (try
                (wait-for draining)
                (finally
                  (.countDown proceed)))
              (t/is (identical? pool/miss (get-result borrow)))
              (get-result closing)))))
      (finally
        (.countDown proceed)
        (halt p)))))

(t/deftest halt-drains-admitted-reader-before-closing-the-arena
  (let [p            (pool/create single-class)
        entered      (CountDownLatch. 1)
        draining     (CountDownLatch. 1)
        release      (CountDownLatch. 1)
        saved-slot   (promise)
        await-drain  @#'pool/await-completion
        borrow       (future (pool/try-use p 64 (fn [^MemorySegment slot]
                                                  (deliver saved-slot slot)
                                                  (.countDown entered)
                                                  (wait-for release)
                                                  (.set slot ValueLayout/JAVA_BYTE 0 (byte 42))
                                                  (get-byte slot))))]
    (try
      (with-redefs-fn {#'pool/await-completion
                       (fn [gate]
                         (.countDown draining)
                         (await-drain gate))}
        (fn []
          (wait-for entered)
          (let [closing (future (halt p))]
            (try
              (wait-for draining)
              (t/is (identical? pool/miss (pool/try-use p 64 (constantly :unexpected))))
              (t/is (.isAlive (.scope ^MemorySegment (get-result saved-slot))))
              (finally
                (.countDown release)))
            (t/is (= 42 (get-result borrow)))
            (get-result closing))))
      (t/is (thrown? IllegalStateException (get-byte (get-result saved-slot))))
      (halt p)
      (finally
        (.countDown release)
        (halt p)))))

(t/deftest partial-native-allocation-closes-the-shared-arena
  (let [allocate @#'pool/allocate-slot
        saved    (volatile! nil)]
    (with-redefs-fn {#'pool/allocate-slot
                     (fn [arena capacity]
                       (if @saved
                         (throw (IllegalStateException. "Allocation failed"))
                         (vreset! saved (allocate arena capacity))))}
      (fn []
        (t/is (thrown-with-msg? IllegalStateException #"Allocation failed"
                                (pool/create (assoc single-class
                                                    :classes [{:capacity 32 :slots 2}]))))))
    (t/is (thrown? IllegalStateException (get-byte @saved)))))

(t/deftest integrant-resume-replaces-the-suspended-pool
  (let [config   {::pool/pool single-class}
        original (ig/init config)
        p        (::pool/pool original)
        segment  (volatile! nil)]
    (try
      (pool/try-use p 1 #(vreset! segment %))
      (ig/suspend! original)
      (t/is (thrown? IllegalStateException (get-byte @segment)))
      (t/is (identical? pool/miss (pool/try-use p 1 (constantly :unexpected))))
      (let [resumed (ig/resume config original)]
        (try
          (t/is (not (identical? p (::pool/pool resumed))))
          (t/is (= 0 (pool/try-use (::pool/pool resumed) 1 get-byte)))
          (finally
            (ig/halt! resumed))))
      (finally
        (ig/halt! original)))))
