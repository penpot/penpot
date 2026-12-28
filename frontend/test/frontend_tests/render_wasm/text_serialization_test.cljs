;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns frontend-tests.render-wasm.text-serialization-test
  (:require
   [app.common.render-wasm.serializers :as sr]
   [app.common.render-wasm.wasm :as wasm]
   [app.common.uuid :as uuid]
   [app.render-wasm.api :as api]
   [cljs.test :as t :include-macros true]))

(t/deftest missing-text-content-clears-the-live-workspace-shape
  (let [events (volatile! [])
        module #js {"_clear_shape_text" (fn [] (vswap! events conj :clear))
                    "_set_shape_vertical_align" (fn [alignment] (vswap! events conj [:align alignment]))
                    "_update_shape_text_layout" (fn [] (vswap! events conj :layout))}]
    (with-redefs [wasm/internal-module module
                  wasm/context-initialized? true
                  wasm/context-lost? (atom false)
                  wasm/reloading? (atom true)]
      (api/set-shape-text-content (uuid/next) nil)
      (t/is (= [:clear [:align (sr/translate-vertical-align :top)] :layout]
               @events)))))
