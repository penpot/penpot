;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.mem-tests
  (:require
   ["node:fs" :as fs]
   ["node:path" :as path]
   ["node:url" :as url]
   [app.common.render-wasm.helpers :as h]
   [app.common.render-wasm.mem :as mem]
   [app.common.render-wasm.wasm :as wasm]
   [cljs.test :as t :include-macros true]
   [shadow.esm :refer [dynamic-import]]))

(defn- get-memory-snapshot
  []
  (let [stats               (mem/get-allocator-stats)
        linear-memory-bytes (mem/size (mem/get-heap-u8))]
    (t/is (<= (+ (:allocator-in-use-bytes stats) (:allocator-free-bytes stats))
              linear-memory-bytes))
    (assoc stats :linear-memory-bytes linear-memory-bytes)))

(defn- check-allocator-lifecycle
  [module]
  (with-redefs [wasm/internal-module module]
    (let [limit    (mem/get-linear-memory-limit)
          [baseline allocated]
          (try
            (h/call module "_init_headless" 0 0)
            (let [baseline (get-memory-snapshot)]
              (h/call module "_init_shapes_pool" 4096)
              [baseline (get-memory-snapshot)])
            (finally
              (h/call module "_clean_up")))

          released (get-memory-snapshot)]
      (t/is (< (:allocator-in-use-bytes baseline) (:allocator-in-use-bytes allocated)))
      (t/is (< (:allocator-in-use-bytes released) (:allocator-in-use-bytes allocated)))
      (t/is (< (:allocator-free-bytes allocated) (:allocator-free-bytes released)))
      (t/is (= (:linear-memory-bytes allocated) (:linear-memory-bytes released)))
      (t/is (= 2147483648 limit (mem/get-linear-memory-limit))))))

(t/deftest ^:async reports-allocator-usage-and-linear-memory-limit
  (try
    (let [^js js-url   (url/pathToFileURL (path/resolve "resources/public/js/render-wasm.js"))
          wasm-bytes   (fs/readFileSync (js/URL. "render-wasm.wasm" js-url))
          ^js imported (await (dynamic-import (.-href js-url)))
          factory      (.-default imported)
          module       (await (factory #js {:wasmBinary wasm-bytes}))]
      (check-allocator-lifecycle module))
    (catch :default cause
      (t/do-report {:type :error :message "Renderer allocator lifecycle failed" :actual cause}))))
