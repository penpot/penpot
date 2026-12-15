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
   [app.main.data.workspace :as-alias dw]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

;; ---- Names

(defn get-experiment-name
  "Returns the name of the experiment `id`: from this build, also when
  the build left it out, or else its id."
  [id]
  (or (:name (kitchen/get-experiment installed/experiments id))
      (:name (kitchen/get-experiment installed/left-out id))
      (name id)))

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
  "Shows the dialog that says the file `file-id` can't open because of
  the experiments in `states`. `editor` tells whether the user can edit
  the file."
  [team-id file-id states editor]
  (modal/show :kitchen-blocked-file
              {:team team-id
               :file file-id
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

;; ---- Removing experiments from a file

(defn fetch-file-status
  "Fetches the instance's Kitchen status with what the file `file-id`
  requires and excludes, and calls `on-success` with it."
  [file-id on-success]
  (ptk/reify ::fetch-file-status
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :get-kitchen-status {:file-id file-id})
           (rx/tap on-success)
           (rx/ignore)))))

(defn remove-file-experiments
  "Removes the experiments `ids` from the file `file-id`, with those
  that require them. With `exclude` false, the file doesn't keep them
  out: for experiments the registry dropped. Calls `on-success` with
  the result. The backend makes every session that has the file loaded
  reload it."
  [file-id ids & {:keys [exclude on-success on-error] :or {exclude true}}]
  (ptk/reify ::remove-file-experiments
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :remove-file-experiments (cond-> {:file-id file-id :ids (set ids)}
                                               (not exclude)
                                               (assoc :exclude false)))
           (rx/tap #(when (fn? on-success) (on-success %)))
           (rx/ignore)
           (rx/catch (fn [cause]
                       (if (fn? on-error)
                         (do (on-error cause) (rx/empty))
                         (rx/throw cause))))))))

(defn include-file-experiment
  "Lifts the exclusion of the experiment `id` in the file `file-id`."
  [file-id id & {:keys [on-success]}]
  (ptk/reify ::include-file-experiment
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :include-file-experiment {:file-id file-id :id id})
           (rx/tap #(when (fn? on-success) (on-success %)))
           (rx/ignore)))))

(defn remove-blocking-experiments
  "From the dialog of a file that can't open: removes the experiments
  `ids` from the open file and loads it again."
  [file-id ids]
  (ptk/reify ::remove-blocking-experiments
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :remove-file-experiments {:file-id file-id :ids (set ids)})
           (rx/mapcat (fn [_]
                        (rx/of (modal/hide)
                               (ptk/event ::dw/reload-current-file))))))))

