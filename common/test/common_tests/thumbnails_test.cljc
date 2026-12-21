;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.thumbnails-test
  (:require
   [app.common.thumbnails :as thc]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/deftest valid-object-id-built-by-fmt-object-id
  (let [object-id (thc/fmt-object-id (uuid/next) (uuid/next) (uuid/next) "frame")]
    (t/is (true? (thc/valid-object-id? object-id)))))

(t/deftest valid-object-id-empty-string
  (t/is (false? (thc/valid-object-id? ""))))

(t/deftest valid-object-id-without-separator
  (t/is (false? (thc/valid-object-id? "test-key-1"))))

(t/deftest valid-object-id-one-uuid
  (t/is (false? (thc/valid-object-id? (str (uuid/next))))))

(t/deftest valid-object-id-two-parts
  (t/is (false? (thc/valid-object-id? (str (uuid/next) "/" (uuid/next))))))

(t/deftest valid-object-id-three-parts
  (t/is (false? (thc/valid-object-id? (str (uuid/next) "/" (uuid/next) "/" (uuid/next))))))

(t/deftest valid-object-id-five-parts
  (let [object-id (str (thc/fmt-object-id (uuid/next) (uuid/next) (uuid/next) "frame") "/extra")]
    (t/is (false? (thc/valid-object-id? object-id)))))

(t/deftest valid-object-id-non-uuid-part
  (let [object-id (str (uuid/next) "/not-a-uuid/" (uuid/next) "/frame")]
    (t/is (false? (thc/valid-object-id? object-id)))))

(t/deftest valid-object-id-empty-tag
  (let [object-id (str (uuid/next) "/" (uuid/next) "/" (uuid/next) "/")]
    (t/is (false? (thc/valid-object-id? object-id)))))

(t/deftest valid-object-id-empty-part
  (let [object-id (str (uuid/next) "//" (uuid/next) "/frame")]
    (t/is (false? (thc/valid-object-id? object-id)))))
