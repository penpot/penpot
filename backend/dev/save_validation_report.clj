;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-report
  "Rebuild the A/A calibration without invoking any RPC.
  From backend/: clojure -M:dev -m save-validation-report OUTPUT_DIRECTORY

  Only :measure contributes to the estimates. Stages may overlap. Positive
  differences mean :aa used less than :original. Epsilon is in percent;
  :recalibrate lists S1/S2 cells above 3%. Treat p95 as descriptive only."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.pprint :as pp]
   [clojure.string :as str])
  (:import
   (java.io PushbackReader StringReader)
   java.util.Random))

(def ^:private scenarios [:s1 :s2 :s3 :s4-one :s4-four :s5])
(def ^:private seeds [1201 1202 1203])
(def ^:private blocks (into [[:verify 1201] [:diagnose 1201]] (map #(vector :measure %) seeds)))
(def ^:private round-count {:verify 1 :diagnose 1 :warmup 3 :measure 12})
(def ^:private bootstrap-seed 1201)
(def ^:private resamples 10000)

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
  [[original aa]]
  (/ (* 100.0 (- original aa)) original))

(defn paired
  "Each pair is [original aa]. Never discard a zero baseline to compute a percentage."
  [pairs]
  (let [diffs (mapv (fn [[original aa]] (- original aa)) pairs)]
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

(defn- validate-row
  [phase seed rounds {:keys [scenario run round position variant rpc-ms stages signature] :as row}]
  (let [context (select-keys row [:phase :seed :scenario :round :position :variant])]
    (when-not (and (= phase (:phase row)) (= seed (:seed row))
                   (label? run) (label? signature) (some #{scenario} scenarios)
                   (integer? round) (<= 0 round (dec rounds))
                   (= :accepted (:outcome row))
                   (measurement? rpc-ms) (pos? rpc-ms)
                   (map? stages) (every? keyword? (keys stages))
                   (every? #(contains? stages %) [:referential :schema :apply :persist])
                   (every? measurement? (vals stages))
                   (or (not= :diagnose phase) (map? (:work row))))
      (throw (ex-info "Invalid A/A sample" (assoc context :block [phase seed]))))
    (when-not (and (#{0 1} position)
                   (= variant (if (even? (+ seed round position)) :original :aa)))
      (throw (ex-info "Unexpected arm or position" context)))))

(defn- validate-block
  [[phase seed :as block] rows]
  (let [rounds (round-count phase)
        index  (group-by (juxt :scenario :round :variant) rows)]
    (doseq [row rows]
      (validate-row phase seed rounds row))
    (when-let [duplicate (some (fn [[k v]] (when (> (count v) 1) k)) index)]
      (throw (ex-info "Duplicate arm" {:block block :sample duplicate})))
    ;; Each key is in the fixed domain, so uniqueness and size prove completeness.
    (when-not (= (count index) (* rounds 2 (count scenarios)))
      (throw (ex-info "Incomplete A/A block" {:block block :samples (count index)})))
    (when-not (apply = (map :run rows))
      (throw (ex-info "Mixed runs in one block" {:block block})))
    {:run (:run (first rows))
     :samples (update-vals index first)}))

(defn validate-series
  "Check every input block and scenario before computing any estimates."
  [series]
  (let [checked (into {} (for [block blocks] [block (validate-block block (get series block))]))
        rows    (mapcat (comp vals :samples) (vals checked))]
    (when-not (apply distinct? (map :run (vals checked)))
      (throw (ex-info "Reused run across processes" {})))
    (doseq [[scenario samples] (group-by :scenario rows)]
      (when-not (apply = (map :signature samples))
        (throw (ex-info "Inconsistent scenario signatures" {:scenario scenario})))
      (when-not (apply = (map (comp set keys :stages) (filter #(= :measure (:phase %)) samples)))
        (throw (ex-info "Inconsistent stage coverage" {:scenario scenario}))))
    checked))

(defn- summarize-pairs
  [pairs]
  {:original (summary (map first pairs))
   :aa (summary (map second pairs))
   :paired (paired pairs)})

(defn- process-report
  [pairs]
  (let [stats (summarize-pairs pairs)
        gain  (get-in stats [:paired :median-gain-pct])]
    (assoc stats :sign (cond (pos? gain) :positive (neg? gain) :negative :else :zero))))

(defn- metric-pairs
  [processes metric]
  (mapv (fn [rows] (mapv #(mapv metric %) rows)) processes))

(defn- regression-seeds
  "Zero baselines have no relative change. Keep their absolute differences."
  [by-seed metric]
  (vec (for [[seed {:keys [original aa]}] by-seed
             :let [baseline (metric original)]
             :when (and (pos? baseline) (> (metric aa) (* 1.05 baseline)))]
         seed)))

(defn- rpc-report
  [processes]
  (let [pairs   (metric-pairs processes :rpc-ms)
        gains   (mapv #(mapv gain-pct %) pairs)
        by-seed (into (sorted-map) (map vector seeds (map process-report pairs)))
        slower  (regression-seeds by-seed :p95)]
    (assoc (summarize-pairs (mapcat identity pairs))
           :by-seed by-seed
           :ci95-pct (bootstrap-ci bootstrap-seed gains)
           :p95-regression-seeds slower
           :investigate-p95 (>= (count slower) 2))))

(defn- by-seed
  [pairs aggregate]
  (into (sorted-map)
        (map (fn [seed rows]
               [seed {:original (aggregate (map first rows))
                      :aa (aggregate (map second rows))}])
             seeds pairs)))

(defn- metric-report
  [pairs]
  (assoc (summarize-pairs (mapcat identity pairs))
         :p50-by-seed (by-seed pairs median)))

(defn- resource-report
  "Compare process totals for sparse GC events, observed maxima for heap,
  and process medians for per-call CPU and allocations."
  [processes resource]
  (let [pairs (metric-pairs processes (comp resource :work))]
    (if (every? measurement? (mapcat identity (mapcat identity pairs)))
      (let [stats          (metric-report pairs)
            [basis values] (case resource
                             (:gc-count :gc-ms) [:total-by-seed (by-seed pairs #(reduce + %))]
                             :max-observed-heap [:max-by-seed (by-seed pairs #(reduce max %))]
                             [:p50-by-seed (:p50-by-seed stats)])
            worse          (regression-seeds values identity)]
        (assoc stats basis values :regression-seeds worse :investigate (>= (count worse) 2)))
      :N/D)))

(defn- scenario-report
  [checked scenario]
  (let [diagnosis (get-in checked [[:diagnose 1201] :samples])
        processes (mapv (fn [seed]
                          (let [rows (get-in checked [[:measure seed] :samples])]
                            (mapv (fn [round]
                                    [(rows [scenario round :original]) (rows [scenario round :aa])])
                                  (range (:measure round-count)))))
                        seeds)
        stages    (keys (get-in processes [0 0 0 :stages]))
        rpc       (rpc-report processes)]
    {:epsilon (reduce max 1.0 (map abs (:ci95-pct rpc)))
     :rpc-ms rpc
     :stages-ms (into (sorted-map)
                      (for [stage stages]
                        [stage (metric-report (metric-pairs processes (comp stage :stages)))]))
     :resources (into (sorted-map)
                      (for [key [:cpu-ms :allocated-bytes :gc-count :gc-ms :max-observed-heap]]
                        [key (resource-report processes key)]))
     :work {:original (:work (diagnosis [scenario 0 :original]))
            :aa (:work (diagnosis [scenario 0 :aa]))}}))

(defn- build-report
  [series]
  (let [checked (validate-series series)
        cells   (into (sorted-map) (for [s scenarios] [s (scenario-report checked s)]))]
    {:comparison [:original :aa]
     :previous :original
     :runs (into (sorted-map) (for [block blocks] [block (:run (checked block))]))
     :bootstrap {:seed bootstrap-seed :resamples resamples :levels [:process :round]}
     :recalibrate (filterv #(> (:epsilon (cells %)) 3.0) [:s1 :s2])
     :scenarios cells}))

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

(defn- get-manifest
  [out [phase seed :as block]]
  (let [file     (io/file (get-directory out block) "manifest.edn")
        manifest (parse-map file 0 (slurp file))
        flags    (:flags manifest)]
    (when-not (and (= phase (:phase manifest)) (= seed (:seed manifest))
                   (every? (comp label? manifest) [:run :java :postgres])
                   (every? (comp sha256? manifest) [:fixture :runner])
                   (every? (comp pos-int? manifest) [:processors :heap-limit :blob])
                   (sequential? flags) (every? keyword? flags))
      (throw (ex-info "Invalid process manifest" {:block block})))
    manifest))

(defn- get-samples
  [out [phase seed :as block] manifest]
  (let [file (io/file (get-directory out block) "samples.edn")]
    (with-open [reader (io/reader file)]
      (let [rows    (into [] (map-indexed (partial parse-map file)) (line-seq reader))
            groups  (group-by :phase rows)
            warmups (:warmup groups)
            samples (get groups phase)
            key-fn  (juxt :scenario :round :position :variant :signature)]
        (doseq [row rows]
          (when-not (and (= seed (:seed row)) (= (:run manifest) (:run row))
                         (contains? #{:initial :reset :warmup phase} (:phase row)))
            (throw (ex-info "Sample identity differs from manifest" {:block block})))
          (when-not (= :accepted (:outcome row))
            (throw (ex-info "Unexpected sample outcome" {:block block :phase (:phase row)}))))
        (when-not (= {:s2 1 :s3 1} (frequencies (map :scenario (:initial groups))))
          (throw (ex-info "Incomplete initial saves" {:block block})))
        (if (= phase :measure)
          (validate-block [:warmup seed] warmups)
          (when (seq warmups)
            (throw (ex-info "Unexpected warmup" {:block block}))))
        ;; A truncated file can contain the last timed save but not its reset.
        (when-not (= (frequencies (map key-fn (concat warmups samples)))
                     (frequencies (map key-fn (:reset groups))))
          (throw (ex-info "Missing or mismatched reset" {:block block})))
        samples))))

(defn- get-series
  [out]
  (let [manifests (into {} (for [block blocks] [block (get-manifest out block)]))
        settings  #(dissoc % :run :phase :seed)]
    (when-not (apply = (map settings (vals manifests)))
      (throw (ex-info "Inconsistent A/A environment across manifests" {})))
    (into {} (for [block blocks] [block (get-samples out block (manifests block))]))))

(defn -main
  [out]
  (let [result (build-report (get-series out))
        text   (with-out-str (pp/pprint result))]
    (spit (io/file out "report.edn") text)
    (print text)))
