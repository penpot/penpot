;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.ds.product.milestone-group
  (:require-macros
   [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.schema :as sm]
   [app.common.time :as cm]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.layout.menu :refer [menu*]]
   [app.main.ui.ds.utilities.date :refer [date*]]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [rumext.v2 :as mf]))

(def ^:private schema:milestone-group
  [:map
   [:class {:optional true} :string]
   [:active {:optional true} :boolean]
   [:label :string]
   [:snapshots [:vector ::cm/inst]]
   [:menu-index {:optional true} [:maybe :int]]
   [:on-menu-open-change {:optional true} [:maybe fn?]]
   [:on-menu-action {:optional true} [:maybe fn?]]])

(mf/defc ^:private snapshot-entry*
  [{:keys [date index is-menu-open on-menu-open-change on-menu-action children]}]
  (let [on-open-change
        (mf/use-fn
         (mf/deps index on-menu-open-change)
         (fn [open]
           (when (fn? on-menu-open-change)
             (on-menu-open-change index open))))

        on-button-click
        (mf/use-fn
         (mf/deps is-menu-open on-open-change)
         #(on-open-change (not is-menu-open)))

        ;; The workspace takes Enter and Space as shortcuts before the
        ;; button turns them into a click, so open the menu here.
        on-menu-button-key-down
        (mf/use-fn
         (mf/deps on-button-click)
         (fn [event]
           (when (or (kbd/enter? event) (kbd/space? event))
             (dom/prevent-default event)
             (dom/stop-propagation event)
             (on-button-click))))]

    [:div {:class (stl/css-case :version-entry true
                                :is-menu-open is-menu-open)}
     [:> date* {:date date :class (stl/css :date) :typography t/body-small}]
     [:> menu* {:is-open is-menu-open
                :on-open-change on-open-change
                :on-action on-menu-action
                :placement "bottom end"
                :trigger
                (mf/html
                 [:> icon-button* {:class (stl/css :entry-button)
                                   :variant "ghost"
                                   :icon i/menu
                                   :aria-label (tr "workspace.versions.version-menu")
                                   :on-click on-button-click
                                   :on-key-down on-menu-button-key-down}])}
      children]]))

(mf/defc milestone-group*
  "A group of autosaved snapshots of the History panel. Each snapshot's
  options button opens a DS menu with the `children` (menu items):
  `menu-index` is the snapshot whose menu is open, `on-menu-open-change`
  gets the snapshot index and the open state, `on-menu-action` the id
  of the chosen item."
  {::mf/schema (sm/schema schema:milestone-group)}
  [{:keys [class active label snapshots menu-index on-menu-open-change on-menu-action children] :rest props}]
  (let [class'
        (stl/css-case :milestone true
                      :is-selected active)

        props
        (mf/spread-props props
                         {:class [class class']
                          :data-testid "milestone"})
        open*
        (mf/use-state false)

        open?
        (deref open*)

        on-toggle-visibility
        (mf/use-fn (fn [] (swap! open* not)))

        snapshots
        (mf/with-memo [snapshots]
          (map-indexed (fn [index date]
                         (d/vec2 date index))
                       snapshots))]

    [:> :div props
     [:> text*  {:as "span" :typography t/body-small :class (stl/css :name)} label]

     [:div {:class (stl/css :snapshots)}
      [:button {:class (stl/css :toggle-snapshots)
                :aria-label (tr "workspace.versions.expand-snapshot")
                :on-click on-toggle-visibility}
       [:> icon* {:icon-id i/clock :class (stl/css :icon-clock)}]
       [:> text* {:as "span"
                  :typography t/body-medium
                  :class (stl/css :toggle-message)}
        (tr "workspace.versions.autosaved.entry" (count snapshots))]
       [:> icon* {:icon-id i/arrow
                  :class (stl/css-case :icon-arrow true
                                       :icon-arrow-toggled open?)}]]

      (when ^boolean open?
        (for [[date index] snapshots]
          [:> snapshot-entry* {:key (dm/str "entry-" index)
                               :date date
                               :index index
                               :is-menu-open (= index menu-index)
                               :on-menu-open-change on-menu-open-change
                               :on-menu-action on-menu-action}
           children]))]]))

