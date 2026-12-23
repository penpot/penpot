
;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar.options.menus.variants-help-modal
  (:require-macros [app.main.style :as stl])
  (:require
   [app.main.data.modal :as modal]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.layout.modal :refer [modal-header* modal-content* modal-footer*]]
   [app.main.ui.modal :refer [dialog*]]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(mf/defc variants-help-modal
  {::mf/register modal/components
   ::mf/register-as :variants-help-modal}
  []
  (let [on-close (mf/use-fn #(modal/hide!))]
    [:> dialog* {:size "xlarge"
                 :is-dismissable true
                 :on-close on-close
                 :on-enter on-close}
     [:> modal-header* {:title (tr "workspace.options.component.variants-help-modal.title")}]

     [:> modal-content* {:class (stl/css :modal-content)}

      [:div {:class (stl/css :help-content)}

       [:> text* {:typography t/body-large}
        (tr "workspace.options.component.variants-help-modal.intro")]

       [:ul {:class (stl/css :rule-list)}
        [:li {:class (stl/css :rule-item)}
         [:div {:class (stl/css :rule-item-icon)}
          [:> icon* {:icon-id i/text-mixed
                     :size "m"
                     :aria-hidden true}]]

         [:div {:class (stl/css :rule-item-text)}
          [:> text* {:as "span"
                     :typography t/body-large
                     :class (stl/css :rule-item-highlight)}
           (tr "workspace.options.component.variants-help-modal.rule1")]]]
        [:li {:class (stl/css :rule-item)}
         [:div {:class (stl/css :rule-item-icon)}
          [:> icon* {:icon-id i/img
                     :size "m"
                     :aria-hidden true}]]

         [:> text* {:typography t/body-large
                    :class (stl/css :rule-item-text)}
          [:span {:class (stl/css :rule-item-highlight)} (tr "workspace.options.component.variants-help-modal.rule2")]
          (tr "workspace.options.component.variants-help-modal.rule2.detail")]]

        [:li {:class (stl/css :rule-item)}
         [:div {:class (stl/css :rule-item-icon)}
          [:> icon* {:icon-id i/folder
                     :size "m"
                     :aria-hidden true}]]

         [:> text* {:class (stl/css :rule-item-text)
                    :typography t/body-large}
          [:span {:class (stl/css :rule-item-highlight)} (tr "workspace.options.component.variants-help-modal.rule3")]
          (tr "workspace.options.component.variants-help-modal.rule3.detail")]]]

       [:> text* {:typography t/body-large
                  :class (stl/css :help-content-text)}
        (tr "workspace.options.component.variants-help-modal.outro")]]

      [:div {:class (stl/css :help-image)}
       [:img {:class (stl/css :help-image-picture)
              :src "images/help-variant-connection.png"
              :alt ""}]]]

     [:> modal-footer* {}
      [:> button* {:variant "primary"
                   :type "button"
                   :on-click on-close}
       (tr "ds.confirm-ok")]]]))
