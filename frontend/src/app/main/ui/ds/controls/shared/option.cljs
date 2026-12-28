
;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns  app.main.ui.ds.controls.shared.option
  (:require-macros
   [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.main.ui.ds.tooltip.tooltip :refer [tooltip*]]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(def ^:private schema:option
  "A schema for option* component props"
  [:and
   [:map {:title "option"}
    [:id :string]
    [:icon {:optional true} [:maybe :string]]
    [:selected {:optional true} :boolean]
    [:focused {:optional true} :boolean]
    [:disabled {:optional true} :boolean]
    [:dimmed {:optional true} :boolean]
    [:label {:optional true} :string]
    [:title {:optional true} [:maybe :string]]
    [:hint {:optional true} [:maybe :string]]
    [:info {:optional true} [:maybe :string]]
    [:avatar {:optional true}
     [:maybe
      [:map
       [:size {:optional true} :string]
       [:organization {:optional true} :any]
       [:render-fn {:optional true} fn?]]]]
    [:aria-label {:optional true} [:maybe :string]]
    [:on-click {:optional true} fn?]]
   [:fn {:error/message "invalid data: missing required props"}
    (fn [props]
      (or (and (contains? props :icon)
               (or (contains? props :label)
                   (contains? props :aria-label)))
          (contains? props :label)))]])

(mf/defc option*
  {::mf/schema schema:option}
  [{:keys [id ref label icon avatar aria-label on-click selected focused disabled dimmed title hint info] :rest props}]
  (let [render-avatar-fn (when avatar
                           (get avatar :render-fn))

        has-aside        (or (some? hint) (some? info))

        info-id          (when (some? info) (str id "-info"))

        title-id         (when (some? title) (str id "-title"))

        described-by     (some->> [info-id title-id]
                                  (remove nil?)
                                  (seq)
                                  (str/join " "))

        class (stl/css-case :option true
                            :option-with-icon (some? icon)
                            :option-with-avatar (fn? render-avatar-fn)
                            :option-with-aside has-aside
                            :option-with-info (some? info)
                            :option-disabled disabled
                            :option-selected selected
                            :option-current focused)]

    [:li {:value id
          :class class
          :aria-selected selected
          :aria-disabled disabled
          :ref ref
          :role "option"
          :id id
          :aria-describedby described-by
          ;; The tooltip trigger around the label carries the title as
          ;; its aria-label: keep the label as the option's name.
          :aria-label (when (some? title) (d/nilv aria-label label))
          :on-click (when-not disabled on-click)
          :data-id id
          :data-testid "dropdown-option"}

     (when (some? icon)
       [:> icon*
        {:icon-id icon
         :size "s"
         :class (stl/css :option-icon)
         :aria-hidden (when label true)
         :aria-label  (when (not label) aria-label)}])

     (when (fn? render-avatar-fn)
       [:> render-avatar-fn {:avatar avatar}])

     (if (some? title)
       ;; The inline style fills the label's grid cell: a class would tie
       ;; with the trigger class and depend on the stylesheet order.
       [:> tooltip* {:content title
                     :style #js {:inlineSize "100%" :minInlineSize 0}}
        [:span {:class (stl/css-case :option-text true
                                     :option-text-dimmed dimmed)}
         label]]
       [:span {:class (stl/css-case :option-text true
                                    :option-text-dimmed dimmed)}
        label])

     (when ^boolean has-aside
       [:div {:class (stl/css :option-aside)}
        (when (some? hint)
          [:span {:class (stl/css :option-hint)} hint])
        (when (some? info)
          [:> tooltip* {:content info
                        :class (stl/css :option-info)}
           [:> icon* {:icon-id i/info
                      :size "s"
                      :aria-hidden true}]])])

     (when (some? info)
       [:span {:id info-id
               :aria-hidden true
               :class (stl/css-case :option-info-text true
                                    :option-info-text-visible focused)}
        info])

     (when (some? title)
       [:span {:id title-id :hidden true} title])

     (when ^boolean selected
       [:> icon*
        {:icon-id i/tick
         :size "s"
         :class (stl/css :option-check)
         :aria-hidden (when ^boolean label true)}])]))
