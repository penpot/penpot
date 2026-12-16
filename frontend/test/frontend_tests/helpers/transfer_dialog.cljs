;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.helpers.transfer-dialog
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.main.data.modal :as modal]
   [app.main.ui.modal :as ui-modal]
   [frontend-tests.helpers.async :as async]
   [rumext.v2 :as mf]))

(defn ^:async with-dom
  "Run a transfer dialog fixture with isolated globals and modal registry."
  [components f]
  (let [window    (.-window (JSDOM. "<!doctype html><div id=\"app\"><div id=\"root\"></div></div>"))
        document  (.-document window)
        app       (.getElementById document "app")
        container (.getElementById document "root")
        ^js root  (rdc/createRoot container)
        prev-win  (.-window js/globalThis)
        prev-doc  (.-document js/globalThis)
        registry  @modal/components]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (set! (.-unmountDialog container) #(rd/flushSync (fn [] (.unmount root))))
    (reset! modal/components components)
    (try
      (await (f {:window window :document document :app app :container container :root root}))
      (finally
        (reset! modal/components registry)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))

(defn ^:async with-mounted-dialog
  "Mount and unmount while the caller's async mocks remain installed."
  [{:keys [^js root] :as context} type props f]
  (try
    (rd/flushSync
     #(.render root (mf/element ui-modal/modal-wrapper*
                                #js {:data {:type type :props props}})))
    (await (f context))
    (finally
      (rd/flushSync #(.unmount root))
      (await (async/settle)))))
