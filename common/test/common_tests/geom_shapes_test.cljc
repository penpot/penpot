;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.geom-shapes-test
  (:require
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.intersect :as gsin]
   [app.common.math :as mth :refer [close?]]
   [app.common.types.modifiers :as ctm]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [clojure.test :as t]))

(def default-path
  [{:command :move-to :params {:x 0 :y 0}}
   {:command :line-to :params {:x 20 :y 20}}
   {:command :line-to :params {:x 30 :y 30}}
   {:command :curve-to :params {:x 40 :y 40 :c1x 35 :c1y 35 :c2x 45 :c2y 45}}
   {:command :close-path}])

(defn create-test-shape
  ([type] (create-test-shape type {}))
  ([type params]
   (if (= type :path)
     (cts/setup-shape
      (into {:type :path
             :content (path/content (:content params default-path))}
            params))
     (cts/setup-shape
      (into {:type type
             :width 20
             :height 20}
            params)))))

(t/deftest regrouping-preserves-the-representation-of-unflipped-axes
  (doseq [horizontal [{} {:flip-x nil} {:flip-x false}]
          vertical   [{} {:flip-y nil} {:flip-y false}]]
    (let [group (merge (dissoc (create-test-shape :group) :flip-x :flip-y) horizontal vertical)
          child (create-test-shape :rect)
          after (gsh/update-group-selrect group [child])]
      (t/is (= (select-keys group [:flip-x :flip-y]) (select-keys after [:flip-x :flip-y])))
      (t/is (gsh/close-attrs? :points (:points child) (:points after) 1e-10))
      (t/is (= (select-keys after [:flip-x :flip-y])
               (select-keys (gsh/update-group-selrect after [child]) [:flip-x :flip-y]))))))

(t/deftest regrouping-still-recalculates-stale-flip-flags
  (let [group (create-test-shape :group {:flip-x true :flip-y true})
        child (create-test-shape :rect)
        after (gsh/update-group-selrect group [child])]
    (t/is (false? (:flip-x after)))
    (t/is (false? (:flip-y after)))
    (t/is (gsh/close-attrs? :points (:points child) (:points after) 1e-10))))

(t/deftest transform-shapes
  (t/testing "Shape without modifiers should stay the same"
    (t/are [type]
           (let [shape-before (create-test-shape type)
                 shape-after  (gsh/transform-shape shape-before)]
             (= shape-before shape-after))

      :rect :path))

  (t/testing "Transform shape with translation modifiers"
    (doseq [type [:rect :path]]
      (let [modifiers    (ctm/move-modifiers (gpt/point 10 -10))
            shape-before (create-test-shape type {:modifiers modifiers})
            shape-after  (gsh/transform-shape shape-before)]

        (t/is (not= shape-before shape-after))

        (t/is (close? (get-in shape-before [:selrect :x])
                      (- 10 (get-in shape-after  [:selrect :x]))))

        (t/is (close? (get-in shape-before [:selrect :y])
                      (+ 10 (get-in shape-after  [:selrect :y]))))

        (t/is (close? (get-in shape-before [:selrect :width])
                      (get-in shape-after  [:selrect :width])))

        (t/is (close? (get-in shape-before [:selrect :height])
                      (get-in shape-after  [:selrect :height]))))))

  (t/testing "Transform with empty translation"
    (t/are [type]
           (let [modifiers {:displacement (gmt/matrix)}
                 shape-before (create-test-shape type {:modifiers modifiers})
                 shape-after  (gsh/transform-shape shape-before)]
             (t/are [prop]
                    (t/is (close? (get-in shape-before [:selrect prop])
                                  (get-in shape-after [:selrect prop])))
               :x :y :width :height :x1 :y1 :x2 :y2))
      :rect :path))

  (t/testing "Transform shape with resize modifiers"
    (t/are [type]
           (let [modifiers (ctm/resize-modifiers (gpt/point 2 2) (gpt/point 0 0))
                 shape-before (create-test-shape type {:modifiers modifiers})
                 shape-after  (gsh/transform-shape shape-before)]
             (t/is (not= shape-before shape-after))

             (t/is (close? (get-in shape-before [:selrect :x])
                           (get-in shape-after  [:selrect :x])))

             (t/is (close? (get-in shape-before [:selrect :y])
                           (get-in shape-after  [:selrect :y])))

             (t/is (close? (* 2 (get-in shape-before [:selrect :width]))
                           (get-in shape-after  [:selrect :width])))

             (t/is (close? (* 2 (get-in shape-before [:selrect :height]))
                           (get-in shape-after  [:selrect :height]))))
      :rect :path))

  (t/testing "Transform with empty resize"
    (t/are [type]
           (let [modifiers (ctm/resize-modifiers (gpt/point 1 1) (gpt/point 0 0))
                 shape-before (create-test-shape type {:modifiers modifiers})
                 shape-after  (gsh/transform-shape shape-before)]
             (t/are [prop]
                    (t/is (close? (get-in shape-before [:selrect prop])
                                  (get-in shape-after [:selrect prop])))
               :x :y :width :height :x1 :y1 :x2 :y2))
      :rect :path))

  (t/testing "Transform with resize=0"
    (let [modifiers    (ctm/resize-modifiers (gpt/point 0 0) (gpt/point 0 0))
          shape-before (create-test-shape :rect {:modifiers modifiers})
          shape-after  (gsh/transform-shape shape-before)]
      (t/is (close? 0.01 (get-in shape-after  [:selrect :width])))
      (t/is (close? 0.01 (get-in shape-after  [:selrect :height])))))

  (t/testing "Transform shape with rotation modifiers"
    (t/are [type]
           (let [shape-before (create-test-shape type)
                 modifiers (ctm/rotation-modifiers shape-before (gsh/shape->center shape-before) 30)
                 shape-before (assoc shape-before :modifiers modifiers)
                 shape-after  (gsh/transform-shape shape-before)]

             (t/is (close? (get-in shape-before [:selrect :x])
                           (get-in shape-after  [:selrect :x])))

             (t/is (close? (get-in shape-before [:selrect :y])
                           (get-in shape-after  [:selrect :y])))

             (t/is (= (count (:points shape-before)) (count (:points shape-after))))

             (for [idx (range 0 (count (:point shape-before)))]
               (do (t/is (not (close? (get-in shape-before [:points idx :x])
                                      (get-in shape-after [:points idx :x]))))
                   (t/is (not (close? (get-in shape-before [:points idx :y])
                                      (get-in shape-after [:points idx :y])))))))
      :rect :path))

  (t/testing "Transform shape with rotation = 0 should leave equal selrect"
    (t/are [type]
           (let [shape-before (create-test-shape type)
                 modifiers (ctm/rotation-modifiers shape-before (gsh/shape->center shape-before) 0)
                 shape-after  (gsh/transform-shape (assoc shape-before :modifiers modifiers))]
             (t/are [prop]
                    (t/is (close? (get-in shape-before [:selrect prop])
                                  (get-in shape-after [:selrect prop])))
               :x :y :width :height :x1 :y1 :x2 :y2))
      :rect :path))

  (t/testing "Transform shape with invalid selrect fails gracefully"
    (t/are [type selrect]
           (let [modifiers    (ctm/move-modifiers 0 0)
                 shape-before (create-test-shape type {:selrect selrect})
                 shape-after  (gsh/transform-shape shape-before modifiers)]

             (t/is (grc/close-rect? (:selrect shape-before)
                                    (:selrect shape-after))))

      :rect (grc/make-rect 0 0 ##Inf ##Inf)
      :path (grc/make-rect 0 0 ##Inf ##Inf))))

(t/deftest points-to-selrect
  (let [points [(gpt/point 0.5 0.5)
                (gpt/point -1 -2)
                (gpt/point 20 65.2)
                (gpt/point 12 -10)]
        result (grc/points->rect points)
        expect {:x -1.0, :y -10.0, :width 21.0, :height 75.2}]

    (t/is (= (:x expect) (:x result)))
    (t/is (= (:y expect) (:y result)))
    (t/is (= (:width expect) (:width result)))
    (t/is (= (:height expect) (:height result)))))

(t/deftest shape-has-point-pred
  (let [{:keys [points] :as shape} (create-test-shape :rect {})
        point1 (first points)
        point2 (update point1 :x - 100)]
    (t/is (true? (gsin/fast-has-point? shape point1)))
    (t/is (true? (gsin/slow-has-point? shape point1)))
    (t/is (false? (gsin/fast-has-point? shape point2)))
    (t/is (false? (gsin/fast-has-point? shape point2)))))

;; ---- adjust-shape-flips (via apply-transform / transform-shape) ----

(t/deftest flip-x-only-toggles-flip-x-and-negates-rotation
  (t/testing "Flipping only X axis toggles flip-x and negates rotation"
    ;; Build a rect with a known rotation, then apply a scale(-1, 1)
    ;; from the left edge to simulate an X-axis flip.
    (let [shape  (create-test-shape :rect {:rotation 30})
          ;; Flip horizontally about x=0 (left edge of shape)
          origin (gpt/point (get-in shape [:selrect :x]) (get-in shape [:selrect :y]))
          mods   (ctm/resize-modifiers (gpt/point -1 1) origin)
          result (gsh/transform-shape shape mods)]
      ;; flip-x should have been toggled (from nil/false to true)
      (t/is (true? (:flip-x result)))
      ;; flip-y should NOT be set
      (t/is (not (true? (:flip-y result))))
      ;; rotation is negated then normalised into [0,360): -30 mod 360 = 330
      (t/is (mth/close? 330 (:rotation result))))))

(t/deftest flip-y-only-toggles-flip-y-and-negates-rotation
  (t/testing "Flipping only Y axis toggles flip-y and negates rotation"
    (let [shape  (create-test-shape :rect {:rotation 45})
          origin (gpt/point (get-in shape [:selrect :x]) (get-in shape [:selrect :y]))
          mods   (ctm/resize-modifiers (gpt/point 1 -1) origin)
          result (gsh/transform-shape shape mods)]
      (t/is (not (true? (:flip-x result))))
      (t/is (true? (:flip-y result)))
      ;; -45 mod 360 = 315
      (t/is (mth/close? 315 (:rotation result))))))

(t/deftest flip-both-axes-toggles-both-flags-but-preserves-rotation
  (t/testing "Flipping both axes toggles flip-x and flip-y, but does NOT negate rotation"
    ;; Two simultaneous axis flips = 180° rotation, so stored rotation is unchanged.
    (let [shape  (create-test-shape :rect {:rotation 30})
          origin (gpt/point (get-in shape [:selrect :x]) (get-in shape [:selrect :y]))
          mods   (ctm/resize-modifiers (gpt/point -1 -1) origin)
          result (gsh/transform-shape shape mods)]
      (t/is (true? (:flip-x result)))
      (t/is (true? (:flip-y result)))
      ;; rotation must not be negated when both axes are flipped
      (t/is (mth/close? 30 (:rotation result))))))

(t/deftest squashed-shape-far-from-origin-keeps-a-valid-transform
  ;; Regression for https://github.com/penpot/penpot/issues/13324.
  ;; Squashing a path almost flat far from the origin lost precision in
  ;; the transform, its inverse went beyond the safe range, and the backend
  ;; rejected the shape.
  (let [x      -34647600
        y      -46672500
        shape  (create-test-shape :path {:content [{:command :move-to :params {:x x :y y}}
                                                   {:command :line-to :params {:x (+ x 10) :y (+ y 10)}}]})
        squash (gmt/scale-matrix (gpt/point 1 0.000001) (gpt/point x y))
        result (gsh/apply-transform shape squash)
        mtx    (gmt/multiply (:transform result) (:transform-inverse result))]
    (t/is (gmt/valid-matrix? (:transform result)))
    (t/is (gmt/valid-matrix? (:transform-inverse result)))
    (t/is (gmt/close? (gmt/matrix) mtx))

    (t/testing "the rest of the geometry still follows the squash"
      (t/is (close? 0.01 (get-in result [:selrect :height])))
      (t/is (every? true? (map gpt/close?
                               (gsh/transform-points (:points shape) squash)
                               (:points result)))))))


(defn- flat-board
  "A board whose points share the same y, the geometry a transform left
  when it collapsed a board before #13341. Its selrect keeps the minimum
  height of 0.01."
  []
  (let [board   (create-test-shape :frame {:x 0 :y 0 :width 200 :height 100})
        selrect (grc/make-rect 0 0 200 0.01)]
    (assoc board
           :height 0.01
           :selrect selrect
           :points [(gpt/point 0 0) (gpt/point 200 0) (gpt/point 200 0) (gpt/point 0 0)])))

(t/deftest collapsed-board-keeps-points-with-area
  ;; Regression for https://github.com/penpot/penpot/issues/13341.
  (let [board  (create-test-shape :frame {:x 0 :y 0 :width 200 :height 100})
        result (gsh/transform-shape board (ctm/resize-modifiers (gpt/point 1 0) (gpt/point 0 0)))
        [p0 _ _ p3] (:points result)]
    (t/is (close? 0.01 (get-in result [:selrect :height])))
    (t/is (close? (get-in result [:selrect :height]) (gpt/distance p0 p3)))))

(t/deftest rotated-collapsed-rect-keeps-points-with-area
  ;; Squashing a rotated shape along a global axis leaves its four points
  ;; on one line with no side of length 0. They are rebuilt from the
  ;; selrect and the transform, which are what the shape is drawn from.
  (let [rect    (create-test-shape :rect {:x 0 :y 0 :width 100 :height 100})
        rotated (gsh/transform-shape rect (ctm/rotation-modifiers rect (gpt/point 50 50) 45))
        result  (gsh/transform-shape rotated (ctm/resize-modifiers (gpt/point 1 0) (gpt/point 50 50)))
        drawn   (gsh/transform-points (grc/rect->points (:selrect result))
                                      (grc/rect->center (:selrect result))
                                      (:transform result))]
    (t/is (= 4 (count (:points result))))
    (doseq [[point expected] (map vector (:points result) drawn)]
      (t/is (close? (:x expected) (:x point)))
      (t/is (close? (:y expected) (:y point))))))

(t/deftest flat-board-flipped-vertically-gets-flip-y
  (let [result (gsh/transform-shape (flat-board)
                                    (ctm/resize-modifiers (gpt/point 1 -3000) (gpt/point 0 0)))]
    (t/is (close? 30 (get-in result [:selrect :height])))
    (t/is (true? (:flip-y result)))))

(t/deftest flat-text-resized-to-fill-gets-its-width
  ;; A text whose auto width was measured as 0 has points with no width.
  ;; A fill layout resizes it by target / 0.01; the result has to be the
  ;; target width, not a scaled zero.
  (let [text    (create-test-shape :text {:x 10 :y 0 :width 100 :height 20})
        selrect (grc/make-rect 10 0 0.01 20)
        text    (assoc text
                       :width 0.01
                       :selrect selrect
                       :points [(gpt/point 10 0) (gpt/point 10 0) (gpt/point 10 20) (gpt/point 10 20)])
        result  (gsh/transform-shape text (ctm/resize-modifiers (gpt/point 20000 1) (gpt/point 10 0)))]
    (t/is (close? 200 (get-in result [:selrect :width])))
    (t/is (close? 10 (get-in result [:selrect :x])))))

(t/deftest flat-path-keeps-flat-points
  ;; A straight line is a valid flat path: its points are not rebuilt.
  (let [line   (-> (create-test-shape :path {:content [{:command :move-to :params {:x 0 :y 10}}
                                                       {:command :line-to :params {:x 100 :y 10}}]})
                   (assoc :points [(gpt/point 0 10) (gpt/point 100 10) (gpt/point 100 10) (gpt/point 0 10)]))
        result (gsh/transform-shape line (ctm/resize-modifiers (gpt/point 1 2) (gpt/point 0 0)))
        [p0 _ _ p3] (:points result)]
    (t/is (close? 0 (gpt/distance p0 p3)))))

(t/deftest non-finite-transform-keeps-the-shape
  ;; A hug layout on a flat board divided by zero in the new renderer and
  ;; sent a NaN or infinite matrix; the shape lost its geometry and the
  ;; backend rejected the whole save (#13637).
  (doseq [type   [:rect :frame]
          matrix [(gmt/matrix ##NaN 0 0 1 0 0)
                  (gmt/matrix 1 0 0 ##Inf 0 0)
                  (gmt/matrix 1 0 0 1 ##NaN 0)]]
    (let [shape (create-test-shape type {:x 10 :y 10 :width 100 :height 50})]
      (t/is (= shape (gsh/apply-transform shape matrix))))))

(t/deftest plain-map-points-are-converted
  ;; Points that are plain maps instead of Point records transformed to
  ;; nil, which left the shape with no selrect (#13637). They are rebuilt
  ;; as Points, so the shape can still be moved and resized.
  (let [shape (create-test-shape :rect {:x 10 :y 10 :width 100 :height 50})
        shape (update shape :points #(mapv (fn [p] (into {} p)) %))]
    (t/testing "a move"
      (let [result (gsh/apply-transform shape (gmt/translate-matrix (gpt/point 5 5)))]
        (t/is (close? 15 (get-in result [:selrect :x])))
        (t/is (every? gpt/point? (:points result)))))
    (t/testing "a resize"
      (let [result (gsh/apply-transform shape (gmt/scale-matrix (gpt/point 2 2)))]
        (t/is (close? 200 (get-in result [:selrect :width])))
        (t/is (every? gpt/point? (:points result)))))))

(t/deftest unconvertible-points-keep-the-shape
  (let [shape (-> (create-test-shape :rect {:x 10 :y 10 :width 100 :height 50})
                  (assoc :points [nil nil nil nil]))]
    (t/is (= shape (gsh/apply-transform shape (gmt/translate-matrix (gpt/point 5 5)))))))

(t/deftest out-of-range-transform-keeps-the-shape
  ;; The backend rejects geometry outside the int32 range, so a finite
  ;; transform that pushes a shape there must not be applied either.
  (doseq [type   [:rect :frame]
          matrix [(gmt/scale-matrix (gpt/point 1e8 1))
                  (gmt/translate-matrix (gpt/point 0 3e9))]]
    (let [shape (create-test-shape type {:x 10 :y 10 :width 100 :height 50})]
      (t/is (= shape (gsh/apply-transform shape matrix))))))

(defn- rebuilt-points
  "The corners of the shape rebuilt from its selrect and its transform."
  [{:keys [selrect transform]}]
  (gsh/transform-points (grc/rect->points selrect) (grc/rect->center selrect) transform))

(defn- squash-far-from-origin
  "A rect millions of pixels from the origin, squashed vertically almost
  flat, then rotated by `rotation` degrees."
  [rotation]
  (let [shape  (create-test-shape :rect {:x -3460000 :y -2000000 :width 200 :height 100})
        center (gsh/shape->center shape)
        shape  (gsh/apply-transform shape (gmt/scale-matrix (gpt/point 1 0.0000001) center))]
    (gsh/apply-transform shape (gmt/rotate-matrix rotation center))))

(t/deftest squashed-rotated-shape-far-from-origin-transform-matches-its-points
  ;; https://github.com/penpot/penpot/issues/13326
  (let [shape (squash-far-from-origin 10)]
    (t/is (every? true? (map gpt/close?
                             (rebuilt-points shape)
                             (:points shape))))))

(t/deftest squashed-shape-far-from-origin-transform-is-a-scale
  ;; https://github.com/penpot/penpot/issues/13326
  ;; Only the height of the selrect is clamped, so the transform has no
  ;; horizontal translation
  (let [{:keys [transform] :as shape} (squash-far-from-origin 0)]
    (t/is (close? 0 (:b transform)))
    (t/is (close? 0 (:c transform)))
    (t/is (close? 0 (:e transform)))
    (t/is (every? true? (map gpt/close?
                             (rebuilt-points shape)
                             (:points shape))))))

(t/deftest a-right-angle-turn-does-not-invent-a-flip-from-roundoff
  (doseq [size [0.01 100 1000000]]
    (let [shape (create-test-shape :rect {:width size :height size :rotation 90})
          shape (assoc shape :points [(gpt/point size 0) (gpt/point size size)
                                      (gpt/point 0 size) (gpt/point 0 (* size 1e-14))])
          turn (gmt/transform-in (gpt/point (/ size 2) (/ size 2)) (gmt/rotate-matrix 90))
          after (gsh/apply-transform (assoc-in shape [:modifiers :rotation] 90) turn)]
      (t/is (not (:flip-x after)))
      (t/is (not (:flip-y after)))
      (t/is (mth/close? 180 (:rotation after))))))

(t/deftest a-reflection-keeps-flags-and-rotation-consistent-with-the-transform
  ;; At odd multiples of 45 degrees a reflection turns both edges by a
  ;; right angle, so neither edge reverses.
  (doseq [angle [30 45 135 225 315]
          axis [(gpt/point -1 1) (gpt/point 1 -1)]]
    (let [shape   (create-test-shape :rect {:width 120 :height 140})
          rotated (gsh/transform-shape shape (ctm/rotation-modifiers shape (gsh/shape->center shape) angle))
          after   (gsh/transform-shape rotated (ctm/resize-modifiers axis (gsh/shape->center rotated)))
          scale   (gpt/point (if (:flip-x after) -1 1) (if (:flip-y after) -1 1))
          implied (gmt/multiply (gmt/rotate-matrix (:rotation after)) (gmt/scale-matrix scale))]
      (t/is (not= (boolean (:flip-x after)) (boolean (:flip-y after))) (str angle " " axis))
      (t/is (every? #(mth/close? (get implied %) (get (:transform after) %) 1e-9) [:a :b :c :d])
            (str angle " " axis)))))

(t/deftest a-rotation-turns-a-shape-without-flipping-it
  (let [shape    (create-test-shape :rect {:width 120 :height 60})
        rotate   (fn [shape angle]
                   (gsh/transform-shape shape (ctm/rotation-modifiers shape (gsh/shape->center shape) angle)))
        mirror   (fn [shape axis]
                   (gsh/transform-shape shape (ctm/resize-modifiers axis (gsh/shape->center shape))))
        composes? (fn [shape]
                    (let [scale   (gpt/point (if (:flip-x shape) -1 1) (if (:flip-y shape) -1 1))
                          implied (gmt/multiply (gmt/rotate-matrix (:rotation shape)) (gmt/scale-matrix scale))]
                      (every? #(mth/close? (get implied %) (get (:transform shape) %) 1e-9) [:a :b :c :d])))]
    (doseq [angle [135 180 270]]
      (let [after (rotate shape angle)]
        (t/is (not (:flip-x after)) (str angle))
        (t/is (not (:flip-y after)) (str angle))
        (t/is (mth/close? angle (:rotation after)) (str angle))
        (t/is (composes? after) (str angle))))
    (let [turned (-> shape (mirror (gpt/point 1 -1)) (rotate 180))
          back   (mirror turned (gpt/point -1 1))]
      (t/is (composes? turned))
      (t/is (composes? back)))
    (let [halved (mirror (rotate shape 30) (gpt/point -1 -1))]
      (t/is (and (:flip-x halved) (:flip-y halved)))
      (t/is (composes? halved)))))

(t/deftest a-rotation-turns-a-mirror-that-stores-the-turn-after-its-flip
  ;; a mirrored shape may store the turn it takes after its flip, the
  ;; opposite of the one before it; a turn keeps its rotation and flips
  ;; composing its transform, before the flips
  (doseq [angle [30 45 90]]
    (let [base     (create-test-shape :rect {:width 120 :height 60})
          ;; turned 45 degrees after a horizontal flip, storing 45
          mirrored (gmt/multiply (gmt/scale-matrix (gpt/point -1 1)) (gmt/rotate-matrix 45))
          center   (gsh/shape->center base)
          shape    (-> base
                       (assoc :flip-x true :rotation 45
                              :transform mirrored :transform-inverse (gmt/inverse mirrored))
                       (assoc :points (mapv #(gpt/transform % (gmt/transform-in center mirrored))
                                            (grc/rect->points (:selrect base)))))
          after    (gsh/transform-shape shape (ctm/rotation-modifiers shape (gsh/shape->center shape) angle))
          scale    (gpt/point (if (:flip-x after) -1 1) (if (:flip-y after) -1 1))
          implied  (gmt/multiply (gmt/rotate-matrix (:rotation after)) (gmt/scale-matrix scale))]
      (t/is (every? #(mth/close? (get implied %) (get (:transform after) %) 1e-9) [:a :b :c :d])
            (pr-str angle (:rotation after) (:transform after))))))
