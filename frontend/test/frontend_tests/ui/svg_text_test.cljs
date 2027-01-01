;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.svg-text-test
  (:require
   ["react-dom/server" :as rds]
   [app.common.types.shape :as cts]
   [app.main.ui.shapes.text.svg-text :as svg-text]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(defn- render-with-family
  "Markup of a text whose position data stores `font-family`."
  [font-family]
  (let [shape (cts/setup-shape
               {:type :text
                :x 0
                :y 0
                :width 100
                :height 20
                :position-data [{:x 0
                                 :y 20
                                 :width 100
                                 :height 20
                                 :font-family font-family
                                 :font-size "14px"
                                 :fills [{:fill-color "#000000" :fill-opacity 1}]
                                 :text "Hello"}]})]
    (rds/renderToStaticMarkup
     (mf/element svg-text/text-shape #js {:shape shape}))))

(t/deftest font-family-with-a-number-is-quoted
  (t/is (str/includes? (render-with-family "Jersey 10")
                       "font-family:&quot;Jersey 10&quot;;")))

(t/deftest font-family-with-an-apostrophe-is-quoted
  (t/is (str/includes? (render-with-family "Suisse Int'l")
                       "font-family:&quot;Suisse Int&#x27;l&quot;;")))

(t/deftest font-family-already-quoted-is-kept
  (t/is (str/includes? (render-with-family "\"Jersey 10\"")
                       "font-family:&quot;Jersey 10&quot;;"))
  (t/is (str/includes? (render-with-family "'Jersey 10'")
                       "font-family:&#x27;Jersey 10&#x27;;")))

(t/deftest font-family-list-is-kept
  (t/is (str/includes? (render-with-family "Roboto, sans-serif")
                       "font-family:Roboto, sans-serif;")))

(t/deftest generic-font-family-is-kept
  (t/is (str/includes? (render-with-family "sans-serif")
                       "font-family:sans-serif;")))

(t/deftest missing-font-family-is-left-out
  (t/is (not (str/includes? (render-with-family nil) "font-family"))))
