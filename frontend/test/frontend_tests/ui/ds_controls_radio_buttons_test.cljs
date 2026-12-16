;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.ds-controls-radio-buttons-test
  "An icon option of radio-buttons* can pass a class to its icon. The
  documents come from jsdom since the runner has no DOM."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.main.ui.ds.controls.radio-buttons :refer [radio-buttons*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.util.globals :as globals]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(defn- next-immediate
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- ^:async render-svgs
  "Renders a radio-buttons* group with `options` and resolves to the
  class attribute of the svg of each option, in order."
  [options]
  (let [window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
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
         (rd/flushSync
          (fn []
            (.render root (mf/element radio-buttons* #js {:name "sizing"
                                                          :selected "fix"
                                                          :options options}))))
         (let [classes (->> (.querySelectorAll container "label svg")
                            (array-seq)
                            (mapv #(.getAttribute % "class")))]
           (rd/flushSync #(.unmount root))
           (await (next-immediate))
           classes)))
      (finally
        (.close window)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))

(t/deftest icon-class-reaches-the-svg
  (t/async done
    (-> (render-svgs [{:id "fix-height" :label "Fix height" :value "fix"
                       :icon i/fixed-width :icon-class "rotated"}])
        (.then (fn [[svg-class]]
                 (t/is (some? svg-class))
                 (t/is (re-find #"(^| )rotated( |$)" svg-class))))
        (.catch (fn [cause] (t/is (nil? cause))))
        (.finally done))))

(t/deftest an-icon-option-without-icon-class-renders
  (t/async done
    (-> (render-svgs [{:id "fix-width" :label "Fix width" :value "fix"
                       :icon i/fixed-width}
                      {:id "fill-width" :label "Width 100%" :value "fill"
                       :icon i/fill-content}])
        (.then (fn [classes]
                 (t/is (= 2 (count classes)))
                 (t/is (not-any? #(re-find #"rotated" (str %)) classes))))
        (.catch (fn [cause] (t/is (nil? cause))))
        (.finally done))))
