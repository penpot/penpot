;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.render-stall-test
  "The progressive render chain must not request frames forever when the tile
  pipeline stops converging. `internal-render` pauses the chain after
  `RENDER_STALL_FRAME_LIMIT` consecutive frames without a full frame while no
  view gesture is active, and a full frame restarts it."
  (:require
   [app.common.render-wasm.wasm :as wasm]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]))

(defn- answering-module
  "Mock WASM module whose `_render` answers with the current value of
  `frame-type`, like a pipeline stuck on one frame type."
  [frame-type]
  #js {"_render" (fn [_ _] @frame-type)})

(defn- with-clean-stall-state
  "Runs `f` with a fresh stall budget, restoring the shared state afterwards."
  [f]
  (let [frames*     @#'wasm.api/render-stall-frames*
        warned*     @#'wasm.api/render-stall-warned*
        prev-ft     wasm/internal-frame-type
        prev-frames @frames*
        prev-warned @warned*]
    (reset! frames* 0)
    (reset! warned* false)
    (try
      (f)
      (finally
        (set! wasm/internal-frame-type prev-ft)
        (reset! frames* prev-frames)
        (reset! warned* prev-warned)))))

(t/deftest render-chain-pauses-when-the-pipeline-stalls
  (with-clean-stall-state
    (fn []
      (let [internal-render @#'wasm.api/internal-render
            frames*         @#'wasm.api/render-stall-frames*
            frame-type      (atom wasm/FRAME_TYPE_VIEWPORT_READY)
            requested       (atom 0)]
        (with-redefs [wasm/internal-module    (answering-module frame-type)
                      wasm.api/request-render (fn [_] (swap! requested inc))]
          (dotimes [_ (+ wasm.api/RENDER_STALL_FRAME_LIMIT 5)]
            (internal-render 0))
          (t/is (< @requested wasm.api/RENDER_STALL_FRAME_LIMIT)
                "the chain stops requesting frames at the stall limit")
          (let [paused @requested]
            (dotimes [_ 10]
              (internal-render 0))
            (t/is (= paused @requested)
                  "no further frames are requested once the chain paused")
            (t/is (>= @frames* wasm.api/RENDER_STALL_FRAME_LIMIT)
                  "the stall counter reached the limit")))))))

(t/deftest a-full-frame-restarts-the-chain
  (with-clean-stall-state
    (fn []
      (let [internal-render @#'wasm.api/internal-render
            frames*         @#'wasm.api/render-stall-frames*
            frame-type      (atom wasm/FRAME_TYPE_VIEWPORT_READY)
            requested       (atom 0)]
        (with-redefs [wasm/internal-module    (answering-module frame-type)
                      wasm.api/request-render (fn [_] (swap! requested inc))]
          (dotimes [_ (+ wasm.api/RENDER_STALL_FRAME_LIMIT 5)]
            (internal-render 0))
          (let [paused @requested]
            ;; A full frame means convergence: the budget resets...
            (reset! frame-type wasm/FRAME_TYPE_FULL)
            (internal-render 0)
            (t/is (zero? @frames*)
                  "a full frame resets the stall budget")
            ;; ...so continuation frames are requested again.
            (reset! frame-type wasm/FRAME_TYPE_VIEWPORT_READY)
            (internal-render 0)
            (t/is (> @requested paused)
                  "the chain resumes after a full frame")))))))