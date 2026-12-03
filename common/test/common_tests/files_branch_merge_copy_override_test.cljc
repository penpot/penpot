;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns common-tests.files-branch-merge-copy-override-test
  "A copy's override survives a merge and an update: one side syncs the
  copy from its component, the other sets it by hand, to the same value
  or to a different one."
  (:require
   [app.common.files.branch-merge :as bm]
   [app.common.files.changes :as cfc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- component-with-copy
  []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component-with-copy :c1 :main-root :main-child :copy1)))

(defn- sync-component
  "The file after its component's main changes fill and its copies sync."
  [file color]
  (tho/update-color file :main-child color
                    :propagate-fn #(tho/propagate-component-changes % :c1)))

(defn- integrate
  "The target file after integrating `source` and `branch`, cut from
  `base`, in `dir`, then syncing the copies of the component, as the
  merge and the update do: a merge writes `source`, an update `branch`."
  [base source branch dir]
  (let [update?  (= :source->branch dir)
        [target incoming] (if update? [branch source] [source branch])
        r        (bm/compute-merge (:data base) (:data source) (:data branch) dir)
        changes  (:changes (bm/compute-changes (:data base) (:data target) (:data incoming) {} r))
        data     (cfc/process-changes (:data target) changes)
        data     (:data (bm/sync-copies (:id target) data #{(thi/id :c1)}))]
    {:summary r :file (assoc target :data data)}))

(defn- copy-child
  [file]
  (tho/bottom-shape file :copy1))

(defn- after-component-edit
  "The copy's fill after a later edit of the component and a sync."
  [file]
  (tho/bottom-fill-color (sync-component file "#00ff00") :copy1))

(t/deftest an-equal-value-keeps-the-copy-override-on-merge
  ;; the source syncs the copy red from its component; the branch sets
  ;; the copy red by hand
  (let [file   (component-with-copy)
        source (sync-component file "#ff0000")
        branch (tho/update-bottom-color file :copy1 "#ff0000")
        {:keys [summary] merged :file} (integrate file source branch :branch->source)]
    (t/is (nil? (:touched (copy-child source))))
    (t/is (= #{:fill-group} (:touched (copy-child branch))))
    (t/is (empty? (:conflicts summary)))
    (t/is (= "#ff0000" (tho/bottom-fill-color merged :copy1)))
    (t/is (= #{:fill-group} (:touched (copy-child merged))))
    (t/testing "a later component edit leaves the override alone"
      (t/is (= "#ff0000" (after-component-edit merged))))))

(t/deftest an-equal-value-keeps-the-copy-override-on-update
  ;; the update direction: the source sets the copy red by hand; the
  ;; branch syncs it red from its component
  (let [file   (component-with-copy)
        source (tho/update-bottom-color file :copy1 "#ff0000")
        branch (sync-component file "#ff0000")
        {:keys [summary] updated :file} (integrate file source branch :source->branch)]
    (t/is (empty? (:conflicts summary)))
    (t/is (= "#ff0000" (tho/bottom-fill-color updated :copy1)))
    (t/is (= #{:fill-group} (:touched (copy-child updated))))
    (t/testing "a later component edit leaves the override alone"
      (t/is (= "#ff0000" (after-component-edit updated))))))

(t/deftest a-differing-value-keeps-the-copy-override
  ;; the copy rule as it stood: one side syncs the copy red, the other
  ;; sets it blue by hand, and the override wins
  (let [file    (component-with-copy)
        synced  (sync-component file "#ff0000")
        overrid (tho/update-bottom-color file :copy1 "#0000ff")]
    (t/testing "merging: the branch overrode"
      (let [{:keys [summary] merged :file} (integrate file synced overrid :branch->source)]
        (t/is (empty? (:conflicts summary)))
        (t/is (= "#0000ff" (tho/bottom-fill-color merged :copy1)))
        (t/is (= #{:fill-group} (:touched (copy-child merged))))
        (t/is (= "#0000ff" (after-component-edit merged)))))
    (t/testing "updating: the source overrode"
      (let [{:keys [summary] updated :file} (integrate file overrid synced :source->branch)]
        (t/is (empty? (:conflicts summary)))
        (t/is (= "#0000ff" (tho/bottom-fill-color updated :copy1)))
        (t/is (= #{:fill-group} (:touched (copy-child updated))))
        (t/is (= "#0000ff" (after-component-edit updated)))))))
