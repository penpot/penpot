;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.ds-select-open-change-test
  "`select*` calls `on-open-change` once when its list opens and once
  when it closes, even when the caller passes a new callback on each
  render. The documents come from jsdom since the runner has no DOM."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.util.globals :as globals]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(def ^:private options
  [{:id "all" :label "All versions"}
   {:id "own" :label "My versions"}])

(defn- next-immediate
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(mf/defc ^:private caller*
  "Logs each open change in `log` and renders again after each one,
  passing a new inline callback every time."
  [{:keys [log]}]
  (let [changes* (mf/use-state 0)]
    [:> select* {:options options
                 :default-selected "all"
                 :on-open-change (fn [open]
                                   (vswap! log conj open)
                                   (swap! changes* inc))}]))

(t/deftest ^:async open-change-is-called-once-per-open-and-close
  (let [log       (volatile! [])
        window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        document  (.-document window)
        container (.getElementById document "root")
        root      (rdc/createRoot container)
        prev-win  (.-window js/globalThis)
        prev-doc  (.-document js/globalThis)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (try
      (await
       (mock/with-mocks* {globals/document document globals/window window}
         (rd/flushSync #(.render root (mf/element caller* #js {:log log})))
         (let [combobox (.querySelector container "[role=\"combobox\"]")]
           (rd/flushSync #(.click combobox))
           (await (next-immediate))
           (t/is (= [true] @log))

           (rd/flushSync #(.click combobox))
           (await (next-immediate))
           (t/is (= [true false] @log))

           (rd/flushSync #(.unmount root))
           (await (next-immediate)))))
      (finally
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))
