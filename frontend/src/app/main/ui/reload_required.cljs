;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.reload-required
  (:require-macros [app.main.style :as stl])
  (:require
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.typography :as typography]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(mf/defc reload-required*
  []
  (let [dialog-ref (mf/use-ref nil)]
    (mf/with-effect []
      (let [^js dialog (mf/ref-val dialog-ref)]
        (.showModal dialog)
        #(.close dialog)))

    [:dialog {:ref dialog-ref
              :class (stl/css :dialog)
              :role "alertdialog"
              :aria-labelledby "reload-required-title"
              :aria-describedby "reload-required-message"
              :on-cancel dom/prevent-default}
     [:> heading* {:id "reload-required-title"
                   :level 2
                   :typography typography/title-medium}
      (tr "workspace.reload-required.title")]
     [:> text* {:id "reload-required-message"
                :as "p"
                :typography typography/body-large}
      (tr "workspace.reload-required.message")]
     [:> button* {:variant "primary"
                  :on-click (fn [] (dom/reload-current-window))}
      (tr "labels.reload-page")]]))
