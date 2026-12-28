;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.inspect-color-copy-test
  (:require
   [app.main.ui.inspect.styles.rows.color-properties-row :as row]
   [cljs.test :as t :include-macros true]))

(def ^:private color
  {:color "#1a2b3c" :opacity 1})

(t/deftest copies-the-color-style-name
  (t/is (= "Primary"
           (row/clipboard-value {:color color
                                 :color-name "Primary"
                                 :css-term "color"
                                 :format "hex"}))))

(t/deftest copies-the-token-name-before-the-color-style-name
  (t/is (= "color.primary"
           (row/clipboard-value {:color color
                                 :token {:name "color.primary"}
                                 :color-name "Primary"
                                 :css-term "color"
                                 :format "hex"}))))

(t/deftest copies-the-css-declaration-without-a-color-style
  (t/is (= "color: #1a2b3cFF;"
           (row/clipboard-value {:color color
                                 :css-term "color"
                                 :format "hex"}))))
