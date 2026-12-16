;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-report
  "Rebuild the A/A, B, D or incremental comparison without invoking any RPC.
  From backend/: clojure -M:dev -m save-validation-report OUTPUT_DIRECTORY

  Only :measure contributes to the estimates. Stages may overlap. Positive
  differences mean the second arm used less than the first. A/A computes
  :epsilon in percent; candidates use the frozen :margins from their manifests.
  Incremental A/A freezes the widest absolute endpoint across all five
  contrasts per scenario, not per page. See calibration for reuse checks.
  :margin-result describes RPC gains, losses or uncertainty, not a decision
  to adopt a variant. Inspect :rpc-ms :by-seed for signs and treat p95 as descriptive."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.pprint :as pp]
   [clojure.string :as str])
  (:import
   (java.io PushbackReader StringReader)
   java.nio.file.Files
   java.security.MessageDigest
   (java.util HexFormat Random)))

(def ^:private scenarios [:s1 :s2 :s3 :s4-one :s4-four :s5])
(def ^:private ^:dynamic *seeds* [1201 1202 1203])

(defn- blocks
  []
  (into [[:verify 1201] [:diagnose 1201]] (map #(vector :measure %) *seeds*)))

(def ^:private round-count {:verify 1 :diagnose 1 :warmup 3 :measure 12})
(def ^:private bootstrap-seed 1201)
(def ^:private resamples 10000)

(def modes
  [[:guarded-ref :b-guarded-ref] [:guarded-both :b-guarded-both]
   [:assumed-ref :b-assumed-ref] [:assumed-both :b-assumed-both]])

(def ^:private arms-d (into [:original :b] cat modes))

(def ^:private incremental-modes
  [[:incremental-ref :b-incremental-ref] [:incremental-both :b-incremental-both]])

(def ^:private incremental-arms
  (into [:original :b] cat incremental-modes))

(defn incremental?
  [candidate]
  (contains? #{:incremental-aa :incremental :screen} candidate))

(defn cases
  [candidate]
  (cond-> scenarios
    (or (= candidate :d) (incremental? candidate)) (into [:s1-new :s2-new :s1-stale :s2-stale])
    (incremental? candidate) (into [:s1-opacity :s2-opacity :s1-move :s2-move])))

(defn base-case
  [scenario]
  (case scenario
    (:s1-new :s1-stale :s1-opacity :s1-move) :s1
    (:s2-new :s2-stale :s2-opacity :s2-move) :s2
    scenario))

(defn expected-path
  ([variant scenario] (expected-path nil variant scenario))
  ([candidate variant scenario]
   ;; The historical runner passes the variant without a candidate.
   (let [incremental (incremental? candidate)
         arms        (case candidate
                       :incremental-aa nil
                       (:incremental :screen) incremental-arms
                       arms-d)]
     (when (some #{variant} (drop 2 arms))
       (let [hit (if (str/ends-with? (name variant) "-both") :both :ref)]
         (case scenario
           (:s1-new :s2-new) :new
           (:s1-stale :s2-stale) :stale
           :s3 (if incremental :ineligible :batch)
           :s4-one (if incremental hit :batch)
           :s4-four :batch
           :s5 :ineligible
           (:s1 :s2 :s1-opacity :s2-opacity :s1-move :s2-move) hit))))))

(defn arm-order
  "Each rotation balances positions and immediate predecessors over a
  complete cycle: ten rounds for D, six for both incremental schedules."
  [candidate seed round]
  (case candidate
    :d (mapv #(arms-d (mod (+ seed round %) 10)) [0 1 9 2 8 3 7 4 6 5])
    (:incremental-aa :incremental)
    (mapv #(incremental-arms (mod (+ seed round %) 6)) [0 1 5 2 4 3])
    :screen (if (even? (+ seed round)) [:original :incremental-both] [:incremental-both :original])
    (if (even? (+ seed round)) [:original candidate] [candidate :original])))

(defn- midpoint
  [ordered]
  (let [n (count ordered)
        i (quot n 2)]
    (if (odd? n)
      (double (ordered i))
      (/ (+ (ordered (dec i)) (ordered i)) 2.0))))

(defn- median
  [xs]
  (midpoint (vec (sort xs))))

(defn- upper-rank
  [ordered fraction]
  (ordered (dec (long (Math/ceil (* fraction (count ordered)))))))

(defn summary
  "Use medians of the lower and upper halves for quartiles; p95 is nearest rank."
  [values]
  (let [xs   (vec (sort values))
        n    (count xs)
        half (max 1 (quot n 2))
        q1   (midpoint (subvec xs 0 half))
        q3   (midpoint (subvec xs (- n half)))]
    {:n n :min (first xs) :q1 q1 :p50 (midpoint xs) :q3 q3 :iqr (- q3 q1)
     :p95 (upper-rank xs 0.95) :max (peek xs)}))

(defn- gain-pct
  [[original candidate]]
  (/ (* 100.0 (- original candidate)) original))

(defn paired
  "Each pair is [original candidate]. Never discard a zero baseline to compute a percentage."
  [pairs]
  (let [diffs (mapv (fn [[original candidate]] (- original candidate)) pairs)]
    (cond-> {:n (count pairs)
             :median-difference (median diffs)
             :wins (count (filter pos? diffs))
             :ties (count (filter zero? diffs))
             :losses (count (filter neg? diffs))}
      (every? (comp pos? first) pairs)
      (assoc :median-gain-pct (median (map gain-pct pairs))))))

(defn bootstrap-ci
  "Percentile interval for the pooled median of paired gains. Draw JVMs with
  replacement, then redraw complete rounds independently for each selected JVM."
  [seed gains-by-process]
  (let [rng     (Random. seed)
        draw    (fn [xs] (xs (.nextInt rng (count xs))))
        sample  (fn []
                  (median
                   (for [_ (range (count gains-by-process))
                         :let [rounds (draw gains-by-process)]
                         _ (range (count rounds))]
                     (draw rounds))))
        medians (vec (sort (repeatedly resamples sample)))]
    [(upper-rank medians 0.025) (upper-rank medians 0.975)]))

(defn- label?
  [s]
  (and (string? s) (not (str/blank? s))))

(defn- measurement?
  [x]
  (and (number? x) (Double/isFinite (double x)) (not (neg? x))))

(def ^:private incremental-stages
  [:referential :schema :apply :persist :evidence :acquisition :selector
   :relations :detector :preload :repair])

(defn- validate-row
  [candidate phase seed rounds {:keys [scenario run round position variant rpc-ms stages signature] :as row}]
  (let [context (select-keys row [:phase :seed :scenario :round :position :variant])
        path    (expected-path candidate variant scenario)]
    (when-not (and (= phase (:phase row)) (= seed (:seed row))
                   (label? run) (label? signature) (some #{scenario} (cases candidate))
                   (= path (:path row))
                   (or (not (incremental? candidate))
                       (= (when-not (#{:ref :both} path) path) (:fallback-reason row)))
                   (integer? round) (<= 0 round (dec rounds))
                   (= :accepted (:outcome row))
                   (measurement? rpc-ms) (pos? rpc-ms)
                   (map? stages) (every? keyword? (keys stages))
                   (every? #(contains? stages %) (if (incremental? candidate)
                                                   incremental-stages
                                                   [:referential :schema :apply :persist]))
                   (every? measurement? (vals stages))
                   (or (not= :diagnose phase) (map? (:work row))))
      (throw (ex-info "Invalid sample" (assoc context :block [phase seed]))))
    (when-not (and (integer? position) (keyword? variant)
                   (= variant (get (arm-order candidate seed round) position)))
      (throw (ex-info "Unexpected arm or position" context)))))

(defn- validate-block
  [candidate [phase seed :as block] rows]
  (let [rounds (round-count phase)
        index  (group-by (juxt :scenario :round :variant) rows)]
    (doseq [row rows]
      (validate-row candidate phase seed rounds row))
    (when-let [duplicate (some (fn [[k v]] (when (> (count v) 1) k)) index)]
      (throw (ex-info "Duplicate arm" {:block block :sample duplicate})))
    ;; Each key is in the fixed domain, so uniqueness and size prove completeness.
    (when-not (= (count index) (* rounds (count (arm-order candidate seed 0)) (count (cases candidate))))
      (throw (ex-info "Incomplete block" {:block block :samples (count index)})))
    (when-not (apply = (map :run rows))
      (throw (ex-info "Mixed runs in one block" {:block block})))
    {:run (:run (first rows))
     :samples (update-vals index first)}))

(defn validate-series
  "Check every input block and scenario before computing any estimates."
  ([series] (validate-series :aa series))
  ([candidate series]
   (let [checked (into {} (for [block (blocks)] [block (validate-block candidate block (get series block))]))
         rows    (mapcat (comp vals :samples) (vals checked))]
     (when-not (apply distinct? (map :run (vals checked)))
       (throw (ex-info "Reused run across processes" {})))
     (doseq [[scenario samples] (group-by :scenario rows)]
       (when-not (apply = (map :signature samples))
         (throw (ex-info "Inconsistent scenario signatures" {:scenario scenario})))
       (when-not (apply = (map (comp set keys :stages) (filter #(= :measure (:phase %)) samples)))
         (throw (ex-info "Inconsistent stage coverage" {:scenario scenario}))))
     checked)))

(defn- by-arm
  [[reference candidate] pairs aggregate]
  {reference (aggregate (map first pairs))
   candidate (aggregate (map second pairs))})

(defn- summarize-pairs
  [arms pairs]
  (assoc (by-arm arms pairs summary) :paired (paired pairs)))

(defn- process-report
  [arms pairs]
  (let [stats (summarize-pairs arms pairs)
        gain  (get-in stats [:paired :median-gain-pct])]
    (assoc stats :sign (cond (pos? gain) :positive (neg? gain) :negative :else :zero))))

(defn- metric-pairs
  [processes metric]
  (mapv (fn [rows] (mapv #(mapv metric %) rows)) processes))

(defn- regression-seeds
  "Zero baselines have no relative change. Keep their absolute differences."
  [[reference candidate] by-seed metric]
  (vec (for [[seed stats] by-seed
             :let [baseline (metric (reference stats))]
             :when (and (pos? baseline) (> (metric (candidate stats)) (* 1.05 baseline)))]
         seed)))

(defn- rpc-report
  [arms processes]
  (let [pairs   (metric-pairs processes :rpc-ms)
        gains   (mapv #(mapv gain-pct %) pairs)
        by-seed (into (sorted-map) (map vector *seeds* (map #(process-report arms %) pairs)))
        slower  (regression-seeds arms by-seed :p95)]
    (assoc (summarize-pairs arms (mapcat identity pairs))
           :mean-saving-ms (/ (reduce + (map #(apply - %) (mapcat identity pairs)))
                              (reduce + (map count pairs)))
           :by-seed by-seed
           :ci95-pct (bootstrap-ci bootstrap-seed gains)
           :p95-regression-seeds slower
           :investigate-p95 (>= (count slower) 2))))

(defn- by-seed
  [arms pairs aggregate]
  (into (sorted-map)
        (map (fn [seed rows] [seed (by-arm arms rows aggregate)])
             *seeds* pairs)))

(defn- metric-report
  [arms pairs]
  (assoc (summarize-pairs arms (mapcat identity pairs))
         :p50-by-seed (by-seed arms pairs median)))

(defn- resource-report
  "Compare process totals for sparse GC events, observed maxima for heap,
  and process medians for per-call CPU and allocations."
  [arms processes resource]
  (let [pairs (metric-pairs processes (comp resource :work))]
    (if (every? measurement? (mapcat identity (mapcat identity pairs)))
      (let [stats          (metric-report arms pairs)
            [basis values] (case resource
                             (:gc-count :gc-ms) [:total-by-seed (by-seed arms pairs #(reduce + %))]
                             :max-observed-heap [:max-by-seed (by-seed arms pairs #(reduce max %))]
                             [:p50-by-seed (:p50-by-seed stats)])
            worse          (regression-seeds arms values identity)]
        (assoc stats basis values :regression-seeds worse :investigate (>= (count worse) 2)))
      :N/D)))

(defn- margin-report
  "Only calibration derives epsilon from the current interval. A gain must
  clear the frozen margin in the pooled interval and be positive in every JVM."
  [epsilon {:keys [ci95-pct by-seed]}]
  (if epsilon
    (let [[lo hi] ci95-pct]
      {:epsilon epsilon
       :margin-result (cond
                        (and (> lo epsilon) (every? #(= :positive (:sign %)) (vals by-seed))) :gain
                        (< hi (- epsilon)) :loss
                        :else :inconclusive)})
    {:epsilon (reduce max 1.0 (map abs ci95-pct))}))

(defn- scenario-report
  [protocol [reference candidate :as arms] checked scenario epsilon]
  (let [diagnosis (get-in checked [[:diagnose 1201] :samples])
        observed  (diagnosis [scenario 0 candidate])
        processes (mapv (fn [seed]
                          (let [rows (get-in checked [[:measure seed] :samples])]
                            (mapv (fn [round]
                                    [(rows [scenario round reference]) (rows [scenario round candidate])])
                                  (range (:measure round-count)))))
                        *seeds*)
        stages    (keys (get-in processes [0 0 0 :stages]))
        rpc       (rpc-report arms processes)]
    (cond-> (assoc (margin-report epsilon rpc)
                   :rpc-ms rpc
                   :stages-ms (into (sorted-map)
                                    (for [stage stages]
                                      [stage (metric-report arms (metric-pairs processes (comp stage :stages)))]))
                   :resources (into (sorted-map)
                                    (for [key [:cpu-ms :allocated-bytes :gc-count :gc-ms :max-observed-heap]]
                                      [key (resource-report arms processes key)]))
                   :work {reference (:work (diagnosis [scenario 0 reference]))
                          candidate (:work observed)})
      (incremental? protocol)
      (assoc :signature (:signature observed)
             :path (:path observed)
             :fallback-reason (:fallback-reason observed)))))

(defn break-even
  "Inputs are mean RPC savings in ms, not percentiles or ratios."
  [hit stale fresh]
  (when (pos? hit)
    (let [loss (max 0.0 (- stale))]
      {:hit-rate (/ loss (+ hit loss))
       :hits-to-recover (long (Math/ceil (/ (max 0.0 (- fresh)) hit)))})))

(defn- thresholds
  [cells]
  (let [saving #(get-in cells [% :rpc-ms :mean-saving-ms])]
    {:s1 (break-even (saving :s1) (saving :s1-stale) (saving :s1-new))
     :s2 (break-even (saving :s2) (saving :s2-stale) (saving :s2-new))}))

(def ^:private bootstrap
  {:seed bootstrap-seed :resamples resamples :levels [:process :round]})

(def ^:private calibration-pairs
  (mapv #(vector :original %) (rest incremental-arms)))

(defn- calibration-margins
  [comparisons]
  (apply merge-with max (map #(update-vals % :epsilon) (vals comparisons))))

(defn- recalibrate
  [margins]
  (filterv #(> (margins %) 3.0) [:s1 :s2]))

(defn- candidate-pairs
  [variants]
  (cons [:original :b]
        (mapcat (fn [[solo combined]]
                  [[:original solo] [:b combined] [:original combined]]) variants)))

(defn- build-report
  [{:keys [candidate variant-id margins series settings calibration]}]
  (let [checked      (validate-series candidate series)
        compare-arms (fn [arms]
                       (into (sorted-map)
                             (for [s (cases candidate)
                                   :let [epsilon (get margins (if (= candidate :d) (base-case s) s))]]
                               [s (scenario-report candidate arms checked s epsilon)])))
        common       {:runs (into (sorted-map) (for [block (blocks)] [block (:run (checked block))]))
                      :bootstrap bootstrap}
        common       (if (incremental? candidate)
                       (assoc common :candidate candidate :variant-id variant-id :settings settings
                              :synthetic [:s1-move :s2-move]
                              :stage-overlap {:selector [:detector :relations :schema :evidence]})
                       common)]
    (case candidate
      (:d :incremental)
      (let [pairs       (candidate-pairs (if (= :d candidate) modes incremental-modes))
            comparisons (into (sorted-map)
                              (for [arms pairs]
                                [arms (compare-arms arms)]))]
        (cond-> (assoc common :previous :b :variant-id variant-id
                       :comparisons comparisons
                       :break-even (update-vals (dissoc comparisons [:original :b]) thresholds))
          (= :incremental candidate) (assoc :calibration calibration :margins margins)))

      :incremental-aa
      (let [comparisons (into (sorted-map) (for [arms calibration-pairs] [arms (compare-arms arms)]))
            margins     (calibration-margins comparisons)]
        (assoc common :previous :original :comparisons comparisons
               :margins margins :recalibrate (recalibrate margins)))

      (let [arms  [:original candidate]
            cells (compare-arms arms)]
        (cond-> (merge {:comparison arms :previous :original} common
                       {:recalibrate (recalibrate (update-vals cells :epsilon))
                        :scenarios cells})
          (= :b candidate) (assoc :variant-id variant-id))))))

(defn- parse-map
  [file i text]
  (try
    (let [reader (PushbackReader. (StringReader. text))
          row    (edn/read reader)]
      (when-not (and (map? row) (identical? reader (edn/read {:eof reader} reader)))
        (throw (ex-info "Expected one EDN map" {})))
      row)
    (catch Exception cause
      (throw (ex-info "Invalid EDN input" {:file (str file) :line (inc i)} cause)))))

(defn- get-directory
  [out [phase seed]]
  (io/file out (str (name phase) "-" seed)))

(defn- sha256?
  [s]
  (and (string? s) (re-matches #"[a-fA-F0-9]{64}" s)))

(defn- settings
  [manifest]
  (dissoc manifest :run :phase :seed :candidate :previous :calibration :margins))

(defn- valid-environment?
  [{:keys [flags] :as manifest}]
  (and (every? (comp label? manifest) [:java :postgres])
       (every? (comp sha256? manifest) [:fixture :runner])
       (every? (comp pos-int? manifest) [:processors :heap-limit :blob])
       (sequential? flags) (every? keyword? flags)))

(defn- valid-settings?
  [{:keys [targets flags variant-id] :as env}]
  (and (map? env) (valid-environment? env)
       (= :incremental-v3 variant-id)
       (every? (comp sha256? env) [:machine :application :heads :leaf :report :incremental :delta :relations :equivalence])
       (every? (set flags) [:file-validation :file-schema-validation])
       (not-any? (set flags) [:soft-file-validation :soft-file-schema-validation
                              :auto-file-snapshot :file-catch-up :redis-cache])
       (map? targets) (= (set (cases :incremental)) (set (keys targets)))
       (every? label? (vals targets))))

(defn- get-manifest
  [out [phase seed :as block]]
  (let [file     (io/file (get-directory out block) "manifest.edn")
        manifest (parse-map file 0 (slurp file))]
    (when-not (and (= phase (:phase manifest)) (= seed (:seed manifest))
                   (label? (:run manifest)) (valid-environment? manifest))
      (throw (ex-info "Invalid process manifest" {:block block})))
    manifest))

(defn- get-samples
  [out [phase seed :as block] manifest candidate]
  (let [file (io/file (get-directory out block) "samples.edn")]
    (with-open [reader (io/reader file)]
      (let [rows    (into [] (map-indexed (partial parse-map file)) (line-seq reader))
            groups  (group-by :phase rows)
            warmups (:warmup groups)
            samples (get groups phase)
            timed   (concat warmups samples)
            key-fn  (juxt :scenario :round :position :variant :signature)
            key-fn  (if (incremental? candidate)
                      (fn [row]
                        (conj (key-fn row) (if (#{:setup :reset} (:phase row)) (:for-phase row) (:phase row))))
                      key-fn)]
        (doseq [row rows]
          (when-not (and (= seed (:seed row)) (= (:run manifest) (:run row))
                         (contains? #{:initial :setup :reset :warmup phase} (:phase row)))
            (throw (ex-info "Sample identity differs from manifest" {:block block})))
          (when (and (incremental? candidate)
                     (not= (:signature row) (get-in manifest [:targets (:scenario row)] ::unknown)))
            (throw (ex-info "Sample signature differs from manifest" {:block block :scenario (:scenario row)})))
          (when-not (= :accepted (:outcome row))
            (throw (ex-info "Unexpected sample outcome" {:block block :phase (:phase row)}))))
        (when-not (= {:s2 1 :s3 1} (frequencies (map :scenario (:initial groups))))
          (throw (ex-info "Incomplete initial saves" {:block block})))
        (if (= phase :measure)
          (validate-block candidate [:warmup seed] warmups)
          (when (seq warmups)
            (throw (ex-info "Unexpected warmup" {:block block}))))
        ;; A truncated file can contain the last timed save but not its reset.
        (when (incremental? candidate)
          (let [expected (for [row timed
                               :when (and (zero? (:position row)) (not (#{:s3 :s4-four :s5} (:scenario row))))
                               step [0 1]]
                           [(key-fn row) step])]
            (when-not (= (frequencies expected) (frequencies (map (juxt key-fn :step) (:setup groups))))
              (throw (ex-info "Missing or mismatched setup" {:block block})))))
        (when-not (= (frequencies (map key-fn timed))
                     (frequencies (map key-fn (:reset groups))))
          (throw (ex-info "Missing or mismatched reset" {:block block})))
        samples))))

(defn- valid-margins?
  [expected margins]
  (and (map? margins) (= (set expected) (set (keys margins)))
       (every? #(and (measurement? %) (>= % 1)) (vals margins))))

(defn- get-comparison
  [{:keys [candidate previous variant-id margins] :or {candidate :aa} :as manifest}]
  ;; Archived calibration manifests predate the candidate and previous fields.
  (case candidate
    :aa (when (= :original (get manifest :previous :original))
          {:candidate :aa})
    (:b :d)
    (when (and (= [previous variant-id] (case candidate
                                          :b [:original :propagated]
                                          :d [:b :leaf-rename]))
               (valid-margins? scenarios margins))
      {:candidate candidate :variant-id variant-id :margins margins})
    (:incremental-aa :incremental)
    (when (and (valid-settings? manifest)
               (if (= candidate :incremental-aa)
                 (and (= previous :original) (nil? margins) (nil? (:calibration manifest)))
                 (and (= previous :b) (sha256? (:calibration manifest))
                      (valid-margins? (cases candidate) margins)
                      (empty? (recalibrate margins)))))
      {:candidate candidate :variant-id variant-id :settings (settings manifest)
       :calibration (:calibration manifest) :margins margins})
    nil))

(defn- get-series
  [out]
  (let [blocks     (blocks)
        manifests  (into {} (for [block blocks] [block (get-manifest out block)]))
        shared     #(dissoc % :run :phase :seed)
        comparison (get-comparison (manifests (first blocks)))]
    (when-not (apply = (map shared (vals manifests)))
      (throw (ex-info "Inconsistent environment across manifests" {})))
    (when-not comparison
      (throw (ex-info "Invalid comparison in process manifest" {})))
    (assoc comparison :series
           (into {} (for [block blocks]
                      [block (get-samples out block (manifests block) (:candidate comparison))])))))

(defn- complete-pairs?
  [stats arms n]
  (and (= n (get-in stats [:paired :n]))
       (every? #(= n (get-in stats [% :n])) arms)))

(defn- calibration-cell?
  [arms signature {:keys [path fallback-reason rpc-ms epsilon stages-ms work resources] :as cell}]
  (let [{:keys [ci95-pct by-seed]} rpc-ms
        rounds                    (:measure round-count)
        n                         (* rounds (count *seeds*))]
    (and (= signature (:signature cell)) (nil? path) (nil? fallback-reason)
         (every? #(map? (get work %)) arms)
         (every? #(contains? resources %) [:cpu-ms :allocated-bytes :gc-count :gc-ms :max-observed-heap])
         (every? #(complete-pairs? (get stages-ms %) arms n) incremental-stages)
         (complete-pairs? rpc-ms arms n)
         (map? by-seed) (= (set *seeds*) (set (keys by-seed)))
         (every? #(complete-pairs? % arms rounds) (vals by-seed))
         (vector? ci95-pct) (= 2 (count ci95-pct))
         (every? #(and (number? %) (Double/isFinite (double %))) ci95-pct)
         (<= (first ci95-pct) (second ci95-pct))
         (= epsilon (:epsilon (margin-report nil rpc-ms))))))

(defn- valid-calibration?
  [{:keys [candidate previous variant-id runs comparisons margins] :as report} env]
  (and (= [:incremental-aa :original :incremental-v3] [candidate previous variant-id])
       (= env (:settings report)) (valid-settings? env)
       (= bootstrap (:bootstrap report))
       (map? runs) (= (set (blocks)) (set (keys runs)))
       (every? label? (vals runs)) (apply distinct? (vals runs))
       (map? comparisons) (= (set calibration-pairs) (set (keys comparisons)))
       (every? (fn [[arms cells]]
                 (and (map? cells) (= (set (keys (:targets env))) (set (keys cells)))
                      (every? (fn [[s cell]] (calibration-cell? arms (get-in env [:targets s]) cell))
                              cells)))
               comparisons)
       (valid-margins? (cases candidate) margins)
       (= margins (calibration-margins comparisons))
       (= [] (:recalibrate report) (recalibrate margins))))

(defn calibration
  "Require a complete incremental A/A report for the same environment and
  targets. Hash the exact bytes parsed, not a reprinted EDN value."
  [path manifest]
  (when-not (and path (.isFile (io/file path)))
    (throw (ex-info "Missing incremental calibration report" {})))
  (let [data   (Files/readAllBytes (.toPath (io/file path)))
        report (parse-map path 0 (String. data "UTF-8"))]
    (when-not (valid-calibration? report (settings manifest))
      (throw (ex-info "Incomplete, noisy or incompatible incremental calibration" {})))
    {:margins (:margins report)
     :calibration (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") data))}))

(defn -main
  ([out] (-main out nil))
  ([out mode]
   (binding [*seeds* (case mode
                       nil [1201 1202 1203]
                       "repeat" [1204 1205 1206]
                       "combined" [1201 1202 1203 1204 1205 1206])]
     (let [result (build-report (get-series out))
           text   (with-out-str (pp/pprint result))
           file   (if mode (str "report-" mode ".edn") "report.edn")]
       (spit (io/file out file) text)
       (print text)))))
