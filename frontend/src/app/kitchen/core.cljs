;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen.core
  "Kitchen runtime switch: which installed experiments are on for the
  user, and with which variant.

  `installed` is the list of experiment manifests in build order (see
  `app.kitchen.installed`). `user-experiments` is the `:experiments`
  map of the profile props: experiment id to `{:variant <id>}`, where
  a missing variant means the default one."
  (:require
   [app.common.data :as d]))

(defn get-experiment
  "Returns the manifest of the installed experiment `id`, or nil."
  [installed id]
  (d/seek #(= id (:id %)) installed))

(defn get-default-variant
  "Returns the id of the experiment's default variant: the first one."
  [experiment]
  (-> experiment :variants first :id))

(defn- resolve-variant
  [experiment variant]
  (if (some #(= variant (:id %)) (:variants experiment))
    variant
    (get-default-variant experiment)))

(defn get-active-experiments
  "Returns a map from experiment id to variant id with the installed
  experiments the user turned on. Entries for experiments that are not
  installed are ignored; a missing or unknown variant resolves to the
  default one."
  [installed user-experiments]
  (reduce (fn [result experiment]
            (let [id (:id experiment)]
              (if-let [entry (get user-experiments id)]
                (assoc result id (resolve-variant experiment (:variant entry)))
                result)))
          {}
          installed))

(defn enable
  "Turns the experiment `id` on, keeping its variant if it was on."
  [user-experiments id]
  (update user-experiments id #(or % {})))

(defn disable
  "Turns the experiment `id` off."
  [user-experiments id]
  (dissoc user-experiments id))

(defn select-variant
  "Turns the experiment `id` on with the given variant."
  [user-experiments id variant]
  (assoc user-experiments id {:variant variant}))
