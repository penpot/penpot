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

(t/deftest file-change-has-the-six-canonical-indexes
  (t/is (= ["file_change__deleted_at__idx"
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

(t/deftest kind-is-a-required-smallint-without-a-default-on-the-parent-and-partitions
  (let [tables (cons "file_change" (partition-names))
        rows   (db/exec! th/*pool* ["SELECT c.relname AS table_name,
                                          format_type(a.atttypid, a.atttypmod) AS type,
                                          a.attnotnull AS required,
                                          a.atthasdef AS has_default
                                     FROM pg_partition_tree('file_change') t
                                     JOIN pg_class c ON c.oid = t.relid
                                     JOIN pg_attribute a ON a.attrelid = c.oid
                                    WHERE a.attname = 'kind'
                                    ORDER BY c.relname"])]
    (t/is (= (mapv (fn [table] {:table-name table
                                :type "smallint"
                                :required true
                                :has-default false})
                   tables)
             rows)))
  (t/is (= "The kind of the row: 1 is a snapshot and 2 is a revision. The label is not used to distinguish them."
           (query "SELECT col_description(attrelid, attnum) AS comment
                     FROM pg_attribute
                    WHERE attrelid = 'file_change'::regclass
                      AND attname = 'kind'"))))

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

(defn- insert-sql-state
  [sql]
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (try
      (db/exec! th/*pool* [sql (:id file)])
      nil
      (catch SQLException cause
        (.getSQLState cause)))))

(t/deftest inserting-a-row-without-a-kind-fails
  (t/is (= "23502" (insert-sql-state "INSERT INTO file_change (file_id)
                                          VALUES (?)"))))

(t/deftest inserting-a-row-with-a-null-kind-fails
  (t/is (= "23502" (insert-sql-state "INSERT INTO file_change (file_id, kind)
                                          VALUES (?, NULL)"))))

(t/deftest inserting-a-row-with-an-unknown-kind-fails
  (t/is (= "23514" (insert-sql-state "INSERT INTO file_change (file_id, kind)
                                          VALUES (?, 3)"))))
