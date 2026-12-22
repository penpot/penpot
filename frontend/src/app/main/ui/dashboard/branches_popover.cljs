;; This Source Code Form is subject to the terms of the Mozilla Public
;; License v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.ui.dashboard.branches-popover
  "Dashboard file-card popover that lists a file and its branches and
  opens the one picked. Branches are created from inside the file."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.branches :as dwb]
   [app.main.store :as st]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.layout.popover :refer [popover*]]
   [app.main.ui.ds.product.branch-row :refer [branch-row*]]
   [app.main.ui.ds.product.branch-status :refer [branch-status*]]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private dashboard-branches
  (l/derived :dashboard-branches st/state))

(mf/defc branches-popover*
  [{:keys [file n]}]
  (let [show*    (mf/use-state false)
        show?    (deref show*)
        listing  (mf/deref dashboard-branches)
        ;; the list is shared by every card: show only the rows of this
        ;; card's file, never a list another popover loaded
        branches (when (= (:id file) (:file-id listing))
                   (:data listing))

        on-toggle
        (mf/use-fn
         (mf/deps file show?)
         (fn [event]
           (dom/stop-propagation event)
           (when-not show?
             ;; clear the previous file's list before fetching so the
             ;; popover never flashes another card's branches
             (st/emit! (dwb/load-file-branches (:id file))))
           (reset! show* (not show?))))

        on-close (mf/use-fn #(reset! show* false))

        on-open-branch
        (mf/use-fn
         (fn [event]
           (dom/stop-propagation event)
           (let [bid (-> event dom/get-current-target (dom/get-data "branch") uuid/parse)]
             (st/emit! (dwb/open-branch bid)))))]

    [:div {:class (stl/css :branches-popover-wrap)
           :on-click (fn [e] (dom/stop-propagation e))}
     [:div {:class (stl/css :branches-badge)
            :role "button"
            :aria-label (tr "dashboard.branches-badge" (i18n/c n))
            :on-click on-toggle}
      [:> i/icon* {:icon-id i/git-branch :size "s"}]
      [:span (dm/str n)]]

     ;; a switcher only: branches are created from inside the file
     [:> popover* {:is-open show? :on-close on-close}
      [:div {:class (stl/css :branches-popover)
             :role "dialog"
             :aria-label (tr "dashboard.branches-badge" (i18n/c n))}
       [:> branch-row* {:label (tr "workspace.branches.main")
                        :is-main true
                        :data-branch (dm/str (:id file))
                        :on-click on-open-branch}
        (tr "workspace.branches.main-subtitle")]
       [:div {:class (stl/css :branches-popover-section)}
        [:span (tr "workspace.branches.menu")]
        [:span (dm/str (count branches))]]
       [:ul {:class (stl/css :branches-popover-list)}
        (for [b branches]
          [:li {:key (dm/str (:id b))}
           [:> branch-row* {:label (:name b)
                            :data-branch (dm/str (:branch-file-id b))
                            :on-click on-open-branch}
            ;; an archived branch has no live comparison to show
            (if (= "archived" (:status b))
              (tr "workspace.branches.archived")
              [:> branch-status* {:ahead (:ahead b)
                                  :behind (:behind b)
                                  :conflicts (:conflicts b)
                                  :has-error (boolean (or (:diff-error b) (nil? (:ahead b))))}])]])]]]]))
