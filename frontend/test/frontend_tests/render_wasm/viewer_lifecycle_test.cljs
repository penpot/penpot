;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.viewer-lifecycle-test
  (:require
   [app.common.render-wasm.wasm :as wasm]
   [app.main.render-viewer-wasm :as viewer]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [promesa.core :as p]))

(t/deftest ^:async workspace-keeps-its-canvas-after-a-viewer-job-finishes
  (let [offscreen (.-OffscreenCanvas js/globalThis)
        previous  wasm/canvas
        disabled  @wasm/disable-request-render?
        started   (p/deferred)
        complete  (p/deferred)
        late      (p/deferred)
        workspace #js {}]
    (try
      (set! (.-OffscreenCanvas js/globalThis) (fn [_ _] #js {}))
      (set! wasm/canvas nil)
      (await
       (mock/with-mocks*
         {wasm.api/init-canvas-context
          (mock/stub (fn [canvas]
                       (when (nil? wasm/canvas)
                         (set! wasm/canvas canvas)
                         true)))
          wasm.api/clear-canvas
          (mock/stub (fn []
                       (set! wasm/canvas nil)
                       true))}
         (let [job (viewer/with-temporary-renderer
                     64 64 (constantly true)
                     (fn [_ active?]
                       (p/resolve! started nil)
                       (p/fmap (fn [_] (p/resolve! late (active?)))
                               complete)))]
           (await (p/timeout started 2000))
           (viewer/release-viewer-renderer)
           (t/is (true? (wasm.api/init-canvas-context workspace)))
           (let [result (await (p/timeout job 2000))]
             (t/is (nil? result)))
           (p/resolve! complete nil)
           (let [still-active? (await (p/timeout late 2000))]
             (t/is (false? still-active?))
             (t/is (identical? workspace wasm/canvas))))))
      (finally
        (p/resolve! complete nil)
        (set! (.-OffscreenCanvas js/globalThis) offscreen)
        (set! wasm/canvas previous)
        (reset! wasm/disable-request-render? disabled)))))
