;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.upload-sessions-gc-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.rpc.commands.media :as media]
   [app.storage :as sto]
   [app.tasks.upload-sessions-gc :as uploads]
   [backend-tests.helpers :as th]
   [backend-tests.job-attempt-fixture :as attempt]
   [clojure.test :as t])
  (:import
   java.sql.SQLException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-session
  [profile-id created-at deleted-at]
  (let [session-id (uuid/next)
        blob       (sto/put-object! (::sto/storage th/*system*)
                                    {::sto/content (sto/content "upload chunk")
                                     :bucket "upload-session"
                                     :content-type "application/octet-stream"})]
    (th/db-insert! :upload-session {:id session-id
                                    :profile-id profile-id
                                    :created-at created-at
                                    :deleted-at deleted-at
                                    :total-chunks 1})
    (th/db-insert! :upload-session-chunk {:session-id session-id
                                          :chunk-index 0
                                          :object-id (:id blob)})
    {:session-id session-id :object-id (:id blob)}))

(defn- get-session
  [id]
  (th/db-get :upload-session {:id id} {::db/remove-deleted false}))

(defn- get-chunks
  [session-id]
  (th/db-query :upload-session-chunk {:session-id session-id}))

(defn- get-blob
  [id]
  (th/db-get :storage-object {:id id} {::db/remove-deleted false}))

(defn- submit-import
  [{:keys [id default-project-id default-team-id]} session-id]
  (jobs/submit th/*system* {::jobs/name :import-binfile
                            ::jobs/queue :binfile-processing
                            ::jobs/profile-id id
                            ::jobs/params {:project-id default-project-id
                                           :team-id default-team-id
                                           :upload-id session-id
                                           :name "imported"}}))

(defn- assert-upload-kept
  [{:keys [session-id object-id]}]
  (t/is (= {:processed 0} (th/run-task! :upload-sessions-gc)))
  (t/is (some? (get-session session-id)))
  (t/is (= [object-id] (mapv :object-id (get-chunks session-id))))
  (t/is (nil? (:touched-at (get-blob object-id)))))

(t/deftest expired-consumed-session-releases-its-chunk-even-with-an-active-import
  (let [profile                        (th/create-profile* 1)
        {:keys [session-id object-id]} (create-session (:id profile) (ct/in-past "10m") (ct/in-past "5m"))]
    (submit-import profile session-id)
    (t/is (= {:processed 1} (th/run-task! :upload-sessions-gc)))
    (t/is (nil? (get-session session-id)))
    (t/is (empty? (get-chunks session-id)))
    (let [blob (get-blob object-id)]
      (t/is (some? (:touched-at blob)))
      (t/is (nil? (:deleted-at blob))))))

(t/deftest abandoned-session-releases-its-chunk
  (let [profile-id                     (:id (th/create-profile* 1))
        {:keys [session-id object-id]} (create-session profile-id (ct/in-past "61m") nil)]
    (t/is (= {:processed 1} (th/run-task! :upload-sessions-gc)))
    (t/is (nil? (get-session session-id)))
    (t/is (empty? (get-chunks session-id)))
    (t/is (some? (:touched-at (get-blob object-id))))))

(t/deftest an-old-upload-is-kept-while-its-import-is-running
  (let [profile (th/create-profile* 1)
        upload  (create-session (:id profile) (ct/in-past "61m") nil)
        job-id  (submit-import profile (:session-id upload))]
    (t/is (= job-id (:id (th/claim-job th/*system* job-id))))
    (assert-upload-kept upload)))

(t/deftest an-old-upload-is-kept-while-its-import-waits-for-retry
  (let [profile (th/create-profile* 1)
        upload  (create-session (:id profile) (ct/in-past "61m") nil)
        job-id  (submit-import profile (:session-id upload))]
    ;; An older worker could leave an import waiting for an owner lock.
    (th/db-update! :job {:status "retry" :attempt-no 1 :scheduled-at (ct/in-future "1m")}
                   {:id job-id})
    (assert-upload-kept upload)))

(t/deftest an-old-upload-is-kept-for-a-legacy-scheduled-import-in-another-tenant
  (let [profile (th/create-profile* 1)
        upload  (create-session (:id profile) (ct/in-past "61m") nil)
        job-id  (uuid/next)]
    (th/db-insert! :job {:id job-id
                         :name "import-binfile"
                         :queue "binfile"
                         :status "scheduled"
                         :tenant (str (cf/get :tenant) "-other")
                         :profile-id (:id profile)
                         :params (db/json {:upload-id (:session-id upload)})})
    (assert-upload-kept upload)
    (th/db-update! :job {:status "aborted"} {:id job-id})
    (t/is (= {:processed 1} (th/run-task! :upload-sessions-gc)))
    (t/is (nil? (get-session (:session-id upload))))))

(t/deftest a-recent-unconsumed-session-keeps-its-chunk
  (let [profile-id                     (:id (th/create-profile* 1))
        {:keys [session-id object-id]} (create-session profile-id (ct/in-past "59m") nil)]
    (t/is (= {:processed 0} (th/run-task! :upload-sessions-gc)))
    (t/is (some? (get-session session-id)))
    (t/is (= [object-id] (mapv :object-id (get-chunks session-id))))
    (t/is (nil? (:touched-at (get-blob object-id))))))

(t/deftest a-consumed-session-with-a-future-deadline-keeps-its-chunk
  (let [profile-id                     (:id (th/create-profile* 1))
        {:keys [session-id object-id]} (create-session profile-id (ct/in-past "2h") (ct/in-future "1h"))]
    (t/is (= {:processed 0} (th/run-task! :upload-sessions-gc)))
    (t/is (some? (get-session session-id)))
    (t/is (= [object-id] (mapv :object-id (get-chunks session-id))))
    (t/is (nil? (:touched-at (get-blob object-id))))))

(t/deftest an-in-flight-consumption-keeps-its-mapping-until-the-next-sweep
  (let [profile-id                     (:id (th/create-profile* 1))
        {:keys [session-id object-id]} (create-session profile-id (ct/in-past "2h") nil)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (media/consume-upload-session conn profile-id session-id)
                  (t/is (= {:processed 0} (th/run-task! :upload-sessions-gc)))
                  (t/is (= [object-id] (mapv :object-id (get-chunks session-id))))
                  (t/is (nil? (:touched-at (get-blob object-id))))))
    (t/is (= {:processed 1} (th/run-task! :upload-sessions-gc)))
    (t/is (empty? (get-chunks session-id)))
    (t/is (some? (:touched-at (get-blob object-id))))))

(t/deftest a-failed-chunk-rolls-back-its-mapping-and-touch-without-stalling-others
  (let [profile-id                      (:id (th/create-profile* 1))
        {:keys [session-id object-id]}  (create-session profile-id (ct/in-past "3h") nil)
        later                           (create-session profile-id (ct/in-past "2h") nil)
        delete                          db/delete!]
    (with-redefs [db/delete! (fn [cfg table where & opts]
                               (when (and (= table :upload-session) (= where {:id session-id}))
                                 (throw (ex-info "session delete failed" {})))
                               (apply delete cfg table where opts))]
      (t/is (= {:processed 1} (th/run-task! :upload-sessions-gc {:chunk-size 1}))))
    (t/is (some? (get-session session-id)))
    (t/is (= [object-id] (mapv :object-id (get-chunks session-id))))
    (t/is (nil? (:touched-at (get-blob object-id))))
    (t/is (nil? (get-session (:session-id later))))
    (t/is (= {:processed 1} (th/run-task! :upload-sessions-gc)))))

(defn- run-upload-gc-with-failed-purge
  [cause]
  (let [profile-id                     (:id (th/create-profile* 1))
        {:keys [session-id object-id]} (create-session profile-id (ct/in-past "3h") nil)
        later                          (create-session profile-id (ct/in-past "2h") nil)
        purge                          @#'uploads/purge-upload-session
        attempted                      (volatile! #{})
        outcome                        (try
                                         (with-redefs [uploads/purge-upload-session
                                                       (fn [cfg id]
                                                         (let [result (purge cfg id)]
                                                           (vswap! attempted conj id)
                                                           (when (= id session-id)
                                                             (throw cause))
                                                           result))]
                                           (th/run-task! :upload-sessions-gc {:chunk-size 1}))
                                         (catch InterruptedException cause
                                           cause))]
    (t/is (some? (get-session session-id)))
    (t/is (= [object-id] (mapv :object-id (get-chunks session-id))))
    (t/is (nil? (:touched-at (get-blob object-id))))
    {:outcome outcome
     :later-attempted (contains? @attempted (:session-id later))
     :later-session (get-session (:session-id later))
     :later-chunks (mapv :object-id (get-chunks (:session-id later)))
     :later-object (:object-id later)
     :later-touch (:touched-at (get-blob (:object-id later)))}))

(t/deftest wrapped-jdbc-interruption-rolls-back-upload-purge-and-stops-the-scan
  (let [interrupted (InterruptedException.)
        result      (run-upload-gc-with-failed-purge (SQLException. "JDBC interrupted" interrupted))]
    (t/is (identical? interrupted (:outcome result)))
    (t/is (false? (:later-attempted result)))
    (t/is (some? (:later-session result)))
    (t/is (= [(:later-object result)] (:later-chunks result)))
    (t/is (nil? (:later-touch result)))))

(t/deftest ordinary-sql-error-in-upload-purge-allows-the-next-batch
  (let [result (run-upload-gc-with-failed-purge (SQLException. "Upload purge failed"))]
    (t/is (= {:processed 1} (:outcome result)))
    (t/is (nil? (:later-session result)))
    (t/is (empty? (:later-chunks result)))
    (t/is (some? (:later-touch result)))))

(t/deftest interrupted-upload-sweep-rechecks-active-imports-on-the-next-run
  (let [profile (th/create-profile* 1)
        first   (create-session (:id profile) (ct/in-past "3h") nil)
        later   (create-session (:id profile) (ct/in-past "2h") nil)
        params {:chunk-size 1}
        job-id (attempt/claim-with-expired-lease :upload-sessions-gc params)]
    (attempt/interrupt-gc-after-first-batch job-id params)
    (t/is (nil? (get-session (:session-id first))))
    (t/is (empty? (get-chunks (:session-id first))))
    (t/is (some? (:touched-at (get-blob (:object-id first)))))
    (let [id (submit-import profile (:session-id later))]
      (assert-upload-kept later)
      (th/db-update! :job {:status "failed"} {:id id}))
    (t/is (= {:processed 1} (th/run-task! :upload-sessions-gc)))
    (t/is (nil? (get-session (:session-id later))))
    (t/is (empty? (get-chunks (:session-id later))))
    (t/is (some? (:touched-at (get-blob (:object-id later)))))))
