;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.postgres-jobs-rollout-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.worker.cron :as cron]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset))

;; Keep these statements as written by app.jobs in 6f1b2aa2f7. PostgreSQL
;; must still infer the old partial unique indexes from these predicates.
(def ^:private sql:legacy-insert
  "insert into job (id, name, tenant, params, queue, label, priority,
                    max_retries, profile_id, resource_id, expires_at,
                    created_at, modified_at, scheduled_at, exclusive, dedupe)
   values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")

(def ^:private sql:legacy-conflict
  {:skip-if-active
   "on conflict (tenant, name, queue, label)
       where exclusive
         and status in ('new', 'scheduled', 'running', 'retry')
   do nothing
   returning id"

   :dedupe
   "on conflict (tenant, name, queue, label)
       where dedupe and status = 'new'
   do nothing
   returning id"

   :debounce
   "on conflict (tenant, name, queue, label)
       where dedupe and status = 'new'
   do update set params       = excluded.params,
                 scheduled_at = excluded.scheduled_at,
                 modified_at  = excluded.modified_at
   returning id"})

;; Old app.worker.dispatcher used this update for the Valkey hand-off.
(def ^:private sql:legacy-mark-scheduled
  "UPDATE job SET status = 'scheduled', modified_at = ?
    WHERE id = ANY(?)")

(defn- submit-legacy
  [mode label params scheduled-at]
  (let [now (ct/now)]
    (:id (th/db-exec-one!
          [(str sql:legacy-insert " " (get sql:legacy-conflict mode))
           (uuid/next) "jobs-gc" (cf/get :tenant) (db/json params)
           "rollout" label 100 3 nil nil nil now now scheduled-at
           (= :skip-if-active mode) (contains? #{:dedupe :debounce} mode)]))))

(defn- submit-postgres
  [label params options]
  (jobs/submit th/*system*
               (merge {::jobs/name   :jobs-gc
                       ::jobs/queue  :rollout
                       ::jobs/label  label
                       ::jobs/params params}
                      options)))

(defn- check-coexisting-rows
  [label legacy-id postgres-id]
  (let [rows (th/db-query :job {:tenant (cf/get :tenant) :name "jobs-gc" :label label})]
    (t/is (uuid? legacy-id))
    (t/is (uuid? postgres-id))
    (t/is (not= legacy-id postgres-id))
    (t/is (= 2 (count rows)))
    (t/is (= {"rollout"          [legacy-id nil]
              "postgres/rollout" [postgres-id "postgres"]}
             (into {} (map (juxt :queue (juxt :id :delivery-mode))) rows)))
    (t/is (= "rollout" (:queue (jobs/get-job th/*system* postgres-id))))))

(defn- get-debounce-state
  [id]
  (select-keys (jobs/get-job th/*system* id)
               [:params :scheduled-at :created-at :modified-at
                :replay-safe :result-ttl-ms :start-before]))

(t/deftest exclusive-jobs-do-not-conflict-across-delivery-modes
  (let [label       "rollout-exclusive"
        params      {:min-age 1000}
        postgres-id (submit-postgres label params {::jobs/skip-if-active true})
        legacy-id   (submit-legacy :skip-if-active label params (ct/now))]
    (t/is (nil? (submit-legacy :skip-if-active label params (ct/now))))
    (t/is (nil? (submit-postgres label params {::jobs/skip-if-active true})))
    (check-coexisting-rows label legacy-id postgres-id)))

(t/deftest dedupe-jobs-do-not-conflict-across-delivery-modes
  (let [label       "rollout-dedupe"
        legacy-id   (submit-legacy :dedupe label {:min-age 1000} (ct/now))
        postgres-id (submit-postgres label {:min-age 2000} {::jobs/dedupe true})]
    (t/is (nil? (submit-legacy :dedupe label {:min-age 3000} (ct/now))))
    (t/is (nil? (submit-postgres label {:min-age 4000} {::jobs/dedupe true})))
    (check-coexisting-rows label legacy-id postgres-id)
    (t/is (= {:min-age 1000} (:params (jobs/get-job th/*system* legacy-id))))
    (t/is (= {:min-age 2000} (:params (jobs/get-job th/*system* postgres-id))))))

(t/deftest legacy-and-postgres-debounce-refresh-only-their-own-rows
  (let [label         "rollout-debounce"
        legacy-id     (submit-legacy :debounce label {:min-age 1000} (ct/now))
        postgres-id   (submit-postgres label {:min-age 2000}
                                       {::jobs/debounce     true
                                        ::jobs/replay-safe  true
                                        ::jobs/result-ttl   (ct/duration "1h")
                                        ::jobs/start-before (ct/in-future "4h")})
        legacy-run-at (ct/truncate (ct/in-future "1h") :millisecond)
        before        (get-debounce-state postgres-id)]
    (t/testing "the old arbiter preserves the PostgreSQL payload, schedule and policies"
      (t/is (= {:min-age 2000} (:params before)))
      (t/is (true? (:replay-safe before)))
      (t/is (= (inst-ms (ct/duration "1h")) (:result-ttl-ms before)))
      (t/is (some? (:start-before before)))
      (t/is (= legacy-id (submit-legacy :debounce label {:min-age 3000} legacy-run-at)))
      (let [row (get-debounce-state legacy-id)]
        (t/is (= {:min-age 3000} (:params row)))
        (t/is (= legacy-run-at (:scheduled-at row))))
      (t/is (= before (get-debounce-state postgres-id))))

    (t/testing "the new arbiter refreshes PostgreSQL policies and leaves the old row alone"
      (let [before-legacy  (get-debounce-state legacy-id)
            deadline       (ct/truncate (ct/in-future "6h") :millisecond)
            updated        (submit-postgres label {:min-age 4000}
                                            {::jobs/debounce     true
                                             ::jobs/replay-safe  false
                                             ::jobs/delay        (ct/duration "2h")
                                             ::jobs/result-ttl   (ct/duration "3h")
                                             ::jobs/start-before deadline})
            after          (get-debounce-state postgres-id)]
        (t/is (= postgres-id updated))
        (t/is (= {:min-age 4000} (:params after)))
        (t/is (ct/is-after? (:scheduled-at after) (:scheduled-at before)))
        (t/is (= (:created-at before) (:created-at after)))
        (t/is (false? (:replay-safe after)))
        (t/is (= (inst-ms (ct/duration "3h")) (:result-ttl-ms after)))
        (t/is (= deadline (:start-before after)))
        (t/is (= before-legacy (get-debounce-state legacy-id)))))
    (check-coexisting-rows label legacy-id postgres-id)))

(t/deftest jobs-gc-cron-submits-a-replay-safe-postgres-job
  (let [entry (first (filter #(= :jobs-gc (:job %)) (main/worker-cron-entries)))]
    (t/is (true? (:replay-safe entry)))
    ;; Cron registration uses the canonical job name as the default entry id.
    (let [entry  (assoc entry :id (name (or (:id entry) (:job entry))))
          job-id (cron/submit-cron-job th/*system* entry)
          row    (th/db-get :job {:id job-id})]
      (t/is (= "jobs-gc" (:name row)))
      (t/is (= "jobs-gc" (:label row)))
      (t/is (= "postgres/cron" (:queue row)))
      (t/is (= "postgres" (:delivery-mode row)))
      (t/is (true? (:replay-safe row))))))

(t/deftest legacy-scheduled-state-aborts-the-postgres-job-without-replay
  (let [label       "rollout-handoff"
        tenant      (cf/get :tenant)
        params      {:min-age 1000}
        legacy-id   (submit-legacy :skip-if-active label params (ct/now))
        postgres-id (submit-postgres label params {::jobs/skip-if-active true
                                                   ::jobs/replay-safe true})]
    ;; The old dispatcher could mark either row before handing it to Valkey.
    (db/run! th/*system*
             (fn [{:keys [::db/conn]}]
               (db/exec-one! conn [sql:legacy-mark-scheduled (ct/now)
                                   (db/create-array conn "uuid" [legacy-id postgres-id])])))
    (t/is (= "scheduled" (:status (jobs/get-job th/*system* postgres-id))))
    (jobs/reconcile-expired th/*system* tenant)
    (jobs/reconcile-expired th/*system* tenant)
    (let [row    (jobs/get-job th/*system* postgres-id)
          events (th/db-exec! ["SELECT kind, payload FROM job_event WHERE job_id = ?" postgres-id])]
      (t/is (= "aborted" (:status row)))
      (t/is (= :unowned-job-state (:code (jobs/decode-job-error (:error row)))))
      (t/is (zero? (:attempt-no row)))
      (t/is (zero? (:retry-num row)))
      (t/is (= [["end" {:outcome "aborted"}]]
               (mapv (fn [{:keys [kind payload]}] [kind (db/decode-json-pgobject payload)]) events))))
    (t/is (= "scheduled" (:status (jobs/get-job th/*system* legacy-id))))
    (t/is (nil? (jobs/claim-next th/*system* {:tenant tenant :queue :rollout})))))

(t/deftest previous-binary-terminal-transition-keeps-postgres-result-retention
  (let [tenant  (cf/get :tenant)
        ttl     (ct/duration "1h")
        id      (submit-postgres "terminal-overlap" {:min-age 1000}
                                 {::jobs/result-ttl ttl})
        attempt (jobs/claim-next th/*system* {:tenant tenant :queue :rollout})
        at      (ct/truncate (ct/now) :millisecond)]
    (t/is (= id (:id attempt)))
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["UPDATE job SET status = 'aborted', modified_at = ? WHERE id = ?"
                                     at id])
                  (db/exec-one! cfg ["INSERT INTO job_event (job_id, kind, payload)
                                      VALUES (?, 'end', ?)" id (db/json {:outcome "aborted"})])))
    (jobs/reconcile-expired th/*system* tenant)
    (let [job (th/db-get :job {:id id})]
      (t/is (= "aborted" (:status job)))
      (t/is (= (ct/plus at ttl) (:expires-at job)))
      (t/is (nil? (:attempt-token job)))
      (t/is (nil? (:lease-until job))))
    (t/is (= ["start" "end"]
             (mapv :kind (th/db-exec! ["SELECT kind FROM job_event
                                       WHERE job_id = ? ORDER BY id" id]))))))
