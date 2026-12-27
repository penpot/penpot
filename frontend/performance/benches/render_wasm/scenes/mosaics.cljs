;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.scenes.mosaics
  (:require
   [benches.render-wasm.builder :as sb]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.runtime.modifiers :as mod]
   [benches.render-wasm.runtime.render :as render]
   [benches.render-wasm.runtime.scene :as scene]
   [benches.render-wasm.snapshot :as snapshot]))

(def ^:private colors ["#496acc" "#368780" "#b14d65" "#a16624"])

(defn- add-squares
  [{:keys [x y width]} n]
  (let [side (/ width n)
        half (/ n 2)]
    (doseq [row (range n)
            col (range n)
            :let [quadrant (+ (* 2 (quot row half)) (quot col half))]]
      (sb/rect {:x (+ x (* side col))
                :y (+ y (* side row))
                :width side
                :height side
                :fills [{:fill-color (nth colors quadrant) :fill-opacity 1}]}))))

(decl/defscene :mosaics
  {:description "Two boards show the same quadrants with different numbers of squares."
   :params-schema [:map {:closed true}]}
  [params]
  (let [bounds {:y 32 :width 384 :height 384 :show-content false}
        coarse (assoc bounds :x 32)
        fine   (assoc bounds :x 544)]
    (sb/scene {:seed (:seed params) :root {:x 0 :y 0 :width 1008 :height 496}}
              (sb/frame :coarse coarse (add-squares coarse 2))
              (sb/frame :fine fine (add-squares fine 48)))))

(def ^:private move-opts
  {:params {}
   :view {:scale 1 :x 0 :y 0 :viewport {:width 1008 :height 496 :dpr 1}}
   :context :reuse
   :preparation {:render :full}
   :reset scene/reset})

(defn- move-board
  [rtx label]
  (let [id (snapshot/ref-id (:scene rtx) label)]
    (-> rtx
        (mod/sequence
          (mod/drag* id 8 48 32)
          mod/commit*)
        render/to-full*)))

(decl/defcase :mosaics/drag-coarse
  (assoc move-opts :description "Moves the board of four blocks and draws the result.")
  [rtx]
  (move-board rtx :coarse))

(decl/defcase :mosaics/drag-fine
  (assoc move-opts :description "Moves the board of 2,304 squares and draws the result.")
  [rtx]
  (move-board rtx :fine))
