;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.component
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.time :as-alias ct]
   [app.common.types.page :as ctp]
   [app.common.types.path.segment :as segment]
   [app.common.types.plugins :as ctpg]
   [app.common.types.text :as txt]
   [app.common.types.variant :as ctv]
   [clojure.walk :as walk]
   [cuerdas.core :as str]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMA
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def schema:component
  [:merge
   [:map
    [:id ::sm/uuid]
    [:name :string]
    [:path :string]
    [:modified-at {:optional true} ::ct/inst]
    [:objects {:gen/max 10 :optional true} ctp/schema:objects]
    [:main-instance-id ::sm/uuid]
    [:main-instance-page ::sm/uuid]
    [:plugin-data {:optional true} ctpg/schema:plugin-data]]
   ctv/schema:variant-component])

(def check-component
  (sm/check-fn schema:component))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; INIT & HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Attributes that may be synced in components, and the group they belong to.
;; When one attribute is modified in a shape inside a component, the
;; corresponding group is marked as :touched. Then, if the shape is synced with
;; the remote shape in the main component, none of the attributes of the same
;; group is changed.

(def sync-attrs
  {:name                    :name-group
   :fills                   :fill-group
   :hide-fill-on-export     :fill-group
   :content                 {:path :geometry-group
                             :text :content-group}
   :position-data           :content-group
   :hidden                  :visibility-group
   :blocked                 :modifiable-group
   :grow-type               :text-font-group
   :font-family             :text-font-group
   :font-size               :text-font-group
   :font-style              :text-font-group
   :font-weight             :text-font-group
   :letter-spacing          :text-display-group
   :line-height             :text-display-group
   :text-align              :text-display-group
   :strokes                 :stroke-group

   :r1                      :radius-group
   :r2                      :radius-group
   :r3                      :radius-group
   :r4                      :radius-group
   :type                    :geometry-group
   :selrect                 :geometry-group
   :content-scale           :geometry-group
   :points                  :geometry-group
   :locked                  :geometry-group
   :proportion              :geometry-group
   :proportion-lock         :geometry-group
   :x                       :geometry-group
   :y                       :geometry-group
   :width                   :geometry-group
   :height                  :geometry-group
   :rotation                :geometry-group
   :flip-x                  :flip-group
   :flip-y                  :flip-group
   :transform               :geometry-group
   :transform-inverse       :geometry-group
   :opacity                 :layer-effects-group
   :blend-mode              :layer-effects-group
   :shadow                  :shadow-group
   :blur                    :blur-group
   :background-blur         :blur-group
   :masked-group            :mask-group
   :constraints-h           :constraints-group
   :constraints-v           :constraints-group
   :fixed-scroll            :constraints-group
   :bool-type               :content-group
   :bool-content            :content-group
   :exports                 :exports-group
   :grids                   :grids-group

   :show-content            :show-content
   :hide-in-viewer          :hide-in-viewer

   :layout                  :layout-container

   :layout-align-content    :layout-align-content
   :layout-align-items      :layout-align-items
   :layout-flex-dir         :layout-flex-dir
   :layout-gap              :layout-gap
   :layout-gap-type         :layout-gap
   :layout-justify-content  :layout-justify-content
   :layout-justify-items    :layout-justify-items
   :layout-wrap-type        :layout-wrap-type
   :layout-padding-type     :layout-padding
   :layout-padding          :layout-padding

   :layout-grid-dir         :layout-grid-dir
   :layout-grid-rows        :layout-grid-rows
   :layout-grid-columns     :layout-grid-columns
   :layout-grid-cells       :layout-grid-cells

   :layout-item-margin      :layout-item-margin
   :layout-item-margin-type :layout-item-margin
   :layout-item-h-sizing    :layout-item-h-sizing
   :layout-item-v-sizing    :layout-item-v-sizing
   :layout-item-max-h       :layout-item-max-h
   :layout-item-min-h       :layout-item-min-h
   :layout-item-max-w       :layout-item-max-w
   :layout-item-min-w       :layout-item-min-w
   :layout-item-absolute    :layout-item-absolute
   :layout-item-z-index     :layout-item-z-index
   :layout-item-align-self  :layout-item-align-self})

(def swap-keep-attrs
  #{:layout-item-margin
    :layout-item-margin-type
    :layout-item-h-sizing
    :layout-item-v-sizing
    :layout-item-max-h
    :layout-item-min-h
    :layout-item-max-w
    :layout-item-min-w
    :layout-item-absolute
    :layout-item-z-index
    :layout-item-align-self
    :interactions})

(defn resolve-sync-group
  "Makes a by type resolution of the sync group. This is necessary
  because we have several properties that has different group
  depending on the shape type. Per example the attr `:content` is used
  by path and text shapes and the sync groups are different for each
  shape type."
  [type attr]
  (when-let [group (get sync-attrs attr)]
    (if (map? group)
      (get group type)
      group)))

(defn component-attr?
  "Check if some attribute is one that is involved in component synchronization.
   Note that design tokens also are involved, although they go by an alternate
   route and thus they are not part of :sync-attrs.
   Also when detaching a nested copy it also needs to trigger a synchronization,
   even though :shape-ref, :component-id or :component-file are not synced
   attributes per se."
  [attr]
  (or (contains? sync-attrs attr)
      (= :shape-ref attr)
      (= :applied-tokens attr)
      (= :component-id attr)
      (= :component-file attr)
      (= :component-root attr)))

(defn instance-root?
  "Check if this shape is the head of a top instance."
  [shape]
  (true? (:component-root shape)))

(defn instance-head?
  "Check if this shape is the head of a top instance or a subinstance."
  [shape]
  (some? (:component-id shape)))

(defn subinstance-head?
  "Check if this shape is the head of a subinstance."
  [shape]
  (and (some? (:component-id shape))
       (nil? (:component-root shape))))

(defn subcopy-head?
  "Check if this shape is the head of a subinstance that is a copy."
  [shape]
  ;; This is redundant with the previous one, but may give more security
  ;; in case of bugs.
  (and (some? (:component-id shape))
       (nil? (:component-root shape))
       (some? (:shape-ref shape))))

(defn instance-of?
  [shape file-id component-id]
  (and (some? (:component-id shape))
       (some? (:component-file shape))
       (= (:component-id shape) component-id)
       (= (:component-file shape) file-id)))

(defn is-main-of?
  [shape-main shape-inst]
  (= (:shape-ref shape-inst) (:id shape-main)))

(defn main-instance?
  "Check if this shape is the root of the main instance of some
  component."
  [shape]
  (true? (:main-instance shape)))

(defn in-component-copy?
  "Check if the shape is inside a component non-main instance."
  [shape]
  (some? (:shape-ref shape)))

(defn in-component-copy-not-head?
  "Check if the shape is inside a component non-main instance and
  is not the head of a subinstance."
  [shape]
  (and (some? (:shape-ref shape))
       (nil? (:component-id shape))))

(defn main-instance-of?
  "Check if this shape is the root of the main instance of the given component."
  [shape-id page-id component]
  (and (= shape-id (:main-instance-id component))
       (= page-id (:main-instance-page component))))

(defn is-variant?
  "Check if this shape or component is a variant component"
  [item]
  (some? (:variant-id item)))

(defn is-variant-container?
  "Check if this shape is a variant container"
  [shape]
  (boolean (:is-variant-container shape)))

(defn is-variant-main?
  "True when this shape is a variant component main and not the variant
   container."
  [shape]
  (and (is-variant? shape)
       (not (is-variant-container? shape))))

(defn variant-formula-rename?
  "True when renaming this shape with `name` should update the variant
   formula instead of the layer or component name.

   `name` must already be trimmed by the caller."
  [shape name]
  (and (is-variant-main? shape)
       (some? (:variant-name shape))
       (string? name)
       (not (str/blank? name))))

(defn set-touched-group
  [touched group]
  (when group
    (conj (or touched #{}) group)))

(defn touched-group?
  [shape group]
  ((or (:touched shape) #{}) group))

(defn swapped?
  "Whether the copy head was swapped by the user: its component is its own
  choice, not the one of the main shape it refers to."
  [shape]
  (contains? (:touched shape) :swap-group))

(defn remove-swap-group
  "Make the shape not swapped."
  [shape]
  (if (swapped? shape)
    (let [touched (disj (:touched shape) :swap-group)]
      (if (seq touched)
        (assoc shape :touched touched)
        (dissoc shape :touched)))
    shape))

(defn get-deleted-component-root
  [component]
  (get-in component [:objects (:main-instance-id component)]))

(defn uses-library-components?
  "Check if the shape uses any component in the given library."
  [shape library-id]
  (and (some? (:component-id shape))
       (= (:component-file shape) library-id)))

(defn detach-shape
  "Remove the links and leave it as a plain shape, detached from any component."
  [shape]
  (dissoc shape
          :component-id
          :component-file
          :component-root
          :main-instance
          :remote-synced
          :shape-ref
          :touched))

(defn unhead-shape
  "Make the shape not be a component head, but keep its :shape-ref and :touched if it was a nested copy"
  [shape]
  (dissoc shape
          :component-root
          :component-file
          :component-id
          :main-instance))

(defn rehead-shape
  "Make the shape a component head, by adding component info"
  [shape component-file component-id]
  (assoc shape
         :component-file component-file
         :component-id component-id))

(defn diff-components
  "Compare two components, and return a set of the keys with different values"
  [comp1 comp2]
  (into #{}
        (filter #(not= (get comp1 %) (get comp2 %)))
        (concat (keys comp1) (keys comp2))))

(defn allow-duplicate?
  [objects shape]

  (let [parent (get objects (:parent-id shape))]
    ;; We don't want to change the structure of component copies
    (and (not (in-component-copy-not-head? shape))
         ;; Non instance, non copy. We allow
         (or (not (instance-head? shape))
             (not (in-component-copy? parent))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SYNC ATTRIBUTE COMPARISON
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Attributes that sync updates automatically: all sync attrs except the
;; flex-child attrs (kept on swap) and the layout-grid-cells property.
(def updatable-attrs
  (->> (keys sync-attrs)
       ;; We don't update the flex-child attrs
       (remove swap-keep-attrs)
       ;; We don't do automatic update of the `layout-grid-cells` property.
       (remove #(= :layout-grid-cells %))))

;; Attrs whose value drifts by float noise when a shape is moved; they
;; are compared with tolerance during sync. The rest compare exactly.
(def ^:private drifting-geometry-attrs
  #{:x :y :width :height :selrect :points})

;; Attributes where nil means "the default for the shape", so nil and that
;; default are the same value. Constraints default depends on the placement
;; of the shape; :fixed-scroll defaults to false.
(def ^:private default-constraints-fns
  {:constraints-h gsh/default-constraints-h
   :constraints-v gsh/default-constraints-v
   :fixed-scroll (constantly false)})

(defn- position-data-close?
  "Compares text position-data entry by entry: numbers with tolerance,
  every other field (fills, fonts, text) exactly."
  [a b]
  (let [a (vec a)
        b (vec b)]
    (and (= (count a) (count b))
         (every? true? (map mth/close-map? a b)))))

(defn- path-shape?
  [shape]
  (= :path (:type shape)))

(defn- bool-shape?
  [shape]
  (= :bool (:type shape)))

(defn attr-equal?
  [attr origin-shape dest-shape]
  (let [origin-val (get origin-shape attr)
        dest-val   (get dest-shape attr)]
    (or (= origin-val dest-val)
        (cond
          ;; close-attrs? zips :points and would ignore a length mismatch
          (= :points attr)
          (and (= (count origin-val) (count dest-val))
               (gsh/close-attrs? attr origin-val dest-val))

          (contains? drifting-geometry-attrs attr)
          (gsh/close-attrs? attr origin-val dest-val)

          ;; A resize rebuilds the matrices from the points, which adds
          ;; float noise to a rotated shape
          (contains? #{:transform :transform-inverse} attr)
          (and (some? origin-val)
               (some? dest-val)
               (gmt/close? origin-val dest-val))

          (and (= :content attr)
               (or (path-shape? origin-shape) (bool-shape? origin-shape)))
          (segment/content-close? origin-val dest-val)

          (= :position-data attr)
          (position-data-close? origin-val dest-val)

          (contains? default-constraints-fns attr)
          (let [default ((get default-constraints-fns attr) dest-shape)]
            (= (or origin-val default) (or dest-val default)))

          :else
          false))))

(defn axes-matrix
  "The directions of the axes of the transform of `shape`, without their
   lengths: the transform of a tiny shape scales them by its rounding."
  [shape]
  (let [{:keys [a b c d]} (or (:transform shape) (gmt/matrix))
        horizontal (gpt/unit (gpt/point a b))
        vertical   (gpt/unit (gpt/point c d))]
    (gmt/matrix (:x horizontal) (:y horizontal) (:x vertical) (:y vertical) 0 0)))

(defn unskewed
  "`shape` with the transform that its rotation and flips give it, without
  the skew a layout gives a turned child that it resizes along its parent's
  axes. Of a turn before or after the flips, the one nearer its axes."
  [shape]
  (let [turn      (gmt/rotate-matrix (d/nilv (:rotation shape) 0))
        flips     (gmt/scale-matrix (gpt/point (if (:flip-x shape) -1 1) (if (:flip-y shape) -1 1)))
        axes      (axes-matrix shape)
        ;; how close the axes of `m` are to those of the shape
        closeness (fn [m] (+ (* (:a m) (:a axes)) (* (:b m) (:b axes))
                             (* (:c m) (:c axes)) (* (:d m) (:d axes))))
        turned    (gmt/multiply turn flips)
        flipped   (gmt/multiply flips turn)
        ;; axes that tell neither apart, as those of a bool fitting resets,
        ;; take the turn before the flips, as a flip of a turned shape stores
        transform (if (>= (closeness turned) (- (closeness flipped) 1e-9)) turned flipped)]
    (assoc shape :transform transform :transform-inverse (gmt/inverse transform))))

(defn flips
  "The flips of `shape`: its flags, or for a group, which takes its bounds
   from its children and clears its flags while its transform keeps the
   mirror, whether its transform mirrors, as a horizontal flip. A bool keeps
   its flags while fitting it resets its transform."
  [shape]
  (if (= :group (:type shape))
    (let [{:keys [a b c d]} (axes-matrix shape)]
      {:flip-x (neg? (- (* a d) (* b c))) :flip-y false})
    {:flip-x (boolean (:flip-x shape)) :flip-y (boolean (:flip-y shape))}))

(defn- stored-turn
  "The rotation that `shape`, just turned by `angle` with its subtree, stores:
   `rotation` plus `angle`, or minus it when only that one decomposes its
   transform with its flips. A mirror that flips after its turn turns the
   other way. When neither does, as when the turn changes its flips, the
   rotation its transform decomposes into."
  [shape rotation angle]
  (let [{:keys [a b c d]} (or (:transform shape) (gmt/matrix))
        mirrored (not= (boolean (:flip-x shape)) (boolean (:flip-y shape)))
        sign     (if (:flip-x shape) -1 1)
        turn     (mth/degrees (mth/atan2 (* sign b) (* sign a)))
        same?    #(mth/close? (mod (- %1 %2 -180) 360) 180 0.01)
        stores?  (fn [value]
                   (or (same? value turn)
                       (and mirrored (same? value (- turn)))
                       (and (:flip-x shape) (:flip-y shape) (same? value (+ turn 180)))))
        plus     (mod (+ rotation angle) 360)
        minus    (mod (- rotation angle) 360)]
    (cond
      (and (= mirrored (neg? (- (* a d) (* b c))))
           (not (stores? plus)) (stores? minus))
      minus

      ;; a turn that drops or adds a flip leaves neither; the transform decides
      (and (not (stores? plus)) (not (stores? minus)))
      (mod turn 360)

      :else
      plus)))

(defn orient-like
  "Turn the subtree of `head` around `center` so its axes point like
   `target`'s; the lengths of the axes are left to constraints. Compose flip
   flags with the roots, independent of rotation step size."
  [head target center]
  (let [;; a bool keeps its turn and flips while fitting it resets its
        ;; transform, so its orientation comes from them
        head         (cond-> head (= :bool (:type head)) (unskewed))
        target       (cond-> target (= :bool (:type target)) (unskewed))
        head-flips   (flips head)
        target-flips (flips target)
        flip-x?      (not= (:flip-x head-flips) (:flip-x target-flips))
        flip-y?      (not= (:flip-y head-flips) (:flip-y target-flips))]
    (when-not (and (= (:transform head) (:transform target))
                   (mth/close? (or (:rotation head) 0) (or (:rotation target) 0) 0.01)
                   (not flip-x?) (not flip-y?))
      (let [relative (gmt/multiply (axes-matrix target) (gmt/inverse (axes-matrix head)))
            transform (gmt/transform-in center relative)
            turned (gsh/apply-transform head transform)
            angle (- (or (:rotation target) 0) (or (:rotation turned) 0))]
        (when (or (not (gmt/unit? relative)) (not (mth/close? (mod angle 360) 0 0.01))
                  flip-x? flip-y?)
          (fn [shape]
            (let [flip-x (cond-> (:flip-x shape) flip-x? not)
                  flip-y (cond-> (:flip-y shape) flip-y? not)
                  turned (-> shape
                             (assoc-in [:modifiers :rotation] angle)
                             (gsh/apply-transform transform)
                             (dissoc :modifiers)
                             (assoc :flip-x flip-x :flip-y flip-y))]
              (assoc turned :rotation (stored-turn turned (or (:rotation shape) 0) angle)))))))))

(defn reposition-shape
  "Expresses the shape (belonging to the origin-root instance) in the frame of the
  dest-root instance, making the geometry of both instances directly comparable —
  and copyable.

  If the dest root's geometry is NOT overridden (touched), the instance follows
  the origin's transformation verbatim (including rotation and flips), so a
  translation by the roots' (untransformed) position delta suffices — position is
  free per-instance placement.

  A turned or flipped instance lines up with the origin at their first
  corner, the one a resize keeps, so it follows a resize in its own frame.

  If the dest root's geometry IS overridden (e.g. the user rotated the copy as a
  whole), the instance keeps its own placement transform, so the origin shape is
  additionally transformed by the roots' relative transformation (rotation /
  flips) around the dest root center — geometric changes then land expressed in
  the dest instance's own frame instead of wiping its placement."
  [shape origin-root dest-root]
  (let [touched?         (touched-group? dest-root :geometry-group)
        oriented?        (and (not touched?)
                              (some? (:transform dest-root))
                              (not (gmt/unit? (:transform dest-root)))
                              (gmt/close? (or (:transform origin-root) (gmt/matrix))
                                          (:transform dest-root)))
        shape-pos        (fn [shape]
                           (or (when oriented? (first (:points shape)))
                               (gpt/point (dm/get-in shape [:selrect :x])
                                          (dm/get-in shape [:selrect :y]))))

        origin-root-pos  (shape-pos origin-root)
        dest-root-pos    (shape-pos dest-root)
        delta            (gpt/subtract dest-root-pos origin-root-pos)

        shape            (gsh/move shape delta)]
    (if-not touched?
      shape
      (if-let [turn (orient-like origin-root dest-root
                                 (grc/rect->center (:selrect dest-root)))]
        (turn shape)
        shape))))

(defn- strip-image-ids
  "Recursively remove the :id of every :fill-image and :stroke-image in the
   given value. Each copy of a component can reference its own copy of the
   image media, so the id can differ between a copy and its main without
   being an override."
  [value]
  (walk/postwalk
   (fn [form]
     (if (map? form)
       (cond-> form
         (map? (:fill-image form))   (update :fill-image dissoc :id)
         (map? (:stroke-image form)) (update :stroke-image dissoc :id))
       form))
   value))

(defn- ignore-group-difference?
  "Whether a difference in `attr` (of sync group `group`) between the copy and
   its main must not be reported as a missing touched group, because copies
   can differ from their mains in that attribute by design. This is the place
   to add special handling for other false positives."
  [attr group shape-main shape-inst]
  (or
   ;; Geometry cannot be analyzed: when a copy is put in a layout or a
   ;; constrained container it changes size, but that does not mean it's
   ;; touched. The same goes for flips, which the children of a flipped copy
   ;; inherit. The position data of texts is derived, so it cannot be
   ;; analyzed either.
   (contains? #{:geometry-group :flip-group} group)
   (= :position-data attr)

   ;; A text named after its letters follows the letters of the copy
   (and (= :name attr)
        (= :text (:type shape-main) (:type shape-inst))
        (txt/automatic-name? (:name shape-main) (:content shape-main))
        (txt/automatic-name? (:name shape-inst) (:content shape-inst)))

   ;; The :id of an image may differ between the copy and the main, because
   ;; each copy may reference its own copy of the image media. That is not an
   ;; override. It affects the fills and strokes of the shape and the fills of
   ;; text spans inside :content.
   (and (contains? #{:fills :strokes :content} attr)
        (= (strip-image-ids (get shape-main attr))
           (strip-image-ids (get shape-inst attr))))))

(defn- missing-text-groups
  "The override groups that the copy text `shape-inst` must hold for its
   content against `shape-main` and that are not in `touched`: the text
   groups of what differs (`txt/override-groups`), with `:content-group`."
  [shape-main shape-inst touched]
  (let [groups (txt/override-groups (strip-image-ids (:content shape-main))
                                    (strip-image-ids (:content shape-inst)))]
    (cond-> (into #{} (remove touched) groups)
      (and (seq groups) (not (touched :content-group)))
      (conj :content-group))))

(defn find-missing-touched-groups
  "Return the set of sync groups whose attributes differ between the copy
   `shape-inst` and its main `shape-main`, after repositioning the main into
   the copy's root frame, and are not marked in the copy's `:touched`. An
   empty set means the copy keeps no untracked override. The content of a
   text gives the text override groups that differ, with `:content-group`.

   `root-inst` and `root-main` are the roots of the copy and main instances,
   used to normalize the geometry of both shapes as sync does."
  [shape-inst shape-main root-inst root-main]
  (let [shape-main (reposition-shape shape-main root-main root-inst)
        touched    (get shape-inst :touched #{})
        text?      (= :text (:type shape-main) (:type shape-inst))]
    (persistent!
     (reduce (fn [result attr]
               (let [group (or (resolve-sync-group (:type shape-main) attr)
                               (resolve-sync-group (:type shape-inst) attr))]
                 (cond
                   (and text? (= :content attr))
                   (reduce conj! result (missing-text-groups shape-main shape-inst touched))

                   (and (some? group)
                        (not (touched group))
                        (not (attr-equal? attr shape-main shape-inst))
                        (not (ignore-group-difference? attr group shape-main shape-inst)))
                   (conj! result group)

                   :else
                   result)))
             (transient #{})
             updatable-attrs))))
