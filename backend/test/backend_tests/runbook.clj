;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.runbook
  (:require
   [app.db :as db]
   [clojure.string :as str]))

(defn get-sql
  [heading replacements]
  (let [sql (->> (slurp "../operations/2.21.0-unified.md")
                 str/split-lines
                 (drop-while #(not= heading %))
                 rest
                 (take-while #(not (str/starts-with? % "#")))
                 (drop-while #(not= "```sql" %))
                 rest
                 (take-while #(not= "```" %))
                 (str/join "\n"))]
    (when (str/blank? sql)
      (throw (ex-info "No SQL block under runbook heading" {:heading heading})))
    (reduce-kv str/replace sql replacements)))

(defn get-statements
  [heading replacements]
  (->> (str/split (get-sql heading replacements) #";")
       (map str/trim)
       (remove str/blank?)
       vec))

(defn run-transaction
  "Run the documented transaction on one connection, returning its last result
  before COMMIT (or ROLLBACK in a rollback test)."
  [cfg statements & {:keys [rollback]}]
  (let [statements (if rollback (conj (pop statements) "ROLLBACK") statements)]
    (db/run! cfg
             (fn [cfg]
               (try
                 (let [results (mapv #(db/exec! cfg [%]) statements)]
                   (peek (pop results)))
                 (catch Throwable cause
                   (db/exec! cfg ["ROLLBACK"])
                   (throw cause)))))))
