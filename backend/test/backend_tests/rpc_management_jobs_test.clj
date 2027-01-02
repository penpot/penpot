;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-management-jobs-test
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.storage.gc-touched :as touched]
   [app.storage.schema :as stsch]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)

(def ^:private export-job-def
  (let [schema [:map [:file-id ::sm/uuid] [:type :keyword]]]
    {::jobs/name :export-assets
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)}))

(def ^:private ^:dynamic *on-export-terminal* nil)

(defn- test-fixture
  [next]
  (let [get-defs jobs/get-defs]
    (with-redefs [jobs/get-defs (fn [cfg]
                                  (assoc (get-defs cfg) :export-assets
                                         (cond-> export-job-def
                                           *on-export-terminal* (assoc ::jobs/on-terminal *on-export-terminal*))))]
      (th/database-reset next))))

(t/use-fixtures :each test-fixture)

(def ^:private test-error
  {:type :internal :code "processing-error" :hint "bad image" :detail 3})

(def ^:private progress
  {:stage :pages :counters {:pages {:current 1 :total 2}}})

(defn- insert-resource
  [profile-id & {:keys [bucket status deleted-at]
                 :or   {bucket stsch/job-resource-bucket status "valid"}}]
  (let [id (uuid/next)]
    (th/db-insert! :storage-object
                   {:id         id
                    :backend    "test"
                    :status     status
                    :deleted-at deleted-at
                    :touched-at (ct/in-past "3h")
                    :metadata   (stsch/encode-metadata
                                 {:bucket bucket :profile-id profile-id :content-type "image/svg+xml"})})
    id))

(defn- submit-job
  ([] (submit-job {}))
  ([options]
   (jobs/submit th/*system* (merge {::jobs/name :export-assets
                                    ::jobs/queue :render-exports
                                    ::jobs/params {:file-id (uuid/next) :type :single}}
                                   options))))

(defn- get-row
  [job-id]
  (jobs/get-job th/*system* job-id))

(defn- get-events
  [job-id]
  (th/db-exec! ["SELECT * FROM job_event WHERE job_id = ? ORDER BY id" job-id]))

(defn- get-progress
  [job-id]
  (->> (get-events job-id)
       (filter #(= "progress" (:kind %)))
       (mapv #(jobs/decode-progress (:payload %)))))

(defn- mgmt
  [method params]
  (th/management-command! (assoc params ::th/type method)))

(defn- claim
  []
  (let [out (mgmt :claim-job {})]
    (t/is (nil? (:error out)))
    (:result out)))

(defn- attempt-params
  [{:keys [job-id attempt-token]}]
  {:job-id job-id :attempt-token attempt-token})

(defn- assert-no-writes
  [params]
  (let [job-id (:job-id params)
        before (get-row job-id)
        events (get-events job-id)]
    (t/is (= {:action :skip}
             (:result (mgmt :report-job-progress (assoc params :progress progress)))))
    (t/is (= {:action :skip}
             (:result (mgmt :report-job-progress params))))
    (t/is (= {:action :skip}
             (:result (mgmt :complete-job (assoc params :result {:value 1})))))
    (t/is (= {:action :skip}
             (:result (mgmt :fail-job (assoc params :error test-error)))))
    (t/is (= before (get-row job-id)))
    (t/is (= events (get-events job-id)))))

(t/deftest claim-job-returns-skip-when-no-job-is-available
  (t/is (= {:action :skip} (claim))))

(t/deftest claim-job-returns-the-id-params-and-proof-of-the-running-attempt
  (let [file-id (uuid/next)
        job-id  (submit-job {::jobs/params {:file-id file-id :type :single}})
        out     (claim)
        row     (get-row job-id)]
    (t/is (= {:action :run
              :job-id job-id
              :name "export-assets"
              :params {:file-id (str file-id) :type "single"}
              :attempt-no 1
              :attempt-token (:attempt-token (th/db-get :job {:id job-id}))}
             out))
    (t/is (uuid? (:attempt-token out)))
    (t/is (= "render-exports" (:queue (th/db-get :job {:id job-id}))))
    (t/is (= "render-exports" (:queue row)))
    (t/is (not (contains? row :attempt-token)))
    (t/is (= "running" (:status row)))
    (t/is (some? (:started-at row)))))

(t/deftest claim-job-does-not-return-an-attempt-whose-response-was-lost
  (let [job-id (submit-job)]
    (claim)
    (let [before (get-row job-id)
          events (get-events job-id)]
      (t/is (= "running" (:status before)))
      (t/is (= {:action :skip} (claim)))
      (t/is (= before (get-row job-id)))
      (t/is (= events (get-events job-id))))))

(t/deftest claim-job-rejects-the-old-request
  (let [job-id (submit-job)
        out    (mgmt :claim-job {:job-id job-id :scheduled-at (ct/now)})]
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (= "new" (:status (get-row job-id))))
    (t/is (empty? (get-events job-id)))))

(t/deftest claim-job-rejects-client-supplied-scope
  (let [job-id (submit-job)
        out    (mgmt :claim-job {:tenant (cf/get :tenant)
                                 :queue :render-exports
                                 :names ["export-assets"]})]
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (= "new" (:status (get-row job-id))))
    (t/is (empty? (get-events job-id)))))

(t/deftest claim-job-skips-work-for-another-tenant
  (let [job-id (submit-job)]
    (th/db-update! :job {:tenant (str (cf/get :tenant) "-other")} {:id job-id})
    (t/is (= {:action :skip} (claim)))
    (t/is (= "new" (:status (get-row job-id))))
    (t/is (empty? (get-events job-id)))))

(t/deftest claim-job-skips-work-in-a-different-queue
  (let [job-id (submit-job {::jobs/queue :binfile-processing})]
    (t/is (= {:action :skip} (claim)))
    (t/is (= "new" (:status (get-row job-id))))
    (t/is (empty? (get-events job-id)))))

(t/deftest claim-job-skips-unlisted-work-in-the-exporter-queue
  (let [job-id (submit-job)]
    (th/db-update! :job {:name "import-binfile"} {:id job-id})
    (t/is (= {:action :skip} (claim)))
    (t/is (= "new" (:status (get-row job-id))))
    (t/is (empty? (get-events job-id)))))

(t/deftest jobs-methods-reject-a-key-they-do-not-declare
  (let [job-id (submit-job)
        params {::rpc/auth-key-id :nexus}]
    (t/is (= :shared-key-not-allowed (th/ex-code (:error (mgmt :claim-job params)))))
    (t/is (= :shared-key-not-allowed (th/ex-code (:error (mgmt :report-job-progress params)))))
    (t/is (= :shared-key-not-allowed (th/ex-code (:error (mgmt :complete-job params)))))
    (t/is (= :shared-key-not-allowed (th/ex-code (:error (mgmt :fail-job params)))))
    (t/is (= "new" (:status (get-row job-id))))
    (t/is (empty? (get-events job-id)))))

(t/deftest report-job-progress-renews-the-lease-without-writing-a-progress-event
  (let [job-id (submit-job)
        params (update (attempt-params (claim)) :attempt-token str)
        lease  (ct/in-future "1m")]
    (th/db-update! :job {:lease-until lease} {:id job-id})
    (let [events (get-events job-id)]
      (t/is (= {:action :run} (:result (mgmt :report-job-progress params))))
      (t/is (ct/is-after? (:lease-until (get-row job-id)) lease))
      (t/is (= events (get-events job-id))))))

(t/deftest report-job-progress-persists-rapid-reports
  (let [job-id (submit-job)
        params (attempt-params (claim))
        next   (assoc-in progress [:counters :pages :current] 2)]
    (t/is (= {:action :run}
             (:result (mgmt :report-job-progress (assoc params :progress progress)))))
    (t/is (= {:action :run}
             (:result (mgmt :report-job-progress (assoc params :progress next)))))
    (t/is (= {:action :run}
             (:result (mgmt :report-job-progress (assoc params :progress next)))))
    (t/is (= [progress next next] (get-progress job-id)))))

(t/deftest report-job-progress-does-not-use-the-internal-handler-sink
  (let [job-id (submit-job)
        params (attempt-params (claim))]
    (binding [jobs/*heartbeat-sink* (fn [_] (throw (AssertionError. "not an internal checkpoint")))]
      (t/is (= {:action :run}
               (:result (mgmt :report-job-progress (assoc params :progress progress))))))
    (t/is (= [progress] (get-progress job-id)))))

(t/deftest report-job-progress-rolls-back-the-renewal-if-the-event-insert-fails
  (let [job-id        (submit-job {::jobs/profile-id (:id (th/create-profile* 1))})
        params        (assoc (attempt-params (claim)) :progress progress)
        before        (get-row job-id)
        events        (get-events job-id)
        notifications (atom [])
        exec-one      db/exec-one!]
    (with-redefs [db/exec-one! (fn [connectable [sql id kind :as query] & args]
                                 (if (and (= id job-id)
                                          (= "progress" kind)
                                          (.startsWith ^String sql "INSERT INTO job_event"))
                                   (exec-one connectable ["SELECT 1 / 0"])
                                   (apply exec-one connectable query args)))
                  mbus/pub!   (fn [_ & {:keys [message]}]
                                (swap! notifications conj message))]
      (t/is (some? (:error (mgmt :report-job-progress params)))))
    (t/is (= before (get-row job-id)))
    (t/is (= events (get-events job-id)))
    (t/is (empty? @notifications))))

(t/deftest report-job-progress-validates-the-payload
  (let [job-id (submit-job)
        params (attempt-params (claim))]
    (t/is (= :params-validation
             (th/ex-code (:error (mgmt :report-job-progress
                                       (assoc params :progress {:counters {:pages {:current 1}}}))))))
    (t/is (= :params-validation
             (th/ex-code (:error (mgmt :report-job-progress
                                       (assoc params :progress (assoc progress :message "oops")))))))
    (t/is (empty? (get-progress job-id)))))

(t/deftest job-mutations-require-an-attempt-token
  (let [job-id (submit-job)
        _      (claim)
        params {:job-id job-id}
        before (get-row job-id)
        events (get-events job-id)]
    (t/is (= :params-validation (th/ex-code (:error (mgmt :report-job-progress params)))))
    (t/is (= :params-validation (th/ex-code (:error (mgmt :complete-job (assoc params :result nil))))))
    (t/is (= :params-validation (th/ex-code (:error (mgmt :fail-job (assoc params :error test-error))))))
    (t/is (= before (get-row job-id)))
    (t/is (= events (get-events job-id)))))

(t/deftest job-mutations-do-not-echo-invalid-attempt-tokens
  (let [out (mgmt :report-job-progress {:job-id (uuid/next) :attempt-token "not-a-uuid"})]
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (nil? (::sm/explain (ex-data (:error out)))))))

(t/deftest job-mutations-reject-client-supplied-scope
  (let [job-id (submit-job)
        params (assoc (attempt-params (claim))
                      :tenant (cf/get :tenant) :queue :render-exports :names ["export-assets"])
        before (get-row job-id)
        events (get-events job-id)]
    (t/is (= :params-validation (th/ex-code (:error (mgmt :report-job-progress params)))))
    (t/is (= :params-validation (th/ex-code (:error (mgmt :complete-job (assoc params :result nil))))))
    (t/is (= :params-validation (th/ex-code (:error (mgmt :fail-job (assoc params :error test-error))))))
    (t/is (= before (get-row job-id)))
    (t/is (= events (get-events job-id)))))

(t/deftest job-mutations-reject-an-unknown-attempt-token
  (let [job-id (submit-job)]
    (claim)
    (assert-no-writes {:job-id job-id :attempt-token (uuid/random)})))

(t/deftest job-mutations-reject-an-expired-attempt
  (let [job-id (submit-job)
        params (attempt-params (claim))]
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id job-id})
    (assert-no-writes params)))

(t/deftest job-mutations-reject-a-revoked-attempt
  (let [job-id (submit-job)
        params (attempt-params (claim))]
    (t/is (= 1 (jobs/cancel th/*system* job-id)))
    (assert-no-writes params)))

(t/deftest job-mutations-reject-an-attempt-from-another-tenant
  (let [tenant (str (cf/get :tenant) "-other")
        job-id (submit-job)]
    (th/db-update! :job {:tenant tenant} {:id job-id})
    (let [job (jobs/claim th/*system* {:tenant tenant :queue :render-exports})]
      (t/is (= job-id (:id job)))
      (assert-no-writes {:job-id job-id :attempt-token (:attempt-token job)}))))

(t/deftest job-mutations-reject-an-attempt-from-another-queue
  (let [job-id (submit-job {::jobs/queue :binfile-processing})
        job    (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :binfile-processing})]
    (t/is (= job-id (:id job)))
    (assert-no-writes {:job-id job-id :attempt-token (:attempt-token job)})))

(t/deftest job-mutations-reject-an-attempt-for-an-unlisted-name
  (let [job-id (submit-job)]
    (th/db-update! :job {:name "import-binfile"} {:id job-id})
    (let [job (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :render-exports})]
      (t/is (= job-id (:id job)))
      (assert-no-writes {:job-id job-id :attempt-token (:attempt-token job)}))))

(t/deftest complete-job-stores-a-nested-result-and-resource
  (let [profile-id  (:id (th/create-profile* 1))
        resource-id (insert-resource profile-id)
        job-id      (submit-job {::jobs/profile-id profile-id})
        params      (attempt-params (claim))
        result      {:value 42 :nested {:items [1 2 {:three 3}] :ok true}}]
    (t/is (= {:action :run}
             (:result (mgmt :complete-job (assoc params :result result :resource-id resource-id)))))
    (let [row (get-row job-id)]
      (t/is (= "completed" (:status row)))
      (t/is (= resource-id (:resource-id row)))
      (t/is (= result (:result row)))
      (t/is (some? (:completed-at row))))))

(t/deftest complete-job-accepts-a-null-result
  (let [job-id (submit-job)
        params (attempt-params (claim))]
    (t/is (= {:action :run} (:result (mgmt :complete-job (assoc params :result nil)))))
    (t/is (= "completed" (:status (get-row job-id))))
    (t/is (nil? (:result (get-row job-id))))))

(t/deftest complete-job-does-not-replace-an-existing-resource
  (let [first-id  (uuid/next)
        second-id (uuid/next)]
    (th/db-insert! :storage-object {:id first-id :backend "test"})
    (th/db-insert! :storage-object {:id second-id :backend "test"})
    (let [job-id (submit-job {::jobs/resource-id first-id})
          params (assoc (attempt-params (claim)) :result {:value 1} :resource-id second-id)]
      (t/is (= :resource-already-associated (th/ex-code (:error (mgmt :complete-job params)))))
      (t/is (= first-id (:resource-id (get-row job-id))))
      (t/is (= "running" (:status (get-row job-id)))))))

(t/deftest complete-job-validates-the-resource-id
  (let [job-id (submit-job)
        params (assoc (attempt-params (claim)) :result nil :resource-id "not-a-uuid")]
    (t/is (= :params-validation (th/ex-code (:error (mgmt :complete-job params)))))
    (t/is (= "running" (:status (get-row job-id))))))

(defn- assert-resource-rejected
  [job-id resource-id]
  (let [params (assoc (attempt-params (claim)) :result nil :resource-id resource-id)
        events (get-events job-id)]
    (t/is (= :invalid-resource-id (th/ex-code (:error (mgmt :complete-job params)))))
    (t/is (= "running" (:status (get-row job-id))))
    (t/is (nil? (:resource-id (get-row job-id))))
    (t/is (= events (get-events job-id)))))

(t/deftest complete-job-rejects-a-missing-resource
  (let [owner (:id (th/create-profile* 1))]
    (assert-resource-rejected (submit-job {::jobs/profile-id owner}) (uuid/next))))

(t/deftest complete-job-rejects-another-profiles-resource
  (let [owner (:id (th/create-profile* 1))
        other (:id (th/create-profile* 2))]
    (assert-resource-rejected (submit-job {::jobs/profile-id owner}) (insert-resource other))))

(t/deftest complete-job-rejects-a-resource-for-a-job-without-an-owner
  (let [owner (:id (th/create-profile* 1))]
    (assert-resource-rejected (submit-job) (insert-resource owner))))

(t/deftest complete-job-rejects-a-resource-in-another-bucket
  (let [owner (:id (th/create-profile* 1))]
    (assert-resource-rejected (submit-job {::jobs/profile-id owner})
                              (insert-resource owner :bucket stsch/tempfile-bucket))))

(t/deftest complete-job-rejects-a-pending-resource
  (let [owner (:id (th/create-profile* 1))]
    (assert-resource-rejected (submit-job {::jobs/profile-id owner})
                              (insert-resource owner :status "pending"))))

(t/deftest complete-job-rejects-a-resource-marked-for-deletion
  (let [owner (:id (th/create-profile* 1))]
    (assert-resource-rejected (submit-job {::jobs/profile-id owner})
                              (insert-resource owner :deleted-at (ct/now)))))

(defn- get-collector-chunk
  [resource-id]
  (let [chunk (:chunk (touched/get-chunk th/*pool* (ct/in-past "2h")))]
    (t/is (= [resource-id] (mapv :id chunk)))
    chunk))

(defn- claim-with-resource
  []
  (let [owner       (:id (th/create-profile* 1))
        resource-id (insert-resource owner)
        job-id      (submit-job {::jobs/profile-id owner})
        attempt     (claim)]
    (t/is (= job-id (:job-id attempt)))
    (assoc (attempt-params attempt) :result {:value 42} :resource-id resource-id)))

(defn- get-resource-state
  [resource-id]
  (th/db-exec-one! ["SELECT status, deleted_at, touched_at FROM storage_object WHERE id = ?" resource-id]))

(defn- lock-resource
  [cfg resource-id]
  (db/exec-one! cfg ["SELECT id FROM storage_object WHERE id = ? FOR UPDATE" resource-id]))

(defn- await-result
  [operation]
  (let [result (deref operation 15000 ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "Timed out waiting for the resource race" {})))
    result))

(defn- run-with-contender
  "Give the lock holder a function to start the contender. Join it after the holder releases its locks."
  [hold contend]
  (let [start     (promise)
        contender (future (when (await-result start)
                            (contend)))]
    (try
      (let [held (hold #(do (deliver start true) contender))]
        [held (await-result contender)])
      (finally
        (deliver start false)
        (when-not (realized? contender)
          (try
            (await-result contender)
            (finally
              (future-cancel contender))))))))

(defn- await-blocked-by
  [cfg]
  (let [{:keys [pid]} (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])]
    (when-not (th/wait-for
               #(:blocked (th/db-exec-one!
                           ["SELECT EXISTS (
                               SELECT 1 FROM pg_stat_activity
                                WHERE datname = current_database() AND wait_event_type = 'Lock'
                                  AND ? = ANY(pg_blocking_pids(pid))
                             ) AS blocked" pid])))
      (throw (ex-info "No database session waited for the lock holder" {:pid pid})))))

(t/deftest touched-collector-rechecks-a-resource-selected-before-completion
  (let [{:keys [job-id resource-id] :as params} (claim-with-resource)
        chunk (get-collector-chunk resource-id)
        [out counts]
        (run-with-contender
         (fn [start]
           (binding [*on-export-terminal* (fn [cfg _]
                                            ;; Completion has written the reference but has not committed it.
                                            (start)
                                            (await-blocked-by cfg))]
             (mgmt :complete-job params)))
         #(db/tx-run! th/*system* touched/process-chunk chunk))]
    (t/is (= {:action :run} (:result out)))
    (t/is (= [1 0] counts))
    (let [{:keys [status deleted-at touched-at]} (get-resource-state resource-id)]
      (t/is (= "valid" status))
      (t/is (nil? deleted-at))
      (t/is (nil? touched-at)))
    (t/is (= {:status "completed" :resource-id resource-id :result (:result params)}
             (select-keys (get-row job-id) [:status :resource-id :result])))
    (t/is (= ["start" "end"] (mapv :kind (get-events job-id))))))

(t/deftest completion-rejects-a-resource-after-the-touched-collector-wins
  (let [{:keys [job-id resource-id] :as params} (claim-with-resource)
        chunk  (get-collector-chunk resource-id)
        before (get-row job-id)
        events (get-events job-id)
        [counts out]
        (run-with-contender
         (fn [start]
           (db/tx-run! th/*system*
                       (fn [cfg]
                         (let [counts (touched/process-chunk cfg chunk)]
                           (start)
                           (await-blocked-by cfg)
                           counts))))
         #(mgmt :complete-job params))]
    (t/is (= [0 1] counts))
    (t/is (some? (:deleted-at (get-resource-state resource-id))))
    (t/is (= :invalid-resource-id (th/ex-code (:error out))))
    (t/is (= before (get-row job-id)))
    (t/is (= events (get-events job-id)))))

(t/deftest completion-cannot-attach-a-resource-after-the-lease-expires-while-waiting
  (let [{:keys [job-id resource-id] :as params} (claim-with-resource)
        events   (get-events job-id)
        resource (get-resource-state resource-id)
        [before out]
        (run-with-contender
         (fn [start]
           (db/tx-run! th/*system*
                       (fn [cfg]
                         (lock-resource cfg resource-id)
                         ;; Set the deadline on a separate connection so the RPC sees it.
                         (th/db-exec-one! ["UPDATE job SET lease_until = clock_timestamp() + interval '5 seconds'
                                            WHERE id = ?" job-id])
                         (let [before (get-row job-id)]
                           (start)
                           (await-blocked-by cfg)
                           (t/is (:active (db/exec-one! cfg ["SELECT lease_until > clock_timestamp() AS active
                                                             FROM job WHERE id = ?" job-id])))
                           ;; Keep the object locked until PostgreSQL reaches the absolute deadline.
                           (db/exec-one! cfg ["SELECT pg_sleep_until(lease_until) FROM job WHERE id = ?" job-id])
                           before))))
         #(mgmt :complete-job params))]
    (t/is (= {:action :skip} (:result out)))
    (t/is (= before (get-row job-id)))
    (t/is (= events (get-events job-id)))
    (t/is (= resource (get-resource-state resource-id)))))

(t/deftest completion-rejects-an-invalid-attempt-before-locking-the-resource
  (let [{:keys [job-id resource-id] :as params} (claim-with-resource)
        before (get-row job-id)
        events (get-events job-id)
        [out]
        (run-with-contender
         (fn [start]
           (db/tx-run! th/*system*
                       (fn [cfg]
                         (lock-resource cfg resource-id)
                         ;; The RPC must return without waiting for this transaction.
                         (await-result (start)))))
         #(mgmt :complete-job (assoc params :attempt-token (uuid/random))))]
    (t/is (= {:action :skip} (:result out)))
    (t/is (= before (get-row job-id)))
    (t/is (= events (get-events job-id)))))

(t/deftest complete-job-skips-replayed-writes-after-completion
  (let [job-id (submit-job)
        params (attempt-params (claim))]
    (t/is (= {:action :run}
             (:result (mgmt :complete-job (assoc params :result {:value 42})))))
    (assert-no-writes params)
    (t/is (= {:value 42} (:result (get-row job-id))))))

(t/deftest fail-job-stores-a-structured-error-with-worker-defined-details
  (let [job-id (submit-job)
        params (attempt-params (claim))]
    (t/is (= {:action :run} (:result (mgmt :fail-job (assoc params :error test-error)))))
    (let [row (get-row job-id)]
      (t/is (= "failed" (:status row)))
      (t/is (= (assoc test-error :code :processing-error) (jobs/decode-job-error (:error row)))))))

(t/deftest fail-job-requires-an-error-hint
  (let [job-id (submit-job)
        params (assoc (attempt-params (claim)) :error (dissoc test-error :hint))]
    (t/is (= :params-validation (th/ex-code (:error (mgmt :fail-job params)))))
    (t/is (= "running" (:status (get-row job-id))))))

(t/deftest report-job-progress-does-not-skip-a-thread-interruption
  (let [job-id (submit-job)
        params (attempt-params (claim))
        before (get-row job-id)]
    (with-redefs [jobs/get-db-now (fn [_] (throw (InterruptedException.)))]
      (t/is (instance? InterruptedException (:error (mgmt :report-job-progress params)))))
    (t/is (= (:lease-until before) (:lease-until (get-row job-id))))))
