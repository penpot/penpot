;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.branch-review-create-test
  "The fields of the request-review dialog stop at the server's limits,
  and say how much room is left only once little is: the count shows
  from 90% of the limit, and turns to an error at the limit."
  (:require
   [app.main.ui.workspace.sidebar.branch-reviews :as brui]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]))

(t/deftest a-short-text-shows-no-count
  (t/is (nil? (brui/length-hint "Checkout redesign" 250))))

(t/deftest a-text-near-the-limit-shows-the-count
  (t/is (= {:message "225 / 250" :type "hint"}
           (brui/length-hint (str/repeat "a" 225) 250))))

(t/deftest a-text-at-the-limit-shows-an-error
  (t/is (= {:message "4000 / 4000" :type "error"}
           (brui/length-hint (str/repeat "a" 4000) 4000))))
