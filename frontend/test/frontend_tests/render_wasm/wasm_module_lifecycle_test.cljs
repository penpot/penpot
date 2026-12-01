;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.wasm-module-lifecycle-test
  "Hard clear-canvas must drop the Emscripten instance so Memory can be GC'd;
   mid-file reload must keep it."
  (:require
   [app.common.render-wasm.wasm :as wasm]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]))

(defn- fake-module
  []
  #js {"_init"              (fn [])
       "_clean_up"          (fn [])
       "_free_gpu_resources" (fn [])
       "HEAPU8"             (js/Uint8Array. 16)
       "wasmMemory"         #js {:buffer (js/ArrayBuffer. 16)}})

(defn- instance-promise-atom [] @#'wasm.api/wasm-instance-promise*)
(defn- instance-generation-atom [] @#'wasm.api/wasm-instance-generation)

(defn- install-fake-live-module
  []
  (set! wasm/internal-module (fake-module))
  (set! wasm/context-initialized? true)
  (reset! wasm/context-lost? false)
  (reset! wasm/reloading? false)
  (reset! (instance-promise-atom) (js/Promise.resolve true)))

(defn- restore-module
  [module context-initialized? instance-promise generation]
  (set! wasm/internal-module module)
  (set! wasm/context-initialized? context-initialized?)
  (reset! (instance-promise-atom) instance-promise)
  (reset! (instance-generation-atom) generation))

(t/deftest hard-clear-canvas-drops-module-instance
  (let [prev-module   wasm/internal-module
        prev-init?    wasm/context-initialized?
        prev-instance @(instance-promise-atom)
        prev-gen      @(instance-generation-atom)]
    (try
      (install-fake-live-module)
      (t/is (true? (wasm/module-ready?)))
      (wasm.api/clear-canvas)
      (t/is (false? (wasm/module-ready?))
            "hard leave drops _init so Memory can be collected")
      (t/is (nil? @(instance-promise-atom)))
      (t/is (= (inc prev-gen) @(instance-generation-atom)))
      (finally
        (restore-module prev-module prev-init? prev-instance prev-gen)))))

(t/deftest reload-clear-canvas-keeps-module-instance
  (let [prev-module   wasm/internal-module
        prev-init?    wasm/context-initialized?
        prev-instance @(instance-promise-atom)
        prev-gen      @(instance-generation-atom)]
    (try
      (install-fake-live-module)
      (let [installed wasm/internal-module]
        (wasm.api/clear-canvas {:lose-browser-context? false})
        (t/is (identical? installed wasm/internal-module)
              "reload keeps the Emscripten instance")
        (t/is (true? (wasm/module-ready?)))
        (t/is (= prev-gen @(instance-generation-atom))))
      (finally
        (restore-module prev-module prev-init? prev-instance prev-gen)))))
