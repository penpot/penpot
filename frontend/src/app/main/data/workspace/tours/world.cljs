;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.tours.world
  "What a guided tour can see of the workspace: the map its predicates
  read, and total helpers over it."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.types.stroke :as cts]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as-alias modal]))

(defn get-world
  "The parts of `state` a tour looks at. The objects are those of the page
  of the open place, so its ticks survive a visit to another page. The
  dashboard has none, nor any file: what the state still holds of the last
  one does not count. `observe`, the `:observe` of the tour or nil, reads
  whatever else the tour needs."
  ([state]
   (get-world state nil))
  ([state observe]
   (let [tour    (:tour state)
         in-file (not= :dashboard (:place tour))
         local   (:workspace-local state)
         place   (get (:places tour) (:place tour))
         file-id (when in-file
                   (or (:file-id place) (:current-file-id state)))
         page-id (or (:page-id place) (:current-page-id state))]
     {:tour          tour
      :place         (:place tour)
      ;; Id of the file of each known place, so that a tour can name a file
      ;; other than the open one.
      :places        (update-vals (:places tour) :file-id)
      :file          (select-keys (dsh/lookup-file state file-id)
                                  [:id :name :is-shared])
      :roles         (:roles tour)
      :objects       (if in-file
                       (dsh/lookup-page-objects state file-id page-id)
                       {})
      :selected      (:selected local)
      :layout        (:workspace-layout state)
      :local         local
      :modal         (dm/get-in state [::modal/modal :type])
      :observed      (when (some? observe) (observe state))
      :tokens-lib    (when in-file (dsh/lookup-tokens-lib state))
      :tokens-status (when in-file (dsh/lookup-tokens-status state))})))

(defn get-shape
  "The shape that plays `role`, or nil when it is gone."
  [world role]
  (when-let [id (dm/get-in world [:roles role])]
    (get (:objects world) id)))

(defn selected?
  "True when the shape that plays `role` is the one selected shape."
  [world role]
  (let [id       (dm/get-in world [:roles role])
        selected (:selected world)]
    (and (some? id)
         (= 1 (count selected))
         (contains? selected id))))

(defn modal-open?
  "True when the open modal dialog is the one of `type`."
  [world type]
  (= type (:modal world)))

(defn side-widths
  "The width of each side of the first visible stroke, zeros without one."
  [shape]
  (let [stroke (d/seek (complement :hidden) (:strokes shape))
        width  (fn [attr] (d/nilv (cts/side-width stroke attr) 0))]
    {:top    (width :stroke-width-top)
     :right  (width :stroke-width-right)
     :bottom (width :stroke-width-bottom)
     :left   (width :stroke-width-left)}))
