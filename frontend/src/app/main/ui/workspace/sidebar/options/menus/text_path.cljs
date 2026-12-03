;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns app.main.ui.workspace.sidebar.options.menus.text-path
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.math :as mth]
   [app.common.types.text-path :as ctxp]
   [app.main.data.workspace.text-path :as dwtp]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.components.title-bar :refer [title-bar*]]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.controls.switch :refer [switch*]]
   [app.render-wasm.api :as wasm.api]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private visible-text-paths-ref
  (l/derived :visible-text-paths refs/workspace-local))

(defn- offset->percent
  [shape]
  (mth/precision (* 100 (or (get-in shape [:text-path :start-offset]) 0)) 1))

(mf/defc offset-slider*
  "Start offset of the text along its curve, in percent. The text follows
  the slider live and the value is saved once, on release."
  {::mf/private true}
  [{:keys [shape]}]
  (let [id        (:id shape)
        stored    (offset->percent shape)
        value*    (mf/use-state stored)
        value     (deref value*)

        on-change
        (mf/use-fn
         (mf/deps shape)
         (fn [event]
           (let [value (-> event dom/get-target-val js/parseFloat)]
             (reset! value* value)
             (wasm.api/preview-text-path
              (assoc-in shape [:text-path :start-offset] (/ value 100))))))

        on-commit
        (mf/use-fn
         (mf/deps id stored value)
         (fn [_]
           (when (not= stored value)
             (st/emit! (dwtp/update-text-path [id] {:start-offset (/ value 100)})))))]

    (mf/with-effect [stored]
      (reset! value* stored))

    [:div {:class (stl/css :offset)}
     [:span {:class (stl/css :offset-label)}
      (tr "workspace.options.text-path.start-offset")]
     [:input {:type "range"
              :class (stl/css :offset-slider)
              :aria-label (tr "workspace.options.text-path.start-offset")
              :min 0
              :max 100
              :step 0.1
              :value value
              :on-change on-change
              :on-pointer-up on-commit
              :on-key-up on-commit
              :on-blur on-commit}]
     [:span {:class (stl/css :offset-value)} (str value "%")]]))

(mf/defc text-path-menu*
  "Options of a text laid on a curve, or the button to lay it on one."
  [{:keys [shape]}]
  (let [id        (:id shape)
        flip      (boolean (get-in shape [:text-path :flip]))
        shown     (contains? (mf/deref visible-text-paths-ref) id)
        envelope? (ctxp/envelope? shape)

        on-put
        (mf/use-fn
         (mf/deps id)
         #(st/emit! (dwtp/put-text-on-line id)))

        on-distort
        (mf/use-fn
         (mf/deps id)
         #(st/emit! (dwtp/distort-text id)))

        on-flip-change
        (mf/use-fn
         (mf/deps id)
         (fn [value]
           (st/emit! (dwtp/update-text-path [id] {:flip value}))))

        on-show-change
        (mf/use-fn
         (mf/deps id)
         #(st/emit! (dwtp/toggle-text-path-guide id)))

        on-edit
        (mf/use-fn
         (mf/deps id)
         #(st/emit! (dwtp/edit-text-path id)))

        on-detach
        (mf/use-fn
         (mf/deps id)
         #(st/emit! (dwtp/detach-text-from-path id)))]

    [:section {:class (stl/css :element-set)
               :aria-label (tr "workspace.options.text-path.title")}
     [:> title-bar* {:collapsable false
                     :title (tr "workspace.options.text-path.title")
                     :class (stl/css :title)}]
     (if (some? (:text-path shape))
       [:div {:class (stl/css :content)}
        (when-not envelope?
          [:*
           [:> offset-slider* {:shape shape}]
           [:> switch* {:key (str id flip)
                        :label (tr "workspace.options.text-path.flip")
                        :default-checked flip
                        :on-change on-flip-change}]])
        [:> switch* {:key (str id "-show-" shown)
                     :label (tr "workspace.options.text-path.show")
                     :default-checked shown
                     :on-change on-show-change}]
        [:div {:class (stl/css :actions)}
         [:> button* {:variant "secondary"
                      :class (stl/css :action)
                      :on-click on-edit}
          (tr "workspace.options.text-path.edit")]
         [:> button* {:variant "secondary"
                      :class (stl/css :action)
                      :on-click on-detach}
          (tr "workspace.options.text-path.detach")]]]
       [:div {:class (stl/css :actions)}
        [:> button* {:variant "secondary"
                     :class (stl/css :action)
                     :on-click on-put}
         (tr "workspace.options.text-path.put")]
        [:> button* {:variant "secondary"
                     :class (stl/css :action)
                     :on-click on-distort}
         (tr "workspace.options.text-path.distort")]])]))
