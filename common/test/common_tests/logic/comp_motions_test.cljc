;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.comp-motions-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.logic.libraries :as cll]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.test-helpers.variants :as thv]
   [app.common.types.container :as ctn]
   [app.common.types.shape.motion :as ctsm]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- add-motion
  [file label & targets]
  (let [motion (reduce ctsm/add-target
                       (ctsm/default-motion :hover (thi/id (first targets)))
                       (map thi/id (rest targets)))]
    (ths/update-shape file label :motions [motion])))

(defn- setup-file
  "A card that moves itself and its image, with a copy."
  []
  (-> (thf/sample-file :file1 :page-label :page-1)
      (tho/add-frame :main-card)
      (ths/add-sample-shape :main-image :parent-label :main-card)
      (add-motion :main-card :main-card :main-image)
      (thc/make-component :card :main-card)
      (thc/instantiate-component :card :copy-card :children-labels [:copy-image])))

(defn- setup-nested-file
  "The card inside of a list that moves it, with a copy of the list."
  []
  (-> (setup-file)
      (tho/add-frame :main-list)
      (thc/instantiate-component :card :list-card
                                 :parent-label :main-list
                                 :children-labels [:list-image])
      (add-motion :main-list :list-card :list-image)
      (thc/make-component :list :main-list)
      (thc/instantiate-component :list :copy-list
                                 :children-labels [:copy-list-card :copy-list-image])))

(defn- set-duration
  [file label duration]
  (tho/change-shape file label #(assoc-in % [:motions 0 :duration] duration)))

(defn- get-duration
  [file label]
  (get-in (ths/get-shape file label) [:motions 0 :duration]))

(defn- target-ids
  [file label]
  (mapv :shape (mapcat :targets (:motions (ths/get-shape file label)))))

(defn- sync-changes
  [file label]
  (cll/generate-sync-file-changes (pcb/empty-changes)
                                  nil
                                  :components
                                  (:id file)
                                  (thi/id label)
                                  (:id file)
                                  {(:id file) file}
                                  (:id file)))

(defn- update-main
  "Send the changes of the copy to its main."
  [file label]
  (let [container (ctn/make-container (thf/current-page file) :page)]
    (thf/apply-changes file
                       (-> (pcb/empty-changes)
                           (pcb/with-container container)
                           (cll/generate-sync-shape-inverse (:data file)
                                                            {(:id file) file}
                                                            container
                                                            (thi/id label))))))

(t/deftest the-copy-follows-the-main
  (let [file  (set-duration (setup-file) :main-card 900)
        file' (tho/propagate-component-changes file :card)]
    (t/is (= 900 (get-duration file' :copy-card)))
    (t/is (= [(thi/id :copy-card) (thi/id :copy-image)] (target-ids file' :copy-card)))
    (t/is (empty? (:touched (ths/get-shape file' :copy-card))))))

(t/deftest the-copy-loses-the-motions-that-the-main-loses
  (let [file  (tho/change-shape (setup-file) :main-card #(dissoc % :motions))
        file' (tho/propagate-component-changes file :card)]
    (t/is (nil? (:motions (ths/get-shape file' :copy-card))))))

(t/deftest the-motions-changed-in-the-copy-stay
  (let [file  (-> (setup-file)
                  (set-duration :copy-card 100)
                  (set-duration :main-card 900))
        file' (tho/propagate-component-changes file :card)]
    (t/is (= #{:motions-group} (:touched (ths/get-shape file' :copy-card))))
    (t/is (= 100 (get-duration file' :copy-card)))))

(t/deftest reset-brings-back-the-motions-of-the-main
  (let [file  (set-duration (setup-file) :copy-card 100)
        file' (tho/reset-overrides file (ths/get-shape file :copy-card))]
    (t/is (= 200 (get-duration file' :copy-card)))
    (t/is (= [(thi/id :copy-card) (thi/id :copy-image)] (target-ids file' :copy-card)))))

(t/deftest the-main-gets-the-motions-of-the-copy
  (let [file' (-> (setup-file)
                  (set-duration :copy-card 100)
                  (update-main :copy-card))]
    (t/is (= 100 (get-duration file' :main-card)))
    (t/is (= [(thi/id :main-card) (thi/id :main-image)] (target-ids file' :main-card)))
    (t/is (empty? (:touched (ths/get-shape file' :copy-card))))))

(t/deftest the-nested-copy-moves-its-own-layers
  (let [file' (-> (setup-nested-file)
                  (set-duration :main-card 900)
                  (set-duration :main-list 700)
                  (tho/propagate-component-changes :card)
                  (tho/propagate-component-changes :list))]
    (t/is (= 900 (get-duration file' :list-card)))
    (t/is (= [(thi/id :list-card) (thi/id :list-image)] (target-ids file' :list-card)))
    (t/is (= 900 (get-duration file' :copy-list-card)))
    (t/is (= [(thi/id :copy-list-card) (thi/id :copy-list-image)] (target-ids file' :copy-list-card)))
    (t/is (= 700 (get-duration file' :copy-list)))
    (t/is (= [(thi/id :copy-list-card) (thi/id :copy-list-image)] (target-ids file' :copy-list)))))

(t/deftest a-swapped-target-is-the-new-component
  (let [file  (-> (setup-nested-file)
                  (tho/add-simple-component :other :main-other :main-other-child))
        file' (tho/swap-component-in-shape file :copy-list-card :other
                                           :new-shape-label :swapped-card)]
    (t/is (= [(thi/id :swapped-card)] (target-ids file' :copy-list)))
    (t/is (empty? (:touched (ths/get-shape file' :copy-list))))

    (t/testing "and it stays after the main changes"
      (let [file' (-> file'
                      (set-duration :main-list 700)
                      (tho/propagate-component-changes :list))]
        (t/is (= 700 (get-duration file' :copy-list)))
        (t/is (= [(thi/id :swapped-card)] (target-ids file' :copy-list)))))))

(t/deftest without-changes-there-is-nothing-to-sync
  (let [file (setup-nested-file)]
    (t/is (empty? (:redo-changes (sync-changes file :card))))
    (t/is (empty? (:redo-changes (sync-changes file :list))))))

(t/deftest a-layer-added-to-the-main-can-be-a-target
  (let [file' (-> (setup-file)
                  (ths/add-sample-shape :main-title :parent-label :main-card)
                  (add-motion :main-card :main-title :main-card)
                  (tho/propagate-component-changes :card))
        copy  (ths/get-shape file' :copy-card)
        title (some #(when (= (thi/id :main-title) (:shape-ref (ths/get-shape-by-id file' %))) %)
                    (:shapes copy))]
    (t/is (some? title))
    (t/is (= [title (thi/id :copy-card)] (target-ids file' :copy-card)))))

(t/deftest a-layer-added-to-the-copy-can-be-a-target-of-the-main
  (let [file' (-> (setup-file)
                  (ths/add-sample-shape :copy-title :parent-label :copy-card)
                  (add-motion :copy-card :copy-title :copy-card)
                  (update-main :copy-card))
        title (:shape-ref (ths/get-shape file' :copy-title))]
    (t/is (contains? (set (:shapes (ths/get-shape file' :main-card))) title))
    (t/is (= [title (thi/id :main-card)] (target-ids file' :main-card)))))

(defn- setup-variants
  "Two variants with the same child, and one more layer in the first one."
  []
  (-> (thf/sample-file :file1)
      (thv/add-variant-with-child :v01 :c01 :m01 :c02 :m02 :r01 :r02)
      (ths/add-sample-shape :extra :parent-label :m01 :name "Extra")
      (thc/instantiate-component :c01 :copy :children-labels [:copy-child :copy-extra])))

(defn- switch-variant
  [file]
  (tho/swap-component-in-shape file :copy :c02 {:keep-touched? true}))

(t/deftest the-changed-motions-move-the-layers-of-the-new-variant
  (let [file   (setup-variants)
        [a b]  (:shapes (ths/get-shape file :copy))
        child  (if (= (:shape-ref (ths/get-shape-by-id file a)) (thi/id :r01)) a b)
        extra  (if (= child a) b a)
        motion (reduce ctsm/add-target (ctsm/default-motion :hover child) [extra (thi/id :copy)])
        file'  (-> (tho/change-shape file :copy #(assoc % :motions [motion]))
                   (switch-variant))
        copy'  (ths/get-shape file' :copy)]
    (t/is (= [(first (:shapes copy')) (thi/id :copy)] (target-ids file' :copy)))
    (t/is (contains? (:touched copy') :motions-group))))

(t/deftest the-changed-motions-are-lost-if-the-variants-have-others
  (let [file' (-> (setup-variants)
                  (add-motion :m02 :m02 :r02)
                  (tho/change-shape :copy #(assoc % :motions [(ctsm/default-motion :press (thi/id :copy))]))
                  (switch-variant))
        copy' (ths/get-shape file' :copy)]
    (t/is (= [:hover] (mapv :trigger (:motions copy'))))
    (t/is (= [(thi/id :copy) (first (:shapes copy'))] (target-ids file' :copy)))))
