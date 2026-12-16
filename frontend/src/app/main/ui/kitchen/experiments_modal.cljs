;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.kitchen.experiments-modal
  "The user's experiments, from inside a file: turning one on or off
  takes effect in the open file at once."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.main.data.modal :as modal]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.kitchen.experiment-list :refer [experiment-list*]]
   [app.util.i18n :refer [tr]]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private ref:disabled
  (l/derived #(dm/get-in % [:kitchen :status :disabled]) st/state))

(def ^:private ref:file-kitchen
  (l/derived #(dm/get-in % [:files (:current-file-id %) :kitchen]) st/state))

(mf/defc experiments-modal*
  {::mf/register modal/components
   ::mf/register-as :kitchen/experiments}
  []
  (let [profile  (mf/deref refs/profile)
        user     (-> profile :props :experiments)
        disabled (mf/deref ref:disabled)
        file     (mf/deref ref:file-kitchen)]
    [:div {:class (stl/css :modal-overlay)}
     [:div {:class (stl/css :modal-container)
            :role "dialog"
            :aria-labelledby "kitchen-experiments-title"
            :data-testid "kitchen-experiments-modal"}
      [:div {:class (stl/css :modal-header)}
       [:> heading* {:level 2
                     :typography t/headline-medium
                     :class (stl/css :modal-title)
                     :id "kitchen-experiments-title"}
        (tr "labels.experiments")]
       [:> icon-button* {:variant "ghost"
                         :aria-label (tr "labels.close")
                         :icon i/close
                         :on-click modal/hide!}]]
      [:> text* {:as "p"
                 :typography t/body-medium
                 :class (stl/css :modal-description)}
       (tr "settings.experiments.description")]
      [:div {:class (stl/css :modal-content)}
       [:> experiment-list* {:user user
                             :disabled disabled
                             :file file}]]]]))
