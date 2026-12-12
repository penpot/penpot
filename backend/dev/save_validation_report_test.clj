;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-report-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]
   [save-validation-report :as report])
  (:import
   java.nio.file.attribute.FileAttribute
   java.nio.file.Files))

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

(defn- samples
  [phase seed]
  (vec
   (for [scenario [:s1 :s2 :s3 :s4-one :s4-four :s5]
         round    (range (case phase :measure 12 :warmup 3 1))
         position [0 1]
         :let     [arm (if (even? (+ seed round position)) :original :aa)]]
     {:phase phase
      :seed seed
      :run (str (name phase) "-" seed)
      :round round
      :position position
      :scenario scenario
      :signature (name scenario)
      :variant arm
      :outcome :accepted
      :rpc-ms (cond
                (= phase :diagnose) 9999.0
                (= arm :original) 100.0
                (= scenario :s1) 90.0
                (= scenario :s2) ({1201 80.0 1202 100.0 1203 110.0} seed)
                (= scenario :s5) 110.0
                :else 100.0)
      :stages {:referential 40.0 :schema 20.0 :apply 10.0 :persist 15.0}
      :work (if (= phase :diagnose)
              {:decodes (if (= arm :original) 0 3)}
              {:allocated-bytes (if (= arm :original) 100 110)
               :gc-ms (if (zero? round) (if (= arm :original) 20 24) 0)
               :gc-count (if (and (= arm :aa) (zero? round)) 1 0)})})))

(def ^:private series
  (into {} (for [[phase seed :as block] [[:measure 1201] [:measure 1202] [:measure 1203]
                                         [:verify 1201] [:diagnose 1201]]]
             [block (samples phase seed)])))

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

(deftest unknown-arm-invalidates-series
  (is (thrown? clojure.lang.ExceptionInfo (invalid-row {:variant :a}))))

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
  [dir [phase seed] rows]
  (let [run      (:run (first rows))
        file     (io/file dir run "samples.edn")
        manifest {:run run :seed seed :phase phase :fixture (apply str (repeat 64 "a"))
                  :runner (apply str (repeat 64 "b")) :java "25" :processors 4
                  :heap-limit 8000000000 :blob 5 :flags '(:file-validation) :postgres "18"}
        warmups  (when (= :measure phase)
                   (map #(assoc % :run run) (samples :warmup seed)))]
    (io/make-parents file)
    (spit (io/file dir run "manifest.edn") (pr-str manifest))
    (with-open [writer (io/writer file)]
      (binding [*out* writer]
        (prn {:phase :initial :scenario :s3 :run run :seed seed :outcome :accepted})
        (prn {:phase :initial :scenario :s2 :run run :seed seed :outcome :accepted})
        (doseq [row (concat warmups (reverse rows))]
          (prn row)
          (prn (assoc row :phase :reset :rpc-ms 9999.0)))))))

(defn- with-samples
  [f]
  (let [dir (.toFile (Files/createTempDirectory "save-validation-report-" (make-array FileAttribute 0)))]
    (try
      (doseq [[block rows] series]
        (write-block dir block rows))
      (f dir)
      (finally
        (run! io/delete-file (reverse (file-seq dir)))))))

(defn- change-manifest
  [dir block f]
  (let [file (io/file dir block "manifest.edn")]
    (spit file (pr-str (f (edn/read-string (slurp file)))))))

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
