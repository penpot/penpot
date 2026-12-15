;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.swap-in-main-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.files.validate :as cfv]
   [app.common.logic.libraries :as cll]
   [app.common.logic.swap :as clsw]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.component :as ctk]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

;; Swapping a nested copy inside a component main must also update the copies
;; of that main (and the copies of the mains that contain them), in the same
;; change set. Otherwise the swap alone leaves them with a stale reference.

(defn- first-child-id
  [file shape-label & {:keys [page-label]}]
  (-> (ths/get-shape file shape-label :page-label page-label)
      :shapes
      first))

(defn- setup
  "Components A and B; main X holds a copy of A (:nested-a); main Y holds a
  copy of X (:nested-x). Copies of X on page 1 and page 2, and a copy of Y."
  []
  (-> (thf/sample-file :file1 :page-label :page-1)
      (tho/add-simple-component :comp-a :frame-a :child-a
                                :root-params {:name "a"})
      (tho/add-simple-component :comp-b :frame-b :child-b
                                :root-params {:name "b"})

      (tho/add-frame :frame-x :name "x")
      (thc/instantiate-component :comp-a :nested-a :parent-label :frame-x)
      (thc/make-component :comp-x :frame-x)

      (tho/add-frame :frame-y :name "y")
      (thc/instantiate-component :comp-x :nested-x :parent-label :frame-y)
      (thc/make-component :comp-y :frame-y)

      (thc/instantiate-component :comp-x :copy-x :children-labels [:copy-x-nested-a])
      (thc/instantiate-component :comp-y :copy-y :children-labels [:copy-y-nested-x])

      (thf/add-sample-page :page-2)
      (thc/instantiate-component :comp-x :copy-x-2 :children-labels [:copy-x-2-nested-a])
      (thf/switch-to-page :page-1)))

(defn- nested-component
  "Component id and file of the shape, to compare against the swapped one."
  [file shape-label & {:keys [page-label]}]
  (-> (ths/get-shape file shape-label :page-label page-label)
      (select-keys [:component-id :component-file])))

(defn- swap-changes
  "The swap of `shape-label` by `component-label`, as the workspace builds it,
  before any propagation to copies."
  [file shape-label component-label]
  (let [page      (thf/current-page file)
        shape     (ths/get-shape file shape-label)
        libraries {(:id file) file}

        [_new-shape _all-parents changes]
        (clsw/generate-component-swap (pcb/empty-changes nil (:id page))
                                      (:objects page)
                                      shape
                                      (:data file)
                                      page
                                      libraries
                                      (thi/id component-label)
                                      0
                                      nil
                                      (select-keys shape ctk/swap-keep-attrs)
                                      false)]
    changes))

(defn- propagate
  [file changes]
  (cll/generate-main-propagation changes (:id file) {(:id file) file}))

(defn- validation-codes
  [file]
  (->> (cfv/validate-file file {(:id file) file})
       (map :code)
       (set)))

(t/deftest swap-in-main-without-propagation-leaves-copies-stale
  (let [file     (setup)
        changes  (swap-changes file :nested-a :comp-b)
        file'    (thf/apply-changes file changes :validate? false)]
    (t/is (contains? (validation-codes file') :component-id-mismatch))))

(t/deftest swap-in-main-updates-copies-in-same-changes
  (let [file     (setup)
        changes  (propagate file (swap-changes file :nested-a :comp-b))
        file'    (thf/apply-changes file changes)
        expected {:component-id   (thi/id :comp-b)
                  :component-file (:id file)}]
    (t/is (nil? (cfv/validate-file file' {(:id file') file'})))
    (t/is (= expected (nested-component file' :nested-a)))
    (t/is (= expected (nested-component file' :copy-x-nested-a)))
    (t/is (= expected (nested-component file' :copy-x-2-nested-a :page-label :page-2)))))

(t/deftest swap-in-main-updates-copies-of-containing-mains
  (let [file      (setup)
        changes   (propagate file (swap-changes file :nested-a :comp-b))
        file'     (thf/apply-changes file changes)
        expected  {:component-id   (thi/id :comp-b)
                   :component-file (:id file)}
        nested-id (fn [file label]
                    (-> (ths/get-shape-by-id file (first-child-id file label))
                        (select-keys [:component-id :component-file])))]
    (t/is (nil? (cfv/validate-file file' {(:id file') file'})))
    (t/is (= expected (nested-id file' :nested-x)))
    (t/is (= expected (nested-id file' :copy-y-nested-x)))))

(t/deftest swap-in-main-undo-restores-all-copies
  (let [file     (setup)
        changes  (propagate file (swap-changes file :nested-a :comp-b))
        file'    (thf/apply-changes file changes)
        file''   (thf/apply-undo-changes file' changes)
        expected {:component-id   (thi/id :comp-a)
                  :component-file (:id file)}]
    (t/is (nil? (cfv/validate-file file'' {(:id file'') file''})))
    (t/is (= expected (nested-component file'' :nested-a)))
    (t/is (= expected (nested-component file'' :copy-x-nested-a)))
    (t/is (= expected (nested-component file'' :copy-x-2-nested-a :page-label :page-2)))))

(t/deftest swap-in-main-keeps-swapped-copy-override
  (let [file     (setup)
        ;; The copy of X swaps its nested shape to C, so it carries a swap slot
        file     (-> file
                     (tho/add-simple-component :comp-c :frame-c :child-c
                                               :root-params {:name "c"})
                     (tho/swap-component-in-shape :copy-x-nested-a :comp-c
                                                  :new-shape-label :copy-x-nested-c))
        changes  (propagate file (swap-changes file :nested-a :comp-b))
        file'    (thf/apply-changes file changes)]
    (t/is (nil? (cfv/validate-file file' {(:id file') file'})))
    (t/is (= {:component-id   (thi/id :comp-c)
              :component-file (:id file)}
             (nested-component file' :copy-x-nested-c)))
    ;; The copy on the other page follows the main
    (t/is (= (thi/id :comp-b)
             (:component-id (nested-component file' :copy-x-2-nested-a :page-label :page-2))))))

(t/deftest swap-in-copy-generates-no-propagation
  (let [file    (setup)
        changes (swap-changes file :copy-x-nested-a :comp-b)
        result  (propagate file changes)]
    (t/is (= (:redo-changes changes) (:redo-changes result)))
    (t/is (= (:undo-changes changes) (:undo-changes result)))))

(t/deftest swap-in-main-to-library-component
  (let [library   (-> (thf/sample-file :library-file)
                      (tho/add-simple-component :lib-comp-b :lib-frame-b :lib-child-b
                                                :root-params {:name "b"}))
        file      (setup)
        libraries {(:id file) file
                   (:id library) library}
        page      (thf/current-page file)
        shape     (ths/get-shape file :nested-a)

        [_new-shape _all-parents changes]
        (clsw/generate-component-swap (pcb/empty-changes nil (:id page))
                                      (:objects page)
                                      shape
                                      (:data library)
                                      page
                                      libraries
                                      (thi/id :lib-comp-b)
                                      0
                                      nil
                                      (select-keys shape ctk/swap-keep-attrs)
                                      false)
        changes   (cll/generate-main-propagation changes (:id file) libraries)
        file'     (thf/apply-changes file changes :validate? false)
        file''    (thf/apply-undo-changes file' changes)
        libs'     {(:id file') file' (:id library) library}
        libs''    {(:id file'') file'' (:id library) library}
        swapped   {:component-id   (thi/id :lib-comp-b)
                   :component-file (:id library)}
        original  {:component-id   (thi/id :comp-a)
                   :component-file (:id file)}]
    (t/is (nil? (cfv/validate-file file' libs')))
    (t/is (= swapped (nested-component file' :nested-a)))
    (t/is (= swapped (nested-component file' :copy-x-nested-a)))
    (t/is (= swapped (nested-component file' :copy-x-2-nested-a :page-label :page-2)))
    (t/is (nil? (cfv/validate-file file'' libs'')))
    (t/is (= original (nested-component file'' :nested-a)))
    (t/is (= original (nested-component file'' :copy-x-nested-a)))
    (t/is (= original (nested-component file'' :copy-x-2-nested-a :page-label :page-2)))))
