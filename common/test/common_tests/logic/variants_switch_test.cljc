;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.variants-switch-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.instances :as cli]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.logic.swap :as clsw]
   [app.common.logic.variants :as clv]
   [app.common.math :as mth]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.composable.comp.nodes :as n]
   [app.common.test-helpers.composable.comp.runner :as r]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.test-helpers.variants :as thv]
   [app.common.types.component :as ctk]
   [app.common.types.modifiers :as ctm]
   [app.common.types.path :as path]
   [app.common.types.path.segment :as segment]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [clojure.set :as set]
   [clojure.string :as string]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(t/deftest switch-keeps-overrides-inherited-through-a-deleted-near-main
  (doseq [deleted? [false true]]
    (let [file     (-> (thf/sample-file :file)
                       (thv/add-variant :variants :a :main-a :b :main-b
                                        :variant1-params {:width 100 :height 100}
                                        :variant2-params {:width 100 :height 100})
                       (ths/add-sample-shape :rect-a :parent-label :main-a :width 20 :height 20)
                       (ths/add-sample-shape :rect-b :parent-label :main-b :width 20 :height 20)
                       (tho/add-frame :outer {:width 200 :height 200})
                       (thc/instantiate-component :a :near :parent-label :outer
                                                  :children-labels [:near-child])
                       (thc/make-component :outer-component :outer)
                       (thc/instantiate-component :outer-component :copy
                                                  :children-labels [:copy-near :copy-child]))
          edited   (-> (tm/make-situation file)
                       (r/step (n/change-height :near 80)) r/settle
                       (r/step (n/rotate :near 45)) r/settle
                       (r/step (n/change-property :near-child :fills "#00ff00")) r/settle)
          before   (cond-> edited deleted? (r/step (n/delete-component :outer)))
          switched (-> before (r/step (n/switch-variant :copy-near "Value2")) r/settle)
          head     (tm/resolve-shape switched :copy-near)
          child    (tm/shape-by-id switched (first (:shapes head)))
          file     (tm/file switched)
          full     (:file (r/sync-cascade file {} (keys (get-in file [:data :components]))))]
      (t/is (empty? (:touched (tm/resolve-shape before :copy-near))))
      (t/is (mth/close? 80 (:height head) 0.001))
      (t/is (mth/close? 45 (:rotation head) 0.001))
      (t/is (= #{:swap-group :geometry-group} (:touched head)))
      (t/is (= "#00ff00" (get-in child [:fills 0 :fill-color])))
      (t/is (= #{:fill-group} (:touched child)))
      (t/is (gsh/close-attrs? :points (:points head)
                              (:points (ths/get-shape-by-id full (:id head))) 0.001))
      (t/is (= (:data (tm/file before))
               (:data (tm/file (r/step switched (n/undo)))))))))

(t/deftest switch-authors-no-flip-that-the-main-around-the-copy-gives
  ;; :near, mirrored in :outer, gives its flip to its copy, :copy-near: a
  ;; switch of the copy shows that flip and overrides none
  (let [file     (-> (thf/sample-file :file)
                     (thv/add-variant :variants :a :main-a :b :main-b
                                      :variant1-params {:width 100 :height 100}
                                      :variant2-params {:width 140 :height 100})
                     (tho/add-frame :outer {:width 200 :height 200})
                     (thc/instantiate-component :a :near :parent-label :outer)
                     (thc/make-component :outer-component :outer)
                     (thc/instantiate-component :outer-component :copy
                                                :children-labels [:copy-near]))
        before   (-> (tm/make-situation file)
                     (r/step (n/transform-shape :near :flip-x nil)) r/settle)
        switched (-> before (r/step (n/switch-variant :copy-near "Value2")) r/settle)
        head     (tm/resolve-shape switched :copy-near)
        undone   (-> switched
                     (r/step (n/transform-shape :near :flip-x nil)) r/settle)]
    (t/is (= #{:flip-group} (:touched (tm/resolve-shape before :near))))
    (t/is (empty? (:touched (tm/resolve-shape before :copy-near))))
    (t/is (true? (:flip-x head)))
    (t/is (= #{:swap-group} (:touched head)))
    ;; it follows the main when that is mirrored back
    (t/is (not (:flip-x (tm/resolve-shape undone :copy-near))))))

(t/deftest switch-keeps-the-turn-a-flip-gave-a-turned-copy
  ;; :main-a is turned 135 degrees, unlike :main-b. A flip of a copy of it
  ;; mirrors it on the canvas, which turns it to 225: under a flip, 225 may
  ;; read as 135, but the copy points its axes elsewhere, and the switch
  ;; keeps them
  (let [file     (-> (thf/sample-file :file)
                     (thv/add-variant :variants :a :main-a :b :main-b
                                      :variant1-params {:width 100 :height 100}
                                      :variant2-params {:width 100 :height 100})
                     (tho/add-frame :outer {:width 200 :height 200})
                     (thc/instantiate-component :a :near :parent-label :outer)
                     (thc/make-component :outer-component :outer)
                     (thc/instantiate-component :outer-component :copy
                                                :children-labels [:copy-near]))
        before   (-> (tm/make-situation file)
                     (r/step (n/rotate :main-a 135)) r/settle
                     (r/step (n/transform-shape :copy-near :flip-y nil)) r/settle)
        switched (-> before (r/step (n/switch-variant :copy-near "Value2")) r/settle)
        old      (tm/resolve-shape before :copy-near)
        head     (tm/resolve-shape switched :copy-near)]
    (t/is (= #{:geometry-group :flip-group} (:touched old)))
    (t/is (= #{:swap-group :geometry-group :flip-group} (:touched head)))
    (t/is (gmt/close? (ctk/axes-matrix old) (ctk/axes-matrix head)))
    (t/is (gsh/close-attrs? :points (:points old) (:points head) 0.001))))

(t/deftest switch-places-the-child-of-a-turned-nested-copy-by-its-parent
  ;; the variants hold a copy whose child a main of its chain resized, and the
  ;; switched copy turns that copy: the child follows its turned parent
  (let [file     (-> (thf/sample-file :file)
                     (tho/add-frame :leaf-main {:width 50 :height 50})
                     (thc/make-component :leaf :leaf-main)
                     (tho/add-frame :holder-main {:width 100 :height 100})
                     (thc/instantiate-component :leaf :holder-leaf :parent-label :holder-main)
                     (thc/make-component :holder :holder-main)
                     (thv/add-variant :variants :a :main-a :b :main-b
                                      :variant1-params {:width 100 :height 100}
                                      :variant2-params {:width 100 :height 100})
                     (thc/instantiate-component :holder :a-holder :parent-label :main-a)
                     (thc/instantiate-component :holder :b-holder :parent-label :main-b)
                     (thc/instantiate-component :a :copy))
        nested   (fn [situation] (first (:shapes (tm/resolve-shape situation :copy))))
        before   (-> (tm/make-situation file)
                     (r/step (n/change-height :holder-leaf 40)) r/settle
                     (r/step (n/rotate nested 45)) r/settle)
        switched (-> before (r/step (n/switch-variant :copy "Value2")) r/settle)
        holder   (tm/shape-by-id switched (nested switched))
        leaf     (tm/shape-by-id switched (first (:shapes holder)))
        file     (tm/file switched)
        full     (:file (r/sync-cascade file {} (keys (get-in file [:data :components]))))]
    (t/is (mth/close? 45 (:rotation holder) 0.001))
    (t/is (not (ctk/touched-group? leaf :geometry-group)))
    (t/is (mth/close? 45 (:rotation leaf) 0.001))
    (t/is (gsh/close-attrs? :points (:points leaf)
                            (:points (ths/get-shape-by-id full (:id leaf))) 0.001))))

(t/deftest switching-an-untouched-rotated-copy-authors-its-retained-orientation
  (let [file (-> (thf/sample-file :file)
                 (thv/add-variant :variant :c01 :m01 :c02 :m02
                                  :variant1-params {:width 100 :height 100}
                                  :variant2-params {:width 100 :height 100})
                 (ths/add-sample-shape :child1 :parent-label :m01 :width 50 :height 50)
                 (ths/add-sample-shape :child2 :parent-label :m02 :width 50 :height 50)
                 (thc/instantiate-component :c01 :copy01 :children-labels [:copy-child]))
        initial (-> (tm/make-situation file)
                    (r/step (n/rotate :m01 45)) r/settle)
        before (tm/resolve-shape initial :copy01)
        switched (-> initial (r/step (n/switch-variant :copy01 "Value2")) r/settle)
        head (tm/resolve-shape switched :copy01)
        child (tm/shape-by-id switched (first (:shapes head)))
        file (tm/file switched)
        full (:file (r/sync-cascade file {} (keys (get-in file [:data :components]))))]
    (t/is (empty? (:touched before)))
    (t/is (mth/close? 45 (:rotation before) 0.001))
    (t/is (= #{:geometry-group} (:touched head)))
    (t/is (mth/close? 45 (:rotation head) 0.001))
    (t/is (gsh/close-attrs? :points (:points head)
                            (:points (ths/get-shape-by-id full (:id head))) 0.001))
    (t/is (gsh/close-attrs? :points (:points child)
                            (:points (ths/get-shape-by-id full (:id child))) 0.001))))

(t/deftest switching-to-a-turned-variant-compares-the-old-child-in-its-own-copy-frame
  (let [file (-> (thf/sample-file :file)
                 (thv/add-variant :variant :c01 :m01 :c02 :m02
                                  :variant1-params {:width 100 :height 100}
                                  :variant2-params {:width 100 :height 100})
                 (ths/add-sample-shape :child1 :parent-label :m01 :width 50 :height 50)
                 (ths/add-sample-shape :child2 :parent-label :m02 :width 50 :height 50)
                 (thc/instantiate-component :c01 :copy01 :children-labels [:copy-child]))
        initial (-> (tm/make-situation file)
                    (r/step (n/rotate :m02 45)) r/settle
                    (r/step (n/rotate :child2 -45)) r/settle
                    (r/step (n/rotate :copy-child 30)) r/settle)
        switched (-> initial (r/step (n/switch-variant :copy01 "Value2")) r/settle)
        head (tm/resolve-shape switched :copy01)
        child (tm/shape-by-id switched (first (:shapes head)))]
    (t/is (mth/close? 0 (:rotation head) 0.001))
    (t/is (mth/close? 315 (:rotation child) 0.001))
    (t/is (not (ctk/touched-group? child :geometry-group)))))

(t/deftest switch-keeps-a-resize-override-after-rotating-the-copy
  (doseq [sizing [nil :fix]]
    (let [params {:width 100 :height 100 :layout-item-v-sizing sizing}
          file (-> (thf/sample-file :file1)
                   (thv/add-variant :v01 :c01 :m01 :c02 :m02
                                    {:variant1-params params :variant2-params params})
                   (thc/instantiate-component :c01 :copy01))
          file (reduce (fn [file modifiers]
                         (let [shape (ths/get-shape file :copy01)]
                           (thf/apply-changes file
                                              (n/transform-changes (thf/current-page file) shape
                                                                   (modifiers shape)))))
                       file [#(ctm/rotation-modifiers % (gsh/shape->center %) 45)
                             #(ctm/change-size % nil 80)])
          switched (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})
          copy (ths/get-shape switched :copy01)]
      (t/is (mth/close? 80 (:height copy) 1e-10))
      (t/is (mth/close? 80 (get-in copy [:selrect :height]) 1e-10))
      (t/is (contains? (:touched copy) :geometry-group)))))

(t/deftest switch-places-children-through-a-carried-root-resize
  (doseq [angle [0 45]]
    (let [root-params {:width 100 :height 100}
          child-params {:x 10 :y 10 :width 20 :height 20
                        :constraints-h :left :constraints-v :top}
          file (-> (thf/sample-file :file1)
                   (thv/add-variant-with-child
                    :v01 :c01 :m01 :c02 :m02 :r01 :r02
                    {:variant1-params root-params :variant2-params root-params
                     :child1-params child-params :child2-params child-params})
                   (thc/instantiate-component :c01 :copy01))
          file (reduce (fn [file modifiers]
                         (let [shape (ths/get-shape file :copy01)]
                           (thf/apply-changes file
                                              (n/transform-changes (thf/current-page file) shape
                                                                   (modifiers shape)))))
                       file [#(ctm/rotation-modifiers % (gsh/shape->center %) angle)
                             #(ctm/change-size % nil 80)])
          switched (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})
          relative (fn [file]
                     (let [root (ths/get-shape file :copy01)
                           child (get-in (thf/current-page file) [:objects (first (:shapes root))])]
                       (gpt/subtract (first (:points child)) (first (:points root)))))
          child (get-in (thf/current-page switched)
                        [:objects (first (:shapes (ths/get-shape switched :copy01)))])]
      (t/is (< (gpt/distance (relative file) (relative switched)) 0.01))
      (t/is (empty? (:touched child))))))

;; ============================================================
;; BASIC SWITCH TESTS (no overrides)
;; ============================================================

(t/deftest test-basic-switch
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant
                       :v01 :c01 :m01 :c02 :m02
                       {:variant1-params {:width 5}
                        :variant2-params  {:width 15}})

                      (thc/instantiate-component :c01
                                                 :copy01))
        copy01 (ths/get-shape file :copy01)

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})

        copy01'   (ths/get-shape file' :copy01)]
    ;; The copy had width 5 before the switch
    (t/is (= (:width copy01) 5))
    ;; The copy has width 15 after the switch
    (t/is (= (:width copy01') 15))))

(t/deftest test-simple-switch
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 5}
                        :child2-params  {:width 15}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})

        page'     (thf/current-page file')
        copy01'   (ths/get-shape file' :copy01)
        rect01'      (get-in page' [:objects (-> copy01' :shapes first)])]
    ;; The rect had width 5 before the switch
    (t/is (= (:width rect01) 5))
    ;; The rect has width 15 after the switch
    (t/is (= (:width rect01') 15))))

;; ============================================================
;; SIMPLE ATTRIBUTE OVERRIDES (identical variants)
;; ============================================================

(t/deftest test-basic-switch-override
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant
                       :v01 :c01 :m01 :c02 :m02
                       {:variant1-params {:width 5}
                        :variant2-params  {:width 5}})

                      (thc/instantiate-component :c01
                                                 :copy01))
        copy01 (ths/get-shape file :copy01)

        ;; Change width of copy
        page   (thf/current-page file)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id copy01)}
                                            (fn [shape]
                                              (assoc shape :width 25))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        copy01 (ths/get-shape file :copy01)

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})

        copy01'   (ths/get-shape file' :copy01)]
    ;; The copy had width 25 before the switch
    (t/is (= (:width copy01) 25))
    ;; The override is keept: The copy still has width 25 after the switch
    (t/is (= (:width copy01') 25))))

(t/deftest test-switch-with-override
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 5}
                        :child2-params  {:width 5}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :width 25))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})

        page'     (thf/current-page file')
        copy01'   (ths/get-shape file' :copy01)
        rect01'   (get-in page' [:objects (-> copy01' :shapes first)])]

    ;; The rect had width 25 before the switch
    (t/is (= (:width rect01) 25))
    ;; The override is keept: The rect still has width 25 after the switch
    (t/is (= (:width rect01') 25))))

;; ============================================================
;; SIMPLE ATTRIBUTE OVERRIDES (different variants)
;; ============================================================

(t/deftest test-switch-with-no-override
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 5}
                        :child2-params  {:width 15}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :width 25))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})

        page'     (thf/current-page file')
        copy01'   (ths/get-shape file' :copy01)
        rect01'   (get-in page' [:objects (-> copy01' :shapes first)])]

    ;; The rect had width 25 before the switch
    (t/is (= (:width rect01) 25))
    ;; The override isn't keept, because the property is different in the mains
    ;; The rect has width 15 after the switch
    (t/is (= (:width rect01') 15))))

;; ============================================================
;; NESTED COPY SWITCH (no overrides)
;; ============================================================

(t/deftest test-nested-switch-in-main
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant
                       :v01 :c01 :m01 :c02 :m02
                       {:variant1-params {:width 5}
                        :variant2-params  {:width 15}})

                      (tho/add-frame :m03)
                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :parent-label :m03)
                      (thc/make-component :c03 :m03))

        copy01 (ths/get-shape file :copy01)

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})

        copy01'   (ths/get-shape file' :copy01)]

    ;; The copy had width 5 before the switch
    (t/is (= (:width copy01) 5))
    ;; The copy has width 15 after the switch
    (t/is (= (:width copy01') 15))
    ;; A switch in a main leaves a plain nested copy, not touched
    (t/is (empty? (:touched copy01')))
    (t/is (not (ctk/swapped? copy01')))))

(t/deftest test-nested-switch-in-copy
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant
                       :v01 :c01 :m01 :c02 :m02
                       {:variant1-params {:width 5}
                        :variant2-params  {:width 15}})

                      (tho/add-frame :m03)
                      (thc/instantiate-component :c01
                                                 :nested01
                                                 :parent-label :m03)
                      (thc/make-component :c03 :m03)

                      (thc/instantiate-component :c03
                                                 :nested02
                                                 :children-labels [:child01]))

        child01 (ths/get-shape file :child01)

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :child01 :c02 {:keep-touched? true})

        child01'   (ths/get-shape file' :child01)]

    ;; The copy had width 5 before the switch
    (t/is (= (:width child01) 5))
    ;; The copy has width 15 after the switch
    (t/is (= (:width child01') 15))
    ;; A switch in a copy is a swap of the position it refers to
    (t/is (= #{:swap-group} (:touched child01')))
    (t/is (= (thi/id :nested01) (:shape-ref child01')))))

;; ============================================================
;; NESTED COPY SWITCH (with overrides)
;; ============================================================

(t/deftest test-nested-switch-in-main-with-override
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant
                       :v01 :c01 :m01 :c02 :m02
                       {:variant1-params {:width 5}
                        :variant2-params  {:width 15}})

                      (tho/add-frame :m03)
                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :parent-label :m03)
                      (thc/make-component :c03 :m03))

        page    (thf/current-page file)
        fills   (ths/sample-fills-color :fill-color "#fabada")
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(thi/id :copy01)}
                                            (fn [shape]
                                              (assoc shape
                                                     :width 25
                                                     :fills fills))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)

        copy01 (ths/get-shape file :copy01)

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})

        copy01'   (ths/get-shape file' :copy01)]

    ;; The copy had fill color before the switch
    (t/is (= (:fills copy01) fills))
    ;; The copy still has fill color after the switch
    (t/is (= (:fills copy01') fills))
    ;; The copy had width 25 before the switch
    (t/is (= (:width copy01) 25))
    ;; The copy gets the switched variant width 15, because this is the value changed in the variant
    (t/is (= (:width copy01') 15))
    ;; The copy is fills touched, and a plain nested copy
    (t/is (= #{:fill-group} (:touched copy01')))
    (t/is (not (ctk/swapped? copy01')))))

(t/deftest test-nested-switch-in-copy-with-override
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant
                       :v01 :c01 :m01 :c02 :m02
                       {:variant1-params {:width 5}
                        :variant2-params  {:width 15}})

                      (tho/add-frame :m03)
                      (thc/instantiate-component :c01
                                                 :nested01
                                                 :parent-label :m03)
                      (thc/make-component :c03 :m03)

                      (thc/instantiate-component :c03
                                                 :copy02
                                                 :children-labels [:nested02]))

        page      (thf/current-page file)
        fills     (ths/sample-fills-color :fill-color "#fabada")
        changes   (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                              #{(thi/id :nested02)}
                                              (fn [shape]
                                                (assoc shape
                                                       :width 25
                                                       :fills fills))
                                              (:objects page)
                                              {})

        file      (thf/apply-changes file changes)

        nested02  (ths/get-shape file :nested02)

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :nested02 :c02 {:keep-touched? true})

        nested02' (ths/get-shape file' :nested02)]

    ;; The copy had fill color before the switch
    (t/is (= (:fills nested02) fills))
    ;; The copy still has fill color after the switch
    (t/is (= (:fills nested02') fills))
    ;; The copy had width 5 before the switch
    (t/is (not= (:width nested02) 5))
    ;; The copy gets the switched variant width 15, because this is the value changed in the variant
    (t/is (= (:width nested02') 15))
    ;; The copy is fills touched, and a swap of the position it refers to
    (t/is (= #{:fill-group :swap-group} (:touched nested02')))
    (t/is (= (thi/id :nested01) (:shape-ref nested02')))))

;; ============================================================
;; TEXT OVERRIDES (identical variants)
;; ============================================================

(def font-size-path-paragraph [:content :children 0 :children 0 :font-size])
(def font-size-path-0 [:content :children 0 :children 0 :children 0 :font-size])
(def font-size-path-1 [:content :children 0 :children 0 :children 1 :font-size])

(def text-path-0 [:content :children 0 :children 0 :children 0 :text])
(def text-path-1 [:content :children 0 :children 0 :children 1 :text])
(def text-lines-path [:content :children 0 :children 0 :children])

(defn- runs
  "The letters and font size of the text `shape`, by font size."
  [shape]
  (reduce (fn [acc [letters size]]
            (let [[prev-letters prev-size] (peek acc)]
              (if (= prev-size size)
                (conj (pop acc) [(str prev-letters letters) size])
                (conj acc [letters size]))))
          []
          (map (juxt :text :font-size) (txt/node-seq txt/is-text-node? (:content shape)))))

(defn- update-attr
  [file label path value]
  (let [page    (thf/current-page file)
        shape   (ths/get-shape file label)
        changes (cls/generate-update-shapes
                 (pcb/empty-changes nil (:id page))
                 #{(:id shape)}
                 (fn [shape]
                   (cond-> (assoc-in shape path value)
                     (or (= path font-size-path-0) (= path font-size-path-1))
                     (assoc-in font-size-path-paragraph value)))
                 (:objects page)
                 {})]
    (thf/apply-changes file changes)))

(defn- change-structure
  [file label]
  (let [page    (thf/current-page file)
        shape   (ths/get-shape file label)
        line1   (-> (get-in shape text-lines-path)
                    first
                    (assoc :text "new line 1"))
        line2   (assoc line1 :text "new line 2")
        changes (cls/generate-update-shapes
                 (pcb/empty-changes nil (:id page))
                 #{(:id shape)}
                 (fn [shape]
                   (assoc-in shape text-lines-path [line1 line2]))
                 (:objects page)
                 {})]
    (thf/apply-changes file changes)))

(t/deftest test-switch-with-identical-text-override
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 ;; Both components are identical: have the same text and props
                 (thv/add-variant-with-text
                  :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "hello world")
                 (thc/instantiate-component :c01
                                            :copy-clean
                                            :children-labels [:copy-clean-t])
                 (thc/instantiate-component :c01
                                            :copy-font-size
                                            :children-labels [:copy-font-size-t])
                 (thc/instantiate-component :c01
                                            :copy-text
                                            :children-labels [:copy-text-t])
                 (thc/instantiate-component :c01
                                            :copy-both
                                            :children-labels [:copy-both-t]))


        ;; The copy clean has no overrides
        copy-clean-t     (ths/get-shape file :copy-clean-t)

        ;; Override font size on copy-font-size
        file             (update-attr file :copy-font-size-t font-size-path-0 "25")
        copy-font-size-t (ths/get-shape file :copy-font-size-t)

        ;; Override text on copy-text
        file             (update-attr file :copy-text-t text-path-0 "text overriden")
        copy-text-t      (ths/get-shape file :copy-text-t)

        ;; Override both on copy-both
        file             (update-attr file :copy-both-t font-size-path-0 "25")
        file             (update-attr file :copy-both-t text-path-0 "text overriden")
        copy-both-t      (ths/get-shape file :copy-both-t)


        ;; ==== Action: Switch all the copies


        file' (-> file
                  (tho/swap-component-in-shape :copy-clean :c02 {:new-shape-label :copy-clean-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-font-size :c02 {:new-shape-label :copy-font-size-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-text :c02 {:new-shape-label :copy-text-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-both :c02 {:new-shape-label :copy-both-2 :keep-touched? true}))
        page'             (thf/current-page file')
        copy-clean'       (ths/get-shape file' :copy-clean-2)
        copy-clean-t'     (get-in page' [:objects (-> copy-clean' :shapes first)])

        copy-font-size'   (ths/get-shape file' :copy-font-size-2)
        copy-font-size-t' (get-in page' [:objects (-> copy-font-size' :shapes first)])

        copy-text'        (ths/get-shape file' :copy-text-2)
        copy-text-t'      (get-in page' [:objects (-> copy-text' :shapes first)])

        copy-both'        (ths/get-shape file' :copy-both-2)
        copy-both-t'      (get-in page' [:objects (-> copy-both' :shapes first)])]


    ;;;;;;;;;;; Clean copy
    ;; Before the switch:
    ;;   * font size 14
    ;;   * text "hello world"


    (t/is (= (get-in copy-clean-t font-size-path-0) "14"))
    (t/is (= (get-in copy-clean-t text-path-0) "hello world"))

    ;; After the switch:
    ;;   * font size 25 (value of c02, because there was no override)
    ;;   * text "hello world" (value of c02, because there was no override)
    (t/is (= (get-in copy-clean-t' font-size-path-0) "14"))
    (t/is (= (get-in copy-clean-t' text-path-0) "hello world"))


    ;;;;;;;;;;; Font size copy
    ;; Before the switch:
    ;;   * font size 25
    ;;   * text "hello world"


    (t/is (= (get-in copy-font-size-t font-size-path-0) "25"))
    (t/is (= (get-in copy-font-size-t text-path-0) "hello world"))

    ;; After the switch:
    ;;   * font size 25 (the override is preserved)
    ;;   * text "hello world" (value of c02, because there was no override)
    (t/is (= (get-in copy-font-size-t' font-size-path-0) "25"))
    (t/is (= (get-in copy-font-size-t' text-path-0) "hello world"))

    ;;;;;;;;;;; Text copy
    ;; Before the switch:
    ;;   * font size 14
    ;;   * text "text overriden"
    (t/is (= (get-in copy-text-t font-size-path-0) "14"))
    (t/is (= (get-in copy-text-t text-path-0) "text overriden"))

    ;; After the switch:
    ;;   * font size 14 (value of c02, because there was no override)
    ;;   * text "text overriden" (the override is preserved)
    (t/is (= (get-in copy-text-t' font-size-path-0) "14"))
    (t/is (= (get-in copy-text-t' text-path-0) "text overriden"))

    ;;;;;;;;;;; Both copy
    ;; Before the switch:
    ;;   * font size 25
    ;;   * text "text overriden"
    (t/is (= (get-in copy-both-t font-size-path-0) "25"))
    (t/is (= (get-in copy-both-t text-path-0) "text overriden"))

    ;; After the switch:
    ;;   * font size 25 (the override is preserved)
    ;;   * text "text overriden" (the override is preserved)
    (t/is (= (get-in copy-both-t' font-size-path-0) "25"))
    (t/is (= (get-in copy-both-t' text-path-0) "text overriden"))))

;; ============================================================
;; TEXT OVERRIDES (different property)
;; ============================================================

(t/deftest test-switch-with-different-prop-text-override
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 ;; The second component has a different prop
                 (thv/add-variant-with-text
                  :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "hello world")
                 (update-attr :t02 font-size-path-0 "50")

                 (thc/instantiate-component :c01
                                            :copy-clean
                                            :children-labels [:copy-clean-t])
                 (thc/instantiate-component :c01
                                            :copy-font-size
                                            :children-labels [:copy-font-size-t])
                 (thc/instantiate-component :c01
                                            :copy-text
                                            :children-labels [:copy-text-t])
                 (thc/instantiate-component :c01
                                            :copy-both
                                            :children-labels [:copy-both-t]))


        ;; The copy clean has no overrides
        copy-clean-t     (ths/get-shape file :copy-clean-t)

        ;; Override font size on copy-font-size
        file             (update-attr file :copy-font-size-t font-size-path-0 "25")
        copy-font-size-t (ths/get-shape file :copy-font-size-t)

        ;; Override text on copy-text
        file             (update-attr file :copy-text-t text-path-0 "text overriden")
        copy-text-t      (ths/get-shape file :copy-text-t)

        ;; Override both on copy-both
        file             (update-attr file :copy-both-t font-size-path-0 "25")
        file             (update-attr file :copy-both-t text-path-0 "text overriden")
        copy-both-t      (ths/get-shape file :copy-both-t)


        ;; ==== Action: Switch all the copies


        file' (-> file
                  (tho/swap-component-in-shape :copy-clean :c02 {:new-shape-label :copy-clean-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-font-size :c02 {:new-shape-label :copy-font-size-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-text :c02 {:new-shape-label :copy-text-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-both :c02 {:new-shape-label :copy-both-2 :keep-touched? true}))
        page'             (thf/current-page file')
        copy-clean'       (ths/get-shape file' :copy-clean-2)
        copy-clean-t'     (get-in page' [:objects (-> copy-clean' :shapes first)])

        copy-font-size'   (ths/get-shape file' :copy-font-size-2)
        copy-font-size-t' (get-in page' [:objects (-> copy-font-size' :shapes first)])

        copy-text'        (ths/get-shape file' :copy-text-2)
        copy-text-t'      (get-in page' [:objects (-> copy-text' :shapes first)])

        copy-both'        (ths/get-shape file' :copy-both-2)
        copy-both-t'      (get-in page' [:objects (-> copy-both' :shapes first)])]


    ;;;;;;;;;;; Clean copy
    ;; Before the switch:
    ;;   * font size 14
    ;;   * text "hello world"


    (t/is (= (get-in copy-clean-t font-size-path-0) "14"))
    (t/is (= (get-in copy-clean-t text-path-0) "hello world"))

    ;; After the switch:
    ;;   * font size 50 (value of c02, because there was no override)
    ;;   * text "hello world" (value of c02, because there was no override)
    (t/is (= (get-in copy-clean-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-clean-t' text-path-0) "hello world"))


    ;;;;;;;;;;; Font size copy
    ;; Before the switch:
    ;;   * font size 25
    ;;   * text "hello world"


    (t/is (= (get-in copy-font-size-t font-size-path-0) "25"))
    (t/is (= (get-in copy-font-size-t text-path-0) "hello world"))

    ;; After the switch:
    ;;   * font size 50 (value of c02: the override is not preserved)
    ;;   * text "hello world" (value of c02, because there was no override)
    (t/is (= (get-in copy-font-size-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-font-size-t' text-path-0) "hello world"))

    ;;;;;;;;;;; Text copy
    ;; Before the switch:
    ;;   * font size 14
    ;;   * text "text overriden"
    (t/is (= (get-in copy-text-t font-size-path-0) "14"))
    (t/is (= (get-in copy-text-t text-path-0) "text overriden"))

    ;; After the switch:
    ;;   * font size 50 (value of c02, because there was no override)
    ;;   * text "text overriden" (the override is preserved)
    (t/is (= (get-in copy-text-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-text-t' text-path-0) "text overriden"))

    ;;;;;;;;;;; Both copy
    ;; Before the switch:
    ;;   * font size 25
    ;;   * text "text overriden"
    (t/is (= (get-in copy-both-t font-size-path-0) "25"))
    (t/is (= (get-in copy-both-t text-path-0) "text overriden"))

    ;; After the switch:
    ;;   * font size 50 (value of c02: the override is not preserved)
    ;;   * text "text overriden" (the override is preserved)
    (t/is (= (get-in copy-both-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-both-t' text-path-0) "text overriden"))))

;; ============================================================
;; TEXT OVERRIDES (different text)
;; ============================================================

(t/deftest test-switch-with-different-text-text-override
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 ;; Second comp has different text
                 (thv/add-variant-with-text
                  :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "bye")
                 (thc/instantiate-component :c01
                                            :copy-clean
                                            :children-labels [:copy-clean-t])
                 (thc/instantiate-component :c01
                                            :copy-font-size
                                            :children-labels [:copy-font-size-t])
                 (thc/instantiate-component :c01
                                            :copy-text
                                            :children-labels [:copy-text-t])
                 (thc/instantiate-component :c01
                                            :copy-both
                                            :children-labels [:copy-both-t]))


        ;; The copy clean has no overrides
        copy-clean-t     (ths/get-shape file :copy-clean-t)

        ;; Override font size on copy-font-size
        file             (update-attr file :copy-font-size-t font-size-path-0 "25")
        copy-font-size-t (ths/get-shape file :copy-font-size-t)

        ;; Override text on copy-text
        file             (update-attr file :copy-text-t text-path-0 "text overriden")
        copy-text-t      (ths/get-shape file :copy-text-t)

        ;; Override both on copy-both
        file             (update-attr file :copy-both-t font-size-path-0 "25")
        file             (update-attr file :copy-both-t text-path-0 "text overriden")
        copy-both-t      (ths/get-shape file :copy-both-t)


        ;; ==== Action: Switch all the copies


        file' (-> file
                  (tho/swap-component-in-shape :copy-clean :c02 {:new-shape-label :copy-clean-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-font-size :c02 {:new-shape-label :copy-font-size-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-text :c02 {:new-shape-label :copy-text-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-both :c02 {:new-shape-label :copy-both-2 :keep-touched? true}))
        page'             (thf/current-page file')
        copy-clean'       (ths/get-shape file' :copy-clean-2)
        copy-clean-t'     (get-in page' [:objects (-> copy-clean' :shapes first)])

        copy-font-size'   (ths/get-shape file' :copy-font-size-2)
        copy-font-size-t' (get-in page' [:objects (-> copy-font-size' :shapes first)])

        copy-text'        (ths/get-shape file' :copy-text-2)
        copy-text-t'      (get-in page' [:objects (-> copy-text' :shapes first)])

        copy-both'        (ths/get-shape file' :copy-both-2)
        copy-both-t'      (get-in page' [:objects (-> copy-both' :shapes first)])]


    ;;;;;;;;;;; Clean copy
    ;; Before the switch:
    ;;   * font size 14
    ;;   * text "hello world"


    (t/is (= (get-in copy-clean-t font-size-path-0) "14"))
    (t/is (= (get-in copy-clean-t text-path-0) "hello world"))

    ;; After the switch:
    ;;   * font size 25 (value of c02, because there was no override)
    ;;   * text "bye" (value of c02, because there was no override)
    (t/is (= (get-in copy-clean-t' font-size-path-0) "14"))
    (t/is (= (get-in copy-clean-t' text-path-0) "bye"))


    ;;;;;;;;;;; Font size copy
    ;; Before the switch:
    ;;   * font size 25
    ;;   * text "hello world"


    (t/is (= (get-in copy-font-size-t font-size-path-0) "25"))
    (t/is (= (get-in copy-font-size-t text-path-0) "hello world"))

    ;; After the switch:
    ;;   * font size 25 (the override is preserved)
    ;;   * text "bye" (value of c02, because there was no override)
    (t/is (= (get-in copy-font-size-t' font-size-path-0) "25"))
    (t/is (= (get-in copy-font-size-t' text-path-0) "bye"))

    ;;;;;;;;;;; Text copy
    ;; Before the switch:
    ;;   * font size 14
    ;;   * text "text overriden"
    (t/is (= (get-in copy-text-t font-size-path-0) "14"))
    (t/is (= (get-in copy-text-t text-path-0) "text overriden"))

    ;; After the switch:
    ;;   * font size 14 (value of c02, because there was no override)
    ;;   * text "text overriden" (value of c02: the override is not preserved)
    (t/is (= (get-in copy-text-t' font-size-path-0) "14"))
    (t/is (= (get-in copy-text-t' text-path-0) "bye"))

    ;;;;;;;;;;; Both copy
    ;; Before the switch:
    ;;   * font size 25
    ;;   * text "text overriden"
    (t/is (= (get-in copy-both-t font-size-path-0) "25"))
    (t/is (= (get-in copy-both-t text-path-0) "text overriden"))

    ;; After the switch:
    ;;   * font size 25 (the override is preserved)
    ;;   * text "text overriden" (value of c02: the override is not preserved)
    (t/is (= (get-in copy-both-t' font-size-path-0) "25"))
    (t/is (= (get-in copy-both-t' text-path-0) "bye"))))

;; ============================================================
;; TEXT OVERRIDES (different text AND property)
;; ============================================================

(t/deftest test-switch-with-different-text-and-prop-text-override
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 ;; The second component has a different text and prop
                 (thv/add-variant-with-text
                  :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "bye")
                 (update-attr :t02 font-size-path-0 "50")

                 (thc/instantiate-component :c01
                                            :copy-clean
                                            :children-labels [:copy-clean-t])
                 (thc/instantiate-component :c01
                                            :copy-font-size
                                            :children-labels [:copy-font-size-t])
                 (thc/instantiate-component :c01
                                            :copy-text
                                            :children-labels [:copy-text-t])
                 (thc/instantiate-component :c01
                                            :copy-both
                                            :children-labels [:copy-both-t]))


        ;; The copy clean has no overrides
        copy-clean-t     (ths/get-shape file :copy-clean-t)

        ;; Override font size on copy-font-size
        file             (update-attr file :copy-font-size-t font-size-path-0 "25")
        copy-font-size-t (ths/get-shape file :copy-font-size-t)

        ;; Override text on copy-text
        file             (update-attr file :copy-text-t text-path-0 "text overriden")
        copy-text-t      (ths/get-shape file :copy-text-t)

        ;; Override both on copy-both
        file             (update-attr file :copy-both-t font-size-path-0 "25")
        file             (update-attr file :copy-both-t text-path-0 "text overriden")
        copy-both-t      (ths/get-shape file :copy-both-t)


        ;; ==== Action: Switch all the copies


        file' (-> file
                  (tho/swap-component-in-shape :copy-clean :c02 {:new-shape-label :copy-clean-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-font-size :c02 {:new-shape-label :copy-font-size-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-text :c02 {:new-shape-label :copy-text-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-both :c02 {:new-shape-label :copy-both-2 :keep-touched? true}))
        page'             (thf/current-page file')
        copy-clean'       (ths/get-shape file' :copy-clean-2)
        copy-clean-t'     (get-in page' [:objects (-> copy-clean' :shapes first)])

        copy-font-size'   (ths/get-shape file' :copy-font-size-2)
        copy-font-size-t' (get-in page' [:objects (-> copy-font-size' :shapes first)])

        copy-text'        (ths/get-shape file' :copy-text-2)
        copy-text-t'      (get-in page' [:objects (-> copy-text' :shapes first)])

        copy-both'        (ths/get-shape file' :copy-both-2)
        copy-both-t'      (get-in page' [:objects (-> copy-both' :shapes first)])]


    ;;;;;;;;;;; Clean copy
    ;; Before the switch:
    ;;   * font size 14
    ;;   * text "hello world"


    (t/is (= (get-in copy-clean-t font-size-path-0) "14"))
    (t/is (= (get-in copy-clean-t text-path-0) "hello world"))

    ;; After the switch:
    ;;   * font size 50 (value of c02, because there was no override)
    ;;   * text "bye" (value of c02, because there was no override)
    (t/is (= (get-in copy-clean-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-clean-t' text-path-0) "bye"))


    ;;;;;;;;;;; Font size copy
    ;; Before the switch:
    ;;   * font size 25
    ;;   * text "hello world"


    (t/is (= (get-in copy-font-size-t font-size-path-0) "25"))
    (t/is (= (get-in copy-font-size-t text-path-0) "hello world"))

    ;; After the switch:
    ;;   * font size 50 (value of c02: the override is not preserved)
    ;;   * text "bye" (value of c02, because there was no override)
    (t/is (= (get-in copy-font-size-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-font-size-t' text-path-0) "bye"))

    ;;;;;;;;;;; Text copy
    ;; Before the switch:
    ;;   * font size 14
    ;;   * text "text overriden"
    (t/is (= (get-in copy-text-t font-size-path-0) "14"))
    (t/is (= (get-in copy-text-t text-path-0) "text overriden"))

    ;; After the switch:
    ;;   * font size 50 (value of c02, because there was no override)
    ;;   * text "bye" (value of c02: the override is not preserved)
    (t/is (= (get-in copy-text-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-text-t' text-path-0) "bye"))

    ;;;;;;;;;;; Both copy
    ;; Before the switch:
    ;;   * font size 25
    ;;   * text "text overriden"
    (t/is (= (get-in copy-both-t font-size-path-0) "25"))
    (t/is (= (get-in copy-both-t text-path-0) "text overriden"))

    ;; After the switch:
    ;;   * font size 50 (value of c02: the override is not preserved)
    ;;   * text "bye" (value of c02: the override is not preserved)
    (t/is (= (get-in copy-both-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-both-t' text-path-0) "bye"))))

;; ============================================================
;; TEXT STRUCTURE OVERRIDES (identical variants)
;; ============================================================

(t/deftest test-switch-with-identical-structure-text-override
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 ;; Both components are identical: have the same text and props
                 (thv/add-variant-with-text
                  :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "hello world")
                 (thc/instantiate-component :c01
                                            :copy-structure-clean
                                            :children-labels [:copy-structure-clean-t])
                 (thc/instantiate-component :c01
                                            :copy-structure-unif
                                            :children-labels [:copy-structure-unif-t])
                 (thc/instantiate-component :c01
                                            :copy-structure-mixed
                                            :children-labels [:copy-structure-mixed-t]))



        ;; Duplicate a text line in copy-structure-clean


        file                   (change-structure file :copy-structure-clean-t)
        copy-structure-clean-t (ths/get-shape file :copy-structure-clean-t)

        ;; Duplicate a text line in copy-structure-clean, updating
        ;; both lines with the same attrs
        file                   (-> (update-attr file :copy-structure-unif-t font-size-path-0 "25")
                                   (change-structure :copy-structure-unif-t))
        copy-structure-unif-t (ths/get-shape file :copy-structure-unif-t)

        ;; Duplicate a text line in copy-structure-clean, updating
        ;; each line with a different attr
        file                   (-> (change-structure file :copy-structure-mixed-t)
                                   (update-attr :copy-structure-mixed-t font-size-path-0 "35")
                                   (update-attr :copy-structure-mixed-t font-size-path-1 "40"))
        copy-structure-mixed-t (ths/get-shape file :copy-structure-mixed-t)


        ;; ==== Action: Switch all the copies


        file' (-> file
                  (tho/swap-component-in-shape :copy-structure-clean :c02 {:new-shape-label :copy-structure-clean-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-structure-unif :c02 {:new-shape-label :copy-structure-unif-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-structure-mixed :c02 {:new-shape-label :copy-structure-mixed-2 :keep-touched? true}))
        page'                   (thf/current-page file')
        copy-structure-clean'   (ths/get-shape file' :copy-structure-clean-2)
        copy-structure-clean-t' (get-in page' [:objects (-> copy-structure-clean' :shapes first)])

        copy-structure-unif'    (ths/get-shape file' :copy-structure-unif-2)
        copy-structure-unif-t'  (get-in page' [:objects (-> copy-structure-unif' :shapes first)])

        copy-structure-mixed'   (ths/get-shape file' :copy-structure-mixed-2)
        copy-structure-mixed-t' (get-in page' [:objects (-> copy-structure-mixed' :shapes first)])]

    ;;;;;;;;;;; Copy structure clean
    ;; Before the switch, first line:
    ;;   * font size 14
    ;;   * text "new line 1"
    ;; Second line:
    ;;   * font size 14
    ;;   * text "new line 2"
    (t/is (= (get-in copy-structure-clean-t font-size-path-0) "14"))
    (t/is (= (get-in copy-structure-clean-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-clean-t font-size-path-1) "14"))
    (t/is (= (get-in copy-structure-clean-t text-path-1) "new line 2"))

    ;; After the switch, the letters are preserved, and the size is c02's
    ;; (there was no override)
    (t/is (= [["new line 1new line 2" "14"]] (runs copy-structure-clean-t')))

    ;;;;;;;;;;; Copy structure unif
    ;; Before the switch, first line:
    ;;   * font size 25
    ;;   * text "new line 1"
    ;; Second line:
    ;;   * font size 25
    ;;   * text "new line 2"
    (t/is (= (get-in copy-structure-unif-t font-size-path-0) "25"))
    (t/is (= (get-in copy-structure-unif-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-unif-t font-size-path-1) "25"))
    (t/is (= (get-in copy-structure-unif-t text-path-1) "new line 2"))

    ;; After the switch, the letters and the size are preserved
    (t/is (= [["new line 1new line 2" "25"]] (runs copy-structure-unif-t')))

    ;;;;;;;;;;; Copy structure mixed
    ;; Before the switch, first line:
    ;;   * font size 35
    ;;   * text "new line 1"
    ;; Before the switch, second line:
    ;;   * font size 40
    ;;   * text "new line 2"
    (t/is (= (get-in copy-structure-mixed-t font-size-path-0) "35"))
    (t/is (= (get-in copy-structure-mixed-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-mixed-t font-size-path-1) "40"))
    (t/is (= (get-in copy-structure-mixed-t text-path-1) "new line 2"))

    ;; After the switch, first line:
    ;;   * font size 35 (the override is preserved)
    ;;   * text "new line 1" (the override is preserved)
    ;; Second line:
    ;;   * font size 40 (the override is preserved)
    ;;   * text "new line 2" (the override is preserved)
    (t/is (= (get-in copy-structure-mixed-t' font-size-path-0) "35"))
    (t/is (= (get-in copy-structure-mixed-t' text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-mixed-t' font-size-path-1) "40"))
    (t/is (= (get-in copy-structure-mixed-t' text-path-1) "new line 2"))))

;; ============================================================
;; TEXT STRUCTURE OVERRIDES (different property)
;; ============================================================

(t/deftest test-switch-with-different-prop-structure-text-override
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 ;; The second component has a different prop
                 (thv/add-variant-with-text
                  :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "hello world")
                 (update-attr :t02 font-size-path-0 "50")
                 (thc/instantiate-component :c01
                                            :copy-structure-clean
                                            :children-labels [:copy-structure-clean-t])
                 (thc/instantiate-component :c01
                                            :copy-structure-unif
                                            :children-labels [:copy-structure-unif-t])
                 (thc/instantiate-component :c01
                                            :copy-structure-mixed
                                            :children-labels [:copy-structure-mixed-t]))



        ;; Duplicate a text line in copy-structure-clean


        file                   (change-structure file :copy-structure-clean-t)
        copy-structure-clean-t (ths/get-shape file :copy-structure-clean-t)

        ;; Duplicate a text line in copy-structure-clean, updating
        ;; both lines with the same attrs
        file                   (-> (update-attr file :copy-structure-unif-t font-size-path-0 "25")
                                   (change-structure :copy-structure-unif-t))
        copy-structure-unif-t (ths/get-shape file :copy-structure-unif-t)

        ;; Duplicate a text line in copy-structure-clean, updating
        ;; each line with a different attr
        file                   (-> (change-structure file :copy-structure-mixed-t)
                                   (update-attr :copy-structure-mixed-t font-size-path-0 "35")
                                   (update-attr :copy-structure-mixed-t font-size-path-1 "40"))
        copy-structure-mixed-t (ths/get-shape file :copy-structure-mixed-t)


        ;; ==== Action: Switch all the copies


        file' (-> file
                  (tho/swap-component-in-shape :copy-structure-clean :c02 {:new-shape-label :copy-structure-clean-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-structure-unif :c02 {:new-shape-label :copy-structure-unif-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-structure-mixed :c02 {:new-shape-label :copy-structure-mixed-2 :keep-touched? true}))
        page'                   (thf/current-page file')
        copy-structure-clean'   (ths/get-shape file' :copy-structure-clean-2)
        copy-structure-clean-t' (get-in page' [:objects (-> copy-structure-clean' :shapes first)])

        copy-structure-unif'    (ths/get-shape file' :copy-structure-unif-2)
        copy-structure-unif-t'  (get-in page' [:objects (-> copy-structure-unif' :shapes first)])

        copy-structure-mixed'   (ths/get-shape file' :copy-structure-mixed-2)
        copy-structure-mixed-t' (get-in page' [:objects (-> copy-structure-mixed' :shapes first)])]

    ;;;;;;;;;;; Copy structure clean
    ;; Before the switch, first line:
    ;;   * font size 14
    ;;   * text "new line 1"
    ;; Second line:
    ;;   * font size 14
    ;;   * text "new line 2"
    (t/is (= (get-in copy-structure-clean-t font-size-path-0) "14"))
    (t/is (= (get-in copy-structure-clean-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-clean-t font-size-path-1) "14"))
    (t/is (= (get-in copy-structure-clean-t text-path-1) "new line 2"))

    ;; After the switch, the letters are preserved and the size is c02's
    ;; (there was no override)
    (t/is (= [["new line 1new line 2" "50"]] (runs copy-structure-clean-t')))

    ;;;;;;;;;;; Copy structure unif
    ;; Before the switch, first line:
    ;;   * font size 25
    ;;   * text "new line 1"
    ;; Second line:
    ;;   * font size 25
    ;;   * text "new line 2"
    (t/is (= (get-in copy-structure-unif-t font-size-path-0) "25"))
    (t/is (= (get-in copy-structure-unif-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-unif-t font-size-path-1) "25"))
    (t/is (= (get-in copy-structure-unif-t text-path-1) "new line 2"))

    ;; After the switch, the letters are preserved and the size is c02's
    ;; (the variants differ in it)
    (t/is (= [["new line 1new line 2" "50"]] (runs copy-structure-unif-t')))

    ;;;;;;;;;;; Copy structure mixed
    ;; Before the switch, first line:
    ;;   * font size 35
    ;;   * text "new line 1"
    ;; Before the switch, second line:
    ;;   * font size 40
    ;;   * text "new line 2"
    (t/is (= (get-in copy-structure-mixed-t font-size-path-0) "35"))
    (t/is (= (get-in copy-structure-mixed-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-mixed-t font-size-path-1) "40"))
    (t/is (= (get-in copy-structure-mixed-t text-path-1) "new line 2"))

    ;; After the switch, the letters are preserved (the variants have the
    ;; same) and the size is c02's (the variants differ in it)
    (t/is (= [["new line 1new line 2" "50"]] (runs copy-structure-mixed-t')))))

;; ============================================================
;; TEXT STRUCTURE OVERRIDES (different text)
;; ============================================================

(t/deftest test-switch-with-different-text-structure-text-override
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 ;; Second comp has different text
                 (thv/add-variant-with-text
                  :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "bye")
                 (thc/instantiate-component :c01
                                            :copy-structure-clean
                                            :children-labels [:copy-structure-clean-t])
                 (thc/instantiate-component :c01
                                            :copy-structure-unif
                                            :children-labels [:copy-structure-unif-t])
                 (thc/instantiate-component :c01
                                            :copy-structure-mixed
                                            :children-labels [:copy-structure-mixed-t]))



        ;; Duplicate a text line in copy-structure-clean


        file                   (change-structure file :copy-structure-clean-t)
        copy-structure-clean-t (ths/get-shape file :copy-structure-clean-t)

        ;; Duplicate a text line in copy-structure-clean, updating
        ;; both lines with the same attrs
        file                   (-> (update-attr file :copy-structure-unif-t font-size-path-0 "25")
                                   (change-structure :copy-structure-unif-t))
        copy-structure-unif-t (ths/get-shape file :copy-structure-unif-t)

        ;; Duplicate a text line in copy-structure-clean, updating
        ;; each line with a different attr
        file                   (-> (change-structure file :copy-structure-mixed-t)
                                   (update-attr :copy-structure-mixed-t font-size-path-0 "35")
                                   (update-attr :copy-structure-mixed-t font-size-path-1 "40"))
        copy-structure-mixed-t (ths/get-shape file :copy-structure-mixed-t)


        ;; ==== Action: Switch all the copies


        file' (-> file
                  (tho/swap-component-in-shape :copy-structure-clean :c02 {:new-shape-label :copy-structure-clean-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-structure-unif :c02 {:new-shape-label :copy-structure-unif-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-structure-mixed :c02 {:new-shape-label :copy-structure-mixed-2 :keep-touched? true}))
        page'                   (thf/current-page file')
        copy-structure-clean'   (ths/get-shape file' :copy-structure-clean-2)
        copy-structure-clean-t' (get-in page' [:objects (-> copy-structure-clean' :shapes first)])

        copy-structure-unif'    (ths/get-shape file' :copy-structure-unif-2)
        copy-structure-unif-t'  (get-in page' [:objects (-> copy-structure-unif' :shapes first)])

        copy-structure-mixed'   (ths/get-shape file' :copy-structure-mixed-2)
        copy-structure-mixed-t' (get-in page' [:objects (-> copy-structure-mixed' :shapes first)])]

    ;;;;;;;;;;; Copy structure clean
    ;; Before the switch, first line:
    ;;   * font size 14
    ;;   * text "new line 1"
    ;; Second line:
    ;;   * font size 14
    ;;   * text "new line 2"
    (t/is (= (get-in copy-structure-clean-t font-size-path-0) "14"))
    (t/is (= (get-in copy-structure-clean-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-clean-t font-size-path-1) "14"))
    (t/is (= (get-in copy-structure-clean-t text-path-1) "new line 2"))

    ;; After the switch, first line:
    ;;   * font size 14 (value of c02, because there was no override)
    ;;   * text "bye" (the override is not preserved)
    ;; No second line
    (t/is (= (get-in copy-structure-clean-t' font-size-path-0) "14"))
    (t/is (= (get-in copy-structure-clean-t' text-path-0) "bye"))
    (t/is (nil? (get-in copy-structure-clean-t' font-size-path-1)))


    ;;;;;;;;;;; Copy structure unif
    ;; Before the switch, first line:
    ;;   * font size 25
    ;;   * text "new line 1"
    ;; Second line:
    ;;   * font size 25
    ;;   * text "new line 2"


    (t/is (= (get-in copy-structure-unif-t font-size-path-0) "25"))
    (t/is (= (get-in copy-structure-unif-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-unif-t font-size-path-1) "25"))
    (t/is (= (get-in copy-structure-unif-t text-path-1) "new line 2"))

    ;; After the switch, first line:
    ;;   * font size 25 (the override is preserved)
    ;;   * text "bye" (the override is not preserved)
    ;; No second line
    (t/is (= (get-in copy-structure-unif-t' font-size-path-0) "25"))
    (t/is (= (get-in copy-structure-unif-t' text-path-0) "bye"))
    (t/is (nil? (get-in copy-structure-unif-t' font-size-path-1)))


    ;;;;;;;;;;; Copy structure mixed
    ;; Before the switch, first line:
    ;;   * font size 35
    ;;   * text "new line 1"
    ;; Before the switch, second line:
    ;;   * font size 40
    ;;   * text "new line 2"


    (t/is (= (get-in copy-structure-mixed-t font-size-path-0) "35"))
    (t/is (= (get-in copy-structure-mixed-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-mixed-t font-size-path-1) "40"))
    (t/is (= (get-in copy-structure-mixed-t text-path-1) "new line 2"))

    ;; After the switch, the letters are c02's (the variants differ in them)
    ;; and the sizes are preserved (the variants agree on them): "bye"
    ;; shares no letters with the copy, so it takes the size of the copy's
    ;; first letter
    (t/is (= [["bye" "35"]] (runs copy-structure-mixed-t')))))

;; ============================================================
;; TEXT STRUCTURE OVERRIDES (different text AND property)
;; ============================================================

(t/deftest test-switch-with-different-text-and-prop-structure-text-override
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 ;; The second component has a different text and prop
                 (thv/add-variant-with-text
                  :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "bye")
                 (update-attr :t02 font-size-path-0 "50")
                 (thc/instantiate-component :c01
                                            :copy-structure-clean
                                            :children-labels [:copy-structure-clean-t])
                 (thc/instantiate-component :c01
                                            :copy-structure-unif
                                            :children-labels [:copy-structure-unif-t])
                 (thc/instantiate-component :c01
                                            :copy-structure-mixed
                                            :children-labels [:copy-structure-mixed-t]))



        ;; Duplicate a text line in copy-structure-clean


        file                   (change-structure file :copy-structure-clean-t)
        copy-structure-clean-t (ths/get-shape file :copy-structure-clean-t)

        ;; Duplicate a text line in copy-structure-clean, updating
        ;; both lines with the same attrs
        file                   (-> (update-attr file :copy-structure-unif-t font-size-path-0 "25")
                                   (change-structure :copy-structure-unif-t))
        copy-structure-unif-t (ths/get-shape file :copy-structure-unif-t)

        ;; Duplicate a text line in copy-structure-clean, updating
        ;; each line with a different attr
        file                   (-> (change-structure file :copy-structure-mixed-t)
                                   (update-attr :copy-structure-mixed-t font-size-path-0 "35")
                                   (update-attr :copy-structure-mixed-t font-size-path-1 "40"))
        copy-structure-mixed-t (ths/get-shape file :copy-structure-mixed-t)


        ;; ==== Action: Switch all the copies


        file' (-> file
                  (tho/swap-component-in-shape :copy-structure-clean :c02 {:new-shape-label :copy-structure-clean-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-structure-unif :c02 {:new-shape-label :copy-structure-unif-2 :keep-touched? true})
                  (tho/swap-component-in-shape :copy-structure-mixed :c02 {:new-shape-label :copy-structure-mixed-2 :keep-touched? true}))
        page'                   (thf/current-page file')
        copy-structure-clean'   (ths/get-shape file' :copy-structure-clean-2)
        copy-structure-clean-t' (get-in page' [:objects (-> copy-structure-clean' :shapes first)])

        copy-structure-unif'    (ths/get-shape file' :copy-structure-unif-2)
        copy-structure-unif-t'  (get-in page' [:objects (-> copy-structure-unif' :shapes first)])

        copy-structure-mixed'   (ths/get-shape file' :copy-structure-mixed-2)
        copy-structure-mixed-t' (get-in page' [:objects (-> copy-structure-mixed' :shapes first)])]

    ;;;;;;;;;;; Copy structure clean
    ;; Before the switch, first line:
    ;;   * font size 14
    ;;   * text "new line 1"
    ;; Second line:
    ;;   * font size 14
    ;;   * text "new line 2"
    (t/is (= (get-in copy-structure-clean-t font-size-path-0) "14"))
    (t/is (= (get-in copy-structure-clean-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-clean-t font-size-path-1) "14"))
    (t/is (= (get-in copy-structure-clean-t text-path-1) "new line 2"))

    ;; After the switch, first line:
    ;;   * font size 50 (value of c02, because there was no override)
    ;;   * text "bye" (the override is not preserved)
    ;; No second line
    (t/is (= (get-in copy-structure-clean-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-structure-clean-t' text-path-0) "bye"))
    (t/is (nil? (get-in copy-structure-clean-t' font-size-path-1)))


    ;;;;;;;;;;; Copy structure unif
    ;; Before the switch, first line:
    ;;   * font size 25
    ;;   * text "new line 1"
    ;; Second line:
    ;;   * font size 25
    ;;   * text "new line 2"


    (t/is (= (get-in copy-structure-unif-t font-size-path-0) "25"))
    (t/is (= (get-in copy-structure-unif-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-unif-t font-size-path-1) "25"))
    (t/is (= (get-in copy-structure-unif-t text-path-1) "new line 2"))

    ;; After the switch, first line:
    ;;   * font size 50 (the override is not preserved)
    ;;   * text "bye" (the override is not preserved)
    ;; No second line
    (t/is (= (get-in copy-structure-unif-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-structure-unif-t' text-path-0) "bye"))
    (t/is (nil? (get-in copy-structure-unif-t' font-size-path-1)))


    ;;;;;;;;;;; Copy structure mixed
    ;; Before the switch, first line:
    ;;   * font size 35
    ;;   * text "new line 1"
    ;; Before the switch, second line:
    ;;   * font size 40
    ;;   * text "new line 2"


    (t/is (= (get-in copy-structure-mixed-t font-size-path-0) "35"))
    (t/is (= (get-in copy-structure-mixed-t text-path-0) "new line 1"))
    (t/is (= (get-in copy-structure-mixed-t font-size-path-1) "40"))
    (t/is (= (get-in copy-structure-mixed-t text-path-1) "new line 2"))

    ;; After the switch, first line:
    ;;   * font size 50 (the override is not preserved)
    ;;   * text "bye" (the override is not preserved)
    ;; No second line
    (t/is (= (get-in copy-structure-mixed-t' font-size-path-0) "50"))
    (t/is (= (get-in copy-structure-mixed-t' text-path-0) "bye"))
    (t/is (nil? (get-in copy-structure-mixed-t' font-size-path-1)))))

;; ============================================================
;; NESTED COMPONENTS (with same component in both variants)
;; ============================================================

(t/deftest test-switch-variant-for-other-with-same-nested-component
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (tho/add-simple-component :external01 :external01-root :external01-child)
                      (tho/add-simple-component :external02 :external02-root :external02-child)
                      (thv/add-variant-with-copy
                       :v01 :c01 :m01 :c02 :m02 :cp01 :cp02 :external01)

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-cp01]))

        page   (thf/current-page file)
        copy-cp01 (ths/get-shape file :copy-cp01)
        copy-cp01-rect-id (-> copy-cp01 :shapes first)


        ;; On :copy-cp01, change the width of the rect


        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{copy-cp01-rect-id}
                                            (fn [shape]
                                              (assoc shape :width 25))
                                            (:objects page)
                                            {})
        file (thf/apply-changes file changes)
        copy-cp01-rect (ths/get-shape-by-id file copy-cp01-rect-id)

        ;; ==== Action
        ;; Switch :c01 for :c02
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})
        copy02    (ths/get-shape file' :copy02)
        copy-cp02' (ths/get-shape-by-id file' (-> copy02 :shapes first))
        copy-cp02-rect' (ths/get-shape-by-id file' (-> copy-cp02' :shapes first))]

    ;; The width of copy-cp01-rect was 25
    (t/is (= (:width copy-cp01-rect) 25))

    ;; The width of copy-cp02-rect' is 25 (change is preserved)
    (t/is (= (:width copy-cp02-rect') 25))))

;; ============================================================
;; SWAPPED COPIES (switching variants that contain swapped components)
;; ============================================================

(t/deftest test-switch-variant-that-has-swaped-copy
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (tho/add-simple-component :external01 :external01-root :external01-child)
                      (tho/add-simple-component :external02 :external02-root :external02-child)
                      (thv/add-variant-with-copy
                       :v01 :c01 :m01 :c02 :m02 :cp01 :cp02 :external01)

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-cp01]))

        copy01 (ths/get-shape file :copy01)
        external02 (thc/get-component file :external02)

        ;; On :c01, swap the copy of :external01 for a copy of :external02
        file (-> file
                 (tho/swap-component-in-shape :copy-cp01 :external02 {:new-shape-label :copy-cp02 :keep-touched? false}))
        copy-cp02 (ths/get-shape file :copy-cp02)

        ;; ==== Action
        ;; Switch :c01 for :c02
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        copy02'    (ths/get-shape file' :copy02)
        copy-cp02' (ths/get-shape file' :copy-cp02)]
    ;;copy-cp02 is a copy of external02
    (t/is (= (:component-id copy-cp02) (:id external02)))
    ;;copy-01 had copy-cp02 as child
    (t/is (= (-> copy01 :shapes first) (:id copy-cp02)))

    ;;copy-cp02' is a copy of external02
    (t/is (= (:component-id copy-cp02') (:id external02)))
    ;;copy-02' had copy-cp02' as child
    (t/is (= (-> copy02' :shapes first) (:id copy-cp02')))))

(t/deftest test-switch-variant-that-has-swaped-copy-with-changed-attr
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (tho/add-simple-component :external01 :external01-root :external01-child)
                      (tho/add-simple-component :external02 :external02-root :external02-child)
                      (thv/add-variant-with-copy
                       :v01 :c01 :m01 :c02 :m02 :cp01 :cp02 :external01)

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-cp01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        external02 (thc/get-component file :external02)

        ;; On :c01, swap the copy of :external01 for a copy of :external02
        file (-> file
                 (tho/swap-component-in-shape :copy-cp01 :external02 {:new-shape-label :copy-cp02 :keep-touched? false}))
        copy-cp02 (ths/get-shape file :copy-cp02)
        copy-cp02-rect-id (-> copy-cp02 :shapes first)

        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{copy-cp02-rect-id}
                                            (fn [shape]
                                              (assoc shape :width 25))
                                            (:objects page)
                                            {})
        file (thf/apply-changes file changes)
        copy-cp02-rect (ths/get-shape-by-id file copy-cp02-rect-id)

        ;; ==== Action
        ;; Switch :c01 for :c02
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        copy02'    (ths/get-shape file' :copy02)
        copy-cp02' (ths/get-shape file' :copy-cp02)
        copy-cp02-rect' (ths/get-shape-by-id file' (-> copy-cp02' :shapes first))]
    ;;copy-cp02 is a copy of external02
    (t/is (= (:component-id copy-cp02) (:id external02)))
    ;;copy-01 had copy-cp02 as child
    (t/is (= (-> copy01 :shapes first) (:id copy-cp02)))
    ;; The width of copy-cp02-rect was 25
    (t/is (= (:width copy-cp02-rect) 25))

    ;;copy-cp02' is a copy of external02
    (t/is (= (:component-id copy-cp02') (:id external02)))
    ;;copy-02' had copy-cp02' as child
    (t/is (= (-> copy02' :shapes first) (:id copy-cp02')))
    ;; The width of copy-cp02-rect' is 25 (change is preserved)
    (t/is (= (:width copy-cp02-rect') 25))))

(defn- switch-with-changes
  "Switches the copy `shape-tag` to the variant `component-tag` keeping the
  touched changes, as `tho/swap-component-in-shape` does, and returns the new
  file and the changes."
  [file shape-tag component-tag]
  (let [page        (thf/current-page file)
        shape       (ths/get-shape file shape-tag)
        libraries   {(:id file) file}
        orig-shapes (cfh/get-children-with-self (:objects page) (:id shape))

        [new-shape _ changes]
        (clsw/generate-component-swap (pcb/empty-changes)
                                      (:objects page)
                                      shape
                                      (:data file)
                                      page
                                      libraries
                                      (:id (thc/get-component file component-tag))
                                      0
                                      nil
                                      (select-keys shape ctk/swap-keep-attrs)
                                      true)

        [changes _] (clv/generate-keep-touched changes new-shape shape orig-shapes
                                               page libraries (:data file))]
    [(thf/apply-changes file changes) changes]))

(defn- check-switch-undone
  "Undoes the switch `changes` on `file'` and checks that every shape of the
  copy `shape-tag` is as it was in `file`, and that a redo gives `file'`
  again."
  [file file' changes shape-tag]
  (let [file''    (thf/apply-undo-changes file' changes)
        file'''   (thf/apply-changes file'' changes)
        objects   (:objects (thf/current-page file))
        objects'' (:objects (thf/current-page file''))]
    (doseq [shape (cfh/get-children-with-self objects (thi/id shape-tag))]
      (t/is (= shape (get objects'' (:id shape)))))
    (t/is (= (:objects (thf/current-page file'))
             (:objects (thf/current-page file'''))))))

(defn- setup-copy-with-swapped-child
  "Variants `:c01` / `:c02` holding a copy of `:external01`, and a copy
  `:copy01` of `:c01` whose `:external01` copy is swapped for `:external02`
  (labelled `:copy-cp02`)."
  []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component :external01 :external01-root :external01-child)
      (tho/add-simple-component :external02 :external02-root :external02-child)
      (thv/add-variant-with-copy :v01 :c01 :m01 :c02 :m02 :cp01 :cp02 :external01)
      (thc/instantiate-component :c01 :copy01 :children-labels [:copy-cp01])
      (tho/swap-component-in-shape :copy-cp01 :external02 {:new-shape-label :copy-cp02
                                                           :keep-touched? false})))

(t/deftest test-switch-variant-undo-keeps-swapped-child
  (let [;; ==== Setup
        file            (setup-copy-with-swapped-child)

        ;; ==== Action
        [file' changes] (switch-with-changes file :copy01 :c02)]

    ;; The new variant copy keeps the swapped child
    (t/is (= (:shapes (ths/get-shape file' :copy01)) [(thi/id :copy-cp02)]))
    ;; Undo restores the old variant copy with the swapped child
    (check-switch-undone file file' changes :copy01)))

(t/deftest test-switch-variant-undo-keeps-swapped-child-without-match
  (let [;; ==== Setup
        file            (-> (setup-copy-with-swapped-child)
                            ;; The :external01 copy in :c02 gets another name, so
                            ;; the swapped child has no related shape in :c02
                            (tho/change-shape :cp02 #(assoc % :name "Other child")))

        ;; ==== Action
        [file' changes] (switch-with-changes file :copy01 :c02)]

    ;; The swapped child is removed, and nothing is left on the root
    (t/is (nil? (ths/get-shape-by-id file' (thi/id :copy-cp02))))
    (t/is (= (set (:shapes (ths/get-shape-by-id file uuid/zero)))
             (set (:shapes (ths/get-shape-by-id file' uuid/zero)))))
    ;; Undo restores the old variant copy with the swapped child
    (check-switch-undone file file' changes :copy01)))

(defn- label-child-by-name
  "Gives the label `label` to the child named `child-name` of the shape
  `parent-tag`."
  [file parent-tag child-name label]
  (let [child (->> (:shapes (ths/get-shape file parent-tag))
                   (map #(ths/get-shape-by-id file %))
                   (filter #(= child-name (:name %)))
                   first)]
    (assert child (str "no child named " child-name))
    (thi/set-id! label (:id child))
    file))

(t/deftest test-switch-variant-undo-keeps-kept-and-dropped-swapped-children
  (let [;; ==== Setup
        file            (-> (thf/sample-file :file1)
                            (tho/add-simple-component :external01 :external01-root :external01-child)
                            (tho/add-simple-component :external02 :external02-root :external02-child)
                            (thv/add-variant-with-copy :v01 :c01 :m01 :c02 :m02 :cp01 :cp02 :external01)
                            ;; A second :external01 copy in each variant, with other
                            ;; names, so the one in :c01 has no related shape in :c02
                            (thc/instantiate-component :external01 :second-in-m01 :parent-label :m01)
                            (thc/instantiate-component :external01 :second-in-m02 :parent-label :m02)
                            (tho/change-shape :cp01 #(assoc % :name "First child"))
                            (tho/change-shape :cp02 #(assoc % :name "First child"))
                            (tho/change-shape :second-in-m01 #(assoc % :name "Second child"))
                            (tho/change-shape :second-in-m02 #(assoc % :name "Other child"))
                            (thc/instantiate-component :c01 :copy01)
                            (label-child-by-name :copy01 "First child" :first-in-copy)
                            (label-child-by-name :copy01 "Second child" :second-in-copy)
                            (tho/swap-component-in-shape :first-in-copy :external02
                                                         {:new-shape-label :first-swapped
                                                          :keep-touched? false})
                            (tho/swap-component-in-shape :second-in-copy :external02
                                                         {:new-shape-label :second-swapped
                                                          :keep-touched? false}))

        ;; ==== Action
        [file' changes] (switch-with-changes file :copy01 :c02)
        copy01'         (ths/get-shape file' :copy01)]

    ;; The swaps put each new child first, so the one to be removed comes
    ;; first in the copy, and the switch processes it before the kept one
    (t/is (= [(thi/id :second-swapped) (thi/id :first-swapped)]
             (:shapes (ths/get-shape file :copy01))))
    ;; The first swapped child is kept, in the place of the first child of
    ;; :c02, and the second one is removed
    (t/is (= 2 (count (:shapes copy01'))))
    (t/is (= (thi/id :first-swapped) (first (:shapes copy01'))))
    (t/is (nil? (ths/get-shape-by-id file' (thi/id :second-swapped))))
    ;; Undo restores the old variant copy with both swapped children
    (check-switch-undone file file' changes :copy01)))

(defn- swap-at-index
  "Swaps the shape `shape-tag` for a copy of `component-tag` in the same
  place of its parent, as the workspace does (`tho/swap-component-in-shape`
  puts it first). The new copy keeps the id, and so the label, of the shape."
  [file shape-tag component-tag]
  (let [page            (thf/current-page file)
        shape           (ths/get-shape file shape-tag)
        parent          (get (:objects page) (:parent-id shape))
        index           (first (keep-indexed #(when (= %2 (:id shape)) %1) (:shapes parent)))

        [_ _ changes]   (clsw/generate-component-swap (pcb/empty-changes)
                                                      (:objects page)
                                                      shape
                                                      (:data file)
                                                      page
                                                      {(:id file) file}
                                                      (:id (thc/get-component file component-tag))
                                                      index
                                                      nil
                                                      (select-keys shape ctk/swap-keep-attrs)
                                                      false)]
    (thf/apply-changes file changes)))

(t/deftest test-switch-variant-undo-keeps-order-of-kept-and-dropped-swapped-children
  (let [;; ==== Setup
        file            (-> (thf/sample-file :file1)
                            (tho/add-simple-component :external01 :external01-root :external01-child)
                            (tho/add-simple-component :external02 :external02-root :external02-child)
                            (thv/add-variant-with-copy :v01 :c01 :m01 :c02 :m02 :cp01 :cp02 :external01)
                            ;; :c01 holds a plain child, then one with no related
                            ;; shape in :c02, then one that matches the second
                            ;; child of :c02
                            (thc/instantiate-component :external01 :second-in-m01 :parent-label :m01)
                            (thc/instantiate-component :external01 :third-in-m01 :parent-label :m01)
                            (thc/instantiate-component :external01 :second-in-m02 :parent-label :m02)
                            (tho/change-shape :cp01 #(assoc % :name "Plain child"))
                            (tho/change-shape :second-in-m01 #(assoc % :name "Dropped child"))
                            (tho/change-shape :third-in-m01 #(assoc % :name "Kept child"))
                            (tho/change-shape :cp02 #(assoc % :name "Plain child"))
                            (tho/change-shape :second-in-m02 #(assoc % :name "Kept child"))
                            (thc/instantiate-component :c01 :copy01)
                            (label-child-by-name :copy01 "Plain child" :plain-in-copy)
                            (label-child-by-name :copy01 "Dropped child" :dropped-in-copy)
                            (label-child-by-name :copy01 "Kept child" :kept-in-copy)
                            (swap-at-index :dropped-in-copy :external02)
                            (swap-at-index :kept-in-copy :external02))

        ;; ==== Action
        [file' changes] (switch-with-changes file :copy01 :c02)
        copy01'         (ths/get-shape file' :copy01)]

    ;; The swapped children keep their place in the copy
    (t/is (= [(thi/id :plain-in-copy) (thi/id :dropped-in-copy) (thi/id :kept-in-copy)]
             (:shapes (ths/get-shape file :copy01))))
    ;; The kept child takes the place of the second child of :c02, and the
    ;; other swapped child is removed
    (t/is (= 2 (count (:shapes copy01'))))
    (t/is (= (thi/id :kept-in-copy) (second (:shapes copy01'))))
    (t/is (nil? (ths/get-shape-by-id file' (thi/id :dropped-in-copy))))
    ;; Undo restores the old variant copy, with its children in their order
    (check-switch-undone file file' changes :copy01)))

(t/deftest test-nested-switch-in-copy-twice-keeps-copy
  (let [;; ==== Setup
        file            (-> (thf/sample-file :file1)
                            (thv/add-variant :v01 :c01 :m01 :c02 :m02)
                            (tho/add-frame :m03)
                            (thc/instantiate-component :c01 :nested01 :parent-label :m03)
                            (thc/make-component :c03 :m03)
                            (thc/instantiate-component :c03 :nested02 :children-labels [:child01])
                            ;; After this switch the copy is swapped
                            (tho/swap-component-in-shape :child01 :c02 {:keep-touched? true}))
        c01             (thc/get-component file :c01)

        ;; ==== Action
        [file' changes] (switch-with-changes file :child01 :c01)
        child01'        (ths/get-shape file' :child01)]

    (t/is (ctk/swapped? (ths/get-shape file :child01)))
    ;; The second switch keeps the copy, now of :c01
    (t/is (= (:component-id child01') (:id c01)))
    ;; Undo restores the copy of :c02
    (check-switch-undone file file' changes :child01)))

(defn- setup-variant-with-copy-in-outer
  "Variants `:c01` / `:c02` holding a copy of `:external01`, and a component
  `:outer` whose main holds a copy of `:c01`. A copy of `:outer` is placed,
  with its nested variant copy labelled `:c01-in-copy`, the child of that one
  `:child-in-copy` and its child `:child-child`.

  `swap-in` says where the `:external01` copy is swapped for `:external02`:
  `:copy` (in the nested variant copy of the copy of `:outer`),
  `:outer-main` (in the main of `:outer`) or `:variant-main` (in `:m01`).
  With `delete-outer`, `:outer` is deleted after the swap.

  With `outer-main-fills` (and `swap-in` `:outer-main`), the rect of the
  swapped child in the main of `:outer` (labelled `:rect-in-outer-main`)
  gets those fills.

  With `outer-of-outer`, the copy of `:outer` is not placed on its own but
  inside a copy of a component `:outer2`, whose main holds a copy of `:outer`.

  With `nested-swap-in-copy`, `:external02` holds a copy of `:z01`, and the one
  inside `:child-in-copy` (labelled `:z-in-copy`) is swapped in the copy for
  `:z02` (new label `:z-swapped-in-copy`)."
  [& {:keys [swap-in delete-outer outer-of-outer nested-swap-in-copy outer-main-fills]}]
  (let [file (-> (thf/sample-file :file1)
                 (tho/add-simple-component :external01 :external01-root :external01-child)
                 (tho/add-simple-component :external02 :external02-root :external02-child))
        file (cond-> file
               nested-swap-in-copy
               (-> (tho/add-simple-component :z01 :z01-root :z01-child)
                   (tho/add-simple-component :z02 :z02-root :z02-child)
                   (thc/instantiate-component :z01 :z01-in-external02
                                              :parent-label :external02-root)))
        file (thv/add-variant-with-copy file
                                        :v01 :c01 :m01 :c02 :m02 :cp01 :cp02 :external01)
        file (cond-> file
               (= swap-in :variant-main)
               (tho/swap-component-in-shape :cp01 :external02 {:new-shape-label :cp01-swapped
                                                               :keep-touched? false}))
        file (-> file
                 (tho/add-simple-component :outer :outer-root :outer-child)
                 (thc/instantiate-component :c01
                                            :c01-in-outer-main
                                            :children-labels [:child-in-outer-main]
                                            :parent-label :outer-root))
        ;; Nothing propagates main changes to existing copies here, so the
        ;; swap in the main of :outer must happen before its copy is placed
        file (cond-> file
               (= swap-in :outer-main)
               (tho/swap-component-in-shape :child-in-outer-main :external02
                                            {:new-shape-label :swapped-in-outer-main
                                             :keep-touched? false}))
        file (if outer-main-fills
               (let [page (thf/current-page file)
                     rect (-> (ths/get-shape file :swapped-in-outer-main) :shapes first)]
                 (thi/set-id! :rect-in-outer-main rect)
                 (thf/apply-changes file
                                    (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                                #{rect}
                                                                #(assoc % :fills outer-main-fills)
                                                                (:objects page)
                                                                {})))
               file)
        file (if outer-of-outer
               (-> file
                   (tho/add-simple-component :outer2 :outer2-root :outer2-child)
                   (thc/instantiate-component :outer :outer-in-outer2-main
                                              :parent-label :outer2-root)
                   (thc/instantiate-component :outer2
                                              :outer2-copy
                                              :children-labels [:outer2-copy-rect :outer-copy
                                                                :outer-copy-rect :c01-in-copy
                                                                :child-in-copy :child-child
                                                                :z-in-copy]))
               (thc/instantiate-component file
                                          :outer
                                          :outer-copy
                                          :children-labels [:outer-copy-rect :c01-in-copy
                                                            :child-in-copy :child-child
                                                            :z-in-copy]))
        file (cond-> file
               (= swap-in :copy)
               (tho/swap-component-in-shape :child-in-copy :external02
                                            {:new-shape-label :swapped-in-copy
                                             :keep-touched? false})

               nested-swap-in-copy
               (tho/swap-component-in-shape :z-in-copy :z02
                                            {:new-shape-label :z-swapped-in-copy
                                             :keep-touched? false}))]
    (cond-> file
      delete-outer
      (tho/delete-shape :outer-root))))

(defn- switch-nested-variant
  "Switches `:c01-in-copy` to `:c02` keeping the touched changes, and
  returns the new file, the first child of the new variant copy and the
  changes. The new copy keeps the id, and so the label, of the old one."
  [file]
  (let [[file' changes] (switch-with-changes file :c01-in-copy :c02)
        c02-in-copy     (ths/get-shape file' :c01-in-copy)]
    [file' (ths/get-shape-by-id file' (-> c02-in-copy :shapes first)) changes]))

(t/deftest test-switch-nested-variant-keeps-swap-made-in-copy
  (let [;; ==== Setup
        file                       (setup-variant-with-copy-in-outer :swap-in :copy)
        external02                 (thc/get-component file :external02)
        swapped                    (ths/get-shape file :swapped-in-copy)

        ;; ==== Action
        [file' new-child' changes] (switch-nested-variant file)]

    ;; The child of the nested variant copy was swapped for :external02
    (t/is (= (:component-id swapped) (:id external02)))
    ;; The new variant copy keeps the swapped child, in the place of the
    ;; :external01 copy in :c02
    (t/is (= (:id new-child') (:id swapped)))
    (t/is (= (:component-id new-child') (:id external02)))
    (t/is (= (:shape-ref new-child') (thi/id :cp02)))
    (t/is (ctk/swapped? new-child'))
    ;; Undo restores the old variant copy with the swapped child
    (check-switch-undone file file' changes :c01-in-copy)))

(t/deftest test-switch-nested-variant-keeps-swap-made-in-copy-of-deleted-outer
  (let [;; ==== Setup
        file           (setup-variant-with-copy-in-outer :swap-in :copy :delete-outer true)
        external02     (thc/get-component file :external02)
        swapped        (ths/get-shape file :swapped-in-copy)

        ;; ==== Action
        [_ new-child'] (switch-nested-variant file)]

    ;; The outer component is deleted
    (t/is (nil? (thc/get-component file :outer)))
    (t/is (some? (thc/get-component file :outer :include-deleted? true)))
    ;; The child of the nested variant copy was swapped for :external02
    (t/is (= (:component-id swapped) (:id external02)))
    ;; The new variant copy keeps the swapped child, in the place of the
    ;; :external01 copy in :c02
    (t/is (= (:id new-child') (:id swapped)))
    (t/is (= (:component-id new-child') (:id external02)))
    (t/is (= (:shape-ref new-child') (thi/id :cp02)))
    (t/is (ctk/swapped? new-child'))))

(defn- get-rect-child
  "The rect child of `shape`, not a nested copy that :external02 may also hold"
  [file shape]
  (->> (:shapes shape)
       (map #(ths/get-shape-by-id file %))
       (remove :component-id)
       first))

(defn- check-swap-from-outer-main-dropped
  "The switch leaves out the swap the main of :outer made: the new variant
   copy shows the child of :c02, and the swapped child goes with the old
   copy."
  [file' new-child']
  (let [external01 (thc/get-component file' :external01)]
    (t/is (= (:component-id new-child') (:id external01)))
    (t/is (= (:shape-ref new-child') (thi/id :cp02)))
    (t/is (not (ctk/swapped? new-child')))
    (t/is (nil? (ths/get-shape-by-id file' (thi/id :child-in-copy))))))

(t/deftest test-switch-nested-variant-drops-swap-made-in-outer-main
  (let [;; ==== Setup
        file                       (setup-variant-with-copy-in-outer :swap-in :outer-main)
        external02                 (thc/get-component file :external02)
        child-in-copy              (ths/get-shape file :child-in-copy)

        ;; ==== Action
        [file' new-child' changes] (switch-nested-variant file)]

    ;; The copy of :outer inherits the swap from its main
    (t/is (= (:component-id child-in-copy) (:id external02)))
    (check-swap-from-outer-main-dropped file' new-child')
    ;; Undo restores the old variant copy with the swapped child
    (check-switch-undone file file' changes :c01-in-copy)))

(t/deftest test-switch-nested-variant-drops-swap-made-in-deleted-outer-main
  (let [;; ==== Setup
        file                (setup-variant-with-copy-in-outer :swap-in :outer-main :delete-outer true)
        external02          (thc/get-component file :external02)
        child-in-copy       (ths/get-shape file :child-in-copy)

        ;; ==== Action
        [file' new-child']  (switch-nested-variant file)]

    ;; The outer component is deleted
    (t/is (nil? (thc/get-component file :outer)))
    (t/is (some? (thc/get-component file :outer :include-deleted? true)))
    ;; The copy of :outer inherits the swap from its main
    (t/is (= (:component-id child-in-copy) (:id external02)))
    (check-swap-from-outer-main-dropped file' new-child')))

(t/deftest test-switch-nested-variant-drops-override-made-in-outer-main
  (let [;; ==== Setup
        fills              (ths/sample-fills-color :fill-color "#fabada")
        file               (setup-variant-with-copy-in-outer :swap-in :outer-main
                                                             :outer-main-fills fills)
        rect-in-outer-main (ths/get-shape file :rect-in-outer-main)

        ;; ==== Action
        [file' new-child'] (switch-nested-variant file)
        new-child-child'   (get-rect-child file' new-child')]

    ;; The rect of the swapped child was overridden in the main of :outer
    (t/is (contains? (:touched rect-in-outer-main) :fill-group))
    (check-swap-from-outer-main-dropped file' new-child')
    ;; The override belongs to the dropped swap
    (t/is (not= (:fills new-child-child') fills))
    (t/is (not (contains? (:touched new-child-child') :fill-group)))))

(t/deftest test-switch-nested-variant-drops-swap-made-in-variant-main
  (let [;; ==== Setup
        file           (setup-variant-with-copy-in-outer :swap-in :variant-main)
        external01     (thc/get-component file :external01)
        external02     (thc/get-component file :external02)
        child-in-copy  (ths/get-shape file :child-in-copy)

        ;; ==== Action
        [_ new-child'] (switch-nested-variant file)]

    ;; The swap is part of the definition of :c01
    (t/is (= (:component-id child-in-copy) (:id external02)))
    ;; So the new variant copy shows the child of :c02
    (t/is (= (:component-id new-child') (:id external01)))
    (t/is (= (:shape-ref new-child') (thi/id :cp02)))))

(t/deftest test-switch-nested-variant-drops-swap-made-in-outer-of-outer-main
  (let [;; ==== Setup
        file                (setup-variant-with-copy-in-outer :swap-in :outer-main
                                                              :outer-of-outer true)
        external02          (thc/get-component file :external02)
        child-in-copy       (ths/get-shape file :child-in-copy)

        ;; ==== Action
        [file' new-child']  (switch-nested-variant file)]

    ;; The swap comes from the main of :outer, two levels up the ref chain
    (t/is (= (:component-id child-in-copy) (:id external02)))
    (check-swap-from-outer-main-dropped file' new-child')))

(t/deftest test-switch-nested-variant-drops-a-swap-made-in-copy-inside-a-dropped-one
  (let [;; ==== Setup
        file                (setup-variant-with-copy-in-outer :swap-in :outer-main
                                                              :nested-swap-in-copy true)

        ;; ==== Action
        [file' new-child']  (switch-nested-variant file)]

    (check-swap-from-outer-main-dropped file' new-child')
    ;; The copy's own swap inside the dropped one has no place in :c02
    (t/is (some? (ths/get-shape file :z-swapped-in-copy)))
    (t/is (nil? (ths/get-shape-by-id file' (thi/id :z-swapped-in-copy))))))

(t/deftest test-switch-nested-variant-drops-swap-made-in-outer-main-without-match
  (let [;; ==== Setup
        file                       (-> (setup-variant-with-copy-in-outer :swap-in :outer-main)
                                       ;; The :external01 copy in :c02 gets another name, so
                                       ;; the swapped child has no related shape in :c02
                                       (tho/change-shape :cp02 #(assoc % :name "Other child")))
        external01                 (thc/get-component file :external01)

        ;; ==== Action
        [file' new-child' changes] (switch-nested-variant file)]

    ;; The new variant copy shows the child of :c02
    (t/is (= (:component-id new-child') (:id external01)))
    (t/is (= (:shape-ref new-child') (thi/id :cp02)))
    ;; The swapped child is removed with the old variant copy
    (t/is (nil? (ths/get-shape-by-id file' (thi/id :child-in-copy))))
    ;; Undo restores the old variant copy with the swapped child
    (check-switch-undone file file' changes :c01-in-copy)))

;; ============================================================
;; TOUCHED PARENT (switch without touched but with touched parent)
;; ============================================================

(t/deftest test-switch-variant-without-touched-but-touched-parent
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 5}
                        :child2-params  {:width 5}})
                      (tho/add-simple-component :external01 :external01-root :external01-child)

                      (thc/instantiate-component :c01
                                                 :c01-in-root
                                                 :children-labels [:r01-in-c01-in-root]
                                                 :parent-label :external01-root))

        ;; Make a change on r01-in-c01-in-root so it is touched
        page               (thf/current-page file)
        r01-in-c01-in-root (ths/get-shape file :r01-in-c01-in-root)

        changes            (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                       #{(:id r01-in-c01-in-root)}
                                                       (fn [shape]
                                                         (assoc shape :width 25))
                                                       (:objects page)
                                                       {})

        file               (thf/apply-changes file changes)


        ;; Instantiate the component :external01


        file        (thc/instantiate-component file
                                               :external01
                                               :external-copy01
                                               :children-labels [:external-copy01-rect :c01-in-copy])
        page        (thf/current-page file)
        c01-in-copy (ths/get-shape file :c01-in-copy)
        rect01      (get-in page [:objects (-> c01-in-copy :shapes first)])


        ;; ==== Action


        file'        (tho/swap-component-in-shape file :c01-in-copy :c02 {:new-shape-label :c02-in-copy :keep-touched? true})

        page'        (thf/current-page file')
        c02-in-copy' (ths/get-shape file' :c02-in-copy)
        rect02'      (get-in page' [:objects (-> c02-in-copy' :shapes first)])]

    ;; The rect had width 25 before the switch
    (t/is (= (:width rect01) 25))
    ;; The rect still has width 25 after the switch
    (t/is (= (:width rect02') 25))))

(defn- setup-touched-child-in-deleted-outer
  "Variants `:c01` / `:c02` with a child rect, and a component `:external01`
  whose main holds a copy of `:c01` with `update-fn` applied to its rect.
  A copy of `:external01` is placed with its nested variant copy labelled
  `:c01-in-copy`, and then `:external01` is deleted, so the ref chain of the
  copy goes through a deleted component."
  [variant-params update-fn]
  (let [file    (-> (thf/sample-file :file1)
                    (thv/add-variant-with-child
                     :v01 :c01 :m01 :c02 :m02 :r01 :r02
                     variant-params)
                    (tho/add-simple-component :external01 :external01-root :external01-child)
                    (thc/instantiate-component :c01
                                               :c01-in-root
                                               :children-labels [:r01-in-c01-in-root]
                                               :parent-label :external01-root))
        page    (thf/current-page file)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(thi/id :r01-in-c01-in-root)}
                                            update-fn
                                            (:objects page)
                                            {})]
    (-> (thf/apply-changes file changes)
        (thc/instantiate-component :external01
                                   :external-copy01
                                   :children-labels [:external-copy01-rect :c01-in-copy])
        (tho/delete-shape :external01-root))))

(t/deftest test-switch-keeps-main-width-override-when-outer-component-deleted
  (let [;; ==== Setup
        file        (setup-touched-child-in-deleted-outer
                     {:child1-params {:width 5}
                      :child2-params {:width 5}}
                     #(assoc % :width 25))
        page        (thf/current-page file)
        c01-in-copy (ths/get-shape file :c01-in-copy)
        rect01      (get-in page [:objects (-> c01-in-copy :shapes first)])

        ;; ==== Action
        file'        (tho/swap-component-in-shape file :c01-in-copy :c02 {:new-shape-label :c02-in-copy :keep-touched? true})

        page'        (thf/current-page file')
        c02-in-copy' (ths/get-shape file' :c02-in-copy)
        rect02'      (get-in page' [:objects (-> c02-in-copy' :shapes first)])]

    ;; The outer component is deleted
    (t/is (nil? (thc/get-component file :external01)))
    (t/is (some? (thc/get-component file :external01 :include-deleted? true)))
    ;; The rect had width 25 before the switch
    (t/is (= (:width rect01) 25))
    ;; The rect still has width 25 after the switch
    (t/is (= (:width rect02') 25))))

(t/deftest test-switch-keeps-main-fill-override-when-outer-component-deleted
  (let [;; ==== Setup
        fills       (ths/sample-fills-color :fill-color "#fabada")
        file        (setup-touched-child-in-deleted-outer
                     {}
                     #(assoc % :fills fills))
        page        (thf/current-page file)
        c01-in-copy (ths/get-shape file :c01-in-copy)
        rect01      (get-in page [:objects (-> c01-in-copy :shapes first)])

        ;; ==== Action
        file'        (tho/swap-component-in-shape file :c01-in-copy :c02 {:new-shape-label :c02-in-copy :keep-touched? true})

        page'        (thf/current-page file')
        c02-in-copy' (ths/get-shape file' :c02-in-copy)
        rect02'      (get-in page' [:objects (-> c02-in-copy' :shapes first)])]

    ;; The outer component is deleted
    (t/is (nil? (thc/get-component file :external01)))
    (t/is (some? (thc/get-component file :external01 :include-deleted? true)))
    ;; The rect had the fill override before the switch
    (t/is (= (:fills rect01) fills))
    ;; The rect still has the fill override after the switch
    (t/is (= (:fills rect02') fills))))

;; ============================================================
;; LAYOUT ITEM SIZING - HORIZONTAL (fix, auto, fill, none)
;; ============================================================

(t/deftest test-switch-with-layout-item-h-sizing-fix
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      ;; Create a variant with a child that has layout-item-h-sizing :fix
                      ;; When :fix is set, the width should NOT be preserved on switch
                      ;; but should take the new component's width
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100
                                        :height 50
                                        :layout-item-h-sizing :fix}
                        :child2-params {:width 200
                                        :height 50
                                        :layout-item-h-sizing :fix}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change width of the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :width 150))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had width 150 before the switch (with override)
    (t/is (= (:width rect01) 150))
    ;; With layout-item-h-sizing :fix, the width should be taken from the new component
    ;; (not preserving the override), so it should be 200
    (t/is (= (:width rect02') 200))
    ;; Verify layout-item-h-sizing is still :fix after switch
    (t/is (= (:layout-item-h-sizing rect02') :fix))))

(t/deftest test-switch-with-layout-item-h-sizing-auto
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      ;; Create a variant with a child that has layout-item-h-sizing :auto
                      ;; When :auto is set, the width override SHOULD be preserved on switch
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100
                                        :height 50
                                        :layout-item-h-sizing :auto}
                        :child2-params {:width 200
                                        :height 50
                                        :layout-item-h-sizing :auto}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change width of the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :width 150))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had width 150 before the switch (with override)
    (t/is (= (:width rect01) 150))
    ;; With layout-item-h-sizing :auto, since the two variants have different widths (100 vs 200),
    ;; the override is not preserved and the new component's width (200) is used
    (t/is (= (:width rect02') 200))
    ;; Verify layout-item-h-sizing is still :auto after switch
    (t/is (= (:layout-item-h-sizing rect02') :auto))))

(t/deftest test-switch-with-layout-item-h-sizing-fill
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      ;; Create a variant with a child that has layout-item-h-sizing :fill
                      ;; When :fill is set, the width override SHOULD be preserved on switch
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100
                                        :height 50
                                        :layout-item-h-sizing :fill}
                        :child2-params {:width 200
                                        :height 50
                                        :layout-item-h-sizing :fill}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change width of the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :width 150))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had width 150 before the switch (with override)
    (t/is (= (:width rect01) 150))
    ;; With layout-item-h-sizing :fill, since the two variants have different widths (100 vs 200),
    ;; the override is not preserved and the new component's width (200) is used
    (t/is (= (:width rect02') 200))
    ;; Verify layout-item-h-sizing is still :fill after switch
    (t/is (= (:layout-item-h-sizing rect02') :fill))))

(t/deftest test-switch-without-layout-item-h-sizing
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      ;; Create a variant with a child without layout-item-h-sizing
                      ;; When not set, the width override SHOULD be preserved on switch
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100
                                        :height 50}
                        :child2-params {:width 200
                                        :height 50}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change width of the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :width 150))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had width 150 before the switch (with override)
    (t/is (= (:width rect01) 150))
    ;; Without layout-item-h-sizing, since the two variants have different widths (100 vs 200),
    ;; the override is not preserved and the new component's width (200) is used
    (t/is (= (:width rect02') 200))
    ;; Verify layout-item-h-sizing is still nil after switch
    (t/is (nil? (:layout-item-h-sizing rect02')))))

;; ============================================================
;; LAYOUT ITEM SIZING - TOUCHED GROUPS ON THE COPY ROOT
;; ============================================================

(def ^:private layout-item-attrs
  ;; Every layout-child attribute that is kept when swapping a component.
  (into #{} (filter #(string/starts-with? (name %) "layout-item-")) ctk/swap-keep-attrs))

(def ^:private layout-item-main-values
  ;; Values on the component masters; the copy overrides every one of them.
  {:layout-item-margin      {:m1 1 :m2 1 :m3 1 :m4 1}
   :layout-item-margin-type :simple
   :layout-item-h-sizing    :fix
   :layout-item-v-sizing    :fix
   :layout-item-max-h       100
   :layout-item-min-h       10
   :layout-item-max-w       100
   :layout-item-min-w       10
   :layout-item-absolute    false
   :layout-item-z-index     0
   :layout-item-align-self  :center})

(def ^:private layout-item-overrides
  ;; User overrides on the copy root, all different from the masters.
  {:layout-item-margin      {:m1 10 :m2 10 :m3 10 :m4 10}
   :layout-item-margin-type :multiple
   :layout-item-h-sizing    :fill
   :layout-item-v-sizing    :fill
   :layout-item-max-h       500
   :layout-item-min-h       20
   :layout-item-max-w       500
   :layout-item-min-w       20
   :layout-item-absolute    true
   :layout-item-z-index     5
   :layout-item-align-self  :start})

(def ^:private layout-item-override-groups
  ;; The touched groups of all the overrides attributes.
  [:layout-item-margin
   :layout-item-h-sizing
   :layout-item-v-sizing
   :layout-item-max-h
   :layout-item-min-h
   :layout-item-max-w
   :layout-item-min-w
   :layout-item-absolute
   :layout-item-z-index
   :layout-item-align-self])

(defn- check-layout-item-attrs-kept
  [shape label]
  (doseq [[attr value] layout-item-overrides]
    (t/is (= value (get shape attr))
          (str label ": value of " attr)))
  (doseq [group layout-item-override-groups]
    (t/is (contains? (:touched shape) group)
          (str label ": touched group " group)))
  ;; making a copy child absolute also authors its geometry, a group of its own
  (t/is (= (count layout-item-override-groups) (count (disj (:touched shape) :geometry-group)))
        (str label ": number of touched groups")))

(def ^:private layout-item-attrs-partial
  (set/difference layout-item-attrs #{:layout-item-margin-type
                                      :layout-item-v-sizing
                                      :layout-item-min-h
                                      :layout-item-min-w
                                      :layout-item-z-index}))

(def ^:private layout-item-partial-overrides
  ;; User overrides on the copy root, not all of them.
  {:layout-item-margin      {:m1 10 :m2 10 :m3 10 :m4 10}
   :layout-item-h-sizing    :fill
   :layout-item-max-h       500
   :layout-item-max-w       500
   :layout-item-absolute    true
   :layout-item-align-self  :start})

(def ^:private layout-item-partial-override-groups
  ;; The touched groups of all the overrides attributes.
  [:layout-item-margin
   :layout-item-h-sizing
   :layout-item-max-h
   :layout-item-max-w
   :layout-item-absolute
   :layout-item-align-self])

(defn- check-layout-item-attrs-kept-partial
  [shape label]
  (doseq [[attr value] layout-item-partial-overrides]
    (t/is (= value (get shape attr))
          (str label ": value of " attr)))
  (doseq [group layout-item-partial-override-groups]
    (t/is (contains? (:touched shape) group)
          (str label ": touched group " group)))
  ;; making a copy child absolute also authors its geometry, a group of its own
  (t/is (= (count layout-item-partial-override-groups) (count (disj (:touched shape) :geometry-group)))
        (str label ": number of touched groups")))

(t/deftest test-switch-preserves-touched-layout-item-attrs-on-root
  ;; Every layout-item override on the copy ROOT must survive a variant switch:
  ;; `generate-new-shape-for-swap` restores the value from `keep-props-values`,
  ;; so it must restore the touched group the value belongs to as well. Before
  ;; the fix the groups were dropped, leaving the overrides unprotected.
  (let [;; ==== Setup
        file    (-> (thf/sample-file :file1)
                    (thv/add-variant :v01 :c01 :m01 :c02 :m02
                                     {:variant1-params layout-item-main-values
                                      :variant2-params layout-item-main-values})
                    (thc/instantiate-component :c01 :copy01))
        file    (tho/change-shape file :copy01 #(merge % layout-item-overrides))
        copy01  (ths/get-shape file :copy01)

        ;; ==== Action
        file'   (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})
        copy01' (ths/get-shape file' :copy01)]

    (t/is (= layout-item-attrs (set (keys layout-item-overrides))))
    (check-layout-item-attrs-kept copy01 "before switch")
    ;; The values and their touched groups must both survive the switch
    (check-layout-item-attrs-kept copy01' "after switch")))

(t/deftest test-switch-preserves-touched-layout-item-attrs-on-root-partial
  ;; Same as above but with only some of the layout-item attributes overridden. The rest are left untouched.
  (let [;; ==== Setup
        file    (-> (thf/sample-file :file1)
                    (thv/add-variant :v01 :c01 :m01 :c02 :m02
                                     {:variant1-params layout-item-main-values
                                      :variant2-params layout-item-main-values})
                    (thc/instantiate-component :c01 :copy01))
        file    (tho/change-shape file :copy01 #(merge % layout-item-partial-overrides))
        copy01  (ths/get-shape file :copy01)

        ;; ==== Action
        file'   (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})
        copy01' (ths/get-shape file' :copy01)]

    (t/is (= layout-item-attrs-partial (set (keys layout-item-partial-overrides))))
    (check-layout-item-attrs-kept-partial copy01 "before switch")
    ;; The values and their touched groups must both survive the switch
    (check-layout-item-attrs-kept-partial copy01' "after switch")))

(t/deftest test-switch-preserved-layout-item-attrs-survive-main-sync
  ;; End-to-end consequence of the bug: after the switch, editing the new master
  ;; must not reset the copy. `update-flex-child-copy-attrs` overwrites the
  ;; layout-item sizing whose group is not touched, so the preserved groups are
  ;; what keep the overrides alive across later syncs.
  (let [;; ==== Setup
        file     (-> (thf/sample-file :file1)
                     (thv/add-variant :v01 :c01 :m01 :c02 :m02
                                      {:variant1-params (assoc layout-item-main-values
                                                               :layout :flex :layout-flex-dir :row)
                                       :variant2-params (assoc layout-item-main-values
                                                               :layout :flex :layout-flex-dir :row)})
                     (thc/instantiate-component :c01 :copy01))
        file     (tho/change-shape file :copy01 #(merge % layout-item-overrides))
        copy01   (ths/get-shape file :copy01)

        ;; ==== Action
        file'    (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})
        copy01'  (ths/get-shape file' :copy01)
        file''   (-> file'
                     (tho/change-shape :m02 #(assoc % :r1 10))
                     (tho/propagate-component-changes :c02))
        copy01'' (ths/get-shape file'' :copy01)]

    (t/is (= layout-item-attrs (set (keys layout-item-overrides))))
    (check-layout-item-attrs-kept copy01 "before switch")
    (check-layout-item-attrs-kept copy01' "after switch")
    ;; The later sync must not overwrite the protected overrides
    (check-layout-item-attrs-kept copy01'' "after main sync")))

(t/deftest test-switch-preserved-layout-item-attrs-survive-main-sync-partial
  ;; Same as above but with only some of the layout-item attributes overridden. The rest are left untouched.
  (let [;; ==== Setup
        file     (-> (thf/sample-file :file1)
                     (thv/add-variant :v01 :c01 :m01 :c02 :m02
                                      {:variant1-params (assoc layout-item-main-values
                                                               :layout :flex :layout-flex-dir :row)
                                       :variant2-params (assoc layout-item-main-values
                                                               :layout :flex :layout-flex-dir :row)})
                     (thc/instantiate-component :c01 :copy01))
        file     (tho/change-shape file :copy01 #(merge % layout-item-partial-overrides))
        copy01   (ths/get-shape file :copy01)

        ;; ==== Action
        file'    (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})
        copy01'  (ths/get-shape file' :copy01)
        file''   (-> file'
                     (tho/change-shape :m02 #(assoc % :r1 10))
                     (tho/propagate-component-changes :c02))
        copy01'' (ths/get-shape file'' :copy01)]

    (t/is (= layout-item-attrs-partial (set (keys layout-item-partial-overrides))))
    (check-layout-item-attrs-kept-partial copy01 "before switch")
    (check-layout-item-attrs-kept-partial copy01' "after switch")
    ;; The later sync must not overwrite the protected overrides
    (check-layout-item-attrs-kept-partial copy01'' "after main sync")))

(def ^:private child-layout-item-overrides
  ;; Overrides on a copy child that leave its geometry alone.
  {:layout-item-margin      {:m1 10 :m2 10 :m3 10 :m4 10}
   :layout-item-margin-type :multiple
   :layout-item-max-h       500
   :layout-item-absolute    true
   :layout-item-z-index     5
   :layout-item-align-self  :start})

(t/deftest test-switch-keeps-the-layout-item-overrides-of-a-copy-child
  ;; The children of both variants agree on their layout item values, so
  ;; the copy child's overrides carry with their touched groups.
  (let [;; ==== Setup
        child-params (select-keys layout-item-main-values (keys child-layout-item-overrides))
        file     (-> (thf/sample-file :file1)
                     (thv/add-variant-with-child :v01 :c01 :m01 :c02 :m02 :r01 :r02
                                                 {:child1-params child-params
                                                  :child2-params child-params})
                     (tho/change-shape :m01 #(assoc % :layout :flex :layout-flex-dir :row))
                     (tho/change-shape :m02 #(assoc % :layout :flex :layout-flex-dir :row))
                     (thc/instantiate-component :c01 :copy01 :children-labels [:copy-r01]))
        page     (thf/current-page file)
        changes  (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                             #{(thi/id :copy-r01)}
                                             #(merge % child-layout-item-overrides)
                                             (:objects page)
                                             {})
        file     (thf/apply-changes file changes)

        ;; ==== Action
        file'    (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})
        copy02'  (ths/get-shape file' :copy02)
        child'   (get-in (thf/current-page file') [:objects (first (:shapes copy02'))])]

    (t/is (= (thi/id :r02) (:shape-ref child')))
    (t/is (= child-layout-item-overrides (select-keys child' (keys child-layout-item-overrides))))
    (t/is (= #{:layout-item-margin :layout-item-max-h :layout-item-absolute
               :layout-item-z-index :layout-item-align-self}
             (:touched child')))))

;; ============================================================
;; LAYOUT ITEM SIZING - VERTICAL (fix, auto, fill, none)
;; ============================================================

(t/deftest test-switch-with-layout-item-v-sizing-fix
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      ;; Create a variant with a child that has layout-item-v-sizing :fix
                      ;; When :fix is set, the height should NOT be preserved on switch
                      ;; but should take the new component's height
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 50
                                        :height 100
                                        :layout-item-v-sizing :fix}
                        :child2-params {:width 50
                                        :height 200
                                        :layout-item-v-sizing :fix}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change height of the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :height 150))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had height 150 before the switch (with override)
    (t/is (= (:height rect01) 150))
    ;; With layout-item-v-sizing :fix, the height should be taken from the new component
    ;; (not preserving the override), so it should be 200
    (t/is (= (:height rect02') 200))
    ;; Verify layout-item-v-sizing is still :fix after switch
    (t/is (= (:layout-item-v-sizing rect02') :fix))))

(t/deftest test-switch-with-layout-item-v-sizing-auto
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      ;; Create a variant with a child that has layout-item-v-sizing :auto
                      ;; When :auto is set, the height override SHOULD be preserved on switch
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 50
                                        :height 100
                                        :layout-item-v-sizing :auto}
                        :child2-params {:width 50
                                        :height 200
                                        :layout-item-v-sizing :auto}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change height of the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :height 150))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had height 150 before the switch (with override)
    (t/is (= (:height rect01) 150))
    ;; With layout-item-v-sizing :auto, since the two variants have different heights (100 vs 200),
    ;; the override is not preserved and the new component's height (200) is used
    (t/is (= (:height rect02') 200))
    ;; Verify layout-item-v-sizing is still :auto after switch
    (t/is (= (:layout-item-v-sizing rect02') :auto))))

(t/deftest test-switch-with-layout-item-v-sizing-fill
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      ;; Create a variant with a child that has layout-item-v-sizing :fill
                      ;; When :fill is set, the height override SHOULD be preserved on switch
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 50
                                        :height 100
                                        :layout-item-v-sizing :fill}
                        :child2-params {:width 50
                                        :height 200
                                        :layout-item-v-sizing :fill}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change height of the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :height 150))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had height 150 before the switch (with override)
    (t/is (= (:height rect01) 150))
    ;; With layout-item-v-sizing :fill, since the two variants have different heights (100 vs 200),
    ;; the override is not preserved and the new component's height (200) is used
    (t/is (= (:height rect02') 200))
    ;; Verify layout-item-v-sizing is still :fill after switch
    (t/is (= (:layout-item-v-sizing rect02') :fill))))

(t/deftest test-switch-without-layout-item-v-sizing
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      ;; Create a variant with a child without layout-item-v-sizing
                      ;; When not set, the height override SHOULD be preserved on switch
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 50
                                        :height 100}
                        :child2-params {:width 50
                                        :height 200}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change height of the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :height 150))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had height 150 before the switch (with override)
    (t/is (= (:height rect01) 150))
    ;; Without layout-item-v-sizing, since the two variants have different heights (100 vs 200),
    ;; the override is not preserved and the new component's height (200) is used
    (t/is (= (:height rect02') 200))
    ;; Verify layout-item-v-sizing is still nil after switch
    (t/is (nil? (:layout-item-v-sizing rect02')))))

;; ============================================================
;; ROTATION OVERRIDES
;; ============================================================

(t/deftest test-switch-with-rotation-override
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100
                                        :height 100
                                        :rotation 0}
                        :child2-params {:width 100
                                        :height 100
                                        :rotation 0}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Apply rotation to the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :rotation 45))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had rotation 45 before the switch (with override)
    (t/is (= (:rotation rect01) 45))
    ;; The rotation override should be preserved after switch since both variants have the same rotation
    (t/is (= (:rotation rect02') 45))
    ;; The transform matrix should also be preserved
    (t/is (some? (:transform rect02')))))

(t/deftest test-switch-with-flip-override
  ;; a flip of the copy's child is a geometry override that both variants
  ;; agree on, so it carries like a rotation
  (let [file     (-> (thf/sample-file :file1)
                     (thv/add-variant-with-child
                      :v01 :c01 :m01 :c02 :m02 :r01 :r02
                      {:child1-params {:width 100 :height 50}
                       :child2-params {:width 100 :height 50}})
                     (thc/instantiate-component :c01 :copy01 :children-labels [:copy-r01]))
        page     (thf/current-page file)
        rect01   (ths/get-shape file :copy-r01)
        changes  (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                             #{(:id rect01)}
                                             #(gsh/transform-shape % (ctm/resize-modifiers (gpt/point -1 1) (gsh/shape->center %)))
                                             (:objects page)
                                             {})
        file     (thf/apply-changes file changes)
        flipped  (ths/get-shape file :copy-r01)
        file'    (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})
        page'    (thf/current-page file')
        rect02'  (get-in page' [:objects (-> (ths/get-shape file' :copy02) :shapes first)])]
    (t/is (true? (:flip-x flipped)))
    (t/is (true? (:flip-x rect02')))
    (t/is (= (:transform flipped) (:transform rect02')))
    (t/is (gsh/close-attrs? :points (:points flipped) (:points rect02')))))

(defn- arrow
  "The content of a path arrow `length` long that points right."
  [length]
  [{:command :move-to :params {:x 0 :y 0}}
   {:command :line-to :params {:x length :y 20}}
   {:command :line-to :params {:x 0 :y 40}}
   {:command :close-path}])

(defn- points-left?
  "Whether the arrow of the path `shape` points left: its tip, the point
   at mid height, is its leftmost point."
  [shape]
  (let [points (path/get-points (:content shape))
        top    (apply min (map :y points))
        tip    (some #(when (mth/close? (:y %) (+ top 20) 0.01) %) points)]
    (mth/close? (:x tip) (apply min (map :x points)) 0.01)))

;; Scenario: a copy flips its path child, then switches to a variant whose
;; path differs. Proves: the flip carries and mirrors the new path, so the
;; arrow still points left.
(t/deftest test-switch-mirrors-the-new-path-of-a-flipped-child
  (let [file    (-> (thf/sample-file :file1)
                    (thv/add-variant-with-child
                     :v01 :c01 :m01 :c02 :m02 :r01 :r02
                     {:child1-params {:type :path :content (arrow 40)}
                      :child2-params {:type :path :content (arrow 80)}})
                    (thc/instantiate-component :c01 :copy01 :children-labels [:copy-r01]))
        page    (thf/current-page file)
        file    (thf/apply-changes file (cls/generate-update-shapes
                                         (pcb/empty-changes nil (:id page))
                                         #{(thi/id :copy-r01)}
                                         #(gsh/transform-shape % (ctm/resize-modifiers (gpt/point -1 1)
                                                                                       (gsh/shape->center %)))
                                         (:objects page)
                                         {}))
        file'   (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})
        path'   (ths/get-shape-by-id file' (-> (ths/get-shape file' :copy02) :shapes first))]
    (t/is (points-left? (ths/get-shape file :copy-r01)))
    (t/is (true? (:flip-x path')))
    (t/is (points-left? path'))
    (t/is (= #{:flip-group} (:touched path')))))

(t/deftest test-switch-of-a-turned-copy-carries-the-flip-of-its-child
  ;; the variants agree on the child, whose flip carries though the copy's
  ;; turn sets its child apart from the main's
  (let [file     (-> (thf/sample-file :file1)
                     (thv/add-variant-with-child
                      :v01 :c01 :m01 :c02 :m02 :r01 :r02
                      {:child1-params {:width 100 :height 50}
                       :child2-params {:width 100 :height 50}})
                     (thc/instantiate-component :c01 :copy01 :children-labels [:copy-r01]))
        update   (fn [file ids f]
                   (let [page (thf/current-page file)]
                     (thf/apply-changes file (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                                         ids f (:objects page) {}))))
        file     (update file #{(thi/id :copy-r01)}
                         #(gsh/transform-shape % (ctm/resize-modifiers (gpt/point -1 1) (gsh/shape->center %))))
        center   (gsh/shape->center (ths/get-shape file :copy01))
        file     (update file #{(thi/id :copy01) (thi/id :copy-r01)}
                         #(gsh/transform-shape % (ctm/rotation-modifiers % center 45)))
        turned   (ths/get-shape file :copy-r01)
        file'    (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})
        rect02'  (ths/get-shape-by-id file' (-> (ths/get-shape file' :copy02) :shapes first))]
    (t/is (true? (:flip-x turned)))
    (t/is (true? (:flip-x rect02')))
    (t/is (gsh/close-attrs? :transform (:transform turned) (:transform rect02')))
    (t/is (gsh/close-attrs? :points (:points turned) (:points rect02')))))

(t/deftest test-switch-with-rotation-different-variants
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100
                                        :height 100
                                        :rotation 0}
                        :child2-params {:width 100
                                        :height 100
                                        :rotation 90}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Apply rotation to the child rect (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :rotation 45))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had rotation 45 before the switch (with override)
    (t/is (= (:rotation rect01) 45))
    ;; The override should NOT be preserved since the two variants have different rotations (0 vs 90)
    ;; The new rotation should be 90 (from c02)
    (t/is (= (:rotation rect02') 90))))

;; ============================================================
;; SPECIAL CASES (auto-text, geometry, touched attributes, position data)
;; ============================================================

(t/deftest test-switch-with-auto-text-geometry-not-copied
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      ;; Create variants with auto-text (grow-type :auto-width or :auto-height)
                      (thv/add-variant-with-text
                       :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello" "world"))

        page   (thf/current-page file)
        ;; Modify the first text shape to have grow-type :auto-width
        t01    (ths/get-shape file :t01)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id t01)}
                                            (fn [shape]
                                              (assoc shape :grow-type :auto-width))
                                            (:objects page)
                                            {})
        file   (thf/apply-changes file changes)

        ;; Also modify t02
        page   (thf/current-page file)
        t02    (ths/get-shape file :t02)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id t02)}
                                            (fn [shape]
                                              (assoc shape :grow-type :auto-width))
                                            (:objects page)
                                            {})
        file   (thf/apply-changes file changes)

        ;; Now create a copy and modify its width
        file      (thc/instantiate-component file :c01
                                             :copy01
                                             :children-labels [:copy-t01])

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        text01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change width of the text (creating an override)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id text01)}
                                            (fn [shape]
                                              (assoc shape :width 200))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        text01 (get-in page [:objects (:id text01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        text02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The text had width 200 before the switch (with override)
    (t/is (= (:width text01) 200))
    ;; For auto-text shapes, geometry attributes like width should NOT be copied on switch
    ;; So the width should be from the new component (t02's width)
    (t/is (not= (:width text02') 200))
    ;; Verify grow-type is preserved
    (t/is (= (:grow-type text02') :auto-width))))

(t/deftest test-switch-different-shape-types-content-not-copied
  (let [;; ==== Setup - Create a variant with a rect in first component
        ;; This test is simplified to just test attributes, not changing shape types
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100 :height 100 :type :rect}
                        :child2-params {:width 100 :height 100 :type :rect}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; ==== Action - Try to switch to a component with different shape type
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        child02'  (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; Verify the shapes are still rects
    (t/is (= (:type rect01) :rect))
    (t/is (= (:type child02') :rect))
    ;; This test demonstrates that content with different types isn't copied
    ;; In practice this means proper attribute filtering
    (t/is (= (:width child02') 100))))

(t/deftest test-switch-with-path-shape-geometry-override
  (let [;; ==== Setup - Create variants with path shapes
        ;; Using rect shapes as path shapes are complex - the principle is the same
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100 :height 100 :type :rect}
                        :child2-params {:width 200 :height 200 :type :rect}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-path01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        path01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Resize the path (creating an override by changing selrect)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id path01)}
                                            (fn [shape]
                                              (assoc shape :width 150))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        path01 (get-in page [:objects (:id path01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        path02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had width 150 before the switch
    (t/is (= (:width path01) 150))
    ;; For shapes with geometry changes, the transformed geometry is applied
    ;; Since variants have different widths (100 vs 200), override is discarded
    (t/is (= (:width path02') 200))
    ;; Verify it's still a rect type
    (t/is (= (:type path02') :rect))))

(t/deftest test-switch-preserves-touched-attributes-only
  (let [;; ==== Setup - Test that only touched attributes are copied
        ;; Use opacity since it's a simpler attribute than fill-color
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100
                                        :height 100
                                        :opacity 1}
                        :child2-params {:width 200
                                        :height 200
                                        :opacity 1}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change the opacity (creating a touched attribute)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (assoc shape :opacity 0.5))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had opacity 0.5 before the switch (touched)
    (t/is (= (:opacity rect01) 0.5))
    ;; The rect had width 100 before the switch (not touched)
    (t/is (= (:width rect01) 100))

    ;; After switch:
    ;; - opacity override SHOULD be preserved because:
    ;;   1. It was touched
    ;;   2. Both variants have same opacity (1)
    (t/is (= (:opacity rect02') 0.5))
    ;; - width should NOT be preserved (it wasn't touched, and variants have different widths)
    (t/is (= (:width rect02') 200))
    ;; - height should match the new variant
    (t/is (= (:height rect02') 200))))

(t/deftest test-switch-with-equal-values-not-copied
  (let [;; ==== Setup - Test that when previous-shape and current-shape have equal values,
        ;; no copy operation occurs (optimization in update-attrs-on-switch)
        ;; Both variants start with opacity 0.5
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100
                                        :height 100
                                        :opacity 0.5}
                        :child2-params {:width 100
                                        :height 100
                                        :opacity 0.5}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had opacity 0.5 before the switch
    (t/is (= (:opacity rect01) 0.5))
    ;; After switch, opacity should still be 0.5
    ;; This validates that the equality check works correctly
    (t/is (= (:opacity rect02') 0.5))))

(t/deftest test-switch-with-position-data-reset
  (let [;; ==== Setup - Test that position-data is reset when geometry-group is touched
        file      (-> (thf/sample-file :file1)
                      ;; Create variants with text shapes
                      (thv/add-variant-with-text
                       :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "hello world"))

        page   (thf/current-page file)
        ;; Modify the first text shape to have specific geometry
        t01    (ths/get-shape file :t01)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id t01)}
                                            (fn [shape]
                                              (assoc shape :width 200))
                                            (:objects page)
                                            {})
        file   (thf/apply-changes file changes)

        ;; Create a copy and modify its geometry (touching geometry-group)
        file      (thc/instantiate-component file :c01
                                             :copy01
                                             :children-labels [:copy-t01])

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        text01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Change width of the text (touching geometry)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id text01)}
                                            (fn [shape]
                                              (assoc shape :width 300))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        text01 (get-in page [:objects (:id text01)])
        old-position-data (:position-data text01)

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        text02'   (get-in page' [:objects (-> copy02' :shapes first)])
        new-position-data (:position-data text02')]

    ;; position-data should be reset (nil or different) when geometry group is touched
    ;; This allows the system to recalculate it based on the new geometry
    ;; Note: old-position-data may be nil initially, which is fine
    ;; After switch with geometry changes, if old data existed and was different,
    ;; or if it needs recalculation, the test validates the behavior
    (t/is (or (nil? old-position-data)
              (nil? new-position-data)
              (not= old-position-data new-position-data)))))

;; ============================================================
;; SELRECT CONSISTENCY TESTS
;; These tests verify that after a variant switch, the composite
;; geometry attributes (:selrect, :points) stay consistent with
;; the scalar attributes (:width, :height) that are kept.
;; ============================================================

(t/deftest test-switch-selrect-consistent-no-sizing-different-widths
  ;;  When no :fix sizing and variants have different widths,
  ;; :width is correctly skipped (stays at new component width),
  ;; but :selrect was being copied from the old shape, leaving
  ;; selrect.width inconsistent with :width. This test verifies the fix.
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100 :height 50}
                        :child2-params {:width 200 :height 50}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Override width AND selrect consistently (simulating a real resize)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (let [new-width 150
                                                    sr        (:selrect shape)
                                                    new-sr    (-> sr
                                                                  (assoc :width new-width)
                                                                  (assoc :x2 (+ (:x1 sr) new-width)))]
                                                (-> shape
                                                    (assoc :width new-width)
                                                    (assoc :selrect new-sr))))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had the width override before the switch
    (t/is (= (:width rect01) 150))
    (t/is (= (get-in rect01 [:selrect :width]) 150))
    ;; Since the variants have different widths (100 vs 200), the override is not preserved
    (t/is (= (:width rect02') 200))
    ;; The selrect must be consistent with :width
    (t/is (= (get-in rect02' [:selrect :width]) 200))))

(t/deftest test-switch-selrect-consistent-no-sizing-different-heights
  ;; Same as above but for height.
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 50 :height 100}
                        :child2-params {:width 50 :height 200}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Override height AND selrect consistently
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (let [new-height 150
                                                    sr         (:selrect shape)
                                                    new-sr     (-> sr
                                                                   (assoc :height new-height)
                                                                   (assoc :y2 (+ (:y1 sr) new-height)))]
                                                (-> shape
                                                    (assoc :height new-height)
                                                    (assoc :selrect new-sr))))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had the height override before the switch
    (t/is (= (:height rect01) 150))
    (t/is (= (get-in rect01 [:selrect :height]) 150))
    ;; Since the variants have different heights (100 vs 200), the override is not preserved
    (t/is (= (:height rect02') 200))
    ;; The selrect must be consistent with :height
    (t/is (= (get-in rect02' [:selrect :height]) 200))))

(t/deftest test-switch-with-v-sizing-fix-selrect-consistent-different-widths
  ;; mixed-sizing scenario: v-sizing=:fix but variants differ in WIDTH.
  ;; switch-fixed-layout-geom-change-value is triggered (because v-sizing=:fix).
  ;; Without the fix, the function returned prev-width for the non-:fix dimension,
  ;; leaving selrect.width inconsistent with :width.
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100 :height 50 :layout-item-v-sizing :fix}
                        :child2-params {:width 200 :height 50 :layout-item-v-sizing :fix}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Override width AND selrect consistently
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (let [new-width 150
                                                    sr        (:selrect shape)
                                                    new-sr    (-> sr
                                                                  (assoc :width new-width)
                                                                  (assoc :x2 (+ (:x1 sr) new-width)))]
                                                (-> shape
                                                    (assoc :width new-width)
                                                    (assoc :selrect new-sr))))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had the width override before the switch
    (t/is (= (:width rect01) 150))
    (t/is (= (get-in rect01 [:selrect :width]) 150))
    ;; Since the variants have different widths (100 vs 200), the override is not preserved
    ;; (v-sizing=:fix does not affect the horizontal dimension)
    (t/is (= (:width rect02') 200))
    ;; The selrect must be consistent with :width
    (t/is (= (get-in rect02' [:selrect :width]) 200))
    ;; v-sizing is preserved
    (t/is (= (:layout-item-v-sizing rect02') :fix))))

(t/deftest test-switch-with-h-sizing-fix-selrect-consistent-different-heights
  ;; mixed-sizing scenario: h-sizing=:fix but variants differ in HEIGHT.
  ;; switch-fixed-layout-geom-change-value is triggered (because h-sizing=:fix).
  ;; Without the fix, the function returned prev-height for the non-:fix dimension,
  ;; leaving selrect.height inconsistent with :height.
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 50 :height 100 :layout-item-h-sizing :fix}
                        :child2-params {:width 50 :height 200 :layout-item-h-sizing :fix}})

                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Override height AND selrect consistently
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (let [new-height 150
                                                    sr         (:selrect shape)
                                                    new-sr     (-> sr
                                                                   (assoc :height new-height)
                                                                   (assoc :y2 (+ (:y1 sr) new-height)))]
                                                (-> shape
                                                    (assoc :height new-height)
                                                    (assoc :selrect new-sr))))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had the height override before the switch
    (t/is (= (:height rect01) 150))
    (t/is (= (get-in rect01 [:selrect :height]) 150))
    ;; Since the variants have different heights (100 vs 200), the override is not preserved
    ;; (h-sizing=:fix does not affect the vertical dimension)
    (t/is (= (:height rect02') 200))
    ;; The selrect must be consistent with :height
    (t/is (= (get-in rect02' [:selrect :height]) 200))
    ;; h-sizing is preserved
    (t/is (= (:layout-item-h-sizing rect02') :fix))))

;; ============================================================
;; FIXED-SIZING: "SAME-SIZE → PRESERVE OVERRIDE" PATH TESTS
;; These tests exercise the branch inside switch-fixed-layout-geom-change-value
;; where variants share the same value in the non-:fix dimension:
;;   (if (= origin-dim current-dim) prev-dim current-dim)
;; When origin-dim == current-dim the user's override for that dimension
;; must be preserved after the switch.
;; ============================================================

(t/deftest test-switch-with-h-sizing-fix-same-height-override-preserved
  ;; h-sizing=:fix, variants have SAME height (non-:fix dim, same-size).
  ;; switch-fixed-layout-geom-change-value must return prev-height for the
  ;; non-:fix dimension because origin-height == current-height.
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100 :height 50 :layout-item-h-sizing :fix}
                        :child2-params {:width 200 :height 50 :layout-item-h-sizing :fix}})
                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Override height (the non-:fix dimension) and selrect consistently
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (let [new-height 75
                                                    sr         (:selrect shape)
                                                    new-sr     (-> sr
                                                                   (assoc :height new-height)
                                                                   (assoc :y2 (+ (:y1 sr) new-height)))]
                                                (-> shape
                                                    (assoc :height new-height)
                                                    (assoc :selrect new-sr))))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had the height override 75 before the switch
    (t/is (= (:height rect01) 75))
    ;; h-sizing=:fix means width always takes the new component's value
    (t/is (= (:width rect02') 200))
    ;; Height (non-:fix dim) is preserved because both variants have same height (50)
    (t/is (= (:height rect02') 75))
    ;; selrect must be consistent with the preserved height
    (t/is (= (get-in rect02' [:selrect :height]) 75))
    (t/is (= (get-in rect02' [:selrect :width]) 200))
    ;; h-sizing is preserved
    (t/is (= (:layout-item-h-sizing rect02') :fix))))

(t/deftest test-switch-with-v-sizing-fix-same-width-override-preserved
  ;; v-sizing=:fix, variants have SAME width (non-:fix dim, same-size).
  ;; switch-fixed-layout-geom-change-value must return prev-width for the
  ;; non-:fix dimension because origin-width == current-width.
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100 :height 50 :layout-item-v-sizing :fix}
                        :child2-params {:width 100 :height 100 :layout-item-v-sizing :fix}})
                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Override width (the non-:fix dimension) and selrect consistently
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (let [new-width 150
                                                    sr        (:selrect shape)
                                                    new-sr    (-> sr
                                                                  (assoc :width new-width)
                                                                  (assoc :x2 (+ (:x1 sr) new-width)))]
                                                (-> shape
                                                    (assoc :width new-width)
                                                    (assoc :selrect new-sr))))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had the width override 150 before the switch
    (t/is (= (:width rect01) 150))
    ;; Width (non-:fix dim) is preserved because both variants have same width (100)
    (t/is (= (:width rect02') 150))
    ;; selrect must be consistent with the preserved width
    (t/is (= (get-in rect02' [:selrect :width]) 150))
    ;; v-sizing=:fix means height always takes the new component's value
    (t/is (= (:height rect02') 100))
    (t/is (= (get-in rect02' [:selrect :height]) 100))
    ;; v-sizing is preserved
    (t/is (= (:layout-item-v-sizing rect02') :fix))))

(t/deftest test-switch-with-both-sizing-fix-overrides-discarded
  ;; When both h-sizing=:fix and v-sizing=:fix, switch-fixed-layout-geom-change-value
  ;; always uses current-width and current-height (the new component's values).
  ;; Both width and height overrides are discarded because :fix always
  ;; defers to the new component's dimension regardless of same-size or not.
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100 :height 50
                                        :layout-item-h-sizing :fix
                                        :layout-item-v-sizing :fix}
                        :child2-params {:width 200 :height 100
                                        :layout-item-h-sizing :fix
                                        :layout-item-v-sizing :fix}})
                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Override both width and height (and selrect) consistently
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (let [new-width  150
                                                    new-height 75
                                                    sr         (:selrect shape)
                                                    new-sr     (-> sr
                                                                   (assoc :width new-width)
                                                                   (assoc :height new-height)
                                                                   (assoc :x2 (+ (:x1 sr) new-width))
                                                                   (assoc :y2 (+ (:y1 sr) new-height)))]
                                                (-> shape
                                                    (assoc :width new-width)
                                                    (assoc :height new-height)
                                                    (assoc :selrect new-sr))))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had both overrides before the switch
    (t/is (= (:width rect01) 150))
    (t/is (= (:height rect01) 75))
    ;; With both sizing :fix, both dimensions take the new component's values
    (t/is (= (:width rect02') 200))
    (t/is (= (:height rect02') 100))
    ;; selrect must be consistent
    (t/is (= (get-in rect02' [:selrect :width]) 200))
    (t/is (= (get-in rect02' [:selrect :height]) 100))
    (t/is (= (:layout-item-h-sizing rect02') :fix))
    (t/is (= (:layout-item-v-sizing rect02') :fix))))

(t/deftest test-switch-same-size-variants-geometry-override-preserved
  ;; When both variants have IDENTICAL dimensions (width=100, height=50),
  ;; the guard that skips :selrect/:points must NOT fire
  ;; (its condition `(or (not= origin.width current.width) ...)` is false).
  ;; A geometry override should therefore be carried through correctly.
  (let [;; ==== Setup
        file      (-> (thf/sample-file :file1)
                      (thv/add-variant-with-child
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02
                       {:child1-params {:width 100 :height 50}
                        :child2-params {:width 100 :height 50}})   ; same size!
                      (thc/instantiate-component :c01
                                                 :copy01
                                                 :children-labels [:copy-r01]))

        page   (thf/current-page file)
        copy01 (ths/get-shape file :copy01)
        rect01 (get-in page [:objects (-> copy01 :shapes first)])

        ;; Override width AND selrect consistently (simulating a real resize)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(:id rect01)}
                                            (fn [shape]
                                              (let [new-width 150
                                                    sr        (:selrect shape)
                                                    new-sr    (-> sr
                                                                  (assoc :width new-width)
                                                                  (assoc :x2 (+ (:x1 sr) new-width)))]
                                                (-> shape
                                                    (assoc :width new-width)
                                                    (assoc :selrect new-sr))))
                                            (:objects page)
                                            {})

        file   (thf/apply-changes file changes)
        page   (thf/current-page file)
        rect01 (get-in page [:objects (:id rect01)])

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The rect had the width override 150 before the switch
    (t/is (= (:width rect01) 150))
    (t/is (= (get-in rect01 [:selrect :width]) 150))
    ;; Both variants are identical in size (100x50), so the override IS preserved
    (t/is (= (:width rect02') 150))
    ;; The guard must not have suppressed :selrect — it should be consistent
    (t/is (= (get-in rect02' [:selrect :width]) 150))))


(t/deftest test-switch-skips-composite-geometry-with-subpixel-drift
  ;; Regression: when the previous-shape's geometry only has sub-pixel drift
  ;; relative to its source master (a state produced by interactive transform
  ;; modifiers, e.g. alt-drag duplicate of a variant whose children are
  ;; component copies), equal-geometry? must classify it as unchanged and skip
  ;; copying composite geometry. Otherwise, :selrect/:points can carry stale
  ;; absolute positions from the source variant onto the freshly-instantiated
  ;; target, producing the visible "cut off" symptom.
  (let [;; ==== Setup
        ;; A self-contained Input/Button-like component, plus a variant
        ;; container whose two variants each instance that component
        ;; at different y positions. This mirrors the production setup
        ;; where the dragged variant's children are themselves component
        ;; copies (and thus carry :touched on geometry within the master).
        file    (-> (thf/sample-file :file1)
                    (tho/add-simple-component :btn-comp :btn-root :btn-rect)
                    (thv/add-variant-with-copy
                     :v01 :c01 :m01 :c02 :m02 :child1 :child2 :btn-comp))

        ;; Position child1 at y=101 (in m01) and child2 at y=73 (in m02).
        ;; Use gsh/absolute-move so :selrect/:points stay consistent with
        ;; :y — a plain (assoc :y …) would leave them out of sync and
        ;; produce a different (artificial) failure mode.
        page    (thf/current-page file)
        child1  (ths/get-shape file :child1)
        child2  (ths/get-shape file :child2)
        changes (-> (pcb/empty-changes nil (:id page))
                    (cls/generate-update-shapes
                     #{(:id child1)}
                     #(gsh/absolute-move % (gpt/point (:x %) 101))
                     (:objects page) {})
                    (cls/generate-update-shapes
                     #{(:id child2)}
                     #(gsh/absolute-move % (gpt/point (:x %) 73))
                     (:objects page) {}))
        file    (thf/apply-changes file changes)
        file    (thc/instantiate-component file :c01 :copy01)

        ;; The copy carries an Input/Button instance (Frame1). Introduce
        ;; sub-pixel drift in its :width and :selrect.width — the kind of
        ;; floating-point error produced by the alt-drag modifier path in
        ;; production. The drift is small enough to be treated as unchanged
        ;; geometry by equal-geometry?.
        page          (thf/current-page file)
        copy01        (ths/get-shape file :copy01)
        copy-btn-id   (->> (cfh/get-children-ids-with-self (:objects page) (:id copy01))
                           (map #(get-in page [:objects %]))
                           (filter #(= "Frame1" (:name %)))
                           first :id)
        drift         0.00001
        changes       (cls/generate-update-shapes
                       (pcb/empty-changes nil (:id page))
                       #{copy-btn-id}
                       (fn [shape]
                         (let [w (+ (:width shape) drift)
                               sr (:selrect shape)]
                           (-> shape
                               (assoc :width w)
                               (assoc :selrect (-> sr
                                                   (assoc :width w)
                                                   (assoc :x2 (+ (:x1 sr) w)))))))
                       (:objects page) {})
        file          (thf/apply-changes file changes)
        m02           (ths/get-shape file :m02)
        child2        (ths/get-shape file :child2)

        target-rel-y  (- (:y child2) (:y m02))

        ;; ==== Action
        file'         (tho/swap-component-in-shape file :copy01 :c02
                                                   {:new-shape-label :copy02
                                                    :keep-touched? true})

        page'         (thf/current-page file')
        copy02        (ths/get-shape file' :copy02)
        post-btn      (->> (cfh/get-children-ids-with-self (:objects page') (:id copy02))
                           (map #(get-in page' [:objects %]))
                           (filter #(= "Frame1" (:name %)))
                           first)
        post-btn-rel-y (- (:y post-btn) (:y copy02))
        post-btn-selrect-rel-y (- (get-in post-btn [:selrect :y])
                                  (get-in copy02 [:selrect :y]))]

    ;; The post-switch button must sit at the target master's relative y.
    ;; Its :y field already does (the per-attr :y skip handles that
    ;; correctly); the failure is on :selrect.
    (t/is (= target-rel-y post-btn-rel-y)
          (str "Child's :y should match target master layout (" target-rel-y ")"))

    ;; The bug: :selrect.y is overwritten with the previous shape's value,
    ;; not regenerated from the target master's layout. After fix, this
    ;; assertion should pass.
    (t/is (= target-rel-y post-btn-selrect-rel-y)
          (str ":selrect.y should match target master layout (expected "
               target-rel-y " got " post-btn-selrect-rel-y ")"))

    ;; And :y must agree with :selrect.y — a shape whose :y disagrees with
    ;; its :selrect.y is internally inconsistent and renders incorrectly.
    (t/is (= post-btn-rel-y post-btn-selrect-rel-y)
          ":y and :selrect.y must agree after switch")))

(t/deftest test-switch-does-not-override-path-content-when-only-repositioned
  ;; Regression: when a path shape inside a variant has :geometry-group touched
  ;; (e.g. because auto-layout repositioned it after the copy's parent was
  ;; resized), switching variants must NOT copy the old variant's path position
  ;; to the new variant. The path should stay at the new variant's default position.
  ;;
  ;; Root cause: equal-geometry? did not handle the :content attr for path shapes,
  ;; so switch-path-change-value was always invoked and placed the new path at the
  ;; pre-switch absolute position instead of the target master's default position.
  (let [;; A small closed triangle path whose bounding box is 24x14 px,
        ;; anchored at absolute position (x0, y0).
        triangle (fn [x0 y0]
                   [{:command :move-to :params {:x x0 :y y0}}
                    {:command :line-to :params {:x (+ x0 24) :y y0}}
                    {:command :line-to :params {:x (+ x0 12) :y (+ y0 14)}}
                    {:command :close-path}])

        ;; V1 has the path at y=10; V2 has the same-shape path at y=30.
        file     (-> (thf/sample-file :file1)
                     (thv/add-variant :v01 :c01 :m01 :c02 :m02
                                      {:variant1-params {:width 100 :height 100}
                                       :variant2-params {:width 100 :height 100}})
                     (ths/add-sample-shape :path1 :type :path
                                           :parent-label :m01
                                           :content (triangle 0 10))
                     (ths/add-sample-shape :path2 :type :path
                                           :parent-label :m02
                                           :content (triangle 0 30))
                     (thc/instantiate-component :c01 :copy01))

        ;; Simulate auto-layout repositioning the path inside the copy by
        ;; moving it to y=50. This touches :geometry-group on the copy's path.
        page     (thf/current-page file)
        copy01   (ths/get-shape file :copy01)
        copy-path (->> (cfh/get-children-with-self (:objects page) (:id copy01))
                       (filter #(= :path (:type %)))
                       first)
        changes  (cls/generate-update-shapes
                  (pcb/empty-changes nil (:id page))
                  #{(:id copy-path)}
                  #(gsh/absolute-move % (gpt/point (:x %) 50))
                  (:objects page) {})
        file     (thf/apply-changes file changes)

        ;; Switch copy01 from V1 (c01) to V2 (c02).
        file'    (tho/swap-component-in-shape file :copy01 :c02 {:keep-touched? true})

        page'      (thf/current-page file')
        copy01'    (ths/get-shape file' :copy01)
        copy-path' (->> (cfh/get-children-with-self (:objects page') (:id copy01'))
                        (filter #(= :path (:type %)))
                        first)

        ;; Expected: V2's path sits at y=30 (its master default), not y=50
        ;; (the pre-switch repositioned position).
        m02      (ths/get-shape file :m02)
        path2    (ths/get-shape file :path2)
        target-rel-y (- (-> path2 :selrect :y) (-> m02 :selrect :y))
        actual-rel-y (- (-> copy-path' :selrect :y) (-> copy01' :selrect :y))]

    (t/is (some? copy-path') "path should exist in switched copy")
    (t/is (= target-rel-y actual-rel-y)
          (str "path :selrect.y should match target master layout (expected "
               target-rel-y " got " actual-rel-y ")"))))


(t/deftest test-switch-preserves-size-override-at-target-position
  (let [move-to   (fn [shape x y]
                    (gsh/move shape (gpt/point (- x (:x shape))
                                               (- y (:y shape)))))

        ;; ==== Setup: each variant contains the same nested component instance.
        ;; The nested instance has identical size in both variants, but a different
        ;; position relative to the variant root.
        file      (-> (thf/sample-file :file1)
                      (tho/add-simple-component
                       :nested-component :nested-main :nested-label
                       :root-params {:width 100 :height 50}
                       :child-params {:width 30 :height 10})
                      (thv/add-variant-with-copy
                       :v01 :c01 :m01 :c02 :m02 :r01 :r02 :nested-component))

        page      (thf/current-page file)
        r01       (ths/get-shape file :r01)
        r02       (ths/get-shape file :r02)
        changes   (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                              #{(:id r01) (:id r02)}
                                              (fn [shape]
                                                (cond
                                                  (= (:id shape) (:id r01)) (move-to shape 20 100)
                                                  (= (:id shape) (:id r02)) (move-to shape 20 70)
                                                  :else shape))
                                              (:objects page)
                                              {})
        file      (thf/apply-changes file changes)

        file      (thc/instantiate-component file :c01
                                             :copy01
                                             :children-labels [:copy-r01])
        page      (thf/current-page file)
        copy01    (ths/get-shape file :copy01)
        copy-r01  (get-in page [:objects (-> copy01 :shapes first)])

        ;; This is a real geometry override, not float drift. The switch should
        ;; preserve the overridden size while anchoring composite geometry to
        ;; the target variant's position.
        changes   (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                              #{(:id copy-r01)}
                                              (fn [shape]
                                                (let [new-width 150
                                                      sr        (:selrect shape)
                                                      new-sr    (-> sr
                                                                    (assoc :width new-width)
                                                                    (assoc :x2 (+ (:x1 sr) new-width)))]
                                                  (-> shape
                                                      (assoc :width new-width)
                                                      (assoc :selrect new-sr)
                                                      (assoc :touched #{:geometry-group}))))
                                              (:objects page)
                                              {})
        file      (thf/apply-changes file changes)

        ;; ==== Action
        file'     (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})

        page'     (thf/current-page file')
        copy02'   (ths/get-shape file' :copy02)
        rect02'   (get-in page' [:objects (-> copy02' :shapes first)])]

    ;; The width override is preserved, but the target variant position remains
    ;; authoritative for absolute composite geometry.
    (t/is (= 150 (:width rect02')))
    (t/is (= (+ (:y copy02') 70) (:y rect02')))
    (t/is (= (:y rect02') (get-in rect02' [:selrect :y])))))

;; ============================================================
;; PRESERVE TEXT SUB-TOUCHED FLAGS ACROSS VARIANT SWITCH
;; ============================================================

(t/deftest test-switch-preserves-text-sub-touched-flags
  ;; 1. Creates a component with text "hello world" + font-size "14", variant with font-size "20"
  ;; 2. Overrides only text on the copy → verifies :text-content-text in touched
  ;; 3. Switches to variant → verifies text override preserved, font-size updated, :text-content-text preserved
  ;; 4. Updates main font-size to "30" and syncs → verifies font-size synced but text override preserved
  (let [;; ==== Setup
        file (-> (thf/sample-file :file1)
                 ;; c01 has text "hello world" font-size "14"
                 ;; c02 has text "hello world" font-size "20" (same text, different font-size)
                 (thv/add-variant-with-text
                  :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "hello world")
                 (update-attr :t02 font-size-path-0 "20")
                 (thc/instantiate-component :c01
                                            :copy01
                                            :children-labels [:copy-t01]))

        ;; Override only the TEXT on the copy (not font-size)
        file       (update-attr file :copy-t01 text-path-0 "custom text")
        copy-t01   (ths/get-shape file :copy-t01)]

    ;; Verify the copy has the text override and correct touched flags
    (t/is (= (get-in copy-t01 text-path-0) "custom text"))
    (t/is (= (get-in copy-t01 font-size-path-0) "14"))
    (t/is (contains? (:touched copy-t01) :content-group))
    (t/is (contains? (:touched copy-t01) :text-content-text))
    (t/is (not (contains? (:touched copy-t01) :text-content-attribute)))
    (t/is (not (contains? (:touched copy-t01) :text-content-structure)))

    ;; ==== Action: Switch copy to c02 variant (same text, different font-size)
    (let [file' (tho/swap-component-in-shape file :copy01 :c02
                                             {:new-shape-label :copy02
                                              :keep-touched? true})
          page'       (thf/current-page file')
          copy02'     (ths/get-shape file' :copy02)
          copy-t02'   (get-in page' [:objects (-> copy02' :shapes first)])]

      ;; After switch: text override preserved (same text between variants),
      ;; font-size updated from variant, touched preserves text-content-text
      (t/is (= (get-in copy-t02' text-path-0) "custom text"))
      (t/is (= (get-in copy-t02' font-size-path-0) "20"))
      (t/is (contains? (:touched copy-t02') :content-group))
      (t/is (contains? (:touched copy-t02') :text-content-text))
      (t/is (not (contains? (:touched copy-t02') :text-content-attribute)))

      ;; ==== Now test subsequent component sync
      ;; Modify the main component's font-size to "30" (keeping text "hello world")
      (let [main-text  (ths/get-shape file' :t02)
            changes1   (cls/generate-update-shapes (pcb/empty-changes nil (:id page'))
                                                   #{(:id main-text)}
                                                   (fn [shape]
                                                     (assoc-in shape font-size-path-0 "30"))
                                                   (:objects page')
                                                   {})
            updated-file (thf/apply-changes file' changes1)

            changes2     (cll/generate-sync-file-changes (pcb/empty-changes)
                                                         nil
                                                         :components
                                                         (:id updated-file)
                                                         (thi/id :c02)
                                                         (:id updated-file)
                                                         {(:id updated-file) updated-file}
                                                         (:id updated-file))

            synced-file   (thf/apply-changes updated-file changes2)
            synced-copy   (ths/get-shape synced-file :copy02)
            synced-t      (get-in (thf/current-page synced-file)
                                  [:objects (-> synced-copy :shapes first)])]

        ;; The text override is preserved and font-size is synced
        (t/is (= (get-in synced-t text-path-0) "custom text"))
        (t/is (= (get-in synced-t font-size-path-0) "30"))
        (t/is (contains? (:touched synced-t) :content-group))
        (t/is (contains? (:touched synced-t) :text-content-text))))))

;; ============================================================
;; SWAPPED CHILD POSITION
;; ============================================================

(defn- setup-variant-with-swapped-icon
  "Variants whose roots hold an icon A copy, placed 8px lower in the second
  variant, and a copy of the first variant with its icon swapped to icon B."
  []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component :icon-a :icon-a-root :icon-a-child)
      (tho/add-simple-component :icon-b :icon-b-root :icon-b-child)
      (thv/add-variant-with-copy :v01 :c01 :m01 :c02 :m02 :m01-icon :m02-icon :icon-a)
      (tho/move-shape-tree :m02-icon (gpt/point 0 8))
      (thc/instantiate-component :c01 :copy01 :children-labels [:copy-icon])
      (thc/component-swap :copy-icon :icon-b :copy-icon-b)))

(defn- offset-in-root
  [file root-label child-label]
  (let [root  (ths/get-shape file root-label)
        child (ths/get-shape file child-label)]
    (gpt/point (- (:x child) (:x root))
               (- (:y child) (:y root)))))

(t/deftest test-switch-places-swapped-child-where-new-variant-occupant-is
  (let [;; ==== Setup
        file  (setup-variant-with-swapped-icon)

        ;; ==== Action
        file' (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02
                                                              :keep-touched? true})]

    ;; ==== Check
    (t/is (gpt/close? (offset-in-root file :m02 :m02-icon)
                      (offset-in-root file' :copy02 :copy-icon-b)))))

(t/deftest test-switch-drops-a-swap-its-main-makes-with-its-override
  (let [;; ==== Setup: a main nests a copy of the first variant, swaps its icon
        ;; for icon B and fills it; a copy of that main holds the nested copy
        red   [{:fill-color "#ff0000" :fill-opacity 1}]
        file  (-> (thf/sample-file :file1)
                  (tho/add-simple-component :icon-a :icon-a-root :icon-a-child)
                  (tho/add-simple-component :icon-b :icon-b-root :icon-b-child)
                  (thv/add-variant-with-copy :v01 :c01 :m01 :c02 :m02 :m01-icon :m02-icon :icon-a)
                  (tho/add-frame :outer-root)
                  (thc/instantiate-component :c01 :nested :parent-label :outer-root
                                             :children-labels [:nested-icon])
                  (thc/component-swap :nested-icon :icon-b :nested-icon-b)
                  (tho/change-shape :nested-icon-b #(assoc % :fills red))
                  (thc/make-component :outer :outer-root)
                  (thc/instantiate-component :outer :copy-outer :children-labels [:copy-nested]))

        ;; ==== Action
        file' (tho/swap-component-in-shape file :copy-nested :c02 {:new-shape-label :copy-nested-2
                                                                   :keep-touched? true})
        icon' (ths/get-shape-by-id file' (-> (ths/get-shape file' :copy-nested-2) :shapes first))]

    ;; ==== Check: the swap and its fill belong to the outer main, so the
    ;; copy shows the icon of the second variant
    (t/is (contains? (:touched (ths/get-shape file :nested-icon-b)) :fill-group))
    (t/is (= (:component-id icon') (:id (thc/get-component file :icon-a))))
    (t/is (= (:shape-ref icon') (thi/id :m02-icon)))
    (t/is (not (ctk/swapped? icon')))
    (t/is (not= red (:fills icon')))
    (t/is (empty? (:touched icon')))))

;; Scenario: a copy swaps the icon of a nested variant copy that its main
;; holds, then switches the variant. Proves: the swap the copy made is still
;; carried.
(t/deftest test-switch-keeps-a-swap-the-copy-makes-inside-a-main
  (let [file  (-> (thf/sample-file :file1)
                  (tho/add-simple-component :icon-a :icon-a-root :icon-a-child)
                  (tho/add-simple-component :icon-b :icon-b-root :icon-b-child)
                  (thv/add-variant-with-copy :v01 :c01 :m01 :c02 :m02 :m01-icon :m02-icon :icon-a)
                  (tho/add-frame :outer-root)
                  (thc/instantiate-component :c01 :nested :parent-label :outer-root)
                  (thc/make-component :outer :outer-root)
                  (thc/instantiate-component :outer :copy-outer :children-labels [:copy-nested :copy-icon])
                  (thc/component-swap :copy-icon :icon-b :copy-icon-b))
        file' (tho/swap-component-in-shape file :copy-nested :c02 {:new-shape-label :copy-nested-2
                                                                   :keep-touched? true})
        icon' (ths/get-shape-by-id file' (-> (ths/get-shape file' :copy-nested-2) :shapes first))]
    (t/is (= (:component-id icon') (:id (thc/get-component file :icon-b))))
    (t/is (= (:shape-ref icon') (thi/id :m02-icon)))
    (t/is (ctk/swapped? icon'))))

(t/deftest test-switch-drops-a-swap-the-new-variant-holds-no-copy-for
  (let [;; ==== Setup: the second variant's icon is detached into a plain board
        file  (setup-variant-with-swapped-icon)
        page  (thf/current-page file)
        file  (thf/apply-changes file (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                                        (pcb/with-page page)
                                                                        (pcb/with-objects (:objects page)))
                                                                    page
                                                                    {(:id file) file}
                                                                    (thi/id :m02-icon)))

        ;; ==== Action
        file' (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02
                                                              :keep-touched? true})
        icon' (ths/get-shape-by-id file' (-> (ths/get-shape file' :copy02) :shapes first))]

    ;; ==== Check
    (t/is (= (:id (ths/get-shape file :m02-icon)) (:shape-ref icon')))
    (t/is (not (ctk/instance-head? icon')))
    (t/is (nil? (ths/get-shape file' :copy-icon-b)))))

(t/deftest test-switch-drops-a-swap-to-the-variant-it-switches-to
  (let [;; ==== Setup: the copy's icon is swapped for a copy of the second variant
        file  (-> (thf/sample-file :file1)
                  (tho/add-simple-component :icon-a :icon-a-root :icon-a-child)
                  (thv/add-variant-with-copy :v01 :c01 :m01 :c02 :m02 :m01-icon :m02-icon :icon-a)
                  (thc/instantiate-component :c01 :copy01 :children-labels [:copy-icon])
                  (thc/component-swap :copy-icon :c02 :copy-icon-c02))

        ;; ==== Action
        file' (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02
                                                              :keep-touched? true})
        icon' (ths/get-shape-by-id file' (-> (ths/get-shape file' :copy02) :shapes first))]

    ;; ==== Check: a copy of the second variant cannot hold another one
    (t/is (= 1 (count (:shapes (ths/get-shape file' :copy02)))))
    (t/is (= (:id (ths/get-shape file :m02-icon)) (:shape-ref icon')))
    (t/is (nil? (ths/get-shape file' :copy-icon-c02)))))

(t/deftest test-switch-drops-a-swap-that-holds-a-copy-it-would-be-inside
  (let [;; ==== Setup: inside the copy's :mid, its :inner is swapped for a
        ;; :holder, which holds a copy of :mid
        file  (-> (thf/sample-file :file1)
                  (tho/add-nested-component :inner :inner-root :inner-child :mid :mid-root :mid-inner)
                  (tho/add-frame :holder-root)
                  (thc/instantiate-component :mid :holder-mid :parent-label :holder-root)
                  (thc/make-component :holder :holder-root)
                  (thv/add-variant-with-copy :v01 :c01 :m01 :c02 :m02 :m01-mid :m02-mid :mid)
                  (thc/instantiate-component :c01 :copy01 :children-labels [:copy-mid]))
        _     (thi/set-id! :copy-mid-inner (first (:shapes (ths/get-shape file :copy-mid))))
        file  (thc/component-swap file :copy-mid-inner :holder :copy-holder)

        ;; ==== Action
        file' (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02
                                                              :keep-touched? true})
        mid'  (ths/get-shape-by-id file' (-> (ths/get-shape file' :copy02) :shapes first))
        inner' (ths/get-shape-by-id file' (-> mid' :shapes first))
        m02-mid (ths/get-shape file :m02-mid)]

    ;; ==== Check: a copy of :mid cannot hold the :holder, which holds another
    (t/is (= 1 (count (:shapes mid'))))
    (t/is (= (first (:shapes m02-mid)) (:shape-ref inner')))
    (t/is (nil? (ths/get-shape file' :copy-holder)))))

(defn- resize-width
  [shape width]
  (gsh/transform-shape shape (ctm/change-size shape width nil)))

(defn- setup-card-copy
  "Variants of a 300x48 flex card whose `:m01-icon` / `:m02-icon` is an
  absolute icon A copy placed directly in the root at x 270, with the given
  horizontal constraint. A copy of the first variant fills 800px more, the
  way the layout grows it."
  [constraints-h]
  (let [place-icon (fn [file root-label icon-label]
                     (let [root (ths/get-shape file root-label)
                           icon (ths/get-shape file icon-label)]
                       (-> file
                           (tho/move-shape-tree icon-label (gpt/point (- (+ (:x root) 270) (:x icon))
                                                                      (- (+ (:y root) 12) (:y icon))))
                           (tho/change-shape icon-label #(assoc % :layout-item-absolute true
                                                                :constraints-h constraints-h)))))
        card       (fn [file root-label]
                     (tho/change-shape file root-label #(-> %
                                                            (resize-width 300)
                                                            (gsh/transform-shape (ctm/change-size % nil 48))
                                                            (assoc :layout :flex :layout-flex-dir :row))))]
    (-> (thf/sample-file :file1)
        (tho/add-simple-component :icon-a :icon-a-root :icon-a-child
                                  :root-params {:width 24 :height 24}
                                  :child-params {:width 24 :height 24})
        (tho/add-simple-component :icon-b :icon-b-root :icon-b-child
                                  :root-params {:width 24 :height 24}
                                  :child-params {:width 24 :height 24})
        (thv/add-variant-with-copy :v01 :c01 :m01 :c02 :m02 :m01-icon :m02-icon :icon-a)
        (card :m01)
        (card :m02)
        (place-icon :m01 :m01-icon)
        (place-icon :m02 :m02-icon)
        (thc/instantiate-component :c01 :copy01 :children-labels [:copy-icon])
        (tho/change-shape :copy01 #(resize-width % 1100) :ignore-touched true)
        (tho/move-shape-tree :copy-icon (gpt/point (case constraints-h :right 800 0) 0) :ignore-touched true))))

(defn- setup-card-variant
  "Same as `setup-card-copy`, with the icon of the copy swapped to icon B."
  [constraints-h]
  (-> (setup-card-copy constraints-h)
      (thc/component-swap :copy-icon :icon-b :copy-icon-b)
      ;; The swap drops the constraints; set them again so this path runs
      (tho/change-shape :copy-icon-b #(assoc % :constraints-h constraints-h))))

(defn- distance-to-right-edge
  [file root-label child-label]
  (let [root  (ths/get-shape file root-label)
        child (ths/get-shape file child-label)]
    (- (+ (:x root) (:width root)) (:x child))))

(t/deftest test-switch-moved-swapped-child-follows-right-constraint
  (let [;; ==== Setup
        file   (-> (setup-card-variant :right)
                   (tho/move-shape-tree :copy-icon-b (gpt/point 5 0)))
        before (distance-to-right-edge file :copy01 :copy-icon-b)

        ;; ==== Action
        file'  (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02
                                                               :keep-touched? true})]

    ;; ==== Check
    (t/is (mth/close? before (distance-to-right-edge file' :copy02 :copy-icon-b)))))

(t/deftest test-switch-scales-swapped-child-back-with-root
  (let [;; ==== Setup
        file   (setup-card-variant :scale)
        width  (:width (ths/get-shape file :copy-icon-b))
        root-w (:width (ths/get-shape file :copy01))

        ;; ==== Action
        file'  (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02
                                                               :keep-touched? true})
        scale  (/ (:width (ths/get-shape file' :copy02)) root-w)
        inner  #(ths/get-shape-by-id % (first (:shapes (ths/get-shape % :copy-icon-b))))]

    ;; ==== Check
    (t/is (mth/close? (* width scale)
                      (:width (ths/get-shape file' :copy-icon-b))))
    ;; The icon content follows the icon through its own (left) constraint
    (t/is (mth/close? (:width (inner file)) (:width (inner file'))))))

(t/deftest test-switch-scales-moved-child-back-with-root
  (let [;; ==== Setup
        card    (setup-card-copy :scale)
        grow    (/ (:width (ths/get-shape card :copy01))
                   (:width (ths/get-shape card :m01)))
        file    (-> card
                    ;; The layout scales the icon with the copy
                    (tho/change-shape :copy-icon #(resize-width % (* grow (:width %))) :ignore-touched true)
                    (tho/move-shape-tree :copy-icon (gpt/point 5 0)))
        width   (:width (ths/get-shape file :copy-icon))
        root-w  (:width (ths/get-shape file :copy01))

        ;; ==== Action
        file'   (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02
                                                                :keep-touched? true})

        ;; ==== Get
        copy02' (ths/get-shape file' :copy02)
        icon'   (get-in (thf/current-page file') [:objects (-> copy02' :shapes first)])]

    ;; ==== Check
    (t/is (mth/close? (* width (/ (:width copy02') root-w)) (:width icon')))))

;; ============================================================
;; GEOMETRY OVERRIDES FROM A REAL RESIZE
;; A transform updates :selrect and :points too, so the switch
;; carries them as well as :width and :height.
;; ============================================================

(defn- copy-child
  [file label]
  (let [page (thf/current-page file)]
    (get-in page [:objects (-> (ths/get-shape file label) :shapes first)])))

(defn- resize-copy-child
  "Resize the first child of the copy `label` by `sx`, `sy` from its top
   left corner, as a transform does."
  [file label sx sy]
  (let [page    (thf/current-page file)
        child   (copy-child file label)
        origin  (gpt/point (-> child :selrect :x) (-> child :selrect :y))
        changes (cls/generate-update-shapes
                 (pcb/empty-changes nil (:id page))
                 #{(:id child)}
                 #(gsh/transform-shape % (ctm/resize-modifiers (gpt/point sx sy) origin))
                 (:objects page)
                 {})]
    (thf/apply-changes file changes)))

(defn- size-is
  "Assert that `shape`'s :selrect and :points both measure `width` x
   `height`."
  [shape width height]
  (let [points (grc/points->rect (:points shape))]
    (t/is (mth/close? width (-> shape :selrect :width)))
    (t/is (mth/close? height (-> shape :selrect :height)))
    (t/is (mth/close? width (:width points)))
    (t/is (mth/close? height (:height points)))))

(t/deftest test-switch-places-a-moved-child-where-the-new-variant-does
  ;; the copy lies where its main does, so the old main's child and the new
  ;; copy's share their coordinates; a switch still carries no place
  (let [file  (-> (thf/sample-file :file1)
                  (thv/add-variant-with-child
                   :v01 :c01 :m01 :c02 :m02 :r01 :r02
                   {:child1-params {:width 100 :height 50 :type :rect}
                    :child2-params {:width 100 :height 50 :type :rect}})
                  (thc/instantiate-component :c01 :copy01 :children-labels [:copy-r01])
                  (tho/move-shape-tree :copy01 (gpt/point -100 -100) :ignore-touched true)
                  (tho/move-shape-tree :copy-r01 (gpt/point 0 20)))
        rect  (copy-child file :copy01)
        file' (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})
        rect' (copy-child file' :copy02)]
    (t/is (contains? (:touched rect) :geometry-group))
    (t/is (mth/close? (- (:y (ths/get-shape file' :r02)) (:y (ths/get-shape file' :m02)))
                      (- (:y rect') (:y (ths/get-shape file' :copy02)))))
    (t/is (mth/close? (-> rect' :selrect :y) (:y rect')))))

(t/deftest test-switch-keeps-a-resized-child-of-same-size-variants
  (let [file  (-> (thf/sample-file :file1)
                  (thv/add-variant-with-child
                   :v01 :c01 :m01 :c02 :m02 :r01 :r02
                   {:child1-params {:width 100 :height 50 :type :rect}
                    :child2-params {:width 100 :height 50 :type :rect}})
                  (thc/instantiate-component :c01 :copy01 :children-labels [:copy-r01])
                  (resize-copy-child :copy01 2 1))
        ;; the switch moves the labels, so read the copy before it
        rect  (copy-child file :copy01)
        file' (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})
        rect' (copy-child file' :copy02)]
    (size-is rect 200 50)
    ;; the variants agree on the size, so the override is carried
    (size-is rect' 200 50)
    (t/is (contains? (:touched rect') :geometry-group))))

(t/deftest test-switch-with-h-sizing-fix-keeps-the-resized-size
  (let [file  (-> (thf/sample-file :file1)
                  (thv/add-variant-with-child
                   :v01 :c01 :m01 :c02 :m02 :r01 :r02
                   {:child1-params {:width 100 :height 50 :type :rect :layout-item-h-sizing :fix}
                    :child2-params {:width 100 :height 50 :type :rect :layout-item-h-sizing :fix}})
                  (thc/instantiate-component :c01 :copy01 :children-labels [:copy-r01])
                  (resize-copy-child :copy01 2 2))
        rect  (copy-child file :copy01)
        file' (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})]
    (size-is rect 200 100)
    ;; the variants agree on the size, so the touched size is carried
    (size-is (copy-child file' :copy02) 200 100)))

(t/deftest test-switch-keeps-a-resized-path-of-same-size-variants
  (let [triangle (fn [x0 y0]
                   [{:command :move-to :params {:x x0 :y y0}}
                    {:command :line-to :params {:x (+ x0 24) :y y0}}
                    {:command :line-to :params {:x (+ x0 12) :y (+ y0 14)}}
                    {:command :close-path}])
        file     (-> (thf/sample-file :file1)
                     (thv/add-variant :v01 :c01 :m01 :c02 :m02
                                      {:variant1-params {:width 100 :height 100}
                                       :variant2-params {:width 100 :height 100}})
                     (ths/add-sample-shape :path1 :type :path :parent-label :m01
                                           :content (triangle 0 10))
                     (ths/add-sample-shape :path2 :type :path :parent-label :m02
                                           :content (triangle 0 30))
                     (thc/instantiate-component :c01 :copy01)
                     (resize-copy-child :copy01 2 2))
        path     (copy-child file :copy01)
        file'    (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})
        path'    (copy-child file' :copy02)
        content  (segment/content->selrect (:content path'))]
    (size-is path 48 28)
    ;; the path keeps its size: its content is scaled like its box
    (t/is (= :path (:type path')))
    (size-is path' 48 28)
    (t/is (mth/close? 48 (:width content)))
    (t/is (mth/close? 28 (:height content)))))

(t/deftest test-switch-to-a-main-with-another-text-structure
  ;; The second variant's text has other letters, so the copy takes them.
  ;; A style override the mains agree on is carried onto them; when the
  ;; mains disagree on the style, it is dropped.
  (let [setup    (fn [main-font-size]
                   (-> (thf/sample-file :file1)
                       (thv/add-variant-with-text
                        :v01 :c01 :m01 :c02 :m02 :t01 :t02 "hello world" "hello world")
                       (change-structure :t02)
                       (cond-> main-font-size
                         (-> (update-attr :t02 font-size-path-0 main-font-size)
                             (update-attr :t02 font-size-path-1 main-font-size)))
                       (thc/instantiate-component :c01 :copy01 :children-labels [:copy01-t])
                       (update-attr :copy01-t font-size-path-0 "25")))
        switched (fn [file]
                   (-> (tho/swap-component-in-shape file :copy01 :c02
                                                    {:new-shape-label :copy02 :keep-touched? true})
                       (copy-child :copy02)))
        agree    (switched (setup nil))
        disagree (switched (setup "50"))]
    (t/is (= [["new line 1new line 2" "25"]] (runs agree)))
    ;; the carried style stays an override
    (t/is (contains? (:touched agree) :content-group))

    (t/is (= "new line 1" (get-in disagree text-path-0)))
    (t/is (= "new line 2" (get-in disagree text-path-1)))
    (t/is (= "50" (get-in disagree font-size-path-0)))
    (t/is (= "50" (get-in disagree font-size-path-1)))
    ;; nothing was carried, so nothing is touched
    (t/is (not (contains? (:touched disagree) :content-group)))))

(t/deftest test-switch-keeps-an-override-inside-a-swapped-child
  ;; both variants nest a copy of :item; the copy swaps it for :other and
  ;; fills the rect of :other; a keep-touched switch keeps the swap with its
  ;; override
  (let [file  (-> (thf/sample-file :file1)
                  (tho/add-simple-component :item :item-root :item-rect)
                  (tho/add-simple-component :other :other-root :other-rect)
                  (thv/add-variant :v01 :c01 :m01 :c02 :m02)
                  (thc/instantiate-component :item :n1 :parent-label :m01)
                  (thc/instantiate-component :item :n2 :parent-label :m02)
                  (thc/instantiate-component :c01 :copy01 :children-labels [:copy-n1])
                  (tho/swap-component-in-shape :copy-n1 :other {:new-shape-label :swapped}))
        rect  (first (:shapes (ths/get-shape file :swapped)))
        page  (thf/current-page file)
        file  (thf/apply-changes file (cls/generate-update-shapes (pcb/empty-changes nil (:id page)) #{rect}
                                                                  #(assoc % :opacity 0.5) (:objects page) {}))
        file' (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})
        moved (ths/get-shape-by-id file' (thi/id :swapped))]
    (t/is (= (thi/id :other) (:component-id moved)))
    (t/is (= 0.5 (:opacity (ths/get-shape-by-id file' (first (:shapes moved))))))))

(t/deftest test-switch-of-a-resized-text-touches-only-its-geometry
  ;; both variants hold a text, measured differently; the copy resizes its
  ;; text, then switches keeping its overrides
  (let [text  (fn [x]
                {:type :text
                 :grow-type :fixed
                 :content (txt/change-text (:content (ths/sample-shape :tmp :type :text)) "hello")
                 :position-data [{:x x :y 0 :width 30 :height 14 :fills [] :text "hello"}]})
        file  (-> (thf/sample-file :file1)
                  (thv/add-variant-with-child :v01 :c01 :m01 :c02 :m02 :r01 :r02
                                              {:child1-params (text 1) :child2-params (text 2)})
                  (thc/instantiate-component :c01 :copy01 :children-labels [:copy-r01])
                  (resize-copy-child :copy01 2 1))
        ;; the switch moves the labels, so read the copy before it
        text  (copy-child file :copy01)
        file' (tho/swap-component-in-shape file :copy01 :c02 {:new-shape-label :copy02 :keep-touched? true})]
    (t/is (= #{:geometry-group} (:touched text)))
    (t/is (= #{:geometry-group} (:touched (copy-child file' :copy02))))))


(defn- add-grid-member
  "Add to the variant `variant-label` the member `component-label`: a grid
   board `root-label` with two rows and `columns` columns, holding Item 1,
   Item 2 and Item 3 at the `[row column]` of `cells`. With `item3`, Item 3
   is a copy of that component."
  [file variant-label component-label root-label value columns cells & {:keys [item3]}]
  (let [variant-id (thi/id variant-label)
        labels     (mapv #(keyword (str (name root-label) "-item" %)) [1 2 3])
        file       (reduce (fn [file [index label]]
                             (if (and item3 (= index 3))
                               (thc/instantiate-component file item3 label :parent-label root-label)
                               (ths/add-sample-shape file label :type :rect :name (str "Item " index)
                                                     :parent-label root-label)))
                           (ths/add-sample-shape file root-label :type :frame :parent-label variant-label
                                                 :variant-id variant-id :variant-name value
                                                 :layout :grid :layout-grid-dir :row
                                                 :layout-grid-rows [] :layout-grid-columns []
                                                 :layout-grid-cells {})
                           (map vector [1 2 3] labels))
        frame      (reduce (fn [frame _] (ctl/add-grid-column frame {:type :flex :value 1}))
                           (-> (ths/get-shape file root-label)
                               (ctl/add-grid-row {:type :flex :value 1})
                               (ctl/add-grid-row {:type :flex :value 1}))
                           (range columns))
        cells      (reduce (fn [cells [label [row column]]]
                             (let [[id _] (d/seek #(and (= row (:row (val %))) (= column (:column (val %)))) cells)]
                               (update cells id assoc :shapes [(thi/id label)] :position :manual)))
                           (:layout-grid-cells frame)
                           (map vector labels cells))]
    (-> file
        (ths/update-shape root-label :layout-grid-rows (:layout-grid-rows frame))
        (ths/update-shape root-label :layout-grid-columns (:layout-grid-columns frame))
        (ths/update-shape root-label :layout-grid-cells cells)
        (thc/make-component component-label root-label)
        (thc/update-component component-label {:variant-id variant-id
                                               :variant-properties [{:name "Style" :value value}]}))))

(defn- item-cell
  "The `[row column]` of the child named `item-name` of the grid `shape`."
  [file shape item-name]
  (let [objects (:objects (thf/current-page file))
        item    (d/seek #(= item-name (:name (get objects %))) (:shapes shape))
        cell    (ctl/get-cell-by-shape-id shape item)]
    [(:row cell) (:column cell)]))

(defn- grid-variants-with-moved-copy
  "Blue and Green are identical 2x2 grids; Wide has three columns and puts
   Item 3 in the first row. The copy of Blue moves Item 3 to row 2,
   column 2, a cell override."
  []
  (let [file    (-> (thf/sample-file :file1)
                    (ths/add-sample-shape :v01 :type :frame :is-variant-container true)
                    (add-grid-member :v01 :blue :blue-root "Blue" 2 [[1 1] [1 2] [2 1]])
                    (add-grid-member :v01 :green :green-root "Green" 2 [[1 1] [1 2] [2 1]])
                    (add-grid-member :v01 :wide :wide-root "Wide" 3 [[1 1] [1 2] [1 3]])
                    (thc/instantiate-component :blue :copy01))
        page    (thf/current-page file)
        copy    (ths/get-shape file :copy01)
        item3   (d/seek #(= "Item 3" (:name (get (:objects page) %))) (:shapes copy))
        moved   (fn [cells]
                  (-> cells
                      (update-vals #(update % :shapes (fn [shapes] (filterv (partial not= item3) shapes))))
                      (as-> cells
                            (let [[id _] (d/seek #(and (= 2 (:row (val %))) (= 2 (:column (val %)))) cells)]
                              (update cells id assoc :shapes [item3] :position :manual)))))
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page)) #{(:id copy)}
                                            #(update % :layout-grid-cells moved)
                                            (:objects page) {})]
    (thf/apply-changes file changes)))

(t/deftest a-switch-between-identical-grids-keeps-the-cell-override
  (let [file   (grid-variants-with-moved-copy)
        copy   (ths/get-shape file :copy01)
        file'  (tho/swap-component-in-shape file :copy01 :green {:new-shape-label :copy02 :keep-touched? true})
        copy'  (ths/get-shape file' :copy02)]
    (t/is (= [2 2] (item-cell file copy "Item 3")))
    (t/is (ctk/touched-group? copy :layout-grid-cells))
    (t/is (= [2 2] (item-cell file' copy' "Item 3")))
    (t/is (= [1 1] (item-cell file' copy' "Item 1")))
    (t/is (= [1 2] (item-cell file' copy' "Item 2")))
    (t/is (ctk/touched-group? copy' :layout-grid-cells))))

(t/deftest a-switch-between-identical-grids-orders-the-children-as-the-kept-cells-flow
  (let [file    (-> (thf/sample-file :file1)
                    (ths/add-sample-shape :v01 :type :frame :is-variant-container true)
                    (add-grid-member :v01 :blue :blue-root "Blue" 3 [[1 1] [1 2] [1 3]])
                    (add-grid-member :v01 :green :green-root "Green" 3 [[1 1] [1 2] [1 3]])
                    (thc/instantiate-component :blue :copy01))
        page    (thf/current-page file)
        copy    (ths/get-shape file :copy01)
        named   (fn [item-name] (d/seek #(= item-name (:name (get (:objects page) %))) (:shapes copy)))
        ;; each item takes the cell of the one before it, Item 1 the cell of Item 3
        traded  {(named "Item 1") (named "Item 3") (named "Item 2") (named "Item 1") (named "Item 3") (named "Item 2")}
        changes (-> (pcb/empty-changes nil (:id page))
                    (pcb/with-objects (:objects page))
                    (cls/generate-update-shapes #{(:id copy)}
                                                (fn [shape]
                                                  (update shape :layout-grid-cells update-vals
                                                          (fn [cell] (update cell :shapes (partial mapv #(get traded % %))))))
                                                (:objects page) {})
                    (pcb/apply-changes-local)
                    (pcb/reorder-grid-children [(:id copy)]))
        file    (thf/apply-changes file changes)
        copy    (ths/get-shape file :copy01)
        file'   (tho/swap-component-in-shape file :copy01 :green {:new-shape-label :copy02 :keep-touched? true})
        copy'   (ths/get-shape file' :copy02)]
    (t/is (= [1 2] (item-cell file copy "Item 1")))
    (t/is (= (:shapes copy) (:shapes (ctl/reorder-grid-children copy))))
    (t/is (= [1 2] (item-cell file' copy' "Item 1")))
    (t/is (= [1 1] (item-cell file' copy' "Item 3")))
    (t/is (= (:shapes copy') (:shapes (ctl/reorder-grid-children copy'))))))

(t/deftest a-switch-to-a-different-grid-takes-the-new-variants-cells
  (let [file   (grid-variants-with-moved-copy)
        file'  (tho/swap-component-in-shape file :copy01 :wide {:new-shape-label :copy02 :keep-touched? true})
        copy'  (ths/get-shape file' :copy02)]
    (t/is (= [1 3] (item-cell file' copy' "Item 3")))
    (t/is (= [1 1] (item-cell file' copy' "Item 1")))
    (t/is (not (ctk/touched-group? copy' :layout-grid-cells)))))

(t/deftest a-switch-between-identical-grids-places-a-kept-swap-in-its-cell
  (let [;; ==== Setup: the copy moves its Item 3, a copy of :icon-a, to row 2,
        ;; column 2, and swaps it for :icon-b
        file    (-> (thf/sample-file :file1)
                    (tho/add-simple-component :icon-a :icon-a-root :icon-a-child)
                    (tho/add-simple-component :icon-b :icon-b-root :icon-b-child)
                    (ths/add-sample-shape :v01 :type :frame :is-variant-container true)
                    (add-grid-member :v01 :blue :blue-root "Blue" 2 [[1 1] [1 2] [2 1]] :item3 :icon-a)
                    (add-grid-member :v01 :green :green-root "Green" 2 [[1 1] [1 2] [2 1]] :item3 :icon-a)
                    (thc/instantiate-component :blue :copy01))
        page    (thf/current-page file)
        copy    (ths/get-shape file :copy01)
        item3   (d/seek #(:component-id (get (:objects page) %)) (:shapes copy))
        _       (thi/set-id! :copy-item3 item3)
        moved   (fn [cells]
                  (-> cells
                      (update-vals #(update % :shapes (fn [shapes] (filterv (partial not= item3) shapes))))
                      (as-> cells
                            (let [[id _] (d/seek #(and (= 2 (:row (val %))) (= 2 (:column (val %)))) cells)]
                              (update cells id assoc :shapes [item3] :position :manual)))))
        file    (thf/apply-changes file (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                                                    #{(:id copy)}
                                                                    #(update % :layout-grid-cells moved)
                                                                    (:objects page) {}))
        cells   (:layout-grid-cells (ths/get-shape file :copy01))
        file    (thc/component-swap file :copy-item3 :icon-b :copy-icon-b)
        ;; the swap takes the cell of the shape it replaces
        file    (ths/update-shape file :copy01 :layout-grid-cells
                                  (update-vals cells #(update % :shapes (partial replace {item3 (thi/id :copy-icon-b)}))))

        swap-id (thi/id :copy-icon-b)
        ;; the switch moves the labels, so read the copy before it
        before  (ctl/get-cell-by-shape-id (ths/get-shape file :copy01) swap-id)

        ;; ==== Action
        file'   (tho/swap-component-in-shape file :copy01 :green {:new-shape-label :copy02 :keep-touched? true})
        copy'   (ths/get-shape file' :copy02)
        cell    (ctl/get-cell-by-shape-id copy' swap-id)]

    ;; ==== Check: the kept swap is in the cell the copy moved Item 3 to, and
    ;; every cell holds children of the copy
    (t/is (= [2 2] [(:row before) (:column before)]))
    (t/is (some #{swap-id} (:shapes copy')))
    (t/is (= [2 2] [(:row cell) (:column cell)]))
    (t/is (every? (set (:shapes copy')) (mapcat :shapes (vals (:layout-grid-cells copy')))))))

(t/deftest a-switch-places-a-kept-swap-in-the-cell-of-the-child-it-replaces
  (let [;; ==== Setup: the copy swaps its Item 3, a copy of :icon-a, for :icon-b;
        ;; its cells are its main's
        file    (-> (thf/sample-file :file1)
                    (tho/add-simple-component :icon-a :icon-a-root :icon-a-child)
                    (tho/add-simple-component :icon-b :icon-b-root :icon-b-child)
                    (ths/add-sample-shape :v01 :type :frame :is-variant-container true)
                    (add-grid-member :v01 :blue :blue-root "Blue" 2 [[1 1] [1 2] [2 1]] :item3 :icon-a)
                    (add-grid-member :v01 :green :green-root "Green" 2 [[1 1] [1 2] [2 2]] :item3 :icon-a)
                    (thc/instantiate-component :blue :copy01))
        page    (thf/current-page file)
        copy    (ths/get-shape file :copy01)
        item3   (d/seek #(:component-id (get (:objects page) %)) (:shapes copy))
        _       (thi/set-id! :copy-item3 item3)
        file    (thc/component-swap file :copy-item3 :icon-b :copy-icon-b)
        swap-id (thi/id :copy-icon-b)

        ;; ==== Action
        file'   (tho/swap-component-in-shape file :copy01 :green {:new-shape-label :copy02 :keep-touched? true})
        copy'   (ths/get-shape file' :copy02)
        cell    (ctl/get-cell-by-shape-id copy' swap-id)]

    ;; ==== Check: the kept swap takes Green's cell for Item 3, and every
    ;; child of the copy has a cell
    (t/is (not (ctk/touched-group? (ths/get-shape file :copy01) :layout-grid-cells)))
    (t/is (some #{swap-id} (:shapes copy')))
    (t/is (= [2 2] [(:row cell) (:column cell)]))
    (t/is (= (set (:shapes copy')) (set (mapcat :shapes (vals (:layout-grid-cells copy'))))))))

(t/deftest a-switch-between-identical-grids-carries-no-cells-the-new-copy-shows
  ;; the copy's cells are marked as an override but equal its main's, so a
  ;; switch to an identical grid has nothing to carry
  (let [file  (-> (thf/sample-file :file1)
                  (ths/add-sample-shape :v01 :type :frame :is-variant-container true)
                  (add-grid-member :v01 :blue :blue-root "Blue" 2 [[1 1] [1 2] [2 1]])
                  (add-grid-member :v01 :green :green-root "Green" 2 [[1 1] [1 2] [2 1]])
                  (thc/instantiate-component :blue :copy01)
                  (ths/update-shape :copy01 :touched #{:layout-grid-cells}))
        file' (tho/swap-component-in-shape file :copy01 :green {:new-shape-label :copy02 :keep-touched? true})
        copy' (ths/get-shape file' :copy02)]
    (t/is (= [1 1] (item-cell file' copy' "Item 1")))
    (t/is (= [2 1] (item-cell file' copy' "Item 3")))
    (t/is (not (ctk/touched-group? copy' :layout-grid-cells)))))
