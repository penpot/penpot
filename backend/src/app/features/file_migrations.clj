;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.file-migrations
  "Backend specific code for file migrations. Implemented as permanent feature of files."
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.files.migrations :as fmg]
   [app.db :as db]
   [app.db.sql :as-alias sql]))

(def sql:applied-migrations-column
  "An ordered array for a file ID expression in a SELECT list."
  "ARRAY(SELECT name FROM file_migration WHERE file_id = %s ORDER BY created_at ASC) AS migrations")

(defn decode-applied-migrations
  [file]
  (update file :migrations #(not-empty (db/decode-pgarray % (d/ordered-set)))))

(def ^:private sql:get-file-migrations
  (str "SELECT " (format sql:applied-migrations-column "?")))

(defn resolve-applied-migrations
  [cfg {:keys [id] :as file}]
  (let [{:keys [migrations]} (db/exec-one! cfg [sql:get-file-migrations id])]
    (decode-applied-migrations (assoc file :migrations migrations))))

(defn upsert-migrations!
  "Persist or update file migrations. Return the updated/inserted number
  of rows"
  [cfg {:keys [id] :as file}]
  (let [conn       (db/get-connection cfg)
        migrations (or (-> file meta ::fmg/migrated)
                       (-> file :migrations))
        columns    [:file-id :name]
        rows       (->> migrations
                        (mapv (fn [name] [id name]))
                        (not-empty))]

    (when-not rows
      (ex/raise :type :internal
                :code :missing-migrations
                :hint "no migrations available on file"))

    (-> (db/insert-many! conn :file-migration columns rows
                         {::db/return-keys false
                          ::sql/on-conflict-do-nothing true})
        (db/get-update-count))))

(defn reset-migrations!
  "Replace file migrations"
  [cfg {:keys [id] :as file}]
  (db/delete! cfg :file-migration {:file-id id})
  (upsert-migrations! cfg file))
