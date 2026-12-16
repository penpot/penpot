;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-storage-object-fillfactor-test
  "Covers 0162-mod-storage-object-fillfactor: the reserve that `0127` set for
  HOT updates, which this table never performs, goes back to the default 100.
  The scratch schema reproduces the old shape, so the SQL is exercised
  whatever the ambient test database already has."
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.migrations :as migrations]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)

(def ^:private migration-name "0162-mod-storage-object-fillfactor")
(def ^:private resource-path "app/migrations/sql/0162-mod-storage-object-fillfactor.sql")

(def ^:private old-schema
  "CREATE TABLE storage_object (
     id uuid PRIMARY KEY,
     created_at timestamptz NOT NULL DEFAULT now(),
     deleted_at timestamptz NULL DEFAULT NULL,
     size bigint NOT NULL DEFAULT 0,
     backend text NOT NULL,
     metadata jsonb NULL DEFAULT NULL,
     status text NOT NULL DEFAULT 'valid',
     touched_at timestamptz NULL DEFAULT NULL);
   CREATE INDEX storage_object__id_touched_at__idx
       ON storage_object (touched_at, id) WHERE touched_at IS NOT NULL;
   CREATE INDEX storage_object__status_created_at__idx
       ON storage_object (status, created_at) WHERE status = 'pending';
   ALTER TABLE storage_object SET (fillfactor = 60);")

(defn- with-schema
  [f]
  (let [schema (str "test_storage_object_ff_" (subs (str (uuid/next)) 0 8))]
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

(defn- fillfactor
  [conn]
  (:fillfactor
   (db/exec-one! conn ["SELECT (regexp_match(reloptions::text, 'fillfactor=(\\d+)'))[1]::int AS fillfactor
                          FROM pg_class
                         WHERE oid = 'storage_object'::regclass"])))

(t/deftest resets-the-fillfactor-and-is-idempotent
  (with-schema
    (fn [conn]
      (t/testing "the old shape starts at 60"
        (t/is (= 60 (fillfactor conn))))
      (run-sql conn)
      (t/testing "the fillfactor is 100"
        (t/is (= 100 (fillfactor conn))))
      (t/testing "running the step again changes nothing"
        (run-sql conn)
        (t/is (= 100 (fillfactor conn)))))))

(t/deftest registered-after-previous-migration
  (let [names (mapv :name migrations/migrations)]
    (t/is (= ["0161-mod-file-table-cleanup" migration-name]
             (->> names
                  (drop-while #(not= % "0161-mod-file-table-cleanup"))
                  (take 2))))
    (t/is (some? (io/resource resource-path)))))

(t/deftest fixture-startup-applied-migration
  (t/is (some? (db/exec-one! th/*pool* ["SELECT step
                                           FROM migrations
                                          WHERE module = 'main'
                                            AND step = ?"
                                        migration-name]))))
