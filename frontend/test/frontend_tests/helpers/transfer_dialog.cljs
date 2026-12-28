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

(def ^:private dom-globals
  "Window globals that React Aria reads from the global scope while the
  DS dialog mounts: focus walking, the observer that hides outside nodes
  and the element checks."
  ["NodeFilter" "MutationObserver" "Node" "Element" "HTMLElement"
   "ShadowRoot" "getComputedStyle"])

(defn ^:async with-dom
  "Run a transfer dialog fixture with isolated globals and modal registry.
  The dialogs are DS modals, which render in a portal on the document
  body: `:container` is the body, so queries find what the dialog shows."
  [components f]
  (let [window      (.-window (JSDOM. "<!doctype html><div id=\"app\"><div id=\"root\"></div></div>"))
        document    (.-document window)
        app         (.getElementById document "app")
        root-node   (.getElementById document "root")
        container   (.-body document)
        ^js root    (rdc/createRoot root-node)
        prev-win    (.-window js/globalThis)
        prev-doc    (.-document js/globalThis)
        prev-globals (into {} (map (fn [k] [k (unchecked-get js/globalThis k)])) dom-globals)
        registry    @modal/components]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (doseq [k dom-globals]
      (unchecked-set js/globalThis k (unchecked-get window k)))
    (set! (.-unmountDialog container) #(rd/flushSync (fn [] (.unmount root))))
    (reset! modal/components components)
    (try
      (await (f {:window window :document document :app app :container container :root root}))
      (finally
        (reset! modal/components registry)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)
        (doseq [[k v] prev-globals]
          (unchecked-set js/globalThis k v))))))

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
