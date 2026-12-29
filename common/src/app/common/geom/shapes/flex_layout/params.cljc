;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.geom.shapes.flex-layout.params
  (:require
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes.common :as gco]
   [app.common.math :as mth]
   [app.common.types.shape-tree :as ctt]
   [app.common.types.shape.layout :as ctl]))

(defn- direction-from-vector
  "The direction closest to `vector`, the sum of the vectors from the
  first shape to the centre of each shape."
  [vector]
  (let [angle (mod (gpt/signed-angle-with-other vector (gpt/point 1 0)) 360)

        t1 (min (abs (-  angle 0)) (abs (-  angle 360)))
        t2 (abs (- angle 90))
        t3 (abs (- angle 180))
        t4 (abs (- angle 270))

        tmin (min t1 t2 t3 t4)]
    (cond
      (mth/close? tmin t1) :row
      (mth/close? tmin t2) :column-reverse
      (mth/close? tmin t3) :row-reverse
      (mth/close? tmin t4) :column)))

;; Covers the noise of 32-bit float coordinates, below the 0.01 minimum size of a flat shape.
(def ^:private overlap-tolerance 0.005)

;; Two overlaps closer than this proportion are the same one with float noise.
(def ^:private same-overlap-ratio 0.99)

(defn- overlap-ratio
  "The part of the shorter of the ranges [a1 a2] and [b1 b2] that the
  other one covers, from 0 to 1. Zero when they share no more than a
  point, float noise aside."
  [[a1 a2] [b1 b2]]
  (let [length (- (min a2 b2) (max a1 b1))]
    (if (> length overlap-tolerance)
      (/ length (min (- a2 a1) (- b2 b1)))
      0)))

(defn- axis-range
  [selrect k1 k2]
  [(min (k1 selrect) (k2 selrect))
   (max (k1 selrect) (k2 selrect))])

(defn- chain-along?
  "Whether `selrects`, ordered along the axis given by `m1` `m2`, follow
  one another on it: each one overlaps the next less on it than on the
  cross axis given by `c1` `c2`. Stops at the first pair that does not."
  [selrects m1 m2 c1 c2]
  (->> selrects
       (sort-by #(min (m1 %) (m2 %)))
       (partition 2 1)
       (every? (fn [[a b]]
                 (< (overlap-ratio (axis-range a m1 m2) (axis-range b m1 m2))
                    (* same-overlap-ratio
                       (overlap-ratio (axis-range a c1 c2) (axis-range b c1 c2))))))))

(defn- coordinate-range
  "The lowest and highest coordinate of `selrects` between `k1` and `k2`."
  [selrects k1 k2]
  (let [ranges (map #(axis-range % k1 k2) selrects)]
    [(apply min (map first ranges))
     (apply max (map second ranges))]))

(defn- spread-gap
  "The space left between `selrects` once they are placed along the
  axis given by its coordinates `k1` `k2` and its size `size-key`."
  [selrects k1 k2 size-key]
  (let [[lo hi] (coordinate-range selrects k1 k2)
        all-size (transduce (map size-key) + selrects)]
    (/ (- hi lo all-size)
       (dec (count selrects)))))

(defn- fits-along?
  "Whether `selrects` fit one after another along the axis given by `k1`
  `k2` and `size-key` without overlapping, float noise aside."
  [selrects k1 k2 size-key]
  (>= (spread-gap selrects k1 k2 size-key) (- overlap-tolerance)))

(defn- selrects-axis
  "The axis all of `selrects` are laid out along: :column when they form
  one chain from top to bottom, :row when they form one from left to
  right. Without a chain, the only axis they fit along without
  overlapping. Nil when neither tells."
  [selrects]
  (when (> (count selrects) 1)
    (cond
      (chain-along? selrects :y1 :y2 :x1 :x2) :column
      (chain-along? selrects :x1 :x2 :y1 :y2) :row
      :else
      (let [column? (fits-along? selrects :y1 :y2 :height)
            row?    (fits-along? selrects :x1 :x2 :width)]
        (cond
          (and column? (not row?)) :column
          (and row? (not column?)) :row)))))

(defn- direction-along
  "The direction along `axis` that follows `vector`, so the shapes keep
  their layer order: the first shape ends up at the start unless the
  rest are before it."
  [axis vector]
  (case axis
    :column (if (neg? (:y vector)) :column-reverse :column)
    :row    (if (neg? (:x vector)) :row-reverse :row)))

(defn- pick-direction
  "How the shapes are laid out: the axis their boxes are laid out along
  when they tell one, the way the centres are spread otherwise."
  [selrects vector]
  (if-let [axis (selrects-axis selrects)]
    (direction-along axis vector)
    (direction-from-vector vector)))

(defn- layout-gap
  [selrects direction]
  (let [several? (> (count selrects) 1)
        row-gap    (if (and several? (#{:column :column-reverse} direction))
                     (spread-gap selrects :y1 :y2 :height)
                     0)
        column-gap (if (and several? (#{:row :row-reverse} direction))
                     (spread-gap selrects :x1 :x2 :width)
                     0)]
    {:row-gap (max row-gap 0)
     :column-gap (max column-gap 0)}))

(defn- layout-padding
  [selrects parent-selrect]
  (let [[min-x _] (coordinate-range selrects :x1 :x2)
        [min-y _] (coordinate-range selrects :y1 :y2)
        p1 (max 0 (- min-y (:y1 parent-selrect)))
        p2 (max 0 (- min-x (:x1 parent-selrect)))]
    {:p1 p1 :p2 p2 :p3 p1 :p4 p2}))

(defn- untransformed?
  [shape]
  (let [transform (:transform shape)]
    (or (nil? transform) (gmt/unit? transform))))

(defn- layout-rect
  "The box `shape` covers along the axes of `parent`, rotation included,
  or along the page axes when there is no parent."
  [shape parent]
  (if (and (untransformed? shape)
           (or (nil? parent) (untransformed? parent)))
    (:selrect shape)
    (grc/points->rect
     (cond-> (:points shape)
       (some? parent)
       (gco/transform-points (gco/shape->center parent) (:transform-inverse parent))))))

(defn calculate-params
  "Given the shapes calculate its flex parameters (horizontal vs vertical, gaps, etc)"
  ([objects shapes]
   (calculate-params objects shapes nil))

  ([objects shapes parent]
   ;; hidden and absolute shapes take no part in the layout
   (when-let [shapes (seq (remove ctl/position-absolute? shapes))]
     (let [rects     (into {} (map (juxt :id #(layout-rect % parent))) shapes)

           points
           (->> shapes
                (map :id)
                (ctt/sort-z-index objects)
                (map (comp grc/rect->center rects)))

           start     (first points)
           end       (reduce (fn [acc p] (gpt/add acc (gpt/to-vec start p))) points)

           selrects  (mapv (comp rects :id) shapes)
           direction (pick-direction selrects (gpt/to-vec start end))]

       (cond-> {:layout-flex-dir direction
                :layout-gap (layout-gap selrects direction)}
         (some? parent)
         (assoc :layout-padding (layout-padding selrects (:selrect parent))))))))

(defn layout-order
  "The ids of `shapes`, given from the bottom layer up, in the order that
  keeps them where they are in a layout of `parent` along its direction.
  Shapes that start at the same point keep their order. Nil when the
  shapes are not laid out along that direction."
  [shapes {:keys [layout-flex-dir] :as parent}]
  (let [rects      (mapv #(layout-rect % parent) shapes)
        column?    (contains? #{:column :column-reverse} layout-flex-dir)
        ;; the top layer goes first, so only a reversed layout starts at the bottom one
        ascending? (contains? #{:column-reverse :row-reverse} layout-flex-dir)
        start      (if column? :y1 :x1)
        position   (fn [[_ rect]]
                     (cond-> (mth/precision (start rect) 2)
                       (not ascending?) (-)))]
    (when (= (selrects-axis rects) (if column? :column :row))
      (->> (map vector shapes rects)
           (sort-by position)
           (mapv (comp :id first))))))
