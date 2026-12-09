;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.store-raster-image-test
  "A decoded image larger than the GPU texture limit must reach WASM as
  encoded bytes, since WebGL cannot hold it as a texture."
  (:require
   [app.common.render-wasm.wasm :as wasm]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]))

(def ^:private max-texture-size 8192)

(defn- fake-gl
  []
  #js {:getParameter  (fn [_] max-texture-size)
       :createTexture (fn [] #js {})
       :bindTexture   (fn [& _])
       :texParameteri (fn [& _])
       :texImage2D    (fn [& _])})

(defn- fake-module
  "Records the calls that write the image into WASM memory."
  [calls]
  #js {"_alloc_bytes"              (fn [_size] (swap! calls conj :alloc-bytes) 0)
       "_store_image"              (fn [] (swap! calls conj :store-image))
       "_store_image_from_texture" (fn [] (swap! calls conj :store-image-from-texture))
       "_read_error_code"          (fn [] 0)
       "HEAPU8"                    (js/Uint8Array. 1024)
       "HEAPU32"                   (js/Uint32Array. 64)
       "GL"                        #js {:currentContext #js {:GLctx (fake-gl)}
                                        :textures       #js []
                                        :getNewId       (fn [_] 1)}})

(defn- fake-bitmap
  [calls width height]
  #js {:width  width
       :height height
       :close  (fn [] (swap! calls conj :close))})

(defn- make-blob
  []
  (js/Blob. #js ["encoded image"] #js {:type "image/png"}))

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

(defn- store-raster-image
  [bitmap]
  (@#'wasm.api/store-raster-image (random-uuid) (random-uuid) false (make-blob) bitmap))

(t/deftest ^:async image-within-texture-limit-goes-as-texture
  (let [module      wasm/internal-module
        initialized wasm/context-initialized?
        lost        @wasm/context-lost?
        calls       (atom [])]
    (install-live-module calls)
    (await (store-raster-image (fake-bitmap calls max-texture-size 100)))
    (t/is (= [:alloc-bytes :store-image-from-texture] @calls))
    (restore-module module initialized lost)))

(t/deftest ^:async image-over-texture-limit-goes-as-encoded-bytes
  (let [module      wasm/internal-module
        initialized wasm/context-initialized?
        lost        @wasm/context-lost?
        calls       (atom [])]
    (install-live-module calls)
    (await (store-raster-image (fake-bitmap calls (inc max-texture-size) 100)))
    (t/is (= [:close :alloc-bytes :store-image] @calls))
    (restore-module module initialized lost)))
