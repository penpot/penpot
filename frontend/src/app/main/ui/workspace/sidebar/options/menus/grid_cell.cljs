;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar.options.menus.grid-cell
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.attrs :as attrs]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.math :as mth]
   [app.common.types.shape.layout :as ctl]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.grid-layout.editor :as dwge]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.store :as st]
   [app.main.ui.components.title-bar :refer [title-bar*]]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.controls.input :refer [input*]]
   [app.main.ui.ds.controls.numeric-input :refer [numeric-input*]]
   [app.main.ui.ds.controls.radio-buttons :refer [radio-buttons*]]
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [app.main.ui.hooks :as hooks]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [rumext.v2 :as mf]))

(def cell-props [:id
                 :position
                 :row
                 :row-span
                 :column
                 :column-span
                 :align-self
                 :justify-self
                 :area-name])

(mf/defc set-self-alignment
  [{:keys [is-col? alignment set-alignment] :as props}]
  (let [alignment (or alignment :auto)
        type (if is-col? "col" "row")

        options
        (mf/with-memo [is-col? type]
          [{:value "start"
            :id    (dm/str "align-self-start-" type)
            :label "Align self start"
            :icon  (if is-col?
                     i/align-self-row-left
                     i/align-self-column-top)}
           {:value "center"
            :id    (dm/str "align-self-center-" type)
            :label "Align self center"
            :icon  (if is-col?
                     i/align-self-row-center
                     i/align-self-column-center)}
           {:value "end"
            :id    (dm/str "align-self-end-" type)
            :label "Align self end"
            :icon  (if is-col?
                     i/align-self-row-right
                     i/align-self-column-bottom)}
           {:value "stretch"
            :id    (dm/str "align-self-stretch-" type)
            :label "Align self stretch"
            :icon  (if is-col?
                     i/align-self-row-stretch
                     i/align-self-column-stretch)}])

        ;; Pressing the selected option again gives nil: no alignment.
        handle-set-alignment
        (mf/use-callback
         (mf/deps set-alignment)
         (fn [value]
           (set-alignment (some-> value keyword))))]

    [:> radio-buttons* {:selected    (d/name alignment)
                        :on-change   handle-set-alignment
                        :allow-empty true
                        :name        (dm/str "flex-align-items-" type)
                        :options     options}]))


(defn- check-options-props
  [old-props new-props]
  (and (identical? (unchecked-get old-props "shapeId")
                   (unchecked-get new-props "shapeId"))
       (identical? (unchecked-get old-props "cell")
                   (unchecked-get new-props "cell"))
       (identical? (unchecked-get old-props "cells")
                   (unchecked-get new-props "cells"))))

;;TODO: Review this component only recieve cells prop ib this file app.main.ui.workspace.sidebar.options
(mf/defc options*
  {::mf/wrap [#(mf/memo' % check-options-props)]}
  [{:keys [shape-id cell cells] :as props}]

  (let [state* (mf/use-state {:open true})
        open?  (:open @state*)

        cells (hooks/use-equal-memo cells)
        cell (or cell (attrs/get-attrs-multi cells cell-props))

        multiple? (= :multiple (:id cell))
        cell-ids (if multiple? (->> cells (map :id)) [(:id cell)])
        cell-ids (hooks/use-equal-memo cell-ids)

        {:keys [position area-name align-self justify-self column column-span row row-span]} cell

        column-end (when (and (d/num? column) (d/num? column-span))
                     (+ column column-span))
        row-end    (when (and (d/num? row) (d/num? row-span))
                     (+ row row-span))

        cell-mode (or position :auto)
        cell-mode (if (and (= :auto cell-mode)
                           (or (> (:column-span cell) 1)
                               (> (:row-span cell) 1)))
                    :manual
                    cell-mode)

        valid-area-cells? (mf/use-memo
                           (mf/deps cells)
                           #(ctl/valid-area-cells? cells))

        set-alignment
        (mf/use-callback
         (mf/deps align-self shape-id cell-ids)
         (fn [value]
           (if (= align-self value)
             (st/emit! (dwsl/update-grid-cells shape-id cell-ids {:align-self nil}))
             (st/emit! (dwsl/update-grid-cells shape-id cell-ids {:align-self value})))))

        set-justify-self
        (mf/use-callback
         (mf/deps justify-self shape-id cell-ids)
         (fn [value]
           (if (= justify-self value)
             (st/emit! (dwsl/update-grid-cells shape-id cell-ids {:justify-self nil}))
             (st/emit! (dwsl/update-grid-cells shape-id cell-ids {:justify-self value})))))

        on-grid-coordinates
        (mf/use-callback
         (mf/deps column row shape-id (:id cell))
         (fn [field type value]
           (when-not multiple?
             (let [value  (mth/round value)
                   column (mth/round column)
                   row    (mth/round row)
                   [property value]
                   (cond
                     (and (= type :column) (or (= field :all) (= field :start)))
                     [:column value]

                     (and (= type :column) (= field :end))
                     [:column-span (max 1 (- value column))]

                     (and (= type :row) (or (= field :all) (= field :start)))
                     [:row value]

                     (and (= type :row) (= field :end))
                     [:row-span (max 1 (- value row))])]

               (st/emit! (dwsl/update-grid-cell-position shape-id (:id cell) {property value}))))))

        on-area-name-change
        (mf/use-callback
         (mf/deps shape-id cell-ids)
         (fn [event]
           (let [value (dom/get-value (dom/get-target event))]
             (if (= value "")
               (st/emit! (dwsl/update-grid-cells shape-id cell-ids {:area-name nil}))
               (st/emit! (dwsl/update-grid-cells shape-id cell-ids {:area-name value}))))))

        cell-mode-options
        (mf/with-memo [valid-area-cells?]
          [{:value "auto"
            :id    "auto"
            :label (tr "workspace.options.grid.auto")}
           {:value "manual"
            :id    "manual"
            :label (tr "workspace.options.grid.manual")}
           {:value    "area"
            :id       "area"
            :label    (tr "workspace.options.grid.area")
            :disabled (not valid-area-cells?)}])

        set-cell-mode
        (mf/use-callback
         (mf/deps shape-id cell-ids)
         (fn [mode]
           (let [mode (-> mode keyword)]
             (st/emit! (dwsl/change-cells-mode shape-id cell-ids mode)))))

        toggle-edit-mode
        (mf/use-fn
         (mf/deps shape-id)
         (fn []
           (st/emit! (dw/start-edition-mode shape-id)
                     (dwge/clear-selection shape-id))))]


    [:div {:class (stl/css :grid-cell-menu)}
     [:div {:class (stl/css :grid-cell-menu-title)}
      [:> title-bar* {:collapsable  true
                      :collapsed    (not open?)
                      :on-collapsed #(swap! state* update :open not)
                      :title        "Grid cell"}]]

     (when open?
       [:div {:class (stl/css :grid-cell-menu-container)}
        [:div {:class (stl/css :row)}
         [:> radio-buttons* {:selected  (d/name cell-mode)
                             :on-change set-cell-mode
                             :name      "cell-mode"
                             :extended  true
                             :options   cell-mode-options}]]

        (when (= :area cell-mode)
          [:div {:class (stl/css :row)}
           ;; No aria-label: input* would show it as a tooltip. The
           ;; placeholder names the field.
           [:> input* {:class (stl/css :area-input)
                       :key (dm/str "name-" (:id cell))
                       :placeholder "Area name"
                       :default-value area-name
                       :auto-complete "off"
                       :on-change on-area-name-change}]])

        (when (and (not multiple?) (= :auto cell-mode))
          [:div {:class (stl/css :row)}
           [:div {:class (stl/css :grid-coord-group)}
            [:> icon* {:icon-id i/flex-vertical
                       :class (stl/css :coord-icon)
                       :aria-hidden true}]
            [:> numeric-input* {:class (stl/css :coord-input)
                                :placeholder "--"
                                :property "Column"
                                :on-change (partial on-grid-coordinates :all :column)
                                :value column}]]

           [:div {:class (stl/css :grid-coord-group)}
            [:> icon* {:icon-id i/flex-horizontal
                       :class (stl/css :coord-icon)
                       :aria-hidden true}]
            [:> numeric-input* {:class (stl/css :coord-input)
                                :placeholder "--"
                                :property "Row"
                                :on-change (partial on-grid-coordinates :all :row)
                                :value row}]]])

        (when (and (not multiple?) (or (= :manual cell-mode) (= :area cell-mode)))
          [:div {:class (stl/css :row)}
           [:div {:class (stl/css :grid-coord-group)}
            [:> icon* {:icon-id i/flex-vertical
                       :class (stl/css :coord-icon)
                       :aria-hidden true}]
            [:> numeric-input* {:class (stl/css :coord-input :coord-input-start)
                                :placeholder "--"
                                :property "Column start"
                                :on-change (partial on-grid-coordinates :start :column)
                                :value column}]
            [:> numeric-input* {:class (stl/css :coord-input)
                                :placeholder "--"
                                :property "Column end"
                                :on-change (partial on-grid-coordinates :end :column)
                                :value column-end}]]

           [:div {:class (stl/css :grid-coord-group)}
            [:> icon* {:icon-id i/flex-horizontal
                       :class (stl/css :coord-icon)
                       :aria-hidden true}]
            [:> numeric-input* {:class (stl/css :coord-input :coord-input-start)
                                :placeholder "--"
                                :property "Row start"
                                :on-change (partial on-grid-coordinates :start :row)
                                :value row}]
            [:> numeric-input* {:class (stl/css :coord-input)
                                :placeholder "--"
                                :property "Row end"
                                :on-change (partial on-grid-coordinates :end :row)
                                :value row-end}]]])

        [:div {:class (stl/css :row)}
         [:& set-self-alignment {:is-col? false
                                 :alignment align-self
                                 :set-alignment set-alignment}]
         [:& set-self-alignment {:is-col? true
                                 :alignment justify-self
                                 :set-alignment set-justify-self}]]

        [:div {:class (stl/css :row)}
         [:> button* {:variant "secondary"
                      :class (stl/css :edit-grid-btn)
                      :on-click toggle-edit-mode}
          (tr "workspace.layout-grid.editor.options.edit-grid")]]])]))
