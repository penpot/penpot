;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.runtime.scene
  (:require
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.runtime.camera :as camera]
   [benches.render-wasm.runtime.commands :refer [defcommand] :include-macros true]))

(defn build
  "Builds the declared scene snapshot from a collected case's parameters and seed."
  [{:keys [build]} {:keys [params scene-seed]}]
  (build (assoc params :seed scene-seed)))

(defn- get-reset-shapes
  [objects baseline preview]
  (when-not (= (count objects) (count baseline))
    (throw (ex-info "Scene reset requires the declared shapes" {:type ::changed-hierarchy})))
  (let [previewed (into #{} (map first) preview)
        hierarchy [:type :parent-id :frame-id :shapes]]
    (reduce-kv
     (fn [shapes id shape]
       (let [current (get objects id)]
         (if (and (= shape current) (not (contains? previewed id)))
           shapes
           (do
             (when-not (= (select-keys shape hierarchy) (select-keys current hierarchy))
               (throw (ex-info "Scene reset requires the declared shape hierarchy"
                               {:type ::changed-hierarchy :id id})))
             (conj shapes shape)))))
     []
     baseline)))

(defcommand reset
  "Restores the declared geometry and view through Full on the same renderer.

  Accepts a case context or its Promise after modifier edits. Clears the
  preview, leaves modifier mode and returns a Promise of the context with
  the rebuilt scene, declared view and default snapping. Requires the
  declared shape IDs and hierarchy."
  {:measured-variant false}
  [{:keys [case scene hooks modifier-update] :as rtx}]
  {:pre [(fn? (:modifier-end hooks))
         (fn? (:set-base-geometry hooks))]}
  (let [declaration (decl/registered-scene (:scene case))
        baseline    (build declaration case)
        shapes      (get-reset-shapes (:objects scene) (:objects baseline) (:preview modifier-update))]
    ((:modifier-end hooks))
    ((:set-base-geometry hooks) shapes)
    (camera/restore (-> rtx
                        (assoc :scene baseline)
                        (dissoc :modifier-update :snap-pixel :snap-ignore-axis))
                    (:view case))))
