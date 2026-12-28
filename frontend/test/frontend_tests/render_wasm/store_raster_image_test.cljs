;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.store-raster-image-test
  "A decoded image larger than the GPU texture limit must reach WASM as a
  texture scaled down to the limit, together with its original bytes so
  exports keep the full resolution."
  (:require
   [app.common.render-wasm.wasm :as wasm]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [promesa.core :as p]))

(def ^:private max-texture-size 8192)

(def ^:private encoded-image "encoded image")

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
  #js {"_alloc_bytes"              (fn [size] (swap! calls conj [:alloc-bytes size]) 0)
       "_store_image"              (fn [] (swap! calls conj :store-image))
       "_store_image_from_texture" (fn [] (swap! calls conj :store-image-from-texture))
       "_is_image_cached"           (fn [& _] 0)
       "_store_image_url"           (fn [& _])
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
       :close  (fn [] (swap! calls conj [:close width height]))})

(defn- fake-create-image-bitmap
  "Records the requested size and returns a bitmap of `[width height]`, or of
  the requested size when nil."
  [calls size]
  (fn [_blob ^js opts]
    (let [width  (.-resizeWidth opts)
          height (.-resizeHeight opts)
          [w h]  (or size [width height])]
      (swap! calls conj [:resize width height])
      (js/Promise.resolve (fake-bitmap calls w h)))))

(defn- make-blob
  []
  (js/Blob. #js [encoded-image] #js {:type "image/png"}))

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

(defn- heap-text
  [from to]
  (let [heap (unchecked-get wasm/internal-module "HEAPU8")]
    (.decode (js/TextDecoder.) (.subarray heap from to))))

(t/deftest fit-to-max-side-keeps-the-aspect-ratio
  (let [fit @#'wasm.api/fit-to-max-side]
    (t/is (= [8192 41] (fit 20000 100 8192)))
    (t/is (= [410 8192] (fit 1000 20000 8192)))
    (t/is (= [8192 1] (fit 100000 1 8192)))))

(t/deftest ^:async image-within-texture-limit-goes-as-texture
  (let [module      wasm/internal-module
        initialized wasm/context-initialized?
        lost        @wasm/context-lost?
        calls       (atom [])]
    (try
      (install-live-module calls)
      (await (store-raster-image (fake-bitmap calls max-texture-size 100)))
      (t/is (= {[:alloc-bytes 48]                1
                :store-image-from-texture        1
                [:close max-texture-size 100]    1}
               (frequencies @calls)))
      (finally
        (restore-module module initialized lost)))))

(t/deftest ^:async image-over-texture-limit-goes-as-scaled-texture-with-original
  (let [module      wasm/internal-module
        initialized wasm/context-initialized?
        lost        @wasm/context-lost?
        create      js/globalThis.createImageBitmap
        calls       (atom [])
        size        (+ 48 (count encoded-image))]
    (try
      (install-live-module calls)
      (set! js/globalThis.createImageBitmap (fake-create-image-bitmap calls nil))
      (await (store-raster-image (fake-bitmap calls 20000 100)))
      (t/is (= {[:resize 8192 41]          1
                [:alloc-bytes size]       1
                :store-image-from-texture 1
                [:close 20000 100]        1
                [:close 8192 41]          1}
               (frequencies @calls)))
      (t/is (= encoded-image (heap-text 48 size)))
      (finally
        (set! js/globalThis.createImageBitmap create)
        (restore-module module initialized lost)))))

(t/deftest ^:async image-the-browser-cannot-scale-keeps-the-thumbnail
  (let [module      wasm/internal-module
        initialized wasm/context-initialized?
        lost        @wasm/context-lost?
        create      js/globalThis.createImageBitmap
        calls       (atom [])]
    (try
      (install-live-module calls)
      (set! js/globalThis.createImageBitmap (fake-create-image-bitmap calls [20000 100]))
      (await (store-raster-image (fake-bitmap calls 20000 100)))
      (t/is (= {[:resize 8192 41]   1
                [:close 20000 100] 2}
               (frequencies @calls)))
      (finally
        (set! js/globalThis.createImageBitmap create)
        (restore-module module initialized lost)))))

(t/deftest ^:async replacement-renderer-only-receives-its-own-raster-image
  (let [module       wasm/internal-module
        initialized  wasm/context-initialized?
        lost         @wasm/context-lost?
        fetch        js/globalThis.fetch
        create       js/globalThis.createImageBitmap
        old-calls    (atom [])
        next-calls   (atom [])
        resizing     (p/deferred)
        resized      (p/deferred)
        load-image
        (fn []
          (let [fill                 {:fill-image {:id (random-uuid)}}
                content              {:children [{:children [{:children [{:fills [fill]}]}]}]}
                [{:keys [callback]}] (wasm.api/set-shape-text-images (random-uuid) content)]
            (p/create
             (fn [resolve reject]
               (->> (callback)
                    (rx/subs! (constantly nil) reject resolve))))))]
    (try
      (install-live-module old-calls)
      (set! js/globalThis.fetch (fn [_] (p/resolved (js/Response. (make-blob)))))
      (set! js/globalThis.createImageBitmap
            (fn [_ opts]
              (if opts
                (do
                  (p/resolve resizing :resizing)
                  resized)
                (p/resolved (fake-bitmap old-calls 20000 100)))))
      (let [pending (load-image)]
        (t/is (= :resizing (await (p/race [resizing pending]))))
        (wasm.api/clear-canvas)
        (install-live-module next-calls)
        (p/resolve resized (fake-bitmap old-calls 8192 41))
        (await pending)
        (t/is (some #{[:close 8192 41]} @old-calls))
        (t/is (not-any? #{:store-image-from-texture} @next-calls))
        (set! js/globalThis.createImageBitmap
              (fn [_] (p/resolved (fake-bitmap next-calls 160 100))))
        (await (load-image))
        (t/is (= 1 (count (filter #{:store-image-from-texture} @next-calls)))))
      (finally
        (set! js/globalThis.fetch fetch)
        (set! js/globalThis.createImageBitmap create)
        (restore-module module initialized lost)))))
