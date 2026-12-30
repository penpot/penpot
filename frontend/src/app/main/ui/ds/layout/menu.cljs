;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.ds.layout.menu
  (:require
   ["@penpot/ui/menu" :as menu]
   [app.common.data :as d]
   [app.util.object :as obj]
   [rumext.v2 :as mf]))

(defn selection->array
  "Converts a React Aria selection to a JS array, or nil for `all`."
  [selection]
  (when-not (= "all" selection)
    (obj/into-array selection)))

(def ^:private schema:menu
  [:map
   [:class {:optional true} [:maybe :string]]
   [:trigger-class {:optional true} [:maybe :string]]
   [:is-open {:optional true} [:maybe :boolean]]
   [:on-open-change {:optional true} [:maybe fn?]]
   [:trigger {:optional true} [:maybe :any]]
   [:placement {:optional true}
    [:maybe [:enum "top" "top start" "top end"
             "bottom" "bottom start" "bottom end"
             "left" "left top" "left bottom"
             "right" "right top" "right bottom"]]]
   [:on-action {:optional true} [:maybe fn?]]
   [:max-width {:optional true} [:maybe [:or :int :string]]]
   [:is-dense {:optional true} [:maybe :boolean]]
   [:selection-mode {:optional true} [:maybe [:enum "single" "multiple"]]]
   [:selected-keys {:optional true} [:maybe :any]]
   [:on-selection-change {:optional true} [:maybe fn?]]])

(mf/defc menu*
  {::mf/schema schema:menu}
  [{:keys [class trigger-class is-open on-open-change trigger placement on-action max-width is-dense
           selection-mode selected-keys on-selection-change children] :rest props}]
  (let [placement (d/nilv placement "bottom start")
        props
        (mf/spread-props props
                         {:class class
                          :trigger-class-name trigger-class
                          :is-open is-open
                          :on-open-change on-open-change
                          :trigger trigger
                          :placement placement
                          :on-action on-action
                          :max-width max-width
                          :is-dense is-dense
                          :selection-mode selection-mode
                          :selected-keys selected-keys
                          :on-selection-change on-selection-change})]
    [:> menu/Menu props
     children]))

(def ^:private schema:menu-item
  [:map
   [:id {:optional true} [:maybe [:or :string :int]]]
   [:class {:optional true} [:maybe :string]]
   [:is-disabled {:optional true} [:maybe :boolean]]
   [:on-action {:optional true} [:maybe fn?]]
   [:text-value {:optional true} [:maybe :string]]
   [:should-close-on-select {:optional true} [:maybe :boolean]]])

(mf/defc menu-item*
  {::mf/schema schema:menu-item}
  [{:keys [id class is-disabled on-action text-value should-close-on-select children] :rest props}]
  (let [props
        (mf/spread-props props
                         {:id id
                          :class class
                          :is-disabled is-disabled
                          :on-action on-action
                          :text-value text-value
                          :should-close-on-select should-close-on-select})]
    [:> menu/MenuItem props
     children]))

(def ^:private schema:sub-menu
  [:map
   [:id {:optional true} [:maybe [:or :string :int]]]
   [:class {:optional true} [:maybe :string]]
   [:trigger {:optional true} [:maybe :any]]
   [:is-disabled {:optional true} [:maybe :boolean]]
   [:text-value {:optional true} [:maybe :string]]
   [:on-action {:optional true} [:maybe fn?]]
   [:variant {:optional true} [:maybe [:enum "flyout" "drilldown"]]]
   [:max-width {:optional true} [:maybe [:or :int :string]]]])

(mf/defc sub-menu*
  {::mf/schema schema:sub-menu}
  [{:keys [id class trigger is-disabled text-value on-action variant max-width children] :rest props}]
  (let [variant (d/nilv variant "flyout")
        props
        (mf/spread-props props
                         {:id id
                          :class class
                          :trigger trigger
                          :is-disabled is-disabled
                          :text-value text-value
                          :on-action on-action
                          :variant variant
                          :max-width max-width})]
    [:> menu/SubMenu props
     children]))

(def ^:private schema:menu-section
  [:map
   [:class {:optional true} [:maybe :string]]
   [:title {:optional true} [:maybe :any]]
   [:selection-mode {:optional true} [:maybe [:enum "single" "multiple"]]]
   [:selected-keys {:optional true} [:maybe :any]]
   [:on-selection-change {:optional true} [:maybe fn?]]])

(mf/defc menu-section*
  "Groups menu items under an optional heading, with its own selection."
  {::mf/schema schema:menu-section}
  [{:keys [class title selection-mode selected-keys on-selection-change children] :rest props}]
  (let [props
        (mf/spread-props props
                         {:class class
                          :title title
                          :selection-mode selection-mode
                          :selected-keys selected-keys
                          :on-selection-change on-selection-change})]
    [:> menu/MenuSection props
     children]))

(def ^:private schema:menu-separator
  [:map
   [:class {:optional true} [:maybe :string]]])

(mf/defc menu-separator*
  {::mf/schema schema:menu-separator}
  [{:keys [class] :rest props}]
  (let [props (mf/spread-props props {:class class})]
    [:> menu/MenuSeparator props]))

(def ^:private schema:context-menu
  [:map
   [:class {:optional true} [:maybe :string]]
   [:aria-label :string]
   [:trigger {:optional true} [:maybe :any]]
   [:placement {:optional true}
    [:maybe [:enum "top" "top start" "top end"
             "bottom" "bottom start" "bottom end"
             "left" "left top" "left bottom"
             "right" "right top" "right bottom"]]]
   [:is-disabled {:optional true} [:maybe :boolean]]
   [:on-action {:optional true} [:maybe fn?]]
   [:max-width {:optional true} [:maybe [:or :int :string]]]
   [:is-dense {:optional true} [:maybe :boolean]]
   [:on-open-change {:optional true} [:maybe fn?]]
   [:selection-mode {:optional true} [:maybe [:enum "single" "multiple"]]]
   [:selected-keys {:optional true} [:maybe :any]]
   [:on-selection-change {:optional true} [:maybe fn?]]])

(mf/defc context-menu*
  {::mf/schema schema:context-menu}
  [{:keys [class aria-label trigger placement is-disabled on-action max-width is-dense on-open-change
           selection-mode selected-keys on-selection-change children] :rest props}]
  (let [placement (d/nilv placement "bottom start")
        props
        (mf/spread-props props
                         {:class class
                          :aria-label aria-label
                          :trigger trigger
                          :placement placement
                          :is-disabled is-disabled
                          :on-action on-action
                          :max-width max-width
                          :is-dense is-dense
                          :on-open-change on-open-change
                          :selection-mode selection-mode
                          :selected-keys selected-keys
                          :on-selection-change on-selection-change})]
    [:> menu/ContextMenu props
     children]))
