;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.geom.shapes.transforms
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes.common :as gco]
   [app.common.logging :as l]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.types.modifiers :as ctm]
   [app.common.types.path :as path]
   [app.common.types.shape.radius :as ctsr]))

#?(:clj (set! *warn-on-reflection* true))

(defn- valid-point?
  [o]
  (and ^boolean (gpt/point? o)
       ^boolean (d/num? (dm/get-prop o :x)
                        (dm/get-prop o :y))))

;; --- Relative Movement

(defn- move-selrect
  [selrect pt]
  (if (and ^boolean (some? selrect)
           ^boolean (valid-point? pt))
    (let [x  (dm/get-prop selrect :x)
          y  (dm/get-prop selrect :y)
          w  (dm/get-prop selrect :width)
          h  (dm/get-prop selrect :height)
          dx (dm/get-prop pt :x)
          dy (dm/get-prop pt :y)]

      (grc/make-rect
       (if ^boolean (d/num? x) (+ dx x)  x)
       (if ^boolean (d/num? y)  (+ dy y)  y)
       w
       h))
    selrect))

(defn- move-points
  [points move-vec]
  (if (valid-point? move-vec)
    (mapv #(gpt/add % move-vec) points)
    points))

;; FIXME: deprecated
(defn move-position-data
  [position-data delta]
  (when (some? position-data)
    (let [dx (dm/get-prop delta :x)
          dy (dm/get-prop delta :y)]
      (if (d/num? dx dy)
        (mapv #(-> %
                   (update :x + dx)
                   (update :y + dy))
              position-data)
        position-data))))

(defn transform-position-data
  [position-data transform]
  (when (some? position-data)
    (let [dx (dm/get-prop transform :e)
          dy (dm/get-prop transform :f)]
      (if (d/num? dx dy)
        (mapv #(-> %
                   (update :x + dx)
                   (update :y + dy))
              position-data)
        position-data))))

;; FIXME: review performance of this; this function is executing too
;; many times, including when the point vector is 0,0. This function
;; can be implemented in function of transform which is already mor
;; performant

(defn move
  "Move the shape relatively to its current
  position applying the provided delta."
  [shape point]
  (let [type (dm/get-prop shape :type)
        dx   (dm/get-prop point :x)
        dy   (dm/get-prop point :y)
        dx   (d/check-num dx 0)
        dy   (d/check-num dy 0)
        mvec (gpt/point dx dy)]

    (-> shape
        (update :selrect move-selrect mvec)
        (update :points move-points mvec)
        (d/update-when :x d/safe+ dx)
        (d/update-when :y d/safe+ dy)
        (d/update-when :position-data move-position-data mvec)
        (cond-> (or (= :bool type) (= :path type))
          (update :content path/move-content mvec)))))

;; --- Absolute Movement

(defn absolute-move
  "Move the shape to the exactly specified position."
  [shape pos]
  (when shape
    (let [x  (dm/get-prop pos :x)
          y  (dm/get-prop pos :y)
          sr (dm/get-prop shape :selrect)
          px (dm/get-prop sr :x)
          py (dm/get-prop sr :y)
          dx (- (d/check-num x) px)
          dy (- (d/check-num y) py)]
      (move shape (gpt/point dx dy)))))

;; --- Transformation matrix operations

(defn transform-matrix
  "Returns a transformation matrix without changing the shape properties.
  The result should be used in a `transform` attribute in svg"
  ([shape]
   (transform-matrix shape nil))

  ([shape params]
   (transform-matrix shape params (or (gco/shape->center shape) (gpt/point 0 0))))

  ([{:keys [flip-x flip-y transform] :as shape} {:keys [no-flip]} shape-center]
   (-> (gmt/matrix)
       (gmt/translate shape-center)

       (cond-> (some? transform)
         (gmt/multiply transform))

       (cond-> (and flip-x no-flip)
         (gmt/scale (gpt/point -1 1)))

       (cond-> (and flip-y no-flip)
         (gmt/scale (gpt/point 1 -1)))

       (gmt/translate (gpt/negate shape-center)))))

(defn inverse-transform-matrix
  ([shape]
   (inverse-transform-matrix shape nil))

  ([shape params]
   (inverse-transform-matrix shape params (or (gco/shape->center shape) (gpt/point 0 0))))

  ([{:keys [flip-x flip-y transform-inverse] :as shape} {:keys [no-flip]} shape-center]
   (-> (gmt/matrix)
       (gmt/translate shape-center)

       (cond-> (and flip-x no-flip)
         (gmt/scale (gpt/point -1 1)))

       (cond-> (and flip-y no-flip)
         (gmt/scale (gpt/point 1 -1)))

       (cond-> (some? transform-inverse)
         (gmt/multiply transform-inverse))

       (gmt/translate (gpt/negate shape-center)))))

(defn transform-str
  ([shape]
   (transform-str shape nil))

  ([{:keys [transform flip-x flip-y] :as shape} {:keys [no-flip] :as params}]
   (if (and (some? shape)
            (or (some? transform)
                (and no-flip flip-x)
                (and no-flip flip-y)))
     (dm/str (transform-matrix shape params))
     "")))

;; FIXME: move to geom rect?
(defn transform-rect
  "Transform a rectangles and changes its attributes"
  [rect matrix]

  (let [points (-> (grc/rect->points rect)
                   (gco/transform-points matrix))]
    (grc/points->rect points)))

(defn transform-points-matrix
  [selrect [d1 d2 _ d4]]
  ;; If the coordinates are very close to zero (but not zero) the rounding can mess with the
  ;; transforms. So we round to zero the values
  (let [x1  (mth/round-to-zero (dm/get-prop selrect :x1))
        y1  (mth/round-to-zero (dm/get-prop selrect :y1))
        x2  (mth/round-to-zero (dm/get-prop selrect :x2))
        y2  (mth/round-to-zero (dm/get-prop selrect :y2))

        det (+ (- (* (- y1 y2) x1)
                  (* (- y1 y2) x2))
               (* (- y1 y1) x1))]

    (when-not (zero? det)
      (let [ma0 (mth/round-to-zero (dm/get-prop d1 :x))
            ma1 (mth/round-to-zero (dm/get-prop d2 :x))
            ma2 (mth/round-to-zero (dm/get-prop d4 :x))
            ma3 (mth/round-to-zero (dm/get-prop d1 :y))
            ma4 (mth/round-to-zero (dm/get-prop d2 :y))
            ma5 (mth/round-to-zero (dm/get-prop d4 :y))

            mb0 (/ (- y1 y2) det)
            mb1 (/ (- x1 x2) det)
            mb2 (/ (- (* x2 y2) (* x1 y1)) det)
            mb3 (/ (- y2 y1) det)
            mb4 (/ (- x1 x1) det)
            mb5 (/ (- (* x1 y1) (* x1 y2)) det)
            mb6 (/ (- y1 y1) det)
            mb7 (/ (- x2 x1) det)
            mb8 (/ (- (* x1 y1) (* x2 y1)) det)]

        (gmt/matrix (+ (* ma0 mb0)
                       (* ma1 mb3)
                       (* ma2 mb6))
                    (+ (* ma3 mb0)
                       (* ma4 mb3)
                       (* ma5 mb6))
                    (+ (* ma0 mb1)
                       (* ma1 mb4)
                       (* ma2 mb7))
                    (+ (* ma3 mb1)
                       (* ma4 mb4)
                       (* ma5 mb7))
                    (+ (* ma0 mb2)
                       (* ma1 mb5)
                       (* ma2 mb8))
                    (+ (* ma3 mb2)
                       (* ma4 mb5)
                       (* ma5 mb8)))))))

(defn calculate-selrect
  [points center]

  (let [p1     (nth points 0)
        p2     (nth points 1)
        p4     (nth points 3)

        width  (mth/hypot
                (- (dm/get-prop p2 :x)
                   (dm/get-prop p1 :x))
                (- (dm/get-prop p2 :y)
                   (dm/get-prop p1 :y)))

        height (mth/hypot
                (- (dm/get-prop p1 :x)
                   (dm/get-prop p4 :x))
                (- (dm/get-prop p1 :y)
                   (dm/get-prop p4 :y)))]

    (grc/center->rect center width height)))

(defn calculate-transform
  [points center selrect]
  (let [transform (transform-points-matrix selrect points)

        ;; Calculate the transform by move the transformation to the center
        transform
        (when (some? transform)
          (-> (gmt/translate-matrix-neg center)
              (gmt/multiply! transform)
              (gmt/multiply! (gmt/translate-matrix center))))]

    ;; There is a rounding error when the matrix returned have float point values
    ;; when the matrix is unit we return a "pure" matrix so we don't accumulate
    ;; rounding problems
    (when ^boolean (gmt/matrix? transform)
      (if ^boolean (gmt/unit? transform)
        gmt/base
        transform))))

(defn calculate-geometry
  [points]
  (let [center     (gco/points->center points)
        selrect    (calculate-selrect points center)
        transform  (calculate-transform points center selrect)]
    [selrect transform (when (some? transform) (gmt/inverse transform))]))

(defn- adjust-shape-flips
  "After some transformations the flip-x/flip-y flags can change we need
  to check this before adjusting the selrect. `points'` are the points
  before the transformation and `points` the points after it. `turn` is the
  rotation in degrees the transform adds to the shape's own."
  [shape points' points turn]
  (let [p0'     (nth points' 0)
        p0      (nth points 0)

        ;; FIXME: unroll and remove point allocation here
        xv1     (gpt/to-vec p0' (nth points' 1))
        xv2     (gpt/to-vec p0  (nth points 1))
        dot-x   (gpt/dot xv1 xv2)

        yv1     (gpt/to-vec p0' (nth points' 3))
        yv2     (gpt/to-vec p0  (nth points 3))
        dot-y   (gpt/dot yv1 yv2)

        ;; A right-angle turn has a zero dot product. Coordinate roundoff
        ;; must not turn that into a reflection, regardless of shape size.
        flip-x? (and (neg? dot-x)
                     (not (mth/close? dot-x 0 (* 1e-10 (gpt/length xv1) (gpt/length xv2)))))
        flip-y? (and (neg? dot-y)
                     (not (mth/close? dot-y 0 (* 1e-10 (gpt/length yv1) (gpt/length yv2)))))

        ;; The edges' orientation reverses exactly under a reflection, which
        ;; then flips one axis. Without area the edges cannot tell.
        cross1  (- (* (:x xv1) (:y yv1)) (* (:y xv1) (:x yv1)))
        cross2  (- (* (:x xv2) (:y yv2)) (* (:y xv2) (:x yv2)))
        area?   (not (or (mth/close? cross1 0 (* 1e-10 (gpt/length xv1) (gpt/length yv1)))
                         (mth/close? cross2 0 (* 1e-10 (gpt/length xv2) (gpt/length yv2)))))
        mirror? (neg? (* cross1 cross2))

        [flip-x? flip-y?]
        (cond
          (not area?) [flip-x? flip-y?]
          ;; Without a reflection both flags flip only for a half turn the
          ;; rotation does not count, as a resize by -1 on both axes.
          (not mirror?)
          (let [edge-turn (mth/degrees (mth/atan2 (- (* (:x xv1) (:y xv2)) (* (:y xv1) (:x xv2)))
                                                  (gpt/dot xv1 xv2)))
                half?     (< (abs (- (mod (- edge-turn turn) 360) 180)) 1)]
            [half? half?])
          (not= flip-x? flip-y?) [flip-x? flip-y?]
          ;; A mirror axis at 45 degrees to the edges turns both by a right
          ;; angle. Flip the axis that keeps the final turn along the new x
          ;; edge: flipping y keeps the x edge's direction, flipping x
          ;; reverses it.
          :else
          (let [turn  (mth/radians (- turn (d/nilv (:rotation shape) 0)))
                sign  (if (:flip-x shape) -1 1)
                along (* sign (+ (* (mth/cos turn) (:x xv2)) (* (mth/sin turn) (:y xv2))))]
            [(neg? along) (not (neg? along))]))]

    (cond-> shape
      flip-x?
      (update :flip-x not)

      flip-y?
      (update :flip-y not)

      ;; the radius tokens keep to the corners they apply to
      (and (or flip-x? flip-y?) (seq (:applied-tokens shape)))
      (update :applied-tokens ctsr/mirror-token-corners flip-x? flip-y?)

      ;; Negate rotation only when an odd number of axes are flipped,
      ;; since flipping both axes is equivalent to a 180° rotation and
      ;; two negations would cancel each other out.
      (not= flip-x? flip-y?)
      (update :rotation -))))

(defn- apply-transform-move
  "Given a new set of points transformed, set up the rectangle so it keeps
  its properties. We adjust de x,y,width,height and create a custom transform"
  [shape transform-mtx]
  (let [type    (dm/get-prop shape :type)
        points  (gco/transform-points  (dm/get-prop shape :points) transform-mtx)
        selrect (gco/transform-selrect (dm/get-prop shape :selrect) transform-mtx)

        shape   (if (= type :text)
                  (update shape :position-data transform-position-data transform-mtx)
                  shape)
        shape   (if (or (= type :path) (= type :bool))
                  (update shape :content path/transform-content transform-mtx)
                  (assoc shape
                         :x (dm/get-prop selrect :x)
                         :y (dm/get-prop selrect :y)
                         :width (dm/get-prop selrect :width)
                         :height (dm/get-prop selrect :height)))]
    (-> shape
        (assoc :selrect selrect)
        (assoc :points points))))


(defn- turn-before-flips
  "`shape` with the rotation that turns it before its flips. Under one flip
  a shape may store the turn it takes after them, the opposite one; a
  transform adds its turn to, and a flip negates, the turn before them."
  [shape]
  (let [transform (:transform shape)]
    (if (and (some? transform)
             (not= (boolean (:flip-x shape)) (boolean (:flip-y shape))))
      (let [{:keys [a b c d]} transform
            sign     (if (:flip-x shape) -1 1)
            turn     (mth/degrees (mth/atan2 (* sign b) (* sign a)))
            rotation (d/nilv (:rotation shape) 0)
            same?    #(mth/close? (mod (- %1 %2 -180) 360) 180 0.01)
            ;; the axes of a skewed transform decompose into no turn
            square?  (mth/close? (/ (+ (* a c) (* b d))
                                    (max (* (mth/hypot a b) (mth/hypot c d)) 1e-12))
                                 0 1e-6)]
        (if (and square?
                 (neg? (- (* a d) (* b c)))
                 (not (same? rotation turn))
                 (same? rotation (- turn)))
          (assoc shape :rotation (mod turn 360))
          shape))
      shape)))

(defn- apply-transform-generic
  "Given a new set of points transformed, set up the rectangle so it keeps
  its properties. We adjust de x,y,width,height and create a custom transform"
  [shape transform-mtx turn]
  (let [shape     (turn-before-flips shape)
        base      (gco/get-points-with-area shape)
        points    (gco/transform-points base transform-mtx)

        shape     (adjust-shape-flips shape base points
                                      (+ turn (d/nilv (dm/get-in shape [:modifiers :rotation]) 0)))

        center    (gco/points->center points)
        selrect   (calculate-selrect points center)

        ;; Keep the previous pair when the new one is not a valid matrix:
        ;; a shape squashed almost flat far from the origin has an inverse
        ;; whose values overflow the range the backend accepts.
        [transform inverse]
        (let [transform (calculate-transform points center selrect)
              inverse (when (some? transform) (gmt/inverse transform))]
          (if (and (gmt/valid-matrix? transform) (gmt/valid-matrix? inverse))
            [transform inverse]
            [(:transform shape (gmt/matrix)) (:transform-inverse shape (gmt/matrix))]))

        type     (dm/get-prop shape :type)
        rotation (mod (+ (d/nilv (:rotation shape) 0)
                         (d/nilv (dm/get-in shape [:modifiers :rotation]) 0))
                      360)

        shape    (if (or (= type :path) (= type :bool))
                   (update shape :content path/transform-content transform-mtx)
                   (assoc shape
                          :x (dm/get-prop selrect :x)
                          :y (dm/get-prop selrect :y)
                          :width (dm/get-prop selrect :width)
                          :height (dm/get-prop selrect :height)))]
    (-> shape
        (assoc :transform transform)
        (assoc :transform-inverse inverse)
        (assoc :selrect selrect)
        ;; A shape collapsed to no height or width keeps points with the
        ;; area of its selrect, so a later layout still has both axes
        (assoc :points (gco/get-points-with-area {:type type
                                                  :points points
                                                  :selrect selrect
                                                  :transform transform}))
        (assoc :rotation rotation))))

(defn- finite-matrix?
  [m]
  (and ^boolean (mth/finite? (dm/get-prop m :a))
       ^boolean (mth/finite? (dm/get-prop m :b))
       ^boolean (mth/finite? (dm/get-prop m :c))
       ^boolean (mth/finite? (dm/get-prop m :d))
       ^boolean (mth/finite? (dm/get-prop m :e))
       ^boolean (mth/finite? (dm/get-prop m :f))))

(defn- safe-number?
  "Whether `v` is in the range the backend accepts for geometry."
  [v]
  (and ^boolean (mth/finite? v)
       (<= sm/min-safe-int v sm/max-safe-int)))

(defn- safe-point?
  [p]
  (and ^boolean (safe-number? (dm/get-prop p :x))
       ^boolean (safe-number? (dm/get-prop p :y))))

(defn- safe-geometry?
  [shape]
  (let [selrect (dm/get-prop shape :selrect)]
    (and (some? selrect)
         ^boolean (safe-number? (dm/get-prop selrect :x1))
         ^boolean (safe-number? (dm/get-prop selrect :y1))
         ^boolean (safe-number? (dm/get-prop selrect :x2))
         ^boolean (safe-number? (dm/get-prop selrect :y2))
         ^boolean (safe-number? (dm/get-prop selrect :width))
         ^boolean (safe-number? (dm/get-prop selrect :height))
         (every? safe-point? (dm/get-prop shape :points)))))

(defn- normalize-points
  "The shape with its points as Point instances, or nil when they cannot
  be converted. Points stored as plain maps would transform to nil."
  [shape]
  (let [points (dm/get-prop shape :points)]
    (cond
      (every? gpt/point? points)
      shape

      (every? gpt/point-like? points)
      (do
        (l/wrn :hint "converting plain-map points"
               :id (dm/get-prop shape :id))
        (assoc shape :points (mapv gpt/point points)))

      :else
      nil)))

(defn apply-transform
  "Given a new set of points transformed, set up the rectangle so it keeps
  its properties. We adjust de x,y,width,height and create a custom transform.

  Points stored as plain maps are converted to Point instances first. The
  shape is returned unchanged when the transform would leave it with
  invalid geometry: a non-finite matrix, points that cannot be converted,
  or a result without selrect or with values outside the range the
  backend accepts. `turn` is the rotation in degrees that the caller adds
  to the shape after the transform."
  ([shape transform-mtx]
   (apply-transform shape transform-mtx 0))
  ([shape transform-mtx turn]
   (if (nil? transform-mtx)
     shape
     (let [source (when ^boolean (finite-matrix? transform-mtx)
                    (normalize-points shape))
           result (when (some? source)
                    (if ^boolean (gmt/move? transform-mtx)
                      (apply-transform-move source transform-mtx)
                      (apply-transform-generic source transform-mtx turn)))]
       (if ^boolean (safe-geometry? result)
         result
         (do
           (l/wrn :hint "skipping transform that would invalidate shape geometry"
                  :id (dm/get-prop shape :id))
           shape))))))

(defn- update-group-viewbox
  "Updates the viewbox for groups imported from SVG's"
  [{:keys [selrect svg-viewbox] :as group} new-selrect]
  (let [;; Gets deltas for the selrect to update the svg-viewbox (for svg-imports)
        deltas {:x      (- (:x new-selrect 0)      (:x selrect 0))
                :y      (- (:y new-selrect 0)      (:y selrect 0))
                :width  (- (:width new-selrect 1)  (:width selrect 1))
                :height (- (:height new-selrect 1) (:height selrect 1))}]

    (cond-> group
      (and (some? svg-viewbox) (some? selrect) (some? new-selrect))
      (update :svg-viewbox
              #(-> %
                   (update :x + (:x deltas))
                   (update :y + (:y deltas))
                   (update :width + (:width deltas))
                   (update :height + (:height deltas)))))))

(defn update-group-selrect
  [group children]
  (let [;; Points for every shape inside the group
        points (->> children (mapcat :points))

        shape-center (gco/points->center points)

        ;; Fixed problem with empty groups. Should not happen (but it does)
        points (if (empty? points) (:points group) points)

        ;; Invert to get the points minus the transforms applied to the group
        base-points (gco/transform-points points shape-center (:transform-inverse group (gmt/matrix)))

        ;; FIXME: looks redundant operation points -> rect -> points
        ;; Defines the new selection rect with its transformations
        new-points (-> (grc/points->rect base-points)
                       (grc/rect->points)
                       (gco/transform-points shape-center (:transform group (gmt/matrix))))

        ;; Calculate the new selrect
        sr-transform (gmt/transform-in (gco/points->center new-points) (:transform-inverse group (gmt/matrix)))
        new-selrect
        (-> new-points
            (gco/transform-points sr-transform)
            (grc/points->rect))

        preserve-unflipped
        (fn [after attr]
          (if (or (get group attr) (get after attr))
            after
            (if (contains? group attr)
              (assoc after attr (get group attr))
              (dissoc after attr))))]

    ;; Updates the shape and the applytransform-rect will update the other properties
    (-> group
        (update-group-viewbox new-selrect)
        (assoc :selrect new-selrect)
        (assoc :points new-points)

        ;; We're regenerating the selrect from its children so we
        ;; need to remove the flip flags
        (assoc :flip-x false)
        (assoc :flip-y false)
        (apply-transform (gmt/matrix))
        ;; Regrouping still recalculates real flips. An unchanged unflipped
        ;; axis keeps its nil/false/absent value for exact undo and redo.
        (preserve-unflipped :flip-x)
        (preserve-unflipped :flip-y))))

(defn update-mask-selrect
  [masked-group children]
  (let [mask (first children)]
    (-> masked-group
        (assoc :selrect (-> mask :selrect))
        (assoc :points  (-> mask :points))
        (assoc :x       (-> mask :selrect :x))
        (assoc :y       (-> mask :selrect :y))
        (assoc :width   (-> mask :selrect :width))
        (assoc :height  (-> mask :selrect :height))
        (assoc :flip-x  (-> mask :flip-x))
        (assoc :flip-y  (-> mask :flip-y)))))

;; FIXME: revisit
(defn update-shapes-geometry
  [objects ids]
  (->> ids
       (reduce
        (fn [objects id]
          (let [shape (get objects id)
                children (cfh/get-immediate-children objects id)
                shape
                (cond
                  (cfh/mask-shape? shape)
                  (update-mask-selrect shape children)

                  (cfh/bool-shape? shape)
                  (path/update-bool-shape shape objects)

                  (cfh/group-shape? shape)
                  (update-group-selrect shape children)

                  :else
                  shape)]
            (assoc objects id shape)))
        objects)))

(defn transform-shape
  ([shape]
   (let [modifiers (:modifiers shape)]
     (-> shape
         (dissoc :modifiers)
         (transform-shape modifiers))))

  ([shape modifiers]
   (if (and (some? shape) (some? modifiers) (not (ctm/empty? modifiers)))
     (let [transform (ctm/modifiers->transform modifiers)]
       (cond-> shape
         (and (some? transform)
              (not (cfh/root? shape)))
         (apply-transform transform (ctm/structure-rotation modifiers))

         (ctm/has-structure? modifiers)
         (ctm/apply-structure-modifiers modifiers)))
     shape)))

(defn apply-objects-modifiers
  ([objects modifiers]
   (apply-objects-modifiers objects modifiers (keys modifiers)))

  ([objects modifiers ids]
   (loop [objects objects
          ids (seq ids)]
     (if (empty? ids)
       objects
       (let [id (first ids)
             modifier (dm/get-in modifiers [id :modifiers])]
         (recur (d/update-when objects id transform-shape modifier)
                (rest ids)))))))

(defn transform-bounds
  ([points modifiers]
   (transform-bounds points nil modifiers))

  ([points center modifiers]
   (let [transform (ctm/modifiers->transform modifiers)]
     (cond-> points
       (some? transform)
       (gco/transform-points center transform)))))

(defn transform-selrect
  [selrect modifiers]
  (-> selrect
      (grc/rect->points)
      (transform-bounds modifiers)
      (grc/points->rect)))

(defn transform-selrect-matrix
  [selrect mtx]
  (-> selrect
      (grc/rect->points)
      (gco/transform-points mtx)
      (grc/points->rect)))

(declare apply-group-modifiers)

(defn apply-children-modifiers
  [objects modif-tree parent-modifiers children propagate?]
  (->> children
       (map (fn [child]
              (let [modifiers (cond-> (get-in modif-tree [(:id child) :modifiers])
                                propagate? (ctm/add-modifiers parent-modifiers))
                    child     (transform-shape child modifiers)
                    parent?   (cfh/group-like-shape? child)

                    modif-tree
                    (cond-> modif-tree
                      propagate?
                      (assoc-in [(:id child) :modifiers] modifiers))]

                (cond-> child
                  parent?
                  (apply-group-modifiers objects modif-tree propagate?)))))))

(defn apply-group-modifiers
  "Apply the modifiers to the group children to calculate its selection rect"
  ([group objects modif-tree]
   (apply-group-modifiers group objects modif-tree true))

  ([group objects modif-tree propagate?]
   (let [modifiers (get-in modif-tree [(:id group) :modifiers])
         children
         (as-> (:shapes group) $
           (map (d/getf objects) $)
           (apply-children-modifiers objects modif-tree modifiers $ propagate?))]
     (cond
       (cfh/mask-shape? group)
       (update-mask-selrect group children)

       (cfh/bool-shape? group)
       (transform-shape group modifiers)

       (cfh/group-shape? group)
       (update-group-selrect group children)

       :else
       group))))
