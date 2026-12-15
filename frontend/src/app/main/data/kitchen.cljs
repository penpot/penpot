;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.kitchen
  "Kitchen experiments the user turns on or off, stored in the profile
  props under `:experiments`; the instance's Kitchen status (the kill
  switch and the experiments the registry dropped), under
  `[:kitchen :status]`; and the check that keeps a file from opening
  when an experiment it requires can't run."
  (:require
   [app.common.data.macros :as dm]
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.common.logging :as log]
   [app.main.data.modal :as modal]
   [app.main.data.profile :as du]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

;; ---- Instance status

(def ^:private empty-status
  {:disabled #{} :removed #{}})

(defn get-status
  "Returns the instance's Kitchen status, once fetched."
  [state]
  (dm/get-in state [:kitchen :status]))

(defn status-fetched
  [status]
  (ptk/reify ::status-fetched
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:kitchen :status] status))))

(defn get-status-s
  "Returns a stream with the instance's Kitchen status: the one in
  `state`, or else the backend's. A failed request counts as nothing
  disabled or removed."
  [state]
  (if-let [status (get-status state)]
    (rx/of status)
    (->> (rp/cmd! :get-kitchen-status {})
         (rx/catch (fn [cause]
                     (log/warn :hint "unable to fetch the kitchen status" :cause cause)
                     (rx/of empty-status))))))

(defn fetch-status
  []
  (ptk/reify ::fetch-status
    ptk/WatchEvent
    (watch [_ state _]
      (->> (get-status-s state)
           (rx/map status-fetched)))))

;; ---- Opening a file

(defn get-file-states
  "Returns the state of each experiment `file` requires, as
  `app.common.kitchen/get-file-states` does, with the instance
  `status`."
  [file status]
  (kitchen/get-file-states installed/experiments installed/registered
                           (:kitchen file)
                           (:disabled status)
                           (:removed status)))

(defn show-blocked-file
  "Shows the dialog that says the file can't open because of the
  experiments in `states`. `editor` tells whether the user can edit
  the file."
  [team-id states editor]
  (modal/show :kitchen-blocked-file
              {:team team-id
               :states states
               :editor editor}))

(defn- get-user-experiments
  [state]
  (dm/get-in state [:profile :props :experiments]))

(defn get-active-experiments
  "Returns a map from experiment id to variant id with the installed
  experiments the user turned on and those the open file requires."
  [state]
  (kitchen/get-active-experiments installed/experiments
                                  {:user (get-user-experiments state)
                                   :file (dm/get-in state [:files (:current-file-id state) :kitchen])
                                   :disabled (:disabled (get-status state))}))

(defn file-kitchen-changed
  "Stores the new Kitchen data of the file `file-id`."
  [file-id kitchen]
  (ptk/reify ::file-kitchen-changed
    ptk/UpdateEvent
    (update [_ state]
      (if (contains? (:files state) file-id)
        (update-in state [:files file-id] assoc :kitchen kitchen)
        state))))

(defn- persist-user-experiments
  [state f]
  (rx/of (du/update-profile-props
          {:experiments (f (get-user-experiments state))})))

(defn enable-experiment
  "Turns the experiment `id` on for the user, with what it requires.
  Does nothing when one of the user's experiments blocks it."
  [id]
  (ptk/reify ::enable-experiment
    ptk/WatchEvent
    (watch [_ state _]
      (persist-user-experiments state #(kitchen/enable installed/experiments % id)))))

(defn disable-experiment
  "Turns the experiment `id` off for the user, with what requires it."
  [id]
  (ptk/reify ::disable-experiment
    ptk/WatchEvent
    (watch [_ state _]
      (persist-user-experiments state #(kitchen/disable installed/experiments % id)))))

(defn select-experiment-variant
  [id variant]
  (ptk/reify ::select-experiment-variant
    ptk/WatchEvent
    (watch [_ state _]
      (persist-user-experiments state #(kitchen/select-variant installed/experiments % id variant)))))
