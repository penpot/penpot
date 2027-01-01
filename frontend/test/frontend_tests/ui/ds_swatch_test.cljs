;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.ds-swatch-test
  (:require
   ["react-dom/server" :as rds]
   [app.main.ui.ds.utilities.swatch :refer [swatch*]]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(def ^:private red-to-blue
  [{:color "#ff0000" :opacity 1 :offset 0}
   {:color "#0000ff" :opacity 1 :offset 1}])

(defn- get-markup
  [background]
  (rds/renderToStaticMarkup
   (mf/element swatch* #js {:background background
                            :showTooltip false})))

(t/deftest linear-gradient-swatch-keeps-the-angle
  (let [markup (get-markup {:gradient {:type :linear :width 1
                                       :start-x 0 :start-y 0
                                       :end-x 1 :end-y 1
                                       :stops red-to-blue}})]
    (t/is (str/includes? markup "linear-gradient(135deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"))))

(t/deftest radial-gradient-swatch-keeps-the-center-and-the-size
  (let [markup (get-markup {:gradient {:type :radial :width 0.5
                                       :start-x 0.25 :start-y 0.25
                                       :end-x 0.75 :end-y 0.25
                                       :stops red-to-blue}})]
    (t/is (str/includes? markup "radial-gradient(ellipse 50% 25% at 25% 25%, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"))))
