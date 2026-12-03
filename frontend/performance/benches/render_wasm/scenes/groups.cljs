;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.scenes.groups
  (:require
   [app.common.geom.point :as gpt]
   [benches.render-wasm.builder :as sb]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.runtime.camera :as camera]
   [benches.render-wasm.runtime.modifiers :as mod]
   [benches.render-wasm.runtime.render :as render]
   [benches.render-wasm.runtime.scene :as scene]
   [benches.render-wasm.snapshot :as snapshot]))

(decl/defscene :groups
  {:description "Nested groups with a grid of rectangles and a fixed marker"
   :params-schema [:map {:closed true}]}
  [params]
  (sb/scene {:seed (:seed params)
             :root {:x 0 :y 0 :width 1200 :height 400}}
            (sb/group :outer {}
                      (sb/rect {:x 320 :y 144 :width 24 :height 24
                                :fills [{:fill-color "#0000ff"}]})
                      (sb/group :inner {}
                                (doseq [row (range 8)
                                        col (range 8)]
                                  (let [target (and (zero? row) (zero? col))]
                                    (sb/rect (when target :tile)
                                             {:x (+ 576 (* 32 col))
                                              :y (+ 80 (* 32 row))
                                              :width 24
                                              :height 24
                                              :fills [{:fill-color (if target "#ff0000" "#00aa00")}]})))))))

(def ^:private case-opts
  {:params {}
   :view {:scale 1 :x 0 :y 0 :viewport {:width 1200 :height 400 :dpr 1}}
   :context :fresh})

(defn- get-group-anchor
  [scene id]
  (let [{:keys [x y]} (get-in scene [:objects id :selrect])]
    (gpt/point x y)))

(decl/defcase :groups/drag-child
  (assoc case-opts :description "Drags one tile out of the grid with pixel snapping.")
  [rtx]
  (let [tile (snapshot/ref-id (:scene rtx) :tile)]
    (-> rtx
        (mod/set-snap true)
        (mod/sequence
          (mod/drag* tile 12 -479.75 0)
          mod/commit)
        render/to-full)))

(decl/defcase :groups/resize-inner
  (assoc case-opts :description "Widens the inner group.")
  [rtx]
  (let [scene (:scene rtx)
        inner (snapshot/ref-id scene :inner)]
    (-> rtx
        (mod/sequence
          (mod/resize* inner 12 1.125 1 (get-group-anchor scene inner))
          mod/commit)
        render/to-full)))

(decl/defcase :groups/drag-resize-pan-zoom
  (assoc case-opts
         :description "Drags a tile, resizes the inner group, then pans and zooms."
         :context :reuse
         :reset scene/reset)
  [rtx]
  (let [tile  (snapshot/ref-id (:scene rtx) :tile)
        inner (snapshot/ref-id (:scene rtx) :inner)]
    (-> rtx
        (mod/set-snap true)
        (mod/sequence :auto-commit
          (mod/drag* tile 12 -479.75 0)
          (mod/set-snap false)
          (as-> current
                (mod/resize* current inner 12 1.125 1
                             (get-group-anchor (:scene current) inner))))
        render/to-full
        (camera/pan* {:steps 12 :dx 64 :dy 32 :settle-ms 100})
        (camera/zoom* {:steps 12 :factor 1.25 :settle-ms 100}))))
