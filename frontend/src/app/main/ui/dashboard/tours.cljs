;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.dashboard.tours
  "The guided tour over the dashboard. The card and its engine belong to the
  workspace module, which is downloaded only when a tour has something to
  show here"
  (:require
   [app.common.data.macros :as dm]
   [app.common.logging :as log]
   [app.main.data.tours :as dt]
   [app.main.store :as st]
   [app.util.modules :as mod]
   [beicon.v2.core :as rx]
   [okulary.core :as l]
   [promesa.core :as p]
   [rumext.v2 :as mf]))

(mf/defc no-card*
  "Stands for the card when its module cannot be loaded: the dashboard works
  without it"
  {::mf/private true}
  []
  nil)

(def ^:private tour-card*
  (mf/lazy
   (fn []
     (-> (mod/load 'app.main.ui.workspace.tours/dashboard-card*)
         (p/catch (fn [cause]
                    (log/wrn :hint "unable to load the guided tour" :cause cause)
                    #js {:default no-card*}))))))

(defn- make-running-id-ref
  [open-id]
  (l/derived (fn [state]
               (let [tour (:tour state)]
                 (when (some? (dt/get-place tour open-id))
                   (dt/get-home-id tour))))
             st/state))

(defn- use-tour-id
  "Id of the practice file of the tour that has something to show on the
  dashboard of the team, or nil. The browser storage tells of a tour that
  waits to be resumed, and of what other tabs do; the state, of one that is
  over and still shows its last card"
  [team-id]
  (let [open-id        (mf/with-memo [team-id]
                         (dt/get-dashboard-id team-id))
        running-id-ref (mf/with-memo [open-id]
                         (make-running-id-ref open-id))
        running-id     (mf/deref running-id-ref)
        stored-id*     (mf/use-state nil)]
    (mf/with-effect [open-id running-id]
      (let [look (fn [_]
                   (reset! stored-id* (dt/get-home-id (dt/get-stored-tour open-id))))
            sub  (->> (dt/watch-stored-tour)
                      (rx/subs! look))]
        (look nil)
        #(rx/dispose! sub)))

    (or running-id (deref stored-id*))))

(mf/defc dashboard-tour*
  "Shows the running tour while it has something to show on the dashboard of
  the team, and ends it when the reader deletes its practice file there"
  [{:keys [team-id]}]
  (let [id (use-tour-id team-id)]
    (mf/with-effect []
      (st/emit! (dt/watch-practice-file)))

    (when (some? id)
      [:? {}
       ;; The key resumes the tour that replaces another one
       [:> tour-card* {:key (dm/str id)
                       :team-id team-id}]])))
