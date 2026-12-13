;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-experiment-test
  (:require
   [app.common.files.validate :as val]
   [app.common.uuid :as uuid]
   [clojure.test :as t]
   [save-validation-b :as b]
   [save-validation-experiment :as exp]))

(t/deftest order-is-balanced
  (let [rows (exp/schedule 1201 :measure 12 :aa)]
    (t/is (= 144 (count rows)))
    (t/is (= #{6} (set (vals (frequencies (map (juxt :variant :position :scenario) rows))))))
    (t/is (= [:aa :original] (mapv :variant (take 2 rows))))
    (t/is (= rows (exp/schedule 1201 :measure 12 :aa)))
    (t/is (not= rows (exp/schedule 1202 :measure 12 :aa)))))

(t/deftest propagated-heads-only-compete-with-the-original
  (let [args ["fixture" "b" "original" "measure" "1201" "unused-b-output"]
        opts (exp/parse-options args)
        rows (exp/schedule 1201 :measure 12 (:candidate opts))]
    (t/is (= :propagated (:variant-id opts)))
    (t/is (= {:original 72 :b 72} (frequencies (map :variant rows))))
    (t/is (thrown? Exception (exp/parse-options (assoc args 2 "a"))))))

(t/deftest leaf-schedule-keeps-every-control-and-evidence-state
  (let [opts (exp/parse-options ["fixture" "d" "b" "measure" "1201" "unused-d-output"])
        rows (exp/schedule 1201 :measure 12 (:candidate opts))
        arms (set (map :variant rows))]
    (t/is (= :b (:previous opts)))
    (t/is (= 10 (count arms)))
    (t/is (= 1200 (count rows)))
    (t/is (= #{12} (set (vals (frequencies (map (juxt :variant :scenario) rows))))))
    (t/is (= #{1 2} (set (vals (frequencies (map (juxt :variant :position :scenario) rows))))))))

(t/deftest same-changes-with-different-commit-boundaries
  (let [target {:ids [1 2 3 4] :page-id 5}
        single (exp/commits target :s4-one "new" 6)
        many   (exp/commits target :s4-four "new" 6)]
    (t/is (= 1 (count single)))
    (t/is (= 4 (count many)))
    (t/is (= (mapcat :changes single) (mapcat :changes many)))
    (t/is (every? #(= 6 (:base-revn %)) many))))

(t/deftest unexpected-save-does-not-count
  (t/is (thrown? Exception (exp/check-result {:result {:saved-revn 1 :rejected {}}} 0))))

(t/deftest equal-resolution-counts-do-not-hide-a-different-target
  (let [work {:resolution-trace "control" :resolutions 2 :ref-attempts 3 :child-visits 5}
        seen (exp/check-trace nil work)]
    (t/is (= seen (exp/check-trace seen (assoc work :propagated 2))))
    (t/is (thrown? Exception (exp/check-trace seen (assoc work :resolution-trace "different"))))))

(t/deftest failed-page-does-not-supply-heads-to-a-later-individual-check
  (let [id       (uuid/next)
        root     {:id uuid/zero :parent-id uuid/zero :type :frame :shapes [id]}
        copy     {:id id :type :frame :parent-id uuid/zero :component-root true
                  :component-file (uuid/next) :component-id (uuid/next) :shape-ref (uuid/next)}
        page     {:id (uuid/next) :objects {uuid/zero root id copy}}
        file     {:id (uuid/next) :features #{"components/v2"} :data {:pages-index {(:id page) page}}}
        work     (volatile! {})
        hooks    (b/hooks work)
        fail     (fn [shape f p]
                   (when (= id (:id shape))
                     (#'val/find-ref-shape* f p {} shape)
                     (throw (ex-info "Stop descent" {}))))]
    (t/is (thrown-with-msg? Exception #"Stop descent"
                            (exp/probe (assoc hooks #'val/check-geometry fail)
                                       #(val/validate-file file {}))))
    (t/is (= 1 (:propagated @work)))
    (exp/probe hooks #(val/validate-shape uuid/zero file page {}))
    (t/is (= 1 (:propagated @work)))
    (t/is (= {:unverified-path 1} (:fallbacks @work)))))

(t/deftest calibration-rejects-unimplemented-arms
  (t/is (thrown? Exception (exp/parse-options ["fixture" "a" "original" "measure" "1201" "out"]))))

(t/deftest calibration-rejects-reused-output
  (t/is (thrown? Exception (exp/parse-options ["fixture" "aa" "original" "measure" "1201" "."]))))

(t/deftest calibration-refuses-external-services
  (t/is (thrown? Exception (exp/check-isolation nil nil)))
  (t/is (thrown? Exception (exp/check-isolation "test-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" "/tmp/penpot")))
  (t/is (thrown? Exception (exp/check-isolation "not-a-tenant" "/tmp/penpot/isolated-test"))))

(defn- marker [] :original)

(t/deftest failed-probe-restores-control
  (t/is (thrown? Exception
                 (exp/probe {#'marker (constantly :wrapped)}
                            (fn []
                              (t/is (= :wrapped (marker)))
                              (throw (ex-info "fixture failure" {}))))))
  (t/is (= :original (marker))))

(defn -main
  []
  (exp/with-system
    (fn []
      (require 'save-validation-report-test)
      (exp/run-tests ['save-validation-experiment-test
                      'save-validation-report-test
                      'save-validation-d-test
                      'save-validation-incremental-test
                      'save-validation-relations-test
                      'save-validation-delta-test
                      'save-validation-equivalence]))))
