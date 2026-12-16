;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.ds-combobox-disabled-reason-test
  "A disabled combobox option can carry the reason it is disabled
  (`:info`). Keyboard navigation keeps focus on the input, so a tooltip
  on the option never opens: the reason must be shown for the active
  option and described by it. The documents come from jsdom since the
  runner has no DOM."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.main.ui.ds.controls.combobox :refer [combobox*]]
   [app.util.globals :as globals]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(def ^:private reason
  "You're a Viewer in Acme, so you can't move teams there.")

(def ^:private options
  [{:id "free" :label "Free organization"}
   {:id "acme" :label "Acme" :disabled true :dimmed true
    :hint "Viewer" :info reason}
   {:id "other" :label "Other organization"}])

(defn- next-immediate
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- press-key
  [window input key]
  (rd/flushSync
   #(.dispatchEvent input (new (.-KeyboardEvent window) "keydown"
                               #js {:key key :bubbles true}))))

(defn- ^:async with-combobox
  "Mounts a select-only combobox with `options`, calls `f` with its input,
  the document and the jsdom window, then unmounts it. Resolves to the
  result of `f` and the ids passed to `:on-change`, as `[result changes]`."
  [f]
  (let [changes   (volatile! [])
        window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        document  (.-document window)
        container (.getElementById document "root")
        root      (rdc/createRoot container)
        prev-win  (.-window js/globalThis)
        prev-doc  (.-document js/globalThis)]
    (set! (.-scrollIntoViewIfNeeded (.. window -HTMLElement -prototype)) (fn [& _]))
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (try
      (await
       (mock/with-mocks* {globals/document document globals/window window}
         (rd/flushSync
          (fn []
            (.render root (mf/element combobox* #js {:id "organization"
                                                     :options options
                                                     :selectOnly true
                                                     :defaultSelected "free"
                                                     :onChange #(vswap! changes conj %)}))))
         (let [input  (.querySelector container "input")
               _      (set! (.-attachEvent input) (fn [_ _]))
               _      (set! (.-detachEvent input) (fn [_ _]))
               result (f input document window)]
           (rd/flushSync #(.unmount root))
           (await (next-immediate))
           [result @changes])))
      (finally
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))

(defn- reason-state
  "The active descendant of `input`, whether the active option is
  described by the reason, and whether the reason is shown."
  [input document]
  (let [active-id   (.getAttribute input "aria-activedescendant")
        option      (.getElementById document "acme")
        reason-node (some->> (.getAttribute option "aria-describedby")
                             (.getElementById document))]
    {:active    active-id
     :described (= reason (some-> reason-node .-textContent))
     :shown     (str/includes? (some-> reason-node .-className) "visible")}))

(t/deftest ^:async keyboard-active-disabled-option-shows-its-reason
  (let [[[before after] _]
        (await (with-combobox
                 (fn [input document window]
                   (rd/flushSync #(.focus input))
                   (press-key window input "ArrowDown")
                   (press-key window input "ArrowDown")
                   (let [before (reason-state input document)]
                     (press-key window input "ArrowDown")
                     [before (reason-state input document)]))))]
    (t/is (= {:active "free" :described true :shown false} before))
    (t/is (= {:active "acme" :described true :shown true} after))))

(t/deftest ^:async enter-on-a-disabled-option-does-not-select-it
  (let [[expanded changes]
        (await (with-combobox
                 (fn [input _ window]
                   (rd/flushSync #(.focus input))
                   (press-key window input "ArrowDown")
                   (press-key window input "ArrowDown")
                   (press-key window input "ArrowDown")
                   (press-key window input "Enter")
                   (.getAttribute input "aria-expanded"))))]
    (t/is (= [] changes))
    (t/is (= "true" expanded))))
