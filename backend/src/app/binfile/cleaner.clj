;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.binfile.cleaner
  "A collection of helpers for perform cleaning of artifacts; mainly
  for recently imported shapes."
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes-builder :as pcb]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes.common :as gsh]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.types.color :as clr]
   [app.common.types.fills :as types.fills]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.shape.shadow :as ctss]
   [app.common.uuid :as uuid]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PRE DECODE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn remove-container-plugin-data
  [container]
  (-> container
      (dissoc :plugin-data)
      (d/update-when :objects d/update-vals #(dissoc % :plugin-data))))

(defn remove-file-plugin-data
  [data]
  (-> data
      (dissoc :plugin-data)
      (d/update-when :pages-index d/update-vals remove-container-plugin-data)
      (d/update-when :components d/update-vals remove-container-plugin-data)
      (d/update-when :colors d/update-vals #(dissoc % :plugin-data))
      (d/update-when :typographies d/update-vals #(dissoc % :plugin-data))))

(defn- pre-clean-bool-content
  [shape]
  (if-let [content (get shape :bool-content)]
    (-> shape
        (assoc :content content)
        (dissoc :bool-content))
    shape))

(defn- pre-clean-shadow-color
  [shape]
  (d/update-when shape :shadow
                 (fn [shadows]
                   (mapv (fn [shadow]
                           (update shadow :color
                                   (fn [color]
                                     (let [ref-id   (get color :id)
                                           ref-file (get color :file-id)]
                                       (-> (d/without-qualified color)
                                           (select-keys [:opacity :color :gradient :image :ref-id :ref-file])
                                           (cond-> ref-id
                                             (assoc :ref-id ref-id))
                                           (cond-> ref-file
                                             (assoc :ref-file ref-file)))))))
                         shadows))))

(defn- pre-clean-empty-navigation-animation
  [interaction]
  (if (and (map? interaction)
           (= "navigate" (:action-type interaction))
           (contains? interaction :animation)
           (contains? #{nil {} {:animation-type nil}} (:animation interaction)))
    (dissoc interaction :animation)
    interaction))

(defn clean-shape-pre-decode
  "Applies a pre-decode phase migration to the shape"
  [shape]
  (cond-> shape
    (= "bool" (:type shape))
    (pre-clean-bool-content)

    (contains? shape :shadow)
    (pre-clean-shadow-color)

    (vector? (:interactions shape))
    (update :interactions (partial mapv pre-clean-empty-navigation-animation))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; POST DECODE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- fix-shape-shadow-color
  "Some shapes can come with invalid `id` property on shadow colors
  caused by incorrect uuid parsing bug that should be already fixed;
  this function removes the invalid id from the data structure."
  [shape]
  (let [fix-color
        (fn [{:keys [id] :as color}]
          (if (uuid? id)
            color
            (if (and (string? id)
                     (re-matches uuid/regex id))
              (assoc color :id (uuid/uuid id))
              (dissoc color :id))))

        fix-shadow
        (fn [shadow]
          (d/update-when shadow :color fix-color))

        xform
        (map fix-shadow)]

    (d/update-when shape :shadow
                   (fn [shadows]
                     (into [] xform shadows)))))

(defn- fix-root-shape
  "Ensure all root objects are well formed shapes"
  [shape]
  (if (= (:id shape) uuid/zero)
    (-> shape
        (assoc :parent-id uuid/zero)
        (assoc :frame-id uuid/zero)
        ;; We explicitly dissoc them and let the shape-setup
        ;; to regenerate it with valid values.
        (dissoc :selrect)
        (dissoc :points)
        (cts/setup-shape))
    shape))

(defn- fix-legacy-flex-dir
  "This operation is only relevant to old data and it is fixed just
  for convenience."
  [shape]
  (d/update-when shape :layout-flex-dir
                 (fn [dir]
                   (case dir
                     :reverse-row :row-reverse
                     :reverse-column :column-reverse
                     dir))))

(defn- fix-svg-transform
  "The json reader decodes `:svg-transform` as a plain map; the svg defs
  renderer multiplies it as a matrix, so turn it back into one."
  [shape]
  (d/update-when shape :svg-transform gmt/coerce))

(defn- fix-text-position-data
  [shape]
  (let [position-data (:position-data shape)]
    (if (and (= :text (:type shape))
             (vector? position-data)
             (some #(and (map? %) (not (contains? % :fills))) position-data))
      (dissoc shape :position-data)
      shape)))

(def ^:private valid-fill-attrs?
  ;; Validate every attribute without enforcing the single-kind rule.
  (sm/validator types.fills/schema:fill-attrs))

(defn- fix-mixed-fill
  [fill]
  (if (and (map? fill)
           (contains? fill :fill-color)
           (contains? fill :fill-color-gradient)
           (not (contains? fill :fill-image)))
    (if (clr/empty-gradient? (:fill-color-gradient fill))
      (let [solid (dissoc fill :fill-color-gradient)]
        (if (valid-fill-attrs? solid) solid fill))
      (if (valid-fill-attrs? fill)
        (dissoc fill :fill-color)
        fill))
    fill))

(def ^:private valid-gradient-without-stops?
  (sm/validator (sm/dissoc-key clr/schema:gradient :stops)))

(defn- removable-empty-gradient-fill?
  [fill]
  (let [gradient (:fill-color-gradient fill)
        stops    (:stops gradient)]
    (and (map? fill)
         (map? gradient)
         (vector? stops)
         (empty? stops)
         (not (contains? fill :fill-color))
         (not (contains? fill :fill-image))
         (not (contains? fill :fill-color-ref-id))
         (not (contains? fill :fill-color-ref-file))
         ;; Missing colors must be the only defect in the fill.
         (valid-fill-attrs? (dissoc fill :fill-color-gradient))
         (valid-gradient-without-stops? (dissoc gradient :stops)))))

(defn- fix-v3-fills
  [{:keys [fills] :as shape}]
  (if (vector? fills)
    (assoc shape :fills (into [] (comp (map fix-mixed-fill)
                                       (remove removable-empty-gradient-fill?))
                              fills))
    shape))

(defn- complete-shadow-fields
  [shadow]
  (if (and (map? shadow)
           (not (and (contains? shadow :id) (contains? shadow :hidden))))
    (let [candidate (cond-> shadow
                      (not (contains? shadow :id))
                      (assoc :id (uuid/next))

                      (not (contains? shadow :hidden))
                      (assoc :hidden false))]
      (if (ctss/valid-shadow? candidate) candidate shadow))
    shadow))

(defn- fix-v3-shadows
  [{:keys [shadow] :as shape}]
  (if (vector? shadow)
    (assoc shape :shadow (mapv complete-shadow-fields shadow))
    shape))

(defn- coherent-rect?
  [{:keys [x y width height x1 y1 x2 y2] :as rect}]
  (and (grc/valid-rect? rect)
       (every? mth/finite? [x y width height x1 y1 x2 y2])
       (not (neg? width))
       (not (neg? height))
       (mth/close? x x1)
       (mth/close? y y1)
       (mth/close? (+ x width) x2)
       (mth/close? (+ y height) y2)))

(defn- inverse-pair?
  [transform inverse]
  (and (gmt/valid-matrix? transform)
       (gmt/valid-matrix? inverse)
       (every? mth/finite? (mapcat #(vals (select-keys % [:a :b :c :d :e :f]))
                                   [transform inverse]))
       (some? (gmt/inverse transform))
       (mth/close-map? (into {} (gmt/multiply transform inverse))
                       (into {} (gmt/matrix)))
       (mth/close-map? (into {} (gmt/multiply inverse transform))
                       (into {} (gmt/matrix)))))

(defn- coherent-shape-geometry?
  [{:keys [x y width height selrect]}]
  (and (every? mth/finite? [x y width height])
       (mth/close? x (:x selrect))
       (mth/close? y (:y selrect))
       (mth/close? width (:width selrect))
       (mth/close? height (:height selrect))))

(defn- preserved-center?
  [center transform]
  (let [transformed (first (gsh/transform-points [center] center transform))]
    (and (every? mth/finite? [(:x center) (:y center) (:x transformed) (:y transformed)])
         (mth/close? (:x center) (:x transformed))
         (mth/close? (:y center) (:y transformed)))))

(defn- fix-group-points
  [{:keys [type points selrect transform transform-inverse] :as shape}]
  (if (and (= type :group) (nil? points))
    (try
      (if (and (coherent-rect? selrect)
               (coherent-shape-geometry? shape)
               (inverse-pair? transform transform-inverse))
        (let [center (grc/rect->center selrect)
              points (gsh/transform-points (grc/rect->points selrect) center transform)]
          (if (and (= 4 (count points))
                   (preserved-center? center transform)
                   (every? #(and (mth/finite? (:x %)) (mth/finite? (:y %))) points))
            (assoc shape :points points)
            shape))
        shape)
      (catch Exception _ shape))
    shape))

(defn- matching-positive-box?
  [{:keys [x y width height]} {rx :x ry :y rw :width rh :height}]
  ;; The schema bounds also keep the additions and subtractions below
  ;; in range for JVM integers, which need not be doubles.
  (and (every? sm/valid-safe-number? [x y width height rx ry rw rh])
       (pos? width) (pos? height) (pos? rw) (pos? rh)
       (mth/close? x rx)
       (mth/close? y ry)
       (mth/close? width rw)
       (mth/close? height rh)))

(defn- matching-corner?
  [point x y]
  (and (gpt/valid-point? point)
       (mth/close? (:x point) x)
       (mth/close? (:y point) y)))

(defn- matching-rectangle-points?
  [points {:keys [x1 y1 x2 y2]}]
  (and (vector? points)
       (= 4 (count points))
       (let [[top-left top-right bottom-right bottom-left] points]
         (and (matching-corner? top-left x1 y1)
              (matching-corner? top-right x2 y1)
              (matching-corner? bottom-right x2 y2)
              (matching-corner? bottom-left x1 y2)
              ;; Proximity alone cannot establish corner order below the tolerance.
              (< (max (:x top-left) (:x bottom-left))
                 (min (:x top-right) (:x bottom-right)))
              (< (max (:y top-left) (:y top-right))
                 (min (:y bottom-left) (:y bottom-right)))))))

(defn repair-v3-page-text-corners
  "Recover missing text selection rectangle corners from corroborated page geometry."
  [{:keys [type selrect transform transform-inverse points rotation flip-x flip-y] :as shape}]
  (if (and (= :text type)
           (grc/rect? selrect)
           (nil? (:x1 selrect)) (nil? (:y1 selrect))
           (nil? (:x2 selrect)) (nil? (:y2 selrect))
           (or (nil? rotation) (and (number? rotation) (zero? rotation)))
           (not (or flip-x flip-y))
           (= (gmt/matrix) transform transform-inverse)
           (matching-positive-box? shape selrect))
    (let [rect (grc/update-rect selrect :size)]
      (if (and (grc/valid-rect? rect)
               (matching-rectangle-points? points rect))
        (assoc shape :selrect rect)
        shape))
    shape))

(defn clean-shape-post-decode
  "A shape procesor that expected to be executed after schema decoding
  process but before validation."
  [shape]
  (-> shape
      (fix-shape-shadow-color)
      (fix-root-shape)
      (fix-legacy-flex-dir)
      (fix-svg-transform)))

(defn clean-v3-shape-post-decode
  "Apply v3 import compatibility repairs after decoding."
  [shape]
  (-> shape
      (clean-shape-post-decode)
      (fix-v3-shadows)
      (fix-v3-fills)
      (fix-text-position-data)
      (fix-group-points)
      (cond-> (= :stretch (:constraints-h shape))
        (assoc :constraints-h :leftright))
      (d/update-when :strokes
                     (fn [strokes]
                       (mapv (fn [stroke]
                               (let [stroke (case (:stroke-alignment stroke)
                                              :inside (assoc stroke :stroke-alignment :inner)
                                              :outside (assoc stroke :stroke-alignment :outer)
                                              stroke)
                                     stroke (if (true? (:stroke-cap-round stroke))
                                              (cond-> (dissoc stroke :stroke-cap-round)
                                                (not (contains? stroke :stroke-cap-start))
                                                (assoc :stroke-cap-start :round)
                                                (not (contains? stroke :stroke-cap-end))
                                                (assoc :stroke-cap-end :round))
                                              stroke)]
                                 (cond-> stroke
                                   (= :butt (:stroke-cap-start stroke))
                                   (dissoc :stroke-cap-start)
                                   (= :butt (:stroke-cap-end stroke))
                                   (dissoc :stroke-cap-end))))
                             strokes)))))

(defn- fix-container
  [container]
  (-> container
      ;; Remove possible `nil` keys on objects
      (d/update-when :objects dissoc nil)
      (d/update-when :objects d/update-vals clean-shape-post-decode)))

(defn- clean-page-flow-entries
  [page flows]
  (let [entries (cond
                  (map? flows) flows
                  (vector? flows) (map (juxt :id identity) flows)
                  :else (ex/raise :type :assertion
                                  :code :data-validation
                                  :hint "invalid file data"
                                  :field :flows
                                  :reason :invalid-flow-list))]
    (-> page
        (assoc :flows (ctp/decode-flow-map entries))
        (ctp/check-flow-destinations))))

(defn- clean-page-flow
  [page recover-legacy?]
  (if-not (map? page)
    page
    (let [options    (:options page)
          legacy?    (and (map? options) (contains? options :flows))
          canonical? (contains? page :flows)
          selected?  (or canonical? (and recover-legacy? legacy?))
          page       (if selected?
                       (clean-page-flow-entries page (if canonical? (:flows page) (:flows options)))
                       page)]
      (if (and legacy? selected?)
        (let [options (dissoc options :flows)]
          (if (seq options)
            (assoc page :options options)
            (dissoc page :options)))
        page))))

(defn clean-page-flows
  "Validate and normalize flows on assembled pages in both binfile formats."
  [file recover-legacy?]
  (d/update-in-when file [:data :pages-index] d/update-vals
                    #(clean-page-flow % recover-legacy?)))

(defn clean-file
  [file & {:as _opts}]
  (update file :data
          (fn [data]
            (-> data
                (d/update-when :pages-index d/update-vals fix-container)
                (d/update-when :components d/update-vals fix-container)
                (d/without-nils)))))

(defn- derive-container-changes
  [section container-id before after]
  (let [target      (if (= section :pages-index)
                      {:page-id container-id}
                      {:component-id container-id})
        normalized? (fn [k before after]
                      (and (= k :shadow) (patches/vectorized? before after)))]
    (patches/derive-objects target before after normalized?)))

(defn- emit-section-changes
  [changes section containers]
  (reduce-kv (fn [changes id container]
               (let [before (:objects container)
                     after  (:objects (fix-container container))]
                 (into changes (derive-container-changes section id before after))))
             changes
             containers))

(defn emit-clean-file-changes
  "Return the exact cleaning redo of a materialized file without writing it.
   Replay it using the shared Change applier on the same base."
  [{:keys [data]}]
  (let [nil-keys (into [] (comp (filter (comp nil? val)) (map key)) data)]
    (cond-> (-> []
                (emit-section-changes :pages-index (:pages-index data))
                (emit-section-changes :components (:components data)))
      (seq nil-keys) (conj (pcb/patch-data {:remove-nil nil-keys})))))
