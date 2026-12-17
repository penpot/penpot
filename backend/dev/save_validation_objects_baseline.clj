;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-objects-baseline
  "Sequential baseline. Run under scripts/run-isolated in a dedicated JVM."
  (:require
   [app.common.features :as cfeat]
   [app.common.files.changes-builder :as pcb]
   [app.common.fressian :as fres]
   [app.common.logic.shapes :as cls]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.datafy :as datafy]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [save-validation-experiment :as exp]
   [save-validation-product :as product])
  (:import
   com.github.luben.zstd.Zstd
   java.io.ByteArrayOutputStream
   java.io.OutputStream
   java.nio.ByteBuffer
   java.nio.charset.StandardCharsets
   java.util.Arrays
   org.fressian.FressianWriter
   org.fressian.impl.Codes))

(def scenarios [:unchanged :one :many :add-remove :long-text])
(def warmups 2)
(def samples 8)
(def seed 1201)
(def string-iterations 16)
(def string-scenarios [:ascii :unicode :long])
(def revision-order [:baseline :candidate :candidate :baseline])
(def protocol {:revision-order revision-order :warmups warmups :samples samples
               :pairing [[0 1] [3 2]] :unit :matching-position
               :string-iterations string-iterations
               :criterion {:primary :page-allocation-at-least-one-scenario
                           :allocation-improvement-median-pct 5 :minimum-improved-pairs 12
                           :regression-median-gain-pct -5 :minimum-regressed-pairs 6
                           :regression-scope :all-scenarios-time-cpu-allocation-and-compressed-size
                           :missing-required-allocation :insufficient
                           :insufficient :repeat-unchanged-or-discard}})

(def ^:dynamic *fixture-data* nil)

(defn- get-id
  [i]
  (uuid/custom seed i))

(defn- get-value
  [i]
  {:id (get-id i) :name (str (if (zero? (mod i 4)) "Café λ " "Layer ") i)})

(defn- get-fixture-data
  [size]
  (into {} (map (fn [i] [(get-id i) (transit/encode-str (get-value i))])) (range size)))

(defn make-fixture
  [size scenario]
  (let [data    (or *fixture-data* (get-fixture-data size))
        objects (omap/from-data data)
        objects (case scenario
                  :unchanged objects
                  :one (assoc objects (get-id 1) (assoc (get-value 1) :name "Changed"))
                  :many (reduce (fn [m i] (assoc m (get-id i) (assoc (get-value i) :name "Changed")))
                                objects (range 1 5))
                  :add-remove (-> objects (dissoc (get-id 1)) (assoc (get-id size) (get-value size)))
                  :long-text (assoc objects (get-id 1) (assoc (get-value 1) :name (apply str (repeat 65537 "a")))))]
    {:id (get-id -1) :objects objects}))

(defn pending-count
  [objects]
  (count (filter nil? (vals (:data (datafy/datafy objects))))))

(defn check-fixture
  [page size scenario]
  (let [objects (:objects page)
        state   (datafy/datafy objects)
        pending (case scenario :unchanged 0 :many 4 1)]
    (when-not (and (omap/objects-map? objects) (= size (count objects))
                   (= pending (pending-count objects))
                   (= (not= scenario :unchanged) (:modified state))
                   (every? #(contains? (:cache state) %)
                           (keys (filter (comp nil? val) (:data state)))))
      (throw (ex-info "Invalid initial fixture state" {:size size :scenario scenario})))
    page))

(defn- measure
  [f]
  (let [before (#'product/get-work)
        start  (System/nanoTime)
        result (f)
        ms     (/ (- (System/nanoTime) start) 1e6)
        delta  (merge-with #(when (and %1 %2) (- %1 %2)) (#'product/get-work) before)]
    [result (assoc delta :ms ms)]))

(defn measure-compact
  [size scenario]
  (let [page             (check-fixture (make-fixture size scenario) size scenario)
        expected         (omap/get-data (:objects (make-fixture size scenario)))
        [actual metrics] (measure #(omap/get-data (:objects page)))]
    (when-not (and (= expected actual) (zero? (pending-count (:objects page)))
                   (not (:modified (datafy/datafy (:objects page)))))
      (throw (ex-info "Compaction verification failed" {:size size :scenario scenario})))
    (assoc metrics :verified true)))

(defn measure-page
  [size scenario]
  (let [page            (check-fixture (make-fixture size scenario) size scenario)
        expected        (fres/encode (make-fixture size scenario))
        [bytes metrics] (measure #(blob/encode page {:version 4 :stream true}))
        header          (ByteBuffer/wrap bytes)
        version         (.getShort header)
        raw-size        (.getInt header)
        raw             (byte-array raw-size)
        decoded-size    (Zstd/decompressByteArray raw 0 raw-size bytes 6 (- (alength ^bytes bytes) 6))]
    (when-not (and (= 4 version) (= raw-size decoded-size (alength ^bytes expected))
                   (Arrays/equals ^bytes expected ^bytes raw)
                   (= (blob/decode bytes)
                      (blob/decode (blob/encode (make-fixture size scenario) {:version 4 :stream true}))))
      (throw (ex-info "Page verification failed" {:size size :scenario scenario})))
    (assoc metrics :verified true :raw-bytes raw-size :page-bytes (alength ^bytes bytes))))

(defn- get-string
  [scenario]
  (case scenario
    :ascii (transit/encode-str {:name (.repeat "ascii" 1024)})
    :unicode (transit/encode-str {:name (.repeat "Café λ" 512)})
    :long (transit/encode-str {:name (.repeat "a" 65537)})))

(defn- write-historical-entry
  "Reproduce the removed Fressian ASCII shortcut for the historical string probe."
  [^FressianWriter writer ^OutputStream output value]
  (let [^bytes raw (when (and (string? value) (<= 8 (.length ^String value) 65536))
                     (.getBytes ^String value StandardCharsets/UTF_8))]
    (if (and raw (= (alength raw) (.length ^String value))
             (.equals ^String value (String. raw StandardCharsets/ISO_8859_1)))
      (do
        (.writeCode writer Codes/STRING)
        (.writeCount writer (alength raw))
        (.write output raw))
      (fres/write-object! writer value))))

(defn measure-string
  [scenario]
  (let [value          (get-string scenario)
        ascii          (every? #(<= (int %) 127) value)
        _              (when-not (case scenario
                                   :ascii (and ascii (<= 8 (count value) 65536))
                                   :unicode (not ascii)
                                   :long (and ascii (> (count value) 65536)))
                         (throw (ex-info "Unexpected encoded string" {:scenario scenario})))
        expected-out   (ByteArrayOutputStream.)
        ordinary       (fres/writer expected-out)
        _              (dotimes [_ string-iterations] (fres/write-object! ordinary value))
        expected       (.toByteArray expected-out)
        output         (ByteArrayOutputStream.)
        fwriter        (fres/writer output)
        [_ metrics]    (measure #(dotimes [_ string-iterations]
                                   (write-historical-entry fwriter output value)))
        actual         (.toByteArray output)]
    (when-not (Arrays/equals ^bytes expected ^bytes actual)
      (throw (ex-info "String encoding differs" {:scenario scenario})))
    (assoc metrics :verified true :raw-bytes (alength actual))))

(defn check-revision-order
  [order]
  (when-not (= revision-order order)
    (throw (ex-info "Expected baseline, candidate, candidate, baseline" {:order order})))
  true)

(defn- finite-nonnegative?
  [v]
  (and (number? v) (Double/isFinite (double v)) (not (neg? v))))

(defn- get-gain
  [a b]
  (when (and (some? a) (some? b) (pos? a))
    (* 100.0 (/ (- a b) a))))

(defn compare-pair
  [baseline candidate]
  (let [identity-keys [:stage :scenario :size :position :phase]
        metrics       (cond-> (if (= :rpc (:stage baseline))
                                [:rpc-ms :cpu-ms :allocated-bytes]
                                [:ms :cpu-ms :allocated-bytes])
                        (not= :compact (:stage baseline)) (conj :raw-bytes)
                        (#{:page :rpc} (:stage baseline)) (conj :page-bytes))]
    (when-not (and (= (select-keys baseline identity-keys) (select-keys candidate identity-keys))
                   (= :measure (:phase baseline))
                   (true? (:verified baseline)) (true? (:verified candidate))
                   (every? #(and (contains? baseline %) (contains? candidate %)
                                 (or (nil? (get baseline %)) (finite-nonnegative? (get baseline %)))
                                 (or (nil? (get candidate %)) (finite-nonnegative? (get candidate %)))
                                 (= (nil? (get baseline %)) (nil? (get candidate %))))
                           metrics)
                   (pos? (get baseline (first metrics)))
                   (pos? (get candidate (first metrics)))
                   (or (= :compact (:stage baseline))
                       (and (finite-nonnegative? (:raw-bytes baseline))
                            (= (:raw-bytes baseline) (:raw-bytes candidate))))
                   (or (not (#{:page :rpc} (:stage baseline)))
                       (and (finite-nonnegative? (:page-bytes baseline))
                            (finite-nonnegative? (:page-bytes candidate))))
                   (or (not= :rpc (:stage baseline))
                       (and (#'product/valid-row? baseline) (#'product/valid-row? candidate)
                            (= :writer (:arm baseline) (:arm candidate)))))
      (throw (ex-info "Invalid or mismatched pair" (select-keys baseline identity-keys))))
    (into {} (map (fn [k]
                    [k {:baseline (get baseline k) :candidate (get candidate k)
                        :gain-pct (get-gain (get baseline k) (get candidate k))}]))
          metrics)))

(defn- write-row
  [output row]
  (#'exp/write-row output row))

(defn- run-micro
  [output size scenario]
  (doseq [position (range (+ warmups samples))
          stage [:compact :page]]
    (let [result ((if (= stage :compact) measure-compact measure-page) size scenario)]
      (write-row output (merge {:stage stage :size size :scenario scenario :position position
                                :phase (if (< position warmups) :warmup :measure)}
                               result)))))

(defn- run-strings
  [output]
  (doseq [position (range (+ warmups samples))
          scenario string-scenarios]
    (write-row output (merge {:stage :ascii :size 0 :scenario scenario :position position
                              :phase (if (< position warmups) :warmup :measure)}
                             (measure-string scenario)))))

(defn- get-rpc-changes
  [page scenario]
  (case scenario
    :one (#'product/get-style-edit page)
    :many (cls/generate-update-shapes (pcb/empty-changes nil @#'product/page-id)
                                      (mapv #(uuid/custom seed %) (range 2 6))
                                      #(assoc % :opacity 0.65) (:objects page) {})))

(defn- run-rpc
  [output profile size scenario]
  (let [page    (product/make-page size)
        changes (get-rpc-changes page scenario)
        head    (#'product/create-base profile page)
        context {:profile profile :size size :page page :changes changes
                 :base (#'product/get-data head true)
                 :expected (#'exp/ordinary-result (#'product/request head (:redo-changes changes))
                                                  @#'product/page-id)}]
    (doseq [position (range (+ warmups samples))]
      (let [result (#'product/observe context :writer true)]
        (write-row output (assoc result :stage :rpc :scenario scenario :position position
                                 :phase (if (< position warmups) :warmup :measure)))))))

(defn- expected-cells
  []
  (let [positions (range (+ warmups samples))]
    (concat
     (for [position positions scenario string-scenarios]
       [:ascii 0 scenario position])
     (for [size product/sizes scenario scenarios position positions stage [:compact :page]]
       [stage size scenario position])
     (for [size product/sizes scenario [:one :many] position positions]
       [:rpc size scenario position]))))

(defn- get-cell
  [row]
  ((juxt :stage :size :scenario :position) row))

(defn- read-run
  [path]
  (let [manifest (edn/read-string (slurp (io/file path "manifest.edn")))
        rows     (mapv edn/read-string (str/split-lines (slurp (io/file path "samples.edn"))))
        indexed  (into {} (map (juxt get-cell identity)) rows)
        expected (set (expected-cells))]
    (when-not (and (= (count rows) (count indexed) (count expected))
                   (= expected (set (keys indexed)))
                   (every? (fn [row]
                             (and (true? (:verified row))
                                  (= (:phase row) (if (< (:position row) warmups) :warmup :measure))))
                           rows))
      (throw (ex-info "Incomplete or invalid run" {:path path})))
    {:manifest manifest :rows indexed
     :completed (edn/read-string (slurp (io/file path "completed.edn")))}))

(defn- median
  [xs]
  (let [values (vec (sort xs))
        n      (count values)
        i      (quot n 2)]
    (if (odd? n) (values i) (/ (+ (values (dec i)) (values i)) 2.0))))

(defn- summarize
  [pairs metric]
  (let [gains (mapv #(get-in % [metric :gain-pct]) pairs)]
    (when (every? some? gains)
      {:min (apply min gains) :median (median gains) :max (apply max gains)
       :improved-pairs (count (filter pos? gains))
       :regressed-over-5-pct (count (filter #(< % -5.0) gains))})))

(defn compare-runs
  "Compare four complete, sequential runs. Never compare an ordinary writer."
  [paths]
  (when-not (= 4 (count paths))
    (throw (ex-info "Four run directories are required" {})))
  (let [runs      (mapv read-run paths)
        manifests (mapv :manifest runs)
        changed   ["app/features/save/page_writer.clj" "app/common/types/objects_map.cljc"]
        common    #(-> % (dissoc :revision :run-position :started)
                       (update :sources (fn [sources] (apply dissoc sources changed))))
        digests   (mapv #(select-keys (:sources %) changed) manifests)]
    (check-revision-order (mapv :revision manifests))
    (when-not (and (= [0 1 2 3] (mapv :run-position manifests))
                   (apply < (map :started manifests))
                   (every? true? (map (fn [run next-run]
                                        (and (number? (:completed run))
                                             (<= (get-in run [:manifest :started]) (:completed run))
                                             (< (:completed run) (get-in next-run [:manifest :started]))))
                                      runs (rest runs)))
                   (number? (:completed (last runs)))
                   (<= (:started (last manifests)) (:completed (last runs)))
                   (apply = (map common manifests))
                   (= (digests 0) (digests 3))
                   (= (digests 1) (digests 2))
                   (every? #(and (= protocol (:protocol %)) (= :objects-baseline (:series %))) manifests))
      (throw (ex-info "Incompatible runs or execution order" {})))
    (doseq [[baseline candidate] (:pairing protocol)
            cell (filter #(< (nth % 3) warmups) (expected-cells))]
      (compare-pair (assoc (get-in runs [baseline :rows cell]) :phase :measure)
                    (assoc (get-in runs [candidate :rows cell]) :phase :measure)))
    (let [cells   (filter #(>= (nth % 3) warmups) (expected-cells))
          grouped (group-by #(subvec (vec %) 0 3) cells)]
      (into (sorted-map)
            (map (fn [[scenario cells]]
                   (let [pairs (vec (for [[baseline candidate] (:pairing protocol)
                                          cell cells]
                                      (assoc (compare-pair (get-in runs [baseline :rows cell])
                                                           (get-in runs [candidate :rows cell]))
                                             :position (nth cell 3) :pair [baseline candidate])))
                         keys  (remove #{:position :pair} (keys (first pairs)))]
                     [scenario {:pairs pairs :dispersion (into {} (map (fn [k] [k (summarize pairs k)])) keys)}])))
            grouped))))

(defn- run-baseline
  [out revision position]
  (exp/check-isolation (System/getenv "PENPOT_TEST_TENANT") (System/getenv "PENPOT_TEST_TMP_DIR"))
  (when-not (.mkdir (io/file out))
    (throw (ex-info "Cannot create output directory" {})))
  (let [resolve-features cfeat/get-enabled-features]
    (exp/with-system
      (fn []
        (with-redefs [cfeat/get-enabled-features resolve-features]
          (binding [cf/flags (product/get-flags cf/flags :writer)]
            (let [manifest (assoc (#'product/get-manifest)
                                  :series :objects-baseline :scenarios scenarios
                                  :warmups warmups :samples samples
                                  :protocol protocol :revision revision :run-position position
                                  :started (System/currentTimeMillis)
                                  :stage-order [:ascii :compact :page :rpc]
                                  :os [(System/getProperty "os.name") (System/getProperty "os.version")
                                       (System/getProperty "os.arch")]
                                  :jvm-arguments-digest (#'exp/digest
                                                         (.getBytes (pr-str (.getInputArguments
                                                                             (java.lang.management.ManagementFactory/getRuntimeMXBean)))
                                                                    "UTF-8"))
                                  :runner (#'exp/digest (io/resource "save_validation_objects_baseline.clj")))]
              (when-not (and (= 4 (:blob manifest)) (= "db" (:storage manifest)))
                (throw (ex-info "Expected local v4 storage" {})))
              (spit (io/file out "manifest.edn") (pr-str manifest))
              (with-open [output (io/writer (io/file out "samples.edn"))]
                (let [profile (th/create-profile* (uuid/next))]
                  (run-strings output)
                  (doseq [size product/sizes]
                    (binding [*fixture-data* (get-fixture-data size)]
                      (doseq [scenario scenarios]
                        (run-micro output size scenario)))
                    (doseq [scenario [:one :many]]
                      (run-rpc output profile size scenario)))))
              (spit (io/file out "completed.edn") (pr-str (System/currentTimeMillis))))))))))

(defn -main
  [& [mode & args]]
  (if (= mode "compare")
    (prn (compare-runs args))
    (let [[out revision position :as args] (cons mode args)
          position (some-> position parse-long)
          revision (some-> revision keyword)]
      (when-not (and (= 3 (count args)) (seq out) (not (.exists (io/file out)))
                     (some? position) (<= 0 position 3) (= revision (nth revision-order position)))
        (throw (ex-info "Expected fresh output, revision and position 0..3" {})))
      (run-baseline out revision position))))
