;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-report-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [save-validation-report :as report])
  (:import
   java.nio.file.attribute.FileAttribute
   java.nio.file.Files
   java.security.MessageDigest
   java.util.HexFormat))

(deftest summary-uses-upper-rank-for-p95-and-keeps-outliers
  (is (= {:n 36 :min 1 :q1 9.5 :p50 18.5 :q3 27.5 :iqr 18.0 :p95 35 :max 999}
         (report/summary (cons 999 (range 1 36))))))

(deftest a-single-observation-has-no-interquartile-spread
  (is (= 0.0 (:iqr (report/summary [5.0])))))

(deftest faster-candidate-has-positive-savings
  (is (= {:n 1 :median-difference 5.0 :median-gain-pct 25.0 :wins 1 :ties 0 :losses 0}
         (report/paired [[20.0 15.0]]))))

(deftest slower-candidate-has-negative-savings
  (is (= {:n 1 :median-difference -5.0 :median-gain-pct -25.0 :wins 0 :ties 0 :losses 1}
         (report/paired [[20.0 25.0]]))))

(deftest equal-times-count-as-ties
  (is (= {:n 1 :median-difference 0.0 :median-gain-pct 0.0 :wins 0 :ties 1 :losses 0}
         (report/paired [[20.0 20.0]]))))

(deftest zero-reference-has-no-relative-gain
  (is (= {:n 1 :median-difference -3.0 :wins 0 :ties 0 :losses 1}
         (report/paired [[0 3]]))))

(deftest medians-are-computed-after-pairing
  ;; The two arm medians are 20 and 15, but the median saving is 10.
  (let [result (report/paired [[10 15] [20 10] [100 90]])]
    (is (= 10.0 (:median-difference result)))
    (is (= 10.0 (:median-gain-pct result)))
    (is (= [2 0 1] ((juxt :wins :ties :losses) result)))))

(deftest bootstrap-resamples-processes-before-rounds
  ;; Pooling the 36 rounds would almost always give a median of zero.
  (let [groups (mapv #(vec (repeat 12 %)) [-10.0 0.0 20.0])]
    (is (= [-10.0 20.0] (report/bootstrap-ci 1201 groups)))))

(deftest bootstrap-is-seeded
  (let [groups (mapv vec (partition 12 (map double (range 36))))
        ci     (report/bootstrap-ci 1201 groups)]
    (is (= ci (report/bootstrap-ci 1201 groups)))
    (is (not= ci (report/bootstrap-ci 1202 groups)))))

(deftest bootstrap-resamples-rounds-within-process
  ;; Resampling only JVMs would leave this median unchanged at 5.5.
  (let [groups  (vec (repeat 3 (vec (range 12))))
        [lo hi] (report/bootstrap-ci 1201 groups)]
    (is (< lo 5.5 hi))))

(def ^:private incremental-cases
  [:s1 :s2 :s3 :s4-one :s4-four :s5 :s1-new :s2-new :s1-stale :s2-stale
   :s1-opacity :s2-opacity :s1-move :s2-move])

(def ^:private incremental-arms
  #{:original :b :incremental-ref :incremental-both :b-incremental-ref :b-incremental-both})

(deftest incremental-schedules-balance-positions-and-predecessors
  (let [rounds (mapv #(report/arm-order :incremental 1201 %) (range 12))
        slots  (frequencies (mapcat #(map-indexed vector %) rounds))
        pairs  (frequencies (mapcat #(partition 2 1 %) rounds))]
    (is (true? (report/incremental? :incremental)))
    (is (true? (report/incremental? :incremental-aa)))
    (is (false? (report/incremental? :d)))
    (is (= incremental-cases (report/cases :incremental) (report/cases :incremental-aa)))
    (is (= rounds (mapv #(report/arm-order :incremental-aa 1201 %) (range 12))))
    (is (= incremental-arms (set (first rounds))))
    (is (= {2 36} (frequencies (vals slots))))
    (is (= {2 30} (frequencies (vals pairs))))))

(deftest incremental-paths-are-specific-to-the-protocol
  (is (= [:s1 :s2 :s1 :s2] (mapv report/base-case (take-last 4 incremental-cases))))
  (is (= :batch (report/expected-path :guarded-ref :s4-one)))
  (is (= :ref (report/expected-path nil :guarded-ref :s1)))
  (is (= [:both :both :ineligible :both :batch :ineligible :new :new :stale :stale
          :both :both :both :both]
         (mapv #(report/expected-path :incremental :b-incremental-both %) incremental-cases)))
  (is (= :ref (report/expected-path :incremental :incremental-ref :s1-move)))
  (is (nil? (report/expected-path :incremental :b :s1)))
  (is (every? nil? (for [arm incremental-arms
                         scenario incremental-cases]
                     (report/expected-path :incremental-aa arm scenario)))))

(defn- calibration-time
  [arm scenario]
  (cond
    (and (= arm :b-incremental-both) (= scenario :s1)) 102.3456789
    (and (= arm :incremental-ref) (= scenario :s1-new)) 96.0
    :else 100.0))

(defn- samples
  [phase seed candidate]
  (vec
   (for [scenario (report/cases candidate)
         round    (range (case phase :measure 12 :warmup 3 1))
         [position arm] (map-indexed vector (report/arm-order candidate seed round))
         :let [path (report/expected-path candidate arm scenario)]]
     {:phase phase
      :seed seed
      :run (str (name phase) "-" seed)
      :round round
      :position position
      :scenario scenario
      :signature (name scenario)
      :variant arm
      :path path
      :fallback-reason (when-not (#{:both :ref} path) path)
      :outcome :accepted
      :rpc-ms (cond
                (= phase :diagnose) 9999.0
                (= candidate :incremental-aa) (calibration-time arm scenario)
                (= arm :original) 100.0
                (= arm :b-incremental-both) 72.0
                (= arm :incremental-ref) 80.0
                (= arm :b-guarded-ref) 72.0
                (= arm :guarded-ref) 80.0
                (#{:s1 :s4-one} scenario) 90.0
                (= scenario :s2) ({1201 80.0 1202 100.0 1203 110.0} seed 100.0)
                (#{:s4-four :s5} scenario) 110.0
                :else 100.0)
      :stages (cond-> {:referential 40.0 :schema 20.0 :apply 10.0 :persist 15.0}
                (report/incremental? candidate)
                (merge {:evidence 0.0 :acquisition 0.0 :selector 0.0 :relations 0.0
                        :detector 0.0 :preload 0.0 :repair 0.0}))
      :work (if (= phase :diagnose)
              {:decodes (if (= arm :original) 0 3)}
              {:allocated-bytes (if (= arm :original) 100 110)
               :gc-ms (if (zero? round) (if (= arm :original) 20 24) 0)
               :gc-count (if (and (= arm candidate) (zero? round)) 1 0)})})))

(def ^:private series
  (into {} (for [[phase seed :as block] [[:measure 1201] [:measure 1202] [:measure 1203]
                                         [:verify 1201] [:diagnose 1201]]]
             [block (samples phase seed :aa)])))

(defn- invalid-row
  [fields]
  (report/validate-series (update-in series [[:measure 1201] 0] merge fields)))

(deftest missing-arm-invalidates-series
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Incomplete"
                        (report/validate-series (update series [:measure 1201] pop)))))

(deftest duplicate-arm-invalidates-series
  (let [row (first (get series [:measure 1201]))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate"
                          (report/validate-series (update series [:measure 1201] conj row))))))

(deftest swapped-arm-labels-disagree-with-seeded-positions
  (let [swapped (-> series
                    (assoc-in [[:measure 1201] 0 :variant] :original)
                    (assoc-in [[:measure 1201] 1 :variant] :aa))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"position"
                          (report/validate-series swapped)))))

(deftest invalid-position-is-not-an-arm
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:position 2}))))

(deftest b-is-not-a-calibration-arm
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:variant :b}))))

(deftest unexpected-round-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:round 12}))))

(deftest unexpected-scenario-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:scenario :s6}))))

(deftest wrong-seed-invalidates-process
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:seed 1203}))))

(deftest mixed-runs-in-one-process-are-invalid
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:run "other"}))))

(deftest reused-process-id-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-series
                (update series [:diagnose 1201] #(mapv (fn [r] (assoc r :run "measure-1201")) %))))))

(deftest wrong-phase-is-not-silently-dropped
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:phase :verify}))))

(deftest different-signature-in-diagnosis-invalidates-comparison
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-series (assoc-in series [[:diagnose 1201] 0 :signature] "other")))))

(deftest missing-diagnostic-work-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-series (update-in series [[:diagnose 1201] 0] dissoc :work)))))

(deftest incomplete-verification-invalidates-series
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Incomplete"
                        (report/validate-series (update series [:verify 1201] pop)))))

(deftest failed-diagnosis-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-series (assoc-in series [[:diagnose 1201] 0 :outcome] :failed)))))

(deftest rejected-rpc-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:outcome :rejected}))))

(deftest zero-rpc-duration-is-not-a-valid-reference
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:rpc-ms 0.0}))))

(deftest nonfinite-rpc-duration-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:rpc-ms ##NaN}))))

(deftest negative-stage-duration-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-series (assoc-in series [[:measure 1202] 0 :stages :apply] -1.0)))))

(deftest missing-required-stage-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-series (update-in series [[:measure 1202] 0 :stages] dissoc :schema)))))

(deftest inconsistent-optional-stage-coverage-invalidates-series
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stage coverage"
                        (report/validate-series (assoc-in series [[:measure 1202] 0 :stages :extra] 1.0)))))

(defn- write-block
  [dir [phase seed] options]
  (let [candidate (get options :candidate :aa)
        rows      (samples phase seed candidate)
        run       (:run (first rows))
        file      (io/file dir run "samples.edn")
        manifest  {:run run :seed seed :phase phase :fixture (apply str (repeat 64 "a"))
                   :runner (apply str (repeat 64 "b")) :java "25" :processors 4
                   :heap-limit 8000000000 :blob 5 :flags '(:file-validation) :postgres "18"}
        warmups   (when (= :measure phase)
                    (map #(assoc % :run run) (samples :warmup seed candidate)))]
    (io/make-parents file)
    (spit (io/file dir run "manifest.edn") (pr-str (merge manifest options)))
    (with-open [writer (io/writer file)]
      (binding [*out* writer]
        (prn {:phase :initial :scenario :s3 :signature "s3" :run run :seed seed :outcome :accepted})
        (prn {:phase :initial :scenario :s2 :signature "s2" :run run :seed seed :outcome :accepted})
        (doseq [row (concat warmups (reverse rows))]
          (when (and (report/incremental? candidate) (zero? (:position row))
                     (not (#{:s3 :s4-four :s5} (:scenario row))))
            (let [setup (assoc row :phase :setup :for-phase (:phase row))]
              (prn (assoc setup :step 0))
              (prn (assoc setup :step 1))))
          (prn row)
          (prn (assoc row :phase :reset :for-phase (:phase row) :rpc-ms 9999.0)))))))

(defn- with-samples
  ([f] (with-samples {} f))
  ([options f]
   (let [dir (.toFile (Files/createTempDirectory "save-validation-report-" (make-array FileAttribute 0)))]
     (try
       (doseq [block (keys series)]
         (write-block dir block options))
       (f dir)
       (finally
         (run! io/delete-file (reverse (file-seq dir))))))))

(defn- change-manifest
  [dir block f]
  (let [file (io/file dir block "manifest.edn")]
    (spit file (pr-str (f (edn/read-string (slurp file)))))))

(def ^:private b-options
  {:candidate :b :previous :original :variant-id :propagated
   :margins {:s1 1.5 :s2 2 :s3 1 :s4-one 10 :s4-four 10 :s5 2.5}})

(def ^:private d-options
  (assoc b-options :candidate :d :previous :b :variant-id :leaf-rename))

(deftest leaf-report-pairs-each-mode-with-b-and-the-original
  (with-samples d-options
    (fn [dir]
      (let [r    (edn/read-string (with-out-str (report/-main dir)))
            s    (get-in r [:comparisons [:b :b-guarded-ref] :s1 :rpc-ms])
            arms [[:original :b] [:original :guarded-ref] [:original :b-guarded-ref] [:b :b-guarded-ref]]]
        (is (= :b (:previous r)))
        (is (= 13 (count (:comparisons r))))
        (is (= [10.0 20.0 28.0 20.0]
               (mapv #(get-in r [:comparisons % :s1 :rpc-ms :paired :median-gain-pct]) arms)))
        (is (= 1.5 (get-in r [:comparisons [:b :b-guarded-ref] :s1-new :epsilon])))
        (is (= 36 (get-in s [:paired :n])))
        (is (= 90.0 (get-in s [:b :p50])))
        (is (= 72.0 (get-in s [:b-guarded-ref :p50])))
        (is (= 18.0 (:mean-saving-ms s)))
        (is (= [20.0 20.0] (:ci95-pct s)))))))

(deftest missing-combined-arm-invalidates-the-whole-series
  (let [blocks (into {} (for [[phase seed :as block] (keys series)]
                          [block (samples phase seed :d)]))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Incomplete"
                          (report/validate-series :d (update blocks [:measure 1202] pop))))))

(deftest wrong-evidence-path-invalidates-a-sample
  (let [blocks (into {} (for [[phase seed :as block] (keys series)]
                          [block (samples phase seed :d)]))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid sample"
                          (report/validate-series :d (assoc-in blocks [[:measure 1202] 0 :path] :new))))))

(deftest break-even-uses-the-mean-cost-of-a-miss
  (is (= {:hit-rate 0.2 :hits-to-recover 2}
         (report/break-even 80.0 -20.0 -90.0))))

(deftest a-costly-hit-cannot-amortize-acquisition
  (is (nil? (report/break-even -1.0 -10.0 -50.0))))

(deftest a-faster-miss-requires-no-minimum-hit-rate
  (is (= {:hit-rate 0.0 :hits-to-recover 0} (report/break-even 80.0 3.0 5.0))))

(deftest repetition-requires-three-new-processes
  (with-samples b-options
    (fn [dir]
      (write-block dir [:measure 1204] b-options)
      (is (thrown? java.io.FileNotFoundException (report/-main dir "combined"))))))

(deftest repetition-reports-separate-and-pooled-pairs
  (with-samples b-options
    (fn [dir]
      (doseq [seed [1204 1205 1206]]
        (write-block dir [:measure seed] b-options))
      (let [repeat-report (edn/read-string (with-out-str (report/-main dir "repeat")))
            combined      (edn/read-string (with-out-str (report/-main dir "combined")))]
        (is (= [1204 1205 1206] (keys (get-in repeat-report [:scenarios :s1 :rpc-ms :by-seed]))))
        (is (= 36 (get-in repeat-report [:scenarios :s1 :rpc-ms :paired :n])))
        (is (= 72 (get-in combined [:scenarios :s1 :rpc-ms :paired :n])))
        (is (not (.exists (io/file dir "report.edn"))))))))

(defn- invalid-options
  [options]
  (with-samples options
    (fn [dir]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"manifest" (report/-main dir))))))

(deftest unsupported-candidate-is-not-a-calibration
  (invalid-options (assoc b-options :candidate :c)))

(deftest b-requires-the-original-reference
  (invalid-options (dissoc b-options :previous)))

(deftest b-requires-a-variant-id
  (invalid-options (dissoc b-options :variant-id)))

(deftest b-requires-a-margin-for-every-scenario
  (invalid-options (update b-options :margins dissoc :s5)))

(deftest b-rejects-a-nonfinite-margin
  (invalid-options (assoc-in b-options [:margins :s1] ##Inf)))

(deftest b-rejects-a-margin-below-the-calibration-floor
  (invalid-options (assoc-in b-options [:margins :s1] 0.5)))

(def ^:private calibration-options
  (merge {:candidate :incremental-aa :previous :original :variant-id :incremental-v3
          :flags [:file-schema-validation :file-validation]
          :targets (zipmap incremental-cases (map name incremental-cases))}
         (zipmap [:heads :leaf :report :incremental :delta :relations :equivalence :machine :application]
                 (repeat (apply str (repeat 64 "c"))))))

(def ^:private incremental-options
  (assoc calibration-options :candidate :incremental :previous :b))

(deftest incremental-measurements-require-calibration
  (invalid-options incremental-options))

(deftest incremental-calibration-requires-all-source-hashes
  (invalid-options (dissoc calibration-options :delta)))

(deftest incremental-calibration-needs-every-strict-preparation
  (with-samples calibration-options
    (fn [dir]
      (let [file (io/file dir "measure-1201" "samples.edn")]
        (spit file (str/replace-first (slurp file) ":step 1" ":step 0"))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"setup" (report/-main dir)))))))

(deftest incremental-calibration-cannot-mix-in-real-hits
  (let [rows (samples :verify 1201 :incremental-aa)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid sample"
                          (report/validate-series :incremental-aa
                                                  {[:verify 1201] (assoc-in rows [0 :path] :ref)})))))

(deftest incorrect-fallback-reason-invalidates-incremental-comparison
  (let [rows (samples :verify 1201 :incremental)
        pos  (first (keep-indexed #(when (= :ineligible (:path %2)) %1) rows))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid sample"
                          (report/validate-series :incremental
                                                  {[:verify 1201] (assoc-in rows [pos :fallback-reason] :batch)})))))

(deftest missing-detector-time-invalidates-incremental-calibration
  (let [rows (samples :verify 1201 :incremental-aa)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid sample"
                          (report/validate-series :incremental-aa
                                                  {[:verify 1201] (update-in rows [0 :stages] dissoc :detector)})))))

(deftest incremental-signatures-must-match-targets-even-across-identical-runs
  (with-samples (assoc-in calibration-options [:targets :s2-move] "different")
    (fn [dir]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"signature" (report/-main dir))))))

(deftest warmup-signatures-are-not-exempt
  (with-samples calibration-options
    (fn [dir]
      (let [file (io/file dir "measure-1201" "samples.edn")]
        (spit file (str/replace-first (slurp file) ":signature \"s1\"" ":signature \"other\""))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"signature" (report/-main dir)))))))

;; Generate the full six-position calibration once. Each consumer gets a
;; separate file so corrupting one report cannot affect another test.
(def ^:private aa-report
  (delay
    (with-samples calibration-options
      (fn [dir]
        (edn/read-string (with-out-str (report/-main dir)))))))

(defn- with-calibration
  [result f]
  (let [file (java.io.File/createTempFile "incremental-aa-" ".edn")]
    (try
      (spit file (pr-str result))
      (f file)
      (finally
        (io/delete-file file)))))

(defn- get-manifest
  [dir]
  (edn/read-string (slurp (io/file dir "verify-1201" "manifest.edn"))))

(defn- read-calibration
  [file options]
  (report/calibration file (merge (:settings @aa-report) options)))

(deftest calibration-uses-the-worst-of-five-pairs-at-full-precision
  (with-calibration @aa-report
    (fn [file]
      (let [opts   (read-calibration file incremental-options)
            digest (MessageDigest/getInstance "SHA-256")]
        (is (= 5 (count (:comparisons @aa-report))))
        (is (= [] (:recalibrate @aa-report)))
        (is (= (.formatHex (HexFormat/of) (.digest digest (Files/readAllBytes (.toPath file))))
               (:calibration opts)))
        (is (= (:margins @aa-report) (:margins opts)))
        (is (= (- 102.3456789 100.0) (get-in opts [:margins :s1])))
        (is (= 4.0 (get-in opts [:margins :s1-new])))
        (is (= 1.0 (get-in opts [:margins :s2])))))))

(deftest calibration-rejects-an-incomplete-comparison
  (with-calibration (update-in @aa-report [:comparisons [:original :b]] dissoc :s5)
    (fn [file]
      (is (thrown? clojure.lang.ExceptionInfo (read-calibration file incremental-options))))))

(deftest calibration-rejects-a-missing-process
  (with-calibration (update-in @aa-report [:comparisons [:original :b] :s4-one :rpc-ms :by-seed] dissoc 1203)
    (fn [file]
      (is (thrown? clojure.lang.ExceptionInfo (read-calibration file incremental-options))))))

(deftest calibration-rejects-intervals-inconsistent-with-the-margin
  (with-calibration (assoc-in @aa-report [:comparisons [:original :b] :s4-one :rpc-ms :ci95-pct] [-5.0 1.0])
    (fn [file]
      (is (thrown? clojure.lang.ExceptionInfo (read-calibration file incremental-options))))))

(deftest calibration-rejects-rewritten-margins
  (with-calibration (assoc-in @aa-report [:margins :s1] 1.0)
    (fn [file]
      (is (thrown? clojure.lang.ExceptionInfo (read-calibration file incremental-options))))))

(deftest calibration-rejects-a-noisy-primary-scenario
  (with-calibration (assoc @aa-report :recalibrate [:s1])
    (fn [file]
      (is (thrown? clojure.lang.ExceptionInfo (read-calibration file incremental-options))))))

(deftest calibration-rejects-different-targets
  (with-calibration @aa-report
    (fn [file]
      (is (thrown? clojure.lang.ExceptionInfo
                   (read-calibration file (assoc-in incremental-options [:targets :s1-opacity] "other")))))))

(deftest calibration-rejects-a-different-machine
  (with-calibration @aa-report
    (fn [file]
      (is (thrown? clojure.lang.ExceptionInfo
                   (read-calibration file (assoc incremental-options :machine (apply str (repeat 64 "d")))))))))

(deftest incremental-report-pairs-controls-and-freezes-each-scenario-separately
  (with-calibration @aa-report
    (fn [file]
      (let [opts (read-calibration file incremental-options)]
        (with-samples (merge incremental-options opts)
          (fn [dir]
            (let [result (edn/read-string (with-out-str (report/-main dir)))
                  cells  (:comparisons result)
                  both   (cells [:b :b-incremental-both])]
              (is (= opts (report/calibration file (get-manifest dir))))
              (is (= opts (select-keys result [:margins :calibration])))
              (is (= 7 (count cells)))
              (is (= 20.0 (get-in both [:s1 :rpc-ms :paired :median-gain-pct])))
              (is (= 28.0 (get-in cells [[:original :b-incremental-both] :s1 :rpc-ms :paired :median-gain-pct])))
              (is (= :gain (get-in both [:s1 :margin-result])))
              (is (= 4.0 (get-in both [:s1-new :epsilon])))
              (is (= :both (get-in both [:s4-one :path])))
              (is (= :both (get-in both [:s1-move :path])))
              (is (nil? (get-in both [:s1-move :fallback-reason])))
              (is (= :stale (get-in both [:s2-stale :fallback-reason])))
              (is (= :ref (get-in cells [[:original :incremental-ref] :s1-opacity :path])))
              (is (= 0.0 (get-in result [:break-even [:b :b-incremental-both] :s1 :hit-rate]))))))))))

(deftest b-cannot-mix-variants-across-blocks
  (with-samples b-options
    (fn [dir]
      (change-manifest dir "diagnose-1201" #(assoc % :variant-id :other))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"environment" (report/-main dir))))))

(deftest b-cannot-change-margins-between-processes
  (with-samples b-options
    (fn [dir]
      (change-manifest dir "measure-1203" #(assoc-in % [:margins :s2] 1.5))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"environment" (report/-main dir))))))

(deftest b-rejects-calibration-rows
  (with-samples b-options
    (fn [dir]
      (write-block dir [:measure 1201] {})
      (change-manifest dir "measure-1201" #(merge % b-options))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"arm" (report/-main dir))))))

(deftest differing-verification-environment-invalidates-calibration
  (with-samples
    (fn [dir]
      (change-manifest dir "verify-1201" #(update % :heap-limit inc))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"environment" (report/-main dir))))))

(deftest manifest-must-match-its-block
  (with-samples
    (fn [dir]
      (change-manifest dir "measure-1202" #(assoc % :seed 1203))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"manifest" (report/-main dir))))))

(deftest manifest-must-identify-its-samples
  (with-samples
    (fn [dir]
      (change-manifest dir "diagnose-1201" #(assoc % :run "different"))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"identity" (report/-main dir))))))

(deftest a-missing-runner-hash-invalidates-the-manifest
  (with-samples
    (fn [dir]
      (change-manifest dir "measure-1203" #(assoc % :runner nil))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"manifest" (report/-main dir))))))

(deftest truncated-verification-after-final-sample-is-not-complete
  (with-samples
    (fn [dir]
      (let [file (io/file dir "verify-1201" "samples.edn")]
        (spit file (apply str (butlast (re-seq #"[^\n]+\n" (slurp file)))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"reset" (report/-main dir)))))))

(deftest failed-reset-invalidates-diagnosis
  (with-samples
    (fn [dir]
      (spit (io/file dir "diagnose-1201" "samples.edn")
            "{:phase :reset :run \"diagnose-1201\" :seed 1201 :outcome :failed}\n" :append true)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"outcome" (report/-main dir))))))

(deftest two-samples-on-one-line-are-not-silently-truncated
  (with-samples
    (fn [dir]
      (spit (io/file dir "measure-1201" "samples.edn") "{:phase :warmup} {}\n" :append true)
      (is (thrown? clojure.lang.ExceptionInfo (report/-main dir)))
      (is (not (.exists (io/file dir "report.edn")))))))

(deftest report-pairs-by-round-and-arm-not-file-order
  (with-samples
    (fn [dir]
      (let [printed (with-out-str (report/-main dir))
            result  (edn/read-string (slurp (io/file dir "report.edn")))
            cells   (:scenarios result)
            s1      (:s1 cells)
            rpc     (:rpc-ms s1)
            s2      (get-in cells [:s2 :rpc-ms])]
        (is (= result (edn/read-string printed)))
        (is (= [:original :aa] (:comparison result)))
        (is (not (contains? s1 :margin-result)))
        (is (= 10000 (get-in result [:bootstrap :resamples])))
        (is (= 1201 (get-in result [:bootstrap :seed])))
        (is (= 6 (count cells)))
        (is (= 36 (get-in rpc [:paired :wins])))
        (is (= 100.0 (get-in rpc [:original :max])))
        (is (= 90.0 (get-in rpc [:aa :p50])))
        (is (= [10.0 10.0] (:ci95-pct rpc)))
        (is (= 10.0 (:epsilon s1)))
        (is (= 20.0 (get-in cells [:s2 :epsilon])))
        (is (= 1.0 (get-in cells [:s3 :epsilon])))
        (is (= 10.0 (get-in cells [:s5 :epsilon])))
        (is (= [:s1 :s2] (:recalibrate result)))
        (is (= [1201 1202 1203] (get-in cells [:s5 :rpc-ms :p95-regression-seeds])))
        (is (true? (get-in cells [:s5 :rpc-ms :investigate-p95])))
        (is (false? (:investigate-p95 s2)))
        (is (= [:positive :zero :negative] (mapv :sign (vals (:by-seed s2)))))
        (is (= 110.0 (get-in s2 [:by-seed 1203 :aa :p50])))
        (is (= 40.0 (get-in s1 [:stages-ms :referential :original :p50])))
        (is (= :N/D (get-in s1 [:resources :cpu-ms])))
        (is (true? (get-in s1 [:resources :allocated-bytes :investigate])))
        (is (true? (get-in s1 [:resources :gc-ms :investigate])))
        (is (false? (get-in s1 [:resources :gc-count :investigate])))
        (is (= 3 (get-in s1 [:resources :gc-count :paired :losses])))
        (is (not (contains? (get-in s1 [:resources :gc-count :paired]) :median-gain-pct)))
        (is (= {:original {:decodes 0} :aa {:decodes 3}} (:work s1)))))))

(deftest b-compares-paired-gains-against-frozen-calibration-margins
  (with-samples b-options
    (fn [dir]
      (let [result (edn/read-string (with-out-str (report/-main dir)))
            cells  (:scenarios result)
            s1     (:s1 cells)
            rpc    (:rpc-ms s1)
            s2     (get-in cells [:s2 :rpc-ms])]
        (is (= [:original :b] (:comparison result)))
        (is (= :original (:previous result)))
        (is (= :propagated (:variant-id result)))
        (is (= (:margins b-options) (update-vals cells :epsilon)))
        (is (= :gain (:margin-result s1)))
        (is (= :loss (get-in cells [:s5 :margin-result])))
        (is (= :inconclusive (get-in cells [:s2 :margin-result])))
        (is (= :inconclusive (get-in cells [:s3 :margin-result])))
        (is (= :inconclusive (get-in cells [:s4-one :margin-result])))
        (is (= :inconclusive (get-in cells [:s4-four :margin-result])))
        (is (= [10.0 10.0] (:ci95-pct rpc)))
        (is (= 36 (get-in rpc [:paired :wins])))
        (is (= 90.0 (get-in rpc [:b :p50])))
        (is (not (contains? rpc :aa)))
        (is (= [:positive :zero :negative] (mapv :sign (vals (:by-seed s2)))))
        (is (= 110.0 (get-in s2 [:by-seed 1203 :b :p50])))
        (is (= [1203] (:p95-regression-seeds s2)))
        (is (= {:original 40.0 :b 40.0} (get-in s1 [:stages-ms :referential :p50-by-seed 1201])))
        (is (= {:original 20 :b 24} (get-in s1 [:resources :gc-ms :total-by-seed 1202])))
        (is (= [1201 1202 1203] (get-in s1 [:resources :allocated-bytes :regression-seeds])))
        (is (= {:original {:decodes 0} :b {:decodes 3}} (:work s1)))))))
