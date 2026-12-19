;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.jobs-gc-test
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.gc :as gc]
   [app.main :as main]
   [app.metrics :as-alias mtx]
   [app.metrics.definition :as-alias mdef]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [backend-tests.storage-test :refer [configure-storage-backend]]
   [clojure.test :as t]
   [integrant.core :as ig])
  (:import
   io.prometheus.client.Counter
   io.prometheus.client.Counter$Child))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial
                       th/database-reset
                       th/clean-storage))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- make-metrics []
  (ig/init-key :app.metrics/metrics
               {:default (select-keys main/default-metrics
                                      [:jobs-gc-rows])}))

(defn- counter-value [metrics labels]
  (let [collector (mtx/get-collector metrics :jobs-gc-rows)
        instance  (::mdef/instance collector)
        child     (.labels ^Counter instance (into-array String labels))]
    (.get ^Counter$Child child)))

(defn- mk-storage-object
  []
  (let [storage (-> (:app.storage/storage th/*system*)
                    (configure-storage-backend))]
    (sto/put-object! storage {::sto/content (sto/content "content")
                              :content-type "text/plain"})))

(defn- mk-job
  [{:keys [status profile-id resource-id expires-at modified-at delivery-mode]
    :or   {status "new"}}]
  (let [id (uuid/next)]
    (th/db-insert! :job {:id            id
                         :name          "test-job"
                         :tenant        (cf/get :tenant)
                         :queue         (if (= "postgres" delivery-mode) "postgres/default" "default")
                         :delivery-mode delivery-mode
                         :params        (db/json {})
                         :priority      100
                         :max-retries   3
                         :retry-num     0
                         :status        status
                         :profile-id    profile-id
                         :resource-id   resource-id
                         :expires-at    expires-at
                         :scheduled-at  (ct/now)
                         :created-at    (ct/now)
                         :modified-at   (or modified-at (ct/now))})
    id))

(t/deftest gc-records-deleted-rows
  (let [metrics (make-metrics)
        cfg     {::db/pool     th/*pool*
                 ::mtx/metrics metrics}]
    (th/db-insert! :job {:id           (uuid/next)
                         :name         "test-job"
                         :tenant       (cf/get :tenant)
                         :queue        "default"
                         :params       (db/json {})
                         :priority     100
                         :max-retries  3
                         :retry-num    0
                         :status       "completed"
                         :expires-at   (ct/in-past {:minutes 5})
                         :scheduled-at (ct/now)
                         :created-at   (ct/now)
                         :modified-at  (ct/now)})
    (gc/execute-jobs-gc cfg {})
    (t/is (= 1.0 (counter-value metrics ["expired" "deleted"])))))

(t/deftest job-rows-are-protected-against-unintended-deletes
  (let [job-id (mk-job {:status "completed" :expires-at (ct/in-past {:minutes 5})})]
    (t/testing "a stray DELETE is blocked by the deletion protection trigger"
      (t/is (thrown-with-msg? Exception #"unable to proceed to delete row"
                              (th/db-exec! ["DELETE FROM job WHERE id = ?" job-id])))
      (t/is (some? (th/db-get :job {:id job-id} :id :status))))
    (t/testing "the jobs GC is the intended deleter and disables the guard"
      (th/run-task! :jobs-gc {})
      (t/is (nil? (th/db-get :job {:id job-id} :id :status))))))

(t/deftest gc-deletes-expired-jobs-and-touches-their-resources
  (let [old-object   (mk-storage-object)
        live-object  (mk-storage-object)
        expired-id   (uuid/next)
        live-id      (uuid/next)]
    (th/db-insert! :job {:id           expired-id
                         :name         "test-job"
                         :tenant       (cf/get :tenant)
                         :queue        "default"
                         :params       (db/json {})
                         :priority     100
                         :max-retries  3
                         :retry-num    0
                         :status       "completed"
                         :resource-id  (:id old-object)
                         :expires-at   (ct/in-past {:minutes 5})
                         :scheduled-at (ct/now)
                         :created-at   (ct/now)
                         :modified-at  (ct/now)})
    (th/db-insert! :job {:id           live-id
                         :name         "test-job"
                         :tenant       (cf/get :tenant)
                         :queue        "default"
                         :params       (db/json {})
                         :priority     100
                         :max-retries  3
                         :retry-num    0
                         :status       "running"
                         :resource-id  (:id live-object)
                         :expires-at   (ct/in-future {:minutes 5})
                         :scheduled-at (ct/now)
                         :created-at   (ct/now)
                         :modified-at  (ct/now)})

    (th/run-task! :jobs-gc {})

    (t/is (nil? (th/db-get :job {:id expired-id} :id :status)))
    (t/is (some? (th/db-get :job {:id live-id} :id :status)))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id old-object)}
                                         :id :touched-at))))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:id live-object)}
                                        :id :touched-at)))))

  ;; a row without resource is deleted without touching anything
  (let [expired-id (uuid/next)]
    (th/db-insert! :job {:id           expired-id
                         :name         "test-job"
                         :tenant       (cf/get :tenant)
                         :queue        "default"
                         :params       (db/json {})
                         :priority     100
                         :max-retries  3
                         :retry-num    0
                         :status       "completed"
                         :expires-at   (ct/in-past {:minutes 5})
                         :scheduled-at (ct/now)
                         :created-at   (ct/now)
                         :modified-at  (ct/now)})
    (th/run-task! :jobs-gc {})
    (t/is (nil? (th/db-get :job {:id expired-id} :id :status)))))

(t/deftest gc-keeps-recent-legacy-jobs-even-if-their-expiry-has-passed
  (let [expires-at (ct/in-past "1m")
        queued     (mk-job {:status "new" :expires-at expires-at})
        scheduled  (mk-job {:status "scheduled" :expires-at expires-at})]
    (th/run-task! :jobs-gc {})
    (t/is (= "new" (:status (th/db-get :job {:id queued}))))
    (t/is (= "scheduled" (:status (th/db-get :job {:id scheduled}))))))

(t/deftest gc-aborts-abandoned-legacy-jobs-without-replaying-them
  (let [profile-id (:id (th/create-profile* 1))
        job-id     (mk-job {:status "scheduled" :profile-id profile-id :expires-at (ct/in-past "1m")})
        future-id  (mk-job {:status "retry" :profile-id profile-id})
        tenant-id  (mk-job {:status "scheduled" :profile-id profile-id})]
    (th/db-exec! ["UPDATE job SET modified_at = now() - interval '25 hours' WHERE id IN (?, ?, ?)"
                  job-id future-id tenant-id])
    (th/db-exec! ["UPDATE job SET scheduled_at = now() + interval '1 hour' WHERE id = ?" future-id])
    (th/db-update! :job {:tenant (str (cf/get :tenant) "-other")} {:id tenant-id})
    (th/run-task! :jobs-gc {})
    (let [job (jobs/get-job th/*system* job-id)]
      (t/is (= "aborted" (:status job)))
      (t/is (= :legacy-delivery-abandoned (some-> (:error job) jobs/decode-job-error :code)))
      (t/is (ct/is-after? (:expires-at job) (ct/now)))
      (t/is (nil? (:delivery-mode job))))
    (th/run-task! :jobs-gc {})
    (t/is (= ["end"] (mapv :kind (th/db-exec! ["SELECT kind FROM job_event WHERE job_id = ?" job-id]))))
    (t/is (= "retry" (:status (th/db-get :job {:id future-id}))))
    (t/is (= "scheduled" (:status (th/db-get :job {:id tenant-id}))))
    (th/db-exec! ["UPDATE job SET expires_at = now() - interval '1 second' WHERE id = ?" job-id])
    (th/run-task! :jobs-gc {})
    (t/is (nil? (th/db-get :job {:id job-id})))))

(t/deftest gc-publishes-a-profile-job-abort-after-the-commit
  (let [profile-id (:id (th/create-profile* 1))
        job-id     (mk-job {:status "running" :profile-id profile-id
                            :modified-at (ct/in-past "2h")})
        seen       (atom nil)
        publish    mbus/pub!]
    (with-redefs [mbus/pub! (fn [bus & {:keys [topic message] :as args}]
                              (when (= job-id (:job-id message))
                                (reset! seen [topic (:kind message)
                                              (:status (th/db-get :job {:id job-id}))]))
                              (apply publish bus (mapcat identity args)))]
      (th/run-task! :jobs-gc {}))
    (t/is (= [profile-id "end" "aborted"] @seen))
    (let [out (th/command! {::th/type :get-job ::rpc/profile-id profile-id :id job-id})]
      (t/is (th/success? out))
      (t/is (= "failed" (get-in out [:result :status])))
      (t/is (= :legacy-delivery-abandoned (get-in out [:result :error :code]))))))

(t/deftest gc-rechecks-the-legacy-heartbeat-after-selection
  (let [job-id   (mk-job {:status "running" :modified-at (ct/in-past "2h")})
        original jobs/abort-abandoned-legacy]
    (with-redefs [jobs/abort-abandoned-legacy
                  (fn [cfg tenant id]
                    (when (= job-id id)
                      (th/db-exec! ["UPDATE job SET modified_at = clock_timestamp() WHERE id = ?" id]))
                    (original cfg tenant id))]
      (th/run-task! :jobs-gc {}))
    (t/is (= "running" (:status (th/db-get :job {:id job-id}))))
    (t/is (empty? (th/db-query :job-event {:job-id job-id})))))

(t/deftest gc-advances-past-a-page-of-locked-legacy-jobs
  (dotimes [_ 65]
    (mk-job {:status "scheduled" :modified-at (ct/in-past "25h")}))
  (let [ids    (mapv :id (th/db-exec! ["SELECT id FROM job ORDER BY id"]))
        locked (subvec ids 0 64)
        later  (peek ids)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec! conn ["SELECT id FROM job WHERE id = ANY(?) FOR UPDATE"
                                  (db/create-array conn "uuid" locked)])
                  (th/run-task! :jobs-gc {})
                  (t/is (= "aborted" (:status (th/db-get :job {:id later}))))
                  (t/is (every? #(= "scheduled" (:status (th/db-get :job {:id %}))) locked))))
    (th/run-task! :jobs-gc {})
    (t/is (every? #(= "aborted" (:status (th/db-get :job {:id %}))) locked))))

(t/deftest gc-params-accept-string-min-age
  (t/testing "duration strings validate like durations and millis"
    (t/is ((sm/validator gc/schema:jobs-gc-params) {:min-age "1h"}))
    (t/is ((sm/validator gc/schema:jobs-gc-params) {:min-age 3600000}))
    (t/is ((sm/validator gc/schema:jobs-gc-params) {:min-age (ct/duration {:hours 1})})))
  (t/testing "string min-age runs like a duration"
    (t/is (map? (th/run-task! :jobs-gc {:min-age "1h"})))))

(t/deftest submit-normalizes-durations-to-millis
  (let [defs   {:jobs-gc (ig/init-key ::gc/job-def {})}
        cfg    {::jobs/defs   defs
                ::db/pool     th/*pool*
                ::mtx/metrics (get th/*system* :app.metrics/metrics)}
        job-id (jobs/submit cfg {::jobs/name   :jobs-gc
                                 ::jobs/params {:min-age (ct/duration {:hours 1})}})]
    (t/testing "a Duration object does not reach JSON encoding"
      (t/is (= 3600000 (:min-age (:params (jobs/get-job cfg job-id))))))))

(t/deftest gc-retention-deletes-old-internal-terminal-rows
  (let [profile (th/create-profile* 1 {})
        ;; old internal terminal row -> deleted
        old-id  (uuid/next)]
    (th/db-insert! :job {:id           old-id
                         :name         "test-job"
                         :tenant       (cf/get :tenant)
                         :queue        "default"
                         :params       (db/json {})
                         :priority     100
                         :max-retries  3
                         :retry-num    0
                         :status       "completed"
                         :scheduled-at (ct/now)
                         :created-at   (ct/now)
                         :modified-at  (ct/in-past {:days 10})})
    ;; recent internal terminal row: inside the retention window, survives
    (let [recent-id (uuid/next)]
      (th/db-insert! :job {:id           recent-id
                           :name         "test-job"
                           :tenant       (cf/get :tenant)
                           :queue        "default"
                           :params       (db/json {})
                           :priority     100
                           :max-retries  3
                           :retry-num    0
                           :status       "completed"
                           :scheduled-at (ct/now)
                           :created-at   (ct/now)
                           :modified-at  (ct/now)})
      ;; non-terminal internal row: never swept by retention, survives
      (let [running-id (uuid/next)]
        (th/db-insert! :job {:id           running-id
                             :name         "test-job"
                             :tenant       (cf/get :tenant)
                             :queue        "default"
                             :params       (db/json {})
                             :priority     100
                             :max-retries  3
                             :retry-num    0
                             :status       "running"
                             :scheduled-at (ct/now)
                             :created-at   (ct/now)
                             :modified-at  (ct/in-past {:days 10})})
        ;; old USER terminal row (profile set): retention does not sweep
        ;; the user ledger, survives
        (let [user-id (uuid/next)]
          (th/db-insert! :job {:id           user-id
                               :name         "test-job"
                               :tenant       (cf/get :tenant)
                               :queue        "default"
                               :params       (db/json {})
                               :priority     100
                               :max-retries  3
                               :retry-num    0
                               :status       "completed"
                               :profile-id   (:id profile)
                               :scheduled-at (ct/now)
                               :created-at   (ct/now)
                               :modified-at  (ct/in-past {:days 10})})
          (th/run-task! :jobs-gc {})

          (t/is (nil? (th/db-get :job {:id old-id} :id :status)))
          (t/is (= 3 (count (th/db-query :job {:queue "default"}))))
          (t/is (some? (th/db-get :job {:id recent-id} :id :status)))
          (t/is (some? (th/db-get :job {:id running-id} :id :status)))
          (t/is (some? (th/db-get :job {:id user-id} :id :status))))))))

(t/deftest gc-retention-deletes-old-aborted-rows
  "Aborted jobs are terminal like failed/cancelled: old internal aborted
  rows are swept by retention, recent ones survive."
  (let [old-id    (uuid/next)
        recent-id (uuid/next)]
    (doseq [[id modified-at] [[old-id (ct/in-past {:days 10})]
                              [recent-id (ct/now)]]]
      (th/db-insert! :job {:id           id
                           :name         "test-job"
                           :tenant       (cf/get :tenant)
                           :queue        "default"
                           :params       (db/json {})
                           :priority     100
                           :max-retries  3
                           :retry-num    0
                           :status       "aborted"
                           :scheduled-at (ct/now)
                           :created-at   (ct/now)
                           :modified-at  modified-at}))
    (th/run-task! :jobs-gc {})
    (t/is (nil? (th/db-get :job {:id old-id} :id :status)))
    (t/is (some? (th/db-get :job {:id recent-id} :id :status)))))

(t/deftest gc-retention-touches-resources-of-retained-rows
  (let [object  (mk-storage-object)
        job-id  (uuid/next)]
    (th/db-insert! :job {:id           job-id
                         :name         "test-job"
                         :tenant       (cf/get :tenant)
                         :queue        "default"
                         :params       (db/json {})
                         :priority     100
                         :max-retries  3
                         :retry-num    0
                         :status       "failed"
                         :resource-id  (:id object)
                         :scheduled-at (ct/now)
                         :created-at   (ct/now)
                         :modified-at  (ct/in-past {:days 10})})
    (th/run-task! :jobs-gc {})
    (t/is (nil? (th/db-get :job {:id job-id} :id :status)))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id object)}
                                         :id :touched-at))))))

(t/deftest gc-deletes-expired-jobs-in-bounded-batches
  (let [total 2500]
    (th/db-exec! [(str "INSERT INTO job (name, tenant, queue, status, expires_at) "
                       "SELECT 'test-job', '" (cf/get :tenant) "', 'default', 'completed', "
                       "now() - interval '1 hour' "
                       "FROM generate_series(1, " total ")")])
    ;; spread a few resources across batches so every batch touches
    (let [objects (repeatedly 3 mk-storage-object)]
      (doseq [[object n] (map vector objects (range))]
        (th/db-exec! ["UPDATE job SET resource_id = ?
                        WHERE id = (SELECT id FROM job OFFSET ? LIMIT 1)"
                      (:id object) (* n 1000)]))
      (let [{:keys [deleted-expired touched-expired]} (th/run-task! :jobs-gc {})]
        (t/is (= total deleted-expired))
        (t/is (= (count objects) touched-expired))
        (t/is (= 0 (count (th/db-query :job {:queue "default"}))))
        (doseq [object objects]
          (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id object)}
                                               :id :touched-at)))))))))

(t/deftest gc-commits-each-batch-separately
  (let [total 2500
        calls (atom 0)
        orig  @#'gc/touch-resources]
    (th/db-exec! [(str "INSERT INTO job (name, tenant, queue, status, expires_at) "
                       "SELECT 'test-job', '" (cf/get :tenant) "', 'default', 'completed', "
                       "now() - interval '1 hour' "
                       "FROM generate_series(1, " total ")")])
    ;; blow up on the 3rd batch: earlier batches must stay committed
    (alter-var-root #'gc/touch-resources
                    (constantly (fn [conn ids]
                                  (when (= 3 (swap! calls inc))
                                    (throw (ex-info "boom" {})))
                                  (orig conn ids))))
    (try
      (t/is (thrown? Exception (th/run-task! :jobs-gc {})))
      (t/is (= 500 (count (th/db-query :job {:queue "default"}))))
      (finally
        (alter-var-root #'gc/touch-resources (constantly orig))))
    ;; the next tick completes the sweep
    (let [{:keys [deleted-expired]} (th/run-task! :jobs-gc {})]
      (t/is (= 500 deleted-expired))
      (t/is (zero? (count (th/db-query :job {:queue "default"})))))))

(t/deftest gc-expiration-skips-active-rows
  (let [running-id (uuid/next)
        retry-id   (uuid/next)]
    (doseq [[id status] [[running-id "running"] [retry-id "retry"]]]
      (th/db-insert! :job {:id           id
                           :name         "test-job"
                           :tenant       (cf/get :tenant)
                           :queue        "default"
                           :params       (db/json {})
                           :priority     100
                           :max-retries  3
                           :retry-num    0
                           :status       status
                           :expires-at   (ct/in-past {:minutes 5})
                           :scheduled-at (ct/now)
                           :created-at   (ct/now)
                           :modified-at  (ct/now)}))
    (th/run-task! :jobs-gc {})
    (t/testing "active rows survive expiration"
      (t/is (some? (th/db-get :job {:id running-id} :id :status)))
      (t/is (some? (th/db-get :job {:id retry-id} :id :status))))))

(t/deftest gc-preserves-postgres-jobs-with-stale-expiry-while-active
  (let [object    (mk-storage-object)
        options   {:expires-at (ct/in-past {:minutes 5}) :delivery-mode "postgres"}
        queued-id (mk-job (assoc options :resource-id (:id object)))
        handoff   (mk-job (assoc options :status "scheduled"))
        running   (mk-job (assoc options :status "running"))
        retrying  (mk-job (assoc options :status "retry"))]
    (t/is (zero? (:deleted-expired (th/run-task! :jobs-gc {}))))
    (t/is (= "new" (:status (th/db-get :job {:id queued-id}))))
    (t/is (= "scheduled" (:status (th/db-get :job {:id handoff}))))
    (t/is (= "running" (:status (th/db-get :job {:id running}))))
    (t/is (= "retry" (:status (th/db-get :job {:id retrying}))))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:id object)}))))))

(t/deftest gc-expires-terminal-postgres-user-jobs-and-touches-resources
  (let [profile-id (:id (th/create-profile* 1))
        object     (mk-storage-object)
        options    {:profile-id profile-id :delivery-mode "postgres" :status "completed"}
        expired-id (mk-job (assoc options :expires-at (ct/in-past {:minutes 5})
                                  :resource-id (:id object)))
        recent-id  (mk-job (assoc options :expires-at (ct/in-future {:minutes 5})
                                  :modified-at (ct/in-past {:days 10})))]
    (t/is (= 1 (:deleted-expired (th/run-task! :jobs-gc {}))))
    (t/is (nil? (th/db-get :job {:id expired-id})))
    (t/is (some? (th/db-get :job {:id recent-id})))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id object)}))))))

(t/deftest gc-retains-its-age-based-policy-for-internal-postgres-terminal-jobs
  (let [job-id (mk-job {:delivery-mode "postgres"
                        :status        "failed"
                        :modified-at   (ct/in-past {:days 10})})
        result (th/run-task! :jobs-gc {})]
    (t/is (zero? (:deleted-expired result)))
    (t/is (= 1 (:deleted-retained result)))
    (t/is (nil? (th/db-get :job {:id job-id})))))
