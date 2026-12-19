;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL
(ns app.main.ui.inspect.styles.rows.color-properties-row
  (:require-macros [app.main.style :as stl])
  (:require

   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.types.color :as cc]
   [app.config :as cfg]
   [app.main.data.clipboard :as dclp]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.tooltip :refer [tooltip*]]
   [app.main.ui.formats :as fmt]
   [app.main.ui.inspect.common.colors :as isc]
   [app.main.ui.inspect.styles.property-detail-copiable :refer [property-detail-copiable*]]
   [app.util.color :as uc]
   [app.util.i18n :refer [tr]]
   [app.util.timers :as tm]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(def ^:private schema:color-properties-row
  [:map
   [:term :string]
   [:color :any] ;; color object with :color, :gradient or :image
   [:format {:optional true} :string] ;; color format, e.g., "hex", "rgba", etc.
   [:token {:optional true} :any] ;; resolved token object
   [:gradient-size {:optional true} :any] ;; {:width :height} of the shape the gradient fills
   [:copiable {:optional true} :boolean]])

(defn clipboard-value
  "What copying a color row puts on the clipboard: the name of its token or
  of its color style when it has one, its CSS declaration otherwise. A
  gradient is relative to `gradient-size`, the size of the shape it fills."
  [{:keys [color token color-name css-term format image-url gradient-size]}]
  (cond
    (some? token)      (:name token)
    (some? color-name) color-name
    (:color color)     (dm/str css-term ": " (uc/color->format->background color (keyword format)) ";")
    (:gradient color)  (if (= "border-color" css-term)
                         (dm/str "border-image: " (uc/color->background (assoc color :size gradient-size)) " 1;")
                         (dm/str css-term ": " (uc/color->background (assoc color :size gradient-size)) ";"))
    (:image color)     (dm/str css-term ": url(" image-url ") no-repeat center center / cover;")
    :else              "none"))

(mf/defc color-properties-row*
  {::mf/schema schema:color-properties-row}
  [{:keys [class term color format token gradient-size]}]
  (let [copied* (mf/use-state false)
        copied (deref copied*)
        color-value (:color color)
        color-gradient (:gradient color)
        color-image (:image color)
        color-image-name (:name color-image)
        color-image-url (when (some? color-image)
                          (cfg/resolve-file-media color-image))
        row-ref (mf/use-ref nil)
        color-opacity (mf/use-memo
                       (mf/deps color)
                       #(dm/str (-> color
                                    (:opacity)
                                    (d/coalesce 1)
                                    (* 100)
                                    (fmt/format-number)) "%"))

        formatted-color-value (mf/use-memo
                               (mf/deps color format color-opacity)
                               #(cond
                                  (some? (:color color))
                                  (case format
                                    "hex" (dm/str color-value " " color-opacity)
                                    "rgba" (let [[r g b a] (cc/hex->rgba color-value color-opacity)
                                                 result (cc/format-rgba [r g b a])]
                                             result)
                                    "hsla" (let [[h s l a] (cc/hex->hsla color-value color-opacity)
                                                 result (cc/format-hsla [h s l a])]
                                             result)
                                    color-value)
                                  (some? (:gradient color)) (uc/gradient-type->string (:type color-gradient))
                                  (some? (:image color)) (tr "media.image")
                                  :else "none"))

        css-term (-> term
                     (str/replace #" " "-")
                     (str/replace #"([A-Z])" "-$1")
                     (str/lower)
                     (str/replace #"^-" ""))

        color-name (isc/use-color-name color)

        copiable-value (mf/use-memo
                        (mf/deps color token color-name css-term format color-image-url gradient-size)
                        #(clipboard-value {:color color
                                           :token token
                                           :color-name color-name
                                           :css-term css-term
                                           :format format
                                           :image-url color-image-url
                                           :gradient-size gradient-size}))
        copy-attr
        (mf/use-fn
         (mf/deps copiable-value)
         (fn []
           (dclp/copy-text copiable-value
                           (fn []
                             (reset! copied* true)
                             (tm/schedule 1000 #(reset! copied* false))))))]
    [:*
     [:dl {:class [(stl/css :property-row) class]
           :data-testid "property-row"}
      [:dt {:class (stl/css :property-term)} term]
      [:dd {:class (stl/css :property-detail)}
       (if token
         [:> tooltip* {:id (:name token)
                       :class (stl/css :tooltip-token-wrapper)
                       :trigger-ref row-ref
                       :content #(mf/html
                                  [:div {:class (stl/css :tooltip-token)}
                                   [:div {:class (stl/css :tooltip-token-title)}
                                    (tr "inspect.tabs.styles.token-resolved-value")]
                                   [:div {:class (stl/css :tooltip-token-value)}
                                    (:resolved-value token)]])}
          [:> property-detail-copiable* {:color color
                                         :token token
                                         :ref row-ref
                                         :copied copied
                                         :on-click copy-attr} formatted-color-value]]


         [:> property-detail-copiable* {:color color
                                        :copied copied
                                        :on-click copy-attr} formatted-color-value])]]
     (when (:image color)
       [:figure {:class (stl/css :color-image-preview)}
        [:div {:class (stl/css :color-image-preview-wrapper)}
         [:img {:class (stl/css :color-image)
                :src color-image-url
                :title color-image-name
                :alt (tr "inspect.attributes.image.preview")}]]
        [:> button* {:variant "secondary"
                     :to color-image-url
                     :type "button"
                     :target "_blank"
                     :download color-image-name}
         (tr "inspect.attributes.image.download")]])]))

