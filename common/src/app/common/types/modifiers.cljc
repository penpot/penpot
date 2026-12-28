;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) UXBOX Labs SL

(ns app.common.types.modifiers
  (:refer-clojure :exclude [empty empty?])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes.common :as gco]
   [app.common.geom.shapes.corners :as gsc]
   [app.common.geom.shapes.effects :as gse]
   [app.common.geom.shapes.strokes :as gss]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.text :as txt]
   [clojure.core :as c]))

;; --- Modifiers

;; Moodifiers types
;;  - geometry-parent: Geometry non-recursive
;;     * move
;;     * resize
;;     * rotation
;;  - geometry-child: Geometry recursive
;;     * move
;;     * resize
;;     * rotation
;;  - structure-parent: Structure non recursive
;;     * add-children
;;     * remove-children
;;     * reflow
;;  - structure-child: Structure recursive
;;     * scale-content
;;     * rotation
;;     * change-properties

(defrecord Modifiers
           [last-order ;; Last `order` attribute in the geometry list
            geometry-parent
            geometry-child
            structure-parent
            structure-child])

(defrecord GeometricOperation
           [order ;; Need the order to keep consistent between geometry-parent and geometry-child
            type
            vector
            origin
            transform
            transform-inverse
            rotation
            center])

(defrecord StructureOperation
           [type
            property
            value
            index])

;; Record constructors

(defn- move-op
  [order vector]
  (GeometricOperation. order :move vector nil nil nil nil nil))

(defn- resize-op
  ([order vector origin]
   (GeometricOperation. order :resize vector origin nil nil nil nil))

  ([order vector origin transform transform-inverse]
   (GeometricOperation. order :resize vector origin transform transform-inverse nil nil)))

(defn- rotation-geom-op
  [order center angle]
  (GeometricOperation. order :rotation nil nil nil nil angle center))

(defn- rotation-struct-op
  [angle]
  (StructureOperation. :rotation nil angle nil))

(defn- remove-children-op
  [shapes]
  (StructureOperation. :remove-children nil shapes nil))

(defn- add-children-op
  [shapes index]
  (StructureOperation. :add-children nil shapes index))

(defn- reflow-op
  []
  (StructureOperation. :reflow nil nil nil))

(defn- scale-content-op
  [value]
  (StructureOperation. :scale-content nil value nil))

(defn- change-property-op
  [property value]
  (StructureOperation. :change-property property value nil))

;; Private aux functions

(defn- move-vec?
  [vector]
  (or (not ^boolean (mth/almost-zero? (dm/get-prop vector :x)))
      (not ^boolean (mth/almost-zero? (dm/get-prop vector :y)))))

(defn- resize-vec?
  [vector]
  (or (not ^boolean (mth/almost-zero? (- (dm/get-prop vector :x) 1)))
      (not ^boolean (mth/almost-zero? (- (dm/get-prop vector :y) 1)))))

(defn- safe-size-rect?
  "Returns true when `rect` has finite, in-range, positive width and height."
  [rect]
  (and ^boolean (some? rect)
       (let [w (dm/get-prop rect :width)
             h (dm/get-prop rect :height)]
         (and ^boolean (d/num? w h)
              ^boolean (pos? w)
              ^boolean (pos? h)
              ^boolean (<= w sm/max-safe-int)
              ^boolean (<= h sm/max-safe-int)))))

(defn safe-size-rect
  "Returns the best available size rect for a shape, trying several
   fallbacks in order:
   1. `:selrect`  — if it has valid, in-range, positive dimensions.
   2. `points->rect` — computed from the shape's corner points.
   3. Top-level `:x :y :width :height` shape fields.
   4. `grc/empty-rect` — a unit rect (0,0,0.01,0.01) of last resort."
  [{:keys [selrect points x y width height]}]
  (or (and ^boolean (safe-size-rect? selrect) selrect)
      (let [from-points (grc/points->rect points)]
        (and ^boolean (safe-size-rect? from-points) from-points))
      (let [from-shape (grc/make-rect x y width height)]
        (and ^boolean (safe-size-rect? from-shape) from-shape))
      grc/empty-rect))

(defn- mergeable-move?
  [op1 op2]
  (let [type-op1 (dm/get-prop op1 :type)
        type-op2 (dm/get-prop op2 :type)]
    (and (= :move type-op1) (= :move type-op2))))

(defn- mergeable-resize?
  [op1 op2]
  (let [type-op1          (dm/get-prop op1 :type)
        transform-op1     (d/nilv (dm/get-prop op1 :transform) gmt/base)
        transform-inv-op1 (d/nilv (dm/get-prop op1 :transform-inverse) gmt/base)
        origin-op1        (dm/get-prop op1 :origin)

        type-op2          (dm/get-prop op2 :type)
        transform-op2     (d/nilv (dm/get-prop op2 :transform) gmt/base)
        transform-inv-op2 (d/nilv (dm/get-prop op2 :transform-inverse) gmt/base)
        origin-op2        (dm/get-prop op2 :origin)]

    (and (= :resize type-op1)
         (= :resize type-op2)

         ;; Same origin
         ^boolean (gpt/close? origin-op1 origin-op2)

         ;; Same transforms
         ^boolean (gmt/close? transform-op1 transform-op2)
         ^boolean (gmt/close? transform-inv-op1 transform-inv-op2))))

(defn- merge-move
  [op1 op2]
  (let [vector-op1 (dm/get-prop op1 :vector)
        vector-op2 (dm/get-prop op2 :vector)
        vector     (gpt/add vector-op1 vector-op2)]
    (assoc op1 :vector vector)))

(defn- merge-resize
  [op1 op2]
  (let [op1-vector (dm/get-prop op1 :vector)
        op1-x      (dm/get-prop op1-vector :x)
        op1-y      (dm/get-prop op1-vector :y)

        op2-vector (dm/get-prop op2 :vector)
        op2-x      (dm/get-prop op2-vector :x)
        op2-y      (dm/get-prop op2-vector :y)

        vector     (gpt/point (* op1-x op2-x)
                              (* op1-y op2-y))]
    (assoc op1 :vector vector)))

(defn- maybe-add-move
  "Check the last operation to check if we can stack it over the last one"
  [operations op]
  (if (c/empty? operations)
    [op]
    (let [head (peek operations)]
      (if (mergeable-move? head op)
        (let [item (merge-move head op)]
          (cond-> (pop operations)
            (move-vec? (dm/get-prop item :vector))
            (conj item)))
        (conj operations op)))))

(defn- maybe-add-resize
  "Check the last operation to check if we can stack it over the last one"
  ([operations op]
   (maybe-add-resize operations op nil))

  ([operations op {:keys [precise?]}]
   (if (c/empty? operations)
     [op]
     (let [head (peek operations)]
       (if (mergeable-resize? head op)
         (let [item (merge-resize head op)]
           (cond-> (pop operations)
             (or precise? (resize-vec? (dm/get-prop item :vector)))
             (conj item)))
         (conj operations op))))))

(defn- valid-vector?
  [vector]
  (let [x (dm/get-prop vector :x)
        y (dm/get-prop vector :y)]
    (d/num? x y)))

;; Public builder API

(defn empty []
  (Modifiers. 0 [] [] [] []))

(defn move-parent
  ([modifiers x y]
   (move-parent modifiers (gpt/point x y)))

  ([modifiers vector]
   (assert (valid-vector? vector) (dm/str "Invalid move vector: " (:x vector) "," (:y vector)))
   (let [modifiers (or modifiers (empty))
         order     (inc (dm/get-prop modifiers :last-order))
         modifiers (assoc modifiers :last-order order)]
     (cond-> modifiers
       (move-vec? vector)
       (update :geometry-parent maybe-add-move (move-op order vector))))))

(defn resize-parent
  ([modifiers vector origin]
   (assert (valid-vector? vector) (dm/str "Invalid move vector: " (:x vector) "," (:y vector)))
   (let [modifiers (or modifiers (empty))
         order     (inc (dm/get-prop modifiers :last-order))
         modifiers (assoc modifiers :last-order order)]
     (cond-> modifiers
       (resize-vec? vector)
       (update :geometry-parent maybe-add-resize (resize-op order vector origin)))))

  ([modifiers vector origin transform transform-inverse]
   (assert (valid-vector? vector) (dm/str "Invalid move vector: " (:x vector) "," (:y vector)))
   (let [modifiers (or modifiers (empty))
         order     (inc (dm/get-prop modifiers :last-order))
         modifiers (assoc modifiers :last-order order)]
     (cond-> modifiers
       (resize-vec? vector)
       (update :geometry-parent maybe-add-resize (resize-op order vector origin transform transform-inverse))))))

(defn move
  ([modifiers x y]
   (move modifiers (gpt/point x y)))

  ([modifiers vector]
   (dm/assert!
    ["Invalid move vector: %1,%2" (:x vector) (:y vector)]
    (valid-vector? vector))

   (let [modifiers (or ^boolean modifiers (empty))
         order     (inc (dm/get-prop modifiers :last-order))
         modifiers (assoc modifiers :last-order order)]
     (cond-> modifiers
       (move-vec? vector)
       (update :geometry-child maybe-add-move (move-op order vector))))))

(defn resize
  ([modifiers vector origin]
   (assert (valid-vector? vector) (dm/str "Invalid resize vector: " (:x vector) "," (:y vector)))
   (let [modifiers (or ^boolean modifiers (empty))
         order     (inc (dm/get-prop modifiers :last-order))
         modifiers (assoc modifiers :last-order order)]
     (cond-> modifiers
       (resize-vec? vector)
       (update :geometry-child maybe-add-resize (resize-op order vector origin)))))

  ([modifiers vector origin transform transform-inverse]
   (resize modifiers vector origin transform transform-inverse nil))

  ;; `precise?` works so we don't remove almost empty resizes. This will be used in the pixel-precision
  ([modifiers vector origin transform transform-inverse {:keys [precise?]}]
   (assert (valid-vector? vector) (dm/str "Invalid resize vector: " (:x vector) "," (:y vector)))
   (let [modifiers (or modifiers (empty))
         order     (inc (dm/get-prop modifiers :last-order))
         modifiers (assoc modifiers :last-order order)]
     (cond-> modifiers
       (or precise? (resize-vec? vector))
       (update :geometry-child maybe-add-resize (resize-op order vector origin transform transform-inverse))))))

(defn rotation
  [modifiers center angle]
  (let [modifiers (or modifiers (empty))
        order     (inc (dm/get-prop modifiers :last-order))
        modifiers (assoc modifiers :last-order order)]
    (cond-> modifiers
      (not (mth/close? angle 0))
      (-> (update :structure-child conj (rotation-struct-op angle))
          (update :geometry-child conj (rotation-geom-op order center angle))))))

(defn remove-children
  [modifiers shapes]
  (cond-> (or modifiers (empty))
    (d/not-empty? shapes)
    (update :structure-parent conj (remove-children-op shapes))))

(defn add-children
  [modifiers shapes index]
  (cond-> (or modifiers (empty))
    (d/not-empty? shapes)
    (update :structure-parent conj (add-children-op shapes index))))

(defn reflow
  [modifiers]
  (-> (or modifiers (empty))
      (update :structure-parent conj (reflow-op))))

(defn scale-content
  [modifiers value]
  (-> (or modifiers (empty))
      (update :structure-child conj (scale-content-op value))))

(defn change-property
  [modifiers property value]
  (-> (or modifiers (empty))
      (update :structure-parent conj (change-property-op property value))))

(defn- concat-geometry
  [operations other merge?]

  (cond
    (c/empty? operations)
    other

    (c/empty? other)
    operations

    :else
    (loop [result operations
           operations (seq other)]
      (if (c/empty? operations)
        result
        (let [current (first operations)
              result
              (cond
                (and merge? (= :move (dm/get-prop current :type)))
                (maybe-add-move result current)

                (and merge? (= :resize (dm/get-prop current :type)))
                (maybe-add-resize result current)

                :else
                (conj result current))]

          (recur result (rest operations)))))))

(defn- increase-order
  [operations last-order]
  (if (or (zero? last-order) (c/empty? operations))
    operations
    (reduce (fn [result op] (conj result (update op :order + last-order)))
            []
            operations)))

(defn- concat-structure
  "`operations` followed by `other`, as a vector. Built with `conj`, which
  is cheaper than a transient for the few operations a shape holds."
  [operations other]
  (cond
    (c/empty? other)      (if (vector? operations) operations (vec operations))
    (c/empty? operations) (if (vector? other) other (vec other))
    :else                 (reduce conj (vec operations) other)))

(defn add-modifiers
  [modifiers new-modifiers]

  (let [modifiers (or modifiers (empty))
        new-modifiers (or new-modifiers (empty))
        last-order (dm/get-prop modifiers :last-order)
        new-last-order (dm/get-prop new-modifiers :last-order)


        old-geom-child (dm/get-prop modifiers :geometry-child)
        new-geom-child (-> (dm/get-prop new-modifiers :geometry-child)
                           (increase-order last-order))

        old-geom-parent (dm/get-prop modifiers :geometry-parent)
        new-geom-parent (-> (dm/get-prop new-modifiers :geometry-parent)
                            (increase-order last-order))

        ;; We can only merge if the result will respect the global order in modifiers
        merge-child? (and (c/empty? new-geom-parent) (c/empty? old-geom-parent))
        merge-parent? (and (c/empty? new-geom-child) (c/empty? old-geom-child))]
    (-> modifiers
        (assoc  :last-order       (+ last-order new-last-order))
        (update :geometry-child   #(concat-geometry % new-geom-child merge-child?))
        (update :geometry-parent  #(concat-geometry % new-geom-parent merge-parent?))
        (update :structure-parent concat-structure (dm/get-prop new-modifiers :structure-parent))
        (update :structure-child  concat-structure (dm/get-prop new-modifiers :structure-child)))))


;; These are convenience methods to create single operation modifiers without the builder

(defn move-modifiers
  ([x y]
   (move (empty) (gpt/point x y)))

  ([vector]
   (move (empty) vector)))

(defn resize-modifiers
  ([vector origin]
   (resize (empty) vector origin))

  ([vector origin transform transform-inverse]
   (resize (empty) vector origin transform transform-inverse)))

(defn rotation-modifiers
  [shape center angle]
  (let [shape-center (gco/shape->center shape)
        ;; Translation caused by the rotation
        move-vec
        (gpt/transform
         (gpt/point 0 0)
         (-> (gmt/matrix)
             (gmt/rotate angle center)
             (gmt/rotate (- angle) shape-center)))]

    (-> (empty)
        (rotation shape-center angle)
        (move move-vec))))

(defn reflow-modifiers
  []
  (-> (empty)
      (reflow)))

(defn change-size
  [{:keys [points transform transform-inverse] :as shape} width height]
  (let [{sr-width :width sr-height :height} (safe-size-rect shape)
        width   (or width sr-width)
        height  (or height sr-height)
        origin  (first points)
        scalex  (/ width sr-width)
        scaley  (/ height sr-height)]
    (resize-modifiers (gpt/point scalex scaley) origin transform transform-inverse)))

(defn change-dimensions-modifiers
  ([shape attr value]
   (change-dimensions-modifiers shape attr value nil))

  ([shape attr value {:keys [ignore-lock?] :or {ignore-lock? false}}]
   (dm/assert! (map? shape))
   (dm/assert! (#{:width :height} attr))
   (dm/assert! (number? value))

   (let [;; Avoid having shapes with zero size
         value (if (< (mth/abs value) 0.01) 0.01 value)

         {:keys [proportion proportion-lock]} shape
         {sr-width :width sr-height :height} (safe-size-rect shape)
         locked? (and (not ignore-lock?) proportion-lock)

         width  (if (= attr :width)
                  value
                  (if locked? (* value proportion) sr-width))

         height (if (= attr :height)
                  value
                  (if locked? (/ value proportion) sr-height))

         origin (-> shape :points first)
         scalex (/ width sr-width)
         scaley (/ height sr-height)]

     (resize-modifiers
      (gpt/point scalex scaley)
      origin
      (:transform shape)
      (:transform-inverse shape)))))

(defn change-orientation-modifiers
  [shape orientation]
  (dm/assert! (map? shape))
  (dm/assert!
   "expected a valid orientation"
   (#{:horiz :vert} orientation))

  (let [width (:width shape)
        height (:height shape)
        new-width (if (= orientation :horiz) (max width height) (min width height))
        new-height (if (= orientation :horiz) (min width height) (max width height))

        shape-transform (:transform shape)
        shape-transform-inv (:transform-inverse shape)
        shape-center (gco/shape->center shape)
        {sr-width :width sr-height :height} (safe-size-rect shape)

        origin (cond-> (gpt/point (safe-size-rect shape))
                 (some? shape-transform)
                 (gmt/transform-point-center shape-center shape-transform))

        scalev (gpt/divide (gpt/point new-width new-height)
                           (gpt/point sr-width sr-height))]

    (resize-modifiers scalev origin shape-transform shape-transform-inv)))

;; Predicates

(defn empty?
  [modifiers]
  (and (c/empty? (dm/get-prop modifiers :geometry-child))
       (c/empty? (dm/get-prop modifiers :geometry-parent))
       (c/empty? (dm/get-prop modifiers :structure-parent))
       (c/empty? (dm/get-prop modifiers :structure-child))))

(defn child-modifiers?
  [modifiers]
  (or (d/not-empty? (dm/get-prop modifiers :geometry-child))
      (d/not-empty? (dm/get-prop modifiers :structure-child))))

(defn has-geometry?
  [modifiers]
  (or (d/not-empty? (dm/get-prop modifiers :geometry-parent))
      (d/not-empty? (dm/get-prop modifiers :geometry-child))))

(defn structure-rotation
  "The degrees the structure operations of `modifiers` add to a shape's
   rotation."
  [modifiers]
  (transduce (comp (filter #(= :rotation (dm/get-prop % :type)))
                   (map #(dm/get-prop % :value)))
             + 0
             (concat (dm/get-prop modifiers :structure-parent)
                     (dm/get-prop modifiers :structure-child))))

(defn has-structure?
  [{:keys [structure-parent structure-child]}]
  (or (d/not-empty? structure-parent)
      (d/not-empty? structure-child)))

(defn has-structure-child?
  [modifiers]
  (d/not-empty? (dm/get-prop modifiers :structure-child)))

(defn only-move?
  "Returns true if there are only move operations"
  [modifiers]
  (let [move-op? #(= :move (dm/get-prop % :type))]
    (and (not (has-structure? modifiers))
         (every? move-op? (dm/get-prop modifiers :geometry-child))
         (every? move-op? (dm/get-prop modifiers :geometry-parent)))))

;; Extract subsets of modifiers

(defn select-child
  [modifiers]
  (assoc (or modifiers (empty)) :geometry-parent [] :structure-parent []))

(defn select-parent
  [modifiers]
  (assoc (or modifiers (empty)) :geometry-child [] :structure-child []))

(defn- select-structure
  [modifiers]
  (assoc (or modifiers (empty)) :geometry-child [] :geometry-parent []))

(defn select-geometry
  [modifiers]
  (assoc (or modifiers (empty)) :structure-child [] :structure-parent []))

(defn select-child-structre-modifiers
  [modifiers]
  (-> modifiers select-child select-structure))

(defn added-children-frames
  "Returns the frames that have an 'add-children' operation"
  [modif-tree]
  (let [structure-changes
        (into {}
              (comp (filter (fn [[_ val]] (-> val :modifiers :structure-parent some?)))
                    (map (fn [[key val]]
                           [key (-> val :modifiers :structure-parent)])))
              modif-tree)]
    (into []
          (mapcat (fn [[frame-id changes]]
                    (->> changes
                         (filter (fn [{:keys [type]}] (= type :add-children)))
                         (mapcat (fn [{:keys [value]}]
                                   (->> value (map (fn [id] {:frame frame-id :shape id}))))))))
          structure-changes)))

;; Main transformation functions

(defn- transform-move!
  "Transforms a matrix by the translation modifier"
  [matrix modifier]
  (-> (dm/get-prop modifier :vector)
      (gmt/translate-matrix)
      (gmt/multiply! matrix)))


(defn- transform-resize!
  "Transforms a matrix by the resize modifier"
  [matrix modifier]
  (let [tf     (dm/get-prop modifier :transform)
        tfi    (dm/get-prop modifier :transform-inverse)
        vector (dm/get-prop modifier :vector)
        origin (dm/get-prop modifier :origin)
        origin (if ^boolean (some? tfi)
                 (gpt/transform origin tfi)
                 origin)]

    (gmt/multiply!
     (-> (gmt/matrix)
         (cond-> ^boolean (some? tf)
           (gmt/multiply! tf))
         (gmt/translate! origin)
         (gmt/scale! vector)
         (gmt/translate! (gpt/negate origin))
         (cond-> ^boolean (some? tfi)
           (gmt/multiply! tfi)))
     matrix)))

(defn- transform-rotate!
  "Transforms a matrix by the rotation modifier"
  [matrix modifier]
  (let [center   (dm/get-prop modifier :center)
        rotation (dm/get-prop modifier :rotation)]
    (gmt/multiply!
     (-> (gmt/matrix)
         (gmt/translate! center)
         (gmt/multiply! (gmt/rotate-matrix rotation))
         (gmt/translate! (gpt/negate center)))
     matrix)))

(defn- transform!
  "Returns a matrix transformed by the modifier"
  [matrix modifier]
  (let [type (dm/get-prop modifier :type)]
    (case type
      :move (transform-move! matrix modifier)
      :resize (transform-resize! matrix modifier)
      :rotation (transform-rotate! matrix modifier))))

(defn- modifiers->transform1
  [modifiers]
  (reduce transform! (gmt/matrix) modifiers))

(defn modifiers->transform
  "Given a set of modifiers returns its transformation matrix"
  [modifiers]
  (let [modifiers (concat (dm/get-prop modifiers :geometry-parent)
                          (dm/get-prop modifiers :geometry-child))
        modifiers (sort-by #(dm/get-prop % :order) modifiers)]
    (modifiers->transform1 modifiers)))

(defn- transform-text-node [value attrs]
  (let [font-size   (-> (get attrs :font-size 14) d/parse-double (* value) str)
        letter-spacing (-> (get attrs :letter-spacing 0) d/parse-double (* value) str)]
    (d/txt-merge attrs {:font-size font-size
                        :letter-spacing letter-spacing})))

(defn- transform-paragraph-node [value attrs]
  (let [font-size   (-> (get attrs :font-size 14) d/parse-double (* value) str)]
    (d/txt-merge attrs {:font-size font-size})))


(defn- update-text-content
  [shape scale-text-content value]
  (update shape :content scale-text-content value))

(defn- scale-text-content
  [content value]
  (->> content
       (txt/transform-nodes txt/is-text-node? (partial transform-text-node value))
       (txt/transform-nodes txt/is-paragraph-node? (partial transform-paragraph-node value))))

(defn- apply-scale-content
  [shape value]
  ;; Scale can only be positive
  (let [value (mth/abs value)
        scale (* (:content-scale shape 1) value)]
    (cond-> shape
      (mth/close? scale 1)
      (dissoc :content-scale)

      (not (mth/close? scale 1))
      (assoc :content-scale scale)

      (cfh/text-shape? shape)
      (update-text-content scale-text-content value)

      :always
      (gsc/update-corners-scale value)

      (d/not-empty? (:strokes shape))
      (gss/update-strokes-width value)

      (d/not-empty? (:shadow shape))
      (gse/update-shadows-scale value)

      (some? (:blur shape))
      (gse/update-blur-scale value)

      (some? (:background-blur shape))
      (gse/update-background-blur-scale value)

      (ctl/flex-layout? shape)
      (ctl/update-flex-scale value)

      (ctl/grid-layout? shape)
      (ctl/update-grid-scale value)

      :always
      (ctl/update-flex-child value))))

(defn- remove-children-set
  [shapes children-to-remove]
  (let [remove? (set children-to-remove)]
    (d/removev remove? shapes)))

(defn apply-modifier
  [shape operation]
  (let [type (dm/get-prop operation :type)]
    (case type
      :rotation
      (let [rotation (dm/get-prop operation :value)]
        (update shape :rotation #(mod (+ (or % 0) rotation) 360)))

      :add-children
      (let [value (dm/get-prop operation :value)
            index (dm/get-prop operation :index)

            shape
            (if (some? index)
              (update shape :shapes
                      (fn [shapes]
                        (if (vector? shapes)
                          (d/insert-at-index shapes index value)
                          (d/concat-vec shapes value))))
              (update shape :shapes d/concat-vec value))]

        ;; Remove duplication
        (update shape :shapes #(into [] (apply d/ordered-set %))))

      :remove-children
      (let [value (dm/get-prop operation :value)]
        (update shape :shapes remove-children-set value))

      :scale-content
      (let [value (dm/get-prop operation :value)]
        (apply-scale-content shape value))

      :change-property
      (let [property (dm/get-prop operation :property)
            value (dm/get-prop operation :value)]
        (assoc shape property value))

      ;; :default => no change to shape
      shape)))

(defn apply-structure-modifiers
  "Apply structure changes to a shape"
  [shape modifiers]
  (as-> shape $
    (reduce apply-modifier $ (dm/get-prop modifiers :structure-parent))
    (reduce apply-modifier $ (dm/get-prop modifiers :structure-child))))

;; --- Applying modifiers to shapes

(def transform-attrs
  "Shape attributes that applying modifiers can change."
  #{:selrect
    :content-scale
    :points
    :x
    :y
    :r1
    :r2
    :r3
    :r4
    :shadow
    :blur
    :background-blur
    :strokes
    :width
    :height
    :content
    :text-path
    :transform
    :transform-inverse
    :rotation
    :flip-x
    :flip-y
    :grow-type
    :position-data
    :layout-gap
    :layout-padding
    :layout-item-h-sizing
    :layout-item-max-h
    :layout-item-max-w
    :layout-item-min-h
    :layout-item-min-w
    :layout-item-v-sizing
    :layout-padding-type
    :layout-item-margin
    :layout-item-margin-type
    :layout-grid-cells
    :layout-grid-columns
    :layout-grid-rows
    :fills
    :fill-image
    ;; a flip moves the radius tokens with their corners
    :applied-tokens})

(defn- move-vector
  "Vector that `modifiers` move a shape by, or nil when they do more than
  move it."
  [modifiers]
  (when (and (some? modifiers) (only-move? modifiers))
    (reduce (fn [vector op] (gpt/add vector (:vector op)))
            (gpt/point 0 0)
            (concat (:geometry-parent modifiers) (:geometry-child modifiers)))))

(defn rigid-bool?
  "True when `id` is a boolean of `objects` that moves as all its
  descendants: `motion-of` gives the motion of a shape, nil when it has
  none, and `same?` compares two motions. Its content is then its old
  content moved, with no new calculation."
  [objects id motion-of same?]
  (boolean
   (when (cfh/bool-shape? (get objects id))
     (when-let [motion (motion-of id)]
       (every? #(some-> (motion-of %) (same? motion))
               (cfh/get-children-ids objects id))))))

(defn moved-bool-ids
  "Ids of the booleans in `object-modifiers` that only move, by the same
  vector as all their descendants (`rigid-bool?`)."
  [objects object-modifiers]
  (let [vector-of #(move-vector (dm/get-in object-modifiers [% :modifiers]))]
    (into #{}
          (filter #(rigid-bool? objects % vector-of gpt/close?))
          (keys object-modifiers))))

(defn next-grow-type
  "Grow type of a text with `current-grow-type` after scaling it by
  `scalev`."
  [current-grow-type scalev]
  (cond
    (= current-grow-type :fixed)
    :fixed

    (and (not (mth/close? (:y scalev) 1.0))
         (or (= current-grow-type :auto-width)
             (= current-grow-type :auto-height)))
    :fixed

    (and (not (mth/close? (:x scalev) 1.0))
         (= current-grow-type :auto-width))
    :auto-height

    :else
    current-grow-type))

(defn- with-grow-type
  "Add to `modifiers` of a text `shape` the grow type that follows its
  resize to `width` and `height`."
  [modifiers shape width height]
  (if (cfh/text-shape? shape)
    (let [{sr-width :width sr-height :height} (:selrect shape)
          scalev (gpt/point (/ width sr-width) (/ height sr-height))
          current-grow-type (dm/get-prop shape :grow-type)
          new-grow-type (next-grow-type current-grow-type scalev)]
      (cond-> modifiers
        (not= new-grow-type current-grow-type)
        (change-property :grow-type new-grow-type)))
    modifiers))

(defn size-modifiers
  "Modifiers that resize `shape` to `size`, a map with its new `:width`,
  its new `:height` or both. With both and the proportion locked the
  height wins, as when changing the width and then the height."
  [{:keys [proportion proportion-lock selrect] :as shape} {:keys [width height]}]
  (let [{sr-width :width sr-height :height} selrect]
    (cond
      (and (some? width) (some? height))
      (let [;; Avoid having shapes with zero size
            height (if (< (mth/abs height) 0.01) 0.01 height)
            width  (cond
                     proportion-lock          (* height proportion)
                     (< (mth/abs width) 0.01) 0.01
                     :else                    width)]
        (-> (change-size shape width height)
            (with-grow-type shape width height)))

      (some? width)
      (-> (change-dimensions-modifiers shape :width width)
          (with-grow-type shape width sr-height))

      :else
      (-> (change-dimensions-modifiers shape :height height)
          (with-grow-type shape sr-width height)))))
