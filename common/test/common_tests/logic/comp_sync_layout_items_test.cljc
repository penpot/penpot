;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.comp-sync-layout-items-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.libraries :as cll]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.composable.comp.nodes :as n]
   [app.common.test-helpers.composable.comp.runner :as r]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape.layout :as ctsl]
   [app.common.uuid :as uuid]
   [clojure.set :as set]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

;; ---- Value sets

;; `:layout-item-h-sizing` and `:layout-item-v-sizing` may be absent, or take
;; one of these values. Each test sets both attributes to the same value.
;;
;;   :fix  -> valid for a board with flex and for any direct child of a flex board.
;;   :auto -> valid for a board with flex.
;;   :fill -> valid for a direct child of a flex board.
;;
;; A board with flex that is a direct child of another flex board (:comp1,
;; :board1) accepts every value. A plain shape that is a direct child (:rect1)
;; accepts :fix and :fill. :container-main is a top-level flex board, so it
;; accepts :fix and :auto but not :fill.
(def ^:private sizing-values-container
  #{nil :fix :auto})

(def ^:private sizing-values-child
  #{nil :fix :fill})

(def ^:private sizing-values-both
  (set/union sizing-values-container sizing-values-child))

;; Cases for the touched tests: [copy-value main-before main-after].
;; `main-before` differs from `copy-value`, so setting the copy activates the
;; sync group in :touched. `main-after` is a value the root copy would receive
;; if it were not touched.
(def ^:private root-touched-cases
  [[nil    :fill :auto]
   [:fix   :fill :auto]
   [:auto  :fill :fix]
   [:fill  :auto :fix]])

(def ^:private child-touched-cases
  [[nil    :fill :fill]
   [:fix   :fill :fill]
   [:fill  nil   :fix]])

;; ---- Setup

(defn- add-flex-frame
  [file label & {:keys [parent-label]}]
  (tho/add-frame file label (cond-> {:layout :flex :layout-flex-dir :row}
                              (some? parent-label) (assoc :parent-label parent-label))))

(defn- set-sizing
  "Sets both sizing attrs of the shape. A nil value removes them."
  [file label value]
  (-> file
      (tho/change-shape
       label
       (fn [shape]
         (cond-> shape
           (some? value) (assoc :layout-item-h-sizing value :layout-item-v-sizing value)
           (nil? value)  (dissoc :layout-item-h-sizing :layout-item-v-sizing))))))

(defn- set-sizing-untouched
  "Sets both sizing attrs of the shape without marking it as touched."
  [file label value]
  (tho/change-shape
   file label
   (fn [shape]
     (cond-> shape
       (some? value) (assoc :layout-item-h-sizing value :layout-item-v-sizing value)
       (nil? value)  (dissoc :layout-item-h-sizing :layout-item-v-sizing)))
   :ignore-touched true))

(defn- setup-file
  "Builds this tree (all boards are flex):

     :container-main
       :comp1                 # component main (component :comp1-component)
         :board1
           :rect1
     :container-copy
       :copy1                 #--> component :comp1-component
         :copy-board1
           :copy-rect1

   The h/v sizing attrs of :container-main, :comp1 and :board1 are set to the
   given values. The copy is created afterwards, without explicit sizing attrs."
  [comp-value board-value rect-value]
  (let [file (-> (thf/sample-file :file1)
                 (add-flex-frame :container-main)
                 (add-flex-frame :comp1 :parent-label :container-main)
                 (add-flex-frame :board1 :parent-label :comp1)
                 (tho/add-rect :rect1 :parent-label :board1)
                 (set-sizing :comp1 comp-value)
                 (set-sizing :board1 board-value)
                 (set-sizing :rect1 rect-value)
                 (thc/make-component :comp1-component :comp1)
                 (add-flex-frame :container-copy)
                 (thc/instantiate-component :comp1-component :copy1
                                            :parent-label :container-copy
                                            :children-labels [:copy-board1]))]
    (thi/set-id! :copy-rect1 (first (:shapes (ths/get-shape file :copy-board1))))
    file))

;; ---- Actions

(defn- sync-component
  "Propagates the main component changes to its copies."
  [file]
  (let [file-id      (:id file)
        component-id (:id (thc/get-component file :comp1-component))]
    (thf/apply-changes
     file
     (cll/generate-sync-file-changes (pcb/empty-changes)
                                     nil
                                     :components
                                     file-id
                                     component-id
                                     file-id
                                     {file-id file}
                                     file-id))))

(defn- sizing
  [file label]
  (let [shape (ths/get-shape file label)]
    [(:layout-item-h-sizing shape) (:layout-item-v-sizing shape)]))

(defn- touched
  [file label]
  (:touched (ths/get-shape file label)))

(defn- normalize-sizing
  "`:fix` is the default sizing, so it is equivalent to the attribute being
   absent. Both forms are accepted in the checks."
  [value]
  (if (= value :fix) nil value))

(defn- check-sizing
  [file label expected]
  (t/is (= (mapv normalize-sizing [expected expected])
           (mapv normalize-sizing (sizing file label)))
        (str label " must be " (pr-str expected))))

(defn- expected-root-copy-sizing
  "Sizing the copy of the component root is expected to have after a sync.
   The root copy only receives `:auto` and `:fix`. `:fill` is never propagated
   from the root, and neither is the absence of the attribute, so in those
   cases the copy keeps the value it had before the propagation."
  [comp-value previous]
  (case comp-value
    :auto :auto
    :fix  :fix
    previous))

(defn- run-propagation
  "Changes the main shapes to every valid value and checks that the value
   reaches the copies."
  [file]
  (let [initial (first (sizing file :copy1))]
    (doseq [comp-value  sizing-values-both
            board-value sizing-values-both
            rect-value  sizing-values-child]
      (let [file' (-> file
                      (set-sizing :comp1 comp-value)
                      (set-sizing :board1 board-value)
                      (set-sizing :rect1 rect-value)
                      (sync-component))]
        (check-sizing file' :copy1 (expected-root-copy-sizing comp-value initial))
        (check-sizing file' :copy-board1 board-value)
        (check-sizing file' :copy-rect1 rect-value)))
    file))

(defn- run-touched
  "Overrides the sizing in the copy with every valid value (which activates the
   sync groups in :touched) and then changes the main. The main values must not
   be propagated to the copy this time."
  [file]
  (doseq [[label main-label cases]
          [[:copy1       :comp1  root-touched-cases]
           [:copy-board1 :board1 root-touched-cases]
           [:copy-rect1  :rect1  child-touched-cases]]
          [value before after] cases]
    (let [file'  (-> file
                     ;; Align the copy with the main, then override it with a
                     ;; different value so the override activates :touched.
                     (set-sizing main-label before)
                     (set-sizing-untouched label before)
                     (set-sizing label value))
          _      (t/is (not= (normalize-sizing value)
                             (normalize-sizing (first (sizing file' main-label))))
                       (str label " value must differ from " main-label))
          _      (t/is (= #{:layout-item-h-sizing :layout-item-v-sizing} (touched file' label))
                       (str label " must be touched after setting " (pr-str value)))
          ;; Changing the main must not reach the copy.
          file'' (-> file'
                     (set-sizing main-label after)
                     (sync-component))]
      (check-sizing file'' label value))))

(defn- run-case
  [comp-value board-value rect-value]
  (-> (setup-file comp-value board-value rect-value)
      (run-propagation)
      (run-touched)))

;; ---- Tests

(t/deftest test-sync-layout-item-sizing
  (doseq [comp-value  sizing-values-both
          board-value sizing-values-both
          rect-value  sizing-values-child]
    (t/testing (str "Testing case comp1=" comp-value
                    ", board1=" board-value
                    ", rect1=" rect-value)
      (run-case comp-value board-value rect-value))))

(t/deftest swapped-child-that-stops-filling-takes-its-component-size
  (let [file (-> (thf/sample-file :file1)
                 (tho/add-frame :frame-small :width 100 :height 100)
                 (thc/make-component :small :frame-small)
                 (tho/add-frame :frame-big :width 140 :height 100)
                 (thc/make-component :big :frame-big)
                 (add-flex-frame :frame-main)
                 (thc/instantiate-component :small :nested :parent-label :frame-main)
                 (tho/change-shape :nested #(assoc % :layout-item-h-sizing :fill))
                 (thc/make-component :main :frame-main)
                 (thc/instantiate-component :main :copy :children-labels [:copy-nested])
                 (tho/swap-component-in-shape :copy-nested :big :new-shape-label :copy-big)
                 ;; the width the layout gives the swapped child that fills
                 (tho/change-shape :copy-big #(gsh/transform-shape % (ctm/change-size % 50 100))
                                   :ignore-touched true))
        file' (-> file
                  (tho/change-shape :nested #(assoc % :layout-item-h-sizing :fix))
                  (tho/propagate-component-changes :main))
        copy-big (ths/get-shape file :copy-big)
        copy-big' (ths/get-shape file' :copy-big)]
    (t/is (= :fill (:layout-item-h-sizing copy-big)))
    (t/is (== 50 (-> copy-big :selrect :width)))
    (t/is (= :fix (:layout-item-h-sizing copy-big')))
    (t/is (== 140 (:width copy-big')))
    (t/is (== 140 (-> copy-big' :selrect :width)))))

(t/deftest swapped-child-turned-to-fill-takes-the-skew-of-its-main
  ;; the main turns a child that fills the height of its row, and the layout
  ;; skews it: a swapped copy of it in an identical row shows the same shape
  (let [file      (-> (thf/sample-file :file1)
                      (tho/add-frame :frame-a :width 100 :height 100)
                      (thc/make-component :a :frame-a)
                      (tho/add-frame :frame-b :width 100 :height 100)
                      (thc/make-component :b :frame-b)
                      (tho/add-frame :row-main {:layout :flex :layout-flex-dir :row :width 100 :height 100})
                      (thc/instantiate-component :a :nested :parent-label :row-main)
                      (tho/change-shape :nested #(assoc % :layout-item-v-sizing :fill))
                      (thc/make-component :row :row-main)
                      (thc/instantiate-component :row :plain :children-labels [:plain-nested])
                      (thc/instantiate-component :row :swapped :children-labels [:swapped-nested])
                      (tho/swap-component-in-shape :swapped-nested :b :new-shape-label :swapped-b))
        settled   (-> (tm/make-situation file)
                      (r/step (n/rotate :nested 45))
                      r/settle)
        resynced  (-> (tm/file settled)
                      (as-> file (:file (r/sync-cascade file {} (keys (get-in file [:data :components])))))
                      (tm/make-situation)
                      r/settle-layout)
        ;; the corners of the child of the row `row`, from the row's corner
        corners   (fn [situation row child]
                    (let [origin (-> (tm/resolve-shape situation row) :points first)]
                      (mapv #(gpt/subtract % origin) (:points (tm/resolve-shape situation child)))))]
    (t/is (gsh/close-attrs? :points (corners settled :plain :plain-nested)
                            (corners settled :swapped :swapped-b) 0.01))
    (t/is (gsh/close-attrs? :points (corners settled :swapped :swapped-b)
                            (corners resynced :swapped :swapped-b) 0.01))))

(t/deftest an-absolute-child-moved-out-of-a-main-grid-leaves-the-cells-of-its-copy
  ;; Item B takes no cell in the main, which leaves its manual one empty; the
  ;; copy authors its own cells. Moved to the page, Item B takes a place in
  ;; no grid, and the child it removes from the copy must take no cell there
  (let [manual    (fn [cells] (update-vals cells #(cond-> % (= 2 (:column %)) (assoc :position :manual))))
        file      (-> (thf/sample-file :file1)
                      (tho/add-grid-frame :main-root)
                      (tho/add-rect :main-a :parent-label :main-root)
                      (tho/add-rect :main-b :parent-label :main-root)
                      (tho/place-in-grid-columns :main-root 2 {1 :main-a 2 :main-b}))
        file      (-> file
                      (ths/update-shape :main-root :layout-grid-cells
                                        (manual (:layout-grid-cells (ths/get-shape file :main-root))))
                      (thc/make-component :grid :main-root)
                      (thc/instantiate-component :grid :copy :children-labels [:copy-a :copy-b]))
        cell      (fn [situation column]
                    (select-keys (ctsl/cell-by-row-column (tm/resolve-shape situation :copy) 1 column)
                                 [:position :align-self :shapes]))
        before    (-> (tm/make-situation file)
                      (r/step (n/change-property :main-b :layout-item-absolute true)) r/settle
                      (r/step (n/edit-grid :copy :cell {:row 1 :column 1 :props {:align-self :end}})) r/settle)
        after     (-> before (r/step (n/nest-copy :main-b (constantly uuid/zero))) r/settle)]
    (t/is (= #{:layout-grid-cells} (:touched (tm/resolve-shape before :copy))))
    (t/is (= {:position :manual :align-self :auto :shapes []} (cell before 2)))
    (t/is (= [(thi/id :copy-a)] (:shapes (tm/resolve-shape after :copy))))
    (t/is (= (cell before 1) (cell after 1)))
    (t/is (= (cell before 2) (cell after 2)))))

(t/deftest a-copy-child-back-in-the-grid-leaves-its-copy-with-the-cells-of-the-main
  ;; the absolute first child leaves its cell empty, which makes the next one
  ;; manual; back in the grid, a copy without cells of its own has again the
  ;; cells its main gives it
  (doseq [[way property back] [["reset" :layout-item-absolute (n/reset :copy-nested)]
                               ["toggle" :layout-item-absolute (n/change-property :copy-nested :layout-item-absolute false)]
                               ["reset hidden" :hidden (n/reset :copy-nested)]
                               ["show" :hidden (n/change-property :copy-nested :hidden false)]]]
    (t/testing way
      (let [file      (-> (thf/sample-file :file1)
                          (tho/add-simple-component :inner :inner-main :inner-child)
                          (tho/add-grid-frame :main-root)
                          (thc/instantiate-component :inner :main-nested :parent-label :main-root)
                          (tho/add-rect :main-b :parent-label :main-root)
                          (tho/place-in-grid-columns :main-root 2 {1 :main-nested 2 :main-b})
                          (thc/make-component :grid :main-root)
                          (thc/instantiate-component :grid :copy :children-labels [:copy-nested :copy-b]))
            cells     (fn [situation label]
                        (->> (:layout-grid-cells (tm/resolve-shape situation label))
                             (vals)
                             (sort-by (juxt :row :column))
                             (mapv (juxt :row :column :position (comp count :shapes)))))
            situation (tm/make-situation file)
            out       (-> situation (r/step (n/change-property :copy-nested property true)) r/settle)
            in        (-> out (r/step back) r/settle)]
        (t/is (= [[1 1 :auto 0] [1 2 :manual 1]] (cells out :copy)))
        (t/is (not (contains? (:touched (tm/resolve-shape in :copy)) :layout-grid-cells)))
        (t/is (= (cells in :main-root) (cells in :copy)))))))

(t/deftest a-swap-pushed-to-a-main-grid-leaves-no-gap-in-a-copy-with-its-own-cells
  ;; the copy aligns its first cell, so it keeps its own cells; the child that
  ;; an update of the main puts in place of another takes its cell, and the
  ;; cell after it stays automatic
  (let [file   (-> (thf/sample-file :file1)
                   (tho/add-simple-component :inner :inner-main :inner-child)
                   (tho/add-simple-component :other :other-main :other-child)
                   (tho/add-grid-frame :main-root)
                   (tho/add-rect :main-a :parent-label :main-root)
                   (thc/instantiate-component :inner :main-nested :parent-label :main-root)
                   (tho/add-rect :main-b :parent-label :main-root)
                   (tho/place-in-grid-columns :main-root 3 {1 :main-a 2 :main-nested 3 :main-b})
                   (thc/make-component :grid :main-root)
                   (thc/instantiate-component :grid :copy :children-labels [:copy-a :copy-nested :copy-b])
                   (thc/instantiate-component :grid :pushed :children-labels [:pushed-a :pushed-nested :pushed-b]))
        cells  (fn [situation]
                 (->> (:layout-grid-cells (tm/resolve-shape situation :copy))
                      (vals)
                      (sort-by :column)
                      (mapv (juxt :column :position :align-self (comp count :shapes)))))
        before (-> (tm/make-situation file)
                   (r/step (n/edit-grid :copy :cell {:row 1 :column 1 :props {:align-self :end}})) r/settle)
        after  (-> before
                   (r/step (n/swap-shape :pushed-nested :other)) r/settle
                   (r/step (n/update-main :pushed)) r/settle)
        copy   (tm/resolve-shape after :copy)
        middle (tm/shape-by-id after (first (:shapes (ctsl/cell-by-row-column copy 1 2))))]
    (t/is (= #{:layout-grid-cells} (:touched copy)))
    (t/is (= [[1 :auto :end 1] [2 :auto :auto 1] [3 :auto :auto 1]] (cells before) (cells after)))
    (t/is (= (thi/id :other) (:component-id middle)))
    (t/is (= [(thi/id :copy-b)] (:shapes (ctsl/cell-by-row-column copy 1 3))))
    (t/is (= (cells before) (cells (r/step after (n/undo)))))))
