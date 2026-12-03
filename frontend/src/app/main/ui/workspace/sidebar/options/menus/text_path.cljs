;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns app.main.ui.workspace.sidebar.options.menus.text-path
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.math :as mth]
   [app.main.data.workspace.text-path :as dwtp]
   [app.main.store :as st]
   [app.main.ui.components.title-bar :refer [title-bar*]]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.controls.numeric-input :refer [numeric-input*]]
   [app.main.ui.ds.controls.switch :refer [switch*]]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(mf/defc text-path-menu*
  "Options of a text laid on a curve."
  [{:keys [shape]}]
  (let [id        (:id shape)
        text-path (:text-path shape)
        offset    (mth/precision (* 100 (or (:start-offset text-path) 0)) 2)
        flip      (boolean (:flip text-path))

        on-offset-change
        (mf/use-fn
         (mf/deps id)
         (fn [value]
           (when (number? value)
             (st/emit! (dwtp/update-text-path [id] {:start-offset (/ (mth/clamp value 0 100) 100)})))))

        on-flip-change
        (mf/use-fn
         (mf/deps id)
         (fn [value]
           (st/emit! (dwtp/update-text-path [id] {:flip value}))))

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
     [:div {:class (stl/css :content)}
      [:> numeric-input* {:class (stl/css :offset)
                          :aria-label (tr "workspace.options.text-path.start-offset")
                          :text-icon "%"
                          :min 0
                          :max 100
                          :value offset
                          :on-change on-offset-change}]
      [:> switch* {:key (str id flip)
                   :label (tr "workspace.options.text-path.flip")
                   :default-checked flip
                   :on-change on-flip-change}]
      [:div {:class (stl/css :actions)}
       [:> button* {:variant "secondary"
                    :class (stl/css :action)
                    :on-click on-edit}
        (tr "workspace.options.text-path.edit")]
       [:> button* {:variant "secondary"
                    :class (stl/css :action)
                    :on-click on-detach}
        (tr "workspace.options.text-path.detach")]]]]))
