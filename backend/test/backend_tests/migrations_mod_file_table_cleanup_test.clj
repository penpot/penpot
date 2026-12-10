;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-mod-file-table-cleanup-test
  "Covers 0161-mod-file-table-cleanup: the dead indexes and columns of
  `file` are dropped, `file.data` stays and `fillfactor` becomes 100. The
  scratch schema reproduces the old shape, so the SQL is exercised whatever
  the ambient test database already has."
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.migrations :as migrations]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)

(def ^:private migration-name "0161-mod-file-table-cleanup")
(def ^:private resource-path "app/migrations/sql/0161-mod-file-table-cleanup.sql")

(def ^:private old-schema
  "CREATE TABLE file (
     id uuid PRIMARY KEY,
     project_id uuid,
     modified_at timestamptz,
     deleted_at timestamptz,
     has_media_trimmed boolean DEFAULT false,
     data bytea,
     data_ref_id uuid,
     data_backend text);
   CREATE INDEX file__project_id__idx ON file (project_id);
   CREATE INDEX file__modified_at__has_media_trimmed__idx ON file (modified_at)
     WHERE has_media_trimmed IS FALSE;
   CREATE INDEX file__modified_at__with__data__idx ON file (modified_at, id)
     WHERE data IS NOT NULL;
   CREATE INDEX file__deleted_at__idx ON file (deleted_at, id)
     WHERE deleted_at IS NOT NULL;
   CREATE INDEX file__data_ref_id__idx ON file (data_ref_id);
   CREATE INDEX tmp_file_mig ON file (id) WHERE data IS NOT NULL;
   ALTER TABLE file SET (fillfactor = 50);")

(defn- with-schema
  [f]
  (let [schema (str "test_file_cleanup_" (subs (str (uuid/next)) 0 8))]
    (with-open [conn (db/open th/*pool*)]
      (try
        (db/exec! conn [(str "CREATE SCHEMA " schema)])
        (db/exec! conn [(str "SET search_path TO " schema)])
        (db/exec! conn [old-schema])
        (f conn)
        (finally
          (db/exec! conn ["RESET search_path"])
          (db/exec! conn [(str "DROP SCHEMA IF EXISTS " schema " CASCADE")]))))))

(defn- run-sql
  [conn]
  (db/exec! conn [(slurp (io/resource resource-path))]))

(defn- file-columns
  [conn]
  (->> (db/exec! conn ["SELECT column_name
                          FROM information_schema.columns
                         WHERE table_schema = current_schema()
                           AND table_name = 'file'"])
       (map :column-name)
       set))

(defn- file-indexes
  [conn]
  (db/exec! conn ["SELECT c.relname AS name,
                          pg_get_indexdef(i.indexrelid, 1, true) AS first_key,
                          pg_get_expr(i.indpred, i.indrelid) AS predicate,
                          i.indisvalid AS valid,
                          i.indisready AS ready,
                          i.indisunique AS unique_index,
                          i.indisprimary AS primary_index,
                          am.amname AS method
                     FROM pg_index i
                     JOIN pg_class c ON c.oid = i.indexrelid
                     JOIN pg_class t ON t.oid = i.indrelid
                     JOIN pg_am am ON am.oid = c.relam
                    WHERE t.relnamespace = current_schema()::regnamespace
                      AND t.relname = 'file'
                    ORDER BY c.relname"]))

(def ^:private expected-indexes
  [{:name "file__deleted_at__idx"
    :first-key "deleted_at"
    :predicate "(deleted_at IS NOT NULL)"
    :valid true
    :ready true
    :unique-index false
    :primary-index false
    :method "btree"}
   {:name "file__modified_at__has_media_trimmed__idx"
    :first-key "modified_at"
    :predicate "(has_media_trimmed IS FALSE)"
    :valid true
    :ready true
    :unique-index false
    :primary-index false
    :method "btree"}
   {:name "file__project_id__idx"
    :first-key "project_id"
    :valid true
    :ready true
    :unique-index false
    :primary-index false
    :method "btree"}
   {:name "file_pkey"
    :first-key "id"
    :valid true
    :ready true
    :unique-index true
    :primary-index true
    :method "btree"}])

(t/deftest drops-dead-columns-and-indexes-and-sets-fillfactor
  (with-schema
    (fn [conn]
      (run-sql conn)
      (run-sql conn)
      (let [columns (file-columns conn)]
        (t/testing "the dead columns are gone and data stays"
          (t/is (not (contains? columns "data_ref_id")))
          (t/is (not (contains? columns "data_backend")))
          (t/is (contains? columns "data"))))
      (t/testing "only the live indexes remain"
        (t/is (= expected-indexes (file-indexes conn))))
      (t/testing "the fillfactor is 100"
        (t/is (:ok (db/exec-one! conn ["SELECT 'fillfactor=100' = ANY(reloptions) AS ok
                                          FROM pg_class
                                         WHERE oid = 'file'::regclass"])))))))

(t/deftest registered-after-previous-migration
  (let [names (mapv :name migrations/migrations)]
    (t/is (= ["0160-add-profile-delete-indexes" migration-name]
             (->> names
                  (drop-while #(not= % "0160-add-profile-delete-indexes"))
                  (take 2))))
    (t/is (some? (io/resource resource-path)))))

(t/deftest fixture-startup-applied-migration
  (t/is (some? (db/exec-one! th/*pool* ["SELECT step
                                           FROM migrations
                                          WHERE module = 'main'
                                            AND step = ?"
                                        migration-name]))))
