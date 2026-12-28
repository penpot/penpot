;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.scenes.large-board
  (:require
   [app.common.uuid :as uuid]
   [benches.render-wasm.builder :as sb]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.runtime.modifiers :as mod]
   [benches.render-wasm.runtime.render :as render]
   [benches.render-wasm.runtime.scene :as scene]
   [benches.render-wasm.snapshot :as snapshot]))

(def ^:private panel-cols 5)
(def ^:private panel-rows 4)
(def ^:private swatch-cols 25)
(def ^:private swatch-rows 10)
(def ^:private swatches-per-panel (* swatch-cols swatch-rows))
(def ^:private pitch 12)
(def ^:private inset 16)
(def ^:private panel-dx (+ (* swatch-cols pitch) inset))
(def ^:private panel-dy (+ (* swatch-rows pitch) inset))
(def ^:private board-bounds
  {:x 32 :y 32
   :width (+ (* panel-cols panel-dx) inset)
   :height (+ (* panel-rows panel-dy) inset)})

(def ^:private swatch-fills
  [[{:fill-color "#496acc"}]
   [{:fill-color "#368780"}]
   [{:fill-color "#b14d65"}]
   [{:fill-color "#a16624"}]])

(def ^:private swatch-id-runs
  [[#uuid "6df91856-520c-80cd-8009-172aa111739c" 4]
   [#uuid "6df91856-520c-80cd-8009-172aa111a7f2" 415]
   [#uuid "6df91856-520c-80cd-8009-172aa111c3a7" 305]
   [#uuid "6df91856-520c-80cd-8009-172aa1120227" 278]
   [#uuid "6df91856-520c-80cd-8009-172aa11249a9" 277]
   [#uuid "6df91856-520c-80cd-8009-172aa112ab7b" 447]
   [#uuid "6df91856-520c-80cd-8009-172aa112ef39" 413]
   [#uuid "6df91856-520c-80cd-8009-172aa1133763" 386]
   [#uuid "6df91856-520c-80cd-8009-172aa113730d" 31]
   [#uuid "6df91856-520c-80cd-8009-172aa1138255" 294]
   [#uuid "6df91856-520c-80cd-8009-172aa113ec3f" 537]
   [#uuid "6df91856-520c-80cd-8009-172aa1142d79" 589]
   [#uuid "6df91856-520c-80cd-8009-172aa11461ee" 457]
   [#uuid "6df91856-520c-80cd-8009-172aa1149c59" 459]
   [#uuid "6df91856-520c-80cd-8009-172aa114df6f" 108]])

(defn- expand-id-run
  [[start length]]
  (let [high (uuid/get-word-high start)
        low  (uuid/get-word-low start)]
    (map #(uuid/custom high (+ low (js/BigInt %))) (range length))))

(def ^:private swatch-ids
  (delay
    (let [ids      (into [] (mapcat expand-id-run) swatch-id-runs)
          expected (* panel-cols panel-rows swatches-per-panel)]
      (when-not (= expected (count ids))
        (throw (ex-info "Unexpected number of large-board rectangle IDs"
                        {:type ::invalid-fixture
                         :expected expected
                         :actual (count ids)})))
      ids)))

(defn- add-panel
  [ids col row]
  (let [x     (+ (:x board-bounds) inset (* col panel-dx))
        y     (+ (:y board-bounds) inset (* row panel-dy))
        start (* (+ (* row panel-cols) col) swatches-per-panel)]
    (sb/group {}
              (doseq [dy (range swatch-rows)
                      dx (range swatch-cols)]
                (sb/rect {:id (nth ids (+ start (* dy swatch-cols) dx))
                          :x (+ x (* dx pitch))
                          :y (+ y (* dy pitch))
                          :width 10
                          :height 10
                          :fills (nth swatch-fills (mod (+ col row dx dy) (count swatch-fills)))})))))

(decl/defscene :large-board
  {:description "A board of 5,000 swatches with captured Penpot UUIDv8s"
   :params-schema [:map {:closed true}]}
  [params]
  (let [seed                      (:seed params)
        ids                       @swatch-ids
        {:keys [x y width height]} board-bounds]
    (sb/scene {:seed seed :root {:width (+ x width) :height (+ y height)}}
              (sb/frame :board board-bounds
                        (doseq [row (range panel-rows)
                                col (range panel-cols)]
                          (add-panel ids col row))))))

(def ^:private case-opts
  {:params {}
   :view {:scale 0.8 :x 0 :y 0 :viewport {:width 1440 :height 768 :dpr 1}}})

(decl/defcase :large-board/load
  (assoc case-opts
         :description "Draws the swatch board for the first time after upload."
         :context :fresh
         :preparation {:render :none})
  [rtx]
  (render/to-full* rtx))

(def ^:private move-opts
  (assoc case-opts :context :reuse :reset scene/reset))

(defn- move-board
  [rtx preview]
  (let [board (snapshot/ref-id (:scene rtx) :board)]
    (-> rtx
        (mod/sequence
          (preview board 8 120 80)
          mod/commit*)
        render/to-full*)))

(decl/defcase :large-board/drag
  (assoc move-opts
         :description "Drags the whole swatch board, commits the move and draws it through Full.")
  [rtx]
  (move-board rtx mod/drag*))

(decl/defcase :large-board/move
  (assoc move-opts
         :description "Moves the board by sending one translation per preview, then commits.")
  [rtx]
  (move-board rtx mod/translate*))
