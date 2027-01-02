;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.row-lock-test
  (:require
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [clojure.test :as t])
  (:import
   java.sql.SQLException
   java.sql.SQLTransientException))

(t/deftest lock-not-available-classification
  (t/is (db/lock-not-available? (SQLException. "busy" "55P03")))
  (t/is (false? (db/lock-not-available? (SQLException. "serialization" "40001"))))
  (t/is (false? (db/lock-not-available? (Exception. "55P03")))))

(t/deftest hierarchy-lock-contention-is-transient
  (let [cause (SQLException. "busy" "55P03")
        error (t/is (thrown? SQLTransientException
                             (lifecycle/lock-rows (fn [_ _] (throw cause)) nil nil)))]
    (t/is (identical? cause (ex-cause error)))))

(t/deftest hierarchy-lock-propagates-other-sql-errors
  (let [cause (SQLException. "serialization" "40001")
        error (t/is (thrown? SQLException
                             (lifecycle/lock-rows (fn [_ _] (throw cause)) nil nil)))]
    (t/is (identical? cause error))))
