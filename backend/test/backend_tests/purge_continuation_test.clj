;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.purge-continuation-test
  (:require
   [app.common.schema :as sm]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.tasks.purge-continuation :as continuation]
   [app.tasks.purge-queue :as queue]
   [app.tasks.purge-reason :as reason]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private flags
  [:file-purge-jobs :project-purge-jobs :team-purge-jobs
   :profile-purge-jobs :deletion-generations :preserve-deleted-libraries])

(defn- register
  [params]
  (db/tx-run! th/*system* #(continuation/register % :project params)))

(defn- due
  []
  (th/db-exec! ["UPDATE purge_continuation SET next_attempt_at = clock_timestamp() - interval '1 second'"]))

(defn- get-requests
  []
  (db/exec! th/*system* ["SELECT * FROM purge_continuation"]))

(defn- get-params
  []
  {:project-id (uuid/next) :generation (uuid/next)})

(t/deftest cron-is-enabled-independent-of-project-purge
  (with-redefs [cf/flags (into cf/flags flags)]
    (t/is (= 1 (count (filter #(= :purge-continuation (:job %))
                              (main/worker-cron-entries))))))
  (with-redefs [cf/flags (apply disj cf/flags flags)]
    (t/is (= 1 (count (filter #(= :purge-continuation (:job %))
                              (main/worker-cron-entries)))))))

(t/deftest registration-is-deduplicated-per-exact-scope
  (let [params (get-params)
        other  (assoc params :generation (uuid/next))]
    (register params)
    (register params)
    (register other)
    (t/is (= 2 (count (get-requests))))
    (db/tx-run! th/*system* #(continuation/forget % :project params))
    (t/is (= 1 (count (get-requests))))))

(t/deftest registration-rolls-back-with-parent-work
  (let [params (get-params)]
    (t/is (thrown? Exception
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (continuation/register cfg :project params)
                                 (throw (ex-info "rollback" {}))))))
    (t/is (empty? (get-requests)))))

(t/deftest full-queue-retains-the-request
  (let [params (get-params)]
    (register params)
    (due)
    (dotimes [_ 32]
      (jobs/submit th/*system* {::jobs/name :purge-project
                                ::jobs/queue :purge
                                ::jobs/params (get-params)}))
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:admitted 0} (continuation/run-pass th/*system*))))
    (t/is (= 1 (count (get-requests))))
    (t/is (= 32 (count (th/db-query :job {:queue "purge"}))))))

(t/deftest admission-lock-contention-retains-the-request
  (let [params  (get-params)
        locked  (promise)
        release (promise)]
    (register params)
    (due)
    (let [holder (future
                   (db/tx-run! th/*system*
                               (fn [{:keys [::db/conn]}]
                                 (queue/get-free-slots conn (cf/get :tenant))
                                 (deliver locked true)
                                 @release)))]
      (try
        @locked
        (with-redefs [cf/flags (into cf/flags flags)]
          (t/is (= {:admitted 0} (continuation/run-pass th/*system*))))
        (t/is (= 1 (count (get-requests))))
        (finally (deliver release true) @holder)))
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:admitted 1} (continuation/run-pass th/*system*))))))

(t/deftest aborted-parent-is-readmitted-from-durable-request
  (let [params (get-params)]
    (register params)
    (due)
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:admitted 1} (continuation/run-pass th/*system*)))
      (due)
      (t/is (= {:admitted 0} (continuation/run-pass th/*system*)))
      (let [job (first (th/db-query :job {:queue "purge"}))]
        (db/update! th/*system* :job {:status "aborted"} {:id (:id job)}))
      (due)
      (t/is (= {:admitted 1} (continuation/run-pass th/*system*))))
    (t/is (= 1 (count (get-requests))))
    (t/is (= 2 (count (th/db-query :job {:queue "purge"}))))))

(t/deftest legacy-parent-is-admitted-without-flags
  (register (get-params))
  (due)
  (with-redefs [cf/flags (apply disj cf/flags flags)]
    (t/is (= {:admitted 1} (continuation/run-pass th/*system*))))
  (t/is (= 1 (count (get-requests))))
  (t/is (= 1 (count (th/db-query :job {:queue "purge"})))))

(t/deftest retry-turns-rotate-through-waiting-parents
  (dotimes [_ 5] (register (get-params)))
  (due)
  (with-redefs [cf/flags (into cf/flags flags)]
    (t/is (= {:admitted 4} (continuation/run-pass th/*system*)))
    (t/is (= {:admitted 1} (continuation/run-pass th/*system*))))
  (t/is (= 5 (count (th/db-query :job {:queue "purge"})))))

(t/deftest a-reason-payload-survives-resubmission-without-scope-collision
  (let [project-id (uuid/next)
        team-id    (uuid/next)
        first-params  {:project-id project-id :reason {:version 1 :root {:type :project :id project-id}}}
        second-params {:project-id project-id :team-id team-id :reason {:version 1 :root {:type :team :id team-id}}}
        defs       (jobs/get-defs th/*system*)
        schema     reason/schema:project-params
        job-def    (assoc (:purge-project defs)
                          ::jobs/schema schema
                          ::jobs/validator (sm/validator schema)
                          ::jobs/decoder (sm/decoder schema sm/json-transformer))
        cfg        (assoc th/*system* ::jobs/defs (assoc defs :purge-project job-def))]
    (db/tx-run! cfg #(do (continuation/register % :project first-params)
                         (continuation/register % :project second-params)))
    (due)
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:admitted 1} (continuation/run-pass cfg))))
    (t/is (= 2 (count (get-requests))))
    (let [row (first (th/db-query :job {:queue "purge"}))
          decoded (jobs/decode-params job-def (:params row))]
      (t/is (contains? #{first-params second-params} decoded)))))

(t/deftest an-invalid-request-does-not-block-other-requests
  (let [params (get-params)]
    (register params)
    (th/db-exec! ["INSERT INTO purge_continuation (tenant, object_type, object_id, params, next_attempt_at)
                   VALUES (?, 'project', ?, '{}'::jsonb, clock_timestamp() - interval '2 seconds')"
                  (cf/get :tenant) (uuid/next)])
    (due)
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:admitted 1} (continuation/run-pass th/*system*))))
    (t/is (= 2 (count (get-requests))))))

(t/deftest a-malformed-uuid-does-not-block-other-requests
  (register (get-params))
  (th/db-exec! ["INSERT INTO purge_continuation (tenant, object_type, object_id, params, next_attempt_at)
                 VALUES (?, 'project', ?, '{\"project-id\":42,\"generation\":42}'::jsonb,
                         clock_timestamp() - interval '2 seconds')"
                (cf/get :tenant) (uuid/next)])
  (due)
  (with-redefs [cf/flags (into cf/flags flags)]
    (t/is (= {:admitted 1} (continuation/run-pass th/*system*))))
  (t/is (= 2 (count (get-requests)))))

(t/deftest continuation-and-discovery-share-fair-admission-turns
  (register (get-params))
  (due)
  (th/db-exec! ["INSERT INTO purge_discovery_cursor (object_type, waiting_at, heartbeat_at)
                 VALUES ('file', clock_timestamp() - interval '1 minute', clock_timestamp())"])
  (with-redefs [cf/flags (into cf/flags flags)]
    (t/is (= {:admitted 0} (continuation/run-pass th/*system*)))
    (t/is (= {:admitted 0}
             (queue/run-discovery th/*system* :file (fn [_ _] {:admitted 0 :more true}))))
    (t/is (= {:admitted 1} (continuation/run-pass th/*system*)))))

(t/deftest lease-interruption-rolls-back-request-and-child-admission
  (let [params  (get-params)
        handler (queue/with-purge-transaction
                  th/*system*
                  (fn [cfg _]
                    (continuation/register cfg :project params)
                    (jobs/submit cfg {::jobs/name :purge-project
                                      ::jobs/queue :purge
                                      ::jobs/params params})
                    {:deleted false}))]
    (t/is (thrown? Exception (handler {:id (uuid/next)} params)))
    (t/is (empty? (get-requests)))
    (t/is (empty? (th/db-query :job {:queue "purge"})))))

(t/deftest continuation-lease-interruption-rolls-back-admission
  (let [params  (get-params)
        job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-continuation)]
    (register params)
    (due)
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (thrown? Exception ((::jobs/handler job-def) {:id (uuid/next)} {}))))
    (t/is (empty? (th/db-query :job {:queue "purge"})))
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:admitted 1} (continuation/run-pass th/*system*))))))
