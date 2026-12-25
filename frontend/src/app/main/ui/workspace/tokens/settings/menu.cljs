;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.tokens.settings.menu
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.types.file :as ctf]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.tokens.typography :as wtt]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.controls.input :refer [input*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.layout.modal :refer [modal-content* modal-footer*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.keyboard :as k]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(mf/defc token-settings*
  []
  (let [file-data (deref refs/workspace-data)
        base-font-size* (mf/use-state #(ctf/get-base-font-size file-data))
        base-font-size (deref base-font-size*)
        valid?* (mf/use-state true)
        is-valid (deref valid?*)

        is-valid?
        (fn [value]
          (boolean (re-matches #"^\d+(\.\d+)?(px)?$" value)))

        hint-message (if is-valid
                       (str "1rem = " base-font-size)
                       (tr "workspace.tokens.base-font-size.error"))

        on-change-base-font-size
        (mf/use-fn
         (mf/deps base-font-size*)
         (fn [e]
           (let [value (dom/get-target-val e)]
             (reset! valid?* (is-valid? value))
             (when (is-valid? value)
               (let [unit-value (if (str/ends-with? value "px")
                                  value
                                  (str value "px"))]
                 (reset! base-font-size* unit-value))))))

        on-set-font
        (mf/use-fn
         (mf/deps base-font-size)
         (fn []
           (st/emit! (wtt/set-base-font-size base-font-size)
                     (modal/hide))))

        handle-key-down
        (mf/use-fn
         (mf/deps base-font-size is-valid)
         (fn [e]
           (when (and (k/enter? e) is-valid)
             (on-set-font))))]

    [:*
     [:> modal-content* {:class (stl/css :settings-modal-content)}
      [:div {:class (stl/css :settings-modal-subtitle-wrapper)}
       [:> text* {:as "span" :typography t/body-large :class (stl/css :settings-subtitle)}
        (tr "workspace.tokens.base-font-size")]]
      [:> text* {:as "span" :typography t/body-medium :class (stl/css :settings-modal-description)}
       (tr "workspace.tokens.setting-description")]

      [:> input* {:type "text"
                  :placeholder "16"
                  :default-value base-font-size
                  :hint-message hint-message
                  :hint-type (if is-valid "hint" "error")
                  :on-key-down handle-key-down
                  :on-change on-change-base-font-size}]]

     [:> modal-footer* {}
      [:> button* {:on-click modal/hide!
                   :type "button"
                   :variant "secondary"}
       (tr "labels.cancel")]
      [:> button* {:on-click on-set-font
                   :type "button"
                   :disabled (not is-valid)
                   :variant "primary"}
       (tr "labels.save")]]]))
