;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util.dom.dnd-test
  (:require
   [app.util.dom.dnd :as dnd]
   [cljs.test :as t :include-macros true]))

(t/deftest get-data-returns-nil-when-event-has-no-dataTransfer
  (t/testing "event without dataTransfer"
    (t/is (nil? (dnd/get-data #js {}))))
  (t/testing "event with explicit nil dataTransfer"
    (t/is (nil? (dnd/get-data #js {:dataTransfer nil}))))
  (t/testing "explicit data-type also returns nil for missing dataTransfer"
    (t/is (nil? (dnd/get-data #js {} "penpot/data")))))

(t/deftest get-data-reads-from-dataTransfer
  (t/testing "dataTransfer with matching key returns the value (non-decoded type)"
    (let [dt #js {:getData (fn [_type] "hello")}]
      (t/is (= "hello" (dnd/get-data #js {:dataTransfer dt} "text/plain"))))))

(t/deftest has-type-ignores-an-event-without-dataTransfer
  (t/testing "event without dataTransfer"
    (t/is (false? (dnd/has-type? #js {} "penpot/files"))))
  (t/testing "event with explicit nil dataTransfer"
    (t/is (false? (dnd/has-type? #js {:dataTransfer nil} "penpot/files"))))
  (t/testing "dataTransfer without types"
    (t/is (false? (dnd/has-type? #js {:dataTransfer #js {}} "penpot/files")))))

(t/deftest has-type-reads-the-dataTransfer-types
  (t/testing "matching type returns true"
    (t/is (true? (dnd/has-type?
                  #js {:dataTransfer #js {:types #js ["penpot/files"]}}
                  "penpot/files"))))
  (t/testing "non-matching type returns false"
    (t/is (false? (dnd/has-type?
                   #js {:dataTransfer #js {:types #js ["Files"]}}
                   "penpot/files")))))
