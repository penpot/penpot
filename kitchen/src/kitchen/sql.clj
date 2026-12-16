;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.sql
  "Checks on an experiment's SQL migrations, read as text.

  Each experiment gets a PostgreSQL schema of its own, `exp_<id>`, and
  its migrations run with it first in the `search_path`. The checks keep
  a migration to its schema: it may create and change only its own
  tables, name no other schema, and reference a core table only with
  `ON DELETE CASCADE`, so deleting a core row never fails because of an
  experiment. A text check can be fooled: it is a guard against
  mistakes, not against an author who means harm."
  (:require
   [clojure.string :as str]))

(defn get-schema-name
  "Returns the PostgreSQL schema of the experiment `id`."
  [id]
  (str "exp_" (str/replace id "-" "_")))

(def ^:private step-pattern
  #"(\d{4})-[a-z0-9]+(-[a-z0-9]+)*\.sql")

(defn get-step-name
  "Returns the step name of a migration file name, like `0001-add-reaction`
  for `0001-add-reaction.sql`, or nil when the name isn't numbered."
  [file-name]
  (when (re-matches step-pattern file-name)
    (str/replace file-name #"\.sql$" "")))

(defn- strip-comments
  [text]
  (-> text
      (str/replace #"(?s)/\*.*?\*/" " ")
      (str/replace #"--[^\n]*" " ")))

(def ^:private forbidden
  "Statements a migration can't hold, with the reason."
  [[#"(?i)\b(create|alter|drop)\s+schema\b" "creates, changes or drops a schema"]
   [#"(?i)\bset\s+(local\s+|session\s+)?(search_path|role|session\s+authorization)\b" "changes the search_path or the role"]
   [#"(?i)\b(grant|revoke)\b" "grants or revokes privileges"]
   [#"(?i)\b(create|alter|drop)\s+(extension|role|user|database|event\s+trigger|publication|subscription)\b" "manages the database itself"]
   [#"(?i)\balter\s+system\b" "manages the database itself"]
   [#"(?i)\bcopy\b" "copies data in or out of the server"]
   [#"(?i)\bdo\s+\$" "runs an anonymous code block"]
   [#"(?i)\bsecurity\s+definer\b" "defines a function with its owner's privileges"]])

(def ^:private table
  "A table name, with an optional schema before it: the group is the
  table. `get-qualified-names` checks the schema."
  "(?:[a-z_][a-z0-9_]*\\s*\\.\\s*)?([a-z_][a-z0-9_]*)")

(defn- table-pattern
  "Returns the case-insensitive pattern of `before` followed by a table."
  [before]
  (re-pattern (str "(?i)" before table)))

(defn- get-created-tables
  [text]
  (into #{}
        (map (comp str/lower-case second))
        (re-seq (table-pattern "\\bcreate\\s+table\\s+(?:if\\s+not\\s+exists\\s+)?") text)))

(def ^:private target-patterns
  "Statements that change a table, with the group that names it."
  [(table-pattern "\\b(?:alter|drop)\\s+table\\s+(?:if\\s+exists\\s+)?(?:only\\s+)?")
   (table-pattern "\\btruncate\\s+(?:table\\s+)?")
   (table-pattern "\\binsert\\s+into\\s+")
   (re-pattern (str "(?i)\\bupdate\\s+(?:only\\s+)?" table "\\s+set\\b"))
   (table-pattern "\\bdelete\\s+from\\s+(?:only\\s+)?")
   (table-pattern "\\bcreate\\s+(?:unique\\s+)?index\\s+(?:concurrently\\s+)?(?:if\\s+not\\s+exists\\s+)?(?:[a-z_][a-z0-9_]*\\s+)?on\\s+(?:only\\s+)?")
   (table-pattern "\\bcreate\\s+(?:or\\s+replace\\s+)?(?:constraint\\s+)?trigger\\s+[a-z_][a-z0-9_]*\\s+.*?\\bon\\s+")])

(defn- get-qualified-names
  "Returns the schemas `text` names in qualified names, `schema.name`."
  [text]
  (let [text (str/replace text #"'[^']*'" "''")]
    (into #{}
          (map (comp str/lower-case second))
          (re-seq #"(?i)\b([a-z_][a-z0-9_]*)\s*\.\s*[a-z_\"]" text))))

(defn- get-reference-problems
  [file own text]
  (for [[_ name rest] (re-seq (re-pattern (str "(?i)\\breferences\\s+" table "\\s*(?:\\([^)]*\\))?([^,;]*)")) text)
        :let [name (str/lower-case name)]
        :when (and (not (contains? own name))
                   (not (re-find #"(?i)\bon\s+delete\s+cascade\b" rest)))]
    (str file ": the reference to core's " name " must be ON DELETE CASCADE")))

(defn get-problems
  "Returns the problems of the experiment `id`'s migrations, as
  sentences. `steps` are `[file-name text]` in order."
  [id steps]
  (let [schema (get-schema-name id)
        texts  (mapv (fn [[file text]] [file (strip-comments text)]) steps)
        own    (into #{} (mapcat (comp get-created-tables second)) texts)]
    (vec
     (concat
      (for [[file _] steps
            :when (nil? (get-step-name file))]
        (str file " must be named as a numbered step, like 0001-add-reaction.sql"))
      (for [[file text]      texts
            [pattern reason] forbidden
            :when (re-find pattern text)]
        (str file " " reason))
      (for [[file text] texts
            other       (get-qualified-names text)
            :when (not= other schema)]
        (str file " names the schema " other "; it may only use its own, " schema))
      (for [[file text] texts
            pattern     target-patterns
            [_ name]    (re-seq pattern text)
            :let [name (str/lower-case name)]
            :when (not (contains? own name))]
        (str file " changes " name ", a table the experiment doesn't create"))
      (mapcat (fn [[file text]] (get-reference-problems file own text)) texts)))))
