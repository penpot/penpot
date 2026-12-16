;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util-shape-icon-test
  (:require
   [app.util.shape-icon :as usi]
   [cljs.test :as t :include-macros true]))

;; Scenario: the layers panel still shows, for a moment, a shape of a
;; Kitchen experiment that was just turned off.
;; Proves: core gives it an icon, so the icon component gets a valid id.
(t/deftest unknown-shape-types-get-the-path-icon
  (t/is (= "path" (usi/get-shape-icon {:type :exp.star/star}))))

;; Scenario: a shape of a type core knows.
;; Proves: its icon is unchanged.
(t/deftest known-shape-types-keep-their-icon
  (t/is (= "text" (usi/get-shape-icon {:type :text})))
  (t/is (= "rectangle" (usi/get-shape-icon {:type :rect}))))
