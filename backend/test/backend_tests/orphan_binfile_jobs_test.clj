;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.orphan-binfile-jobs-test
  (:require
   [app.binfile.v3 :as v3]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.storage :as js]
   [app.loggers.audit :as audit]
   [app.storage :as storage]
   [app.storage.tmp :as tmp]
   [app.tasks.export-binfile :as export-binfile]
   [app.tasks.import-binfile :as import-binfile]
   [app.worker :as worker]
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
      (t/is (= 1 (jobs/fail (th/get-attempt-cfg th/*system* job-id)
                            job-id {:type :not-found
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
                      (export-binfile/execute-export (th/get-attempt-cfg th/*system* job-id) context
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
        job-id       (jobs/submit th/*system*
                                  (cond-> {::jobs/name job-name
                                           ::jobs/queue :binfile
                                           ::jobs/profile-id profile-id
                                           ::jobs/max-retries 0
                                           ::jobs/params (params profile)}
                                    resource (assoc ::jobs/resource-id (:resource-id resource))))]
    (db/tx-run! th/*system*
                (fn [tx-cfg]
                  (db/exec-one! tx-cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" profile-id])
                  (th/execute-job th/*system* {:id job-id})))
    (let [job (th/db-get :job {:id job-id})]
      (t/is (= "retry" (:status job)))
      (t/is (= 0 (:retry-num job)))
      (t/is (= 1 (:attempt-no job)))
      (t/is (false? (:replay-safe job)))
      (t/is (= :job-owner-busy (:code (jobs/decode-job-error (:error job)))))
      (t/is (= (:resource-id resource) (:resource-id job)))
      (when resource
        (t/is (some? (storage/get-object (storage/resolve th/*system*) (:resource-id resource)))))
      (t/is (false? @called))
      (t/is (ct/is-after? (:scheduled-at job) (:modified-at job)))
      (th/db-force-delete :profile {:id profile-id})
      (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id job-id})
      (with-redefs [audit/submit (fn [& _])]
        (let [{:keys [status attempt-no error]} (th/execute-job th/*system* {:id job-id})]
          (t/is (= "failed" status))
          (t/is (= 2 attempt-no))
          (t/is (= :job-owner-unavailable (:code error)))))
      (when resource
        (t/is (nil? (:resource-id (th/db-get :job {:id job-id})))))
      (t/is (false? @called)))))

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

(defn- check-import-owner-lock
  [content expected-status]
  (let [profile      (th/create-profile* 1)
        profile-id   (:id profile)
        resource     (js/put-resource th/*system* profile-id
                                      {:content (storage/content content)
                                       :filename "package"
                                       :mtype "application/zip"})
        job-id       (jobs/submit th/*system* {::jobs/name :import-binfile
                                               ::jobs/queue :binfile
                                               ::jobs/profile-id profile-id
                                               ::jobs/resource-id (:resource-id resource)
                                               ::jobs/params (import-params profile)})
        lock-error   (atom nil)
        input-path   (atom nil)
        load-input   js/load-input]
    (with-redefs [js/load-input (fn [cfg context]
                                  (let [input (load-input cfg context)]
                                    (reset! input-path input)
                                    (reset! lock-error
                                            (try
                                              (db/exec-one! th/*system* ["SELECT id FROM profile WHERE id = ? FOR UPDATE NOWAIT" profile-id])
                                              nil
                                              (catch java.sql.SQLException cause cause)))
                                    input))]
      (th/execute-job th/*system* {:id job-id}))
    (t/is (= "55P03" (some-> @lock-error .getSQLState)))
    (let [job (jobs/get-job th/*system* job-id)]
      (t/is (= expected-status (:status job)))
      (t/is (false? (fs/exists? @input-path)))
      (when (= expected-status "completed")
        (t/is (seq (get-in job [:result :file-ids]))))
      (t/is (nil? (:resource-id job)))
      (t/is (nil? (storage/get-object (storage/resolve th/*system*) (:resource-id resource)))))))

(t/deftest import-runner-holds-owner-lock-while-loading-and-completes
  (let [path (-> "backend_tests/test_files/svg-attrs-camel-case.penpot" io/resource io/file .toPath)]
    (check-import-owner-lock (java.nio.file.Files/readAllBytes path) "completed")))

(t/deftest import-runner-holds-owner-lock-while-loading-and-releases-on-failure
  (check-import-owner-lock (.getBytes "invalid package" "UTF-8") "failed"))
