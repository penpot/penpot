;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-objects-codec
  "Measure the product codec in a dedicated, heap-capped JVM, without services.
  Compare arms with the same corpus, heap cap, readers, cycles and phase."
  (:require
   [app.common.fressian :as fres]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.setup.buffer-pool :as pool]
   [app.util.blob :as blob]
   [clojure.data.fressian :as cfres]
   [clojure.java.io :as io]
   [integrant.core :as ig]
   [save-validation-product :as product])
  (:import
   com.github.luben.zstd.ZstdInputStream
   com.sun.management.ThreadMXBean
   java.io.ByteArrayInputStream
   java.io.File
   java.io.OutputStream
   java.lang.management.GarbageCollectorMXBean
   java.lang.management.ManagementFactory
   java.nio.ByteBuffer
   java.nio.file.Files
   java.nio.file.Path
   java.security.DigestInputStream
   java.security.MessageDigest
   java.util.concurrent.Callable
   java.util.concurrent.CountDownLatch
   java.util.concurrent.Executors
   java.util.concurrent.ExecutorService
   java.util.concurrent.Future
   java.util.concurrent.ScheduledExecutorService
   java.util.concurrent.TimeUnit
   java.util.HexFormat))

(set! *warn-on-reflection* true)

(def ^:private mib (* 1024 1024))
(def ^:private layout [[1 4] [8 3] [16 3] [20 1]])
(def ^:private budget (* 96 mib))
(def ^:private v2-tag "penpot/objects-map/v2")
(def ^:private v3-tag "penpot/objects-map/v3")
(def ^:private proc-status (Path/of "/proc/self/status" (make-array String 0)))

(defn- get-options
  [[source & args]]
  (let [[directory args] (if (= "corpus" source) [(first args) (rest args)] [nil args])
        [format mode cycles readers phase & extra] args
        cycles           (if cycles (parse-long cycles) 8)
        readers          (if readers (parse-long readers) 4)
        phase            (or phase "read")]
    (when-not (and (or (= "synthetic" source) (and (= "corpus" source) directory))
                   (#{"v2" "v3"} format) (#{"fresh" "heap" "native"} mode)
                   (some? cycles) (<= 1 cycles 128) (some? readers) (<= 1 readers 32)
                   (#{"read" "edit" "wire"} phase) (empty? extra))
      (throw (ex-info (str "Usage: {synthetic|corpus DIR} {v2|v3} {fresh|heap|native}"
                           " [cycles=8] [readers=4] [read|edit|wire]") {})))
    {:directory directory :format (keyword format) :mode (keyword mode)
     :cycles cycles :readers readers :phase (keyword phase)}))

(defn- encode-streamed
  [data]
  (blob/encode data {:version 4 :stream true}))

(defn- encode-legacy-page
  [page]
  (let [lookup (fres/overwrite-write-handlers
                {:name v2-tag :class (class (:objects page))
                 :wfn (fn [tag writer objects]
                        (fres/write-tag! writer tag)
                        (fres/write-object! writer (omap/get-data objects)))})]
    (binding [fres/*write-handler-lookup* lookup]
      (encode-streamed page))))

(defn- get-source-blobs
  [directory]
  (if directory
    (let [files (keep (fn [^File file]
                        (when-let [[_ index] (re-matches #"([0-9]+)\.v4" (.getName file))]
                          [(parse-long index) file]))
                      (.listFiles (io/file directory)))]
      (when (or (empty? files) (some #(nil? (first %)) files)
                (not= (count files) (count (into {} files))))
        (throw (ex-info "Expected uniquely numbered N.v4 page blobs" {})))
      (map (fn [[_ ^File file]] (Files/readAllBytes (.toPath file))) (sort-by first files)))
    (map (fn [size]
           (encode-legacy-page (update (product/make-page size) :objects omap/wrap)))
         [32 1024 8192 16384])))

(defn- get-payload-size
  [^bytes bytes]
  (let [header (ByteBuffer/wrap bytes)]
    (when-not (and (< 6 (alength bytes)) (= 4 (.getShort header)))
      (throw (ex-info "Expected a v4 blob" {})))
    (.getInt header)))

(defn- decode-without-tag
  [content tag]
  (binding [fres/*read-handler-lookup* (cfres/associative-lookup (dissoc @fres/read-handlers tag))]
    (blob/decode content)))

(defn- get-page-input
  [format old]
  (let [old-size (get-payload-size old)
        page     (decode-without-tag old v3-tag)
        objects  (:objects page)]
    (when-not (omap/objects-map? objects)
      (throw (ex-info "Expected a legacy page with a v2 ObjectsMap" {})))
    (let [new    (encode-streamed page)
          loaded (decode-without-tag new v2-tag)
          paired (:objects loaded)]
      (when-not (and (omap/objects-map? paired)
                     (= (dissoc page :objects) (dissoc loaded :objects))
                     (= (seq (omap/get-data objects)) (seq (omap/get-data paired))))
        (throw (ex-info "The product page codecs did not produce equivalent entries in order" {})))
      {:content (if (= :v2 format) old new)
       :raw-size (if (= :v2 format) old-size (get-payload-size new))
       :objects (count objects)
       :edit-id (first (keys objects))})))

(defn- get-inputs
  [{:keys [directory format]}]
  (let [control {:commits [{:redo-changes [{:type :mod-page :name "Codec benchmark"}]}]}
        bytes   (blob/encode control {:version 4})]
    (when-not (= control (blob/decode bytes))
      (throw (ex-info "Non-fragment control did not round trip" {})))
    (conj (mapv (partial get-page-input format) (get-source-blobs directory))
          {:content bytes :raw-size (get-payload-size bytes) :control control})))

(defn- get-memory
  []
  (let [rss (when (Files/isReadable proc-status)
              (some-> (re-find #"(?m)^VmRSS:\s+(\d+) kB" (Files/readString proc-status))
                      second parse-long (* 1024)))]
    {:heap-bytes (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean)))
     :rss-bytes rss}))

(defn- get-gc
  []
  (let [beans (ManagementFactory/getGarbageCollectorMXBeans)]
    (reduce (fn [stats ^GarbageCollectorMXBean bean]
              (let [count (.getCollectionCount bean)
                    time  (.getCollectionTime bean)]
                (cond-> stats
                  (not (neg? count)) (update :count (fnil + 0) count)
                  (not (neg? time)) (update :ms (fnil + 0) time))))
            {} beans)))

(defn- get-allocation-bean
  []
  (let [bean (ManagementFactory/getThreadMXBean)]
    (when (and (instance? ThreadMXBean bean)
               (.isThreadAllocatedMemorySupported ^ThreadMXBean bean))
      (when-not (.isThreadAllocatedMemoryEnabled ^ThreadMXBean bean)
        (.setThreadAllocatedMemoryEnabled ^ThreadMXBean bean true))
      bean)))

(defn- get-output-size
  [phase encode-page {:keys [content objects edit-id control]}]
  (let [loaded (blob/decode content)]
    (when-not (if control
                (= loaded control)
                (let [entries (:objects loaded)]
                  (and (omap/objects-map? entries) (= objects (count entries)))))
      (throw (ex-info "Unexpected decoded page object count or control value" {})))
    (case phase
      :read 0
      :wire (alength ^bytes (transit/encode loaded))
      :edit (if edit-id
              (alength ^bytes (encode-page (assoc-in loaded [:objects edit-id :name] "Codec benchmark")))
              0))))

(defn- run-reader
  [inputs cycles offset step borrower ^ThreadMXBean allocation]
  (let [counts (long-array 2)
        borrow (when borrower
                 (fn [size decode]
                   (let [result (borrower size decode)
                         index  (if (identical? result blob/buffer-miss) 1 0)]
                     (aset-long counts index (inc (aget counts index)))
                     result)))
        n      (count inputs)]
    (binding [blob/*decompression-buffer-pool* borrow]
      (let [start (when allocation (.getCurrentThreadAllocatedBytes allocation))
            bytes (loop [index 0 bytes 0]
                    (if (< index (* cycles n))
                      (recur (inc index) (+ bytes (long (step (nth inputs (mod (+ offset index) n))))))
                      bytes))]
        {:pool-hits (aget counts 0)
         :pool-misses (aget counts 1)
         :output-bytes bytes
         :worker-allocated-bytes (when start (- (.getCurrentThreadAllocatedBytes allocation) start))}))))

(defn- run-workers
  [^ExecutorService executor inputs {:keys [readers cycles phase format]}
   borrower allocation]
  (let [ready       (CountDownLatch. (int readers))
        gate        (CountDownLatch. 1)
        n           (count inputs)
        encode-page (if (= :v2 format) encode-legacy-page encode-streamed)
        step        (partial get-output-size phase encode-page)
        jobs        (mapv (fn [reader]
                            (.submit executor
                                     ^Callable
                                     (fn []
                                       (.countDown ready)
                                       (.await gate)
                                       (run-reader inputs cycles (quot (* reader n) readers)
                                                   step borrower allocation))))
                          (range readers))]
    (.await ready)
    (let [gc      (get-gc)
          start   (System/nanoTime)
          _       (.countDown gate)
          results (mapv (fn [^Future job] (.get job)) jobs)
          elapsed (- (System/nanoTime) start)]
      (assoc (apply merge-with (fn [a b] (when (and (some? a) (some? b)) (+ a b))) results)
             :elapsed-ms (/ elapsed 1e6)
             :operations (* readers cycles n)
             :operations-per-second (/ (* readers cycles n) (/ elapsed 1e9))
             :gc (merge-with - (get-gc) gc)))))

(defn- measure
  [inputs {:keys [mode readers] :as options}]
  (let [allocation (get-allocation-bean)
        config     (when-not (= :fresh mode)
                     {:backend mode :max-bytes budget
                      :classes (mapv (fn [[size slots]] {:capacity (* size mib) :slots slots}) layout)})
        before     (get-memory)
        start      (System/nanoTime)
        scratch    (pool/create config)
        startup-ms (/ (- (System/nanoTime) start) 1e6)]
    (try
      (let [after    (get-memory)
            borrower (pool/get-borrower scratch)]
        (with-open [executor (Executors/newFixedThreadPool (int readers))
                    sampler  (Executors/newSingleThreadScheduledExecutor)]
          (run-workers executor inputs (assoc options :cycles 1) borrower nil)
          ;; Use the same off-clock warm-up and GC in every arm.
          (System/gc)
          (let [initial (get-memory)
                sampled (atom (assoc initial :samples 0))
                sample  (fn []
                          (let [{:keys [heap-bytes rss-bytes]} (get-memory)]
                            (swap! sampled
                                   (fn [peak]
                                     (cond-> (-> peak
                                                 (update :samples inc)
                                                 (update :heap-bytes max heap-bytes))
                                       rss-bytes (update :rss-bytes #(max (or % 0) rss-bytes)))))))
                timer   (.scheduleAtFixedRate ^ScheduledExecutorService sampler ^Runnable sample
                                              0 10 TimeUnit/MILLISECONDS)
                result  (try
                          (run-workers executor inputs options borrower allocation)
                          (finally (.cancel timer false)))]
            (sample)
            (assoc result
                   :fresh-decodes (- (:operations result) (:pool-hits result))
                   :pool-startup {:ms startup-ms :before before :after after
                                  :reserved-output-bytes (if config budget 0)}
                   :layout-mib-and-slots (when config layout)
                   :memory-start initial :memory-peak-sampled @sampled))))
      (finally
        (ig/halt-key! ::pool/pool scratch)))))

(defn- run-codec
  [args]
  (let [options (get-options args)
        inputs  (get-inputs options)]
    (prn (merge (dissoc options :directory)
                {:source (if (:directory options) :corpus :synthetic)
                 :java (System/getProperty "java.runtime.version")
                 :heap-limit (.maxMemory (Runtime/getRuntime))
                 :pages (count (filter :objects inputs))
                 :nonfragmentary (count (filter :control inputs))
                 :input-compressed-bytes (transduce (map #(alength ^bytes (:content %))) + inputs)
                 :input-raw-bytes (transduce (map :raw-size) + inputs)}
                (measure inputs options)))))

(defn- get-v4-fingerprint
  [^bytes content]
  (let [digest (MessageDigest/getInstance "SHA-256")
        size   (get-payload-size content)]
    (with-open [raw (ByteArrayInputStream. content 6 (- (alength content) 6))
                compressed (ZstdInputStream. raw)
                input (DigestInputStream. compressed digest)]
      (when-not (= size (.transferTo input (OutputStream/nullOutputStream)))
        (throw (ex-info "The header length differs from the decompressed payload" {})))
      {:raw-bytes size :fingerprint (.formatHex (HexFormat/of) (.digest digest))})))

(defn- run-v4-writes
  [[arm source directory & extra]]
  (when-not (and (#{"ordinary" "stream"} arm)
                 (or (and (= "synthetic" source) (nil? directory))
                     (and (= "corpus" source) directory))
                 (empty? extra))
    (throw (ex-info "Usage: write-v4 {ordinary|stream} {synthetic|corpus DIR}" {})))
  (binding [blob/*decompression-buffer-pool* nil]
    (let [options {:version 4 :stream (= "stream" arm)}
          ^ThreadMXBean allocation (or (get-allocation-bean)
                                       (throw (ex-info "Thread allocation accounting is required" {})))
          pages   (vec (sort-by get-payload-size (get-source-blobs directory)))
          full    (fn [] {:pages-index (into {} (map-indexed (fn [index content]
                                                               [index (blob/decode content)]))
                                             pages)})
          ;; Numeric keys retain every page, even when corpus page IDs repeat.
          cold    (delay (encode-streamed (full)))
          cases   [[:revision 500 (constantly {:commits [{:redo-changes [{:type :mod-page :name "Benchmark"}]}]})]
                   [:small-page 30 #(blob/decode (first pages))]
                   [:large-page 3 #(blob/decode (peek pages))]
                   [:full-from-strings 1 full]
                   [:full-from-bytes 1 #(blob/decode @cold)]]]
      (when-not (= (count (:pages-index (full))) (count pages))
        (throw (ex-info "Full fixture dropped pages" {})))
      (doseq [[fixture samples make-data] cases]
        ;; Warm up with an independent input; compare these fingerprints across JVMs.
        (let [fingerprint (get-v4-fingerprint (blob/encode (make-data) options))]
          (System/gc)
          (let [rows (mapv (fn [_]
                             (let [data      (make-data)
                                   start     (System/nanoTime)
                                   allocated (.getCurrentThreadAllocatedBytes allocation)
                                   content   (blob/encode data options)
                                   bytes     (- (.getCurrentThreadAllocatedBytes allocation) allocated)
                                   elapsed   (- (System/nanoTime) start)]
                               {:ms (/ elapsed 1e6) :allocated bytes :compressed (alength ^bytes content)}))
                           (range samples))]
            (prn (merge fingerprint {:arm arm :fixture fixture :samples rows}))))))))

(defn -main
  [& args]
  (if (= "write-v4" (first args))
    (run-v4-writes (rest args))
    (run-codec args)))
