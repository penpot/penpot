;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.kitchen-migrations-test
  "The SQL migrations of Kitchen experiments, each in its own schema."
  (:require
   [app.db :as db]
   [app.kitchen.migrations :as kmg]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(def ^:private migrations
  [{:experiment :demo
    :steps [{:name "0001-add-note" :resource "kitchen/demo/0001-add-note.sql"}
            {:name "0002-add-note-index" :resource "kitchen/demo/0002-add-note-index.sql"}]}])

(defn- drop-demo-schema
  [next]
  (let [clean (fn []
                (db/exec! th/*pool* ["DROP SCHEMA IF EXISTS exp_demo CASCADE"])
                (db/exec! th/*pool* ["DELETE FROM migrations WHERE module = 'exp.demo'"]))]
    (clean)
    (try
      (next)
      (finally
        (clean)))))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (fn [next] (th/database-reset #(drop-demo-schema next))))

(defn- get-tables
  [schema]
  (->> (db/exec! th/*pool* ["SELECT table_name FROM information_schema.tables WHERE table_schema = ?" schema])
       (map :table-name)
       (set)))

(t/deftest an-experiment-s-steps-run-in-its-own-schema
  (kmg/migrate th/*pool* migrations)
  (t/is (= #{"note"} (get-tables "exp_demo")))
  (t/is (not (contains? (get-tables "public") "note")))
  (t/is (= ["0001-add-note" "0002-add-note-index"]
           (->> (db/exec! th/*pool* ["SELECT step FROM migrations WHERE module = 'exp.demo' ORDER BY step"])
                (map :step)))))

(t/deftest a-step-runs-once
  (let [profile (th/create-profile* 1)]
    (kmg/migrate th/*pool* migrations)
    (db/exec! th/*pool* ["INSERT INTO exp_demo.note (profile_id, body) VALUES (?, 'kept')" (:id profile)])
    ;; The steps don't create their table if missing: running them again would fail
    (kmg/migrate th/*pool* migrations)
    (t/is (= ["kept"] (map :body (db/exec! th/*pool* ["SELECT body FROM exp_demo.note"]))))))

(t/deftest deleting-a-core-row-an-experiment-references-deletes-the-experiment-s-row
  (let [profile (th/create-profile* 1)]
    (kmg/migrate th/*pool* migrations)
    (db/exec! th/*pool* ["INSERT INTO exp_demo.note (profile_id, body) VALUES (?, 'gone')" (:id profile)])
    (th/db-force-delete :profile {:id (:id profile)})
    (t/is (= [] (db/exec! th/*pool* ["SELECT body FROM exp_demo.note"])))))
