;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.inspect.styles.panels.stroke
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.types.color :as ctc]
   [app.config :as cfg]
   [app.main.data.workspace.tokens.gradient :as wtg]
   [app.main.ui.inspect.attributes.common :as cmm]
   [app.main.ui.inspect.styles.rows.color-properties-row :refer [color-properties-row*]]
   [app.main.ui.inspect.styles.rows.properties-row :refer [properties-row*]]
   [app.util.code-gen.style-css :as css]
   [app.util.code-gen.style-css-values :as cssv]
   [app.util.color :as uc]
   [rumext.v2 :as mf]))

(def ^:private properties [:border-color :border-style :border-width])

(def ^:private per-side-properties
  [:border-color
   :border-style
   :border-block-start-width
   :border-inline-end-width
   :border-block-end-width
   :border-inline-start-width])

(defn- stroke-properties
  "Logical per-side width properties when the stroke uses differing
  per-side widths; the regular property set otherwise."
  [stroke]
  (if (some? (cssv/stroke-per-side-widths stroke))
    per-side-properties
    properties))

(def ^:private shape-prop->stroke-prop
  {:border-style :stroke-style
   :border-width :stroke-width
   :border-color :stroke-color})

(def ^:private per-side-prop->token-attr
  {:border-block-start-width  :stroke-width-top
   :border-inline-end-width   :stroke-width-right
   :border-block-end-width    :stroke-width-bottom
   :border-inline-start-width :stroke-width-left})

(defn- all-sides-token-name
  "Token applied to the four stroke width sides when they all share it."
  [applied-tokens]
  (let [sides (map #(get applied-tokens %)
                   [:stroke-width-top :stroke-width-right
                    :stroke-width-bottom :stroke-width-left])]
    (when (and (every? some? sides) (apply = sides))
      (first sides))))

(defn stroke-property-token-name
  "Name of the token applied to the stroke `property`, read from the shape
  `applied-tokens`. Stroke width tokens are stored per side, so a per-side
  property reads its side and `:border-width` reads the token shared by
  every side. Files not migrated yet keep it in the old `:stroke-width`."
  [applied-tokens property]
  (cond
    (contains? per-side-prop->token-attr property)
    (get applied-tokens (get per-side-prop->token-attr property))

    (= :border-width property)
    (or (all-sides-token-name applied-tokens)
        (get applied-tokens :stroke-width))

    :else
    (let [border-prop (get shape-prop->stroke-prop property)]
      (get applied-tokens (or border-prop property)))))

(defn- get-resolved-token
  "Get the resolved token for a specific property in a shape."
  [property shape resolved-tokens]
  (let [token-name (stroke-property-token-name (:applied-tokens shape) property)]
    (get resolved-tokens token-name)))

;; Current token implementation on strokes only supports one token per shape and has to be the first stroke
;; This must be improved in the future
(defn- is-first-element?
  [idx]
  (= 0 idx))

(defn- has-color-token?
  "Returns true if the resolved token (a color or a gradient) matches the
  stroke and is the first stroke (idx = 0)."
  [resolved-token stroke-type idx]
  (and (wtg/paints? (:resolved-value resolved-token) stroke-type)
       (is-first-element? idx)))

(defn generate-stroke-shorthand
  "The CSS of the strokes of `shapes` when there is only one shape."
  [shapes color-space]
  (when (= (count shapes) 1)
    (let [shape (first shapes)]
      (reduce
       (fn [acc stroke]
         (let [stroke-type (-> (ctc/stroke->color stroke)
                               (assoc :size (uc/get-gradient-size shape)))
               stroke-width (:stroke-width stroke)
               stroke-style (:stroke-style stroke)
               color-value (:color stroke-type)
               formatted-color-value (uc/color->format->background stroke-type (keyword color-space))
               color-gradient (:gradient stroke-type)
               color-image (:image stroke-type)
               value (cond
                       color-value (dm/str "border: " stroke-width "px " (d/name stroke-style) " " formatted-color-value ";")
                       color-gradient (dm/str "border-image: " (uc/gradient->css color-gradient (:size stroke-type)) " 100 / " stroke-width "px;")
                       color-image (dm/str "border-image: url(" (cfg/resolve-file-media color-image) ") 100 / " stroke-width "px;")
                       :else "")
               value (if-let [[top right bottom left] (cssv/stroke-per-side-widths stroke)]
                       (dm/str value
                               " border-block-start-width: " top "px;"
                               " border-inline-end-width: " right "px;"
                               " border-block-end-width: " bottom "px;"
                               " border-inline-start-width: " left "px;")
                       value)]
           (if (empty? acc)
             value
             (str acc " " value))))
       ""
       (:strokes shape)))))

(mf/defc stroke-panel*
  [{:keys [shapes objects resolved-tokens color-space on-stroke-shorthand]}]
  (let [shorthand* (mf/use-state #(generate-stroke-shorthand shapes color-space))
        shorthand (deref shorthand*)]
    (mf/use-effect
     (mf/deps shorthand on-stroke-shorthand shapes)
     (fn []
       (reset! shorthand* (generate-stroke-shorthand shapes color-space))
       (on-stroke-shorthand {:panel :stroke
                             :property shorthand})))
    [:div {:class (stl/css :stroke-panel)}
     (for [shape shapes]
       [:div {:key (:id shape) :class (stl/css :stroke-shape)}
        (for [[idx stroke] (map-indexed vector (:strokes shape))]
          (for [property (stroke-properties stroke)]
            (let [value (css/get-css-value objects stroke property)
                  stroke-type (ctc/stroke->color stroke)
                  property-name (cmm/get-css-rule-humanized property)
                  property-value (css/get-css-property objects stroke property)
                  resolved-token (when (is-first-element? idx) (get-resolved-token property shape resolved-tokens))
                  has-color-token (has-color-token? resolved-token stroke-type idx)]
              (if (= property :border-color)
                [:> color-properties-row* {:key (str idx property)
                                           :term property-name
                                           :color stroke-type
                                           :gradient-size (uc/get-gradient-size shape)
                                           :token (when has-color-token resolved-token)
                                           :format color-space
                                           :copiable true}]
                [:> properties-row* {:key  (str idx property)
                                     :term (d/name property-name)
                                     :detail (dm/str value)
                                     :token resolved-token
                                     :property property-value
                                     :copiable true}]))))])]))
