;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar.options.menus.frame-grid
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.geom.grid :as gg]
   [app.common.types.grid :as ctg]
   [app.main.data.workspace.grid :as dw]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.components.dropdown :refer [dropdown]]
   [app.main.ui.components.editable-select :refer [editable-select]]
   [app.main.ui.components.title-bar :refer [title-bar*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.numeric-input :refer [numeric-input*]]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.main.ui.workspace.sidebar.options.common :refer [advanced-options*]]
   [app.main.ui.workspace.sidebar.options.rows.color-row :refer [color-row*]]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def lens:default-grids
  (l/derived :default-grids refs/workspace-page))

(defn- get-size-options []
  [{:value nil :label (tr "workspace.options.grid.auto")}
   :separator
   18 12 10 8 6 4 3 2])

(mf/defc default-options-toggle*
  "Toggle button that opens the reset/save-as-default menu for a grid's
   params. Shared by the square, column and row grid-type layouts, each of
   which places it at a different point in their own layout."
  [{:keys [show disabled on-toggle]}]
  [:> icon-button* {:variant "ghost"
                    :aria-label (tr "workspace.options.grid.params.guide-defaults")
                    :aria-pressed show
                    :on-click on-toggle
                    :disabled disabled
                    :tooltip-placement "top-left"
                    :icon i/menu}])

(mf/defc default-options-dropdown*
  "Dropdown menu with the reset/save-as-default options for a grid's params.
   Shared by the square, column and row grid-type layouts, each of which
   places it at a different point in their own layout (its `:class` controls
   the panel's positioning, which differs per layout)."
  [{:keys [class show on-close on-use-default on-set-as-default]}]
  (let [handle-key-down
        (fn [action]
          (fn [event]
            (when (or (kbd/enter? event) (kbd/space? event))
              (dom/prevent-default event)
              (action))))]
    [:& dropdown {:show show
                  :on-close on-close}
     [:ul {:class class
           :role "menu"}
      [:li {:class (stl/css :option-btn)
            :role "menuitem"
            :tab-index 0
            :on-click on-use-default
            :on-key-down (handle-key-down on-use-default)}
       (tr "workspace.options.grid.params.use-default")]
      [:li {:class (stl/css :option-btn)
            :role "menuitem"
            :tab-index 0
            :on-click on-set-as-default
            :on-key-down (handle-key-down on-set-as-default)}
       (tr "workspace.options.grid.params.set-default")]]]))

(mf/defc grid-options*
  {::mf/wrap [mf/memo]}
  [{:keys [shape-id index grid frame-width frame-height default-grid-params]}]
  (let [on-change           (mf/use-fn (mf/deps shape-id index) #(st/emit! (dw/set-frame-grid shape-id index %)))
        on-remove           (mf/use-fn (mf/deps shape-id index) #(st/emit! (dw/remove-frame-grid shape-id index)))
        on-save-default     (mf/use-fn #(st/emit! (dw/set-default-grid (:type %) (:params %))))

        size-options        (mf/use-memo get-size-options)
        type-options        (mf/with-memo []
                              [{:id "square" :label (tr "workspace.options.grid.square")}
                               {:id "column" :label (tr "workspace.options.grid.column")}
                               {:id "row" :label (tr "workspace.options.grid.row")}])
        state*              (mf/use-state {:show-advanced-options false
                                           :show-more-options false})
        state               (deref state*)

        open?              (:show-advanced-options state)
        show-more-options? (:show-more-options state)

        is-hidden? (not (:display grid))

        {:keys [type display params]} grid

        orientation-options
        (mf/with-memo [type]
          [{:id "stretch" :label (tr "workspace.options.grid.params.type.stretch")}
           {:id "left" :label (if (= type :row)
                                (tr "workspace.options.grid.params.type.top")
                                (tr "workspace.options.grid.params.type.left"))}
           {:id "center" :label (tr "workspace.options.grid.params.type.center")}
           {:id "right" :label (if (= type :row)
                                 (tr "workspace.options.grid.params.type.bottom")
                                 (tr "workspace.options.grid.params.type.right"))}])

        toggle-advanced-options
        (mf/use-fn #(swap! state* update :show-advanced-options not))

        toggle-more-options
        (mf/use-fn #(swap! state* update :show-more-options not))

        close-more-options
        (mf/use-fn #(swap! state* assoc :show-more-options false))

        handle-toggle-visibility
        (mf/use-fn
         (mf/deps grid)
         (fn [_]
           (on-change (update grid :display #(if (nil? %) false (not %))))))

        handle-change-type
        (mf/use-fn
         (mf/deps grid)
         (fn [id]
           (let [grid-type (keyword id)
                 defaults  (grid-type default-grid-params)]
             (on-change (assoc grid
                               :type grid-type
                               :params defaults)))))

        handle-change-orientation
        (mf/use-fn
         (mf/deps grid)
         (fn [id]
           (on-change (assoc-in grid [:params :type] (keyword id)))))

        handle-change
        (fn [& keys-path]
          (fn [value]
            (on-change (assoc-in grid keys-path value))))

        handle-change-size
        (mf/use-fn
         (mf/deps grid)
         (fn [size]
           (let [{:keys [margin gutter item-length]} (:params grid)
                 frame-length (if (= :column (:type grid)) frame-width frame-height)
                 item-length  (if (nil? size)
                                (gg/calculate-default-item-length frame-length margin gutter)
                                item-length)]
             (-> grid
                 (update :params assoc :size size :item-length item-length)
                 (on-change)))))

        handle-change-item-length
        (mf/use-fn
         (mf/deps grid)
         (fn [item-length]
           (let [item-length (if (zero? item-length) nil item-length)
                 size (get-in grid [:params :size])
                 size (if (and (nil? item-length) (nil? size)) 12 size)]
             (-> grid
                 (update :params assoc :size size :item-length item-length)
                 (on-change)))))

        handle-change-color
        (mf/use-fn
         (mf/deps grid)
         (fn [color]
           (let [color (dissoc color :id :file-id)]
             (-> grid
                 (update :params assoc :color color)
                 (on-change)))))

        handle-detach-color
        (mf/use-fn
         (mf/deps grid)
         (fn []
           (-> grid
               (update-in [:params :color] dissoc :ref-id :ref-file :id :file-id)
               (on-change))))

        handle-use-default
        (mf/use-fn
         (mf/deps grid)
         (fn []
           (let [params ((:type grid) default-grid-params)
                 color (or (get-in params [:color :value]) (get-in params [:color :color]))
                 params (-> params
                            (assoc-in [:color :color] color)
                            (update :color dissoc :value))]
             (when on-change
               (on-change (assoc grid :params params)))
             (close-more-options))))

        handle-set-as-default
        (mf/use-fn
         (mf/deps grid)
         (fn []
           (on-save-default grid)
           (close-more-options)))

        is-default (= (->> grid :params)
                      (->> grid :type default-grid-params))]

    [:div {:class (stl/css :grid-option)}
     [:div {:class (stl/css :grid-title)}
      [:div {:class (stl/css-case :option-row true
                                  :hidden is-hidden?)}
       [:button {:class (stl/css-case :show-options true
                                      :selected open?)
                 :on-click toggle-advanced-options}
        [:> icon* {:icon-id i/menu
                   :size "m"
                   :aria-hidden true
                   :class (stl/css :show-options-icon)}]]
       [:div {:class (stl/css :type-select-wrapper)}
        [:> select* {:class (stl/css :grid-type-select)
                     :disabled is-hidden?
                     :has-portal true
                     :default-selected (name type)
                     :options type-options
                     :on-change handle-change-type}]]
       (if (= type :square)
         [:div {:class (stl/css :grid-size)
                :title (tr "workspace.options.size")}
          [:> numeric-input* {:min 0.01
                              :value (or (:size params) "")
                              :inner-class (stl/css :numeric-input)
                              :on-change (handle-change :params :size)}]]

         [:div {:class (stl/css :editable-select-wrapper)}
          [:& editable-select {:value (:size params)
                               :type  "number"
                               :class (stl/css :column-select)
                               :input-class (stl/css :numeric-input)
                               :min 1
                               :is-nillable true
                               :options size-options
                               :placeholder "Auto"
                               :on-change handle-change-size}]])]

      [:div {:class (stl/css :actions)}
       [:> icon-button* {:variant "ghost"
                         :aria-label (tr "workspace.options.guides.toggle-guide")
                         :on-click handle-toggle-visibility
                         :tooltip-placement "top-left"
                         :icon (if display "shown" "hide")}]
       [:> icon-button* {:variant "ghost"
                         :aria-label (tr "workspace.options.guides.remove-guide")
                         :on-click on-remove
                         :tooltip-placement "top-left"
                         :icon i/remove}]]]

     (when (:display grid)
       [:> advanced-options* {:class (stl/css :grid-advanced-options)
                              :is-visible open?
                              :on-close toggle-advanced-options}
        ;; square
        (when (= :square type)
          [:div {:class (stl/css :square-row)}
           [:div {:class (stl/css :advanced-row)}
            [:> color-row* {:color (:color params)
                            :title (tr "workspace.options.grid.params.color")
                            :disable-gradient true
                            :disable-image true
                            :origin :guides
                            :on-change handle-change-color
                            :on-detach handle-detach-color}]
            [:> default-options-toggle* {:show show-more-options?
                                         :disabled is-default
                                         :on-toggle toggle-more-options}]]
           [:> default-options-dropdown* {:class (stl/css :second-row)
                                          :show show-more-options?
                                          :on-close close-more-options
                                          :on-use-default handle-use-default
                                          :on-set-as-default handle-set-as-default}]])

        (when (or (= :column type) (= :row type))
          [:div {:class (stl/css :column-row)}
           [:div {:class (stl/css :advanced-row)}
            [:div {:class (stl/css :orientation-select-wrapper)}
             [:> select* {:class (stl/css :orientation-select)
                          :has-portal true
                          :default-selected (name (d/nilv (:type params) :stretch))
                          :options orientation-options
                          :on-change handle-change-orientation}]]

            [:div {:class (stl/css :color-wrapper)}
             [:> color-row* {:color (:color params)
                             :title (tr "workspace.options.grid.params.color")
                             :disable-gradient true
                             :disable-image true
                             :origin :guides
                             :on-change handle-change-color
                             :on-detach handle-detach-color}]]]

           [:div {:class (stl/css :advanced-row)}
            [:div {:class (stl/css :height)
                   :title (if (= :row type)
                            (tr "workspace.options.grid.params.height")
                            (tr "workspace.options.grid.params.width"))}
             [:> numeric-input* {:placeholder "Auto"
                                 :on-change handle-change-item-length
                                 :nillable true
                                 :icon (if (= :row type) i/character-h i/character-w)
                                 :inner-class (stl/css :numeric-input)
                                 :value (or (:item-length params) "")}]]

            [:div {:class (stl/css :gutter)
                   :title (tr "workspace.options.grid.params.gutter")}
             [:> numeric-input* {:placeholder "0"
                                 :on-change (handle-change :params :gutter)
                                 :nillable true
                                 :icon (if (= type :row) i/gap-vertical i/gap-horizontal)
                                 :inner-class (stl/css :numeric-input)
                                 :value (or (:gutter params) 0)}]]

            [:div {:class (stl/css :margin)
                   :title (tr "workspace.options.grid.params.margin")}
             [:> numeric-input* {:placeholder "0"
                                 :on-change (handle-change :params :margin)
                                 :nillable true
                                 :icon (if (= type :column) i/margin-left-right i/margin-top-bottom)
                                 :inner-class (stl/css :numeric-input)
                                 :value (or (:margin params) 0)}]]

            [:> default-options-toggle* {:show show-more-options?
                                         :disabled is-default
                                         :on-toggle toggle-more-options}]
            [:> default-options-dropdown* {:class (stl/css :more-options)
                                           :show show-more-options?
                                           :on-close close-more-options
                                           :on-use-default handle-use-default
                                           :on-set-as-default handle-set-as-default}]]])])]))

(defn- check-frame-grid-props
  [old-props new-props]
  (and (identical? (unchecked-get old-props "grids")
                   (unchecked-get new-props "grids"))
       (identical? (unchecked-get old-props "id")
                   (unchecked-get new-props "id"))
       (identical? (unchecked-get old-props "frameWidth")
                   (unchecked-get new-props "frameWidth"))
       (identical? (unchecked-get old-props "frameHeight")
                   (unchecked-get new-props "frameHeight"))))

(mf/defc frame-grid*
  {::mf/wrap [#(mf/memo' % check-frame-grid-props)]}
  [{:keys [grids id frame-width frame-height]}]
  (let [state*              (mf/use-state true)
        open?               (deref state*)
        has-frame-grids?    (or (= :multiple grids) (some? (seq grids)))

        toggle-content      (mf/use-fn #(swap! state* not))

        default-grids       (mf/deref lens:default-grids)
        default-grid-params (mf/with-memo [default-grids]
                              (merge ctg/default-grid-params default-grids))

        handle-create-grid
        (mf/use-fn
         (mf/deps id)
         #(st/emit! (dw/add-frame-grid id)))]

    [:div {:class (stl/css :element-set)}
     [:div {:class (stl/css :element-title)}
      [:> title-bar* {:collapsable  has-frame-grids?
                      :collapsed    (not open?)
                      :on-collapsed toggle-content
                      :class        (stl/css-case :title-spacing-board-grid (not has-frame-grids?))
                      :title        (tr "workspace.options.guides.title")}

       [:> icon-button* {:variant "ghost"
                         :aria-label (tr "workspace.options.guides.add-guide")
                         :on-click handle-create-grid
                         :tooltip-placement "top-left"
                         :icon i/add}]]]

     (when (and open? (seq grids))
       [:div  {:class (stl/css :element-set-content)}
        (for [[index grid] (map-indexed vector grids)]
          [:> grid-options* {:key (str id "-" index)
                             :shape-id id
                             :grid grid
                             :index index
                             :frame-width frame-width
                             :frame-height frame-height
                             :default-grid-params default-grid-params}])])]))


