;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.process-objects-test
  "Unit tests for wasm.api/process-objects and the shape setters it calls.

   The key invariant: process-objects must call set-object for every shape
   and forward ALL shapes to a single process-pending invocation.

   Without this batching the async font-load callback only covers the shape
   that triggered the font fetch. Subsequent text shapes that share the same
   font URL get no callback (fetch-font returns nil when the URL is already
   in :fetching) and are permanently stuck with fallback-font layout metrics."
  (:require
   [app.common.render-wasm.mem :as mem]
   [app.common.render-wasm.wasm :as wasm]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.main.render]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- make-shape [type]
  {:id (random-uuid) :type type})

(defn- with-mocks*
  "Temporarily replaces wasm.api/set-object and wasm.api/process-pending,
   calls (thunk), then restores the originals."
  [mock-set-object mock-process-pending thunk]
  (let [orig-set-object    wasm.api/set-object
        orig-process-pending wasm.api/process-pending]
    (set! wasm.api/set-object     mock-set-object)
    (set! wasm.api/process-pending mock-process-pending)
    (try
      (thunk)
      (finally
        (set! wasm.api/set-object     orig-set-object)
        (set! wasm.api/process-pending orig-process-pending)))))

;; ---------------------------------------------------------------------------
;; Tests
;; ---------------------------------------------------------------------------

(t/deftest process-objects-calls-set-object-for-every-shape
  "Each shape in the input must go through set-object exactly once."
  (let [shapes      [(make-shape :text) (make-shape :text) (make-shape :rect)]
        visited-ids (atom [])
        mock-set    (fn [s _] (swap! visited-ids conj (:id s)) {:thumbnails [] :full []})
        mock-pend   (fn [_sh _t _f _fp _cb] nil)]

    (with-mocks* mock-set mock-pend #(wasm.api/process-objects shapes {}))

    (t/is (= (mapv :id shapes) @visited-ids)
          "set-object called once per shape in order")))

(t/deftest process-objects-calls-process-pending-once-with-all-shapes
  "process-pending must receive ALL shapes in a single call.
   This is the invariant that makes the async font-load callback update text
   layouts for every text shape, not just the first one that triggered the
   font fetch."
  (let [shapes    [(make-shape :text) (make-shape :text)]
        captured  (atom nil)
        mock-set  (fn [_ _] {:thumbnails [] :full []})
        mock-pend (fn [sh t f _fp cb] (reset! captured {:shapes sh :thumbnails t :full f :cb cb}))]

    (with-mocks* mock-set mock-pend #(wasm.api/process-objects shapes {}))

    (t/is (some? @captured)
          "process-pending was called")
    (t/is (= 2 (count (:shapes @captured)))
          "process-pending received all shapes")
    (t/is (= (set (map :id shapes))
             (set (map :id (:shapes @captured))))
          "process-pending received the correct shape objects")))

(t/deftest process-objects-accumulates-callbacks-across-shapes
  "Pending font/image callbacks from all shapes must be merged into the single
   process-pending call. This covers the deduplication scenario: when a second
   text shape shares the same font (fetch-font returns nil because the URL is
   already in :fetching), the callback from the first shape still covers the
   second shape because both are in the :shapes list passed to process-pending."
  (let [shape-a   (make-shape :text)
        shape-b   (make-shape :text)
        shapes    [shape-a shape-b]
        font-cb   (fn [] (rx/of true))
        captured  (atom nil)

        ;; Simulate deduplication: shape-a triggers a real font fetch,
        ;; shape-b gets an empty pending list (same URL already in :fetching).
        mock-set
        (fn [s _]
          (if (= (:id s) (:id shape-a))
            {:thumbnails [{:key "font-url" :callback font-cb}] :full []}
            {:thumbnails [] :full []}))

        mock-pend
        (fn [sh t f _fp _cb] (reset! captured {:shapes sh :thumbnails t :full f}))]

    (with-mocks* mock-set mock-pend #(wasm.api/process-objects shapes {}))

    ;; The single font callback from shape-a is present...
    (t/is (= 1 (count (:thumbnails @captured)))
          "The font callback from shape-a is forwarded")
    ;; ...and BOTH shapes are in the list, so when the font loads and
    ;; process-pending fires update-text-layouts, it covers shape-b too.
    (t/is (= 2 (count (:shapes @captured)))
          "Both shapes are in process-pending so font-load covers all of them")))

(t/deftest empty-grid-tracks-do-not-allocate-zero-bytes
  (let [calls  (atom [])
        ;; `h/call` is a macro that resolves the wasm function off the module
        ;; via `unchecked-get`, so it cannot be redefined. Mock the module
        ;; itself with recording stubs and let the real macro expansion run.
        module #js {"_set_grid_rows"    (fn [& _] (swap! calls conj [:call "_set_grid_rows"]) nil)
                    "_set_grid_columns" (fn [& _] (swap! calls conj [:call "_set_grid_columns"]) nil)}]
    (with-redefs [mem/alloc (fn [size]
                              (swap! calls conj [:alloc size])
                              0)
                  wasm/internal-module module]
      (wasm.api/set-grid-layout-rows [])
      (wasm.api/set-grid-layout-columns []))
    (t/is (not-any? #(= :alloc (first %)) @calls))
    (t/is (= [[:call "_set_grid_rows"]
              [:call "_set_grid_columns"]]
             @calls))))

(t/deftest blend-mode-is-skipped-when-the-module-is-not-loaded
  ;; `internal-module` stays `#js {}` when render-wasm.js fails to load (#13692)
  (with-redefs [wasm/internal-module          #js {}
                wasm/context-initialized? false]
    (t/is (nil? (wasm.api/set-shape-blend-mode :multiply)))))

(t/deftest svg-raw-markup-takes-children-from-the-given-objects
  ;; Workers have no workspace store: the children must come from `objects` (#13690)
  (let [text-id  (uuid/custom 1 1)
        node-id  (uuid/custom 1 2)
        svg-raw  (fn [attrs] (cts/setup-shape (merge {:type :svg-raw :x 0 :y 0 :width 100 :height 30} attrs)))
        text     (svg-raw {:id text-id :shapes [node-id]
                           :content {:tag :text :attrs {:x "0" :y "20"} :content ["Hello SVG"]}})
        node     (svg-raw {:id node-id :parent-id text-id :content "Hello SVG"})]
    (t/is (str/includes? (wasm.api/get-static-markup text {text-id text node-id node})
                         ">Hello SVG</text>"))))

(t/deftest calculate-bool-uploads-children-with-the-bool-objects
  (let [child-id (uuid/custom 1 1)
        bool-id  (uuid/custom 1 2)
        child    (cts/setup-shape {:id child-id :type :rect :parent-id bool-id
                                   :x 0 :y 0 :width 10 :height 10})
        bool     (cts/setup-shape {:id bool-id :type :bool :bool-type :union :shapes [child-id]
                                   :x 0 :y 0 :width 10 :height 10})
        objects  {child-id child bool-id bool}
        received (atom [])
        noop     (fn [& _] nil)]
    (with-redefs [wasm.api/initialized?    (constantly true)
                  wasm/internal-module     #js {"_start_temp_objects" noop
                                                "_init_shapes_pool"   noop
                                                "_end_temp_objects"   noop}
                  wasm.api/set-object      (fn [shape objs] (swap! received conj [(:id shape) objs]))
                  wasm.api/calculate-bool* (constantly nil)]
      (wasm.api/calculate-bool bool objects))
    (t/is (= [[child-id objects]] @received))))
