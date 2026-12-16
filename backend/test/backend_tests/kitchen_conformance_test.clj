;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.kitchen-conformance-test
  "The Kitchen conformance checks of backend parts, on a demo experiment
  that passes them and on ones that break them."
  (:require
   [app.db :as db]
   [app.kitchen.rpc :as krpc]
   [app.rpc :as-alias rpc]
   [backend-tests.helpers :as th]
   [backend-tests.kitchen.conformance :as conformance]
   [backend-tests.kitchen.demo-commands]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private commands
  [{:experiment :demo :namespace 'backend-tests.kitchen.demo-commands}])

(defn- get-methods
  "The demo commands as the woven `resolve-methods` serves them."
  []
  (krpc/get-experiment-methods th/*system*
                               commands
                               @(requiring-resolve 'app.rpc/process-method)
                               @(requiring-resolve 'app.rpc/wrap)))

(defn- run-check
  "Runs `check` in a test of its own and returns the failures it reports."
  [check]
  (let [failures (atom [])]
    (with-redefs [t/do-report (fn [{:keys [type] :as report}]
                                (when (#{:fail :error} type)
                                  (swap! failures conj report)))]
      (check))
    @failures))

(defn- messages
  [failures]
  (set (map :message failures)))

(t/deftest demo-commands-pass
  (binding [th/*system* (update th/*system* ::rpc/methods merge (get-methods))]
    (t/is (= [:demo-echo] (conformance/get-commands commands :demo)))
    (t/is (empty? (run-check #(conformance/check-commands commands :demo))))))

(t/deftest an-ungated-command-fails
  (binding [th/*system* (update th/*system* ::rpc/methods merge
                                (update-vals (get-methods)
                                             (fn [[mdata _]]
                                               [mdata (fn [_] {:text "ungated"})])))]
    (t/is (= #{"fails while the experiment is off"}
             (messages (run-check #(conformance/check-commands commands :demo)))))))

(def ^:private contributions
  [{:experiment :demo
    :data {:rpc-params {:get-profile {:exp.demo/label [:enum :a :b]}}}}])

(t/deftest demo-params-pass
  (let [core @(requiring-resolve 'app.rpc/wrap-params-validation)]
    (with-redefs-fn {(requiring-resolve 'app.rpc/wrap-params-validation)
                     (krpc/extend-params-validation core contributions)}
      #(t/is (empty? (run-check (fn [] (conformance/check-params contributions :demo))))))))

(t/deftest params-core-drops-fail
  (t/is (= #{"reaches the command while the experiment is on"}
           (messages (run-check #(conformance/check-params contributions :demo))))))

(def ^:private migrations
  [{:experiment :demo
    :steps [{:name "0001-add-note" :resource "kitchen/demo/0001-add-note.sql"}
            {:name "0002-add-note-index" :resource "kitchen/demo/0002-add-note-index.sql"}]}])

(defn- drop-demo-schema
  []
  (db/exec! th/*pool* ["DROP SCHEMA IF EXISTS exp_demo CASCADE"])
  (db/exec! th/*pool* ["DELETE FROM migrations WHERE module = 'exp.demo'"]))

(t/deftest demo-migrations-pass
  (try
    (t/is (empty? (run-check #(conformance/check-migrations migrations :demo))))
    (finally
      (drop-demo-schema))))

(t/deftest a-migration-outside-its-schema-fails
  (try
    (t/is (= #{"nothing changes outside the experiment's schema"}
             (messages (run-check
                        #(conformance/check-migrations
                          [{:experiment :demo
                            :steps [{:name "0001-leak" :resource "kitchen/demo-leak/0001-leak.sql"}]}]
                          :demo)))))
    (finally
      (drop-demo-schema)
      (db/exec! th/*pool* ["DROP TABLE IF EXISTS public.demo_leak"]))))

(t/deftest a-reference-without-cascade-fails
  (try
    (t/is (= #{"note_profile_id_fkey to profile deletes on cascade"}
             (messages (run-check
                        #(conformance/check-migrations
                          [{:experiment :demo
                            :steps [{:name "0001-note" :resource "kitchen/demo-nocascade/0001-note.sql"}]}]
                          :demo)))))
    (finally
      (drop-demo-schema))))

(t/deftest an-experiment-without-backend-parts-passes
  (t/is (empty? (run-check #(conformance/check-commands commands :none))))
  (t/is (empty? (run-check #(conformance/check-params contributions :none))))
  (t/is (empty? (run-check #(conformance/check-migrations [] :none)))))
