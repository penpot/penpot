;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.shapes-builder
  "A SVG to Shapes builder."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.common :as gsc]
   [app.common.geom.shapes.transforms :as gst]
   [app.common.math :as mth]
   [app.common.path-names :as cpn]
   [app.common.schema :as sm :refer [max-safe-int min-safe-int]]
   [app.common.svg :as csvg]
   [app.common.types.color :as clr]
   [app.common.types.path :as path]
   [app.common.types.path.segment :as path.segm]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [cuerdas.core :as str]))

(def default-rect
  {:x 0 :y 0 :width 1 :height 1})

(defn- assert-valid-num [attr num]
  (when-not (and (d/num? num)
                 (<= num max-safe-int)
                 (>= num min-safe-int))
    (ex/raise :type :assertion
              :code :data-validation
              :hint (str "invalid numeric value for `" attr "`: " num)))
  (cond
    (and (> num 0) (< num 1))    1
    (and (< num 0) (> num -1))  -1
    :else                       num))

(defn- assert-valid-pos-num
  [attr num]

  (when-not (pos? num)
    (ex/raise :type :assertion
              :code :data-validation
              :hint (str "invalid numeric value for `" attr "`: " num " (should be positive)")))
  num)

(defn- assert-valid-blend-mode
  [mode]
  (let [value (-> mode str/trim str/lower keyword)]

    (when-not (contains? cts/blend-modes value)
      (ex/raise :type :assertion
                :code :data-validation
                :hint (str "unexpected blend mode: " value)))
    value))

(defn- svg-dimensions
  [{:keys [attrs] :as data}]
  (let [width   (:width attrs 100)
        height  (:height attrs 100)
        viewbox (or (:viewBox attrs)
                    (dm/str "0 0 " width " " height))

        [x y width height] (csvg/parse-numbers viewbox)

        width   (if (= width 0) 1 width)
        height  (if (= height 0) 1 height)]

    [(assert-valid-num :x x)
     (assert-valid-num :y y)
     (assert-valid-pos-num :width width)
     (assert-valid-pos-num :height height)]))

(declare create-svg-root)
(declare create-svg-children)
(declare parse-svg-element)

(defn- process-gradient-stops
  "Processes gradient stops to extract stop-color and stop-opacity from style attributes
   and convert them to direct attributes. This ensures stops with style='stop-color:#...;stop-opacity:1'
   are properly converted to stop-color and stop-opacity attributes."
  [stops]
  (mapv (fn [stop]
          (let [stop-attrs (:attrs stop)
                stop-style (get stop-attrs :style)
                ;; Parse style if it's a string using csvg/parse-style utility
                parsed-style (when (and (string? stop-style) (seq stop-style))
                               (csvg/parse-style stop-style))
                ;; Extract stop-color and stop-opacity from style
                style-stop-color (when parsed-style (:stop-color parsed-style))
                style-stop-opacity (when parsed-style (:stop-opacity parsed-style))
                ;; Merge: use direct attributes first, then style values as fallback
                final-attrs (cond-> stop-attrs
                              (and style-stop-color (not (contains? stop-attrs :stop-color)))
                              (assoc :stop-color style-stop-color)

                              (and style-stop-opacity (not (contains? stop-attrs :stop-opacity)))
                              (assoc :stop-opacity style-stop-opacity)

                              ;; Remove style attribute if we've extracted its values
                              (or style-stop-color style-stop-opacity)
                              (dissoc :style))]
            (assoc stop :attrs final-attrs)))
        stops))

(defn- resolve-gradient-href
  "Resolves xlink:href references in gradients by merging the referenced gradient's
   stops and attributes with the referencing gradient. This ensures gradients that
   reference other gradients (like linearGradient3550 referencing linearGradient3536)
   inherit the stops from the base gradient.
   
   According to SVG spec, when a gradient has xlink:href:
   - It inherits all attributes from the referenced gradient
   - It inherits all stops from the referenced gradient
   - The referencing gradient's attributes override the base ones
   - If the referencing gradient has stops, they replace the base stops
   
   Returns the defs map with all gradient href references resolved.

   NOTE: reads raw parser keys (`:xlink:href` with colon,
   `:gradientTransform` camelCase). Runs before birth normalization;
   do not switch to kebab."
  [defs]
  (letfn [(resolve-gradient [gradient-id gradient-node defs visited]
            (if (contains? visited gradient-id)
              (do
                #?(:cljs (js/console.warn "[resolve-gradient] Circular reference detected for" gradient-id)
                   :clj nil)
                gradient-node)  ;; Avoid circular references
              (let [attrs (:attrs gradient-node)
                    href-id (or (:href attrs) (:xlink:href attrs))
                    href-id (when (and (string? href-id) (pos? (count href-id)))
                              (subs href-id 1))  ;; Remove leading #

                    base-gradient (when (and href-id (contains? defs href-id))
                                    (get defs href-id))

                    resolved-base (when base-gradient (resolve-gradient href-id base-gradient defs (conj visited gradient-id)))]

                (if resolved-base
                  ;; Merge: base gradient attributes + referencing gradient attributes
                  ;; Use referencing gradient's stops if present, otherwise use base stops
                  (let [base-attrs (:attrs resolved-base)
                        ref-attrs (:attrs gradient-node)

                        ;; Start with base attributes (without id), then merge with ref attributes
                        ;; This ensures ref attributes override base ones
                        base-attrs-clean (dissoc base-attrs :id)
                        ref-attrs-clean (dissoc ref-attrs :href :xlink:href :id)

                        ;; Special handling for gradientTransform: if both have it, combine them
                        base-transform (get base-attrs :gradientTransform)
                        ref-transform (get ref-attrs :gradientTransform)
                        combined-transform (cond
                                             (and base-transform ref-transform)
                                             (str base-transform " " ref-transform)  ;; Apply base first, then ref
                                             :else (or ref-transform base-transform))

                        ;; Merge attributes: base first, then ref (ref overrides)
                        merged-attrs (-> (d/deep-merge base-attrs-clean ref-attrs-clean)
                                         (cond-> combined-transform
                                           (assoc :gradientTransform combined-transform)))

                        ;; If referencing gradient has content (stops), use it; otherwise use base content
                        final-content (if (seq (:content gradient-node))
                                        (:content gradient-node)
                                        (:content resolved-base))

                        ;; Process stops to extract stop-color and stop-opacity from style attributes
                        processed-content (process-gradient-stops final-content)

                        result {:tag (:tag gradient-node)
                                :attrs (assoc merged-attrs :id gradient-id)
                                :content processed-content}]
                    result)
                  ;; Process stops even for gradients without references to extract style attributes
                  (let [processed-content (process-gradient-stops (:content gradient-node))]
                    (assoc gradient-node :content processed-content))))))]
    (let [gradient-tags #{:linearGradient :radialGradient}
          result (reduce-kv
                  (fn [acc id node]
                    (if (contains? gradient-tags (:tag node))
                      (assoc acc id (resolve-gradient id node defs #{}))
                      (assoc acc id node)))
                  {}
                  defs)]
      result)))

(defn create-svg-shapes
  ([svg-data pos objects frame-id parent-id selected center?]
   (create-svg-shapes (uuid/next) svg-data pos objects frame-id parent-id selected center?))
  ([id svg-data {:keys [x y]} objects frame-id parent-id selected center?]
   (let [[vb-x vb-y vb-width vb-height] (svg-dimensions svg-data)

         unames   (cfh/get-used-names objects)
         svg-name (cpn/remove-extension (:name svg-data))

         svg-data (-> svg-data
                      (assoc :x (mth/round
                                 (if center?
                                   (- x vb-x (/ vb-width 2))
                                   x)))
                      (assoc :y (mth/round
                                 (if center?
                                   (- y vb-y (/ vb-height 2))
                                   y)))
                      (assoc :offset-x vb-x)
                      (assoc :offset-y vb-y)
                      (assoc :width vb-width)
                      (assoc :height vb-height)
                      (assoc :name svg-name))

         [def-nodes svg-data]
         (-> svg-data
             (d/update-when :attrs csvg/filter-safe-svg-attrs)
             (d/update-when :content #(into [] (keep csvg/sanitize-svg-node) %))
             (csvg/fix-default-values)
             (csvg/fix-percents)
             (csvg/extract-defs))

         ;; Resolve gradient href references in all defs before processing shapes
         ;; then normalize them to the stored kebab convention
         def-nodes (csvg/normalize-defs (resolve-gradient-href def-nodes))

         ;; In penpot groups have the size of their children. To
         ;; respect the imported svg size and empty space let's create
         ;; a transparent shape as background to respect the imported
         ;; size
         background
         {:tag :rect
          :attrs {:x      (dm/str vb-x)
                  :y      (dm/str vb-y)
                  :width  (dm/str vb-width)
                  :height (dm/str vb-height)
                  :fill   "none"
                  :id     "base-background"}
          :hidden true
          :content []}

         svg-data   (-> svg-data
                        (assoc :defs def-nodes)
                        (assoc :content (into [background] (:content svg-data))))

         root-shape (create-svg-root id frame-id parent-id svg-data)
         root-id    (:id root-shape)

         ;; Create the root shape
         root-attrs (-> (:attrs svg-data)
                        (csvg/format-styles))

         [_ children]
         (reduce (partial create-svg-children objects selected frame-id root-id svg-data)
                 [unames []]
                 (d/enumerate (->> (:content svg-data)
                                   (mapv #(csvg/inherit-attributes root-attrs %)))))

         ;; Collect all defs from children and merge into root shape
         all-defs-from-children (reduce (fn [acc child]
                                          (if-let [child-defs (:svg-defs child)]
                                            (merge acc child-defs)
                                            acc))
                                        {}
                                        children)

         ;; Merge defs from svg-data and children into root shape
         root-shape-with-defs (assoc root-shape :svg-defs (merge def-nodes all-defs-from-children))]

     [root-shape-with-defs children])))

(defn create-raw-svg
  [name frame-id {:keys [x y width height offset-x offset-y defs] :as svg-data} {:keys [attrs] :as data}]
  (let [props   (csvg/attrs->kebab-props attrs)
        content (csvg/kebabize-content-node data)
        vbox    (grc/make-rect offset-x offset-y width height)]
    (cts/setup-shape
     {:type :svg-raw
      :name name
      :frame-id frame-id
      :width width
      :height height
      :x x
      :y y
      :content content
      :svg-attrs props
      :svg-viewbox vbox
      :svg-defs defs})))

(defn create-svg-root
  [id frame-id parent-id {:keys [name x y width height offset-x offset-y attrs defs] :as svg-data}]
  (let [props (-> (dissoc attrs :viewBox :view-box :xmlns)
                  (d/without-keys csvg/inheritable-props)
                  (csvg/attrs->kebab-props))]
    (cts/setup-shape
     {:id id
      :type :group
      :name name
      :frame-id frame-id
      :parent-id parent-id
      :width width
      :height height
      :x (+ x offset-x)
      :y (+ y offset-y)
      :svg-attrs props
      :svg-defs defs})))

(defn create-svg-children
  [objects selected frame-id parent-id svg-data [unames children] [_index svg-element]]
  (let [[shape new-children] (parse-svg-element frame-id svg-data svg-element unames)]
    (if (some? shape)
      (let [shape-id (:id shape)
            shape    (-> shape
                         (assoc :frame-id frame-id)
                         (assoc :parent-id parent-id))
            children (conj children shape)
            unames   (conj unames (:name shape))]

        (reduce (partial create-svg-children objects selected frame-id shape-id svg-data)
                [unames children]
                (d/enumerate new-children)))

      [unames children])))


(defn create-group
  [name frame-id {:keys [x y width height offset-x offset-y defs] :as svg-data} {:keys [attrs]}]
  (let [transform (csvg/parse-transform (:transform attrs))
        attrs     (-> attrs
                      (d/without-keys csvg/inheritable-props)
                      (csvg/attrs->kebab-props))
        vbox      (grc/make-rect offset-x offset-y width height)]
    (cts/setup-shape
     {:type :group
      :name name
      :frame-id frame-id
      :x (+ x offset-x)
      :y (+ y offset-y)
      :width width
      :height height
      :svg-transform transform
      :svg-attrs attrs
      :svg-viewbox vbox
      :svg-defs defs})))

(defn- stroke-only-svg-path?
  "Returns true when the SVG element renders only a stroke (fill=none).
  Stroke-only paths can have their consecutive touching subpaths safely
  merged into a continuous polyline so that `stroke-linejoin` applies at
  shared endpoints, without affecting any fill-rule semantics."
  [attrs]
  (let [attr-fill  (some-> (:fill attrs) str/trim)
        style-fill (some-> (get-in attrs [:style :fill]) str/trim)]
    (= "none" (or attr-fill style-fill))))

(defn create-path-shape [name frame-id svg-data {:keys [attrs] :as data}]
  (when (and (contains? attrs :d) (seq (:d attrs)))
    (let [transform    (csvg/parse-transform (:transform attrs))
          stroke-only? (stroke-only-svg-path? attrs)
          content      (cond-> (path/from-string (:d attrs))
                         stroke-only?
                         (path/merge-touching-subpaths)

                         (some? transform)
                         (path.segm/transform-content transform))

          selrect    (path.segm/content->selrect content)
          points     (grc/rect->points selrect)
          origin     (gpt/negate (gpt/point svg-data))
          attrs      (-> (dissoc attrs :d :transform)
                         (csvg/attrs->kebab-props))]
      (-> (cts/setup-shape
           {:type :path
            :name name
            :frame-id frame-id
            :content content
            :selrect selrect
            :points points
            :svg-viewbox selrect
            :svg-attrs attrs
            :svg-transform transform
            :strokes []
            :fills []})
          (gsh/translate-to-frame origin)))))

(defn calculate-rect-metadata
  [rect transform]
  (let [points    (-> rect
                      (grc/rect->points)
                      (gsh/transform-points transform))
        center    (gsc/points->center points)
        selrect   (gst/calculate-selrect points center)
        transform (gst/calculate-transform points center selrect)]

    {:x (:x selrect)
     :y (:y selrect)
     :width (:width selrect)
     :height (:height selrect)
     :selrect selrect
     :points points
     :transform transform
     :transform-inverse (when (some? transform)
                          (gmt/inverse transform))}))

(defn- parse-rect-attrs
  [{:keys [x y width height]}]
  (grc/make-rect
   (d/parse-double x 0)
   (d/parse-double y 0)
   (d/parse-double width 1)
   (d/parse-double height 1)))

(defn- parse-radius-attrs
  [attrs]
  (if (or (contains? attrs :rx) (contains? attrs :ry))
    (let [rx-val (d/parse-double (:rx attrs) 0)
          ry-val (d/parse-double (:ry attrs) 0)
          radius (cond
                   (and (contains? attrs :rx) (contains? attrs :ry))
                   (min rx-val ry-val)
                   (contains? attrs :rx)
                   rx-val
                   (contains? attrs :ry)
                   ry-val
                   :else 0)]
      {:r1 radius :r2 radius :r3 radius :r4 radius})
    {}))

(defn create-rect-shape [name frame-id svg-data {:keys [attrs] :as data}]
  (let [transform (->> (csvg/parse-transform (:transform attrs))
                       (gmt/transform-in (gpt/point svg-data)))

        origin    (gpt/negate (gpt/point svg-data))
        vbox      (parse-rect-attrs attrs)
        rect      (-> vbox
                      (update :x - (:x origin))
                      (update :y - (:y origin)))

        props     (-> (dissoc attrs :x :y :width :height :rx :ry :transform)
                      (csvg/attrs->kebab-props))

        radius-attrs (parse-radius-attrs attrs)]
    (cts/setup-shape
     (-> (calculate-rect-metadata rect transform)
         (assoc :type :rect)
         (assoc :name name)
         (assoc :frame-id frame-id)
         (assoc :svg-viewbox vbox)
         (assoc :svg-attrs props)
         ;; We need to ensure fills are empty on import process
         ;; because setup-shape assings one by default.
         (assoc :fills [])
         (merge radius-attrs)))))

(defn- parse-circle-attrs
  [attrs]
  (into [] (comp (map (d/getf attrs))
                 (map d/parse-double))
        [:cx :cy :r :rx :ry]))

(defn create-circle-shape
  [name frame-id svg-data {:keys [attrs] :as data}]
  (let [[cx cy r rx ry]
        (parse-circle-attrs attrs)

        transform (->> (csvg/parse-transform (:transform attrs))
                       (gmt/transform-in (gpt/point svg-data)))

        rx        (d/nilv r rx)
        ry        (d/nilv r ry)
        rx        (d/nilv rx 0)
        ry        (d/nilv ry 0)

        ;; There are some svg circles in the internet that does not
        ;; have cx and cy attrs, so we default them to 0
        cx        (d/nilv cx 0)
        cy        (d/nilv cy 0)
        origin    (gpt/negate (gpt/point svg-data))

        rect      (grc/make-rect
                   (- cx rx (:x origin))
                   (- cy ry (:y origin))
                   (* 2 rx)
                   (* 2 ry))
        props     (-> (dissoc attrs :cx :cy :r :rx :ry :transform)
                      (csvg/attrs->kebab-props))]

    (cts/setup-shape
     (-> (calculate-rect-metadata rect transform)
         (assoc :type :circle)
         (assoc :name name)
         (assoc :frame-id frame-id)
         (assoc :svg-viewbox rect)
         (assoc :svg-attrs props)
         (assoc :fills [])))))

(defn create-image-shape
  [name frame-id svg-data {:keys [attrs] :as data}]
  (let [transform  (->> (csvg/parse-transform (:transform attrs))
                        (gmt/transform-in (gpt/point svg-data)))

        image-url  (or (:href attrs) (:xlink:href attrs))
        image-data (dm/get-in svg-data [:image-data image-url])

        metadata   {:name name
                    :width (:width image-data)
                    :height (:height image-data)
                    :mtype (:mtype image-data)
                    :id (:id image-data)}

        origin     (gpt/negate (gpt/point svg-data))
        rect       (-> (parse-rect-attrs attrs)
                       (update :x - (:x origin))
                       (update :y - (:y origin)))
        props      (-> (dissoc attrs :x :y :width :height :href :xlink:href)
                       (csvg/attrs->kebab-props))]

    (when (some? image-data)
      (cts/setup-shape
       (-> (calculate-rect-metadata rect transform)
           (assoc :type :rect)
           (assoc :name name)
           (assoc :frame-id frame-id)
           (assoc :fills [{:fill-opacity 1
                           :fill-image metadata}])
           (assoc :metadata metadata)
           (assoc :svg-viewbox rect)
           (assoc :svg-attrs props))))))

(defn setup-fill
  [shape]
  (let [color-attr  (str/trim (dm/get-in shape [:svg-attrs :fill]))
        color-attr  (if (= color-attr "currentColor") clr/black color-attr)
        color-style (str/trim (dm/get-in shape [:svg-attrs :style :fill]))
        color-style (if (= color-style "currentColor") clr/black color-style)]
    (cond-> shape
      ;; Color present as attribute
      (clr/color-string? color-attr)
      (-> (update :svg-attrs dissoc :fill)
          (update-in [:svg-attrs :style] dissoc :fill)
          (assoc-in [:fills 0 :fill-color] (clr/parse color-attr)))

      ;; Color present as style
      (clr/color-string? color-style)
      (-> (update-in [:svg-attrs :style] dissoc :fill)
          (update :svg-attrs dissoc :fill)
          (assoc-in [:fills 0 :fill-color] (clr/parse color-style)))

      ;; Only create an opacity if the color is set. Otherwise can create problems down the line
      (and (or (clr/color-string? color-attr) (clr/color-string? color-style))
           (dm/get-in shape [:svg-attrs :fill-opacity]))
      (-> (update :svg-attrs dissoc :fill-opacity)
          (update-in [:svg-attrs :style] dissoc :fill-opacity)
          (assoc-in [:fills 0 :fill-opacity] (-> (dm/get-in shape [:svg-attrs :fill-opacity])
                                                 (d/parse-double 1))))

      (and (or (clr/color-string? color-attr) (clr/color-string? color-style))
           (dm/get-in shape [:svg-attrs :style :fill-opacity]))
      (-> (update-in [:svg-attrs :style] dissoc :fill-opacity)
          (update :svg-attrs dissoc :fill-opacity)
          (assoc-in [:fills 0 :fill-opacity] (-> (dm/get-in shape [:svg-attrs :style :fill-opacity])
                                                 (d/parse-double 1)))))))

(defn- setup-stroke
  [shape]
  (let [attrs   (get shape :svg-attrs)
        style   (get attrs :style)

        stroke  (or (str/trim (:stroke attrs))
                    (str/trim (:stroke style)))

        color   (cond
                  (= stroke "currentColor")  clr/black
                  (= stroke "none")          nil
                  (clr/color-string? stroke) (clr/parse stroke))

        opacity (when (some? color)
                  (d/parse-double
                   (or (:stroke-opacity attrs)
                       (:stroke-opacity style))
                   1))

        width   (when (some? color)
                  (d/parse-double
                   (or (:stroke-width attrs)
                       (:stroke-width style))
                   1))

        linecap (or (get attrs :stroke-linecap)
                    (get style :stroke-linecap))
        linecap (some-> linecap str/trim keyword)

        attrs
        (-> attrs
            (cond-> (some? color)
              (dissoc :stroke :stroke-width :stroke-opacity))
            (update
             :style
             (fn [style]
               (-> style
                   (cond-> (some? color)
                     (dissoc :stroke :stroke-width :stroke-opacity)))))
            (d/without-nils))]

    (cond-> (assoc shape :svg-attrs attrs)
      (some? color)
      (assoc-in [:strokes 0 :stroke-color] color)

      (and (some? color) (some? opacity))
      (assoc-in [:strokes 0 :stroke-opacity] opacity)

      (and (some? color) (some? width))
      (assoc-in [:strokes 0 :stroke-width] width)

      (and (some? color) (some? linecap) (cfh/path-shape? shape)
           (or (= linecap :round) (= linecap :square)))
      (assoc-in [:strokes 0 :stroke-cap-start] linecap)

      (and (some? color) (some? linecap) (cfh/path-shape? shape)
           (or (= linecap :round) (= linecap :square)))
      (assoc-in [:strokes 0 :stroke-cap-end] linecap))))

(defn setup-opacity [shape]
  (cond-> shape
    (dm/get-in shape [:svg-attrs :opacity])
    (-> (update :svg-attrs dissoc :opacity)
        (assoc :opacity (-> (dm/get-in shape [:svg-attrs :opacity])
                            (d/parse-double 1))))

    (dm/get-in shape [:svg-attrs :style :opacity])
    (-> (update-in [:svg-attrs :style] dissoc :opacity)
        (assoc :opacity (-> (dm/get-in shape [:svg-attrs :style :opacity])
                            (d/parse-double 1))))

    (dm/get-in shape [:svg-attrs :mix-blend-mode])
    (-> (update :svg-attrs dissoc :mix-blend-mode)
        (assoc :blend-mode (-> (dm/get-in shape [:svg-attrs :mix-blend-mode]) assert-valid-blend-mode)))

    (dm/get-in shape [:svg-attrs :style :mix-blend-mode])
    (-> (update-in [:svg-attrs :style] dissoc :mix-blend-mode)
        (assoc :blend-mode (-> (dm/get-in shape [:svg-attrs :style :mix-blend-mode]) assert-valid-blend-mode)))))

(defn setup-other [shape]
  (cond-> shape
    (= (dm/get-in shape [:svg-attrs :display]) "none")
    (-> (update-in [:svg-attrs :style] dissoc :display)
        (assoc :hidden true))

    (= (dm/get-in shape [:svg-attrs :style :display]) "none")
    (-> (update :svg-attrs dissoc :display)
        (assoc :hidden true))))

(defn tag->name
  "Given a tag returns its layer name"
  [tag]
  (let [suffix (cond
                 (string? tag) tag
                 (keyword? tag) (d/name tag)
                 (nil? tag) "node"
                 :else (dm/str tag))]
    (dm/str "svg-" suffix)))

(defn- filter-valid-def-references
  "Filters out false positive references that are not valid def IDs.
   Filters out:
   - Colors in style attributes (hex colors like #f9dd67)
   - Style fragments that contain CSS keywords (like stop-opacity)
   - References that don't exist in defs"
  [ref-ids defs]
  (let [is-style-fragment? (fn [ref-id]
                             (or (clr/hex-color-string? (str "#" ref-id))
                                 (str/includes? ref-id ";")  ;; Contains CSS separator
                                 (str/includes? ref-id "stop-opacity")  ;; CSS keyword
                                 (str/includes? ref-id "stop-color")))]  ;; CSS keyword
    (->> ref-ids
         (remove is-style-fragment?)  ;; Filter style fragments and hex colors
         (filter #(contains? defs %)))))  ;; Only existing defs

(defn resolve-element-name
  "Pick the most user-meaningful name for an SVG element.

  Inkscape (and editors following the same convention) write the
  operator-given label to ``inkscape:label``/``sodipodi:label`` while
  ``id`` holds an auto-generated technical id like ``path1234``.
  Preferring the namespaced label keeps the layer/group/element names
  the operator sees in their source editor across a paste/import
  (#7869); the existing ``id`` and ``(tag->name tag)`` fallbacks keep
  legacy SVGs that don't carry a label working unchanged."
  [tag attrs]
  (or (:inkscape:label attrs)
      (:sodipodi:label attrs)
      (:id attrs)
      (tag->name tag)))

(defn parse-svg-element
  [frame-id svg-data {:keys [tag attrs hidden] :as element} unames]

  ;; FIXME: there are cases where element is directly a string, I
  ;; think we should handle this case early and avoid some code
  ;; execution

  (let [name         (resolve-element-name tag attrs)
        att-refs     (csvg/find-attr-references attrs)
        defs         (get svg-data :defs)
        valid-refs   (filter-valid-def-references att-refs defs)
        all-refs     (csvg/find-def-references defs valid-refs)
        ;; Filter the final result to ensure all references are valid defs
        ;; This prevents false positives from style attributes in gradient stops
        references   (filter-valid-def-references all-refs defs)

        href-id      (or (:href attrs) (:xlink:href attrs) " ")
        href-id      (if (and (string? href-id)
                              (pos? (count href-id)))
                       (subs href-id 1)
                       href-id)

        use-tag?     (and (= :use tag)
                          (some? href-id)
                          (contains? defs href-id))]

    (if use-tag?
      (let [;; Merge the data of the use definition with the properties passed as attributes
            use-data     (-> (get defs href-id)
                             (update :attrs #(d/deep-merge % (dissoc attrs :xlink:href :href))))
            displacement (gpt/point (d/parse-double (:x attrs "0")) (d/parse-double (:y attrs "0")))
            disp-matrix  (dm/str (gmt/translate-matrix displacement))
            element      (-> element
                             (assoc :tag :g)
                             (update :attrs dissoc :x :y :width :height :href :xlink:href :transform)
                             (update :attrs csvg/add-transform disp-matrix)
                             (assoc :content [use-data]))]
        (parse-svg-element frame-id svg-data element unames))

      (let [;; SVG graphic elements
            ;; :circle :ellipse :image :line :path :polygon :polyline :rect :text :use
            shape   (case tag
                      (:g :a :svg) (create-group name frame-id svg-data element)
                      :rect        (create-rect-shape name frame-id svg-data element)
                      (:circle
                       :ellipse)   (create-circle-shape name frame-id svg-data element)
                      :path        (create-path-shape name frame-id svg-data element)
                      :polyline    (create-path-shape name frame-id svg-data (-> element csvg/polyline->path))
                      :polygon     (create-path-shape name frame-id svg-data (-> element csvg/polygon->path))
                      :line        (create-path-shape name frame-id svg-data (-> element csvg/line->path))
                      :image       (create-image-shape name frame-id svg-data element)
                      #_other      (create-raw-svg name frame-id svg-data element))]

        (when (some? shape)
          [(-> shape
               (assoc :svg-defs (select-keys defs references))
               (setup-fill)
               (setup-stroke)
               (setup-opacity)
               (setup-other)
               (update :svg-attrs (fn [attrs]
                                    (if (empty? (:style attrs))
                                      (dissoc attrs :style)
                                      attrs)))
               (cond-> ^boolean hidden
                 (assoc :hidden true)))

           (cond->> (:content element)
             (contains? csvg/parent-tags tag)
             (mapv (partial csvg/inherit-attributes attrs)))])))))
