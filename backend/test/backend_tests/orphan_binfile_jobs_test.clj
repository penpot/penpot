;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.orphan-binfile-jobs-test
  (:require
   [app.binfile.v3 :as v3]
   [app.common.json :as json]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.storage :as js]
   [app.loggers.audit :as audit]
   [app.metrics :as-alias mtx]
   [app.redis :as rds]
   [app.storage :as storage]
   [app.storage.tmp :as tmp]
   [app.tasks.export-binfile :as export-binfile]
   [app.tasks.import-binfile :as import-binfile]
   [app.worker :as worker]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.test :as t]
   [datoteka.fs :as fs]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- import-params
  [profile]
  {:project-id (:default-project-id profile)
   :team-id (:default-team-id profile)
   :name "package"
   :version 3})

(t/deftest detached-import-failure-releases-input-and-records-unknown-actor
  (let [profile-id (uuid/next)
        _          (th/db-insert! :profile {:id profile-id
                                            :email (str profile-id "@example.test")
                                            :password "test"})
        resource   (js/put-resource th/*system* profile-id
                                    {:content (storage/content (.getBytes "package" "UTF-8"))
                                     :filename "package"
                                     :mtype "application/zip"})
        job-id     (th/create-job* :import-binfile {:profile-id profile-id
                                                    :resource-id (:resource-id resource)})
        event      (atom nil)]
    (th/db-update! :job {:params (db/json {:project-id (uuid/next)
                                           :team-id (uuid/next)
                                           :name "package"
                                           :version 3})}
                   {:id job-id})
    (th/db-force-delete :profile {:id profile-id})
    (with-redefs [audit/submit (fn [_ value] (reset! event value))]
      (t/is (= 1 (jobs/fail th/*system* job-id {:type :not-found
                                                :code :job-owner-unavailable
                                                :hint "owner unavailable"}))))
    (t/is (= uuid/zero (:profile-id @event)))
    (t/is (nil? (:resource-id (jobs/get-job th/*system* job-id))))
    (t/is (nil? (storage/get-object (storage/resolve th/*system*) (:resource-id resource))))))

(t/deftest import-rejects-stale-owner-context
  (let [profile (th/create-profile* 1)
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)})
        context (jobs/make-context (jobs/get-job th/*system* job-id))
        called  (atom false)]
    (th/db-update! :job {:profile-id nil} {:id job-id})
    (let [error (with-redefs [js/load-input (fn [& _] (tmp/tempfile*))
                              v3/import-files! (fn [_] (reset! called true))]
                  (try
                    (import-binfile/execute-import th/*system* context (import-params profile))
                    nil
                    (catch Throwable cause cause)))]
      (t/is (= :job-owner-unavailable (:code (ex-data error))))
      (t/is (true? (::worker/non-retryable (ex-data error))))
      (t/is (false? @called)))))

(t/deftest import-rejects-context-captured-before-profile-delete
  (let [profile-id (uuid/next)
        _          (th/db-insert! :profile {:id profile-id
                                            :email (str profile-id "@example.test")
                                            :password "test"})
        job-id     (th/create-job* :import-binfile {:profile-id profile-id})
        context    (jobs/make-context (jobs/get-job th/*system* job-id))
        loaded     (atom false)]
    (th/db-force-delete :profile {:id profile-id})
    (t/is (nil? (:profile-id (jobs/get-job th/*system* job-id))))
    (let [error (with-redefs [js/load-input (fn [& _] (reset! loaded true))]
                  (try
                    (import-binfile/execute-import th/*system* context
                                                   {:project-id (uuid/next) :name "package" :version 3})
                    nil
                    (catch Throwable cause cause)))]
      (t/is (= :job-owner-unavailable (:code (ex-data error))))
      (t/is (false? @loaded)))))

(t/deftest export-rechecks-owner-before-publishing
  (let [profile   (th/create-profile* 1)
        job-id    (th/create-job* :export-binfile {:profile-id (:id profile)})
        context   (jobs/make-context (jobs/get-job th/*system* job-id))
        published (atom false)
        error     (with-redefs [v3/export-files! (fn [_]
                                                   (th/db-update! :job {:profile-id nil} {:id job-id}))
                                js/put-resource (fn [& _] (reset! published true))]
                    (try
                      (export-binfile/execute-export th/*system* context
                                                     {:file-ids #{} :export-type :detach-libraries})
                      nil
                      (catch Throwable cause cause)))]
    (t/is (= :job-owner-unavailable (:code (ex-data error))))
    (t/is (false? @published))))

(t/deftest import-owner-lock-contention-is-retryable
  (let [profile  (th/create-profile* 1)
        job-id   (th/create-job* :import-binfile {:profile-id (:id profile)})
        context  (jobs/make-context (jobs/get-job th/*system* job-id))
        loaded   (atom false)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" (:id profile)])
                  (let [error (with-redefs [js/load-input (fn [& _] (reset! loaded true))]
                                (try
                                  (import-binfile/execute-import th/*system* context (import-params profile))
                                  nil
                                  (catch Throwable cause cause)))]
                    (t/is (= ::worker/retry (:type (ex-data error))))
                    (t/is (= ::worker/noop (:strategy (ex-data error))))
                    (t/is (false? @loaded)))))))

(defn- check-runner-owner-contention
  [job-name params resource called]
  (let [profile      (th/create-profile* 1)
        profile-id   (:id profile)
        resource     (when resource
                       (js/put-resource th/*system* profile-id
                                        {:content (storage/content (.getBytes "package" "UTF-8"))
                                         :filename "package"
                                         :mtype "application/zip"}))
        job-id       (th/create-job* job-name {:profile-id profile-id
                                               :resource-id (:resource-id resource)})
        scheduled-at (ct/truncate (ct/now) :millisecond)
        queue        (str "owner-contention-" (uuid/next))
        queue-key    (worker/queue-key (cf/get :tenant) queue)
        conn         (rds/connect {::rds/client (get th/*system* :app.redis/client)
                                   ::mtx/metrics (get th/*system* :app.metrics/metrics)})
        cfg          (assoc th/*system*
                            ::rds/conn conn
                            ::runner/id "owner-contention"
                            ::runner/queue queue
                            ::runner/timeout (ct/duration "1s")
                            ::worker/tenant (cf/get :tenant))
        push         (fn [at]
                       (rds/rpush conn queue-key
                                  [(json/encode [(str job-id) (ct/format-inst at)])]))]
    (try
      (th/db-update! :job {:status "new"
                           :queue queue
                           :scheduled-at scheduled-at
                           :params (db/json (params profile))}
                     {:id job-id})
      (db/tx-run! th/*system*
                  (fn [tx-cfg]
                    (db/exec-one! tx-cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" profile-id])
                    (push scheduled-at)
                    (#'runner/run-worker-loop cfg)))
      (let [job (th/db-get :job {:id job-id})]
        (t/is (= "retry" (:status job)))
        (t/is (= 0 (:retry-num job)))
        (t/is (= :job-owner-busy (:code (jobs/decode-job-error (:error job)))))
        (t/is (= (:resource-id resource) (:resource-id job)))
        (when resource
          (t/is (some? (storage/get-object (storage/resolve th/*system*) (:resource-id resource)))))
        (t/is (false? @called))
        (push scheduled-at)
        (#'runner/run-worker-loop cfg)
        (t/is (= "retry" (:status (th/db-get :job {:id job-id}))))
        (t/is (false? @called))
        (th/db-force-delete :profile {:id profile-id})
        (push (:scheduled-at job))
        (with-redefs [audit/submit (fn [& _])]
          (#'runner/run-worker-loop cfg))
        (t/is (= "failed" (:status (th/db-get :job {:id job-id}))))
        (when resource
          (t/is (nil? (:resource-id (th/db-get :job {:id job-id})))))
        (t/is (false? @called)))
      (finally
        (rds/del conn queue-key)
        (rds/close conn)))))

(t/deftest import-runner-retries-locked-owner-without-losing-input
  (let [called (atom false)]
    (with-redefs [js/load-input (fn [& _] (reset! called true))]
      (check-runner-owner-contention :import-binfile import-params true called))))

(t/deftest export-runner-retries-locked-owner-without-stale-execution
  (let [called (atom false)]
    (with-redefs [v3/export-files! (fn [& _] (reset! called true))]
      (check-runner-owner-contention :export-binfile
                                     (fn [_] {:file-ids #{} :export-type :detach-libraries})
                                     false called))))

(defn- check-import-second-lock-retry
  [content expected-status]
  (let [profile      (th/create-profile* 1)
        profile-id   (:id profile)
        resource     (js/put-resource th/*system* profile-id
                                      {:content (storage/content content)
                                       :filename "package"
                                       :mtype "application/zip"})
        job-id       (th/create-job* :import-binfile {:profile-id profile-id
                                                      :resource-id (:resource-id resource)})
        scheduled-at (ct/truncate (ct/now) :millisecond)
        queue        (str "second-owner-lock-" (uuid/next))
        queue-key    (worker/queue-key (cf/get :tenant) queue)
        conn         (rds/connect {::rds/client (get th/*system* :app.redis/client)
                                   ::mtx/metrics (get th/*system* :app.metrics/metrics)})
        cfg          (assoc th/*system*
                            ::rds/conn conn
                            ::runner/id "second-owner-lock"
                            ::runner/queue queue
                            ::runner/timeout (ct/duration "1s")
                            ::worker/tenant (cf/get :tenant))
        push         (fn [at]
                       (rds/rpush conn queue-key
                                  [(json/encode [(str job-id) (ct/format-inst at)])]))
        lock-error   (atom nil)
        input-path   (atom nil)
        load-input   js/load-input]
    (try
      (th/db-update! :job {:status "new"
                           :queue queue
                           :scheduled-at scheduled-at
                           :params (db/json (import-params profile))}
                     {:id job-id})
      (push scheduled-at)
      (with-redefs [js/load-input
                    (fn [cfg context]
                      (let [input (load-input cfg context)]
                        (reset! input-path input)
                        (reset! lock-error
                                (try
                                  (db/tx-run! th/*system*
                                              (fn [tx-cfg]
                                                (db/exec-one! tx-cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE NOWAIT" profile-id])))
                                  nil
                                  (catch java.sql.SQLException cause cause)))
                        input))]
        (#'runner/run-worker-loop cfg))
      (t/is (= "55P03" (some-> @lock-error .getSQLState)))
      (let [job (th/db-get :job {:id job-id})]
        (t/is (= expected-status (:status job)))
        (t/is (false? (fs/exists? @input-path)))
        (when (= expected-status "completed")
          (t/is (seq (get-in (jobs/get-job th/*system* job-id) [:result :file-ids]))))
        (t/is (nil? (:resource-id (th/db-get :job {:id job-id}))))
        (t/is (nil? (storage/get-object (storage/resolve th/*system*) (:resource-id resource)))))
      (finally
        (rds/del conn queue-key)
        (rds/close conn)))))

(t/deftest import-runner-holds-owner-lock-while-loading-and-completes
  (let [path (-> "backend_tests/test_files/svg-attrs-camel-case.penpot" io/resource io/file .toPath)]
    (check-import-second-lock-retry (java.nio.file.Files/readAllBytes path) "completed")))

(t/deftest import-runner-holds-owner-lock-while-loading-and-releases-on-failure
  (check-import-second-lock-retry (.getBytes "invalid package" "UTF-8") "failed"))
