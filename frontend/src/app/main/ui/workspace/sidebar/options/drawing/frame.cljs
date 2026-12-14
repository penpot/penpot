;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar.options.drawing.frame
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.main.constants :refer [size-presets]]
   [app.main.data.workspace.drawing :as dwd]
   [app.main.store :as st]
   [app.main.ui.components.dropdown :refer [dropdown]]
   [app.main.ui.components.search-bar :refer [search-bar*]]
   [app.main.ui.ds.controls.radio-buttons :refer [radio-buttons*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.icons :as deprecated-icon]
   [app.main.ui.workspace.sidebar.options.menus.measures :as measures]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [rumext.v2 :as mf]))

(mf/defc options*
  [{:keys [drawing-state]}]

  (let [show* (mf/use-state false)
        show? (deref show*)

        selected-preset-name*
        (mf/use-state nil)

        selected-preset-name
        (deref selected-preset-name*)

        search-term*
        (mf/use-state "")

        search-term
        (deref search-term*)

        container-ref
        (mf/use-ref nil)

        on-toggle
        (mf/use-fn
         (fn []
           (swap! show* not)
           (reset! search-term* "")))

        on-close
        (mf/use-fn
         (fn []
           (reset! show* false)
           (reset! search-term* "")))

        on-search-change
        (mf/use-fn
         (fn [value _event]
           (reset! search-term* value)))

        filtered-presets
        (mf/with-memo [search-term]
          (measures/filter-size-presets search-term size-presets))

        on-preset-selected
        (mf/use-fn
         (fn [event]
           (let [target (dom/get-current-target event)
                 name   (dom/get-data target "name")
                 width  (-> (dom/get-data target "width")
                            (d/read-string))
                 height (-> (dom/get-data target "height")
                            (d/read-string))]

             (reset! selected-preset-name* name)
             (st/emit! (dwd/set-default-size width height))
             (reset! show* false)
             (reset! search-term* ""))))

        orientation
        (when (:width drawing-state)
          (if (> (:width drawing-state) (:height drawing-state))
            :horizontal
            :vertical))

        on-orientation-change
        (mf/use-fn
         (fn [orientation]
           (let [orientation (keyword orientation)]
             (st/emit! (dwd/change-orientation orientation)))))

        orientation-options
        (mf/with-memo []
          [{:id "size-vertical"
            :icon i/size-vertical
            :label (tr "workspace.options.orientation.vertical")
            :value "vertical"}
           {:id "size-horizontal"
            :icon i/size-horizontal
            :label (tr "workspace.options.orientation.horizontal")
            :value "horizontal"}])]

    [:div {:class (stl/css :presets)}
     [:div {:class (stl/css-case  :presets-wrapper true
                                  :opened show?)
            :ref container-ref
            :on-click on-toggle}
      [:span {:class (stl/css :select-name)}
       (or selected-preset-name
           (tr "workspace.options.size-presets"))]
      [:span {:class (stl/css :collapsed-icon)} deprecated-icon/arrow]
      [:& dropdown {:show show?
                    :on-close on-close
                    :container container-ref}
       [:div {:class (stl/css :custom-select-dropdown)
              :on-click dom/stop-propagation}
        [:div {:class (stl/css :preset-search)}
         [:> search-bar* {:on-change on-search-change
                          :value search-term
                          :auto-focus true
                          :placeholder (tr "workspace.options.search-size-preset")}]]
        [:ul {:class (stl/css :preset-list)}
         (if (empty? filtered-presets)
           [:li {:class (stl/css-case :dropdown-element true
                                      :disabled true)}
            [:span {:class (stl/css :preset-name)}
             (tr "workspace.options.no-size-preset-results")]]
           (for [preset filtered-presets]
             (if-not (:width preset)
               [:li {:key (:name preset)
                     :class (stl/css-case :dropdown-element true
                                          :disabled true)}
                [:span {:class (stl/css :preset-name)} (:name preset)]]

               (let [preset-match (and (= (:width preset) (:width drawing-state))
                                       (= (:height preset) (:height drawing-state)))]
                 [:li {:key (:name preset)
                       :class (stl/css-case :dropdown-element true
                                            :match preset-match)
                       :data-width (str (:width preset))
                       :data-height (str (:height preset))
                       :data-name (:name preset)
                       :on-click on-preset-selected}
                  [:div {:class (stl/css :name-wrapper)}
                   [:span {:class (stl/css :preset-name)} (:name preset)]
                   [:span {:class (stl/css :preset-size)} (:width preset) " x " (:height preset)]]
                  (when preset-match
                    [:span {:class (stl/css :check-icon)} deprecated-icon/tick])]))))]]]]

     [:> radio-buttons* {:selected (d/name orientation)
                         :on-change on-orientation-change
                         :name "frame-orientation"
                         :extended true
                         :class (stl/css :radio-buttons)
                         :options orientation-options}]]))
