;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.frame-grids-test
  "Tests for the board grids sent to the render engine: the binary layout of
  the grids (the Rust reader, `read_frame_grids` in
  `render-wasm/src/wasm/frame_grids.rs`, pins the same layout and enum
  discriminants) and the display-guides toggle."
  (:require
   [app.common.render-wasm.serializers :as sr]
   [app.common.render-wasm.serializers.color :as sr-clr]
   [app.common.render-wasm.wasm :as wasm]
   [app.render-wasm.api :as api]
   [app.render-wasm.api.enums]
   [cljs.test :as t :include-macros true]))

(def ^:private kind-square 0)
(def ^:private kind-column 1)
(def ^:private kind-row 2)

(def ^:private align-stretch 0)
(def ^:private align-start 1)
(def ^:private align-center 2)
(def ^:private align-end 3)

(defn- serialize
  "Serializes `grids` and returns `{:u32 words :f32 words}` views of the
  bytes written, so a test can read each word as the engine would."
  [grids]
  (let [size    (sr/get-frame-grids-byte-size grids)
        buffer  (js/ArrayBuffer. size)
        heapu32 (js/Uint32Array. buffer)
        heapf32 (js/Float32Array. buffer)]
    (sr/write-frame-grids grids heapu32 heapf32 0)
    {:u32 (vec (js/Array.from heapu32))
     :f32 (vec (js/Array.from heapf32))}))

(defn- layout-grid
  [type params]
  {:type type
   :display true
   :params (merge {:size 12
                   :margin 0
                   :gutter 0
                   :type :stretch
                   :color {:color "#ff0000" :opacity 1}}
                  params)})

(defn- grid-words
  "The 7 words of the `index`th grid, floats as numbers."
  [{:keys [u32 f32]} index]
  (let [start (+ 1 (* 7 index))]
    [(nth u32 start)
     (nth u32 (+ start 1))
     (nth f32 (+ start 2))
     (nth f32 (+ start 3))
     (nth f32 (+ start 4))
     (nth f32 (+ start 5))
     (nth u32 (+ start 6))]))

(t/deftest no-grids-are-an-empty-count
  (t/is (= 4 (sr/get-frame-grids-byte-size [])))
  (t/is (= [0] (:u32 (serialize [])))))

(t/deftest byte-size-is-the-count-plus-seven-words-per-grid
  (let [grid (layout-grid :column {})]
    (t/is (= (* 4 (+ 1 7 7))
             (sr/get-frame-grids-byte-size [grid grid])))))

(t/deftest only-displayed-grids-are-kept
  (let [shown  (layout-grid :column {})
        hidden (assoc shown :display false)]
    (t/is (= [shown shown] (sr/displayed-frame-grids [shown hidden shown])))
    (t/is (= [] (sr/displayed-frame-grids nil)))))

(t/deftest writes-the-grids-in-order
  (let [words (serialize [(layout-grid :column {:size 3})
                          (layout-grid :row {:size 5})])]
    (t/is (= 2 (nth (:u32 words) 0)))
    (t/is (= kind-column (nth (grid-words words 0) 0)))
    (t/is (= 3 (nth (grid-words words 0) 2)))
    (t/is (= kind-row (nth (grid-words words 1) 0)))
    (t/is (= 5 (nth (grid-words words 1) 2)))))

(t/deftest writes-a-square-grid
  (let [words (serialize [{:type :square
                           :display true
                           :params {:size 8
                                    :color {:color "#ff8000" :opacity 0.5}}}])
        [kind color size item-length margin gutter align] (grid-words words 0)]
    (t/is (= kind-square kind))
    (t/is (= (sr-clr/hex->u32argb "#ff8000" 0.5) color))
    (t/is (= 8 size))
    (t/is (js/isNaN item-length))
    (t/is (= 0 margin))
    (t/is (= 0 gutter))
    (t/is (= align-start align))))

(t/deftest writes-a-column-grid
  (let [words (serialize [(layout-grid :column {:size 4
                                                :margin 20
                                                :gutter 16
                                                :item-length 50})])
        [kind _ size item-length margin gutter align] (grid-words words 0)]
    (t/is (= kind-column kind))
    (t/is (= 4 size))
    (t/is (= 50 item-length))
    (t/is (= 20 margin))
    (t/is (= 16 gutter))
    (t/is (= align-stretch align))))

(t/deftest writes-a-row-grid-without-a-count
  (let [words (serialize [(layout-grid :row {:size nil :item-length 40})])
        [kind _ size item-length] (grid-words words 0)]
    (t/is (= kind-row kind))
    (t/is (js/isNaN size))
    (t/is (= 40 item-length))))

(t/deftest writes-a-missing-margin-and-gutter-as-zero
  (let [words (serialize [(layout-grid :column {:margin nil :gutter nil})])
        [_ _ _ _ margin gutter] (grid-words words 0)]
    (t/is (= 0 margin))
    (t/is (= 0 gutter))))

(t/deftest maps-the-track-alignment
  (letfn [(align-of [type]
            (nth (grid-words (serialize [(layout-grid :column {:type type})]) 0) 6))]
    (t/is (= align-stretch (align-of :stretch)))
    (t/is (= align-start (align-of :left)))
    (t/is (= align-center (align-of :center)))
    (t/is (= align-end (align-of :right)))
    (t/is (= align-start (align-of nil)))))

(t/deftest accepts-the-old-color-format
  (let [words (serialize [(layout-grid :column {:color {:value "#00ff00" :opacity 0.2}})])
        [_ color] (grid-words words 0)]
    (t/is (= (sr-clr/hex->u32argb "#00ff00" 0.2) color))))

(defn- with-renderer*
  "Runs `thunk` against a fake engine. Returns the calls it received: the
  grid flag sent to `_set_frame_grids_visible` and the renders requested."
  [initialized? thunk]
  (let [calls (atom [])]
    (with-redefs [wasm/internal-module
                  #js {"_set_frame_grids_visible" (fn [flag] (swap! calls conj [:visible flag]))
                       "_read_error_code"         (fn [] 0)}
                  api/initialized? (constantly initialized?)
                  api/request-render-preserving-target
                  (fn [requester] (swap! calls conj [:render requester]))]
      (thunk))
    @calls))

(t/deftest toggling-grids-redraws-and-keeps-the-last-frame
  (t/is (= [[:visible 1] [:render "set-frame-grids-visible"]
            [:visible 0] [:render "set-frame-grids-visible"]]
           (with-renderer* true
             (fn []
               (api/set-frame-grids-visible true)
               (api/set-frame-grids-visible false))))))

(t/deftest toggling-grids-without-a-renderer-does-nothing
  (t/is (= [] (with-renderer* false #(api/set-frame-grids-visible true)))))

(t/deftest initializing-the-viewport-leaves-the-grids-flag-alone
  ;; Restoring a version initializes the viewport again with the guides still
  ;; on, and nothing sends the setting a second time.
  (let [calls  (atom [])
        record (fn [call] (fn [& args] (swap! calls conj (into [call] args))))]
    (with-redefs [wasm/live?          (constantly true)
                  wasm/internal-module
                  #js {"_set_canvas_background"  (record :background)
                       "_set_view"               (record :view)
                       "_init_shapes_pool"       (record :pool)
                       "_set_frame_grids_visible" (record :visible)
                       "_read_error_code"        (fn [] 0)}
                  ;; Multi-arity, so the direct arity-5 call finds it.
                  api/set-objects     (fn ([_ _]) ([_ _ _ _]) ([_ _ _ _ _]))]
      (api/initialize-viewport {} 1 {:x 0 :y 0} :background "#ffffff"))
    (t/is (= [:background :view :pool] (mapv first @calls)))))
