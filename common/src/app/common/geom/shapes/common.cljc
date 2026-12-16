;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.geom.shapes.common
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.math :as mth]
   [app.common.record :as cr]))

(def ^:private xf-keep-x (keep #(dm/get-prop % :x)))
(def ^:private xf-keep-y (keep #(dm/get-prop % :y)))

(defn shapes->rect
  "Returns a rect that contains all the shapes and is aware of the
  rotation of each shape. Mainly used for multiple selection."
  [shapes]
  (->> shapes
       (keep (fn [shape]
               (-> (dm/get-prop shape :points)
                   (grc/points->rect))))
       (grc/join-rects)))

(defn points->center
  [points]
  (let [ptx  (into [] xf-keep-x points)
        pty  (into [] xf-keep-y points)
        minx (reduce d/min ##Inf ptx)
        miny (reduce d/min ##Inf pty)
        maxx (reduce d/max ##-Inf ptx)
        maxy (reduce d/max ##-Inf pty)]
    (gpt/point (/ (+ minx maxx) 2.0)
               (/ (+ miny maxy) 2.0))))

(defn shape->center
  "Calculate the center of the shape."
  [shape]
  (grc/rect->center (dm/get-prop shape :selrect)))

(defn transform-points
  ([points matrix]
   (transform-points points nil matrix))

  ([points center matrix]
   (if (and ^boolean (gmt/matrix? matrix)
            ^boolean (seq points))
     (let [prev (if (some? center) (gmt/translate-matrix center) (cr/clone gmt/base))
           post (if (some? center) (gmt/translate-matrix-neg center) gmt/base)
           mtx  (-> prev
                    (gmt/multiply! matrix)
                    (gmt/multiply! post))]
       (mapv #(gpt/transform % mtx) points))
     points)))

(defn transform-selrect
  [selrect matrix]

  (dm/assert!
   "expected valid rect and matrix instances"
   (and (grc/rect? selrect)
        (gmt/matrix? matrix)))

  (let [x1 (dm/get-prop selrect :x1)
        y1 (dm/get-prop selrect :y1)
        x2 (dm/get-prop selrect :x2)
        y2 (dm/get-prop selrect :y2)
        p1 (gpt/point x1 y1)
        p2 (gpt/point x2 y2)
        c1 (gpt/transform! p1 matrix)
        c2 (gpt/transform! p2 matrix)]
    (grc/corners->rect c1 c2)))

(defn invalid-geometry?
  [{:keys [points selrect]}]

  (or ^boolean (mth/nan? (:x selrect))
      ^boolean (mth/nan? (:y selrect))
      ^boolean (mth/nan? (:width selrect))
      ^boolean (mth/nan? (:height selrect))
      ^boolean (some (fn [p]
                       (or ^boolean (mth/nan? (:x p))
                           ^boolean (mth/nan? (:y p))))
                     points)))

(defn- flat-points?
  "True when `points` have no area: a side of length 0, or both sides on
  one line, as a rotated shape squashed along a global axis leaves them."
  [[p0 p1 _ p3]]
  (let [dx1 (- (:x p1) (:x p0))
        dy1 (- (:y p1) (:y p0))
        dx3 (- (:x p3) (:x p0))
        dy3 (- (:y p3) (:y p0))]
    (or (mth/almost-zero? (gpt/distance p0 p1))
        (mth/almost-zero? (gpt/distance p0 p3))
        (mth/almost-zero? (- (* dx1 dy3) (* dy1 dx3))))))

(def ^:private flat-allowed-types
  "Shapes whose points can be flat: a path or a bool can be a straight
  line, and a group takes its geometry from its children."
  #{:path :bool :group})

(defn get-points-with-area
  "Points of `shape`. A transform that collapses a shape leaves its
  points with no area (a side of length 0, or all of them on one line
  when the shape is rotated), while its selrect keeps an area (at least
  the minimum size of 0.01). Layouts and later transforms need both
  axes, so in that case the points are rebuilt from the selrect and the
  transform, which are what the shape is drawn from."
  [{:keys [type points selrect transform]}]
  (if (and (not (contains? flat-allowed-types type)) (flat-points? points))
    (transform-points (grc/rect->points selrect)
                      (grc/rect->center selrect)
                      (d/nilv transform (gmt/matrix)))
    points))

(defn shape->points
  [{:keys [transform] :as shape}]
  (let [points (get-points-with-area shape)]
    (if (gmt/unit? transform)
      ;; Fix problem with precision could skew the shape
      ;; when there are no transforms the points are the selrect shape
      (let [p0 (nth points 0) ;; left top
            p2 (nth points 2) ;; right bottom
            p1 (gpt/point (:x p2) (:y p0))
            p3 (gpt/point (:x p0) (:y p2))]
        [p0 p1 p2 p3])
      points)))
