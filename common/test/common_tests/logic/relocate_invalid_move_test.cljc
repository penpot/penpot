;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.relocate-invalid-move-test
  (:require
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.validate :as cfv]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.test-helpers.variants :as thv]
   [app.common.types.file :as ctf]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- relocate
  [file parent-id ids]
  (let [page (thf/current-page file)]
    (-> (pcb/empty-changes nil)
        (pcb/with-page-id (:id page))
        (pcb/with-objects (:objects page))
        (pcb/with-library-data (:data file))
        (cls/generate-relocate parent-id 0 ids))))

(defn- move-into-frame
  [file frame-id ids]
  (let [page    (thf/current-page file)
        objects (:objects page)]
    (-> (pcb/empty-changes nil (:id page))
        (pcb/with-objects objects)
        (pcb/with-library-data (:data file))
        (cls/generate-move-shapes-into-frame frame-id ids objects true))))

(defn- apply-redo
  [file changes]
  (ctf/update-file-data file #(cfc/process-changes % (:redo-changes changes) true)))

(defn- delete-board
  [file board-id]
  (ctf/update-file-data
   file
   #(cfc/process-changes % [{:type :del-obj
                             :page-id (thf/current-page-id file)
                             :id board-id}] true)))

(defn- error-codes
  [file]
  (into #{} (map :code) (cfv/validate-file file {})))

(defn- raised-data
  [f]
  (try
    (f)
    nil
    (catch #?(:clj Exception :cljs :default) cause
      (ex-data cause))))

(defn- variant-file
  []
  (-> (thf/sample-file :file1)
      (thv/add-variant :v01 :c01 :m01 :c02 :m02)
      (tho/add-frame :board1)))

(t/deftest relocate-variant-main-without-peer-delete-validates
  (let [file    (variant-file)
        changes (relocate file (thi/id :board1) #{(thi/id :m01)})
        file'   (apply-redo file changes)]
    (t/is (seq (:redo-changes changes)))
    (t/is (empty? (error-codes file')))))

(t/deftest relocate-after-peer-delete-is-refused-when-rejecting
  (let [file    (variant-file)
        changes (relocate file (thi/id :board1) #{(thi/id :m01)})
        peer    (delete-board file (thi/id :board1))
        data    (raised-data
                 #(binding [cfc/*reject-invalid-moves* true]
                    (apply-redo peer changes)))]
    (t/is (= :validation (:type data)))
    (t/is (= :invalid-move (:code data)))
    (t/is (= :parent-not-found (-> data :details first :reason)))))

(t/deftest relocate-after-peer-delete-corrupts-variant-when-not-rejecting
  (let [file    (variant-file)
        changes (relocate file (thi/id :board1) #{(thi/id :m01)})
        peer    (delete-board file (thi/id :board1))
        file'   (apply-redo peer changes)]
    (t/is (contains? (error-codes file') :main-instance-not-a-variant))))

(t/deftest relocate-into-missing-parent-builds-no-changes
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-rect :rect1))
        changes (relocate file (uuid/next) #{(thi/id :rect1)})]
    (t/is (empty? (:redo-changes changes)))
    (t/is (empty? (:undo-changes changes)))))

(t/deftest relocate-variant-main-into-copy-builds-no-changes
  (let [file    (-> (thf/sample-file :file1)
                    (thv/add-variant :v01 :c01 :m01 :c02 :m02)
                    (tho/add-simple-component-with-copy :c03 :main3 :main-child3 :copy3))
        changes (relocate file (thi/id :copy3) #{(thi/id :m01)})]
    (t/is (empty? (:redo-changes changes)))))

(t/deftest relocate-keeps-only-the-valid-moves
  (let [file       (-> (thf/sample-file :file1)
                       (tho/add-frame :board1)
                       (tho/add-rect :rect1)
                       (tho/add-simple-component-with-copy :c03 :main3 :main-child3 :copy3))
        copy-child (first (:shapes (ths/get-shape file :copy3)))
        changes    (relocate file (thi/id :board1) #{(thi/id :rect1) copy-child})
        file'      (apply-redo file changes)]
    (t/is (seq (:redo-changes changes)))
    (t/is (= (thi/id :board1) (:parent-id (ths/get-shape file' :rect1))))
    (t/is (= (thi/id :copy3) (:parent-id (get-in (thf/current-page file') [:objects copy-child]))))
    (t/is (empty? (error-codes file')))))

(t/deftest relocate-valid-move-builds-changes
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-frame :board1)
                    (tho/add-rect :rect1))
        changes (relocate file (thi/id :board1) #{(thi/id :rect1)})
        file'   (apply-redo file changes)]
    (t/is (seq (:redo-changes changes)))
    (t/is (= (thi/id :board1) (:parent-id (ths/get-shape file' :rect1))))))

(t/deftest move-into-frame-inside-copy-builds-no-changes
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-rect :rect1)
                    (tho/add-simple-component-with-copy :c03 :main3 :main-child3 :copy3))
        changes (move-into-frame file (thi/id :copy3) [(thi/id :rect1)])]
    (t/is (empty? (:redo-changes changes)))))

(t/deftest move-into-frame-keeps-only-the-valid-moves
  (let [file       (-> (thf/sample-file :file1)
                       (tho/add-frame :board1)
                       (tho/add-rect :rect1)
                       (tho/add-simple-component-with-copy :c03 :main3 :main-child3 :copy3))
        copy-child (first (:shapes (ths/get-shape file :copy3)))
        changes    (move-into-frame file (thi/id :board1) [(thi/id :rect1) copy-child])
        file'      (apply-redo file changes)]
    (t/is (seq (:redo-changes changes)))
    (t/is (= (thi/id :board1) (:parent-id (ths/get-shape file' :rect1))))
    (t/is (= (thi/id :copy3) (:parent-id (get-in (thf/current-page file') [:objects copy-child]))))
    (t/is (empty? (error-codes file')))))

(t/deftest move-into-frame-valid-move-builds-changes
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-frame :board1)
                    (tho/add-rect :rect1))
        changes (move-into-frame file (thi/id :board1) [(thi/id :rect1)])
        file'   (apply-redo file changes)]
    (t/is (seq (:redo-changes changes)))
    (t/is (= (thi/id :board1) (:parent-id (ths/get-shape file' :rect1))))))
