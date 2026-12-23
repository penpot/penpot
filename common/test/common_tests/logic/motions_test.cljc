;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.motions-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.files.shape-compact :as cfsc]
   [app.common.geom.point :as gpt]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.shape :as cts]
   [app.common.types.shape.motion :as ctsm]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- add-motion
  "The layer moves the others when the pointer is over it."
  [file label & targets]
  (let [motion (reduce ctsm/add-target
                       (ctsm/default-motion :hover (thi/id (first targets)))
                       (map thi/id (rest targets)))]
    (ths/update-shape file label :motions [motion])))

(defn- setup-file
  "A card that moves its image, inside of a group, and a layer out of it."
  []
  (-> (thf/sample-file :file1 :page-label :page-1)
      (tho/add-frame :card)
      (tho/add-group :group :parent-label :card)
      (ths/add-sample-shape :image :parent-label :group)
      (ths/add-sample-shape :outside)
      (add-motion :card :card :image :outside)))

(defn- target-ids
  [shape]
  (mapv :shape (mapcat :targets (:motions shape))))

(defn- get-copy
  "The card that was not there before."
  [file]
  (->> (vals (:objects (thf/current-page file)))
       (filter #(and (seq (:motions %)) (not= (thi/id :card) (:id %))))
       (first)))

(defn- get-image-in
  "The deepest first layer of the shape."
  [file shape]
  (loop [shape shape]
    (if-let [id (first (:shapes shape))]
      (recur (ths/get-shape-by-id file id))
      shape)))

(defn- delete-changes
  [file & labels]
  (let [page (thf/current-page file)]
    (second (cls/generate-delete-shapes (-> (pcb/empty-changes nil (:id page))
                                            (pcb/with-library-data (:data file)))
                                        file
                                        page
                                        (:objects page)
                                        (set (map thi/id labels))
                                        {}))))

(t/deftest the-motions-are-part-of-the-layer
  (let [shape (ths/get-shape (setup-file) :card)]
    (t/is (cts/valid-shape? shape))
    (t/is (not (cts/valid-shape? (assoc shape :motions [{:trigger :hover}]))))))

(t/deftest an-empty-list-is-not-stored
  (let [shape (ths/get-shape (setup-file) :card)]
    (t/is (contains? (cfsc/compact-shape shape) :motions))
    (t/is (not (contains? (cfsc/compact-shape (assoc shape :motions [])) :motions)))))

(t/deftest the-copy-moves-its-own-layers
  (let [file' (tho/duplicate-shape (setup-file) :card)
        copy  (get-copy file')]
    (t/is (= [(:id copy)
              (:id (get-image-in file' copy))
              (thi/id :outside)]
             (target-ids copy)))
    (t/is (= [(thi/id :card) (thi/id :image) (thi/id :outside)]
             (target-ids (ths/get-shape file' :card))))))

(t/deftest the-copy-in-other-page-forgets-the-layers-out-of-it
  (let [file    (-> (setup-file)
                    (thf/add-sample-page :page-2))
        objects (:objects (thf/get-page file :page-1))
        page-2  (thf/current-page file)
        changes (cll/generate-duplicate-changes (pcb/empty-changes nil)
                                                (merge objects (:objects page-2))
                                                page-2
                                                #{(thi/id :card)}
                                                (gpt/point 0 0)
                                                {(:id file) file}
                                                (:data file)
                                                (:id file))
        file'   (thf/apply-changes file changes)
        copy    (get-copy file')]
    (t/is (= [(:id copy) (:id (get-image-in file' copy))]
             (target-ids copy)))))

(t/deftest deleting-a-target-removes-it
  (let [file    (setup-file)
        changes (delete-changes file :outside)
        file'   (thf/apply-changes file changes)]
    (t/is (= [(thi/id :card) (thi/id :image)]
             (target-ids (ths/get-shape file' :card))))

    (t/testing "and undo brings it back"
      (t/is (= [(thi/id :card) (thi/id :image) (thi/id :outside)]
               (target-ids (ths/get-shape (thf/apply-undo-changes file' changes) :card)))))))

(t/deftest deleting-the-parent-of-a-target-removes-it
  (let [file    (setup-file)
        file'   (thf/apply-changes file (delete-changes file :group))]
    (t/is (= [(thi/id :card) (thi/id :outside)]
             (target-ids (ths/get-shape file' :card))))))

(t/deftest deleting-the-only-target-removes-the-motion
  (let [file    (add-motion (setup-file) :card :outside)
        changes (delete-changes file :outside)
        file'   (thf/apply-changes file changes)]
    (t/is (empty? (:motions (ths/get-shape file' :card))))
    (t/is (= [(thi/id :outside)]
             (target-ids (ths/get-shape (thf/apply-undo-changes file' changes) :card))))))

(t/deftest the-new-component-copy-moves-its-own-layers
  (let [file (-> (setup-file)
                 (add-motion :card :card :image)
                 (thc/make-component :component1 :card)
                 (thc/instantiate-component :component1 :copy))
        copy (ths/get-shape file :copy)]
    (t/is (= [(:id copy) (:id (get-image-in file copy))]
             (target-ids copy)))))
