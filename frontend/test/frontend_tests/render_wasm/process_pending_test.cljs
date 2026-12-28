;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.process-pending-test
  (:require
   ["rxjs" :as rxjs]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]))

(t/deftest ^:async process-pending-completes-when-the-relayout-throws
  (let [completed       (atom false)
        reported        (atom nil)
        config          (.-config rxjs)
        prev-unhandled  (.-onUnhandledError config)
        prev-request    wasm.api/request-render]
    (set! (.-onUnhandledError config) #(reset! reported (ex-message %)))
    (set! wasm.api/request-render (fn [_] (throw (js/Error. "render failed"))))
    (try
      (wasm.api/process-pending []
                                []
                                [{:key :image :callback #(rx/of :loaded)}]
                                nil
                                #(reset! completed true))
      (await (async/settle))
      (finally
        (set! wasm.api/request-render prev-request)
        (set! (.-onUnhandledError config) prev-unhandled)))
    (t/is (true? @completed)
          "on-complete runs even though the work before it threw")
    (t/is (= "render failed" @reported)
          "the error is still reported")))
