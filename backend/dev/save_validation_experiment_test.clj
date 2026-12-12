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
   [save-validation-a :as a]
   [save-validation-experiment :as exp]))

(t/deftest order-is-balanced
  (let [rows (exp/schedule 1201 :measure 12 :aa)]
    (t/is (= 144 (count rows)))
    (t/is (= #{6} (set (vals (frequencies (map (juxt :variant :position :scenario) rows))))))
    (t/is (= [:aa :original] (mapv :variant (take 2 rows))))
    (t/is (= rows (exp/schedule 1201 :measure 12 :aa)))
    (t/is (not= rows (exp/schedule 1202 :measure 12 :aa)))))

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

(t/deftest experiment-rejects-unimplemented-arms
  (t/is (thrown? Exception (exp/parse-options ["fixture" "b" "original" "measure" "1201" "out"]))))

(t/deftest candidate-order-is-balanced
  (let [rows (exp/schedule 1201 :measure 12 :a)]
    (t/is (= {:original 72 :a 72} (frequencies (map :variant rows))))
    (t/is (= [:a :original] (mapv :variant (take 2 rows))))))

(defn- inspect-tree
  [variant width orphan]
  (let [ids     (repeatedly width uuid/next)
        root    {:id uuid/zero :parent-id uuid/zero :type :frame :shapes (vec ids)}
        leaf    (fn [id] [id {:id id :parent-id uuid/zero :type :rect}])
        objects (into {uuid/zero root} (map leaf) (cond-> ids orphan (conj orphan)))
        page    {:objects objects}
        work    (volatile! {})]
    (exp/probe (a/hooks variant work)
               (fn []
                 (with-bindings {#'val/*children-sets* (#'val/build-children-sets objects)}
                   (#'val/check-parent-children root nil page)
                   (run! #(#'val/check-parent-children (objects %) nil page) ids)
                   (let [orphans (#'val/get-orphan-shapes page)]
                     (assoc @work :orphans orphans)))))))

(t/deftest small-parents-skip-the-set
  (t/is (zero? (:sets (inspect-tree :a2-8 8 nil))))
  (t/is (= 1 (:sets (inspect-tree :a2-8 9 nil)))))

(t/deftest full-reciprocal-tree-skips-orphan-scan
  (t/is (= 1 (:skipped-scans (inspect-tree :a3 12 nil)))))

(t/deftest unreachable-child-requires-orphan-scan
  (let [id  (uuid/next)
        row (inspect-tree :a3 12 id)]
    (t/is (= [id] (:orphans row)))
    (t/is (nil? (:skipped-scans row)))))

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
