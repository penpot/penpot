;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.missing-fonts-modal
  (:require-macros [app.main.style :as stl])
  (:require
   [app.main.data.fonts :as df]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.fix-deleted-fonts :as fdf]
   [app.main.store :as st]
   [app.main.ui.components.missing-fonts :as mfs]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

#_{:clojure-lsp/ignore [:clojure-lsp/unused-public-var]}
(mf/defc missing-fonts-modal*
  "The fonts that the open file uses and are not available. The fonts the
  user keeps missing are not asked about again for this file until they log
  out."
  {::mf/register modal/components
   ::mf/register-as :missing-fonts}
  ;; The modal wrapper passes the props map without camelCasing its keys,
  ;; so every prop of this component must be a one-word name.
  [{:keys [fonts file]}]
  (let [team-id (:current-team-id @st/state)
        state   (mfs/use-missing-fonts fonts team-id)
        adding? (:adding? state)

        on-close
        (mf/use-fn #(st/emit! (modal/hide)))

        on-continue
        (mf/use-fn
         (mf/deps state file)
         (fn []
           (df/dismiss-fonts! [file] (mfs/kept-font-ids state))
           (st/emit! (fdf/fix-missing-fonts file (:replacements state))
                     (modal/hide))))]

    [:div {:class (stl/css :modal-overlay)}
     [:div {:class (stl/css :modal-dialog)
            :role "dialog"
            :aria-modal true
            :aria-labelledby "missing-fonts-title"}
      [:> icon-button* {:class (stl/css :modal-close)
                        :variant "ghost"
                        :icon i/close
                        :aria-label (tr "labels.close")
                        :on-click on-close}]
      [:> heading* {:id "missing-fonts-title"
                    :level 2
                    :typography t/title-medium
                    :class (stl/css :modal-title)}
       (tr "workspace.missing-fonts.title")]
      [:> text* {:as "p" :typography t/body-large}
       (tr "workspace.missing-fonts.message")]
      [:> mfs/missing-fonts-table* {:state state}]
      [:footer {:class (stl/css :modal-footer)}
       [:> button* {:variant "primary"
                    :disabled adding?
                    :on-click on-continue}
        (tr "dashboard.import.missing-fonts.continue")]]]]))
