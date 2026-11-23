;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-change-schema-test
  (:require
   [app.db :as db]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   java.sql.SQLException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- query
  "Runs a query that returns a single value and returns it."
  [sql & params]
  (-> (db/exec! th/*pool* (into [sql] params))
      first
      (vals)
      first))

(defn- partition-names
  []
  (->> (db/exec! th/*pool* ["SELECT c.relname AS name
                               FROM pg_class c
                               JOIN pg_partition_tree('file_change') t ON t.relid = c.oid
                              WHERE t.isleaf
                              ORDER BY c.relname"])
       (mapv :name)))

(t/deftest file-change-is-partitioned-in-sixteen-named-partitions
  (t/is (= (mapv #(format "file_change_%02d" %) (range 16))
           (partition-names))))

(t/deftest file-change-primary-key-is-file-id-and-id
  (t/is (= "PRIMARY KEY (file_id, id)"
           (query "SELECT pg_get_constraintdef(oid) AS def
                     FROM pg_constraint
                    WHERE conrelid = 'file_change'::regclass AND contype = 'p'"))))

(t/deftest file-change-has-three-foreign-keys-and-one-check
  (t/is (= 3 (query "SELECT count(*) AS total
                        FROM pg_constraint
                       WHERE conrelid = 'file_change'::regclass AND contype = 'f'")))
  (t/is (= 1 (query "SELECT count(*) AS total
                        FROM pg_constraint
                       WHERE conrelid = 'file_change'::regclass AND contype = 'c'")))
  (t/is (re-find #"kind"
                 (query "SELECT pg_get_constraintdef(oid) AS def
                            FROM pg_constraint
                           WHERE conrelid = 'file_change'::regclass AND contype = 'c'"))))

(t/deftest file-change-has-the-canonical-indexes
  (t/is (= ["file_change__deleted_at__idx"
            "file_change__file_id__kind__revn__idx"
            "file_change__file_id__revn__idx"
            "file_change__locked_by__idx"
            "file_change__profile_id__idx"
            "file_change__user_snapshots__idx"
            "file_change_pkey"]
           (->> (db/exec! th/*pool* ["SELECT indexname AS name
                                       FROM pg_indexes
                                      WHERE tablename = 'file_change'
                                        AND schemaname = current_schema()
                                      ORDER BY indexname"])
                (mapv :name)))))

(t/deftest file-change-keeps-the-legacy-payload-column
  ;; The `data` column is kept: the `legacy-db` backend reads old payloads
  ;; from it (migration 0157 moved the existing blobs). The dead
  ;; `data_ref_id`/`data_backend` columns stay gone: no code read them since
  ;; the file storage refactor.
  (t/is (= []
           (->> (db/exec! th/*pool* ["SELECT attname AS name
                                     FROM pg_attribute
                                    WHERE attrelid = 'file_change'::regclass
                                      AND attnum > 0 AND NOT attisdropped
                                      AND attname IN ('data_ref_id', 'data_backend')"])
                (mapv :name))))
  (t/is (= ["bytea"]
           (->> (db/exec! th/*pool* ["SELECT pg_catalog.format_type(atttypid, atttypmod) AS type
                                     FROM pg_attribute
                                    WHERE attrelid = 'file_change'::regclass
                                      AND attname = 'data'"])
                (mapv :type)))))

(t/deftest file-change-requires-a-valid-kind-on-the-parent-and-every-leaf
  (t/is (= 17
           (query "SELECT count(*)
                     FROM pg_partition_tree('file_change') AS t
                     JOIN pg_attribute AS a ON a.attrelid = t.relid
                     JOIN pg_constraint AS c ON c.conrelid = t.relid
                    WHERE a.attname = 'kind'
                      AND a.atttypid = 'smallint'::regtype
                      AND a.attnotnull AND NOT a.atthasdef
                      AND c.conname = 'file_change_kind_check'
                      AND c.contype = 'c' AND c.convalidated"))))

(t/deftest unique-revision-index-covers-the-parent-and-every-leaf
  (t/is (= 17
           (query "SELECT count(*)
                     FROM pg_partition_tree('file_change__file_id__kind__revn__idx') AS t
                     JOIN pg_index AS i ON i.indexrelid = t.relid
                     JOIN pg_class AS c ON c.oid = t.relid
                     JOIN pg_am AS am ON am.oid = c.relam
                    WHERE am.amname = 'btree'
                      AND i.indisunique AND i.indimmediate
                      AND i.indisvalid AND i.indisready AND i.indislive
                      AND i.indpred IS NULL AND i.indexprs IS NULL
                      AND i.indnatts = 3 AND i.indnkeyatts = 3
                      AND pg_get_indexdef(i.indexrelid, 1, true) = 'file_id'
                      AND pg_get_indexdef(i.indexrelid, 2, true) = 'kind'
                      AND pg_get_indexdef(i.indexrelid, 3, true) = 'revn'"))))

(defn- insert-sqlstate
  [row]
  (try
    (th/db-insert! :file-change row)
    nil
    (catch SQLException cause
      (.getSQLState cause))))

(t/deftest inserts-require-an-explicit-and-known-kind
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (t/is (= "23502" (insert-sqlstate {:file-id (:id file)})))
    (t/is (= "23502" (insert-sqlstate {:file-id (:id file) :kind nil})))
    (t/is (= "23514" (insert-sqlstate {:file-id (:id file) :kind 3})))))

(t/deftest revision-numbers-are-unique-per-file-and-kind-including-expired-rows
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile)
                 :project-id (:default-project-id profile)}
        file-id (:id (th/create-file* 1 opts))
        other   (:id (th/create-file* 2 opts))
        snap    {:file-id file-id :revn 42 :kind 1}
        rev     {:file-id file-id :revn 42 :kind 2 :label "Revision"}]
    (t/testing "a snapshot and a change can share a revision number"
      (th/db-insert! :file-change (assoc snap :deleted-at #inst "2000-01-01"))
      (th/db-insert! :file-change rev)
      (t/is (= 2 (query "SELECT count(*) FROM file_change WHERE file_id = ? AND revn = 42" file-id))))
    (t/testing "neither kind can use an occupied slot"
      (t/is (= "23505" (insert-sqlstate snap)))
      (t/is (= "23505" (insert-sqlstate rev))))
    (t/testing "another file can use the same revision number for both kinds"
      (th/db-insert! :file-change (assoc snap :file-id other))
      (th/db-insert! :file-change (assoc rev :file-id other))
      (t/is (= 2 (query "SELECT count(*) FROM file_change WHERE file_id = ? AND revn = 42" other))))))

(t/deftest user-snapshot-index-uses-kind-on-the-parent-and-all-attached-partitions
  (let [tables (cons "file_change" (partition-names))
        rows   (db/exec! th/*pool* ["SELECT c.relname AS table_name,
                                          i.indisvalid AS valid,
                                          i.indnatts AS columns,
                                          pg_get_indexdef(i.indexrelid, 1, false) AS key,
                                          pg_get_expr(i.indpred, i.indrelid) AS predicate
                                     FROM pg_partition_tree(to_regclass('file_change__user_snapshots__idx')) t
                                     JOIN pg_index i ON i.indexrelid = t.relid
                                     JOIN pg_class c ON c.oid = i.indrelid
                                    ORDER BY c.relname"])]
    (t/is (= (mapv (fn [table] {:table-name table
                                :valid true
                                :columns 1
                                :key "file_id"
                                :predicate "((kind = 1) AND (created_by = 'user'::text) AND (deleted_at IS NULL))"})
                   tables)
             rows))))
