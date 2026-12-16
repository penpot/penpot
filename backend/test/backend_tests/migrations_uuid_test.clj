;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-uuid-test
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [next.jdbc :as jdbc]))

(t/use-fixtures :once th/state-init)

(def ^:private uuid-tables
  ["access_token" "audit_log" "comment" "comment_thread" "file"
   "file_change" "file_media_object" "profile" "project"
   "project_profile_rel" "scheduled_task_history" "share_link"
   "storage_object" "task" "team" "team_access_request"
   "team_font_variant" "team_invitation" "team_profile_rel"
   "team_project_profile_rel" "usage_quote"])

(defn- with-isolated-schema
  [f]
  (let [schema (str "test_uuid_" (subs (str (uuid/next)) 0 8))]
    (jdbc/with-transaction [conn th/*pool* {:rollback-only true}]
      (db/exec! conn [(str "CREATE SCHEMA " schema)])
      (db/exec! conn [(str "SET LOCAL search_path TO " schema ", pg_catalog")])
      (f conn schema))))

(defn- get-extension-schema
  [conn]
  (:schema
   (first (db/exec! conn ["SELECT n.nspname AS schema
                             FROM pg_extension e
                             JOIN pg_namespace n ON n.oid = e.extnamespace
                            WHERE e.extname = 'uuid-ossp'"]))))

(defn- check-defaults
  [conn schema]
  (let [rows (db/exec! conn ["SELECT table_name, column_default
                                FROM information_schema.columns
                               WHERE table_schema = ? AND column_name = 'id'"
                             schema])]
    (t/is (= (set uuid-tables) (set (map :table-name rows))))
    (t/is (every? #(= "gen_random_uuid()" (:column-default %)) rows))
    (doseq [table uuid-tables]
      (t/is (uuid? (:id (first (db/exec! conn [(str "INSERT INTO " table
                                                    " DEFAULT VALUES RETURNING id")]))))))))

(defn- create-legacy-tables
  [conn]
  (doseq [table uuid-tables]
    (db/exec! conn [(str "CREATE TABLE " table
                         " (id uuid DEFAULT uuid_generate_v4())")])))

(t/deftest mark-only-files-in-the-zero-uuid-team-as-shared
  (with-isolated-schema
    (fn [conn _]
      (db/exec! conn ["CREATE TABLE project (id uuid PRIMARY KEY, team_id uuid NOT NULL);
                       CREATE TABLE file (id uuid PRIMARY KEY, project_id uuid NOT NULL);
                       INSERT INTO project VALUES
                         ('10000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000000'),
                         ('10000000-0000-0000-0000-000000000002', '20000000-0000-0000-0000-000000000001');
                       INSERT INTO file VALUES
                         ('30000000-0000-0000-0000-000000000001', '10000000-0000-0000-0000-000000000001'),
                         ('30000000-0000-0000-0000-000000000002', '10000000-0000-0000-0000-000000000002')"])
      ((mg/resource "app/migrations/sql/0013-mark-files-shareable.sql") conn)
      (t/is (= [true false]
               (mapv :is-shared (db/exec! conn ["SELECT is_shared FROM file ORDER BY id"])))))))

(t/deftest replace-legacy-defaults-with-an-existing-extension
  (with-isolated-schema
    (fn [conn schema]
      ;; Never drop an extension belonging to the surrounding database.
      (when-not (get-extension-schema conn)
        (db/exec! conn [(str "CREATE EXTENSION \"uuid-ossp\" WITH SCHEMA " schema)]))
      (let [extension-schema (get-extension-schema conn)]
        (db/exec! conn ["SELECT set_config('search_path', format('%I, %I, pg_catalog', ?, ?), true)"
                        schema extension-schema])
        (create-legacy-tables conn)
        ((mg/resource "app/migrations/sql/0152-improve-uuid-defaults-and-drop-extension.sql") conn)
        (check-defaults conn schema)
        (t/is (= extension-schema (get-extension-schema conn)))))))

(t/deftest replace-defaults-without-extension-functions-in-the-search-path
  (with-isolated-schema
    (fn [conn schema]
      ;; Model legacy defaults without relying on an installed extension.
      (t/is (nil? (:function
                   (first (db/exec! conn ["SELECT to_regprocedure('uuid_generate_v4()') AS function"])))))
      (db/exec! conn ["CREATE FUNCTION uuid_generate_v4() RETURNS uuid
                       LANGUAGE sql AS 'SELECT gen_random_uuid()'"])
      (create-legacy-tables conn)
      ((mg/resource "app/migrations/sql/0152-improve-uuid-defaults-and-drop-extension.sql") conn)
      (check-defaults conn schema))))
