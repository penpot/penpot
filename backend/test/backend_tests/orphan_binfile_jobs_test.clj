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
   [app.rpc.commands.media :as media]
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

(t/deftest detached-import-failure-records-unknown-actor
  (let [profile-id (uuid/next)
        _          (th/db-insert! :profile {:id profile-id
                                            :email (str profile-id "@example.test")
                                            :password "test"})
        params     {:project-id (uuid/next) :team-id (uuid/next) :upload-id (uuid/next)
                    :name "package" :version 3}
        job-id     (th/create-job* :import-binfile {:profile-id profile-id :params params})
        events     (atom [])]
    (th/db-force-delete :profile {:id profile-id})
    (with-redefs [audit/submit (fn [_ value] (swap! events conj value))]
      (t/is (= 1 (jobs/fail (th/get-attempt-cfg th/*system* job-id)
                            job-id {:type :not-found
                                    :code :job-owner-unavailable
                                    :hint "owner unavailable"}))))
    (t/is (= "failed" (:status (jobs/get-job th/*system* job-id))))
    (t/is (= [uuid/zero] (mapv :profile-id @events)))
    (t/is (= "failed" (get-in @events [0 :props :status])))))

(t/deftest import-rejects-stale-owner-context
  (let [profile (th/create-profile* 1)
        params  (assoc (import-params profile) :upload-id (uuid/next))
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile) :params params})
        context (jobs/make-context (jobs/get-job th/*system* job-id))
        called  (atom false)]
    (th/db-update! :job {:profile-id nil} {:id job-id})
    (let [error (with-redefs [media/validate-upload-session (fn [& _] (reset! called true))]
                  (try
                    (import-binfile/execute th/*system* context params)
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
        params     {:project-id (uuid/next) :upload-id (uuid/next) :name "package" :version 3}
        job-id     (th/create-job* :import-binfile {:profile-id profile-id :params params})
        context    (jobs/make-context (jobs/get-job th/*system* job-id))
        loaded     (atom false)]
    (th/db-force-delete :profile {:id profile-id})
    (t/is (nil? (:profile-id (jobs/get-job th/*system* job-id))))
    (let [error (with-redefs [media/validate-upload-session (fn [& _] (reset! loaded true))]
                  (try
                    (import-binfile/execute th/*system* context params)
                    nil
                    (catch Throwable cause cause)))]
      (t/is (= :job-owner-unavailable (:code (ex-data error))))
      (t/is (false? @loaded)))))

(defn- submit-export
  [profile-id]
  (jobs/submit th/*system* {::jobs/name :export-binfile
                            ::jobs/queue :binfile-processing
                            ::jobs/profile-id profile-id
                            ::jobs/max-retries 0
                            ::jobs/params {:file-ids #{} :export-type :detach-libraries}}))

(t/deftest export-rejects-owner-detached-after-claim
  (let [profile-id (:id (th/create-profile* 1))
        job-id     (submit-export profile-id)
        claim      (th/claim-job th/*system* job-id)]
    (th/db-update! :job {:profile-id nil} {:id job-id})
    (with-redefs [v3/export-files! (fn [_] (t/is false "generated a detached export"))]
      (#'runner/run-job th/*system* claim))
    (let [job (jobs/get-job th/*system* job-id)]
      (t/is (= "failed" (:status job)))
      (t/is (= :job-owner-unavailable (:code (jobs/decode-job-error (:error job)))))
      (t/is (nil? (:resource-id job))))))

(t/deftest export-completes-while-an-owner-update-holds-the-profile-lock
  (let [profile-id (:id (th/create-profile* 1))
        job-id     (submit-export profile-id)
        calls      (atom 0)]
    (with-redefs [v3/export-files! (fn [_] (swap! calls inc))]
      (db/tx-run! th/*system*
                  (fn [tx-cfg]
                    (db/exec-one! tx-cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" profile-id])
                    (db/update! tx-cfg :profile {:fullname "New name"} {:id profile-id})
                    (th/execute-job th/*system* {:id job-id}))))
    (let [job (jobs/get-job th/*system* job-id)]
      (t/is (= "completed" (:status job)))
      (t/is (uuid? (:resource-id job)))
      (t/is (= 0 (:retry-num job) (:max-retries job)))
      (t/is (= 1 (:attempt-no job) @calls))
      (t/is (false? (:replay-safe job))))))

(t/deftest export-completes-after-profile-delete-rolls-back
  (let [id      (uuid/next)
        _       (th/db-insert! :profile {:id id :email (str id "@example.test") :password "test"})
        job-id  (submit-export id)
        claim   (th/claim-job th/*system* job-id)
        cfg     (th/get-attempt-cfg th/*system* job-id)
        outcome (with-redefs [v3/export-files! (constantly nil)]
                  (db/tx-run! (assoc th/*system* ::db/rollback true)
                              (fn [tx]
                                (db/disable-deletion-protection (::db/conn tx))
                                (db/delete! tx :profile {:id id})
                                (t/is (nil? (jobs/get-job-owner-id tx job-id)))
                                (#'runner/execute-job cfg claim {:heartbeat-sink (constantly true)}))))]
    (#'runner/save-outcome cfg claim outcome)
    (let [job (jobs/get-job cfg job-id)]
      (t/is (= "completed" (:status job)))
      (t/is (= id (:profile-id job)))
      (t/is (uuid? (:resource-id job))))))

(t/deftest future-profile-deletion-does-not-detach-an-export
  (let [id     (:id (th/create-profile* 1))
        job-id (submit-export id)]
    (th/db-update! :profile {:deleted-at (ct/in-future {:days 7})} {:id id})
    (with-redefs [v3/export-files! (constantly nil)]
      (t/is (= "completed" (:status (th/execute-job th/*system* {:id job-id})))))))

(defn- check-unpublished-export
  [during-generation during-upload expected-status]
  (let [job-id (submit-export (:id (th/create-profile* 1)))
        put    js/put-resource
        object (atom nil)
        calls  (atom 0)]
    (with-redefs [v3/export-files! (fn [_]
                                     (swap! calls inc)
                                     (during-generation job-id))
                  js/put-resource (fn [& args]
                                    (during-upload job-id)
                                    (let [resource (apply put args)]
                                      (reset! object (:resource-id resource))
                                      resource))]
      (let [job (th/execute-job th/*system* {:id job-id})]
        (t/is (= expected-status (:status job)))
        (t/is (= 1 @calls (:attempt-no job)))
        (t/is (false? (:replay-safe job)))
        (t/is (nil? (:resource-id job)))
        (t/is (nil? (:result job)))
        (t/is (uuid? @object))
        (t/is (some? (:touched-at (th/db-get :storage-object {:id @object}))))))))

(t/deftest export-detached-during-generation-uploads-but-does-not-publish
  (check-unpublished-export #(th/db-update! :job {:profile-id nil} {:id %}) identity "cancelled"))

(t/deftest export-cancelled-during-upload-does-not-publish
  (check-unpublished-export identity #(jobs/cancel th/*system* %) "cancelled"))

(t/deftest export-expired-during-upload-does-not-publish
  (check-unpublished-export identity #(th/db-update! :job {:lease-until (ct/in-past "1s")} {:id %}) "running"))

(defn- check-import-input-release
  [content expected-status]
  (let [profile      (th/create-profile* 1)
        profile-id   (:id profile)
        upload-id    (th/stage-chunked-upload profile-id content)
        job-id       (jobs/submit th/*system* {::jobs/name :import-binfile
                                               ::jobs/queue :binfile-processing
                                               ::jobs/profile-id profile-id
                                               ::jobs/params (assoc (import-params profile) :upload-id upload-id)})
        input-path   (atom nil)
        assemble     media/assemble-upload-chunks]
    (with-redefs [media/assemble-upload-chunks
                  (fn [& args]
                    (let [{:keys [path] :as assembled} (apply assemble args)]
                      (t/is (fs/exists? path))
                      (reset! input-path path)
                      assembled))]
      (th/execute-job th/*system* {:id job-id}))
    (let [job (jobs/get-job th/*system* job-id)]
      (t/is (= expected-status (:status job)))
      (t/is (some? @input-path))
      (t/is (false? (fs/exists? @input-path)))
      (when (= expected-status "completed")
        (t/is (seq (get-in job [:result :file-ids]))))
      (t/is (nil? (:resource-id job)))
      (t/is (some? (:deleted-at (th/db-get :upload-session {:id upload-id} {::db/remove-deleted false}))))
      (t/is (some? (th/db-get :upload-session-chunk {:session-id upload-id}))))))

(t/deftest import-runner-removes-assembled-input-on-success
  (let [path (-> "backend_tests/test_files/svg-attrs-camel-case.penpot" io/resource io/file .toPath)]
    (check-import-input-release (java.nio.file.Files/readAllBytes path) "completed")))

(t/deftest import-runner-removes-assembled-input-on-failure
  (check-import-input-release (.getBytes "invalid package" "UTF-8") "failed"))
