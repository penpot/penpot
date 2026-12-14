;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.po-test
  (:require
   [clojure.test :as t]
   [kitchen.po :as po]))

(def ^:private catalog
  (str "msgid \"\"\nmsgstr \"\"\n\"Language: en\\n\"\n\n"
       "#: src/exp/a.cljs\nmsgid \"exp.a.title\"\nmsgstr \"Title\"\n\n"
       "msgid \"exp.a.body\"\nmsgstr \"Body\"\n"))

(t/deftest get-keys-skips-the-header
  (t/is (= ["exp.a.title" "exp.a.body"] (po/get-keys catalog))))

(t/deftest append-entries-adds-entries-without-header
  (t/is (= (str "msgid \"labels.ok\"\nmsgstr \"OK\"\n\n"
                "#: src/exp/a.cljs\nmsgid \"exp.a.title\"\nmsgstr \"Title\"\n\n"
                "msgid \"exp.a.body\"\nmsgstr \"Body\"\n")
           (po/append-entries "msgid \"labels.ok\"\nmsgstr \"OK\"\n" catalog))))

(t/deftest append-entries-keeps-core-when-there-is-nothing-to-add
  (t/is (= "msgid \"labels.ok\"\nmsgstr \"OK\"\n"
           (po/append-entries "msgid \"labels.ok\"\nmsgstr \"OK\"\n"
                              "msgid \"\"\nmsgstr \"\"\n"))))
