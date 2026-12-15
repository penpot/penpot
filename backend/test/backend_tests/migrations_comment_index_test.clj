;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-comment-index-test
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.migrations :as migrations]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)

(def ^:private migration-name "0163-add-comment-thread-created-at-index")
(def ^:private resource-path "app/migrations/sql/0163-add-comment-thread-created-at-index.sql")

(t/deftest replaces-comment-index
  (let [schema (str "test_comment_index_" (subs (str (uuid/next)) 0 8))]
    (with-open [conn (db/open th/*pool*)]
      (try
        (db/exec! conn [(str "CREATE SCHEMA " schema)])
        (db/exec! conn [(str "SET search_path TO " schema)])
        (db/exec! conn ["CREATE TABLE comment (thread_id uuid, created_at timestamptz)"])
        (db/exec! conn ["CREATE INDEX comment__thread_id__idx ON comment (thread_id)"])
        (mg/setup! conn)
        (mg/migrate! conn {:name "test"
                           :steps [{:name migration-name :fn (mg/resource resource-path)}]})
        (t/is (= [{:name "comment__thread_id__created_at__idx"
                   :first-key "thread_id" :second-key "created_at"
                   :valid true :ready true :method "btree"}]
                 (db/exec! conn ["SELECT c.relname AS name,
                                         pg_get_indexdef(i.indexrelid, 1, true) AS first_key,
                                         pg_get_indexdef(i.indexrelid, 2, true) AS second_key,
                                         i.indisvalid AS valid, i.indisready AS ready,
                                         am.amname AS method
                                    FROM pg_index i
                                    JOIN pg_class c ON c.oid = i.indexrelid
                                    JOIN pg_am am ON am.oid = c.relam
                                   WHERE i.indrelid = 'comment'::regclass"])))
        (t/is (some? (db/exec-one! conn ["SELECT step FROM migrations WHERE module = 'test' AND step = ?" migration-name])))
        (finally
          (db/exec! conn ["RESET search_path"])
          (db/exec! conn [(str "DROP SCHEMA " schema " CASCADE")]))))))

(t/deftest migration-is-registered
  (t/is (= migration-name (:name (last migrations/migrations))))
  (t/is (some? (io/resource resource-path))))
