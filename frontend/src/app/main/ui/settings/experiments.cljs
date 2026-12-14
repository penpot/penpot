;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.settings.experiments
  "Kitchen activation panel: the user turns installed experiments on
  or off and picks their variant."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.kitchen.core :as kitchen]
   [app.kitchen.installed :as installed]
   [app.main.data.kitchen :as dk]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.main.ui.ds.controls.switch :refer [switch*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(mf/defc experiment*
  {::mf/private true}
  [{:keys [experiment variant]}]
  (let [id       (:id experiment)
        variants (:variants experiment)
        enabled  (some? variant)

        options
        (mf/with-memo [variants]
          (mapv (fn [variant]
                  {:id (name (:id variant)) :label (:name variant)})
                variants))

        on-toggle
        (mf/use-fn
         (mf/deps id)
         (fn [checked]
           (st/emit! (if checked
                       (dk/enable-experiment id)
                       (dk/disable-experiment id)))))

        on-variant-change
        (mf/use-fn
         (mf/deps id)
         (fn [variant-id]
           (st/emit! (dk/select-experiment-variant id (keyword variant-id)))))]

    [:li {:class (stl/css :experiment)
          :data-testid (str "experiment-" (name id))}
     [:div {:class (stl/css :experiment-info)}
      [:> heading* {:level 3
                    :typography t/headline-small
                    :class (stl/css :experiment-name)}
       (:name experiment)]
      [:> text* {:as "p"
                 :typography t/body-medium
                 :class (stl/css :experiment-description)}
       (:description experiment)]]

     [:div {:class (stl/css :experiment-controls)}
      (when (> (count variants) 1)
        [:> select* {:options options
                     :class (stl/css :variant-select)
                     :default-selected (name (or variant (kitchen/get-default-variant experiment)))
                     :disabled (not enabled)
                     :aria-label (tr "settings.experiments.variant")
                     :on-change on-variant-change}])
      [:> switch* {:aria-label (:name experiment)
                   :default-checked enabled
                   :on-change on-toggle}]]]))

(mf/defc experiments-page*
  []
  (let [profile (mf/deref refs/profile)
        active  (mf/with-memo [profile]
                  (kitchen/get-active-experiments installed/experiments
                                                  (-> profile :props :experiments)))]

    (mf/with-effect []
      (dom/set-html-title (tr "title.settings.experiments")))

    [:section {:class (stl/css :dashboard-settings)
               :aria-labelledby "experiments-section-title"}
     [:div {:class (stl/css :form-container)}
      [:> heading* {:level 2
                    :typography t/title-large
                    :class (stl/css :page-title)
                    :id "experiments-section-title"}
       (tr "labels.experiments")]
      [:> text* {:as "p"
                 :typography t/body-medium
                 :class (stl/css :page-description)}
       (tr "settings.experiments.description")]

      [:ul {:class (stl/css :experiment-list)}
       (for [experiment installed/experiments]
         [:> experiment* {:key (name (:id experiment))
                          :experiment experiment
                          :variant (get active (:id experiment))}])]]]))
