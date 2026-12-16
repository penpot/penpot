;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.kitchen.conformance
  "Conformance checks of the backend parts of Kitchen experiments. The
  weaver generates, for each experiment with commands or migrations, a
  suite that calls them with the experiment's id; they read what the
  woven build lists for it.

  - Commands: each name has the experiment's prefix, and a call fails
    with `:experiment-not-active` while the experiment is off and gets
    past that check while it is on.
  - Params: each key the experiment adds to a core command reaches the
    command while the experiment is on, and is dropped while it is off.
  - Migrations: they run on a database without them and again on one
    with them, create nothing outside the experiment's schema, and
    every reference to a core table deletes on cascade."
  (:require
   [app.common.kitchen :as ckit]
   [app.common.kitchen.data :as data]
   [app.common.kitchen.runtime :as ckr]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.db :as db]
   [app.kitchen.backend :as backend]
   [app.kitchen.migrations :as kmg]
   [app.kitchen.rpc :as krpc]
   [app.rpc :as-alias rpc]
   [app.util.services :as sv]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

;; ---- Commands

(defn get-commands
  "Returns the names of the commands of the experiment `id`, as
  keywords, from the namespaces `commands` lists for it."
  ([id] (get-commands backend/commands id))
  ([commands id]
   (for [{:keys [experiment namespace]} commands
         :when (= experiment id)
         [_ mdata] (sv/scan-ns namespace)]
     (keyword (::sv/name mdata)))))

(defn- get-headers
  [id active?]
  (if active?
    {ckit/experiments-header (ckit/encode-active-experiments {id :default})}
    {}))

(defn- call-command
  "Calls `command` with params generated from its schema, as a request
  with or without the experiment `id` active."
  [command id active? profile-id]
  (let [[mdata]  (get-in th/*system* [::rpc/methods command])
        schema   (or (::sm/params mdata) [:map])
        params   (sg/generate schema)
        request  (assoc (th/make-dummy-request {:headers (get-headers id active?)})
                        :params (sm/encode schema params sm/json-transformer))]
    (binding [ckr/*active* (if active? {id :default} {})]
      (th/command! (with-meta (assoc params
                                     ::th/type command
                                     ::rpc/profile-id profile-id)
                     {:app.http/request request})))))

(defn- not-active?
  [out]
  (and (= :restriction (th/ex-type (:error out)))
       (= :experiment-not-active (th/ex-code (:error out)))))

(defn check-commands
  "Checks each command of the experiment `id` (see the namespace doc)."
  ([id] (check-commands backend/commands id))
  ([commands id]
   (let [profile (th/create-profile* 1 {:is-active true})
         prefix  (krpc/get-command-prefix id)
         names   (get-commands commands id)]
     (when (empty? names)
       (t/is (empty? names) "the experiment has no commands"))
     (doseq [command names]
       (t/testing (name command)
         (t/is (.startsWith (name command) prefix)
               (str (name command) " starts with " prefix))
         (t/is (not-active? (call-command command id false (:id profile)))
               "fails while the experiment is off")
         (t/is (not (not-active? (call-command command id true (:id profile))))
               "gets past the check while the experiment is on"))))))

;; ---- Params

(defn- get-params-validation
  []
  @(requiring-resolve 'app.rpc/wrap-params-validation))

(defn- send-params
  "Returns the params `command` receives for a request with its own
  params, generated, and `key` set to `value`, with `active` the
  request's active set."
  [command key schema value active]
  (let [[mdata]  (get-in th/*system* [::rpc/methods command])
        core     (or (::sm/params mdata) [:map])
        params   (sg/generate core)
        received (volatile! nil)
        probe    ((get-params-validation) {} (fn [_ params] (vreset! received params) nil) mdata)
        request  {:params (assoc (sm/encode core params sm/json-transformer)
                                 key (sm/encode schema value sm/json-transformer))}]
    (binding [ckr/*active* active]
      (probe {} (with-meta params {:app.http/request request})))
    @received))

(defn- check-param
  [command key schema id]
  (t/testing (str (name command) " " key)
    (t/is (some? (get-in th/*system* [::rpc/methods command]))
          (str (name command) " is a command"))
    (let [value (sg/generate schema)]
      (t/is (= value (get (send-params command key schema value {id :default}) key))
            "reaches the command while the experiment is on")
      (t/is (not (contains? (send-params command key schema value {}) key))
            "is dropped while the experiment is off"))))

(defn check-params
  "Checks each key the experiment `id` adds to core's commands (see the
  namespace doc)."
  ([id] (check-params data/contributions id))
  ([contributions id]
   (let [params (for [{:keys [experiment data]} contributions
                      :when (= experiment id)
                      [command params] (:rpc-params data)
                      [key schema] params]
                  [command key schema])]
     (when (empty? params)
       (t/is (empty? params) "the experiment adds no params"))
     (doseq [[command key schema] params]
       (check-param command key schema id)))))

;; ---- Migrations

(defn- get-columns
  "Returns the `[schema table column]` of every column outside the
  experiments' schemas."
  []
  (->> (db/exec! th/*pool* [(str "SELECT table_schema, table_name, column_name"
                                 "  FROM information_schema.columns"
                                 " WHERE table_schema NOT LIKE 'exp\\_%'"
                                 "   AND table_schema NOT IN ('pg_catalog', 'information_schema')")])
       (map (juxt :table-schema :table-name :column-name))
       (set)))

(defn- get-steps
  [id]
  (->> (db/exec! th/*pool* ["SELECT step FROM migrations WHERE module = ? ORDER BY step"
                            (kmg/get-module-name id)])
       (mapv :step)))

(defn- get-references
  "Returns the foreign keys of tables in `schema` to tables outside it,
  with their delete rule."
  [schema]
  (db/exec! th/*pool* [(str "SELECT c.conname AS name, c.confdeltype AS rule, ft.relname AS target"
                            "  FROM pg_constraint c"
                            "  JOIN pg_class t ON t.oid = c.conrelid"
                            "  JOIN pg_namespace n ON n.oid = t.relnamespace"
                            "  JOIN pg_class ft ON ft.oid = c.confrelid"
                            "  JOIN pg_namespace fn ON fn.oid = ft.relnamespace"
                            " WHERE c.contype = 'f' AND n.nspname = ? AND fn.nspname <> ?")
                       schema schema]))

(defn- drop-schema
  [id]
  (db/exec! th/*pool* [(str "DROP SCHEMA IF EXISTS " (kmg/get-schema-name id) " CASCADE")])
  (db/exec! th/*pool* ["DELETE FROM migrations WHERE module = ?" (kmg/get-module-name id)]))

(defn check-migrations
  "Checks the migrations of the experiment `id` (see the namespace
  doc). Drops its schema first."
  ([id] (check-migrations backend/migrations id))
  ([migrations id]
   (if-let [entry (some #(when (= id (:experiment %)) %) migrations)]
     (let [schema (kmg/get-schema-name id)
           names  (mapv :name (:steps entry))]
       (drop-schema id)
       (let [before (get-columns)]
         (kmg/migrate th/*pool* [entry])
         (t/is (= names (get-steps id)) "every step runs on a database without them")
         (t/is (= before (get-columns)) "nothing changes outside the experiment's schema"))
       (kmg/migrate th/*pool* [entry])
       (t/is (= names (get-steps id)) "no step runs twice")
       (doseq [{:keys [name rule target]} (get-references schema)]
         (t/is (= "c" (str rule))
               (str name " to " target " deletes on cascade"))))
     (t/is true "the experiment has no migrations"))))
