;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.objects-gc-retirement-test
  (:require
   [app.common.json :as json]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.metrics :as-alias mtx]
   [app.msgbus :as-alias mbus]
   [app.redis :as rds]
   [app.tasks.objects-gc-retirement :as retirement]
   [app.worker :as wrk]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [clojure.walk :as walk]
   [integrant.core :as ig])
  (:import
   java.lang.AutoCloseable))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset
  (fn [test]
    (try
      (test)
      (finally
        ;; The history FK is not deferrable.
        (th/db-exec! ["DELETE FROM scheduled_task_history"])))))

(def ^:private tenant "retirement-test")

(defn- get-cfg
  []
  (-> (select-keys th/*system* [::db/pool ::mtx/metrics ::mbus/msgbus ::rds/client])
      (assoc ::jobs/defs (::jobs/defs th/*system*)
             ::wrk/tenant tenant)))

(defn- start-retirement
  [cfg]
  (ig/init {::retirement/retirement cfg}))

(defn- insert-job
  [attrs]
  (th/db-insert! :job (merge {:id (uuid/next)
                              :name "objects-gc"
                              :tenant tenant
                              :queue "cron"
                              :status "new"}
                             attrs)))

(defn- insert-cron
  [id]
  (th/db-insert! :scheduled-task {:id id :cron-expr "0 0 1 * * ?"}))

(defn- get-ledger
  [job]
  (let [rows (th/db-exec! ["SELECT kind, payload FROM job_event WHERE job_id = ? ORDER BY id" (:id job)])]
    (mapv (fn [row] (update row :payload db/decode-json-pgobject)) rows)))

(def ^:private cancellation
  [{:kind "end" :payload {:outcome "cancelled"}}])

(t/deftest retires-only-active-scans-of-the-configured-tenant
  (let [cfg       (get-cfg)
        target    (mapv insert-job [{:status "new"}
                                    {:status "scheduled"}
                                    {:status "retry" :queue "default"}
                                    {:status "running" :queue "maintenance"}])
        preserved (mapv insert-job [{:status "completed"}
                                    {:status "cancelled"}
                                    {:status "aborted"}
                                    {:status "failed"}
                                    {:tenant "another-tenant"}
                                    {:name "file-history-gc"}
                                    {:name "delete-object"
                                     :queue "default"
                                     :params (db/json {:object :snapshot})}
                                    {:name "delete-object"
                                     :queue "default"
                                     :params (db/json {:object :file})}])]
    (start-retirement cfg)
    (start-retirement cfg)
    (doseq [job target]
      (t/is (= "cancelled" (:status (jobs/get-job cfg (:id job)))))
      (t/is (= cancellation (get-ledger job))))
    (doseq [job preserved]
      (t/is (= (:status job) (:status (jobs/get-job cfg (:id job)))))
      (t/is (empty? (get-ledger job))))))

(t/deftest removes-global-cron-history-without-touching-other-entries-or-job-rows
  (let [cfg       (get-cfg)
        old-id    "objects-gc"
        other-id  "jobs-gc"
        other-job (insert-job {:tenant "another-tenant"})]
    (insert-cron old-id)
    (insert-cron other-id)
    (th/db-insert! :scheduled-task-history {:task-id old-id})
    (th/db-insert! :scheduled-task-history {:task-id old-id :is-error true})
    (let [other-history (th/db-insert! :scheduled-task-history {:task-id other-id})]
      (start-retirement cfg)
      (start-retirement cfg)
      (t/is (= [other-id] (mapv :id (th/db-exec! ["SELECT id FROM scheduled_task"]))))
      (t/is (= [(:id other-history)] (mapv :id (th/db-exec! ["SELECT id FROM scheduled_task_history"]))))
      (t/is (= "new" (:status (jobs/get-job cfg (:id other-job))))))))

(t/deftest removes-an-empty-retired-cron-entry-and-accepts-a-fresh-install
  (let [cfg (get-cfg)]
    (start-retirement cfg)
    (t/is (empty? (th/db-exec! ["SELECT id FROM scheduled_task"])))
    (insert-cron "objects-gc")
    (start-retirement cfg)
    (t/is (empty? (th/db-exec! ["SELECT id FROM scheduled_task"])))
    (t/is (empty? (th/db-exec! ["SELECT id FROM scheduled_task_history"])))
    (t/is (empty? (th/db-exec! ["SELECT id FROM job"])))))

(t/deftest a-failed-cron-delete-rolls-back-its-history-delete
  (let [cfg    (get-cfg)
        delete db/delete!
        job    (insert-job {})]
    (insert-cron "objects-gc")
    (th/db-insert! :scheduled-task-history {:task-id "objects-gc"})
    (with-redefs [db/delete!
                  (fn [conn table & args]
                    (if (= :scheduled-task table)
                      (throw (ex-info "Cron entry deletion failed" {}))
                      (apply delete conn table args)))]
      (t/is (thrown? Exception (start-retirement cfg))))
    (t/is (some? (th/db-get :scheduled-task {:id "objects-gc"})))
    (t/is (= 1 (count (th/db-query :scheduled-task-history {:task-id "objects-gc"}))))
    (t/is (= "new" (:status (jobs/get-job cfg (:id job)))))
    (start-retirement cfg)
    (t/is (empty? (th/db-exec! ["SELECT id FROM scheduled_task_history"])))
    (t/is (= cancellation (get-ledger job)))))

(t/deftest retries-incomplete-retirement-without-duplicating-events
  (let [cfg    (get-cfg)
        target [(insert-job {}) (insert-job {})]
        calls  (atom 0)
        cancel jobs/cancel]
    (insert-cron "objects-gc")
    (th/db-insert! :scheduled-task-history {:task-id "objects-gc"})
    (with-redefs [jobs/cancel
                  (fn [cfg id]
                    (if (= 2 (swap! calls inc))
                      (throw (ex-info "Interrupted retirement" {}))
                      (cancel cfg id)))]
      (t/is (thrown? Exception (start-retirement cfg))))
    (t/is (empty? (th/db-exec! ["SELECT id FROM scheduled_task_history"])))
    (t/is (empty? (th/db-exec! ["SELECT id FROM scheduled_task"])))
    (t/is (= #{"cancelled" "new"}
             (into #{} (map #(:status (jobs/get-job cfg (:id %)))) target)))
    (start-retirement cfg)
    (doseq [job target]
      (t/is (= "cancelled" (:status (jobs/get-job cfg (:id job)))))
      (t/is (= cancellation (get-ledger job))))))

(t/deftest a-read-only-pool-does-not-retire-any-data
  (let [cfg     (get-cfg)
        job     (insert-job {})
        options (merge db/defaults
                       {::db/name      :retirement-read-only
                        ::db/uri       (cf/get :database-uri)
                        ::db/username  (cf/get :database-username)
                        ::db/password  (cf/get :database-password)
                        ::db/max-size  1
                        ::db/read-only true
                        ::mtx/metrics  (::mtx/metrics cfg)})]
    (insert-cron "objects-gc")
    (th/db-insert! :scheduled-task-history {:task-id "objects-gc"})
    (with-open [^AutoCloseable pool (db/create-pool options)]
      (start-retirement (assoc cfg ::db/pool pool)))
    (t/is (some? (th/db-get :scheduled-task {:id "objects-gc"})))
    (t/is (= 1 (count (th/db-query :scheduled-task-history {:task-id "objects-gc"}))))
    (t/is (= "new" (:status (jobs/get-job cfg (:id job)))))
    (t/is (empty? (get-ledger job)))))

(t/deftest retired-job-is-cancelled-without-consuming-its-legacy-delivery
  (let [cfg          (get-cfg)
        queue        (str "retirement-" (uuid/next))
        key          (wrk/queue-key tenant queue)
        scheduled-at (ct/truncate (ct/in-past "1m") :millisecond)
        message-job  (insert-job {:status "scheduled" :queue queue :scheduled-at scheduled-at})
        pending-job  (insert-job {:status "retry" :queue queue :scheduled-at scheduled-at})]
    (with-open [^AutoCloseable conn (rds/connect cfg)]
      (rds/rpush conn key [(json/encode [(str (:id message-job)) (ct/format-inst scheduled-at)])])
      (start-retirement cfg)
      (t/is (nil? (jobs/claim-next cfg {:tenant tenant :queue queue})))
      (t/is (= 1 (rds/llen conn key)))
      (rds/del conn key))
    (t/is (= cancellation (get-ledger message-job)))
    (t/is (= cancellation (get-ledger pending-job)))
    (t/is (= "cancelled" (:status (jobs/get-job cfg (:id message-job)))))
    (t/is (= "cancelled" (:status (jobs/get-job cfg (:id pending-job)))))))

(t/deftest a-retired-running-scan-cannot-be-retried
  (let [cfg     (get-cfg)
        job     (insert-job {:queue "postgres/cron" :delivery-mode "postgres" :replay-safe true})
        attempt (th/claim-job cfg (:id job))]
    (t/is (= (:id job) (:id attempt)))
    (start-retirement cfg)
    (t/is (zero? (jobs/retry-job (assoc cfg ::jobs/attempt-token (:attempt-token attempt))
                                 (:id job) 1 (ct/in-future "1h")
                                 {:type :internal :code :test-failure :hint "test failure"} :backoff)))
    (t/is (= "cancelled" (:status (jobs/get-job cfg (:id job)))))
    (t/is (= (into [{:kind "start" :payload {:attempt 1}}] cancellation)
             (get-ledger job)))))

(t/deftest worker-startup-retires-the-old-scan-before-starting-any-consumer
  (let [cfg       (get-cfg)
        job       (insert-job {:tenant (cf/get :tenant)})
        workers   (into #{::wrk/cron ::wrk/reconciler}
                        (filter #(and (vector? %) (= ::wrk/runner (second %))))
                        (keys main/worker-config))
        keys      (conj workers ::retirement/retirement)
        config    (->> (select-keys main/worker-config keys)
                       (walk/postwalk
                        #(if (and (ig/ref? %) (not= ::retirement/retirement (:key %)))
                           (get th/*system* (:key %))
                           %)))
        init      ig/init-key
        started   (atom #{})]
    (insert-cron "objects-gc")
    (th/db-insert! :scheduled-task-history {:task-id "objects-gc"})
    (t/is (not (contains? (::jobs/defs cfg) :objects-gc)))
    (let [system (with-redefs [ig/init-key
                               (fn [key params]
                                 (when (workers key)
                                   (t/is (= cancellation (get-ledger job)))
                                   (t/is (nil? (th/db-get :scheduled-task {:id "objects-gc"})))
                                   (swap! started conj key))
                                 (init key params))]
                   (ig/init config))]
      (try
        (t/is (= workers @started))
        (t/is (every? #(th/db-get :scheduled-task {:id %})
                      ["file-history-gc" "file-assets-gc"
                       "upload-sessions-gc" "purge-team-font-variant-scheduler"]))
        (t/is (nil? (th/db-get :scheduled-task {:id "file-data-gc"})))
        (finally
          (ig/halt! system))))))

(t/deftest unclaimed-legacy-jobs-do-not-prevent-history-and-file-purge
  (let [cfg       (get-cfg)
        profile   (th/create-profile* 1)
        opts      {:profile-id (:id profile) :project-id (:default-project-id profile)}
        file-id   (:id (th/create-file* 1 opts))
        other-id  (:id (th/create-file* 2 opts))
        snap-id   (uuid/next)
        deadline  (ct/truncate (ct/in-past "1h") :micros)]
    (th/insert-history {:id snap-id :file-id file-id :kind fchanges/snapshot-kind :revn 1
                        :label "Legacy" :deleted-at deadline}
                       {:type "snapshot" :deleted-at nil})
    (th/db-update! :file {:deleted-at deadline} {:id other-id})
    (let [snapshot (insert-job {:name "delete-object"
                                :params (db/json {:object :snapshot :id snap-id :file-id file-id :deleted-at deadline})})
          cascade  (insert-job {:name "delete-object"
                                :params (db/json {:object :file :id other-id :deleted-at deadline})})]
      (start-retirement cfg)
      (t/is (nil? (jobs/claim-next cfg {:tenant tenant :queue :cron})))
      (doseq [job [snapshot cascade]]
        (t/is (= "new" (:status (jobs/get-job cfg (:id job)))))
        (t/is (empty? (get-ledger job))))
      (t/is (nil? (:deleted-at (th/db-get :file-data {:file-id file-id :id snap-id} {::db/remove-deleted false}))))
      (t/is (= {:processed 1} (th/run-task! :file-history-gc {})))
      (t/is (nil? (th/db-get :file-data {:file-id file-id :id snap-id} {::db/remove-deleted false})))
      (t/is (= {:admitted 1} (th/run-task! :purge-file-scheduler {})))
      (let [job (first (th/db-query :job {:name "purge-file" :status "new"}))]
        (t/is (= {:deleted true} (:result (th/execute-job th/*system* job)))))
      (t/is (nil? (th/db-get :file {:id other-id} {::db/remove-deleted false}))))))
