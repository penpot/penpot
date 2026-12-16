;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.settings.experiments
  "Kitchen activation panel: the user turns installed experiments on
  or off and picks their variant (see `app.main.ui.kitchen.experiment-list`)."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.kitchen.experiment-list :refer [experiment-list*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private ref:disabled
  (l/derived #(dm/get-in % [:kitchen :status :disabled]) st/state))

(mf/defc experiments-page*
  []
  (let [profile  (mf/deref refs/profile)
        user     (-> profile :props :experiments)
        disabled (mf/deref ref:disabled)]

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

      [:> experiment-list* {:class (stl/css :experiment-list)
                            :user user
                            :disabled disabled}]]]))
