;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.uri-test
  (:require
   [app.common.uri :as u]
   [clojure.test :as t]))

(t/deftest remove-query-param-removes-http-query-and-preserves-fragment
  (let [result (u/remove-query-param "https://example.test/path?keep=1&remove=2#/workspace?remove=3" :remove)]
    (t/is (u/uri? result))
    (t/is (= "https://example.test/path?keep=1#/workspace?remove=3" (str result)))))

(t/deftest remove-query-param-removes-http-query-parameter
  (let [result (u/remove-query-param "/path?keep=1&remove=2" :remove)]
    (t/is (u/uri? result))
    (t/is (= "/path?keep=1" (str result)))))

(t/deftest remove-query-param-removes-all-occurrences-with-string-key
  (let [result (u/remove-query-param "/path?q=old&tag=a&q=older&tag=b" "q")]
    (t/is (= {:tag ["a" "b"]} (u/query-string->map (:query result))))))

(t/deftest remove-query-param-removes-all-occurrences-with-keyword-key
  (let [result (u/remove-query-param "/path?q=old&tag=a&q=older&tag=b" :q)]
    (t/is (= {:tag ["a" "b"]} (u/query-string->map (:query result))))))

(t/deftest remove-query-param-returns-nil-for-nil-url
  (t/is (nil? (u/remove-query-param nil :name))))

(t/deftest remove-query-param-accepts-uri-input
  (t/is (= "/path?keep=1#section"
           (str (u/remove-query-param (u/uri "/path?keep=1&remove=2#section") :remove)))))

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

(t/deftest add-query-param-replaces-all-occurrences-with-string-key
  (let [result (u/add-query-param "/path?q=old&tag=a&q=older&tag=b" "q" "new")]
    (t/is (= {:q "new" :tag ["a" "b"]} (u/query-string->map (:query result))))))

(t/deftest add-query-param-replaces-all-occurrences-with-keyword-key
  (let [result (u/add-query-param "/path?q=old&tag=a&q=older&tag=b" :q "new")]
    (t/is (= {:q "new" :tag ["a" "b"]} (u/query-string->map (:query result))))))

(t/deftest add-query-param-updates-encoded-value
  (let [result (u/add-query-param "/path" :name "a & é")]
    (t/is (u/uri? result))
    (t/is (= "/path?name=a+%26+%C3%A9" (str result)))))

(t/deftest add-query-param-preserves-duplicate-query-parameters
  (t/is (= "?a=1&a=2&b=3"
           (str (u/add-query-param "?a=1&a=2" :b "3")))))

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

#?(:clj
   (t/deftest raw-query-returns-the-query-of-an-absolute-uri
     (t/is (= "screen=workspace&team-id=0e5f"
              (u/raw-query "https://design.penpot.app/?screen=workspace&team-id=0e5f")))
     (t/is (= "screen=workspace"
              (u/raw-query "https:/route?screen=workspace")))
     (t/is (= "name=a%26b"
              (u/raw-query "https://design.penpot.app/?name=a%26b")))))

#?(:clj
   (t/deftest raw-query-rejects-values-without-a-usable-query
     (t/is (nil? (u/raw-query "https://design.penpot.app/path")))
     (t/is (nil? (u/raw-query "https://design.penpot.app/?")))
     (t/is (nil? (u/raw-query "/path?screen=workspace")))
     (t/is (nil? (u/raw-query "https://design penpot.app/?screen=workspace")))
     (t/is (nil? (u/raw-query nil)))
     (t/is (nil? (u/raw-query :not-a-string)))))

(t/deftest redact-userinfo-removes-password-only-credentials
  (t/is (= "redis://redis:6379/0"
           (u/redact-userinfo "redis://:secret@redis:6379/0"))))

(t/deftest redact-userinfo-removes-user-and-password
  (t/is (= "rediss://cache.example.test:6380/2"
           (u/redact-userinfo "rediss://user:secret@cache.example.test:6380/2"))))

(t/deftest redact-userinfo-keeps-uri-without-credentials
  (t/is (= "redis://redis/0"
           (u/redact-userinfo "redis://redis/0")))
  (t/is (= "redis://[::1]:6379/0"
           (u/redact-userinfo "redis://[::1]:6379/0"))))

(t/deftest redact-userinfo-accepts-uri-record
  (t/is (= "redis://redis:6379/0"
           (u/redact-userinfo (u/uri "redis://user:secret@redis:6379/0")))))

(t/deftest redact-userinfo-preserves-path-query-and-fragment
  (t/is (= "redis://redis:6379/0?timeout=5#frag"
           (u/redact-userinfo "redis://user:secret@redis:6379/0?timeout=5#frag"))))
