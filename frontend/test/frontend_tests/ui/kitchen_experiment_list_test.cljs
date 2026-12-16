;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.kitchen-experiment-list-test
  (:require
   [app.main.ui.kitchen.experiment-list :as el]
   [cljs.test :as t]))

(t/deftest an-experiment-the-file-requires-stays-on
  (t/is (= :required (el/get-file-lock {:required {:skew {:variant :default}}} :skew))))

(t/deftest an-experiment-the-file-leaves-out-stays-off
  (t/is (= :excluded (el/get-file-lock {:excluded #{:skew}} :skew))))

(t/deftest other-experiments-are-free
  (t/is (nil? (el/get-file-lock {:required {:tilt {:variant :default}}} :skew)))
  (t/is (nil? (el/get-file-lock nil :skew))))
