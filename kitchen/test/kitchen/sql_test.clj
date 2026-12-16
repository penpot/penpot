;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.sql-test
  (:require
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.sql :as sql]))

(def ^:private create-reaction
  (str "-- One row per person and emoji\n"
       "CREATE TABLE reaction (\n"
       "  comment_id uuid NOT NULL REFERENCES comment(id) ON DELETE CASCADE,\n"
       "  profile_id uuid NOT NULL REFERENCES profile (id) ON DELETE CASCADE DEFERRABLE,\n"
       "  emoji text NOT NULL,\n"
       "  created_at timestamptz NOT NULL DEFAULT now(),\n"
       "  PRIMARY KEY (comment_id, profile_id, emoji)\n"
       ");\n\n"
       "CREATE INDEX reaction__profile_id__idx ON reaction (profile_id);\n"))

(defn- problems-of
  [& steps]
  (sql/get-problems "comment-reactions" (vec steps)))

(defn- mentions?
  [problems text]
  (some #(str/includes? % text) problems))

(t/deftest the-schema-name-replaces-hyphens
  (t/is (= "exp_comment_reactions" (sql/get-schema-name "comment-reactions"))))

(t/deftest step-names-are-numbered
  (t/is (= "0001-add-reaction" (sql/get-step-name "0001-add-reaction.sql")))
  (t/is (nil? (sql/get-step-name "add-reaction.sql"))))

(t/deftest a-migration-of-its-own-tables-has-no-problems
  (t/is (= [] (problems-of ["0001-add-reaction.sql" create-reaction]
                           ["0002-add-column.sql" "ALTER TABLE reaction ADD COLUMN kind text;\n"]
                           ["0003-qualified.sql" "CREATE INDEX x ON exp_comment_reactions.reaction (emoji);\n"]))))

(t/deftest a-step-file-must-be-numbered
  (t/is (mentions? (problems-of ["add-reaction.sql" create-reaction]) "numbered step")))

(t/deftest a-migration-cannot-change-core-tables
  (t/is (mentions? (problems-of ["0001-a.sql" "ALTER TABLE comment ADD COLUMN label text;"])
                   "changes comment, a table the experiment doesn't create"))
  (t/is (mentions? (problems-of ["0001-a.sql" "DROP TABLE profile;"]) "changes profile"))
  (t/is (mentions? (problems-of ["0001-a.sql" "DELETE FROM file;"]) "changes file"))
  (t/is (mentions? (problems-of ["0001-a.sql" "CREATE INDEX i ON comment (content);"]) "changes comment")))

(t/deftest a-migration-cannot-name-another-schema
  (t/is (mentions? (problems-of ["0001-a.sql" "CREATE TABLE public.reaction (id uuid);"])
                   "names the schema public"))
  (t/is (mentions? (problems-of ["0001-a.sql" "CREATE TABLE exp_other.reaction (id uuid);"])
                   "names the schema exp_other")))

(t/deftest a-reference-to-a-core-table-cascades
  (t/is (mentions? (problems-of ["0001-a.sql" "CREATE TABLE r (c uuid REFERENCES comment(id));"])
                   "the reference to core's comment must be ON DELETE CASCADE"))
  (t/is (mentions? (problems-of ["0001-a.sql" "CREATE TABLE r (c uuid REFERENCES comment(id) ON DELETE SET NULL);"])
                   "ON DELETE CASCADE")))

(t/deftest a-migration-cannot-manage-the-database
  (doseq [text ["CREATE SCHEMA other;" "SET search_path TO public;" "SET LOCAL role postgres;"
                "GRANT ALL ON comment TO x;" "CREATE EXTENSION plpython3u;"
                "COPY reaction TO '/tmp/x';" "DO $$ BEGIN END $$;"]]
    (t/is (seq (problems-of ["0001-a.sql" text])) text)))

(t/deftest comments-and-strings-do-not-count
  (t/is (= [] (problems-of ["0001-a.sql" (str "-- ALTER TABLE comment\n/* DROP TABLE file; */\n"
                                              "CREATE TABLE note (body text DEFAULT 'see public.x');\n")]))))
