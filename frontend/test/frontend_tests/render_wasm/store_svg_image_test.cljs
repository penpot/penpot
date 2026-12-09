;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.store-svg-image-test
  "An SVG image fill whose bytes arrive after its renderer is torn down must
  be dropped, so it never reaches the cleared WASM state."
  (:require
   [app.common.render-wasm.wasm :as wasm]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]))

(def ^:private svg-source
  "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"1\" height=\"1\"/>")

(defn- make-svg-blob
  []
  (js/Blob. #js [svg-source] #js {:type "image/svg+xml"}))

(defn- fake-module
  "Records the calls that write the image into WASM memory."
  [calls]
  #js {"_alloc_bytes"     (fn [_size] (swap! calls conj :alloc-bytes) 0)
       "_store_image"     (fn [] (swap! calls conj :store-image))
       "_read_error_code" (fn [] 0)
       "HEAPU8"           (js/Uint8Array. 1024)})

(defn- install-live-module
  [calls]
  (set! wasm/internal-module (fake-module calls))
  (set! wasm/context-initialized? true)
  (reset! wasm/context-lost? false))

(defn- restore-module
  [module context-initialized? context-lost?]
  (set! wasm/internal-module module)
  (set! wasm/context-initialized? context-initialized?)
  (reset! wasm/context-lost? context-lost?))

(defn- store-svg-image
  [blob]
  (@#'wasm.api/store-image-bytes (random-uuid) (random-uuid) false blob))

(t/deftest ^:async live-renderer-stores-the-svg
  (let [module      wasm/internal-module
        initialized wasm/context-initialized?
        lost        @wasm/context-lost?
        calls       (atom [])]
    (install-live-module calls)
    (await (store-svg-image (make-svg-blob)))
    (t/is (= [:alloc-bytes :store-image] @calls))
    (restore-module module initialized lost)))

(t/deftest ^:async teardown-drops-an-svg-still-loading
  (let [module      wasm/internal-module
        initialized wasm/context-initialized?
        lost        @wasm/context-lost?
        calls       (atom [])]
    (install-live-module calls)
    (let [stored (store-svg-image (make-svg-blob))]
      ;; The renderer goes away while the SVG bytes are still being read.
      (set! wasm/context-initialized? false)
      (await stored))
    (t/is (= [] @calls) "nothing is written into the torn-down renderer")
    (restore-module module initialized lost)))
