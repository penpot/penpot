;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen.migrations
  "The SQL migrations of the Kitchen experiments installed in this
  build. Each experiment gets a PostgreSQL schema of its own,
  `exp_<id>`, and its steps run there, as the module `exp.<id>` of the
  `migrations` table, after core's. The weaver checks that the steps
  stay in that schema (see `kitchen.sql`). A schema stays when its
  experiment leaves the registry."
  (:require
   [app.common.data.macros :as dm]
   [app.common.logging :as l]
   [app.db :as db]
   [app.kitchen.backend :as backend]
   [app.util.migrations :as mg]
   [clojure.java.io :as io]
   [cuerdas.core :as str]
   [integrant.core :as ig]
   [next.jdbc :as jdbc]))

(defn get-schema-name
  "Returns the PostgreSQL schema of the experiment `id`."
  [id]
  (str "exp_" (str/replace (name id) "-" "_")))

(defn get-module-name
  "Returns the module of the experiment `id` in the `migrations` table."
  [id]
  (str "exp." (name id)))

(defn- get-step
  "Returns the migration step of `step`, `{:name :resource}`, that runs
  its SQL with the experiment's schema first in the `search_path`. The
  steps of a module run in one transaction, which `SET LOCAL` lasts."
  [schema {:keys [name resource]}]
  {:name name
   :fn (fn [conn]
         (jdbc/execute! conn [(str "SET LOCAL search_path TO " schema ", public")])
         (jdbc/execute! conn [(slurp (io/resource resource))])
         true)})

(defn migrate
  "Runs the steps of each of `migrations`, `{:experiment :steps}` (see
  `app.kitchen.backend`), that haven't run, each experiment in its own
  schema."
  [pool migrations]
  (dm/with-open [conn (db/open pool)]
    (mg/setup! conn)
    (doseq [{:keys [experiment steps]} migrations]
      (let [schema (get-schema-name experiment)]
        (jdbc/execute! conn [(str "CREATE SCHEMA IF NOT EXISTS " schema)])
        (mg/migrate! conn {:name  (get-module-name experiment)
                           :steps (mapv #(get-step schema %) steps)})))))

(defmethod ig/assert-key ::migrations
  [_ {:keys [::db/pool]}]
  (assert (db/pool? pool) "expected valid pool"))

(defmethod ig/init-key ::migrations
  [_ {:keys [::db/pool]}]
  (when (and (seq backend/migrations) (not (db/read-only? pool)))
    (l/inf :hint "kitchen: running the experiments' migrations"
           :experiments (count backend/migrations))
    (migrate pool backend/migrations))
  nil)
