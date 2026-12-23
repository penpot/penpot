;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.motions
  "Edit the motions of the layers, from the prototype sidebar."
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.types.shape.motion :as ctsm]
   [app.main.data.event :as ev]
   [app.main.data.workspace.shapes :as dwsh]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defn add-motion
  [shape-id trigger]
  (ptk/reify ::add-motion
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwsh/update-shapes [shape-id]
                                 #(update % :motions ctsm/add-motion (ctsm/default-motion trigger shape-id)))
             (ev/event {::ev/name "add-prototype-motion"
                        :trigger trigger})))))

(defn add-preset
  "Add the same effect to each one of the layers, as only one change."
  [shape-ids preset-id]
  (ptk/reify ::add-preset
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwsh/update-shapes shape-ids
                                 (fn [{:keys [id motions] :as shape} objects]
                                   (if (and (< (count motions) ctsm/max-motions)
                                            (ctsm/can-have-preset? preset-id shape))
                                     (let [text-ids (filter #(cfh/text-shape? objects %)
                                                            (cfh/get-children-ids objects id))]
                                       (update shape :motions ctsm/add-motion
                                               (ctsm/preset-motion preset-id id text-ids)))
                                     shape))
                                 {:with-objects? true})
             (ev/event {::ev/name "add-prototype-motion"
                        :preset preset-id})))))

(defn remove-motion
  [shape-id motion-id]
  (ptk/reify ::remove-motion
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwsh/update-shapes [shape-id]
                                 #(ctsm/update-motions % ctsm/remove-motion motion-id))))))

(defn update-motion
  [shape-id motion-id update-fn]
  (ptk/reify ::update-motion
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwsh/update-shapes [shape-id]
                                 #(ctsm/update-motions % ctsm/update-motion motion-id update-fn))))))

(defn move-motion
  "Move the motion some positions down, or up if they are negative."
  [shape-id motion-id positions]
  (ptk/reify ::move-motion
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwsh/update-shapes [shape-id]
                                 #(ctsm/update-motions % ctsm/move-motion motion-id positions))))))
