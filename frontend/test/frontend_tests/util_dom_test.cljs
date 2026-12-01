;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util-dom-test
  (:require
   [app.util.dom :as dom]
   [cljs.test :as t :include-macros true]))

(t/deftest query-param-wrappers-return-strings
  (doseq [[result expected]
          [[(dom/append-query-param "/path" "q" "a&b") "/path?q=a%26b"]
           [(dom/remove-query-param "/path?q=a" :q) "/path"]
           [(dom/append-query-param "https://example.test/base#/route" "q" "a&b")
            "https://example.test/base#/route?q=a%26b"]
           [(dom/remove-query-param "https://example.test/base#/route?q=a" :q)
            "https://example.test/base#/route"]]]
    (t/is (string? result))
    (t/is (= expected result))))
