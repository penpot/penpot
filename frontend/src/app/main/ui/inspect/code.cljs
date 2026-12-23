;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.inspect.code
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.shapes :as gsh]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [app.config :as cfg]
   [app.main.data.clipboard :as dclp]
   [app.main.data.event :as ev]
   [app.main.features :as features]
   [app.main.fonts :as fonts]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.components.code-block :refer [code-block*]]
   [app.main.ui.components.copy-button :refer [copy-button*]]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.radio-buttons :refer [radio-buttons*]]
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [app.main.ui.hooks.resize :refer [use-resize-hook]]
   [app.main.ui.shapes.text.fontfaces :refer [shapes->fonts]]
   [app.util.code-beautify :as cb]
   [app.util.code-gen :as cg]
   [app.util.code-gen.markup-svg-wasm :as svg.wasm]
   [app.util.dom :as dom]
   [app.util.http :as http]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def embed-images? true)
(def remove-localhost? true)

(def page-template
  "<!DOCTYPE html>
<html>
  <head>
    <style>
    %s
    </style>
  </head>
  <body>
  %s
  </body>
</html>")

(def script-template
  "%s
  <script>
  %s
  </script>")

;; FIXME: this code need to be refactored
(defn get-viewer-objects
  ([]
   (let [route      (deref refs/route)
         page-id    (let [id (-> route :query-params :page-id)]
                      (if (uuid? id) id (uuid/parse* id)))]
     (get-viewer-objects page-id)))
  ([page-id]
   (l/derived
    (fn [state]
      (let [objects (refs/get-viewer-objects state page-id)]
        objects))
    st/state =)))

(defn- use-objects [from]
  (let [page-objects-ref
        (mf/with-memo [from]
          (if (= from :workspace)
            ;; FIXME: fix naming consistency issues
            refs/workspace-page-objects
            (get-viewer-objects)))]
    (mf/deref page-objects-ref)))

(defn- shapes->images
  [shapes]
  (->> shapes
       (keep
        (fn [shape]
          (when-let [data (or (:metadata shape) (:fill-image shape) (-> shape :fills first :fill-image))]
            [(:id shape) (cfg/resolve-file-media data)])))))

(defn- replace-map
  [value map]
  (reduce
   (fn [value [old new]]
     (str/replace value old new))
   value map))

(defn gen-all-code
  [style-code markup-code script-code images-data fonts-data]
  (let [markup-code (cond-> markup-code
                      embed-images? (replace-map images-data))

        style-code (cond-> style-code
                     embed-images? (replace-map (merge images-data fonts-data)))

        markup-code (cond-> markup-code
                      (some? script-code)
                      (as-> $ (str/format script-template $ script-code)))]
    (str/format page-template style-code markup-code)))

(mf/defc code*
  [{:keys [shapes frame on-expand from]}]
  (let [style-type*    (mf/use-state "css")
        markup-type*   (mf/use-state "html")
        fontfaces-css* (mf/use-state nil)
        images-data*   (mf/use-state nil)
        fonts-data*    (mf/use-state nil)

        style-type     (deref style-type*)
        markup-type    (deref markup-type*)
        fontfaces-css  (deref fontfaces-css*)
        images-data    (deref images-data*)
        fonts-data     (deref fonts-data*)

        collapsed*        (mf/use-state #{})
        collapsed-css?    (contains? @collapsed* :css)
        collapsed-markup? (contains? @collapsed* :markup)
        collapsed-script? (contains? @collapsed* :script)

        ;; With render-wasm active, never use classic SVG codegen for SVG markup.
        wasm-svg-markup? (features/use-feature "render-wasm/v1")

        objects        (use-objects from)

        shapes
        (mf/with-memo [shapes frame]
          (mapv #(gsh/translate-to-frame % frame) shapes))

        all-children
        (mf/use-memo
         (mf/deps shapes objects)
         (fn []
           (->> shapes
                (map :id)
                (cfh/selected-with-children objects)
                (ctst/sort-z-index objects)
                (map (d/getf objects)))))

        fonts
        (mf/with-memo [all-children]
          (shapes->fonts all-children))

        images-urls
        (mf/with-memo [all-children]
          (shapes->images all-children))

        style-code
        (mf/use-memo
         (mf/deps fontfaces-css style-type shapes all-children cg/generate-style-code)
         (fn []
           (dm/str
            fontfaces-css "\n"
            (-> (cg/generate-style-code objects style-type shapes all-children)
                (cb/format-code style-type)))))

        markup-code
        (mf/use-memo
         (mf/deps markup-type shapes images-data wasm-svg-markup?)
         (fn []
           (if (and (= markup-type "svg") wasm-svg-markup?)
             (svg.wasm/get-formatted-svg-markup (mapv :id shapes))
             (cg/generate-formatted-markup-code objects markup-type shapes))))

        ;; Only the motions that the css can't play need it
        script-code
        (mf/with-memo [objects all-children]
          (cg/generate-script-code objects all-children))

        on-markup-copied
        (mf/use-fn
         (mf/deps markup-type from)
         (fn []
           (let [origin (if (= :workspace from)
                          "workspace"
                          "viewer")]
             (st/emit! (ev/event
                        {::ev/name "copy-inspect-code"
                         ::ev/origin origin
                         :type markup-type})))))

        on-style-copied
        (mf/use-fn
         (mf/deps style-type from)
         (fn []
           (let [origin (if (= :workspace from)
                          "workspace"
                          "viewer")]
             (st/emit! (ev/event
                        {::ev/name "copy-inspect-style"
                         ::ev/origin origin
                         :type style-type})))))

        on-script-copied
        (mf/use-fn
         (mf/deps from)
         (fn []
           (st/emit! (ev/event
                      {::ev/name "copy-inspect-code"
                       ::ev/origin (if (= :workspace from) "workspace" "viewer")
                       :type "js"}))))

        {on-markup-pointer-down :on-pointer-down
         on-markup-lost-pointer-capture :on-lost-pointer-capture
         on-markup-pointer-move :on-pointer-move
         markup-size :size}
        (use-resize-hook :code 400 100 800 :y false :bottom)

        {on-style-pointer-down :on-pointer-down
         on-style-lost-pointer-capture :on-lost-pointer-capture
         on-style-pointer-move :on-pointer-move
         style-size :size}
        (use-resize-hook :code 400 100 800 :y false :bottom)

        {on-script-pointer-down :on-pointer-down
         on-script-lost-pointer-capture :on-lost-pointer-capture
         on-script-pointer-move :on-pointer-move
         script-size :size}
        (use-resize-hook :code 400 100 800 :y false :bottom)

        ;; set-style
        ;; (mf/use-fn
        ;;  (fn [value]
        ;;    (reset! style-type* value)))

        set-markup
        (mf/use-fn
         (mf/deps markup-type*)
         (fn [value]
           (reset! markup-type* value)))

        markup-options
        (mf/with-memo []
          [{:id "html"
            :label (tr "labels.html")
            :value "html"}
           {:id "svg"
            :label (tr "labels.svg")
            :value "svg"}])

        handle-copy-all-code
        (mf/use-fn
         (mf/deps style-code markup-code script-code images-data fonts-data)
         (fn []
           (dclp/copy-text
            (gen-all-code style-code markup-code script-code images-data fonts-data)
            (fn []
              (let [origin (if (= :workspace from)
                             "workspace"
                             "viewer")]
                (st/emit! (ev/event
                           {::ev/name "copy-inspect-code"
                            ::ev/origin origin
                            :type "all"})))))))

        ;;handle-open-review
        ;;(mf/use-fn
        ;; (fn []
        ;;   (st/emit! (dp/open-preview-selected))))

        handle-collapse
        (mf/use-fn
         (fn [event]
           (let [panel-type (-> (dom/get-current-target event)
                                (dom/get-data "type")
                                (keyword))]
             (swap! collapsed*
                    (fn [collapsed]
                      (if (contains? collapsed panel-type)
                        (disj collapsed panel-type)
                        (conj collapsed panel-type)))))))
        copy-css-fn
        (mf/use-fn
         (mf/deps style-code images-data fonts-data)
         #(replace-map style-code (merge images-data fonts-data)))

        copy-html-fn
        (mf/use-fn
         (mf/deps markup-code images-data)
         #(replace-map markup-code images-data))]

    (mf/with-effect [fonts]
      (let [sub (->> (rx/from fonts)
                     (rx/merge-map fonts/fetch-font-css)
                     (rx/reduce conj [])
                     (rx/subs!
                      (fn [result]
                        (let [css (str/join "\n" result)]
                          (reset! fontfaces-css* css)))))]
        #(rx/dispose! sub)))

    ;; Resolve the font URLs to data URIs. The inspect view keeps the original
    ;; URLs (more readable), but copying embeds the fonts so the styles render
    ;; outside of Penpot, where the original URLs require auth/CORS.
    (mf/with-effect [fontfaces-css]
      (let [sub (->> (rx/from (fonts/extract-fontface-urls (or fontfaces-css "")))
                     (rx/merge-map
                      (fn [uri]
                        (->> (http/fetch-data-uri uri true)
                             (rx/catch (fn [_] (rx/of (hash-map uri uri)))))))
                     (rx/reduce conj {})
                     (rx/subs!
                      (fn [result]
                        (reset! fonts-data* result))))]
        #(rx/dispose! sub)))

    (mf/with-effect [images-urls]
      (let [sub (->> (rx/from images-urls)
                     (rx/merge-map
                      (fn [[_ uri]]
                        (->> (http/fetch-data-uri uri true)
                             (rx/catch (fn [_] (rx/of (hash-map uri uri)))))))
                     (rx/reduce conj {})
                     (rx/subs!
                      (fn [result]
                        (reset! images-data* result))))]
        #(rx/dispose! sub)))

    [:div {:class (stl/css-case :element-options true
                                :viewer-code-block (= :viewer from))}
     [:div {:class (stl/css :attributes-block)}
      [:> button* {:variant "secondary"
                   :class (stl/css :download-button)
                   :on-click handle-copy-all-code}
       "Copy all code"]]

     #_[:div.attributes-block
        [:button.download-button {:on-click handle-open-review}
         "Preview"]]

     [:div {:class (stl/css-case :code-block true
                                 :collapsed collapsed-css?)}
      [:div {:class (stl/css :code-row-lang)}
       [:button {:class (stl/css :toggle-btn)
                 :data-type "css"
                 :aria-label "CSS"
                 :aria-expanded (not collapsed-css?)
                 :on-click handle-collapse}
        [:> icon* {:icon-id (if collapsed-css? i/arrow-right i/arrow-down)
                   :size "s"
                   :class (stl/css :collapsabled-icon)}]]

       [:div {:class (stl/css :code-lang-option)}
        "CSS"]
       ;; We will have a select when we have more than one option
       ;;  [:& select {:default-value style-type
       ;;              :class (stl/css :code-lang-select)
       ;;              :on-change set-style
       ;;              :options [{:label "CSS" :value "css"}]}]

       [:div {:class (stl/css :action-btns)}
        [:> icon-button* {:variant "ghost"
                          :aria-label (tr "inspect.code.expand-panel")
                          :icon i/code
                          :on-click on-expand}]

        [:> copy-button* {:data copy-css-fn
                          :class (stl/css :css-copy-btn)
                          :on-copied on-style-copied}]]]

      (when-not collapsed-css?
        [:div {:class (stl/css :code-row-display)
               :style {:--code-height (dm/str (or style-size 400) "px")}}
         [:> code-block* {:type style-type
                          :code style-code}]])

      [:div {:class (stl/css :resize-area)
             :on-pointer-down on-style-pointer-down
             :on-lost-pointer-capture on-style-lost-pointer-capture
             :on-pointer-move on-style-pointer-move}]]

     [:div {:class (stl/css-case :code-block true
                                 :collapsed collapsed-markup?)}
      [:div {:class (stl/css :code-row-lang)}
       [:button {:class (stl/css :toggle-btn)
                 :data-type "markup"
                 :aria-label (str/upper markup-type)
                 :aria-expanded (not collapsed-markup?)
                 :on-click handle-collapse}
        [:> icon* {:icon-id (if collapsed-markup? i/arrow-right i/arrow-down)
                   :size "s"
                   :class (stl/css :collapsabled-icon)}]]

       [:> radio-buttons* {:selected markup-type
                           :on-change set-markup
                           :class (stl/css :code-lang-options)
                           :extended true
                           :name "listing-style"
                           :options markup-options}]

       [:div {:class (stl/css :action-btns)}
        [:> icon-button* {:variant "ghost"
                          :aria-label (tr "inspect.code.expand-panel")
                          :icon i/code
                          :on-click on-expand}]

        [:> copy-button* {:data copy-html-fn
                          :class (stl/css :html-copy-btn)
                          :on-copied on-markup-copied}]]]

      (when-not collapsed-markup?
        [:div {:class (stl/css :code-row-display)
               :style {:--code-height (dm/str (or markup-size 400) "px")}}
         [:> code-block* {:type markup-type
                          :code markup-code}]])

      [:div {:class (stl/css :resize-area)
             :on-pointer-down on-markup-pointer-down
             :on-lost-pointer-capture on-markup-lost-pointer-capture
             :on-pointer-move on-markup-pointer-move}]]

     (when (some? script-code)
       [:div {:class (stl/css-case :code-block true
                                   :collapsed collapsed-script?)}
        [:div {:class (stl/css :code-row-lang)}
         [:button {:class (stl/css :toggle-btn)
                   :data-type "script"
                   :aria-label "JS"
                   :aria-expanded (not collapsed-script?)
                   :on-click handle-collapse}
          [:> icon* {:icon-id (if collapsed-script? i/arrow-right i/arrow-down)
                     :size "s"
                     :class (stl/css :collapsabled-icon)}]]

         [:div {:class (stl/css :code-lang-option)}
          "JS"]

         [:div {:class (stl/css :action-btns)}
          [:> icon-button* {:variant "ghost"
                            :aria-label (tr "inspect.code.expand-panel")
                            :icon i/code
                            :on-click on-expand}]

          [:> copy-button* {:data script-code
                            :class (stl/css :css-copy-btn)
                            :on-copied on-script-copied}]]]

        (when-not collapsed-script?
          [:div {:class (stl/css :code-row-display)
                 :style {:--code-height (dm/str (or script-size 400) "px")}}
           [:> code-block* {:type "javascript"
                            :code script-code}]])

        [:div {:class (stl/css :resize-area)
               :on-pointer-down on-script-pointer-down
               :on-lost-pointer-capture on-script-lost-pointer-capture
               :on-pointer-move on-script-pointer-move}]])]))
