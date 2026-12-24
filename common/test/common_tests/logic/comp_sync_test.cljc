;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.comp-sync-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.validate :as cfv]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.math :as mth]
   [app.common.path-names :as cpn]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.modifiers :as ctm]
   [app.common.types.path :as path]
   [app.common.types.shape-tree :as ctst]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(t/deftest test-sync-when-changing-attribute
  (let [;; ==== Setup
        file   (-> (thf/sample-file :file1)
                   (tho/add-simple-component-with-copy :component1
                                                       :main-root
                                                       :main-child
                                                       :copy-root
                                                       :main-child-params {:fills (ths/sample-fills-color
                                                                                   :fill-color "#abcdef")}
                                                       :copy-root-params {:children-labels [:copy-child]}))
        page       (thf/current-page file)
        main-child (ths/get-shape file :main-child)

        ;; ==== Action
        changes1     (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                 #{(:id main-child)}
                                                 (fn [shape]
                                                   (assoc shape :fills (ths/sample-fills-color :fill-color "#fabada")))
                                                 (:objects page)
                                                 {})

        updated-file (thf/apply-changes file changes1)

        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component1)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))

        file'     (thf/apply-changes updated-file changes2)

        ;; ==== Get
        copy-root'  (ths/get-shape file' :copy-root)
        copy-child' (ths/get-shape file' :copy-child)
        fills'      (:fills copy-child')
        fill'       (first fills')]

    ;; ==== Check
    (t/is (some? copy-root'))
    (t/is (some? copy-child'))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#fabada"))
    (t/is (= (:fill-opacity fill') 1))
    (t/is (= (:touched copy-root') nil))
    (t/is (= (:touched copy-child') nil))))

(t/deftest test-sync-when-changing-attribute-from-library
  (let [;; ==== Setup
        library   (-> (thf/sample-file :file1)
                      (tho/add-simple-component :component1
                                                :main-root
                                                :main-child
                                                :copy-root
                                                :main-child-params {:fills (ths/sample-fills-color
                                                                            :fill-color "#abcdef")}))

        file       (-> (thf/sample-file :file)
                       (thc/instantiate-component :component1 :copy-root
                                                  :library library
                                                  :children-labels [:copy-child]))

        page       (thf/current-page library)
        main-child (ths/get-shape library :main-child)

        ;; ==== Action
        changes1     (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                 #{(:id main-child)}
                                                 (fn [shape]
                                                   (assoc shape :fills (ths/sample-fills-color :fill-color "#fabada")))
                                                 (:objects page)
                                                 {})

        updated-library (thf/apply-changes library changes1)

        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id file)
                                                     (thi/id :component1)
                                                     (:id updated-library)
                                                     {(:id updated-library) updated-library
                                                      (:id file) file}
                                                     (:id file))

        file'     (thf/apply-changes file changes2)

        ;; ==== Get
        copy-root'  (ths/get-shape file' :copy-root)
        copy-child' (ths/get-shape file' :copy-child)
        fills'      (:fills copy-child')
        fill'       (first fills')]

    ;; ==== Check
    (t/is (some? copy-root'))
    (t/is (some? copy-child'))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#fabada"))
    (t/is (= (:fill-opacity fill') 1))
    (t/is (= (:touched copy-root') nil))
    (t/is (= (:touched copy-child') nil))))

(t/deftest test-sync-when-changing-attribute-preserve-touched
  (let [;; ==== Setup
        file   (-> (thf/sample-file :file1)
                   (tho/add-simple-component-with-copy :component1
                                                       :main-root
                                                       :main-child
                                                       :copy-root
                                                       :main-child-params {:fills (ths/sample-fills-color
                                                                                   :fill-color "#abcdef")}
                                                       :copy-root-params {:children-labels [:copy-child]}))
        page       (thf/current-page file)
        main-child (ths/get-shape file :main-child)
        copy-child (ths/get-shape file :copy-child)

        ;; ==== Action
        changes1     (-> (pcb/empty-changes nil (:id page))
                         (cls/generate-update-shapes
                          #{(:id copy-child)}
                          (fn [shape]
                            (assoc shape :fills (ths/sample-fills-color :fill-color "#aaaaaa")))
                          (:objects page)
                          {})
                         (cls/generate-update-shapes
                          #{(:id main-child)}
                          (fn [shape]
                            (assoc shape :fills (ths/sample-fills-color :fill-color "#fabada")))
                          (:objects page)
                          {}))

        updated-file (thf/apply-changes file changes1)

        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component1)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))

        file'     (thf/apply-changes updated-file changes2)

        ;; ==== Get
        copy-root'  (ths/get-shape file' :copy-root)
        copy-child' (ths/get-shape file' :copy-child)
        fills'      (:fills copy-child')
        fill'       (first fills')]

    ;; ==== Check
    (t/is (some? copy-root'))
    (t/is (some? copy-child'))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#aaaaaa"))
    (t/is (= (:fill-opacity fill') 1))
    (t/is (= (:touched copy-root') nil))
    (t/is (= (:touched copy-child') #{:fill-group}))))

(t/deftest test-sync-when-adding-shape
  (let [;; ==== Setup
        file  (-> (thf/sample-file :file1)
                  (tho/add-simple-component-with-copy :component1
                                                      :main-root
                                                      :main-child
                                                      :copy-root
                                                      :copy-root-params {:children-labels [:copy-child]})
                  (ths/add-sample-shape :free-shape))

        page      (thf/current-page file)

        ;; ==== Action
        changes1 (cls/generate-relocate (-> (pcb/empty-changes nil)
                                            (pcb/with-page-id (:id page))
                                            (pcb/with-objects (:objects page)))
                                        (thi/id :main-root)       ; parent-id
                                        0                         ; to-index
                                        #{(thi/id :free-shape)})   ; ids

        updated-file (thf/apply-changes file changes1)

        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component1)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))

        file'     (thf/apply-changes updated-file changes2)

        ;; ==== Get
        main-free-shape'   (ths/get-shape file' :free-shape)
        copy-root'         (ths/get-shape file' :copy-root)
        copy-new-child-id' (d/seek #(not= % (thi/id :copy-child)) (:shapes copy-root'))
        copy-new-child'    (ths/get-shape-by-id file' copy-new-child-id')]

    ;; ==== Check
    (t/is (some? copy-root'))
    (t/is (some? copy-new-child'))
    (t/is (= (:touched copy-root') nil))
    (t/is (= (:touched copy-new-child') nil))
    (t/is (ctst/parent-of? copy-root' copy-new-child'))
    (t/is (ctk/is-main-of? main-free-shape' copy-new-child'))))

(t/deftest test-sync-when-deleting-shape
  (let [;; ==== Setup
        file       (-> (thf/sample-file :file1)
                       (tho/add-simple-component-with-copy :component1
                                                           :main-root
                                                           :main-child
                                                           :copy-root
                                                           :copy-root-params {:children-labels [:copy-child]}))

        page       (thf/current-page file)
        main-child (ths/get-shape file :main-child)

        ;; ==== Action

        ;; IMPORTANT: as modifying copies structure is now forbidden, this action will not
        ;; delete the child shape, but hide it (thus setting the visibility group).
        [_all-parents changes1]
        (cls/generate-delete-shapes (pcb/empty-changes)
                                    file
                                    page
                                    (:objects page)
                                    #{(:id main-child)}
                                    {:components-v2 true})

        updated-file (thf/apply-changes file changes1)

        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component1)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))

        file'     (thf/apply-changes updated-file changes2)

        ;; ==== Get
        copy-root'  (ths/get-shape file' :copy-root)
        copy-child' (ths/get-shape file' :copy-child)]

    ;; ==== Check
    (t/is (some? copy-root'))
    (t/is (nil? copy-child'))
    (t/is (= (:touched copy-root') nil))
    (t/is (empty? (:shapes copy-root')))))

(t/deftest test-sync-when-moving-shape
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 (tho/add-component-with-many-children-and-copy :component1
                                                                :main-root
                                                                [:main-child1 :main-child2 :main-child3]
                                                                :copy-root
                                                                :copy-root-params {:children-labels [:copy-child1
                                                                                                     :copy-child2
                                                                                                     :copy-child3]})
                 (ths/add-sample-shape :free-shape))

        page (thf/current-page file)
        main-child1 (ths/get-shape file :main-child1)

        ;; ==== Action
        changes1     (cls/generate-relocate (-> (pcb/empty-changes nil)
                                                (pcb/with-page-id (:id page))
                                                (pcb/with-objects (:objects page)))
                                            (thi/id :main-root)         ; parent-id
                                            2                           ; to-index
                                            #{(:id main-child1)})       ; ids


        updated-file (thf/apply-changes file changes1)

        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component1)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))

        file'        (thf/apply-changes updated-file changes2)

        ;; ==== Get
        copy-root'   (ths/get-shape file' :copy-root)
        copy-child1' (ths/get-shape file' :copy-child1)
        copy-child2' (ths/get-shape file' :copy-child2)
        copy-child3' (ths/get-shape file' :copy-child3)]

    ;; ==== Check
    (t/is (some? copy-root'))
    (t/is (some? copy-child1'))
    (t/is (= (:touched copy-root') nil))
    (t/is (= (:touched copy-child1') nil))
    (t/is (= (:touched copy-child2') nil))
    (t/is (= (:touched copy-child3') nil))
    (t/is (= (second (:shapes copy-root')) (:id copy-child1')))
    (t/is (= (first (:shapes copy-root')) (:id copy-child2')))
    (t/is (= (nth (:shapes copy-root') 2) (:id copy-child3')))))

(defn- move-in-main
  "Moves the child of `:main-root` to `index` without syncing the copies."
  [file label index]
  (let [page (thf/current-page file)]
    (thf/apply-changes file
                       (cls/generate-relocate (-> (pcb/empty-changes nil)
                                                  (pcb/with-page-id (:id page))
                                                  (pcb/with-objects (:objects page)))
                                              (thi/id :main-root)
                                              index
                                              #{(thi/id label)})
                       :validate? false)))

(defn- fill-color
  [file label]
  (get-in (ths/get-shape file label) [:fills 0 :fill-color]))

(t/deftest test-sync-changes-of-a-moved-shape
  (let [file  (-> (thf/sample-file :file1)
                  (tho/add-component-with-many-children-and-copy
                   :component1
                   :main-root
                   [:main-child1 :main-child2 :main-child3]
                   :copy-root
                   :copy-root-params {:children-labels [:copy-child1 :copy-child2 :copy-child3]}))
        file' (reduce (fn [file label]
                        (ths/update-shape file label :fills (ths/sample-fills-color :fill-color "#fabada")))
                      (move-in-main file :main-child3 0)
                      [:main-child1 :main-child3])
        file' (tho/propagate-component-changes file' :component1)]
    (t/is (= (mapv thi/id [:copy-child3 :copy-child1 :copy-child2])
             (:shapes (ths/get-shape file' :copy-root))))
    (t/is (= "#fabada" (fill-color file' :copy-child1)))
    (t/is (= "#fabada" (fill-color file' :copy-child3)))
    (t/is (not= "#fabada" (fill-color file' :copy-child2)))
    (t/is (every? #(nil? (:touched (ths/get-shape file' %)))
                  [:copy-child1 :copy-child2 :copy-child3]))))

(t/deftest test-sync-keeps-the-overrides-of-a-moved-shape
  (let [file' (-> (thf/sample-file :file1)
                  (tho/add-component-with-many-children-and-copy
                   :component1
                   :main-root
                   [:main-child1 :main-child2 :main-child3]
                   :copy-root
                   :copy-root-params {:children-labels [:copy-child1 :copy-child2 :copy-child3]})
                  (ths/update-shape :copy-child3 :fills (ths/sample-fills-color :fill-color "#abcdef"))
                  (move-in-main :main-child3 0)
                  (ths/update-shape :main-child3 :fills (ths/sample-fills-color :fill-color "#fabada"))
                  (tho/propagate-component-changes :component1))]
    (t/is (= "#abcdef" (fill-color file' :copy-child3)))
    (t/is (= #{:fill-group} (:touched (ths/get-shape file' :copy-child3))))))

(defn- setup-nested-heads
  "A main with two nested stars, and a copy of it."
  []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component :star :star-main :star-rect)
      (tho/add-simple-component :heart :heart-main :heart-rect)
      (tho/add-frame :main-root)
      (thc/instantiate-component :star :main-star1 :parent-label :main-root)
      (thc/instantiate-component :star :main-star2 :parent-label :main-root)
      (thc/make-component :component1 :main-root)
      (thc/instantiate-component :component1 :copy-root
                                 :children-labels [:copy-star1 :copy-star2])))

(t/deftest test-sync-a-moved-and-swapped-head
  ;; Swapping the second star also moves it to the first position
  (let [file' (tho/swap-component-in-shape (setup-nested-heads) :main-star2 :heart
                                           :propagate-fn #(tho/propagate-component-changes % :component1))
        heads (map #(ths/get-shape-by-id file' %) (:shapes (ths/get-shape file' :copy-root)))]
    (t/is (empty? (cfv/validate-file file' {})))
    (t/is (= [(:id (thc/get-component file' :heart)) (:id (thc/get-component file' :star))]
             (map :component-id heads)))))

(t/deftest test-sync-a-moved-and-detached-head
  (let [file  (-> (setup-nested-heads)
                  (move-in-main :main-star2 0))
        page  (thf/current-page file)
        file' (-> file
                  (thf/apply-changes (cll/generate-detach-component (pcb/empty-changes nil (:id page))
                                                                    (thi/id :main-star2)
                                                                    (:data file)
                                                                    (:id page)
                                                                    {(:id file) file})
                                     :validate? false)
                  (tho/propagate-component-changes :component1))]
    (t/is (empty? (cfv/validate-file file' {})))
    (t/is (not (ctk/instance-head? (ths/get-shape file' :copy-star2))))
    (t/is (ctk/instance-head? (ths/get-shape file' :copy-star1)))))

(t/deftest test-sync-inverse-changes-of-a-moved-shape
  (let [file      (-> (thf/sample-file :file1)
                      (tho/add-component-with-many-children-and-copy
                       :component1
                       :main-root
                       [:main-child1 :main-child2]
                       :copy-root
                       :copy-root-params {:children-labels [:copy-child1 :copy-child2]})
                      (move-in-main :main-child2 0)
                      (ths/update-shape :copy-child1 :fills (ths/sample-fills-color :fill-color "#fabada")))
        container (ctn/make-container (thf/current-page file) :page)
        changes   (-> (pcb/empty-changes)
                      (pcb/with-container container)
                      (cll/generate-sync-shape-inverse (:data file)
                                                       {(:id file) file}
                                                       container
                                                       (thi/id :copy-root)))
        file'     (thf/apply-changes file changes)]
    (t/is (= (mapv thi/id [:main-child1 :main-child2])
             (:shapes (ths/get-shape file' :main-root))))
    (t/is (= "#fabada" (fill-color file' :main-child1)))))

(t/deftest test-sync-when-changing-upper
  (let [;; ==== Setup
        file   (-> (thf/sample-file :file1)
                   (tho/add-nested-component-with-copy :component1
                                                       :main1-root
                                                       :main1-child
                                                       :component2
                                                       :main2-root
                                                       :main2-nested-head
                                                       :copy2-root
                                                       :main2-root-params {:fills (ths/sample-fills-color
                                                                                   :fill-color "#abcdef")}))
        page       (thf/current-page file)
        main2-root (ths/get-shape file :main2-root)

        ;; ==== Action
        changes1  (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                              #{(:id main2-root)}
                                              (fn [shape]
                                                (assoc shape :fills (ths/sample-fills-color :fill-color "#fabada")))
                                              (:objects page)
                                              {})

        updated-file (thf/apply-changes file changes1)

        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component2)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))

        file'        (thf/apply-changes updated-file changes2)

        ;; ==== Get
        copy2-root' (ths/get-shape file' :copy2-root)
        fills'      (:fills copy2-root')
        fill'       (first fills')]

    ;; ==== Check
    (t/is (some? copy2-root'))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#fabada"))
    (t/is (= (:fill-opacity fill') 1))
    (t/is (= (:touched copy2-root') nil))))

(t/deftest test-sync-when-changing-lower-near
  (let [;; ==== Setup
        file          (-> (thf/sample-file :file1)
                          (tho/add-nested-component-with-copy :component1
                                                              :main1-root
                                                              :main1-child
                                                              :component2
                                                              :main2-root
                                                              :main2-nested-head
                                                              :copy2-root
                                                              :copy2-root-params {:children-labels [:copy2-child]}))
        page              (thf/current-page file)
        main2-nested-head (ths/get-shape file :main2-nested-head)

        ;; ==== Action
        changes1  (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                              #{(:id main2-nested-head)}
                                              (fn [shape]
                                                (assoc shape :fills (ths/sample-fills-color :fill-color "#fabada")))
                                              (:objects page)
                                              {})

        updated-file (thf/apply-changes file changes1)

        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component2)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))

        file'        (thf/apply-changes updated-file changes2)

        ;; ==== Get
        copy2-root'  (ths/get-shape file' :copy2-root)
        copy2-child' (ths/get-shape file' :copy2-child)
        fills'       (:fills copy2-child')
        fill'        (first fills')]

    ;; ==== Check
    (t/is (some? copy2-root'))
    (t/is (some? copy2-child'))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#fabada"))
    (t/is (= (:fill-opacity fill') 1))
    (t/is (= (:touched copy2-root') nil))
    (t/is (= (:touched copy2-child') nil))))

(t/deftest test-sync-when-changing-lower-remote
  (let [;; ==== Setup
        file          (-> (thf/sample-file :file1)
                          (tho/add-nested-component-with-copy :component1
                                                              :main1-root
                                                              :main1-child
                                                              :component2
                                                              :main2-root
                                                              :main2-nested-head
                                                              :copy2-root
                                                              :copy2-root-params {:children-labels [:copy2-child]}))
        page              (thf/current-page file)
        main1-root (ths/get-shape file :main1-root)

        ;; ==== Action
        changes1  (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                              #{(:id main1-root)}
                                              (fn [shape]
                                                (assoc shape :fills (ths/sample-fills-color :fill-color "#fabada")))
                                              (:objects page)
                                              {})

        updated-file (thf/apply-changes file changes1)

        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component1)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))

        synced-file (thf/apply-changes updated-file changes2)

        changes3     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id synced-file)
                                                     (thi/id :component2)
                                                     (:id synced-file)
                                                     {(:id synced-file) synced-file}
                                                     (:id synced-file))

        file'        (thf/apply-changes synced-file changes3)

        ;; ==== Get
        copy2-root'  (ths/get-shape file' :copy2-root)
        copy2-child' (ths/get-shape file' :copy2-child)
        fills'       (:fills copy2-child')
        fill'        (first fills')]

    ;; ==== Check
    (t/is (some? copy2-root'))
    (t/is (some? copy2-child'))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#fabada"))
    (t/is (= (:fill-opacity fill') 1))
    (t/is (= (:touched copy2-root') nil))
    (t/is (= (:touched copy2-child') nil))))

(t/deftest test-no-sync-changes-when-only-position-changes
  ;; Regression: the library sync dialog was shown even when a library component
  ;; was only moved (x/y changed). Position changes are normalised by
  ;; reposition-shape during sync and never propagate to copies, so
  ;; generate-sync-file-changes must return empty :redo-changes in this case.
  (let [;; ==== Setup
        ;; Use integer width/height so that floating-point arithmetic of
        ;; move(+delta) followed by reposition(-delta) cancels out exactly.
        file       (-> (thf/sample-file :file1)
                       (tho/add-simple-component-with-copy :component1
                                                           :main-root
                                                           :main-child
                                                           :copy-root
                                                           :main-root-params {:width 100 :height 100}
                                                           :main-child-params {:width 50 :height 50}))
        page       (thf/current-page file)
        main-root  (ths/get-shape file :main-root)
        main-child (ths/get-shape file :main-child)

        ;; ==== Action
        ;; Move the entire main component (root + child) by a non-zero integer delta.
        ;; This is a position-only change: no fills, strokes or other
        ;; attributes are modified.
        delta      (gpt/point 100 150)
        changes1   (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                               #{(:id main-root) (:id main-child)}
                                               (fn [shape] (gsh/move shape delta))
                                               (:objects page)
                                               {})

        updated-file (thf/apply-changes file changes1)

        ;; Run the full sync to check whether any real redo-changes are produced.
        ;; The fixed frontend code filters out libraries whose sync produces no
        ;; :redo-changes before showing the "library updated" notification.
        sync-changes (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component1)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))]

    ;; ==== Check
    ;; A position-only change in the main component must not propagate to copies
    ;; and therefore must produce no redo-changes.
    (t/is (empty? (:redo-changes sync-changes)))))

(defn- sync-file-changes
  [file]
  (cll/generate-sync-file-changes (pcb/empty-changes)
                                  nil
                                  :components
                                  (:id file)
                                  (thi/id :component1)
                                  (:id file)
                                  {(:id file) file}
                                  (:id file)))

(defn- changes-attrs
  "Set of attrs touched by the :mod-obj changes of a changes map."
  [changes]
  (->> (:redo-changes changes)
       (filter #(= :mod-obj (:type %)))
       (mapcat :operations)
       (map :attr)
       (into #{})))

(defn- file-with-path-component
  []
  (let [content [{:command :move-to :params {:x 10.3 :y 10.7}}
                 {:command :line-to :params {:x 24.3 :y 10.7}}
                 {:command :line-to :params {:x 17.3 :y 24.7}}
                 {:command :close-path}]]
    (-> (thf/sample-file :file1)
        (tho/add-frame :main-root {:width 107.3 :height 41.7})
        (ths/add-sample-shape :main-path :type :path :parent-label :main-root :content content)
        (thc/make-component :component1 :main-root)
        (thc/instantiate-component :component1 :copy-root {:children-labels [:copy-path]}))))

(t/deftest test-no-sync-changes-when-position-changes-with-float-drift
  ;; Regression (#12719): geometry in production carries sub-pixel drift
  ;; and non-integer sizes, so move(+delta) followed by reposition(-delta)
  ;; does not cancel exactly. A position-only move of the main must still
  ;; produce no sync changes, and so no "library updated" notification.
  (let [;; ==== Setup
        file       (-> (thf/sample-file :file1)
                       (tho/add-simple-component-with-copy :component1
                                                           :main-root
                                                           :main-child
                                                           :copy-root
                                                           :main-root-params {:width 107.3 :height 41.7}
                                                           :main-child-params {:width 33.3 :height 17.7}
                                                           :copy-root-params {:children-labels [:copy-child]}))
        page       (thf/current-page file)
        main-root  (ths/get-shape file :main-root)
        main-child (ths/get-shape file :main-child)
        copy-child (ths/get-shape file :copy-child)

        ;; Override on the copy, so it carries touched state
        changes0   (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                               #{(:id copy-child)}
                                               (fn [shape]
                                                 (assoc shape :fills (ths/sample-fills-color :fill-color "#fabada")))
                                               (:objects page)
                                               {})
        file       (thf/apply-changes file changes0)
        page       (thf/current-page file)

        ;; ==== Action
        ;; Move the whole main by 1 px plus sub-pixel noise
        delta      (gpt/point 1.0000123 0.0000071)
        changes1   (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                               #{(:id main-root) (:id main-child)}
                                               (fn [shape] (gsh/move shape delta))
                                               (:objects page)
                                               {})

        updated-file (thf/apply-changes file changes1)

        sync-changes (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id updated-file)
                                                     (thi/id :component1)
                                                     (:id updated-file)
                                                     {(:id updated-file) updated-file}
                                                     (:id updated-file))]

    ;; ==== Check
    (t/is (empty? (:redo-changes sync-changes)))))

(t/deftest test-sync-size-change-of-main-child
  ;; The drift tolerance must not swallow real size edits (>> 0.001).
  (let [;; ==== Setup
        file         (-> (thf/sample-file :file1)
                         (tho/add-simple-component-with-copy :component1
                                                             :main-root
                                                             :main-child
                                                             :copy-root
                                                             :main-root-params {:width 107.3 :height 41.7}
                                                             :main-child-params {:width 33.3 :height 17.7}
                                                             :copy-root-params {:children-labels [:copy-child]}))
        page         (thf/current-page file)

        ;; ==== Action
        updated-file (thf/apply-changes file
                                        (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                                    #{(thi/id :main-child)}
                                                                    #(gsh/transform-shape % (ctm/change-size % (+ (:width %) 1) nil))
                                                                    (:objects page)
                                                                    {}))
        attrs        (changes-attrs (sync-file-changes updated-file))]

    ;; ==== Check
    (t/is (contains? attrs :width))
    (t/is (contains? attrs :selrect))))

(t/deftest test-sync-text-position-data-change-with-same-xy
  ;; A change in a text run (here its fill) that keeps x/y must still be
  ;; synced: position-data is not a drifting geometry attr.
  (let [;; ==== Setup
        run         (fn [color]
                      [{:x 0 :y 0 :width 50 :height 20 :text "hello"
                        :fills [{:fill-color color :fill-opacity 1}]}])
        file        (-> (thf/sample-file :file1)
                        (tho/add-frame-with-text :main-root :main-child "hello")
                        (thc/make-component :component1 :main-root)
                        (thc/instantiate-component :component1 :copy-root {:children-labels [:copy-child]}))
        set-pd      (fn [file color]
                      (let [page       (thf/current-page file)
                            main-child (ths/get-shape file :main-child)]
                        (thf/apply-changes
                         file
                         (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                     #{(:id main-child)}
                                                     #(assoc % :position-data (run color))
                                                     (:objects page)
                                                     {}))))

        file1       (set-pd file "#000000")
        file2       (thf/apply-changes file1 (sync-file-changes file1))
        file3       (set-pd file2 "#ff0000")

        ;; ==== Action
        sync-changes (sync-file-changes file3)]

    ;; ==== Check
    (t/is (contains? (changes-attrs sync-changes) :position-data))))

(t/deftest test-sync-small-opacity-change
  ;; The drift tolerance must not swallow real non-geometry changes.
  (let [;; ==== Setup
        file       (-> (thf/sample-file :file1)
                       (tho/add-simple-component-with-copy :component1
                                                           :main-root
                                                           :main-child
                                                           :copy-root
                                                           :copy-root-params {:children-labels [:copy-child]}))
        set-opacity (fn [file opacity]
                      (let [page       (thf/current-page file)
                            main-child (ths/get-shape file :main-child)]
                        (thf/apply-changes
                         file
                         (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                     #{(:id main-child)}
                                                     #(assoc % :opacity opacity)
                                                     (:objects page)
                                                     {}))))

        file1      (set-opacity file 1)
        file2      (thf/apply-changes file1 (sync-file-changes file1))
        file3      (set-opacity file2 0.9995)

        ;; ==== Action
        sync-changes (sync-file-changes file3)]

    ;; ==== Check
    (t/is (contains? (changes-attrs sync-changes) :opacity))))

(t/deftest test-no-sync-changes-when-path-moves-with-float-drift
  ;; Path content stores absolute coordinates, so it drifts like the other
  ;; geometry when the main is moved.
  (let [;; ==== Setup
        file       (file-with-path-component)
        page       (thf/current-page file)
        main-root  (ths/get-shape file :main-root)
        main-path  (ths/get-shape file :main-path)

        ;; ==== Action
        changes1   (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                               #{(:id main-root) (:id main-path)}
                                               #(gsh/move % (gpt/point 1.0000123 0.0000071))
                                               (:objects page)
                                               {})
        updated-file (thf/apply-changes file changes1)]

    ;; ==== Check
    (t/is (empty? (:redo-changes (sync-file-changes updated-file))))))

(t/deftest test-sync-path-moved-inside-main
  ;; Moving only the path inside its main is a real change and must sync.
  (let [;; ==== Setup
        file       (file-with-path-component)
        page       (thf/current-page file)
        main-path  (ths/get-shape file :main-path)

        ;; ==== Action
        changes1   (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                               #{(:id main-path)}
                                               #(gsh/move % (gpt/point 1 0))
                                               (:objects page)
                                               {})
        updated-file (thf/apply-changes file changes1)]

    ;; ==== Check
    (t/is (contains? (changes-attrs (sync-file-changes updated-file)) :content))))

(defn- file-with-bool-component
  []
  (let [content [{:command :move-to :params {:x 10.3 :y 10.7}}
                 {:command :line-to :params {:x 24.3 :y 10.7}}
                 {:command :line-to :params {:x 17.3 :y 24.7}}
                 {:command :close-path}]]
    (-> (thf/sample-file :file1)
        (tho/add-frame :main-root {:width 107.3 :height 41.7})
        (ths/add-sample-shape :main-bool :type :bool :bool-type :union :parent-label :main-root :content content)
        (ths/add-sample-shape :main-p1 :type :path :parent-label :main-bool :content content)
        (ths/add-sample-shape :main-p2 :type :path :parent-label :main-bool :content content)
        (thc/make-component :component1 :main-root)
        (thc/instantiate-component :component1 :copy-root {:children-labels [:copy-bool :copy-p1 :copy-p2]}))))

(defn- move-shapes
  [file labels delta]
  (let [page (thf/current-page file)]
    (thf/apply-changes file
                       (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                   (into #{} (map #(thi/id %)) labels)
                                                   #(gsh/move % delta)
                                                   (:objects page)
                                                   {}))))

(t/deftest test-no-sync-changes-when-text-moves-with-float-drift
  ;; Text position-data moves with the shape and drifts like geometry, so
  ;; a position-only move of the main must produce no sync changes.
  (let [;; ==== Setup
        position-data [{:x 10.3 :y 10.7 :width 33.3 :height 17.7 :text "hello"
                        :fills [{:fill-color "#000000" :fill-opacity 1}]}]
        file          (-> (thf/sample-file :file1)
                          (tho/add-frame-with-text :main-root :main-child "hello")
                          (thc/make-component :component1 :main-root)
                          (thc/instantiate-component :component1 :copy-root {:children-labels [:copy-child]}))
        page          (thf/current-page file)
        file          (thf/apply-changes file
                                         (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                                     #{(thi/id :main-child)}
                                                                     #(assoc % :position-data position-data)
                                                                     (:objects page)
                                                                     {}))
        file          (thf/apply-changes file (sync-file-changes file))

        ;; ==== Action
        updated-file  (move-shapes file [:main-root :main-child] (gpt/point 1.0000123 0.0000071))
        sync-changes  (sync-file-changes updated-file)]

    ;; ==== Check
    (t/is (= #{} (changes-attrs sync-changes)))
    (t/is (empty? (:redo-changes sync-changes)))))

(t/deftest test-sync-text-moved-inside-main
  ;; Moving only the text inside its main is a real change beyond the
  ;; tolerance and must sync its position-data.
  (let [;; ==== Setup
        position-data [{:x 10.3 :y 10.7 :width 33.3 :height 17.7 :text "hello"
                        :fills [{:fill-color "#000000" :fill-opacity 1}]}]
        file          (-> (thf/sample-file :file1)
                          (tho/add-frame-with-text :main-root :main-child "hello")
                          (thc/make-component :component1 :main-root)
                          (thc/instantiate-component :component1 :copy-root {:children-labels [:copy-child]}))
        page          (thf/current-page file)
        file          (thf/apply-changes file
                                         (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                                     #{(thi/id :main-child)}
                                                                     #(assoc % :position-data position-data)
                                                                     (:objects page)
                                                                     {}))
        file          (thf/apply-changes file (sync-file-changes file))

        ;; ==== Action
        updated-file  (move-shapes file [:main-child] (gpt/point 5 0))]

    ;; ==== Check
    (t/is (contains? (changes-attrs (sync-file-changes updated-file)) :position-data))))

(t/deftest test-sync-text-position-data-entry-count-change
  ;; A text that gains a line keeps its first entry untouched but has one
  ;; more entry: a length mismatch is a real change and must sync.
  (let [;; ==== Setup
        entry         {:x 10.3 :y 10.7 :width 33.3 :height 17.7 :text "hello"
                       :fills [{:fill-color "#000000" :fill-opacity 1}]}
        set-pd        (fn [file position-data]
                        (let [page (thf/current-page file)]
                          (thf/apply-changes file
                                             (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                                         #{(thi/id :main-child)}
                                                                         #(assoc % :position-data position-data)
                                                                         (:objects page)
                                                                         {}))))
        file          (-> (thf/sample-file :file1)
                          (tho/add-frame-with-text :main-root :main-child "hello")
                          (thc/make-component :component1 :main-root)
                          (thc/instantiate-component :component1 :copy-root {:children-labels [:copy-child]}))
        file          (set-pd file [entry])
        file          (thf/apply-changes file (sync-file-changes file))

        ;; ==== Action
        updated-file  (set-pd file [entry (assoc entry :y 28.7 :text "world")])]

    ;; ==== Check
    (t/is (contains? (changes-attrs (sync-file-changes updated-file)) :position-data))))

(t/deftest test-no-sync-changes-when-bool-moves-with-float-drift
  ;; Bool content stores absolute coordinates, so it drifts like path content.
  (let [;; ==== Action
        file         (file-with-bool-component)
        updated-file (move-shapes file
                                  [:main-root :main-bool :main-p1 :main-p2]
                                  (gpt/point 1.0000123 0.0000071))
        sync-changes (sync-file-changes updated-file)]

    ;; ==== Check
    (t/is (= #{} (changes-attrs sync-changes)))
    (t/is (empty? (:redo-changes sync-changes)))))

(t/deftest test-sync-bool-to-group-keeps-bool-type-in-a-moved-copy
  ;; A copy with its geometry touched keeps its :type when the main bool
  ;; becomes a group. :bool-type must stay with it: syncing its removal
  ;; left a bool without :bool-type, which the backend rejects.
  (let [;; ==== Setup
        file         (-> (file-with-bool-component)
                         (move-shapes [:copy-bool :copy-p1 :copy-p2] (gpt/point 5 0)))
        page         (thf/current-page file)

        ;; ==== Action
        updated-file (thf/apply-changes file
                                        (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                                    #{(thi/id :main-bool)}
                                                                    (fn [shape]
                                                                      (-> shape
                                                                          (assoc :type :group)
                                                                          (dissoc :bool-type)
                                                                          (gsh/update-group-selrect (mapv (d/getf (:objects page)) (:shapes shape)))))
                                                                    (:objects page)
                                                                    {}))
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))

        ;; ==== Get
        copy-bool'   (ths/get-shape file' :copy-bool)]

    ;; ==== Check
    (t/is (= #{:geometry-group} (:touched copy-bool')))
    (t/is (= :bool (:type copy-bool')))
    (t/is (= :union (:bool-type copy-bool')))))

(t/deftest test-sync-bool-to-group-keeps-the-content-of-a-moved-copy
  ;; The main group keeps the stale :content of the bool it was, at the
  ;; main's position. The moved copy is still a bool, so it must keep its
  ;; own :content instead of drawing the main's path.
  (let [;; ==== Setup
        file         (-> (file-with-bool-component)
                         (move-shapes [:copy-bool :copy-p1 :copy-p2] (gpt/point 5 0)))
        page         (thf/current-page file)
        copy-bool    (ths/get-shape file :copy-bool)

        ;; ==== Action
        updated-file (thf/apply-changes file
                                        (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                                    #{(thi/id :main-bool)}
                                                                    (fn [shape]
                                                                      (-> shape
                                                                          (assoc :type :group)
                                                                          (dissoc :bool-type)
                                                                          (gsh/update-group-selrect (mapv (d/getf (:objects page)) (:shapes shape)))))
                                                                    (:objects page)
                                                                    {}))
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))

        ;; ==== Get
        copy-bool'   (ths/get-shape file' :copy-bool)]

    ;; ==== Check
    (t/is (= (:content copy-bool) (:content copy-bool')))))

(defn- update-shape-with
  [file label update-fn]
  (let [page (thf/current-page file)]
    (thf/apply-changes file
                       (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                   #{(thi/id label)}
                                                   update-fn
                                                   (:objects page)
                                                   {}))))

(t/deftest test-sync-bool-type-change-to-a-moved-copy
  ;; Moving a copy touches its geometry, not its bool operation, so a new
  ;; operation in the main still reaches it.
  (let [;; ==== Setup
        file         (-> (file-with-bool-component)
                         (move-shapes [:copy-bool :copy-p1 :copy-p2] (gpt/point 5 0)))

        ;; ==== Action
        updated-file (update-shape-with file :main-bool #(assoc % :bool-type :difference))
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))

        ;; ==== Get
        copy-bool'   (ths/get-shape file' :copy-bool)]

    ;; ==== Check
    (t/is (= :bool (:type copy-bool')))
    (t/is (= :difference (:bool-type copy-bool')))))

(t/deftest test-sync-group-to-bool-adds-no-bool-type-to-a-moved-copy
  ;; A moved copy of a group stays a group when its main becomes a bool,
  ;; so it must not get the main's :bool-type.
  (let [;; ==== Setup
        content      [{:command :move-to :params {:x 10 :y 10}}
                      {:command :line-to :params {:x 24 :y 10}}
                      {:command :line-to :params {:x 17 :y 24}}
                      {:command :close-path}]
        file         (-> (thf/sample-file :file1)
                         (tho/add-frame :main-root)
                         (tho/add-group :main-group :parent-label :main-root)
                         (ths/add-sample-shape :main-p1 :type :path :parent-label :main-group :content content)
                         (ths/add-sample-shape :main-p2 :type :path :parent-label :main-group :content content)
                         (thc/make-component :component1 :main-root)
                         (thc/instantiate-component :component1 :copy-root {:children-labels [:copy-group :copy-p1 :copy-p2]})
                         (move-shapes [:copy-group :copy-p1 :copy-p2] (gpt/point 5 0)))

        ;; ==== Action
        updated-file (update-shape-with file :main-group #(assoc % :type :bool :bool-type :union :content (path/content content)))
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))

        ;; ==== Get
        copy-group'  (ths/get-shape file' :copy-group)]

    ;; ==== Check
    (t/is (= :group (:type copy-group')))
    (t/is (not (contains? copy-group' :bool-type)))))

(t/deftest test-sync-group-to-bool-adds-no-content-to-a-moved-copy
  ;; A moved copy of a group stays a group when its main becomes a bool,
  ;; so it must not get the main's path :content.
  (let [;; ==== Setup
        content      [{:command :move-to :params {:x 10 :y 10}}
                      {:command :line-to :params {:x 24 :y 10}}
                      {:command :line-to :params {:x 17 :y 24}}
                      {:command :close-path}]
        file         (-> (thf/sample-file :file1)
                         (tho/add-frame :main-root)
                         (tho/add-group :main-group :parent-label :main-root)
                         (ths/add-sample-shape :main-p1 :type :path :parent-label :main-group :content content)
                         (ths/add-sample-shape :main-p2 :type :path :parent-label :main-group :content content)
                         (thc/make-component :component1 :main-root)
                         (thc/instantiate-component :component1 :copy-root {:children-labels [:copy-group :copy-p1 :copy-p2]})
                         (move-shapes [:copy-group :copy-p1 :copy-p2] (gpt/point 5 0)))

        ;; ==== Action
        updated-file (update-shape-with file :main-group #(assoc % :type :bool :bool-type :union :content (path/content content)))
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))

        ;; ==== Get
        copy-group'  (ths/get-shape file' :copy-group)]

    ;; ==== Check
    (t/is (nil? (:content copy-group')))))

(t/deftest test-sync-keeps-a-bool-type-override-on-a-copy
  ;; An operation chosen on the copy is an override: a new operation in
  ;; the main must not replace it.
  (let [;; ==== Setup
        file         (-> (file-with-bool-component)
                         (update-shape-with :copy-bool #(assoc % :bool-type :difference)))

        ;; ==== Action
        updated-file (update-shape-with file :main-bool #(assoc % :bool-type :intersection))
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))

        ;; ==== Get
        copy-bool'   (ths/get-shape file' :copy-bool)]

    ;; ==== Check
    (t/is (contains? (:touched copy-bool') :content-group))
    (t/is (= :difference (:bool-type copy-bool')))))

(t/deftest test-sync-bool-content-change-inside-main
  ;; Moving only the bool inside its main is a real change and must sync.
  (let [;; ==== Action
        file         (file-with-bool-component)
        updated-file (move-shapes file [:main-bool :main-p1 :main-p2] (gpt/point 1 0))]

    ;; ==== Check
    (t/is (contains? (changes-attrs (sync-file-changes updated-file)) :content))))

(t/deftest test-sync-many-updated-shapes
  ;; The undo changes of a sync used to grow one lazy level per updated
  ;; shape (#12576). Overflowing the stack needs thousands of shapes, which
  ;; is too slow here; test-update-attr-changes-many-calls covers that.
  (let [;; ==== Setup
        n            500
        child-labels (mapv #(keyword (str "main-child-" %)) (range n))
        file         (-> (thf/sample-file :file1)
                         (tho/add-component-with-many-children-and-copy
                          :component1
                          :main-root
                          child-labels
                          :copy-root
                          :main-child-params-list (repeat n {:fills (ths/sample-fills-color
                                                                     :fill-color "#abcdef")})))
        page         (thf/current-page file)

        ;; ==== Action
        changes1     (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                 (into #{} (map thi/id) child-labels)
                                                 (fn [shape]
                                                   (assoc shape :fills (ths/sample-fills-color :fill-color "#fabada")))
                                                 (:objects page)
                                                 {})
        updated-file (thf/apply-changes file changes1)
        changes2     (sync-file-changes updated-file)
        file'        (thf/apply-changes updated-file changes2)
        file''       (thf/apply-undo-changes file' changes2)

        ;; ==== Get
        copy-fill    (fn [file]
                       (let [copy-root (ths/get-shape file :copy-root)]
                         (into #{}
                               (map #(-> (ths/get-shape-by-id file %) :fills first :fill-color))
                               (:shapes copy-root))))]

    ;; ==== Check
    (t/is (= #{"#fabada"} (copy-fill file')))
    (t/is (= #{"#abcdef"} (copy-fill file'')))))

(t/deftest test-update-attr-changes-many-calls
  ;; Regression: each call nested the undo list in one more lazy concat, so
  ;; walking it after many calls overflowed the stack (#12576).
  (let [;; ==== Setup
        file        (-> (thf/sample-file :file1)
                        (tho/add-rect :rect1))
        page        (thf/current-page file)
        rect        (ths/get-shape file :rect1)
        roperations [{:type :set :attr :opacity :val 0.5 :ignore-touched true}]
        uoperations (list {:type :set :attr :opacity :val 1 :ignore-touched true})

        ;; ==== Action
        changes     (reduce (fn [changes _]
                              (#'cll/add-update-attr-changes changes rect page roperations uoperations))
                            (pcb/empty-changes)
                            (range 50000))
        undo        (:undo-changes changes)]

    ;; ==== Check
    (t/is (= 100000 (count undo)))
    ;; Undo restores the shape first and then recalculates its parents.
    (t/is (= [:mod-obj :reg-objects] (map :type (take 2 undo))))))

(defn- geometry
  [shape]
  ;; Compare as doubles: a recalculated selrect has doubles where the
  ;; original one may have longs.
  {:selrect (update-vals (select-keys (:selrect shape) [:x :y :width :height]) double)
   :points  (mapv #(update-vals (select-keys % [:x :y]) double) (:points shape))})

(defn- add-group-component-with-copy
  [file]
  ;; Generated shape tree:
  ;; :main-root [:name Frame1]                    # [Component :component1]
  ;;     :main-group [:name Group1]
  ;;         :main-child1 [:name Rect1]
  ;;         :main-child2 [:name Rect2]
  ;;
  ;; :copy-root [:name Frame1]                    #--> [Component :component1] :main-root
  ;;     :copy-group [:name Group1]               ---> :main-group
  ;;         :copy-child1 [:name Rect1]           ---> :main-child1
  ;;         :copy-child2 [:name Rect2]           ---> :main-child2
  (-> file
      (tho/add-frame :main-root :x 0 :y 0 :width 100 :height 100)
      (tho/add-group :main-group :parent-label :main-root :x 10 :y 10 :width 30 :height 10)
      (ths/add-sample-shape :main-child1 :parent-label :main-group :name "Rect1"
                            :x 10 :y 10 :width 10 :height 10
                            :fills (ths/sample-fills-color :fill-color "#abcdef"))
      (ths/add-sample-shape :main-child2 :parent-label :main-group :name "Rect2"
                            :x 30 :y 10 :width 10 :height 10
                            :fills (ths/sample-fills-color :fill-color "#abcdef"))
      (thc/make-component :component1 :main-root)
      (thc/instantiate-component :component1 :copy-root
                                 :children-labels [:copy-group :copy-child1 :copy-child2])))

(defn- touch-copy-group-geometry
  ;; With its geometry touched, the sync does not copy the group's own
  ;; geometry from the main, so only the parents recalculation decides it.
  [file]
  (reduce #(ths/update-shape %1 %2 :touched #{:geometry-group})
          file
          [:copy-group :copy-child1 :copy-child2]))

(defn- update-fill
  [file label color]
  (let [page    (thf/current-page file)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(thi/id label)}
                                            #(assoc % :fills (ths/sample-fills-color :fill-color color))
                                            (:objects page)
                                            {})]
    (thf/apply-changes file changes)))

(t/deftest test-sync-undo-restores-group-geometry
  (let [;; ==== Setup
        file         (add-group-component-with-copy (thf/sample-file :file1))
        page         (thf/current-page file)
        copy-group   (ths/get-shape file :copy-group)

        ;; ==== Action
        changes1     (-> (pcb/empty-changes nil (:id page))
                         (pcb/with-objects (:objects page))
                         (cls/generate-update-shapes #{(thi/id :main-child2)}
                                                     #(gsh/absolute-move % (gpt/point 60 60))
                                                     (:objects page)
                                                     {})
                         (pcb/resize-parents [(thi/id :main-child2)]))
        updated-file (thf/apply-changes file changes1)
        changes2     (sync-file-changes updated-file)
        file'        (thf/apply-changes updated-file changes2)
        file''       (thf/apply-undo-changes file' changes2)

        ;; ==== Get
        copy-group'  (ths/get-shape file' :copy-group)
        copy-group'' (ths/get-shape file'' :copy-group)]

    ;; ==== Check
    (t/is (not= (geometry copy-group) (geometry copy-group')))
    (t/is (= (geometry copy-group) (geometry copy-group'')))))

(t/deftest test-sync-undo-group-after-add-and-update
  (let [;; ==== Setup
        file         (-> (thf/sample-file :file1)
                         (add-group-component-with-copy)
                         (touch-copy-group-geometry)
                         (ths/add-sample-shape :free-shape :x 60 :y 60 :width 10 :height 10))
        page         (thf/current-page file)
        copy-group   (ths/get-shape file :copy-group)

        ;; ==== Action
        ;; The new shape goes first in the group, so the sync handles it before
        ;; the updated sibling.
        changes1     (cls/generate-relocate (-> (pcb/empty-changes nil)
                                                (pcb/with-page-id (:id page))
                                                (pcb/with-objects (:objects page)))
                                            (thi/id :main-group)
                                            0
                                            #{(thi/id :free-shape)})
        updated-file (-> (thf/apply-changes file changes1)
                         (update-fill :main-child1 "#fabada"))
        changes2     (sync-file-changes updated-file)
        file'        (thf/apply-changes updated-file changes2)
        file''       (thf/apply-undo-changes file' changes2)

        ;; ==== Get
        copy-group'  (ths/get-shape file' :copy-group)
        copy-group'' (ths/get-shape file'' :copy-group)]

    ;; ==== Check
    (t/is (= 3 (count (:shapes copy-group'))))
    (t/is (not= (geometry copy-group) (geometry copy-group')))
    (t/is (= (:shapes copy-group) (:shapes copy-group'')))
    (t/is (= (geometry copy-group) (geometry copy-group'')))))

(t/deftest test-sync-undo-group-after-remove-and-update
  (let [;; ==== Setup
        file         (-> (thf/sample-file :file1)
                         (add-group-component-with-copy)
                         (touch-copy-group-geometry))
        page         (thf/current-page file)
        copy-group   (ths/get-shape file :copy-group)

        ;; ==== Action
        ;; The removed shape is the first one in the group, so the sync
        ;; handles it before the updated sibling. Remove it only from the
        ;; main, as a library update does, so that the sync removes it from
        ;; the copy.
        changes1     (-> (pcb/empty-changes nil (:id page))
                         (pcb/with-objects (:objects page))
                         (pcb/remove-objects #{(thi/id :main-child1)}))
        updated-file (-> (thf/apply-changes file changes1)
                         (update-fill :main-child2 "#fabada"))
        changes2     (sync-file-changes updated-file)
        file'        (thf/apply-changes updated-file changes2)
        file''       (thf/apply-undo-changes file' changes2)

        ;; ==== Get
        copy-group'  (ths/get-shape file' :copy-group)
        copy-group'' (ths/get-shape file'' :copy-group)]

    ;; ==== Check
    (t/is (= 1 (count (:shapes copy-group'))))
    (t/is (not= (geometry copy-group) (geometry copy-group')))
    (t/is (= (:shapes copy-group) (:shapes copy-group'')))
    (t/is (= (geometry copy-group) (geometry copy-group'')))))

(t/deftest test-sync-inverse-undo-group-after-add-and-update
  (let [;; ==== Setup
        ;; Penpot does not let users move shapes into a copy, but files can
        ;; still hold copies with shapes the main lacks, so build the data
        ;; directly. The new shape goes first in the copy group, so the
        ;; inverse sync handles it before the updated sibling.
        file         (-> (thf/sample-file :file1)
                         (add-group-component-with-copy)
                         (ths/add-sample-shape :free-shape :parent-label :copy-group
                                               :x 160 :y 160 :width 10 :height 10)
                         (ths/update-shape :copy-group :shapes [(thi/id :free-shape)
                                                                (thi/id :copy-child1)
                                                                (thi/id :copy-child2)]))
        main-group   (ths/get-shape file :main-group)

        ;; ==== Action
        updated-file (update-fill file :copy-child1 "#fabada")
        page         (thf/current-page updated-file)
        container    (ctn/make-container page :page)
        changes      (-> (pcb/empty-changes)
                         (pcb/with-container container)
                         (cll/generate-sync-shape-inverse (:data updated-file)
                                                          {(:id updated-file) updated-file}
                                                          container
                                                          (thi/id :copy-root)))
        file'        (thf/apply-changes updated-file changes)
        file''       (thf/apply-undo-changes file' changes)

        ;; ==== Get
        main-group'  (ths/get-shape file' :main-group)
        main-group'' (ths/get-shape file'' :main-group)]

    ;; ==== Check
    (t/is (= 3 (count (:shapes main-group'))))
    (t/is (not= (geometry main-group) (geometry main-group')))
    (t/is (= (:shapes main-group) (:shapes main-group'')))
    (t/is (= (geometry main-group) (geometry main-group'')))))

(defn- run-sync-inverse
  "Run the inverse sync on `shape-tag`, which has been renamed to an
   unnormalized name, and return the resulting main root and component
   names, and the updated file."
  [shape-tag]
  (let [file       (-> (thf/sample-file :file1)
                       (tho/add-simple-component-with-copy :component1
                                                           :main-root
                                                           :main-child
                                                           :copy-root)
                       (tho/change-shape shape-tag #(update % :touched (fnil conj #{}) :name-group))
                       (ths/update-shape shape-tag :name "Group/Subgroup"))
        page       (thf/current-page file)
        container  (ctn/make-container page :page)
        changes    (-> (pcb/empty-changes)
                       (pcb/with-container container)
                       (cll/generate-sync-shape-inverse (:data file)
                                                        {(:id file) file}
                                                        container
                                                        (thi/id shape-tag)))
        file'      (thf/apply-changes file changes)
        main-root' (ths/get-shape file' :main-root)
        component' (ctkl/get-component (:data file') (thi/id :component1))]
    [(:name main-root')
     (cpn/merge-path-item (:path component') (:name component'))
     file']))

(t/deftest test-sync-inverse-normalizes-copy-name
  (t/testing "syncing an unnormalized copy name keeps the component and its main root matching"
    (let [file       (-> (thf/sample-file :file1)
                         (tho/add-simple-component-with-copy :component1
                                                             :main-root
                                                             :main-child
                                                             :copy-root)
                         (tho/change-shape :copy-root #(update % :touched (fnil conj #{}) :name-group))
                         (ths/update-shape :copy-root :name "Group/Subgroup"))
          page       (thf/current-page file)
          container  (ctn/make-container page :page)
          changes    (-> (pcb/empty-changes)
                         (pcb/with-container container)
                         (cll/generate-sync-shape-inverse (:data file)
                                                          {(:id file) file}
                                                          container
                                                          (thi/id :copy-root)))
          file'      (thf/apply-changes file changes)
          main-root' (ths/get-shape file' :main-root)
          component' (ctkl/get-component (:data file') (thi/id :component1))]

      ;; ==== Check
      (t/is (= "Group / Subgroup" (:name main-root')))
      (t/is (= "Group / Subgroup" (cpn/merge-path-item (:path component') (:name component'))))
      (t/is (nil? (cfv/validate-file file' {}))))))

(t/deftest test-sync-inverse-normalizes-main-name
  (t/testing "syncing an unnormalized main name keeps the component and the main root matching"
    (let [[main-root-name component-name file'] (run-sync-inverse :main-root)]
      ;; ==== Check
      (t/is (= "Group / Subgroup" main-root-name))
      (t/is (= "Group / Subgroup" component-name))
      (t/is (nil? (cfv/validate-file file' {}))))))

(defn- relocate-into
  "Drags the shape `label` into the board `parent-label`, as the UI does."
  [file label parent-label]
  (let [page (thf/current-page file)]
    (thf/apply-changes file
                       (cls/generate-relocate (-> (pcb/empty-changes nil)
                                                  (pcb/with-page-id (:id page))
                                                  (pcb/with-objects (:objects page)))
                                              (thi/id parent-label)
                                              0
                                              #{(thi/id label)}))))

(defn- constraints-attrs
  [changes]
  (into #{} (filter #{:constraints-h :constraints-v :fixed-scroll}) (changes-attrs changes)))

(defn- file-with-relocated-copy
  "A component with a copy dragged into a board; the relocation writes
  explicit default constraints on the copy while the main keeps nil."
  []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component :component1 :main-root :main-child
                                :child-params {:fills (ths/sample-fills-color :fill-color "#abcdef")})
      (tho/add-frame :board :x 300 :y 300 :width 200 :height 200)
      (thc/instantiate-component :component1 :copy-root)
      (relocate-into :copy-root :board)))

(t/deftest test-sync-keeps-default-constraints-of-relocated-copy
  (let [;; ==== Setup
        file         (file-with-relocated-copy)

        ;; ==== Action
        updated-file (update-fill file :main-child "#fabada")
        sync-changes (sync-file-changes updated-file)]

    ;; ==== Check
    (t/is (= :left (:constraints-h (ths/get-shape file :copy-root))))
    (t/is (nil? (:constraints-h (ths/get-shape file :main-root))))
    (t/is (contains? (changes-attrs sync-changes) :fills))
    (t/is (= #{} (constraints-attrs sync-changes)))))

(t/deftest test-no-sync-changes-for-nested-copy-with-default-constraints
  (let [;; ==== Setup
        file         (-> (file-with-relocated-copy)
                         (tho/add-frame :main2-root :x 600 :y 0 :width 300 :height 300)
                         (relocate-into :copy-root :main2-root)
                         (thc/make-component :component2 :main2-root)
                         (thc/instantiate-component :component2 :copy2-root))

        ;; ==== Action
        updated-file (move-shapes file [:main-root :main-child] (gpt/point 1 0))
        changes1     (sync-file-changes updated-file)
        file'        (thf/apply-changes updated-file changes1)
        changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                     nil
                                                     :components
                                                     (:id file')
                                                     (thi/id :component2)
                                                     (:id file')
                                                     {(:id file') file'}
                                                     (:id file'))]

    ;; ==== Check
    (t/is (= #{} (constraints-attrs changes1)))
    (t/is (empty? (:redo-changes changes2)))))

(t/deftest test-sync-constraints-changed-inside-main
  ;; An explicit constraint on the main is a real change and must sync.
  (let [;; ==== Setup
        file         (-> (thf/sample-file :file1)
                         (tho/add-frame :main-root :x 0 :y 0 :width 100 :height 100)
                         (tho/add-rect :main-child :parent-label :main-root :x 10 :y 10
                                       :width 10 :height 10)
                         (thc/make-component :component1 :main-root)
                         (thc/instantiate-component :component1 :copy-root
                                                    :children-labels [:copy-child]))
        page         (thf/current-page file)

        ;; ==== Action
        updated-file (thf/apply-changes
                      file
                      (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                  #{(thi/id :main-child)}
                                                  #(assoc % :constraints-h :right)
                                                  (:objects page)
                                                  {}))
        sync-changes (sync-file-changes updated-file)
        file'        (thf/apply-changes updated-file sync-changes)]

    ;; ==== Check
    (t/is (contains? (constraints-attrs sync-changes) :constraints-h))
    (t/is (= :right (:constraints-h (ths/get-shape file' :copy-child))))))

(defn- file-with-overridden-text-copy
  "A text component whose copy overrides the text, so its size differs
  from the main's. Main and copy have `grow-type`; `main-fn` changes the
  main text before it becomes a component. The copy is resized like the
  re-measure does it, without touching its geometry."
  ([grow-type]
   (file-with-overridden-text-copy grow-type identity))
  ([grow-type main-fn]
   (let [file (-> (thf/sample-file :file1)
                  (tho/add-frame-with-text :main-root :main-child "Label"
                                           :frame-params {:width 300 :height 300})
                  (update-shape-with :main-child
                                     #(-> (assoc % :grow-type grow-type)
                                          (as-> shape (gsh/transform-shape shape (ctm/change-size shape 50 20)))
                                          (gsh/move (gpt/point 20 20))
                                          (main-fn)))
                  (thc/make-component :component1 :main-root)
                  (thc/instantiate-component :component1 :copy-root {:children-labels [:copy-child]}))
         page (thf/current-page file)]
     (thf/apply-changes
      file
      (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                  #{(thi/id :copy-child)}
                                  #(-> %
                                       (assoc :touched #{:content-group :text-content-text})
                                       (assoc-in [:content :children 0 :children 0 :children 0 :text] "Override")
                                       (as-> shape (gsh/transform-shape shape (ctm/change-size shape
                                                                                               (* 2 (:width shape))
                                                                                               (* 1.5 (:height shape))))))
                                  (:objects page)
                                  {:ignore-touched true})))))

(defn- rotate
  [shape angle]
  (gsh/transform-shape shape (ctm/rotation-modifiers shape (gsh/shape->center shape) angle)))

(t/deftest test-no-sync-changes-for-size-of-overridden-auto-grow-text
  ;; The width of an auto-grow text comes from its content, so a copy with
  ;; an overridden text must not sync the main's width back.
  (let [;; ==== Setup
        file         (file-with-overridden-text-copy :auto-width)
        copy-child   (ths/get-shape file :copy-child)
        main-child   (ths/get-shape file :main-child)

        ;; ==== Action
        updated-file (move-shapes file [:main-root :main-child] (gpt/point 1 0))
        sync-changes (sync-file-changes updated-file)]

    ;; ==== Check
    (t/is (not= (:width main-child) (:width copy-child)))
    (t/is (= #{} (changes-attrs sync-changes)))
    (t/is (empty? (:redo-changes sync-changes)))))

(defn- geometry-consistent?
  "True when x, y, width and height of `shape` match its selrect and its
  first point."
  [{:keys [x y width height selrect points]}]
  (and (mth/close? x (:x selrect))
       (mth/close? y (:y selrect))
       (mth/close? width (:width selrect))
       (mth/close? height (:height selrect))
       (mth/close? x (:x (first points)))
       (mth/close? y (:y (first points)))))

(t/deftest test-sync-position-of-overridden-auto-grow-text
  ;; The copy keeps its own size but follows a move of the main text
  ;; inside its root, with a selrect and points that match its box.
  (let [;; ==== Setup
        file         (file-with-overridden-text-copy :auto-width)
        copy-child   (ths/get-shape file :copy-child)

        ;; ==== Action
        updated-file (move-shapes file [:main-child] (gpt/point 10 0))
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))
        copy-child'  (ths/get-shape file' :copy-child)]

    ;; ==== Check
    (t/is (mth/close? (+ (:x copy-child) 10) (:x copy-child')))
    (t/is (mth/close? (:width copy-child) (:width copy-child')))
    (t/is (mth/close? (:height copy-child) (:height copy-child')))
    (t/is (geometry-consistent? copy-child'))))

(t/deftest test-sync-position-of-overridden-text-resets-position-data
  ;; The copy's position-data belongs to its overridden content, so the
  ;; sync cannot move it. It must be reset to be measured again, or the
  ;; glyphs stay at the old place while the box moves.
  (let [;; ==== Setup
        file         (file-with-overridden-text-copy :auto-width)
        page         (thf/current-page file)
        copy-child   (ths/get-shape file :copy-child)
        file         (thf/apply-changes
                      file
                      (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                  #{(thi/id :copy-child)}
                                                  #(assoc % :position-data
                                                          [{:x (:x copy-child) :y (:y copy-child)
                                                            :width (:width copy-child) :height (:height copy-child)
                                                            :text "Override"
                                                            :fills [{:fill-color "#000000" :fill-opacity 1}]}])
                                                  (:objects page)
                                                  {:ignore-touched true}))

        ;; ==== Action
        updated-file (move-shapes file [:main-child] (gpt/point 10 0))
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))
        copy-child'  (ths/get-shape file' :copy-child)]

    ;; ==== Check
    (t/is (mth/close? (+ (:x copy-child) 10) (:x copy-child')))
    (t/is (nil? (:position-data copy-child')))
    (t/is (empty? (:redo-changes (sync-file-changes file'))))))

(t/deftest test-sync-width-of-overridden-auto-height-text
  ;; An :auto-height text takes its width from the box, not from the
  ;; content, so the main's width still syncs; only the height is its own.
  (let [;; ==== Setup
        file         (file-with-overridden-text-copy :auto-height)
        copy-child   (ths/get-shape file :copy-child)
        main-child   (ths/get-shape file :main-child)
        new-width    (* 3 (:width main-child))
        updated-file (update-shape-with file :main-child
                                        #(gsh/transform-shape % (ctm/change-size % new-width (* 2 (:height %)))))

        ;; ==== Action
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))
        copy-child'  (ths/get-shape file' :copy-child)]

    ;; ==== Check
    (t/is (not (mth/close? (:height main-child) (:height copy-child))))
    (t/is (mth/close? new-width (:width copy-child')))
    (t/is (mth/close? (:height copy-child) (:height copy-child')))
    (t/is (geometry-consistent? copy-child'))))

(t/deftest test-sync-grow-type-change-of-overridden-auto-grow-text
  ;; The grow type syncs in the same pass as the size, so the copy keeps
  ;; only the axes its new grow type sets: the main's width reaches it.
  (let [;; ==== Setup
        file         (file-with-overridden-text-copy :auto-width)
        copy-child   (ths/get-shape file :copy-child)
        main-child   (ths/get-shape file :main-child)
        new-width    (* 3 (:width main-child))
        updated-file (update-shape-with file :main-child
                                        #(-> (assoc % :grow-type :auto-height)
                                             (as-> shape (gsh/transform-shape shape (ctm/change-size shape new-width nil)))))

        ;; ==== Action
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))
        copy-child'  (ths/get-shape file' :copy-child)]

    ;; ==== Check
    (t/is (= :auto-height (:grow-type copy-child')))
    (t/is (mth/close? new-width (:width copy-child')))
    (t/is (mth/close? (:height copy-child) (:height copy-child')))
    (t/is (empty? (:redo-changes (sync-file-changes file'))))))

(t/deftest test-no-sync-changes-for-rotated-overridden-auto-grow-text
  ;; Keeping the copy's own size must not change the rotation matrices of
  ;; a rotated text, so a position-only move produces no sync changes.
  (let [;; ==== Setup
        file         (file-with-overridden-text-copy :auto-width #(rotate % 30))

        ;; ==== Action
        updated-file (move-shapes file [:main-root :main-child] (gpt/point 1 0))
        sync-changes (sync-file-changes updated-file)]

    ;; ==== Check
    (t/is (= #{} (changes-attrs sync-changes)))))

(t/deftest test-sync-position-of-rotated-overridden-auto-grow-text
  ;; A rotated copy follows a move of the main text and keeps its own
  ;; size and its rotation.
  (let [;; ==== Setup
        file         (file-with-overridden-text-copy :auto-width #(rotate % 30))
        copy-child   (ths/get-shape file :copy-child)

        ;; ==== Action
        updated-file (move-shapes file [:main-child] (gpt/point 10 0))
        file'        (thf/apply-changes updated-file (sync-file-changes updated-file))
        copy-child'  (ths/get-shape file' :copy-child)]

    ;; ==== Check
    (t/is (mth/close? (+ (:x (first (:points copy-child))) 10)
                      (:x (first (:points copy-child')))))
    (t/is (mth/close? (:width copy-child) (:width copy-child')))
    (t/is (mth/close? (:height copy-child) (:height copy-child')))
    (t/is (mth/close? 30 (:rotation copy-child')))
    (t/is (empty? (:redo-changes (sync-file-changes file'))))))

(t/deftest test-sync-size-of-overridden-fixed-text
  ;; A fixed text has no derived size, so the main's size still syncs.
  (let [;; ==== Setup
        file         (file-with-overridden-text-copy :fixed)
        updated-file (move-shapes file [:main-root :main-child] (gpt/point 1 0))
        sync-changes (sync-file-changes updated-file)]

    ;; ==== Check
    (t/is (contains? (changes-attrs sync-changes) :width))))

(t/deftest test-sync-content-of-overridden-auto-grow-text
  ;; Skipping the derived size must not stop the main's style changes from
  ;; reaching a copy that overrides the text.
  (let [;; ==== Setup
        file         (file-with-overridden-text-copy :auto-width)
        page         (thf/current-page file)
        updated-file (thf/apply-changes
                      file
                      (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                  #{(thi/id :main-child)}
                                                  #(assoc-in % [:content :children 0 :children 0 :children 0 :font-size] "32")
                                                  (:objects page)
                                                  {}))

        ;; ==== Action
        sync-changes (sync-file-changes updated-file)
        file'        (thf/apply-changes updated-file sync-changes)
        line         (get-in (ths/get-shape file' :copy-child) [:content :children 0 :children 0 :children 0])]

    ;; ==== Check
    (t/is (contains? (changes-attrs sync-changes) :content))
    (t/is (not (contains? (changes-attrs sync-changes) :width)))
    (t/is (= "32" (:font-size line)))
    (t/is (= "Override" (:text line)))))

(t/deftest test-sync-keeps-fixed-scroll-default
  ;; A missing :fixed-scroll and an explicit false are the same value; the
  ;; sync must not write an operation for that difference.
  (let [;; ==== Setup
        file         (-> (thf/sample-file :file1)
                         (tho/add-frame :main-root :x 0 :y 0 :width 100 :height 100)
                         (tho/add-rect :main-child :parent-label :main-root :x 10 :y 10
                                       :width 10 :height 10)
                         (thc/make-component :component1 :main-root)
                         (thc/instantiate-component :component1 :copy-root
                                                    :children-labels [:copy-child]))

        ;; ==== Action
        updated-file (ths/update-shape file :main-root :fixed-scroll false)
        sync-changes (sync-file-changes updated-file)]

    ;; ==== Check
    (t/is (false? (:fixed-scroll (ths/get-shape updated-file :main-root))))
    (t/is (nil? (:fixed-scroll (ths/get-shape updated-file :copy-root))))
    (t/is (empty? (:redo-changes sync-changes)))
    (t/is (= #{} (constraints-attrs sync-changes)))))

(t/deftest test-sync-fixed-scroll-changed-inside-main
  ;; An explicit :fixed-scroll on the main is a real change and must sync.
  (let [;; ==== Setup
        file         (-> (thf/sample-file :file1)
                         (tho/add-frame :main-root :x 0 :y 0 :width 100 :height 100)
                         (tho/add-rect :main-child :parent-label :main-root :x 10 :y 10
                                       :width 10 :height 10)
                         (thc/make-component :component1 :main-root)
                         (thc/instantiate-component :component1 :copy-root
                                                    :children-labels [:copy-child]))

        ;; ==== Action
        updated-file (ths/update-shape file :main-root :fixed-scroll true)
        sync-changes (sync-file-changes updated-file)
        file'        (thf/apply-changes updated-file sync-changes)]

    ;; ==== Check
    (t/is (contains? (constraints-attrs sync-changes) :fixed-scroll))
    (t/is (true? (:fixed-scroll (ths/get-shape file' :copy-root))))))
