;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-objects-baseline-test
  (:require
   [app.common.types.objects-map :as omap]
   [clojure.datafy :as datafy]
   [clojure.test :as t]
   [save-validation-objects-baseline :as bench]))

(t/deftest fixtures-have-independent-expected-pending-state
  (let [first-page (bench/make-fixture 32 :many)
        second-page (bench/make-fixture 32 :many)
        first-objects (:objects first-page)
        second-objects (:objects second-page)]
    (t/is (not (identical? first-objects second-objects)))
    (t/is (= 4 (bench/pending-count first-objects)))
    (omap/get-data first-objects)
    (t/is (= 0 (bench/pending-count first-objects)))
    (t/is (= 4 (bench/pending-count second-objects)))
    (t/is (:modified (datafy/datafy second-objects)))))

(t/deftest fixture-states-include-unchanged-and-structural-edits
  (t/is (= 0 (bench/pending-count (:objects (bench/make-fixture 32 :unchanged)))))
  (t/is (= 1 (bench/pending-count (:objects (bench/make-fixture 32 :one)))))
  (t/is (= 1 (bench/pending-count (:objects (bench/make-fixture 32 :add-remove)))))
  (t/is (= 32 (count (:objects (bench/make-fixture 32 :add-remove))))))

(t/deftest a-compacted-fixture-cannot-be-used-as-a-pending-sample
  (let [page (bench/make-fixture 32 :one)]
    (omap/get-data (:objects page))
    (t/is (thrown? Exception (bench/check-fixture page 32 :one)))))

(t/deftest encoded-page-matches-ordinary-fressian
  (t/is (:verified (bench/measure-page 32 :long-text))))

(t/deftest isolated-string-writes-match-the-ordinary-writer
  (t/is (:verified (bench/measure-string :ascii)))
  (t/is (:verified (bench/measure-string :unicode)))
  (t/is (:verified (bench/measure-string :long))))

(t/deftest paired-comparison-rejects-missing-or-invalid-samples
  (let [row {:stage :ascii :scenario :ascii :size 32 :position 2 :phase :measure
             :verified true :ms 10.0 :cpu-ms 9.0 :allocated-bytes 100
             :raw-bytes 42 :page-bytes 42}
        candidate (assoc row :ms 9.0 :allocated-bytes 80)]
    (t/is (= 10.0 (get-in (bench/compare-pair row candidate) [:ms :gain-pct])))
    (t/is (= 20.0 (get-in (bench/compare-pair row candidate) [:allocated-bytes :gain-pct])))
    (t/is (thrown? Exception (bench/compare-pair row (assoc candidate :verified false))))
    (t/is (thrown? Exception (bench/compare-pair row (assoc candidate :position 3))))
    (t/is (thrown? Exception (bench/compare-pair row (dissoc candidate :cpu-ms))))
    (t/is (thrown? Exception (bench/compare-pair row (assoc candidate :raw-bytes 43))))))

(t/deftest comparison-requires-the-fixed-alternating-order
  (t/is (= [:baseline :candidate :candidate :baseline] bench/revision-order))
  (t/is (thrown? Exception (bench/check-revision-order [:baseline :candidate :baseline :candidate]))))

(t/deftest comparison-preserves-pairs-and-rejects-different-environments
  (let [cell  [:ascii 0 :ascii 2]
        row   {:stage :ascii :size 0 :scenario :ascii :position 2 :phase :measure
               :verified true :ms 10.0 :cpu-ms 9.0 :allocated-bytes 100 :raw-bytes 42}
        runs  (mapv (fn [i revision]
                      {:manifest {:revision revision :run-position i :started (* 10 i) :series :objects-baseline
                                  :protocol bench/protocol :java "same"
                                  :sources {"app/features/save/page_writer.clj" (name revision)}}
                       :completed (inc (* 10 i))
                       :rows {cell (cond-> row (= revision :candidate) (assoc :ms 9.0))}})
                    (range 4) bench/revision-order)
        paths (range 4)]
    (with-redefs [bench/read-run #(runs %)
                  bench/expected-cells (constantly [cell])]
      (let [result (get (bench/compare-runs paths) [:ascii 0 :ascii])]
        (t/is (= 2 (count (:pairs result))))
        (t/is (= 10.0 (get-in result [:dispersion :ms :median]))))
      (t/is (thrown? Exception (bench/compare-runs [0 1 1 3]))))
    (with-redefs [bench/read-run #(get (assoc-in runs [2 :manifest :java] "different") %)
                  bench/expected-cells (constantly [cell])]
      (t/is (thrown? Exception (bench/compare-runs paths))))))
