;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.kitchen-runtime-test
  "Kitchen override dispatchers run core's version while every
  experiment is off, and otherwise the versions of the active
  experiments, chained in registry order. The document comes from
  jsdom since the runner has no DOM."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.kitchen.runtime :as runtime]
   [app.main.store :as st]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.kitchen :as kitchen]
   [rumext.v2 :as mf]))

;; Experiment ids come from the test helper's installed list, which
;; `with-user-experiments` installs.

(def ^:private store-state
  ;; The store atom the runtime's refs derive from, captured when this
  ;; namespace loads: a test that runs earlier can point `st/state` at
  ;; another atom and leave it there.
  st/state)

(defn- with-user-experiments
  "Calls `f` with the test experiments installed and
  `user-experiments` as the profile's experiments."
  [user-experiments f]
  (let [current st/state
        state   @store-state]
    (set! st/state store-state)
    (reset! store-state {:profile {:props {:experiments user-experiments}}})
    (try
      (kitchen/with-installed f)
      (finally
        (reset! store-state state)
        (set! st/state current)))))

;; ---- Functions

(defn- greet--core
  [name]
  (str "hello " name))

(def ^:private function-overrides
  [[:font-change
    (fn [{:keys [next variant]} name]
      (str "[font " (cljs.core/name variant) " " (next name) "]"))]
   [:double-click-last-shape
    (fn [{:keys [next variant]} name]
      (str "(double " (cljs.core/name variant) " " (next name) ")"))]])

(t/deftest call-override-runs-core-with-every-experiment-off
  (t/is (= "hello ana"
           (with-user-experiments {}
             #(runtime/call-override function-overrides greet--core ["ana"])))))

(t/deftest call-override-runs-the-active-experiment-with-its-variant
  (t/is (= "(double last-size hello ana)"
           (with-user-experiments {:double-click-last-shape {:variant :last-size}}
             #(runtime/call-override function-overrides greet--core ["ana"])))))

(t/deftest call-override-chains-active-experiments-in-registry-order
  (t/is (= "[font default (double default-size hello ana)]"
           (with-user-experiments {:double-click-last-shape {} :font-change {}}
             #(runtime/call-override function-overrides greet--core ["ana"])))))

(defn- shout
  [{:keys [next]} name]
  (str (next name) "!"))

(t/deftest call-override-calls-a-replacement-given-as-its-var
  (t/is (= "hello ana!"
           (with-user-experiments {:font-change {}}
             #(runtime/call-override [[:font-change (var shout)]] greet--core ["ana"])))))

(t/deftest call-override-ignores-experiments-it-does-not-list
  (t/is (= "hello ana"
           (with-user-experiments {:viewer-board-link {}}
             #(runtime/call-override function-overrides greet--core ["ana"])))))

(t/deftest a-fixed-set-takes-the-place-of-the-state
  (t/is (= "(double last-size hello ana)"
           (with-user-experiments {:font-change {}}
             (fn []
               (runtime/use-experiments {:double-click-last-shape :last-size})
               (try
                 (runtime/call-override function-overrides greet--core ["ana"])
                 (finally
                   (runtime/use-experiments nil))))))))

(t/deftest without-a-fixed-set-the-state-gives-it
  (t/is (= "[font default hello ana]"
           (with-user-experiments {:font-change {}}
             (fn []
               (runtime/use-experiments {:double-click-last-shape :last-size})
               (runtime/use-experiments nil)
               (runtime/call-override function-overrides greet--core ["ana"]))))))

;; ---- Components

(mf/defc label--core*
  [{:keys [text]}]
  [:span {:class "core"} text])

(mf/defc font-label*
  []
  [:span {:class "font"} (name (runtime/use-variant)) [:> runtime/next*]])

(mf/defc double-label*
  []
  [:span {:class "double"} (name (runtime/use-variant)) [:> runtime/next*]])

(mf/defc board-label*
  []
  [:> runtime/next* {:text "board text"}])

(def ^:private label*
  (runtime/override-component "label*"
                              [[:font-change font-label*]
                               ;; a fragment's replacement comes as its var
                               [:double-click-last-shape (var double-label*)]
                               [:viewer-board-link board-label*]]
                              label--core*))

(defn- next-immediate
  "Resolves after the tasks React's scheduler queued with `setImmediate`
  so far have run."
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- ^:async render-label
  "Renders the `label*` dispatcher with `user-experiments` as the
  profile's experiments and resolves to the rendered HTML.

  react-dom reads the global `window` while it renders, and its
  scheduler does so again on a later turn, so the jsdom one stays
  installed until the scheduler has run."
  [user-experiments]
  (let [window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        container (.getElementById (.-document window) "root")
        root      (rdc/createRoot container)
        previous  (.-window js/globalThis)
        html      (atom nil)]
    (set! (.-window js/globalThis) window)
    (try
      (with-user-experiments user-experiments
        (fn []
          (try
            (rd/flushSync
             #(.render root (mf/element label* #js {:text "core text"})))
            (reset! html (.-innerHTML container))
            (finally
              (rd/flushSync #(.unmount root))))))
      (await (next-immediate))
      @html
      (finally
        (set! (.-window js/globalThis) previous)
        (.close window)))))

(t/deftest ^:async override-component-renders-core-with-every-experiment-off
  (t/is (= "<span class=\"core\">core text</span>"
           (await (render-label {})))))

(t/deftest ^:async override-component-renders-the-active-experiment-around-core
  (t/is (= "<span class=\"double\">last-size<span class=\"core\">core text</span></span>"
           (await (render-label {:double-click-last-shape {:variant :last-size}})))))

(t/deftest ^:async override-component-chains-active-experiments-in-registry-order
  (t/is (= (str "<span class=\"font\">default"
                "<span class=\"double\">default-size"
                "<span class=\"core\">core text</span>"
                "</span></span>")
           (await (render-label {:font-change {} :double-click-last-shape {}})))))

(t/deftest ^:async override-component-passes-the-props-given-to-next
  (t/is (= "<span class=\"core\">board text</span>"
           (await (render-label {:viewer-board-link {}})))))

(t/deftest the-root-element-carries-a-class-per-active-experiment
  (let [dom     (JSDOM. "<!DOCTYPE html><html class=\"theme-dark kitchen-gone\"></html>")
        element (.. dom -window -document -documentElement)]
    (runtime/update-root-classes element {:motion :canvas :probe :default})
    (t/is (= #{"theme-dark" "kitchen-motion" "kitchen-probe"}
             (set (array-seq (.-classList element)))))
    (runtime/update-root-classes element {})
    (t/is (= #{"theme-dark"} (set (array-seq (.-classList element)))))))
