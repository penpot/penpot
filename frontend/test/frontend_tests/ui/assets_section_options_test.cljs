;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.assets-section-options-test
  (:require
   [app.main.ui.workspace.sidebar.assets :as assets]
   [cljs.test :as t]))

(t/deftest the-filter-lists-all-then-each-section
  (t/is (= ["all" "components" "colors" "typographies"]
           (mapv :id (assets/get-section-options identity)))))

(t/deftest every-entry-calls-the-handler
  (t/is (every? #(= identity (:handler %)) (assets/get-section-options identity))))
