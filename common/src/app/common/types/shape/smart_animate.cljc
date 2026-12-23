;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.shape.smart-animate
  "Match the layers of two boards and calculate how each one moves from its
  place in the origin board to its place in the destination board.

  All the functions are pure: the viewer turns the result into animations."
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.math :as mth]
   [app.common.types.text :as txt]))

(def ^:private appearance-attrs
  [:fills :strokes :shadow :blur :background-blur :blend-mode
   :r1 :r2 :r3 :r4 :content :metadata :svg-attrs :masked-group :show-content])

;; --- MATCHING

(defn container?
  "True when the children of the shape can match by themselves. Only boards and groups render each child as its own layer. Booleans and raw
  svg render as a single one."
  [shape]
  (or (cfh/frame-shape? shape)
      (cfh/group-shape? shape)))

(defn- get-visible-children
  [objects shape]
  (->> (:shapes shape)
       (keep #(get objects %))
       (remove :hidden)))

(defn- index-children
  "Index the children by name, type and position among the siblings that share
  both, so repeated names match in order."
  [children]
  (loop [children (seq children)
         counts   {}
         result   []]
    (if-let [child (first children)]
      (let [base [(:name child) (:type child)]
            nth  (get counts base 0)]
        (recur (next children)
               (assoc counts base (inc nth))
               (conj result [(conj base nth) child])))
      result)))

(defn- empty-side?
  [value]
  (mth/almost-zero? (or value 0)))

(defn- compatible?
  "A layer without width or height cannot grow from a matrix, so it only
  matches a layer that lacks the same side."
  [orig dest]
  (let [orig-rect (:selrect orig)
        dest-rect (:selrect dest)]
    (and (= (empty-side? (:width orig-rect))
            (empty-side? (:width dest-rect)))
         (= (empty-side? (:height orig-rect))
            (empty-side? (:height dest-rect))))))

(defn match-shapes
  "Match the layers of the board `orig-id` with those of the board `dest-id`.
  The boards match each other; the children match by name and type, and only
  when their parents match.

  Returns the `:pairs`, parents first, as maps with `:orig`, `:dest` and the
  `:parent` index in the same vector. The topmost layers that exist only in one
  of the boards are in `:leaving` and `:entering`, as maps with `:id` and the
  index of the pair that contains them, `:parent`."
  [objects orig-id dest-id]
  (loop [queue    [{:orig orig-id :dest dest-id :parent nil}]
         pairs    []
         leaving  []
         entering []]
    (if-let [{:keys [orig dest] :as pair} (first queue)]
      (let [orig-shape (get objects orig)
            dest-shape (get objects dest)
            index      (count pairs)
            pairs      (conj pairs pair)]
        (if (container? orig-shape)
          (let [orig-children (index-children (get-visible-children objects orig-shape))
                dest-children (index-children (get-visible-children objects dest-shape))
                dest-index    (into {} dest-children)

                matched
                (into {}
                      (keep (fn [[key child]]
                              (when-let [other (get dest-index key)]
                                (when (compatible? child other)
                                  [key {:orig (:id child)
                                        :dest (:id other)
                                        :parent index}]))))
                      orig-children)

                unmatched
                (keep (fn [[key child]]
                        (when-not (contains? matched key)
                          {:id (:id child) :parent index})))]
            (recur (into (subvec queue 1) (keep #(get matched (first %))) orig-children)
                   pairs
                   (into leaving unmatched orig-children)
                   (into entering unmatched dest-children)))
          (recur (subvec queue 1) pairs leaving entering)))

      {:pairs pairs
       :leaving leaving
       :entering entering})))

(defn- resized?
  [orig dest]
  (let [orig-rect (:selrect orig)
        dest-rect (:selrect dest)]
    (not (and (mth/close? (:width orig-rect) (:width dest-rect))
              (mth/close? (:height orig-rect) (:height dest-rect))))))

(defn- deformed-by-resize?
  "Corners, borders and effects keep their size when a layer grows, so a matrix
  deforms them."
  [shape]
  (or (seq (:strokes shape))
      (seq (:shadow shape))
      (some? (:blur shape))
      (some #(pos? (get shape % 0)) [:r1 :r2 :r3 :r4])))

(defn- get-font-size
  "The font size of a text that uses only one, or nil."
  [shape]
  (when (cfh/text-shape? shape)
    (let [sizes (into #{}
                      (comp (filter txt/is-text-node?)
                            (map :font-size))
                      (txt/node-seq (:content shape)))
          size  (first sizes)]
      (when (= 1 (count sizes))
        (if (string? size)
          (parse-double size)
          size)))))

(defn- count-lines
  [shape]
  (count (into #{} (map #(mth/round (:y %))) (:position-data shape))))

(defn- only-changes-font-size?
  "True when the text is the same with bigger or smaller letters. If the lines
  are not the same it can't be reached by scaling it."
  [orig dest]
  (and (cfh/text-shape? orig)
       (some? (get-font-size orig))
       (some? (get-font-size dest))
       (pos? (count-lines orig))
       (= (count-lines orig) (count-lines dest))
       (= (txt/transform-nodes #(dissoc % :font-size) (:content orig))
          (txt/transform-nodes #(dissoc % :font-size) (:content dest)))))

(defn same-appearance?
  "True when moving, scaling and rotating one of the layers is enough to get the
  other one. The opacity is not compared because it can be interpolated."
  [orig dest]
  (let [;; The content of a path or a boolean holds coordinates that change when
        ;; it moves. Compare only the amount of segments.
        content? (or (cfh/path-shape? orig) (cfh/bool-shape? orig))
        scaled?  (only-changes-font-size? orig dest)
        attrs    (cond->> appearance-attrs
                   (or content? scaled?)
                   (remove #{:content}))]
    (and (= (select-keys orig attrs)
            (select-keys dest attrs))
         (or (not content?)
             (= (count (:content orig))
                (count (:content dest))))
         (or (cfh/text-shape? orig)
             (not (resized? orig dest))
             (not (deformed-by-resize? orig))))))

(defn- same-place?
  "True when both layers are in the same place of the boxes that contain them."
  [orig dest orig-root dest-root]
  (let [distance (fn [shape root side]
                   (- (get-in shape [:selrect side])
                      (get-in root [:selrect side])))]
    (and (mth/close? (distance orig orig-root :x) (distance dest dest-root :x) 0.01)
         (mth/close? (distance orig orig-root :y) (distance dest dest-root :y) 0.01)
         (gmt/m-equal (or (:transform orig) (gmt/matrix))
                      (or (:transform dest) (gmt/matrix))
                      0.0001))))

(defn- same-inside?
  "True when both layers, and all what they contain, only differ in the place
  where the topmost ones are."
  [objects orig-root dest-root orig dest]
  (and (= (:type orig) (:type dest))
       (= (get orig :opacity 1) (get dest :opacity 1))
       (same-place? orig dest orig-root dest-root)
       (not (resized? orig dest))
       (= (get-font-size orig) (get-font-size dest))
       (same-appearance? orig dest)
       (or (not (container? orig))
           (let [orig-children (get-visible-children objects orig)
                 dest-children (get-visible-children objects dest)]
             (and (= (map :name orig-children) (map :name dest-children))
                  (every? true? (map #(same-inside? objects orig-root dest-root %1 %2)
                                     orig-children
                                     dest-children)))))))

(defn- collapsable?
  [objects {:keys [orig dest parent]}]
  (let [orig (get objects orig)
        dest (get objects dest)]
    (and (some? parent)
         (container? orig)
         (same-inside? objects orig dest orig dest))))

(defn collapse-pairs
  "Most of the layers of two similar boards are equal. Receives the result of
  `match-shapes` and removes the pairs inside a board or group that is the same
  in both sides, which is marked as `:whole` and moves in one piece."
  [objects {:keys [pairs] :as match}]
  (let [{:keys [indexes result]}
        (reduce (fn [{:keys [indexes result] :as state} [index {:keys [parent] :as pair}]]
                  (let [new-parent (some->> parent (get indexes))]
                    (if (and (some? parent)
                             (or (nil? new-parent)
                                 (:whole (nth result new-parent))))
                      state
                      {:indexes (assoc indexes index (count result))
                       :result  (conj result
                                      (cond-> (assoc pair :parent new-parent)
                                        (collapsable? objects pair)
                                        (assoc :whole true)))})))
                {:indexes {} :result []}
                (map-indexed vector pairs))

        update-parent
        (fn [layer] (update layer :parent indexes))]

    (-> match
        (assoc :pairs result)
        (update :leaving #(mapv update-parent %))
        (update :entering #(mapv update-parent %)))))

(defn uses-smart-animate?
  "True when any of the shapes has an interaction with this animation."
  [objects]
  (boolean
   (some (fn [shape]
           (some #(= :smart-animate (-> % :animation :animation-type))
                 (:interactions shape)))
         (vals objects))))

;; --- PLACEMENT

(defn- get-placement
  "The place of a shape as its center plus the length and the angle of its
  sides, which interpolate without deforming a rotated layer."
  [shape offset]
  (let [{:keys [x y width height]} (:selrect shape)
        {:keys [a b c d]} (or (:transform shape) (gmt/matrix))
        angle-x (mth/atan2 b a)
        angle-y (mth/atan2 d c)]
    {:x (+ x (/ width 2) (:x offset))
     :y (+ y (/ height 2) (:y offset))
     :width (* width (mth/hypot a b))
     :height (* height (mth/hypot c d))
     :angle-x angle-x
     :angle-y angle-y
     :font-size (get-font-size shape)}))

(defn- interpolate
  [from to progress]
  (+ from (* (- to from) progress)))

(defn- interpolate-angle
  "Go through the shortest way."
  [from to progress]
  (let [turn  (* 2 mth/PI)
        delta (- to from)
        delta (- delta (* turn (mth/round (/ delta turn))))]
    (+ from (* delta progress))))

(defn- interpolate-placement
  [from to progress]
  (let [angle-x   (interpolate-angle (:angle-x from) (:angle-x to) progress)
        ;; Interpolate the angle between the sides instead of the angle of the
        ;; second one, otherwise each side could turn to a different direction.
        between   (interpolate-angle (- (:angle-y from) (:angle-x from))
                                     (- (:angle-y to) (:angle-x to))
                                     progress)
        from-font (:font-size from)
        to-font   (:font-size to)]
    {:x (interpolate (:x from) (:x to) progress)
     :y (interpolate (:y from) (:y to) progress)
     :width (interpolate (:width from) (:width to) progress)
     :height (interpolate (:height from) (:height to) progress)
     :angle-x angle-x
     :angle-y (+ angle-x between)
     :font-size (when (and from-font to-font)
                  (interpolate from-font to-font progress))}))

(defn- rotate-placement
  "Turn the placement around a point."
  [placement angle {:keys [x y]}]
  (let [cos   (mth/cos angle)
        sin   (mth/sin angle)
        dx    (- (:x placement) x)
        dy    (- (:y placement) y)]
    (-> placement
        (assoc :x (+ x (- (* dx cos) (* dy sin))))
        (assoc :y (+ y (* dx sin) (* dy cos)))
        (update :angle-x + angle)
        (update :angle-y + angle))))

(defn- interpolate-in-parent
  "The layers inside one that rotates have to describe an arc, not a straight
  line: interpolate them as if the parent was not rotated."
  [from to progress parent-from parent-to parent-current]
  (-> (interpolate-placement (rotate-placement from (- (:angle-x parent-from)) parent-from)
                             (rotate-placement to (- (:angle-x parent-to)) parent-to)
                             progress)
      (rotate-placement (:angle-x parent-current) parent-current)))

(defn- calc-currents
  "The placements of each pair for every progress. The parents go before their
  children."
  [pairs placements steps]
  (reduce (fn [result [{:keys [parent]} {:keys [from to]}]]
            (let [{parent-from :from parent-to :to} (some->> parent (nth placements))
                  parent-currents (some->> parent (nth result))]
              (conj result
                    (into []
                          (map-indexed
                           (fn [index progress]
                             (if (some? parent)
                               (interpolate-in-parent from to progress
                                                      parent-from parent-to
                                                      (nth parent-currents index))
                               (interpolate-placement from to progress))))
                          steps))))
          []
          (map vector pairs placements)))

(defn- placement->matrix
  "The matrix that takes the unit square, centered at 0, to the placement."
  [{:keys [x y width height angle-x angle-y]}]
  (gmt/matrix (* width (mth/cos angle-x))
              (* width (mth/sin angle-x))
              (* height (mth/cos angle-y))
              (* height (mth/sin angle-y))
              x
              y))

(defn- resize-text
  "Give the placement `current` the size that `own` has with the current font
  size, keeping the top left corner, so the letters are never stretched."
  [current own]
  (let [scale  (if (and (:font-size current) (:font-size own))
                 (/ (:font-size current) (:font-size own))
                 1)
        width  (* (:width own) scale)
        height (* (:height own) scale)
        corner (gpt/transform (gpt/point -0.5 -0.5) (placement->matrix current))
        origin (gpt/transform (gpt/point -0.5 -0.5)
                              (placement->matrix (assoc current
                                                        :x 0 :y 0
                                                        :width width
                                                        :height height)))]
    (assoc current
           :x (- (:x corner) (:x origin))
           :y (- (:y corner) (:y origin))
           :width width
           :height height)))

(defn- calc-delta
  "The matrix that takes a layer from its `own` placement to the `current` one."
  [current own text?]
  (let [current (cond-> current text? (resize-text own))
        fix     (fn [placement]
                  (-> placement
                      (assoc :width (if (empty-side? (:width own)) 1 (:width placement)))
                      (assoc :height (if (empty-side? (:height own)) 1 (:height placement)))))
        inverse (gmt/inverse (placement->matrix (fix own)))]
    (if (some? inverse)
      (gmt/multiply (placement->matrix (fix current)) inverse)
      (gmt/matrix))))

(defn- calc-local-delta
  "The layers are nested, so each one already moves with its parent."
  [delta parent-delta]
  (if-let [inverse (some-> parent-delta gmt/inverse)]
    (gmt/multiply inverse delta)
    delta))

(defn- shift
  [placement offset]
  (-> placement
      (update :x + (:x offset))
      (update :y + (:y offset))))

(defn- calc-pair-placements
  [{:keys [orig-objects dest-objects offset]} {:keys [orig dest]}]
  (let [orig-shape (get orig-objects orig)
        dest-shape (get dest-objects dest)]
    {:text? (cfh/text-shape? dest-shape)
     :from (get-placement orig-shape offset)
     :to (get-placement dest-shape (gpt/point 0 0))}))

(defn- rigid?
  "True when the matrix only moves and rotates."
  [{:keys [a b c d]}]
  (and (mth/close? 1 (mth/hypot a b))
       (mth/close? 1 (mth/hypot c d))
       (mth/almost-zero? (+ (* a c) (* b d)))))

(defn- calc-unmatched-frames
  "The layers without pair move with their parent but are never deformed by it.
  Those that are directly in the board stay where they are: a page that was
  scrolled would drag them across the window."
  [objects {:keys [id parent]} parent-deltas]
  (let [{:keys [x y width height]} (:selrect (get objects id))
        center (gpt/point (+ x (/ width 2)) (+ y (/ height 2)))]
    (mapv (fn [delta]
            (cond
              (zero? parent)
              (calc-local-delta (gmt/matrix) delta)

              (rigid? delta)
              (gmt/matrix)

              :else
              (let [target (gpt/transform center delta)]
                (calc-local-delta
                 (gmt/translate-matrix (- (:x target) (:x center))
                                       (- (:y target) (:y center)))
                 delta))))
          parent-deltas)))

(defn calc-frames
  "Calculate the matrices of each layer for every progress, from 0 to 1, in
  `steps`.

  Receives the result of `match-shapes` plus `orig-objects` and `dest-objects`,
  with the shapes in the coordinates of the viewport that renders each board,
  and `offset`, the position of the viewport of the origin seen from the one of
  the destination.

  Returns the three vectors `:pairs`, `:leaving` and `:entering`, in the same
  order. The pairs are maps with the matrices for `:orig` and `:dest`; the
  others are the vector of matrices. A matrix is relative to the parent layer."
  [{:keys [pairs leaving entering orig-objects dest-objects offset] :as params} steps]
  (let [placements (mapv #(calc-pair-placements params %) pairs)
        back       (gpt/negate offset)

        deltas
        (mapv (fn [{:keys [from to text?]} currents]
                {:orig (mapv #(calc-delta (shift % back) (shift from back) text?) currents)
                 :dest (mapv #(calc-delta % to text?) currents)})
              placements
              (calc-currents pairs placements steps))

        get-local
        (fn [index side]
          (let [own    (get-in deltas [index side])
                parent (:parent (nth pairs index))]
            (if (some? parent)
              (mapv calc-local-delta own (get-in deltas [parent side]))
              own)))]

    {:pairs
     (mapv (fn [index]
             {:orig (get-local index :orig)
              :dest (get-local index :dest)})
           (range (count pairs)))

     :leaving
     (mapv #(calc-unmatched-frames orig-objects % (get-in deltas [(:parent %) :orig]))
           leaving)

     :entering
     (mapv #(calc-unmatched-frames dest-objects % (get-in deltas [(:parent %) :dest]))
           entering)}))

;; --- SCROLL

(defn calc-scroll-progress
  "How much of the transition corresponds to a position of the scroll.

  `scroll`, `viewport-height` and `board-top` are pixels of the screen, and
  `board-top` is measured from the start of the scroll, without pin. Returns
  `:progress`, from 0 to 1, and `:pin-offset`, what the board has to go down to
  stay still, in the units of the design."
  [{:keys [scroll-start scroll-distance scroll-pin]}
   {:keys [scroll viewport-height board-top zoom]}]
  (let [start    (if (= :enter scroll-start)
                   (- board-top viewport-height)
                   board-top)
        advanced (-> (/ (- scroll start) zoom)
                     (mth/clamp 0 scroll-distance))]
    {:progress (/ advanced scroll-distance)
     ;; A board that enters from the bottom would be still out of the window
     :pin-offset (if (and scroll-pin (= :top scroll-start)) advanced 0)}))
