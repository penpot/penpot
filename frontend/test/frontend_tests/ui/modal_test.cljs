;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.modal-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.main.data.modal :as modal]
   [app.main.store :as st]
   [app.main.ui.modal :as ui]
   [app.util.dom :as dom]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(mf/defc registered*
  [{:keys [value calls]}]
  (ui/use-escape-handler (fn [event] (swap! calls conj [value (.-key event)])))
  [:button {:id "inner"} "Inner"])

(mf/defc plain*
  []
  [:button {:id "inner"} "Inner"])

(defn- dispatch-key
  [window target key]
  (.dispatchEvent target (new (.-KeyboardEvent window) "keydown"
                              #js {:key key :bubbles true})))

(defn- ^:async with-modal
  [f]
  (let [window    (.-window (JSDOM. "<!doctype html><div id=\"app\"><div id=\"root\"></div></div>"))
        document  (.-document window)
        app       (.getElementById document "app")
        container (.getElementById document "root")
        root      (rdc/createRoot container)
        prev-win  (.-window js/globalThis)
        prev-doc  (.-document js/globalThis)
        registry  @modal/components
        hidden    (atom 0)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (reset! modal/components {:registered registered* :plain plain*})
    (try
      (await
       (mock/with-mocks*
         {dom/get-root (fn [] app)
          st/emit! (mock/stub (fn [& _] (swap! hidden inc)))}
         (try
           (await (f root container window hidden))
           (finally
             (rd/flushSync #(.unmount root))
             (await (async/settle))))))
      (finally
        (reset! modal/components registry)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))

(defn- render-modal
  [root data]
  (rd/flushSync #(.render ^js root (mf/element ui/modal-wrapper* #js {:data (update data :props (fn [props] (or props {})))}))))

(t/deftest ^:async escape-uses-latest-registered-handler-and-cleans-up
  (await
   (with-modal
     (^:async fn [root container window hidden]
       (let [calls (atom [])
             data  {:type :registered :props #js {:value 1 :calls calls}}]
         (render-modal root data)
         (dispatch-key window (.querySelector container "#inner") "Escape")
         (await (async/settle))
         (t/is (= [[1 "Escape"]] @calls))
         (t/is (= 0 @hidden))
         (render-modal root (assoc data :props #js {:value 2 :calls calls}))
         (dispatch-key window (.querySelector container "#inner") "Escape")
         (await (async/settle))
         (t/is (= [[1 "Escape"] [2 "Escape"]] @calls))
         (render-modal root {:type :plain})
         (dispatch-key window (.querySelector container "#inner") "Escape")
         (await (async/settle))
         (t/is (= [[1 "Escape"] [2 "Escape"]] @calls))
         (t/is (= 1 @hidden)))))))

(t/deftest ^:async default-and-keyboard-gates
  (await
   (with-modal
     (^:async fn [root container window hidden]
       (render-modal root {:type :plain})
       (dispatch-key window (.querySelector container "#inner") "Enter")
       (await (async/settle))
       (t/is (= 0 @hidden))
       (render-modal root {:type :plain :allow-click-outside true})
       (dispatch-key window (.querySelector container "#inner") "Escape")
       (await (async/settle))
       (t/is (= 0 @hidden))
       (render-modal root {:type :plain})
       (let [inner (.querySelector container "#inner")]
         (.addEventListener inner "keydown" #(.stopPropagation %))
         (dispatch-key window inner "Escape"))
       (await (async/settle))
       (t/is (= 0 @hidden))
       (dispatch-key window (.-document window) "Escape")
       (await (async/settle))
       (t/is (= 1 @hidden))))))
