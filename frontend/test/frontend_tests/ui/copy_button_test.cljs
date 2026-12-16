;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.copy-button-test
  "The shared inspect copy button shows its tick and calls `on-copied`
  only once the clipboard write resolves, and starts one write at a time
  (#12648). The document comes from jsdom since the runner has no DOM."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.main.data.notifications :as ntf]
   [app.main.store :as st]
   [app.main.ui.components.copy-button :refer [copy-button*]]
   [app.util.clipboard :as clipboard]
   [app.util.timers :as tm]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(defn- next-immediate
  "Resolves after the tasks React's scheduler queued with `setImmediate`
  so far have run."
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- deferred
  "A pending Promise with its `resolve` and `reject` functions."
  []
  (let [fns     (volatile! nil)
        promise (js/Promise. (fn [resolve reject]
                               (vreset! fns {:resolve resolve :reject reject})))]
    (assoc @fns :promise promise)))

(defn- ^:async with-mounted-button
  "Mounts `copy-button*` with `on-copied` and calls `run` with a `click`
  driver and an `active` reader of the button's `data-active`. Resolves
  once `run` settles and the root is unmounted.

  react-dom reads the global `window` while it renders, and its scheduler
  does so again on a later turn, so the jsdom one stays installed until
  the root is unmounted and the scheduler has run. `dom/get-boolean-data`
  reads the global `Element`, so the jsdom one is installed too."
  [on-copied run]
  (let [window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        container (.getElementById (.-document window) "root")
        root      (rdc/createRoot container)
        previous  (.-window js/globalThis)
        element   (.-Element js/globalThis)
        button    #(.querySelector container "button")
        click     (fn []
                    (rd/flushSync
                     #(.dispatchEvent (button)
                                      (new (.-MouseEvent window) "click"
                                           #js {:bubbles true}))))
        active    #(.getAttribute (button) "data-active")]
    (set! (.-window js/globalThis) window)
    (set! (.-Element js/globalThis) (.-Element window))
    (try
      (try
        (rd/flushSync
         #(.render root (mf/element copy-button* #js {:data "width: 100px;"
                                                      :onCopied on-copied})))
        (await (run {:click click :active active}))
        (finally
          (rd/flushSync #(.unmount root))))
      (await (next-immediate))
      (finally
        (set! (.-window js/globalThis) previous)
        (set! (.-Element js/globalThis) element)
        (.close window)))))

(t/deftest ^:async a-second-click-during-a-write-starts-no-other-write
  (let [write   (deferred)
        writes  (atom [])
        copied  (atom 0)
        emitted (atom [])]
    (await
     (mock/with-mocks*
       {clipboard/to-clipboard (mock/stub (fn [text]
                                            (swap! writes conj text)
                                            (:promise write)))
        st/emit! (mock/stub (fn [& events] (swap! emitted into events) nil))
        tm/schedule mock/noop}
       (await
        (with-mounted-button
          #(swap! copied inc)
          (fn [{:keys [click active]}]
            (click)
            (click)
            (t/is (= "false" (active)) "no tick while the write is pending")
            ((:resolve write) nil)
            (-> (:promise write)
                (.then next-immediate)
                (.then (fn [_]
                         (t/is (= "true" (active)))))))))))
    (t/is (= ["width: 100px;"] @writes))
    (t/is (= 1 @copied))
    (t/is (empty? @emitted))))

(t/deftest ^:async a-rejected-write-shows-an-error-and-no-tick
  (let [copied  (atom 0)
        emitted (atom [])]
    (await
     (mock/with-mocks*
       {clipboard/to-clipboard (mock/stub (fn [_]
                                            (js/Promise.reject
                                             (js/Error. "Clipboard API is unavailable. (stub)"))))
        st/emit! (mock/stub (fn [& events] (swap! emitted into events) nil))
        tm/schedule mock/noop}
       (await
        (with-mounted-button
          #(swap! copied inc)
          (fn [{:keys [click active]}]
            (click)
            (-> (next-immediate)
                (.then (fn [_]
                         (t/is (= "false" (active)))))))))))
    (t/is (= 0 @copied))
    (t/is (= 1 (count @emitted)))
    (t/is (= ::ntf/show (ptk/type (first @emitted))))
    (t/is (= :error (get-in (ptk/update (first @emitted) {}) [:notification :level])))))
