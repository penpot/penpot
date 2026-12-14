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
   [app.kitchen.core :as kitchen]
   [app.kitchen.installed :as installed]
   [app.main.data.profile :as du]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defn- get-user-experiments
  [state]
  (dm/get-in state [:profile :props :experiments]))

(defn get-active-experiments
  "Returns a map from experiment id to variant id with the installed
  experiments the user turned on."
  [state]
  (kitchen/get-active-experiments installed/experiments
                                  (get-user-experiments state)))

(defn- persist-user-experiments
  [state f]
  (rx/of (du/update-profile-props
          {:experiments (f (get-user-experiments state))})))

(defn enable-experiment
  [id]
  (ptk/reify ::enable-experiment
    ptk/WatchEvent
    (watch [_ state _]
      (persist-user-experiments state #(kitchen/enable % id)))))

(defn disable-experiment
  [id]
  (ptk/reify ::disable-experiment
    ptk/WatchEvent
    (watch [_ state _]
      (persist-user-experiments state #(kitchen/disable % id)))))

(defn select-experiment-variant
  [id variant]
  (ptk/reify ::select-experiment-variant
    ptk/WatchEvent
    (watch [_ state _]
      (persist-user-experiments state #(kitchen/select-variant % id variant)))))
