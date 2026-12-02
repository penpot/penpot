;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util-dom-test
  (:require
   [app.util.dom :as dom]
   [cljs.test :as t :include-macros true]))

(t/deftest append-query-param-returns-string-with-http-query
  (t/is (= "/path?q=a%26b" (dom/append-query-param "/path" "q" "a&b"))))

(t/deftest append-query-param-replaces-existing-parameter-with-string-key
  (t/is (= "/path?q=new" (dom/append-query-param "/path?q=old&q=older" "q" "new"))))

(t/deftest append-query-param-preserves-fragment-and-updates-http-query
  (t/is (= "https://example.test/base?q=a%26b#/route?existing=1"
           (dom/append-query-param "https://example.test/base#/route?existing=1" "q" "a&b"))))

(t/deftest append-query-param-returns-empty-string-for-nil-url
  (t/is (= "" (dom/append-query-param nil :q "value"))))

(t/deftest remove-query-param-returns-string
  (t/is (= "/path" (dom/remove-query-param "/path?q=a" :q))))

(t/deftest remove-query-param-removes-existing-parameter-with-string-key
  (t/is (= "/path" (dom/remove-query-param "/path?q=old&q=older" "q"))))

(t/deftest remove-query-param-updates-http-query-and-preserves-fragment
  (t/is (= "https://example.test/base#/route?q=a"
           (dom/remove-query-param "https://example.test/base?q=b#/route?q=a" :q))))

(t/deftest remove-query-param-returns-empty-string-for-nil-url
  (t/is (= "" (dom/remove-query-param nil :q))))
