;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.scenes.swatch-page
  (:require
   [benches.render-wasm.builder :as sb]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.runtime.render :as render]))

(defn- add-patch
  [[x y] [cols rows] [dx dy] [width height] color]
  (doseq [row (range rows)
          col (range cols)]
    (sb/rect {:x (+ x (* dx col))
              :y (+ y (* dy row))
              :width width
              :height height
              :fills [{:fill-color color :fill-opacity 1}]})))

(decl/defscene :swatch-page
  {:description "Two matching patches with a dense strip beside the first."
   :params-schema [:map {:closed true}]}
  [params]
  (sb/scene {:seed (:seed params) :root {:x 0 :y 0 :width 2528 :height 480}}
            (add-patch [24 24] [8 8] [56 56] [40 40] "#496acc")
            (add-patch [2072 24] [8 8] [56 56] [40 40] "#496acc")
            (add-patch [544 24] [64 32] [7 14] [4 8] "#368780")))

(defn- open-opts
  [x description]
  {:description description
   :params {}
   :view {:scale 1 :x x :y 0 :viewport {:width 480 :height 480 :dpr 1}}
   :context :fresh
   :preparation {:render :none}})

(decl/defcase :swatch-page/open-near
  (open-opts 0 "Draws the first patch with the dense strip in the next tile.")
  [rtx]
  (render/to-full* rtx))

(decl/defcase :swatch-page/open-far
  (open-opts 2048 "Draws the other patch far from the dense strip.")
  [rtx]
  (render/to-full* rtx))
