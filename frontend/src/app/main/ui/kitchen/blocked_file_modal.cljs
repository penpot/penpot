;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.kitchen.blocked-file-modal
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.main.data.kitchen :as dkit]
   [app.main.data.modal :as modal]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(defn- get-name
  "The experiment's name when this build has it, else its id."
  [id]
  (or (:name (kitchen/get-experiment installed/experiments id))
      (name id)))

(defn- state-message
  [{:keys [id state]}]
  (let [experiment (get-name id)]
    (case state
      :broken   (tr "kitchen.blocked-file.broken" experiment)
      :disabled (tr "kitchen.blocked-file.disabled" experiment)
      (tr "kitchen.blocked-file.unknown" experiment))))

#_{:clojure-lsp/ignore [:clojure-lsp/unused-public-var]}
(mf/defc blocked-file-modal*
  "Says that the file can't open because experiments it requires can't
  run here: left out of the build, turned off by the kill switch, or
  unknown to the instance. An editor can remove them from the file,
  which deletes their data, or leave the file as it is. Without `team`
  (a share-link visitor in the viewer) it has no action."
  {::mf/register modal/components
   ::mf/register-as :kitchen-blocked-file}
  ;; The modal wrapper passes the props map without camelCasing its keys,
  ;; so every prop of this component must be a one-word name.
  [{:keys [team file states editor]}]
  (let [removing* (mf/use-state false)
        removing  (deref removing*)

        on-leave
        (mf/use-fn
         (mf/deps team)
         (fn []
           (st/emit! (modal/hide)
                     (rt/nav :dashboard-recent {:team-id team}))))

        on-remove
        (mf/use-fn
         (mf/deps file states)
         (fn []
           (reset! removing* true)
           (st/emit! (dkit/remove-blocking-experiments file (map :id states)))))]
    [:div {:class (stl/css :modal-overlay)}
     [:div {:class (stl/css :modal-dialog)
            :role "alertdialog"
            :aria-modal true
            :aria-labelledby "kitchen-blocked-file-title"}
      [:> heading* {:id "kitchen-blocked-file-title"
                    :level 2
                    :typography t/title-medium
                    :class (stl/css :modal-title)}
       (tr "kitchen.blocked-file.title")]
      [:> text* {:as "p" :typography t/body-large}
       (tr "kitchen.blocked-file.message")]
      [:ul {:class (stl/css :experiments)}
       (for [{:keys [id] :as item} states]
         [:li {:key (name id)}
          [:> text* {:as "span" :typography t/body-medium}
           (state-message item)]])]
      (when editor
        [:> text* {:as "p" :typography t/body-large}
         (tr "kitchen.blocked-file.choice")])
      ;; Share-link visitors have no dashboard to go back to
      (when team
        [:footer {:class (stl/css :modal-footer)}
         (when editor
           [:> button* {:on-click on-remove
                        :disabled removing
                        :variant "destructive"}
            (tr "kitchen.blocked-file.remove")])
         [:> button* {:on-click on-leave
                      :variant "primary"}
          (tr "kitchen.blocked-file.leave")]])]]))
