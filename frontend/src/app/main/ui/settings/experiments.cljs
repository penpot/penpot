;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.settings.experiments
  "Kitchen activation panel: the user turns installed experiments on
  or off and picks their variant. Turning one on turns on what it
  requires; one that is incompatible with an experiment the user has
  on can't be turned on, nor one the kill switch turns off, with what
  requires it."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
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
   [cuerdas.core :as str]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private ref:disabled
  (l/derived #(dm/get-in % [:kitchen :status :disabled]) st/state))

(defn- get-names
  [ids]
  (->> ids
       (keep #(:name (kitchen/get-experiment installed/experiments %)))
       (str/join ", ")))

(mf/defc experiment*
  {::mf/private true}
  [{:keys [experiment variant blockers turned-off]}]
  (let [id       (:id experiment)
        variants (:variants experiment)
        enabled  (some? variant)
        off      (seq turned-off)
        blocked  (and (not enabled) (seq blockers))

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
       (:description experiment)]
      (when-let [requires (seq (:requires experiment))]
        [:> text* {:as "p"
                   :typography t/body-small
                   :class (stl/css :experiment-note)
                   :data-testid "experiment-requires"}
         (tr "settings.experiments.requires" (get-names requires))])
      (when blocked
        [:> text* {:as "p"
                   :typography t/body-small
                   :class (stl/css :experiment-note)
                   :data-testid "experiment-blockers"}
         (tr "settings.experiments.blocked" (get-names blockers))])
      (when off
        [:> text* {:as "p"
                   :typography t/body-small
                   :class (stl/css :experiment-note)
                   :data-testid "experiment-turned-off"}
         (tr "settings.experiments.turned-off" (get-names turned-off))])]

     [:div {:class (stl/css :experiment-controls)}
      (when (> (count variants) 1)
        [:> select* {:options options
                     :class (stl/css :variant-select)
                     :default-selected (name (or variant (kitchen/get-default-variant experiment)))
                     :disabled (not enabled)
                     :aria-label (tr "settings.experiments.variant")
                     :on-change on-variant-change}])
      ;; The switch keeps its own state: the key remounts it when
      ;; turning another experiment on or off changes this one.
      [:> switch* {:key (if enabled "on" "off")
                   :aria-label (:name experiment)
                   :default-checked enabled
                   :disabled (boolean (or blocked off))
                   :on-change on-toggle}]]]))

(mf/defc experiments-page*
  []
  (let [profile (mf/deref refs/profile)
        user     (-> profile :props :experiments)
        disabled (mf/deref ref:disabled)
        active   (mf/with-memo [user disabled]
                   (kitchen/get-active-experiments installed/experiments {:user user
                                                                          :disabled disabled}))]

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
                          :variant (get active (:id experiment))
                          :blockers (kitchen/get-blockers installed/experiments user (:id experiment))
                          :turned-off (kitchen/get-turned-off installed/experiments disabled (:id experiment))}])]]]))
