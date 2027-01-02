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
   [app.config :as cf]
   [app.main.data.exports.wasm :as exports]
   [app.main.render :as render]
   [app.render-wasm.api :as wasm.api]
   [app.util.http :as http]
   [app.worker.exports]
   [app.worker.impl :as impl]
   [app.worker.thumbnails]
   [app.worker.wasm :as wwasm]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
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

(defn- ^:async render-linked-image
  [kind & {:keys [cancel]}]
  (let [file-id     (random-uuid)
        job-id      (random-uuid)
        shape-id    (random-uuid)
        media-id    (random-uuid)
        library-id  (random-uuid)
        objects     {shape-id {:id shape-id :type :rect
                               :component-file library-id
                               :component-id (random-uuid)
                               :fills [{:fill-image {:id media-id :width 1 :height 1}}]}}
        message     (if (= kind :thumbnail)
                      {:cmd :thumbnails/generate-for-file-wasm :file-id file-id :width 150 :revn 1}
                      {:cmd :exports/run-local :job-id job-id :file-id file-id
                       :kind kind :objects objects
                       :exports [{:object-id shape-id :name "shape" :type :png}]})
        module      wasm/internal-module
        initialized wasm/context-initialized?
        lost        @wasm/context-lost?
        disabled    @wasm/disable-request-render?
        canvas      js/globalThis.OffscreenCanvas
        fetch       js/globalThis.fetch
        calls       (atom [])
        result      (atom nil)
        url         (atom nil)
        payload     "<svg xmlns=\"http://www.w3.org/2000/svg\"/>"
        rendered    (atom nil)
        render      (fn []
                      (when (some #{:store-image} @calls)
                        (reset! rendered (heap-text 36 (+ 36 (count payload)))))
                      (js/Uint8Array. 1))]
    (try
      (install-live-module calls)
      (set! js/globalThis.OffscreenCanvas
            (fn [_ _] #js {:convertToBlob (fn [_] (js/Promise.resolve (js/Blob.)))}))
      ;; A marked library's media is only available through the consumer.
      (set! js/globalThis.fetch
            (fn [uri]
              (reset! url uri)
              (when cancel
                (impl/handler {:cmd :exports/cancel :job-id job-id} nil))
              (let [body (if (str/includes? uri (str "file-id=" file-id)) payload "denied")]
                (js/Promise.resolve (js/Response. (js/Blob. #js [body] #js {:type "image/svg+xml"}))))))
      (await
       (mock/with-mocks*
         {wwasm/module (delay (js/Promise.resolve nil))
          http/send! (mock/stub (fn [_] (rx/of {:status 200 :body {:page {:objects objects}}})))
          render/calculate-dimensions (mock/stub (fn [_ _] {:width 100}))
          wasm.api/init-canvas-context (mock/stub (constantly true))
          wasm.api/clear-canvas (mock/stub (fn []))
          wasm.api/initialize-viewport
          (fn [shapes _ _ & {:keys [on-render]}]
            (let [fills   (get-in shapes [shape-id :fills])
                  pending (wasm.api/set-shape-fills shape-id fills false false)]
              (wasm.api/process-pending (vals shapes) [] pending {} on-render)))
          wasm.api/render-sync (mock/stub render)
          exports/export-bytes (mock/stub (fn [_] (render)))
          wasm.api/pdf-export-begin! (mock/stub (fn []))
          wasm.api/pdf-export-add-page! (mock/stub (fn [_] (render)))
          wasm.api/pdf-export-finish (mock/stub (fn [] (js/Uint8Array. 1)))
          wasm.api/pdf-export-abort! (mock/stub (fn []))}
         (await (async/observe (impl/handler message nil) :on-next #(reset! result %)))))
      (t/is (str/includes? (str @url) (str media-id "?file-id=" file-id)))
      (if cancel
        (do
          (t/is (= :cancelled (:type @result)))
          (t/is (some #{:store-image} @calls))
          (t/is (nil? @rendered)))
        (do
          (t/is (some? (:blob @result)) (pr-str @result))
          (t/is (= payload @rendered))))
      (t/is (not (str/includes? (cf/resolve-file-media {:id media-id}) "file-id=")))
      (finally
        (wwasm/clear-cancel job-id)
        (set! js/globalThis.OffscreenCanvas canvas)
        (set! js/globalThis.fetch fetch)
        (reset! wasm/disable-request-render? disabled)
        (restore-module module initialized lost)))))

(t/deftest ^:async single-export-loads-linked-image-before-rendering
  (await (render-linked-image :single)))

(t/deftest ^:async zip-export-loads-linked-image-before-rendering
  (await (render-linked-image :zip)))

(t/deftest ^:async pdf-export-loads-linked-image-before-rendering
  (await (render-linked-image :pdf-frames)))

(t/deftest ^:async file-thumbnail-loads-linked-image-before-rendering
  (await (render-linked-image :thumbnail)))

(t/deftest ^:async cancelling-during-image-load-releases-the-consumer-without-exporting
  (await (render-linked-image :single :cancel true)))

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
