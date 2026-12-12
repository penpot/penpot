;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-experiment-test
  (:require
   [clojure.test :as t]
   [save-validation-experiment :as exp]))

(t/deftest order-is-balanced
  (let [rows (exp/schedule 1201 :measure 12)]
    (t/is (= 144 (count rows)))
    (t/is (= #{6} (set (vals (frequencies (map (juxt :variant :position :scenario) rows))))))
    (t/is (= [:aa :original] (mapv :variant (take 2 rows))))
    (t/is (= rows (exp/schedule 1201 :measure 12)))
    (t/is (not= rows (exp/schedule 1202 :measure 12)))))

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
                      'save-validation-equivalence]))))
