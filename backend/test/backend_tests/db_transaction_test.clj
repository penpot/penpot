;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.db-transaction-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)

(t/deftest deletion-protection-opt-out-is-transaction-local
  (db/run! th/*pool*
           (fn [{:keys [::db/conn] :as cfg}]
             (let [disabled? #(-> (db/exec-one! conn ["SELECT current_setting('rules.deletion_protection', true) = 'off' AS disabled"])
                                  :disabled)]
               (t/is (not (disabled?)))
               (db/tx-run! cfg (fn [_]
                                 (db/disable-deletion-protection conn)
                                 (t/is (disabled?))))
               (t/is (not (disabled?)))))))

(defn- with-constraint-table
  [f]
  (db/tx-run! {::db/pool th/*pool* ::db/rollback true}
              (fn [{:keys [::db/conn]}]
                (db/exec-one! conn
                              ["CREATE TEMP TABLE constraint_test (
                                  id integer PRIMARY KEY,
                                  parent_id integer CONSTRAINT parent_id_fkey REFERENCES constraint_test DEFERRABLE,
                                  other_id integer CONSTRAINT \"all\" REFERENCES constraint_test DEFERRABLE
                                ) ON COMMIT DROP"])
                (f conn))))

(t/deftest checking-constraints-reports-pending-violations
  (with-constraint-table
    (fn [conn]
      (db/defer-constraints conn :all)
      (db/exec-one! conn ["INSERT INTO constraint_test VALUES (1, 2, NULL)"])
      (db/check-constraints conn [:all])
      (let [error (t/is (thrown? java.sql.SQLException
                                 (db/check-constraints conn [:parent-id-fkey])))]
        (t/is (= "23503" (.getSQLState ^java.sql.SQLException error)))))))

(t/deftest deferring-a-named-constraint-leaves-others-immediate
  (with-constraint-table
    (fn [conn]
      (db/defer-constraints conn [:parent-id-fkey])
      (db/exec-one! conn ["INSERT INTO constraint_test VALUES (1, 2, NULL)"])
      (let [error (t/is (thrown? java.sql.SQLException
                                 (db/exec-one! conn ["INSERT INTO constraint_test VALUES (2, NULL, 3)"])))]
        (t/is (= "23503" (.getSQLState ^java.sql.SQLException error)))))))

(t/deftest checking-constraints-restores-immediate-checks
  (with-constraint-table
    (fn [conn]
      (db/defer-constraints conn [:parent-id-fkey :all])
      (db/exec-one! conn ["INSERT INTO constraint_test VALUES (1, 2, 2)"])
      (db/exec-one! conn ["INSERT INTO constraint_test VALUES (2, NULL, NULL)"])
      (db/check-constraints conn :all)
      (let [error (t/is (thrown? java.sql.SQLException
                                 (db/exec-one! conn ["INSERT INTO constraint_test VALUES (3, 4, NULL)"])))]
        (t/is (= "23503" (.getSQLState ^java.sql.SQLException error)))))))

(t/deftest constraint-names-must-be-simple-identifiers
  (with-constraint-table
    (fn [conn]
      (doseq [names [nil [] :parent-id-fkey '(:parent-id-fkey) ["parent_id_fkey"]
                     [:public/parent-id-fkey] [:public.parent-id-fkey]
                     [(keyword "parent_id_fkey\" IMMEDIATE; --")]]]
        (t/is (thrown? IllegalArgumentException (db/defer-constraints conn names))))
      (db/check-constraints conn :all))))

(defn- get-timeouts
  [cfg]
  (db/exec-one! cfg ["SELECT current_setting('lock_timeout') AS lock_timeout,
                             current_setting('statement_timeout') AS statement_timeout"]))

(t/deftest transaction-timeouts-end-on-commit-or-rollback
  (db/run! th/*pool*
           (fn [cfg]
             (let [before (get-timeouts cfg)]
               (doseq [rollback [false true]]
                 (t/is (= {:lock-timeout "1234ms" :statement-timeout "7s"}
                          (db/tx-run! (assoc cfg
                                             ::db/rollback rollback
                                             ::db/lock-timeout 1234
                                             ::db/statement-timeout (ct/duration "7s"))
                                      get-timeouts)))
                 (t/is (= before (get-timeouts cfg))))))))

(t/deftest transaction-timeouts-are-independent
  (db/run! th/*pool*
           (fn [cfg]
             (let [before (get-timeouts cfg)]
               (t/is (= (assoc before :lock-timeout "2s")
                        (db/tx-run! (assoc cfg ::db/lock-timeout 2000) get-timeouts)))
               (t/is (= (assoc before :statement-timeout "0")
                        (db/tx-run! (assoc cfg ::db/lock-timeout nil ::db/statement-timeout 0)
                                    get-timeouts)))))))

(t/deftest timeouts-belong-to-the-transaction-owner
  (let [before (db/run! th/*pool* get-timeouts)]
    (db/tx-run! {::db/pool th/*pool* ::db/lock-timeout 2345 ::db/statement-timeout 6789}
                (fn [cfg]
                  (let [outer (get-timeouts cfg)
                        own   (db/own-transaction cfg)]
                    (t/is (= outer (db/tx-run! (assoc cfg ::db/lock-timeout 0 ::db/statement-timeout 0)
                                               get-timeouts)))
                    (t/is (= before (db/tx-run! own get-timeouts)))
                    (t/is (= (assoc before :lock-timeout "3s")
                             (db/tx-run! (assoc own ::db/lock-timeout 3000) get-timeouts)))
                    (t/is (= outer (get-timeouts cfg))))))))

(t/deftest invalid-timeouts-do-not-disable-limits
  (doseq [value [-1 false "0" 0.5 (ct/duration {:nanos -1}) (ct/duration {:nanos 1})]]
    (t/is (thrown? IllegalArgumentException
                   (db/tx-run! {::db/pool th/*pool* ::db/statement-timeout value}
                               get-timeouts)))))

(defn- get-transaction-settings
  [cfg]
  (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid,
                             current_setting('transaction_isolation') AS isolation,
                             current_setting('transaction_read_only') AS read_only"]))

(t/deftest isolation-belongs-to-the-outer-transaction
  (db/run! th/*pool*
           (fn [cfg]
             (let [before (db/tx-run! cfg get-transaction-settings)]
               (t/is (= "read committed" (:isolation before)))
               (t/is (= "off" (:read-only before)))
               (db/tx-run! (assoc cfg ::db/isolation :repeatable-read ::db/read-only true)
                           (fn [cfg]
                             (let [outer (get-transaction-settings cfg)]
                               (t/is (= (assoc before :isolation "repeatable read" :read-only "on")
                                        outer))
                               (t/is (= outer (db/tx-run! (assoc cfg ::db/isolation :read-committed)
                                                          get-transaction-settings))))))
               (t/is (= before (db/tx-run! cfg get-transaction-settings)))))))

(t/deftest repeatable-read-keeps-its-snapshot-across-an-independent-commit
  (let [job-id  (uuid/next)
        get-job (fn [cfg] (db/exec-one! cfg ["SELECT id FROM job WHERE id = ?" job-id]))]
    (try
      (db/tx-run! {::db/pool th/*pool*
                   ::db/isolation :repeatable-read
                   ::db/read-only true}
                  (fn [cfg]
                    (t/is (nil? (get-job cfg)))
                    (let [outer (get-transaction-settings cfg)]
                      (db/tx-run! (db/own-transaction cfg)
                                  (fn [cfg]
                                    (let [inner (get-transaction-settings cfg)]
                                      (t/is (not= (:pid outer) (:pid inner)))
                                      (t/is (= "read committed" (:isolation inner)))
                                      (t/is (= "off" (:read-only inner))))
                                    (db/insert! cfg :job {:id job-id :name "test"
                                                          :tenant "acme" :queue "default"}))))
                    (t/is (nil? (get-job cfg)))))
      (t/is (= {:id job-id} (db/tx-run! th/*pool* get-job)))
      (finally
        (th/db-force-delete :job {:id job-id})))))

(t/deftest after-commit-runs-after-a-successful-transaction
  (let [events (atom [])]
    (db/tx-run! th/*pool*
                (fn [_]
                  (db/after-commit #(swap! events conj :committed))))
    (t/is (= [:committed] @events))))

(t/deftest after-commit-is-discarded-on-rollback
  (let [events (atom [])]
    (t/is (thrown? Exception
                   (db/tx-run! th/*pool*
                               (fn [_]
                                 (db/after-commit #(swap! events conj :committed))
                                 (throw (ex-info "rollback" {}))))))
    (t/is (empty? @events))))

(t/deftest nested-transactions-share-the-outer-commit
  (let [events (atom [])]
    (db/tx-run! th/*pool*
                (fn [cfg]
                  (db/after-commit #(swap! events conj :outer))
                  (db/tx-run! cfg
                              (fn [_]
                                (db/after-commit #(swap! events conj :inner))))))
    (t/is (= [:outer :inner] @events))))

(t/deftest after-commit-runs-immediately-outside-a-transaction
  (let [events (atom [])]
    (db/after-commit #(swap! events conj :immediate))
    (t/is (= [:immediate] @events))))

(t/deftest a-rollback-only-transaction-runs-no-callbacks
  (let [events (atom [])]
    (db/tx-run! {::db/pool th/*pool*
                 ::db/rollback true}
                (fn [_]
                  (db/after-commit #(swap! events conj :committed))))
    (t/is (= [] @events)
          "the transaction rolled back, so there is no commit to follow")))

(t/deftest an-independent-transaction-owns-its-callbacks
  (let [events (atom [])
        job-id (uuid/next)]
    (try
      (try
        (db/tx-run! th/*pool*
                    (fn [_]
                      (db/after-commit #(swap! events conj :outer))
                      ;; a different connection: its own unit of work, so
                      ;; it commits on its own and owns its own callbacks
                      (db/tx-run! th/*pool*
                                  (fn [cfg]
                                    (db/after-commit #(swap! events conj :inner))
                                    (db/exec-one! cfg ["INSERT INTO job (id, name, tenant, queue)
                                                        VALUES (?, ?, ?, ?)"
                                                       job-id "test" "acme" "default"])))
                      (throw (ex-info "rollback" {}))))
        (catch Exception _ nil))
      (t/testing "the row written by the inner transaction survives the caller rollback"
        (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job WHERE id = ?"
                                           job-id])))))
      (t/testing "its callback ran with its own commit, the caller one was dropped"
        (t/is (= [:inner] @events)))
      (finally
        (th/db-force-delete :job {:id job-id})))))
