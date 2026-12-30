;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.main-structure-propagation-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.shapes-helpers :as cfsh]
   [app.common.files.validate :as cfv]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

;; A move, a group or a new board inside a component main changes its
;; structure. The copies of that main must follow in the same change set,
;; otherwise validation reports `:ref-not-in-near-main` on their sub-heads.

(defn- setup
  "Component :icon. Main :row holds two :icon copies and an empty board; main
  :row2 holds one. Main :p holds a copy of :row. Copies of :row, :row2 and :p
  on page 1, and a copy of :row on page 2."
  []
  (-> (thf/sample-file :file1 :page-label :page-1)
      (tho/add-simple-component :icon :icon-main :icon-child)

      (tho/add-frame :row-main :name "Row")
      (thc/instantiate-component :icon :icon-1 :parent-label :row-main)
      (thc/instantiate-component :icon :icon-2 :parent-label :row-main)
      (tho/add-frame :board-in :parent-label :row-main :name "Board")
      (thc/make-component :row :row-main)

      (tho/add-frame :row2-main :name "Row2")
      (thc/instantiate-component :icon :icon-3 :parent-label :row2-main)
      (thc/make-component :row2 :row2-main)

      (tho/add-frame :p-main :name "P")
      (thc/instantiate-component :row :row-in-p :parent-label :p-main)
      (thc/make-component :p :p-main)

      (thc/instantiate-component :row :row-copy)
      (thc/instantiate-component :row2 :row2-copy)
      (thc/instantiate-component :p :p-copy)

      (thf/add-sample-page :page-2)
      (thc/instantiate-component :row :row-copy-2)
      (thf/switch-to-page :page-1)))

(defn- relocate-changes
  [file ids parent-label]
  (let [page (thf/current-page file)]
    (cls/generate-relocate (-> (pcb/empty-changes nil (:id page))
                               (pcb/with-objects (:objects page)))
                           (thi/id parent-label)
                           0
                           (into #{} (map thi/id) ids))))

(defn- artboard-changes
  [file ids parent-label]
  (let [page    (thf/current-page file)
        objects (:objects page)
        [_ changes]
        (cfsh/prepare-create-artboard-from-selection
         (-> (pcb/empty-changes nil (:id page))
             (pcb/with-objects objects))
         (uuid/next)
         (thi/id parent-label)
         objects
         (d/ordered-set (thi/id (first ids)))
         nil
         "New board"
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

(defn- valid?
  [file]
  (nil? (cfv/validate-file file {(:id file) file})))

(defn- board-with-icon?
  "True when the tree under `root-label` has a board named `board-name`
  whose first child is a copy of the icon component."
  [file root-label board-name & {:keys [page-label]}]
  (let [page    (if page-label (thf/get-page file page-label) (thf/current-page file))
        objects (:objects page)
        root    (ths/get-shape file root-label :page-label page-label)]
    (->> (cfh/get-children-with-self objects (:id root))
         (some (fn [shape]
                 (and (= board-name (:name shape))
                      (= (thi/id :icon)
                         (->> (:shapes shape)
                              (first)
                              (get objects)
                              :component-id)))))
         (boolean))))

(defn- check-follows
  [file board-name]
  (t/is (board-with-icon? file :row-main board-name))
  (t/is (board-with-icon? file :row-copy board-name))
  (t/is (board-with-icon? file :row-in-p board-name))
  (t/is (board-with-icon? file :p-copy board-name))
  (t/is (board-with-icon? file :row-copy-2 board-name :page-label :page-2)))

(defn- check-roundtrip
  [file changes board-name]
  (let [file'  (thf/apply-changes file changes)
        file'' (thf/apply-undo-changes file' changes)]
    (t/is (valid? file'))
    (check-follows file' board-name)
    (t/is (= (get-in file [:data :pages-index])
             (get-in file'' [:data :pages-index])))))

(t/deftest relocate-in-main-without-propagation-leaves-copies-stale
  (let [file    (setup)
        changes (relocate-changes file [:icon-1] :board-in)
        file'   (thf/apply-changes file changes :validate? false)]
    (t/is (contains? (validation-codes file') :ref-not-in-near-main))))

(t/deftest artboard-in-main-without-propagation-leaves-copies-stale
  (let [file    (setup)
        changes (artboard-changes file [:icon-1] :row-main)
        file'   (thf/apply-changes file changes :validate? false)]
    (t/is (contains? (validation-codes file') :ref-not-in-near-main))))

(t/deftest relocate-in-main-syncs-copies-in-same-changes
  (let [file    (setup)
        changes (propagate file (relocate-changes file [:icon-1] :board-in))]
    (check-roundtrip file changes "Board")))

(t/deftest artboard-in-main-syncs-copies-in-same-changes
  (let [file    (setup)
        changes (propagate file (artboard-changes file [:icon-1] :row-main))]
    (check-roundtrip file changes "New board")))

(t/deftest relocate-between-mains-syncs-both
  (let [file    (setup)
        changes (propagate file (relocate-changes file [:icon-1] :row2-main))
        file'   (thf/apply-changes file changes)
        file''  (thf/apply-undo-changes file' changes)
        icons   (fn [file label]
                  (let [objects (:objects (thf/current-page file))]
                    (->> (cfh/get-children-with-self objects (:id (ths/get-shape file label)))
                         (filter #(= (thi/id :icon) (:component-id %)))
                         (count))))]
    (t/is (valid? file'))
    (t/is (= 1 (icons file' :row-main)))
    (t/is (= 1 (icons file' :row-copy)))
    (t/is (= 2 (icons file' :row2-main)))
    (t/is (= 2 (icons file' :row2-copy)))
    (t/is (= (get-in file [:data :pages-index])
             (get-in file'' [:data :pages-index])))))

(t/deftest edit-outside-a-main-generates-no-propagation
  (let [file    (setup)
        changes (relocate-changes file [:row-copy] :p-copy)
        result  (propagate file changes)]
    (t/is (= (:redo-changes changes) (:redo-changes result)))
    (t/is (= (:undo-changes changes) (:undo-changes result)))))
