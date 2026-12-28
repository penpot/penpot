;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.components.copy-button
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.main.data.clipboard :as dclp]
   [app.main.data.event :as-alias ev]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.timers :as tm]
   [rumext.v2 :as mf]))

(mf/defc copy-button*
  [{:keys [data on-copied children class aria-label]}]
  (let [active*  (mf/use-state false)
        active?  (deref active*)
        pending* (mf/use-ref false)

        class   (dm/str class " "
                        (stl/css-case
                         :copy-button  (not (some? children))
                         :copy-wrapper (some? children)))

        on-click
        (mf/use-fn
         (mf/deps data on-copied)
         (fn [event]
           (when-not (or (dom/get-boolean-data event "active")
                         (mf/ref-val pending*))
             ;; The write is started before the guard is set, so a
             ;; synchronous throw cannot leave the button blocked.
             (let [copy (dclp/copy-text
                         (if (fn? data) (data) data)
                         (fn []
                           (reset! active* true)
                           (tm/schedule 1000 #(reset! active* false))
                           (when (fn? on-copied) (on-copied))))]
               (mf/set-ref-val! pending* true)
               (.finally copy #(mf/set-ref-val! pending* false))))))]

    [:button {:class class
              :aria-label (or aria-label (tr "labels.copy"))
              :data-active (dm/str active?)
              :on-click on-click}
     children
     [:span {:class (stl/css :icon-btn)}
      [:> icon* {:icon-id (if active? i/tick i/clipboard)
                 :size "s"
                 :class (stl/css :icon)}]]]))
