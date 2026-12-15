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
   [app.main.ui.components.dropdown :refer [dropdown]]
   [app.main.ui.components.title-bar :refer [title-bar*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.numeric-input :refer [numeric-input*]]
   [app.main.ui.ds.controls.radio-buttons :refer [radio-buttons*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.util.i18n :refer [tr]]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private visible-text-paths-ref
  (l/derived :visible-text-paths refs/workspace-local))

(defn- offset->percent
  [shape]
  (mth/precision (* 100 (or (get-in shape [:text-path :start-offset]) 0)) 1))

(mf/defc text-path-menu*
  "Options of a text laid on a curve, or the button to lay it on one."
  [{:keys [shape]}]
  (let [id             (:id shape)
        has-path?      (some? (:text-path shape))
        flip           (boolean (get-in shape [:text-path :flip]))
        shown          (contains? (mf/deref visible-text-paths-ref) id)
        envelope?      (ctxp/envelope? shape)
        open*          (mf/use-state true)
        open?          (deref open*)
        show-dropdown* (mf/use-state false)
        show-dropdown? (deref show-dropdown*)

        toggle-open
        (mf/use-fn
         #(swap! open* not))

        toggle-dropdown
        (mf/use-fn
         #(swap! show-dropdown* not))

        hide-dropdown
        (mf/use-fn
         #(reset! show-dropdown* false))

        on-put
        (mf/use-fn
         (mf/deps id)
         (fn [_]
           (reset! show-dropdown* false)
           (st/emit! (dwtp/put-text-on-line id))))

        on-distort
        (mf/use-fn
         (mf/deps id)
         (fn [_]
           (reset! show-dropdown* false)
           (st/emit! (dwtp/distort-text id))))

        on-offset-change
        (mf/use-fn
         (mf/deps id)
         (fn [value]
           (when (number? value)
             (st/emit! (dwtp/update-text-path [id] {:start-offset (/ value 100)})))))

        on-flip-change
        (mf/use-fn
         (mf/deps id)
         (fn [value]
           (st/emit! (dwtp/update-text-path [id] {:flip (some? value)}))))

        on-show-change
        (mf/use-fn
         (mf/deps id)
         (fn [_]
           (st/emit! (dwtp/toggle-text-path-guide id))))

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
     [:> title-bar* {:collapsable has-path?
                     :collapsed (not open?)
                     :on-collapsed toggle-open
                     :title (tr "workspace.options.text-path.title")
                     :class (stl/css :title)}
      (when-not has-path?
        [:div {:class (stl/css :title-actions)}
         [:> icon-button* {:variant "ghost"
                           :aria-label (tr "workspace.options.text-path.title")
                           :on-click toggle-dropdown
                           :icon i/add}]
         [:& dropdown {:show show-dropdown?
                       :on-close hide-dropdown}
          [:div {:class (stl/css :add-options)}
           [:button {:class (stl/css :add-option)
                     :on-click on-put}
            (tr "workspace.options.text-path.put")]
           [:button {:class (stl/css :add-option)
                     :on-click on-distort}
            (tr "workspace.options.text-path.distort")]]]])]
     (when (and has-path? open?)
       [:div {:class (stl/css :content)}
        [:div {:class (stl/css :options)}
         [:> radio-buttons* {:name (str "text-path-show-" id)
                             :selected (when shown "show")
                             :allow-empty true
                             :on-change on-show-change
                             :options [{:id (str "text-path-show-" id)
                                        :value "show"
                                        :label (tr "workspace.options.text-path.show")
                                        :icon i/shown}]}]
         [:> icon-button* {:variant "secondary"
                           :aria-label (tr "workspace.options.text-path.edit")
                           :icon i/path
                           :on-click on-edit}]
         [:> icon-button* {:variant "secondary"
                           :aria-label (tr "workspace.options.text-path.detach")
                           :icon i/detach
                           :on-click on-detach}]
         (when-not envelope?
           [:*
            [:> radio-buttons* {:name (str "text-path-flip-" id)
                                :selected (when flip "flip")
                                :allow-empty true
                                :on-change on-flip-change
                                :options [{:id (str "text-path-flip-" id)
                                           :value "flip"
                                           :label (tr "workspace.options.text-path.flip")
                                           :icon i/flip-vertical}]}]
            [:> numeric-input* {:class (stl/css :offset-input)
                                :property (tr "workspace.options.text-path.start-offset")
                                :icon i/percentage
                                :placeholder "--"
                                :min 0
                                :max 100
                                :step 0.1
                                :value (offset->percent shape)
                                :on-change on-offset-change}]])]])]))
