;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.kitchen
  "Kitchen experiments the user turns on or off, stored in the profile
  props under `:experiments`."
  (:require
   [app.common.data.macros :as dm]
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.main.data.profile :as du]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defn- get-user-experiments
  [state]
  (dm/get-in state [:profile :props :experiments]))

(defn get-active-experiments
  "Returns a map from experiment id to variant id with the installed
  experiments the user turned on and those the open file requires."
  [state]
  (kitchen/get-active-experiments installed/experiments
                                  {:user (get-user-experiments state)
                                   :file (dm/get-in state [:files (:current-file-id state) :kitchen])}))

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
