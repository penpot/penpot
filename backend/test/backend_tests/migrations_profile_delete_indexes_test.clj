;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-profile-delete-indexes-test
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.migrations :as migrations]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)

(def ^:private migration-name "0160-add-profile-delete-indexes")
(def ^:private resource-path "app/migrations/sql/0160-add-profile-delete-indexes.sql")

(def ^:private old-schema
  "CREATE TABLE profile (id uuid PRIMARY KEY);
   CREATE TABLE project_profile_rel (profile_id uuid REFERENCES profile(id) ON DELETE CASCADE);
   CREATE TABLE team_profile_rel (profile_id uuid REFERENCES profile(id) ON DELETE CASCADE);
   CREATE TABLE team_project_profile_rel (profile_id uuid REFERENCES profile(id) ON DELETE CASCADE);
   CREATE TABLE comment_thread_status (profile_id uuid REFERENCES profile(id) ON DELETE CASCADE);
   CREATE TABLE team_invitation (created_by uuid REFERENCES profile(id) ON DELETE SET NULL);")

(defn- with-schema [f]
  (let [schema (str "test_profile_indexes_" (subs (str (uuid/next)) 0 8))]
    (with-open [conn (db/open th/*pool*)]
      (try
        (db/exec! conn [(str "CREATE SCHEMA " schema)])
        (db/exec! conn [(str "SET search_path TO " schema)])
        (db/exec! conn [old-schema])
        (f conn)
        (finally
          (db/exec! conn ["RESET search_path"])
          (db/exec! conn [(str "DROP SCHEMA IF EXISTS " schema " CASCADE")]))))))

(defn- run-sql [conn]
  (db/exec! conn [(slurp (io/resource resource-path))]))

(defn- get-indexes [conn]
  (db/exec! conn ["SELECT c.relname AS name, t.relname AS table_name,
                          pg_get_indexdef(i.indexrelid, 1, true) AS first_key,
                          pg_get_expr(i.indpred, i.indrelid) AS predicate,
                          i.indisvalid AS valid, i.indisready AS ready,
                          i.indisunique AS unique_index, am.amname AS method
                     FROM pg_index i
                     JOIN pg_class c ON c.oid = i.indexrelid
                     JOIN pg_class t ON t.oid = i.indrelid
                     JOIN pg_am am ON am.oid = c.relam
                    WHERE t.relnamespace = current_schema()::regnamespace
                      AND NOT i.indisprimary AND t.relname <> 'migrations'
                    ORDER BY c.relname"]))

(def ^:private expected-indexes
  [{:name "comment_thread_status__profile_id__idx" :table-name "comment_thread_status" :first-key "profile_id" :valid true :ready true :unique-index false :method "btree"}
   {:name "project_profile_rel__profile_id__idx" :table-name "project_profile_rel" :first-key "profile_id" :valid true :ready true :unique-index false :method "btree"}
   {:name "team_invitation__created_by__idx" :table-name "team_invitation" :first-key "created_by" :predicate "(created_by IS NOT NULL)" :valid true :ready true :unique-index false :method "btree"}
   {:name "team_profile_rel__profile_id__idx" :table-name "team_profile_rel" :first-key "profile_id" :valid true :ready true :unique-index false :method "btree"}
   {:name "team_project_profile_rel__profile_id__idx" :table-name "team_project_profile_rel" :first-key "profile_id" :valid true :ready true :unique-index false :method "btree"}])

(t/deftest creates-profile-indexes-on-upgrade
  (with-schema
    (fn [conn]
      (run-sql conn)
      (t/is (= expected-indexes (get-indexes conn))))))

(t/deftest accepts-a-concurrently-prebuilt-index
  (with-schema
    (fn [conn]
      (db/exec! conn ["CREATE INDEX CONCURRENTLY project_profile_rel__profile_id__idx ON project_profile_rel (profile_id)"])
      (let [before (:oid (db/exec-one! conn ["SELECT 'project_profile_rel__profile_id__idx'::regclass::oid AS oid"]))]
        (run-sql conn)
        (t/is (= before (:oid (db/exec-one! conn ["SELECT 'project_profile_rel__profile_id__idx'::regclass::oid AS oid"]))))
        (t/is (= expected-indexes (get-indexes conn)))))))

(t/deftest existing-name-is-not-definition-validation
  (with-schema
    (fn [conn]
      (db/exec! conn ["CREATE INDEX project_profile_rel__profile_id__idx ON team_profile_rel (profile_id)"])
      (run-sql conn)
      (t/is (= "team_profile_rel" (:table-name (second (get-indexes conn))))))))

(t/deftest preserves-profile-delete-actions
  (with-schema
    (fn [conn]
      (let [id (uuid/next)]
        (db/exec! conn ["INSERT INTO profile VALUES (?)" id])
        (db/exec! conn ["INSERT INTO project_profile_rel VALUES (?)" id])
        (db/exec! conn ["INSERT INTO team_profile_rel VALUES (?)" id])
        (db/exec! conn ["INSERT INTO team_project_profile_rel VALUES (?)" id])
        (db/exec! conn ["INSERT INTO comment_thread_status VALUES (?)" id])
        (db/exec! conn ["INSERT INTO team_invitation VALUES (?)" id])
        (run-sql conn)
        (db/exec! conn ["DELETE FROM profile WHERE id = ?" id])
        (t/is (= {:projects 0 :teams 0 :team-projects 0 :statuses 0 :invitations 1}
                 (db/exec-one! conn ["SELECT (SELECT count(*) FROM project_profile_rel) AS projects, (SELECT count(*) FROM team_profile_rel) AS teams, (SELECT count(*) FROM team_project_profile_rel) AS team_projects, (SELECT count(*) FROM comment_thread_status) AS statuses, (SELECT count(*) FROM team_invitation WHERE created_by IS NULL) AS invitations"])))))))

(t/deftest registered-after-previous-migration
  (let [names (mapv :name migrations/migrations)]
    (t/is (= ["0159-consumer-generalization" migration-name]
             (->> names
                  (drop-while #(not= % "0159-consumer-generalization"))
                  (take 2))))
    (t/is (some? (io/resource resource-path)))))

(t/deftest failed-migration-is-not-recorded
  (with-schema
    (fn [conn]
      (mg/setup! conn)
      (db/exec! conn ["DROP TABLE team_invitation"])
      ;; Pin the step instead of taking the last migration: the scratch schema
      ;; reproduces what `0160` needs, and the assertions below are about it.
      (t/is (thrown? Exception
                     (mg/migrate! conn {:name "test"
                                        :steps [{:name migration-name
                                                 :fn (mg/resource resource-path)}]})))
      (t/is (empty? (db/exec! conn ["SELECT * FROM migrations WHERE module = 'test' AND step = ?" migration-name])))
      (t/is (empty? (get-indexes conn))))))

(t/deftest fixture-startup-applied-migration
  (t/is (some? (db/exec-one! th/*pool* ["SELECT step FROM migrations WHERE module = 'main' AND step = ?" migration-name]))))
