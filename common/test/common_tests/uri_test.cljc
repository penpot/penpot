;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.uri-test
  (:require
   [app.common.uri :as u]
   [clojure.test :as t]))

(t/deftest query-helpers-return-uri-for-fragment-query
  (let [input "https://example.test/penpot/path?outer=1#/workspace?inner=2"]
    (t/is (u/uri? (u/append-query-param input :new "value")))
    (t/is (u/uri? (u/remove-query-param input :new)))))

(t/deftest query-helpers-return-uri-for-http-query
  (let [input "https://example.test/penpot/path?outer=1"]
    (t/is (u/uri? (u/append-query-param input :new "value")))
    (t/is (u/uri? (u/remove-query-param input :new)))))

(t/deftest query-helpers-return-uri-for-empty-fragment
  (let [input "https://example.test/penpot/path#"]
    (t/is (u/uri? (u/append-query-param input :new "value")))
    (t/is (u/uri? (u/remove-query-param input :new)))))

(t/deftest query-helpers-return-uri-for-relative-path
  (let [input "/relative/path"]
    (t/is (u/uri? (u/append-query-param input :new "value")))
    (t/is (u/uri? (u/remove-query-param input :new)))))

(t/deftest query-helpers-return-uri-for-uri-input
  (let [input (u/uri "https://example.test/path")]
    (t/is (u/uri? (u/append-query-param input :new "value")))
    (t/is (u/uri? (u/remove-query-param input :new)))))

(t/deftest append-query-param-serializes-encoded-value
  (t/is (= "https://example.test/penpot/path?name=a+%26+%C3%A9"
           (str (u/append-query-param "https://example.test/penpot/path" :name "a & é")))))

(t/deftest append-query-param-serializes-fragment
  (t/is (= "https://example.test/penpot/path?old=1#section?name=value"
           (str (u/append-query-param "https://example.test/penpot/path?old=1#section" :name "value")))))

(t/deftest append-query-param-serializes-empty-fragment
  (t/is (= "https://example.test/penpot/path?old=1&name=value#"
           (str (u/append-query-param "https://example.test/penpot/path?old=1#" :name "value")))))

(t/deftest append-query-param-serializes-relative-path
  (t/is (= "/relative/path?name=value"
           (str (u/append-query-param "/relative/path" :name "value")))))

(t/deftest append-query-param-serializes-duplicate-query-parameters
  (t/is (= "?a=1&a=2&b=3"
           (str (u/append-query-param "?a=1&a=2" :b "3")))))

(t/deftest query-helpers-compose-like-string-boundaries-for-fragment-query
  (let [input    "https://example.test/penpot/path?outer=1#/workspace?old=1"
        previous (-> input
                     (u/append-query-param :name "a & é")
                     str
                     (u/append-query-param :state "x/y")
                     str
                     (u/remove-query-param :name)
                     str)
        composed (-> input
                     (u/append-query-param :name "a & é")
                     (u/append-query-param :state "x/y")
                     (u/remove-query-param :name)
                     str)]
    (t/is (= previous composed))))

(t/deftest query-helpers-compose-like-string-boundaries-for-http-query
  (let [input    "https://example.test/penpot/path?old=1"
        previous (-> input
                     (u/append-query-param :name "a & é")
                     str
                     (u/append-query-param :state "x/y")
                     str
                     (u/remove-query-param :name)
                     str)
        composed (-> input
                     (u/append-query-param :name "a & é")
                     (u/append-query-param :state "x/y")
                     (u/remove-query-param :name)
                     str)]
    (t/is (= previous composed))))

(t/deftest query-helpers-compose-like-string-boundaries-for-empty-relative-query
  (let [input    "/relative/path?"
        previous (-> input
                     (u/append-query-param :name "a & é")
                     str
                     (u/append-query-param :state "x/y")
                     str
                     (u/remove-query-param :name)
                     str)
        composed (-> input
                     (u/append-query-param :name "a & é")
                     (u/append-query-param :state "x/y")
                     (u/remove-query-param :name)
                     str)]
    (t/is (= previous composed))))

(t/deftest query-helpers-compose-like-string-boundaries-for-empty-fragment
  (let [input    "https://example.test/path#"
        previous (-> input
                     (u/append-query-param :name "a & é")
                     str
                     (u/append-query-param :state "x/y")
                     str
                     (u/remove-query-param :name)
                     str)
        composed (-> input
                     (u/append-query-param :name "a & é")
                     (u/append-query-param :state "x/y")
                     (u/remove-query-param :name)
                     str)]
    (t/is (= previous composed))))

(t/deftest nil-query-value-removes-the-parameter
  (t/is (= "/path?keep=1" (str (u/append-query-param "/path?keep=1&remove=2" :remove nil))))
  (t/is (= "/path?keep=1" (str (u/remove-query-param "/path?keep=1&remove=2" :remove)))))

(t/deftest uri-inputs-preserve-serialization
  (let [input  "https://example.test/penpot/path?outer=1#/workspace?name=old"
        parsed (u/uri input)]
    (t/is (= (str (u/append-query-param input :name "a & é"))
             (str (u/append-query-param parsed :name "a & é"))))
    (t/is (= (str (u/remove-query-param input :name))
             (str (u/remove-query-param parsed :name))))))

(t/deftest nil-url-preserves-its-existing-serialized-result
  (let [appended (u/append-query-param nil :name "value")
        removed  (u/remove-query-param nil :name)]
    (t/is (string? appended))
    (t/is (string? removed))
    (t/is (= (str {:query "name=value"}) appended))
    (t/is (= (str {:query nil}) removed))))

(t/deftest add-query-param-updates-new-http-query
  (let [result (u/add-query-param "https://example.test/path" :name "value")]
    (t/is (u/uri? result))
    (t/is (= "https://example.test/path?name=value" (str result)))))

(t/deftest add-query-param-updates-http-query-before-fragment-query
  (let [result (u/add-query-param "https://example.test/path?old=1#/workspace?inner=2" :name "value")]
    (t/is (u/uri? result))
    (t/is (= "https://example.test/path?old=1&name=value#/workspace?inner=2" (str result)))))

(t/deftest add-query-param-updates-existing-parameter
  (let [result (u/add-query-param "/path?name=old&keep=1#section" :name "new")]
    (t/is (u/uri? result))
    (t/is (= "/path?name=new&keep=1#section" (str result)))))

(t/deftest add-query-param-updates-encoded-value
  (let [result (u/add-query-param "/path" :name "a & é")]
    (t/is (u/uri? result))
    (t/is (= "/path?name=a+%26+%C3%A9" (str result)))))

(t/deftest add-query-param-updates-nil-value
  (let [result (u/add-query-param "/path?name=old&keep=1#section" :name nil)]
    (t/is (u/uri? result))
    (t/is (= "/path?keep=1#section" (str result)))))

(t/deftest add-query-param-updates-empty-fragment
  (let [result (u/add-query-param "/path?old=1#" :name "value")]
    (t/is (u/uri? result))
    (t/is (= "/path?old=1&name=value#" (str result)))))

(t/deftest add-query-param-accepts-uri-and-nil
  (t/is (= "/path?name=value#fragment"
           (str (u/add-query-param (u/uri "/path#fragment") :name "value"))))
  (t/is (nil? (u/add-query-param nil :name "value"))))
