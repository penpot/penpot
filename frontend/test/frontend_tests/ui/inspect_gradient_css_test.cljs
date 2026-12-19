;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.inspect-gradient-css-test
  (:require
   [app.common.geom.rect :as grc]
   [app.main.ui.inspect.styles.panels.stroke :as stroke]
   [app.main.ui.inspect.styles.rows.color-properties-row :as row]
   [cljs.test :as t :include-macros true]))

(def ^:private red-to-blue
  [{:color "#ff0000" :opacity 1 :offset 0}
   {:color "#0000ff" :opacity 1 :offset 1}])

(defn- linear-gradient
  [[start-x start-y] [end-x end-y]]
  {:type :linear :width 1
   :start-x start-x :start-y start-y
   :end-x end-x :end-y end-y
   :stops red-to-blue})

(t/deftest copied-gradient-takes-the-proportion-of-the-shape
  (t/is (= "background: linear-gradient(116.57deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%);"
           (row/clipboard-value {:color {:gradient (linear-gradient [0 0] [1 1])}
                                 :css-term "background"
                                 :format "hex"
                                 :gradient-size {:width 200 :height 100}}))))

(t/deftest copied-gradient-of-a-mixed-selection-has-no-empty-gradient
  (let [value (row/clipboard-value {:color {:gradient :multiple}
                                    :css-term "background"
                                    :format "hex"
                                    :gradient-size {:width 200 :height 100}})]
    (t/is (not (re-find #"gradient\(" value)))))

(t/deftest stroke-shorthand-keeps-the-angle-of-the-gradient
  (let [shape {:selrect (grc/make-rect 0 0 100 100)
               :strokes [{:stroke-width 2
                          :stroke-style :solid
                          :stroke-alignment :inner
                          :stroke-color-gradient (linear-gradient [0 0.5] [1 0.5])}]}]
    (t/is (= "border: 2px solid transparent; border-image: linear-gradient(90deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%) 1;"
             (stroke/generate-stroke-shorthand [shape] "hex")))))

(t/deftest copied-gradient-border-color-is-a-border-image
  (t/is (= "border-image: linear-gradient(90deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%) 1;"
           (row/clipboard-value {:color {:gradient (linear-gradient [0 0.5] [1 0.5])}
                                 :css-term "border-color"
                                 :format "hex"
                                 :gradient-size {:width 100 :height 100}}))))
