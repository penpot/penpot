;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.geom-flex-layout-test
  (:require
   [app.common.geom.modifiers]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.common :as gco]
   [app.common.geom.shapes.flex-layout.layout-data :as fld]
   [app.common.geom.shapes.flex-layout.params :as flparams]
   [app.common.geom.shapes.flex-layout.positions :as flp]
   [app.common.logic.shapes :as cls]
   [app.common.math :as mth]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape :as cts]
   [app.common.types.shape.layout :as ctl]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

;; ---- helpers ----

(defn- make-col-frame
  "Minimal col? flex frame with wrap enabled.
  wrap is required for the content-around? predicate to activate."
  [& {:as opts}]
  (cts/setup-shape (merge {:type :frame
                           :layout :flex
                           :layout-flex-dir :column
                           :layout-wrap-type :wrap
                           :x 0 :y 0 :width 200 :height 200}
                          opts)))

(defn- rect->bounds
  "Convert a rect to the 4-point layout-bounds vector expected by gpo/*."
  [rect]
  (grc/rect->points rect))

(t/deftest empty-wrapped-layout-has-no-lines
  (doseq [direction [:row :column]
          alignment [:stretch :space-around :space-evenly :space-between :center :end]]
    (let [frame (make-col-frame :layout-flex-dir direction
                                :layout-align-content alignment
                                :layout-padding {:p1 0 :p2 0 :p3 0 :p4 0}
                                :layout-padding-type :simple)
          bounds (rect->bounds (grc/make-rect 0 0 200 200))]
      (t/is (= [] (:layout-lines (fld/calc-layout-data frame bounds [] {} {})))))))

(t/deftest space-between-distributes-gap-only-between-several-children
  (doseq [direction [:row :row-reverse :column :column-reverse]
          children [1 2]]
    (let [row?   (#{:row :row-reverse} direction)
          frame  (make-col-frame :layout-flex-dir direction
                                 :layout-justify-content :space-between
                                 :layout-gap {:row-gap 11 :column-gap 7})
          bounds (rect->bounds (grc/make-rect 0 0 200 200))
          line   (fld/add-line-spacing frame bounds false
                                       {:num-children children
                                        :line-width (if row? (* 50 children) 50)
                                        :line-height (if row? 30 (* 30 children))})
          gap    (get line (if row? :layout-gap-col :layout-gap-row))]
      (t/is (== (if (= children 1) (if row? 7 11) (if row? 100 140)) gap))
      (t/is (every? mth/finite? (map line [:layout-gap-col :layout-gap-row :margin-x :margin-y]))))))

(t/deftest next-line-after-a-single-space-between-line-is-finite
  (doseq [direction [:row :column]]
    (let [frame  (make-col-frame :layout-flex-dir direction
                                 :layout-align-content :space-between)
          bounds (rect->bounds (grc/make-rect 0 0 200 200))
          base-p (flp/get-base-line frame bounds 50 30 1)
          next-p (flp/get-next-line frame bounds {:line-width 50 :line-height 30} base-p 50 30 1)]
      (t/is (every? mth/finite? [(:x next-p) (:y next-p)])))))

;; ---- get-base-line (around? branch) ----
;;
;; Bug: in positions.cljc the col? + around? branch had a mis-parenthesised
;; expression `(/ free-width num-lines) 2`, which was parsed as three
;; arguments to `max`:
;;   (max lines-gap-col (/ free-width num-lines) 2)
;; instead of the intended two-argument max with a nested division:
;;   (max lines-gap-col (/ free-width num-lines 2))
;;
;; For a col? layout the cross-axis is horizontal (hv), so the around? offset
;; is applied as hv(delta) — i.e. the delta ends up in (:x base-p).

(t/deftest get-base-line-around-uses-half-per-line-free-width
  (t/testing "col? + content-around? offset is free-width / num-lines / 2"
    ;; Layout: col? wrap, width=200, 3 lines each 20px wide → free-width=140
    ;; lines-gap-col = 0 (no gap defined)
    ;; Expected horizontal offset = max(0, 140/3/2) ≈ 23.33
    ;; Before the bug fix the formula was (max ... (/ 140 3) 2) ≈ 46.67.
    (let [frame  (make-col-frame :layout-align-content :space-around)
          bounds (rect->bounds (grc/make-rect 0 0 200 200))
          ;; 3 lines of 20px each (widths); no row gap
          num-lines    3
          total-width  60
          total-height 0
          base-p (flp/get-base-line frame bounds total-width total-height num-lines)
          free-width (- 200 total-width)
          ;; lines-gap-col = (dec 3) * 0 = 0; max(0, free-width/num-lines/2)
          expected-x (/ free-width num-lines 2)]

      ;; The base point x-coordinate (hv offset) should equal half per-line free space.
      (t/is (mth/close? expected-x (:x base-p) 0.01))))

  (t/testing "col? + content-around? offset respects lines-gap-col minimum"
    ;; When the accumulated column gap exceeds the computed half-per-line value
    ;; max(lines-gap-col, free-width/num-lines/2) returns the gap.
    (let [frame  (make-col-frame :layout-align-content :space-around
                                 :layout-gap {:column-gap 50 :row-gap 0})
          bounds (rect->bounds (grc/make-rect 0 0 200 200))
          ;; 4 lines × 20px = 80px used; free-width=120; half-per-line = 120/4/2 = 15
          ;; lines-gap-col = (dec 4)*50 = 150 → max(150, 15) = 150
          num-lines    4
          total-width  80
          total-height 0
          base-p (flp/get-base-line frame bounds total-width total-height num-lines)
          lines-gap-col (* (dec num-lines) 50)]

      (t/is (mth/close? lines-gap-col (:x base-p) 0.01)))))

;; ---- v-end? guard (drop-line-area) ----
;;
;; Bug: `v-end?` inside `drop-line-area` was guarded by `row?` instead of
;; `col?`, so vertical-end alignment in a column layout was never triggered.
;; We verify the predicate behaviour directly via ctl/v-end?.

(t/deftest v-end-guard-uses-col-not-row
  (t/testing "v-end? is true for col? frame with justify-content :end"
    ;; col? + justify-content=:end → ctl/v-end? must be true
    (let [frame (cts/setup-shape {:type :frame
                                  :layout :flex
                                  :layout-flex-dir :column
                                  :layout-justify-content :end
                                  :x 0 :y 0 :width 100 :height 100})]
      (t/is (true? (ctl/v-end? frame)))))

  (t/testing "v-end? is false for row? frame with only justify-content :end"
    ;; row? + justify-content=:end alone does NOT set v-end?; for row layouts
    ;; v-end? checks align-items, not justify-content.
    (let [frame (cts/setup-shape {:type :frame
                                  :layout :flex
                                  :layout-flex-dir :row
                                  :layout-justify-content :end
                                  :x 0 :y 0 :width 100 :height 100})]
      (t/is (not (ctl/v-end? frame))))))

;; ---- calculate-params paddings ----
;;
;; Adding a flex layout derives the paddings from the distance between the
;; board and its children. A child that overflows the board, or floating
;; point noise after "Resize board to fit content", gave negative paddings
;; that the shape schema rejects, which broke autosave (#12107).

(defn- params-for-child
  [child-attrs]
  (let [parent (cts/setup-shape {:type :frame :x 0 :y 0 :width 100 :height 100})
        child  (cts/setup-shape (merge {:type :rect :parent-id (:id parent)} child-attrs))
        parent (assoc parent :shapes [(:id child)])
        objects {(:id parent) parent (:id child) child}]
    (flparams/calculate-params objects [child] parent)))

(t/deftest calculate-params-keeps-positive-padding
  (t/is (= {:p1 20 :p2 10 :p3 20 :p4 10}
           (:layout-padding (params-for-child {:x 10 :y 20 :width 50 :height 50})))))

(t/deftest calculate-params-clamps-overflowing-child-padding
  (t/is (= {:p1 0 :p2 0 :p3 0 :p4 0}
           (:layout-padding (params-for-child {:x -10 :y -5 :width 150 :height 150})))))

(t/deftest calculate-params-clamps-float-noise-padding
  (let [padding (:layout-padding
                 (params-for-child {:x -1.1728368917829357E-5
                                    :y -2.1457672119140625E-6
                                    :width 100 :height 100}))]
    (t/is (every? #(not (neg? %)) (vals padding)))))

(t/deftest first-child-starts-a-flex-line-on-both-runtimes
  (doseq [direction [:row :column]
          justify [:start :space-around :space-evenly]]
    (let [frame (make-col-frame :layout-flex-dir direction :layout-justify-content justify)
          child (cts/setup-shape {:type :rect :x 0 :y 0 :width 40 :height 30})
          bounds (rect->bounds (grc/make-rect 0 0 200 200))
          child-bounds (rect->bounds (grc/make-rect 0 0 40 30))
          objects {(:id frame) frame (:id child) child}
          lines (fld/init-layout-lines frame [[child-bounds child]] bounds
                                       {(:id frame) bounds (:id child) child-bounds} objects false)]
      (t/is (= 1 (count lines)))
      (t/is (= 1 (:num-children (first lines)))))))

(t/deftest flex-space-distribution-starts-at-the-minimum-and-stops-at-the-maximum
  (t/is (= [{:min-size 20 :max-size 30 :size 30}
            {:min-size 10 :max-size 100 :size 40}]
           (fld/distribute-space :size :min-size :max-size 30 70
                                 [{:min-size 20 :max-size 30}
                                  {:min-size 10 :max-size 100}])))
  (t/is (= [{:min-size 20 :max-size 30 :size 30}
            {:min-size 10 :max-size 40 :size 40}]
           (fld/distribute-space :size :min-size :max-size 30 100
                                 [{:min-size 20 :max-size 30}
                                  {:min-size 10 :max-size 40}])))
  (t/is (= [[{:min-size 10 :max-size 10 :size 10}] 5]
           (fld/add-space-to-items :size :min-size :max-size 5
                                   [{:min-size 10 :max-size 10 :size 10}]))))

(t/deftest calculate-params-of-hidden-children-only-is-nil
  ;; hidden children take no part, so a board of only hidden ones has
  ;; nothing to derive the layout from, as a board with none
  (t/is (nil? (params-for-child {:x 10 :y 20 :width 50 :height 50 :hidden true}))))

;; ---- calculate-params direction ----
;;
;; Adding a flex layout derives the direction from how the shapes are
;; placed. It used to come from the vector between the centres alone, so
;; a wide box over a narrow one, with the same left edge, read as a row
;; with no gap (#13041).

(defn- stack-params
  "The direction and gaps `calculate-params` picks for rectangles given
  as [x y width height], bottom layer first (the order of the parent)."
  [rects]
  (let [parent  (cts/setup-shape {:type :frame :x 0 :y 0 :width 1000 :height 1000})
        shapes  (mapv (fn [[x y width height]]
                        (cts/setup-shape {:type :rect :parent-id (:id parent) :frame-id (:id parent)
                                          :x x :y y :width width :height height}))
                      rects)
        parent  (assoc parent :shapes (mapv :id shapes))
        objects (into {(:id parent) parent} (map (juxt :id identity)) shapes)
        params  (flparams/calculate-params objects shapes parent)]
    {:direction  (:layout-flex-dir params)
     :row-gap    (get-in params [:layout-gap :row-gap])
     :column-gap (get-in params [:layout-gap :column-gap])}))

(defn- column [direction gap] {:direction direction :row-gap gap :column-gap 0})
(defn- row [direction gap] {:direction direction :row-gap 0 :column-gap gap})

(t/deftest calculate-params-wide-box-over-narrow-box-is-a-column
  ;; The case of the report: 10 px between a 300 and a 50 wide box
  (t/is (= (column :column-reverse 10)
           (stack-params [[0 0 300 40] [0 50 50 40]])))
  (t/is (= (column :column 10)
           (stack-params [[0 50 50 40] [0 0 300 40]]))))

(t/deftest calculate-params-equal-boxes-stacked-keep-their-gap
  (t/is (= (column :column-reverse 20)
           (stack-params [[0 0 100 40] [0 60 100 40]])))
  (t/is (= (column :column 20)
           (stack-params [[0 60 100 40] [0 0 100 40]]))))

(t/deftest calculate-params-direction-does-not-depend-on-the-widest-box-layer
  ;; Three left aligned boxes, 10 px apart, whichever one is created last
  (t/is (= (column :column-reverse 10)
           (stack-params [[0 0 300 20] [0 30 120 20] [0 60 200 20]])))
  (t/is (= (column :column 10)
           (stack-params [[0 60 200 20] [0 30 120 20] [0 0 300 20]]))))

(t/deftest calculate-params-tall-box-beside-short-box-is-a-row
  (t/is (= (row :row-reverse 10)
           (stack-params [[0 0 40 300] [50 0 40 50]])))
  (t/is (= (row :row 10)
           (stack-params [[50 0 40 50] [0 0 40 300]]))))

(t/deftest calculate-params-staggered-chain-is-a-column
  (t/is (= (column :column-reverse 20)
           (stack-params [[0 0 100 40] [30 60 100 40] [60 120 100 40]]))))

(t/deftest calculate-params-touching-boxes-have-no-gap
  (t/is (= (column :column-reverse 0)
           (stack-params [[0 0 100 40] [0 40 100 40]]))))

;; The render engine works with 32-bit floats, so a size typed as 40 can be
;; stored as 40.00000059604645.

(t/deftest calculate-params-touching-boxes-with-float-noise-are-a-column
  (let [params (stack-params [[0 0 300 40.00000059604645] [0 40 50 40]])]
    (t/is (= :column-reverse (:direction params)))
    (t/is (mth/close? 0 (:row-gap params)))))

(t/deftest calculate-params-touching-boxes-with-float-noise-are-a-row
  (let [params (stack-params [[0 0 40.00000059604645 300] [40 0 40 50]])]
    (t/is (= :row-reverse (:direction params)))
    (t/is (mth/close? 0 (:column-gap params)))))

(t/deftest calculate-params-touching-boxes-far-from-the-origin-are-a-column
  ;; 32-bit floats are 0.002 apart at this distance
  (t/is (= :column-reverse
           (:direction (stack-params [[0 20000 300 40.002] [0 20040 50 40]])))))

(t/deftest calculate-params-out-of-line-stack-with-float-noise-is-a-column
  (t/is (= :column
           (:direction (stack-params [[200 40 100 40]
                                      [50 80 200 40]
                                      [0 0 100 40.00000059604645]])))))

(t/deftest calculate-params-stack-overlapping-by-a-pixel-is-a-column
  (t/is (= (column :column-reverse 0)
           (stack-params [[0 0 300 40] [0 39 50 40]]))))

(t/deftest calculate-params-boxes-side-by-side-overlapping-by-a-pixel-are-a-row
  (t/is (= (row :row-reverse 0)
           (stack-params [[0 0 40 300] [39 0 40 50]]))))

(t/deftest calculate-params-stack-overlapping-by-a-quarter-is-a-column
  (t/is (= (column :column 0)
           (stack-params [[0 60 200 40] [0 30 50 40] [0 0 300 40]]))))

(t/deftest calculate-params-box-on-the-corner-of-another-follows-the-centres
  ;; Both axes overlap by half the small box, one of them with float noise
  (t/is (= {:direction :row-reverse :row-gap 0 :column-gap 0}
           (stack-params [[0 0 300 100] [290 90 20 20.00000059604645]]))))

(t/deftest calculate-params-box-inside-another-follows-the-centres
  (t/is (= {:direction :row-reverse :row-gap 0 :column-gap 0}
           (stack-params [[0 0 100 100] [70 50 20 20]]))))

(t/deftest calculate-params-flat-lines-side-by-side-are-a-row
  (t/is (= (row :row-reverse 20)
           (stack-params [[0 0 100 0.01] [120 0 100 0.01]]))))

(t/deftest calculate-params-without-a-clear-axis-follows-the-centres
  ;; A grid is laid out along both axes, a diagonal pair and boxes that
  ;; cover each other along neither: the vector between the centres
  ;; decides, as it did before
  (t/testing "grid"
    (t/is (= {:direction :row-reverse :row-gap 0 :column-gap 0}
             (stack-params [[0 0 100 40] [120 0 100 40] [0 60 100 40] [120 60 100 40]]))))
  (t/testing "diagonal"
    (t/is (= (row :row-reverse 50)
             (stack-params [[0 0 100 40] [150 100 100 40]])))
    (t/is (= (row :row 50)
             (stack-params [[150 100 100 40] [0 0 100 40]]))))
  (t/testing "partial overlap"
    (t/is (= {:direction :column-reverse :row-gap 0 :column-gap 0}
             (stack-params [[0 0 100 100] [50 50 100 100]])))))

(t/deftest calculate-params-aligned-pair-does-not-decide-for-a-distant-shape
  ;; Two boxes stacked in a column and a third one far to the right: the
  ;; column holds for one pair only, so the centres decide for all three
  (t/is (= (row :row-reverse 490)
           (stack-params [[0 0 10 10] [0 20 10 10] [1000 100 10 10]])))
  (t/is (= (row :row 490)
           (stack-params [[1000 100 10 10] [0 20 10 10] [0 0 10 10]]))))

(t/deftest calculate-params-stack-with-an-item-out-of-line-is-a-column
  ;; The third box sits 50 px right of the other two: they only fit
  ;; one after another from top to bottom
  (t/is (= (column :column-reverse 20)
           (stack-params [[0 0 100 40] [0 60 100 40] [150 120 100 40]])))
  (t/is (= (column :column 20)
           (stack-params [[150 120 100 40] [0 60 100 40] [0 0 100 40]]))))

(t/deftest calculate-params-early-disagreement-follows-the-centres
  ;; Two boxes side by side over a column of boxes: neither axis holds
  (t/is (= (column :column-reverse 10)
           (stack-params (into [[0 0 100 40] [120 0 100 40]]
                               (map (fn [i] [0 (* 60 (inc i)) 100 40]))
                               (range 5))))))

(def ^:private large-count
  "Enough boxes that checking every pair of them would be slow."
  5000)

(t/deftest calculate-params-large-column
  (t/is (= (column :column-reverse 10)
           (stack-params (mapv (fn [i] [0 (* 20 i) 100 10]) (range large-count))))))

(t/deftest calculate-params-boxes-overlapping-on-both-axes-follow-the-centres
  ;; They cover each other across, so they are not a column even though
  ;; they also do down
  (t/is (= {:direction :row-reverse :row-gap 0 :column-gap 0}
           (stack-params [[0 0 100 100] [60 10 100 100]]))))

(t/deftest calculate-params-single-shape-is-a-row
  (t/is (= {:direction :row :row-gap 0 :column-gap 0}
           (stack-params [[0 0 100 100]]))))

;; ---- calculate-params with rotated, hidden and absolute shapes ----

(defn- rotate
  "`shape` rotated `angle` degrees around `center`."
  [shape center angle]
  (gsh/transform-shape shape (ctm/rotation-modifiers shape center angle)))

(defn- rect-shape
  "A rectangle at [x y width height] in `parent`, rotated around its own
  centre by `rotation` degrees."
  [parent [x y width height] & {:keys [rotation hidden absolute]}]
  (let [shape (cts/setup-shape {:type :rect :parent-id (:id parent) :frame-id (:id parent)
                                :x x :y y :width width :height height})]
    (cond-> shape
      rotation (rotate (gco/shape->center shape) rotation)
      hidden   (assoc :hidden true)
      absolute (assoc :layout-item-absolute true))))

(defn- params-of
  "What `calculate-params` returns for `shapes` in `parent`, bottom layer
  first, with the gaps and paddings rounded to two decimals."
  [parent shapes]
  (let [parent  (assoc parent :shapes (mapv :id shapes))
        objects (into {(:id parent) parent} (map (juxt :id identity)) shapes)
        round   #(/ (mth/round (* % 100)) 100)]
    (some-> (flparams/calculate-params objects shapes parent)
            (update :layout-gap update-vals round)
            (update :layout-padding update-vals round))))

(defn- board
  [x y width height]
  (cts/setup-shape {:type :frame :x x :y y :width width :height height}))

(t/deftest calculate-params-rotated-bars-side-by-side-are-a-row
  ;; 100x20 bars rotated 90 degrees look 20x100: side by side, 10 px
  ;; apart, the second 25 px lower. Unrotated they would be a column.
  (let [parent (board 0 0 1000 1000)
        params (params-of parent [(rect-shape parent [0 0 100 20] :rotation 90)
                                  (rect-shape parent [30 25 100 20] :rotation 90)])]
    (t/is (= :row-reverse (:layout-flex-dir params)))
    (t/is (= {:row-gap 0 :column-gap 10} (:layout-gap params)))))

(t/deftest calculate-params-rotated-tall-bar-beside-short-box-is-a-row
  ;; A 300x40 bar rotated 90 degrees looks 40x300, like the tall box of
  ;; calculate-params-tall-box-beside-short-box-is-a-row
  (let [parent (board 0 0 1000 1000)
        params (params-of parent [(rect-shape parent [-130 130 300 40] :rotation 90)
                                  (rect-shape parent [50 0 40 50])])]
    (t/is (= :row-reverse (:layout-flex-dir params)))
    (t/is (= {:row-gap 0 :column-gap 10} (:layout-gap params)))))

(t/deftest calculate-params-rotated-bars-keep-their-gap
  (let [parent (board 0 0 1000 1000)
        params (params-of parent [(rect-shape parent [160 130 300 40] :rotation 90)
                                  (rect-shape parent [210 130 300 40] :rotation 90)])]
    (t/is (= :row-reverse (:layout-flex-dir params)))
    (t/is (= {:row-gap 0 :column-gap 10} (:layout-gap params)))))

(t/deftest calculate-params-rotated-board-reads-its-children-along-its-axes
  ;; The board and its children rotated together: the children still form
  ;; a column along the board, with the board's padding
  (let [parent   (board 0 0 400 200)
        children [(rect-shape parent [20 30 300 40])
                  (rect-shape parent [20 80 50 40])]
        center   (gco/shape->center parent)
        parent   (rotate parent center 90)
        children (mapv #(rotate % center 90) children)
        params   (params-of parent children)]
    (t/is (= :column-reverse (:layout-flex-dir params)))
    (t/is (= {:row-gap 10 :column-gap 0} (:layout-gap params)))
    (t/is (= {:p1 30 :p2 20 :p3 30 :p4 20} (:layout-padding params)))))

(t/deftest calculate-params-only-hidden-shapes-gives-nothing
  (let [parent (board 0 0 1000 1000)]
    (t/is (nil? (params-of parent [(rect-shape parent [0 0 100 40] :hidden true)
                                   (rect-shape parent [0 60 100 40] :hidden true)])))))

(t/deftest calculate-params-leaves-absolute-shapes-out
  ;; The absolute one is far to the right and above the column, so it
  ;; would change the direction, the gap and the padding
  (let [parent (board 0 0 2000 1000)
        column [(rect-shape parent [20 150 100 40])
                (rect-shape parent [20 90 200 40])
                (rect-shape parent [20 30 300 40])]
        params (params-of parent (conj column (rect-shape parent [1000 0 10 10] :absolute true)))]
    (t/is (= :column (:layout-flex-dir params)))
    (t/is (= {:row-gap 20 :column-gap 0} (:layout-gap params)))
    (t/is (= {:p1 30 :p2 20 :p3 30 :p4 20} (:layout-padding params)))))

(t/deftest calculate-params-only-absolute-shapes-gives-nothing
  (let [parent (board 0 0 1000 1000)]
    (t/is (nil? (params-of parent [(rect-shape parent [0 0 100 40] :absolute true)
                                   (rect-shape parent [0 60 100 40] :absolute true)])))))

;; ---- layout-initializer, order of the children ----

(defn- board-with
  "The objects of a board with a rectangle per entry of `rects`, bottom
  layer first: its name, [x y width height] and optional attributes."
  [board-attrs rects]
  (let [board  (cts/setup-shape (merge {:type :frame :x 0 :y 0 :width 1000 :height 1000} board-attrs))
        shapes (mapv (fn [[shape-name [x y width height] attrs]]
                       (cts/setup-shape (merge {:type :rect :name shape-name
                                                :parent-id (:id board) :frame-id (:id board)
                                                :x x :y y :width width :height height}
                                               attrs)))
                     rects)
        board  (assoc board :shapes (mapv :id shapes))]
    {:board board
     :objects (into {(:id board) board} (map (juxt :id identity)) shapes)}))

(defn- add-flex-layout
  "The direction of the board and the names of its children, bottom layer
  first, once it gets a flex layout."
  [{:keys [board objects]}]
  (let [board ((cls/layout-initializer :flex true true) board objects)]
    [(:layout-flex-dir board)
     (mapv #(:name (get objects %)) (:shapes board))]))

(t/deftest flex-layout-orders-a-shuffled-column-as-it-looks
  (t/is (= [:column ["bottom" "middle" "top"]]
           (add-flex-layout (board-with {} [["middle" [0 60 200 40]]
                                            ["bottom" [0 120 100 40]]
                                            ["top"    [0 0 300 40]]])))))

(t/deftest flex-layout-orders-a-shuffled-row-as-it-looks
  (t/is (= [:row ["right" "centre" "left"]]
           (add-flex-layout (board-with {} [["centre" [60 0 40 200]]
                                            ["right"  [120 0 40 100]]
                                            ["left"   [0 0 40 300]]])))))

(t/deftest flex-layout-orders-a-shuffled-reversed-column-as-it-looks
  (t/is (= [:column-reverse ["top" "middle" "bottom"]]
           (add-flex-layout (board-with {} [["middle" [0 60 200 40]]
                                            ["top"    [0 0 300 40]]
                                            ["bottom" [0 150 100 40]]])))))

(t/deftest flex-layout-keeps-the-order-of-children-already-in-order
  (t/is (= [:column-reverse ["top" "bottom"]]
           (add-flex-layout (board-with {} [["top"    [0 0 300 40]]
                                            ["bottom" [0 60 50 40]]])))))

(t/deftest flex-layout-keeps-hidden-children-at-their-index
  (t/is (= [:column ["bottom" "hidden" "middle" "top"]]
           (add-flex-layout (board-with {} [["middle" [0 60 200 40]]
                                            ["hidden" [0 500 10 10] {:hidden true}]
                                            ["bottom" [0 120 100 40]]
                                            ["top"    [0 0 300 40]]])))))

(t/deftest flex-layout-keeps-absolute-children-at-their-index
  (t/is (= [:column ["bottom" "absolute" "middle" "top"]]
           (add-flex-layout (board-with {} [["middle"   [0 60 200 40]]
                                            ["absolute" [1000 0 10 10] {:layout-item-absolute true}]
                                            ["bottom"   [0 120 100 40]]
                                            ["top"      [0 0 300 40]]])))))

(defn- with-layout
  "The board and objects of `world` once the board has a layout of `type`."
  [{:keys [board objects]} type]
  (let [board ((cls/layout-initializer type true true) board objects)]
    {:board board
     :objects (assoc objects (:id board) board)}))

(t/deftest flex-layout-over-a-grid-keeps-the-order-of-children-already-in-order
  (t/is (= [:column ["bottom" "middle" "top"]]
           (-> (board-with {} [["bottom" [0 120 100 40]]
                               ["middle" [0 60 200 40]]
                               ["top"    [0 0 300 40]]])
               (with-layout :grid)
               (add-flex-layout)))))

(t/deftest flex-layout-over-a-flex-layout-keeps-its-direction-and-order
  (t/is (= [:column ["bottom" "middle" "top"]]
           (-> (board-with {} [["bottom" [0 120 100 40]]
                               ["middle" [0 60 200 40]]
                               ["top"    [0 0 300 40]]])
               (with-layout :flex)
               (add-flex-layout)))))

(t/deftest flex-layout-over-a-grid-ignores-the-z-index-of-its-children
  ;; the z-index changes what is painted on top, not the order in the layout
  (t/is (= [:column ["bottom" "middle" "top"]]
           (-> (board-with {} [["bottom" [0 120 100 40] {:layout-item-z-index 5}]
                               ["middle" [0 60 200 40]]
                               ["top"    [0 0 300 40]]])
               (with-layout :grid)
               (add-flex-layout)))))

(t/deftest flex-layout-keeps-the-order-of-children-without-a-clear-axis
  (t/is (= [:row-reverse ["c" "a" "d" "b"]]
           (add-flex-layout (board-with {} [["c" [120 60 100 40]]
                                            ["a" [0 0 100 40]]
                                            ["d" [0 60 100 40]]
                                            ["b" [120 0 100 40]]])))))

(t/deftest flex-layout-keeps-the-order-of-children-side-by-side-in-a-column
  ;; "left" and "right" start at the same height, one of them with float noise
  (t/is (= [:column-reverse ["header" "left" "right"]]
           (add-flex-layout (board-with {} [["header" [0 0 300 20]]
                                            ["left"   [0 100.00000059604645 100 20]]
                                            ["right"  [200 100 100 20]]])))))

(t/deftest flex-layout-keeps-the-order-of-the-children-of-a-copy
  (t/is (= [:column ["middle" "bottom" "top"]]
           (add-flex-layout (board-with {:shape-ref (uuid/next)}
                                        [["middle" [0 60 200 40]]
                                         ["bottom" [0 120 100 40]]
                                         ["top"    [0 0 300 40]]])))))
