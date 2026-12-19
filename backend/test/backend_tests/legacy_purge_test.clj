;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.legacy-purge-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [app.tasks.purge-authorization :as authorization]
   [app.tasks.purge-queue :as purge-queue]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]])
  (:import
   (java.util.concurrent CountDownLatch TimeUnit)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(defn- create-deleted-file!
  "Creates a file with a deletion deadline."
  [profile i deleted-at]
  (let [file (th/create-file* i {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)})]
    (th/db-update! :file {:deleted-at deleted-at} {:id (:id file)})
    file))

(defn- block-file!
  "Leaves an unmarked `file_media_object` pointing at the file, which is what
  happens in production: a child that the deletion cascade did not mark. Its
  `NO ACTION` foreign key used to block file deletion."
  [file]
  (let [media (sto/put-object! (::sto/storage th/*system*)
                               {::sto/content (sto/content "media")
                                :content-type "text/plain"
                                :bucket "file-media-object"})]
    (th/create-file-media-object* {:file-id (:id file)
                                   :media-id (:id media)})))

(defn- create-storage-object
  [content]
  (sto/put-object! (::sto/storage th/*system*)
                   {::sto/content (sto/content content)
                    :content-type "text/plain"
                    :bucket "file-media-object"}))

(defn- find-file
  [id]
  (th/db-get :file {:id id} {::db/remove-deleted false}))

(defn- run-purge-job
  [name]
  (let [row (first (th/db-query :job {:name name :status "new"}))]
    (t/is (some? row))
    (th/execute-job th/*system* row)))

(defn- resume-purge-job
  [job]
  (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)])
  (th/execute-job th/*system* job))

(defn- resume-profile
  [profile-id]
  (resume-purge-job (th/db-get :job {:name "purge-profile" :label (str "profile:" profile-id)})))

(defn- submit-profile-reason
  [name params]
  (let [id (jobs/submit th/*system* {::jobs/name name ::jobs/queue :purge
                                     ::jobs/replay-safe true ::jobs/params params})]
    (th/execute-job th/*system* (th/db-get :job {:id id}))))

(defn- run-reason-purge
  [object id]
  (let [[job key] (case object
                    :file [:purge-file :file-id]
                    :project [:purge-project :project-id]
                    :team [:purge-team :team-id]
                    :profile [:purge-profile :profile-id])]
    (:result (submit-profile-reason job {key id :reason {:version 1 :root {:type object :id id}}}))))

(defn- purge-owned-default-team
  [has-file]
  (let [team-job (run-purge-job "purge-team")]
    (t/is (= "retry" (:status team-job)))
    (if has-file
      (let [project-job (run-purge-job "purge-project")]
        (t/is (= "retry" (:status project-job)))
        (t/is (= {:deleted true} (:result (run-purge-job "purge-file"))))
        (t/is (= {:deleted true} (:result (resume-purge-job project-job)))))
      (t/is (= {:deleted true} (:result (run-purge-job "purge-project")))))
    (t/is (= {:deleted true} (:result (resume-purge-job team-job))))))

(defn- start-profile-reason
  []
  (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
  (run-purge-job "purge-profile"))

(t/deftest deletes-the-pending-files
  (let [profile (th/create-profile* 1)
        file    (create-deleted-file! profile 1 (ct/in-past "10m"))
        result  (run-reason-purge :file (:id file))]

    (t/is (= {:deleted true} result))
    (t/is (nil? (find-file (:id file))))))

(t/deftest file-reason-scheduler-discovers-due-files
  (let [profile (th/create-profile* 1)
        due     (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        future  (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id due)})
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id (:id future)})
    (t/is (= {:admitted 1} (th/run-task! :purge-file-scheduler {})))
    (t/is (= {:deleted true} (:result (run-purge-job "purge-file"))))
    (t/is (nil? (find-file (:id due))))
    (t/is (some? (find-file (:id future))))))

(t/deftest queued-file-reason-purge-rechecks-restoration
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        id      (:id file)]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id id})
    (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                              ::jobs/params {:file-id id
                                             :reason {:version 1 :root {:type :file :id id}}}})
    (th/db-update! :file {:deleted-at nil} {:id id})
    (t/is (= {:deleted false} (:result (run-purge-job "purge-file"))))
    (t/is (some? (find-file id)))))

(t/deftest marked-project-does-not-block-an-expired-file
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        old     (ct/in-past "10m")]
    (th/db-update! :project {:deleted-at old} {:id (:id project)})
    (th/db-update! :file {:deleted-at old} {:id (:id file)})
    (t/is (= {:deleted true} (run-reason-purge :file (:id file))))
    (t/is (= {:deleted true} (run-reason-purge :project (:id project))))
    (t/is (nil? (find-file (:id file))))
    (t/is (nil? (th/db-get :project {:id (:id project)} {::db/remove-deleted false})))))

(t/deftest legacy-profile-payload-defers-to-reason-scheduler
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (th/db-update! :profile {:deleted-at (ct/in-past "10m")} {:id id})
    (t/is (= {:deleted false} (th/run-legacy-purge :profile id)))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
    (t/is (= "retry" (:status (run-purge-job "purge-profile"))))
    (t/is (some? (th/db-get :team-profile-rel {:profile-id id :team-id (:default-team-id profile)})))))

(t/deftest independently-expired-file-can-be-purged-under-a-due-profile
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        id      (:id profile)]
    (th/db-update! :profile {:deleted-at (ct/in-past "10m")} {:id id})
    (th/db-update! :file {:deleted-at (ct/in-past "10m")} {:id (:id file)})
    (t/is (= {:deleted true} (run-reason-purge :file (:id file))))
    (t/is (nil? (find-file (:id file))))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))))

(t/deftest shared-default-project-blocks-profile-reason-purge
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)
        other (th/create-profile* 2)]
    (th/db-insert! :project-profile-rel {:project-id default-project-id :profile-id (:id other)})
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
    (t/is (= "retry" (:status (run-purge-job "purge-profile"))))
    (t/is (= "retry" (:status (run-purge-job "purge-team"))))
    (let [job (first (th/db-query :job {:name "purge-project" :status "new"}))]
      (t/is (= "retry" (:status (th/execute-job th/*system* job)))))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (t/is (nil? (:deleted-at (th/db-get :team {:id default-team-id} {::db/remove-deleted false}))))
    (t/is (some? (th/db-get :project-profile-rel {:project-id default-project-id :profile-id (:id other)})))
    (t/is (some? (th/db-get :project {:id default-project-id} {::db/remove-deleted false})))))

(t/deftest profile-reason-purge-retries-when-default-project-is-locked
  (let [{:keys [id default-project-id]} (th/create-profile* 1)
        other (th/create-profile* 2)]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
    (t/is (= "retry" (:status (run-purge-job "purge-profile"))))
    (t/is (= "retry" (:status (run-purge-job "purge-team"))))
    (let [job (first (th/db-query :job {:name "purge-project" :status "new"}))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM project WHERE id = ? FOR UPDATE" default-project-id])
                    (t/is (= "retry" (:status (th/execute-job th/*system* job)))))))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (t/is (nil? (th/db-get :project-profile-rel {:project-id default-project-id :profile-id (:id other)})))))

(t/deftest independently-expired-file-can-commit-after-profile-deletion
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        at       (ct/in-past "1h")
        selected (promise)
        release  (CountDownLatch. 1)
        original authorization/get-locked-authorization
        task     (atom nil)]
    (th/db-update! :file {:deleted-at at} {:id file-id})
    (let [deadline (:deleted-at (find-file file-id))]
      (try
        (with-redefs-fn
          {#'authorization/get-locked-authorization
           (fn [conn object params]
             (let [result (original conn object params)]
               (when (and (= :file object) result)
                 (deliver selected [(:file-id result)])
                 (when-not (.await release 10 TimeUnit/SECONDS)
                   (throw (ex-info "collector release timed out" {}))))
               result))}
          (fn []
            (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
              (reset! task (future (run-reason-purge :file file-id)))
              (let [ids (deref selected 10000 ::timeout)]
                (t/is (= [file-id] ids) "collector must select the expired file")
                (when (= [file-id] ids)
                  (let [response (th/command! {::th/type :delete-profile
                                               ::rpc/profile-id (:id profile)})]
                    (t/is (nil? (:error response)))
                    (t/is (some? (:deleted-at (th/db-get :profile {:id (:id profile)}
                                                         {::db/remove-deleted false}))))
                    (t/is (= deadline (:deleted-at (find-file file-id)))
                          "profile deletion must not clear the file's expired mark")
                    (t/is (some? (find-file file-id)) "collector has not committed")))))))
        (finally
          (.countDown release)
          (when-let [collector @task]
            (let [result (deref collector 10000 ::timeout)]
              (when (= ::timeout result) (future-cancel collector))
              (t/is (= {:deleted true} result) "purge must commit after the profile mark")))))
      (t/is (nil? (find-file file-id))))))

(t/deftest committed-profile-deletion-preserves-independent-file-expiry
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (:id file)]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (let [deadline (:deleted-at (find-file file-id))]
      (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
        (t/is (nil? (:error (th/command! {::th/type :delete-profile
                                          ::rpc/profile-id (:id profile)}))))
        (t/is (some? (:deleted-at (th/db-get :profile {:id (:id profile)}
                                             {::db/remove-deleted false}))))
        (t/is (= deadline (:deleted-at (find-file file-id))))
        (t/is (= {:deleted true} (run-reason-purge :file file-id)))
        (t/is (nil? (find-file file-id)))))))

(t/deftest root-only-expired-file-protects-undated-retained-revision
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        revision (uuid/next)]
    (th/insert-history {:id revision :file-id file-id :kind fchanges/revision-kind})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (t/is (= {:processed 0} (th/run-task! :file-history-gc {})))
    (t/is (some? (find-file file-id)))
    (t/is (some? (th/db-get :file-change {:id revision :file-id file-id}
                            {::db/remove-deleted false})))))

(t/deftest history-gc-preserves-a-retained-revision-pair
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        revision (uuid/next)
        deadline (ct/in-past "1h")]
    (th/insert-history {:id revision :file-id file-id :kind fchanges/revision-kind :deleted-at deadline}
                       {:type "revision"})
    (t/is (= {:processed 0} (th/run-task! :file-history-gc {})))
    (t/is (some? (th/db-get :file-change {:id revision :file-id file-id}
                            {::db/remove-deleted false})))
    (t/is (some? (th/db-get :file-data {:id revision :file-id file-id}
                            {::db/remove-deleted false})))))

(t/deftest root-only-expired-file-allows-independent-legacy-revision-expiry
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        revision (uuid/next)]
    (th/insert-history {:id revision :file-id file-id :kind fchanges/revision-kind
                        :deleted-at (ct/in-past "2h")})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (t/is (= {:processed 1} (th/run-task! :file-history-gc {})))
    (t/is (nil? (th/db-get :file-change {:id revision :file-id file-id}
                           {::db/remove-deleted false})))
    (t/is (some? (find-file file-id)))))

(t/deftest root-only-expired-file-protects-revision-with-matching-deadline
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        revision (uuid/next)
        deadline (ct/in-past "1h")]
    (th/insert-history {:id revision :file-id file-id :kind fchanges/revision-kind :deleted-at deadline})
    (th/db-update! :file {:deleted-at deadline} {:id file-id})
    (t/is (= {:processed 0} (th/run-task! :file-history-gc {})))
    (t/is (some? (th/db-get :file-change {:id revision :file-id file-id}
                            {::db/remove-deleted false})))))

(t/deftest root-only-profile-allows-independent-legacy-revision-expiry
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        revision (uuid/next)
        snapshot (uuid/next)
        at       (ct/in-past "1h")]
    (th/insert-history {:id revision :file-id file-id :kind fchanges/revision-kind :deleted-at at})
    (th/insert-history {:id snapshot :file-id file-id :kind fchanges/snapshot-kind
                        :label "snapshot" :deleted-at at})
    (t/is (some? (:deleted-at (th/db-get :file-change {:id revision :file-id file-id}
                                         {::db/remove-deleted false}))))
    (th/db-update! :file {:deleted-at (ct/in-past "30m")} {:id file-id})
    (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
      (t/is (nil? (:error (th/command! {::th/type :delete-profile
                                        ::rpc/profile-id (:id profile)}))))
      (t/is (= {:processed 1} (th/run-task! :file-history-gc {})))
      (t/is (nil? (th/db-get :file-change {:id revision :file-id file-id}
                             {::db/remove-deleted false})))
      (t/is (some? (th/db-get :file-change {:id snapshot :file-id file-id}
                              {::db/remove-deleted false}))))))

(defn- check-legacy-linked-library-purge
  []
  (let [profile  (th/create-profile* 1)
        library  (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id library)
        fragment (uuid/next)
        link     {:file-id (:id consumer) :library-file-id file-id}
        before   (dissoc (find-file (:id consumer)) :features)]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id file-id})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (th/db-insert! :file-data {:id fragment :file-id file-id :type "fragment"
                               :deleted-at (ct/in-past "1h")})
    (t/is (some? (th/db-get :file-data {:id fragment :file-id file-id}
                            {::db/remove-deleted false})))
    (t/is (= {:deleted true} (run-reason-purge :file file-id)))
    (t/is (nil? (find-file file-id)))
    (t/is (nil? (th/db-get :file-library-rel link)))
    (t/is (nil? (th/db-get :file-library-sync link)))
    (t/is (= before (dissoc (find-file (:id consumer)) :features)))))

(t/deftest default-collector-preserves-linked-payload-until-file-delete
  (with-redefs [cf/flags (disj cf/flags :preserve-deleted-libraries :file-purge-jobs)]
    (check-legacy-linked-library-purge)))

(t/deftest preservation-without-file-jobs-does-not-orphan-a-marked-file
  (with-redefs [cf/flags (-> cf/flags
                             (conj :preserve-deleted-libraries)
                             (disj :file-purge-jobs))]
    (check-legacy-linked-library-purge)))

(t/deftest file-gc-defers-a-library-before-its-project-cascade-reaches-it
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        library-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                            :project-id project-id
                                            :is-shared true}))]
    (th/db-update! :project {:deleted-at (ct/now)} {:id project-id})
    (with-redefs [cf/flags (conj cf/flags :preserve-deleted-libraries)]
      (t/is (false? (th/run-legacy-file-gc {:file-id library-id})))
      (t/is (false? (:has-media-trimmed (find-file library-id)))))))

(t/deftest deletes-the-pending-file-changes
  ;; The pending file changes are locked per file, with a constant `file_id`,
  ;; so the rows of a file that is pending deletion are gone after the run.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})

        _       (th/insert-history {:file-id (:id file)
                                    :kind fchanges/revision-kind
                                    :deleted-at (ct/in-past "10m")})

        result  (th/run-task! :file-history-gc {})]

    (t/is (pos? (:processed result)))
    (t/is (nil? (th/db-get :file-change {:file-id (:id file)}
                           {::db/remove-deleted false})))))

(t/deftest deletes-the-undated-revision-of-an-expired-file
  ;; A new revision has no deletion date: it follows the file, so the
  ;; collector removes it once the file has been in the trash long enough.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        rev-id  (uuid/next)]
    (th/insert-history {:id rev-id :file-id (:id file) :kind fchanges/revision-kind}
                       {:type "revision"})
    (th/db-update! :file {:deleted-at (ct/in-past "10m")} {:id (:id file)})
    (let [result (run-reason-purge :file (:id file))]
      (t/is (= {:deleted true} result))
      (t/is (nil? (th/db-get :file-change {:id rev-id} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id rev-id}
                             {::db/remove-deleted false}))))))

(t/deftest deletes-the-pending-file-changes-of-several-chunks
  ;; More pending rows than the chunk size: the plan walks the cursor and each
  ;; chunk locks its own rows, one query per file, with a constant `file_id`
  ;; so the planner prunes the partition.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        _       (dotimes [revn 5]
                  (th/insert-history {:file-id (:id file)
                                      :revn revn
                                      :kind fchanges/revision-kind
                                      :deleted-at (ct/in-past "10m")}))
        result  (th/run-task! :file-history-gc {:chunk-size 2})]

    (t/is (pos? (:processed result)))
    (t/is (empty? (th/db-query :file-change {:file-id (:id file)}
                               {::db/remove-deleted false})))))

(t/deftest a-chunk-spanning-several-files-deletes-all-of-them
  ;; The rows of one chunk can belong to different files. Each group is locked
  ;; with its own `file_id`, and every row is still deleted; buffering the
  ;; groups instead of locking them would leave them behind.
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile)
                 :project-id (:default-project-id profile)}
        files   [(th/create-file* 1 opts)
                 (th/create-file* 2 opts)]

        _       (doseq [file files]
                  (dotimes [revn 2]
                    (th/insert-history {:file-id (:id file)
                                        :revn revn
                                        :kind fchanges/revision-kind
                                        :deleted-at (ct/in-past "10m")})))

        ;; one chunk holds the rows of both files
        result  (th/run-task! :file-history-gc {:chunk-size 4})]

    (t/is (pos? (:processed result)))
    (doseq [file files]
      (t/is (empty? (th/db-query :file-change {:file-id (:id file)}
                                 {::db/remove-deleted false}))))))

(t/deftest due-profile-purges-owned-defaults-before-finalization
  (let [profile (th/create-profile* 1)
        _       (th/db-update! :profile {:deleted-at (ct/in-past "30m")} {:id (:id profile)})

        deleted-at (:deleted-at (th/db-get :profile {:id (:id profile)}
                                           {::db/remove-deleted false}))

        result (th/run-legacy-purge :profile (:id profile))]

    (t/is (= {:deleted false} result))
    (t/is (= deleted-at (:deleted-at (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))
    (t/is (= "retry" (:status (start-profile-reason))))
    (t/is (some? (th/db-get :team-profile-rel {:profile-id (:id profile) :team-id (:default-team-id profile)})))
    (purge-owned-default-team false)
    (t/is (some? (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false})))
    (t/is (= {:deleted true} (:result (resume-profile (:id profile)))))
    (t/is (nil? (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false})))))

(t/deftest pending-personal-defaults-do-not-lose-descendants
  (let [profile    (th/create-profile* 1)
        outsider   (th/create-profile* 2)
        project-id (:default-project-id profile)
        team-id    (:default-team-id profile)
        at         (ct/in-past "30m")
        file       (create-deleted-file! profile 1 at)
        unrelated  (create-deleted-file! outsider 2 at)
        media      (block-file! file)
        font-id    (uuid/next)
        revision   (uuid/next)]
    (th/db-update! :file-media-object {:deleted-at at} {:id (:id media)})
    (th/db-insert! :team-font-variant {:id font-id
                                       :team-id team-id
                                       :profile-id (:id profile)
                                       :font-id (uuid/next)
                                       :font-family "Test font"
                                       :font-weight 400
                                       :font-style "normal"
                                       :deleted-at at})
    (th/insert-history {:id revision :file-id (:id file) :kind fchanges/revision-kind :deleted-at at})
    (th/db-update! :project {:deleted-at at} {:id project-id})
    (th/db-update! :team {:deleted-at at} {:id team-id})
    (t/is (nil? (run-reason-purge :file (:id file))))
    (t/is (= {:deleted true} (run-reason-purge :file (:id unrelated))))
    (t/is (nil? (run-reason-purge :project project-id)))
    (t/is (nil? (run-reason-purge :team team-id)))
    (t/is (= {:processed 0} (th/run-task! :file-assets-gc {})))
    (t/is (= {:processed 0} (th/run-task! :file-history-gc {})))
    (t/is (= {:admitted 0} (th/run-task! :purge-team-font-variant-scheduler)))
    (t/is (some? (find-file (:id file))))
    (t/is (nil? (find-file (:id unrelated))))
    (t/is (seq (th/db-query :file-data {:file-id (:id file)} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :file-media-object {:id (:id media)} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :team-font-variant {:id font-id} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :file-change {:id revision :file-id (:id file)} {::db/remove-deleted false})))
    (t/is (= project-id (:default-project-id (th/db-get :profile {:id (:id profile)}))))
    (t/is (= team-id (:default-team-id (th/db-get :profile {:id (:id profile)}))))))

(t/deftest a-terminal-job-survives-profile-and-session-purge
  (let [profile   (th/create-profile* 1)
        file      (create-deleted-file! profile 1 (ct/in-past "30m"))
        id        (:id profile)
        job-id    (th/create-job* :export-binfile {:profile-id id})
        session   (th/command! {::th/type :create-upload-session
                                ::rpc/profile-id id
                                :total-chunks 1})
        session-id (get-in session [:result :session-id])
        at        (ct/in-past "30m")]
    (t/is (nil? (:error session)))
    (th/db-update! :job {:status "completed"} {:id job-id})
    (th/db-update! :team {:deleted-at at} {:id (:default-team-id profile)})
    (th/db-update! :profile {:deleted-at at} {:id id})
    (t/testing "the profile and its job remain while descendant work is pending"
      (t/is (= "retry" (:status (start-profile-reason))))
      (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
      (t/is (some? (find-file (:id file))))
      (t/is (some? (th/db-get :upload-session {:id session-id})))
      (t/is (= id (:profile-id (th/db-get :job {:id job-id}))))
      (purge-owned-default-team true)
      (t/is (nil? (find-file (:id file))))
      (t/is (nil? (th/db-get :project {:id (:default-project-id profile)} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :team {:id (:default-team-id profile)} {::db/remove-deleted false})))
      (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false}))))
    (t/testing "finalization reclaims the session and detaches the retained terminal job"
      (t/is (= {:deleted true} (:result (resume-profile id))))
      (t/is (nil? (th/db-get :profile {:id id} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :upload-session {:id session-id})))
      (let [job (th/db-get :job {:id job-id})]
        (t/is (= "completed" (:status job)))
        (t/is (nil? (:profile-id job)))
        (t/is (true? (:is-user-job job)))))))

(t/deftest a-changed-default-team-owner-blocks-profile-finalization
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id id})
    (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id id})
    (t/is (= {:deleted false :blocked "unverified-defaults"} (:result (start-profile-reason))))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (t/is (nil? (:deleted-at (th/db-get :team {:id team-id}))))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))))

(t/deftest profile-reason-admission-holds-verified-ownership-lock
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)
        schedule purge-queue/schedule-reason-children
        state   (atom nil)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id id})
    (with-redefs [purge-queue/schedule-reason-children
                  (fn [cfg parent child params]
                    (reset! state
                            (try
                              (db/tx-run! th/*system*
                                          #(db/exec-one! % ["SELECT profile_id FROM team_profile_rel
                                                             WHERE team_id = ? AND profile_id = ? FOR UPDATE NOWAIT"
                                                            team-id id]))
                              (catch java.sql.SQLException cause
                                (.getSQLState cause))))
                    (schedule cfg parent child params))]
      (t/is (= "retry" (:status (start-profile-reason)))))
    (t/is (= "55P03" @state))
    (t/is (true? (:is-owner (th/db-get :team-profile-rel {:team-id team-id :profile-id id}))))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (purge-owned-default-team false)
    (t/is (= {:deleted true} (:result (resume-profile id))))
    (t/is (nil? (th/db-get :profile {:id id} {::db/remove-deleted false})))))

(t/deftest a-profile-delete-failure-rolls-back-session-reclamation
  (let [profile    (th/create-profile* 1)
        id         (:id profile)
        team-id    (:default-team-id profile)
        session-id (get-in (th/command! {::th/type :create-upload-session
                                         ::rpc/profile-id id
                                         :total-chunks 1})
                           [:result :session-id])
        delete     db/delete!
        attempted  (atom false)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id id})
    (t/is (= "retry" (:status (start-profile-reason))))
    (purge-owned-default-team false)
    (with-redefs [db/delete! (fn [cfg table where & opts]
                               (if (and (= :profile table) (= {:id id} where))
                                 (do (reset! attempted true)
                                     (throw (java.sql.SQLException. "profile still referenced" "23503")))
                                 (apply delete cfg table where opts)))]
      (t/is (= 1 (:retry-num (resume-profile id)))))
    (t/is (true? @attempted))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :upload-session {:id session-id})))
    (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))
    (t/is (= {:deleted true} (:result (resume-profile id))))
    (t/is (nil? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (t/is (nil? (th/db-get :upload-session {:id session-id})))))

(t/deftest reason-discovery-keeps-owned-teams-earlier-deadline
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:id (th/create-team* 2 {:profile-id id}))]
    (th/db-update! :team {:deleted-at (ct/in-past "48h")} {:id team-id})
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (let [at (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false}))]
      (t/is (= "retry" (:status (start-profile-reason))))
      (t/is (= {:deleted false} (th/run-legacy-purge :profile id)))
      (t/is (= at (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false}))))
      (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE name = 'purge-team'
                                                AND status = 'new' AND params->>'team-id' = ?" (str team-id)]))))))

(t/deftest a-generated-profile-payload-does-not-authorize-purge
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)
        at      (ct/in-past "1h")]
    (th/db-update! :profile {:deleted-at at} {:id id})
    (let [job (jobs/submit th/*system* {::jobs/name :purge-profile ::jobs/queue :purge
                                        ::jobs/params {:profile-id id :generation (uuid/next)}})]
      (t/is (= {:deleted false} (:result (th/execute-job th/*system* (th/db-get :job {:id job}))))))
    (t/is (= "retry" (:status (start-profile-reason))))
    (purge-owned-default-team false)
    (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))
    (t/is (= {:deleted true} (:result (resume-profile id))))
    (t/is (nil? (th/db-get :profile {:id id} {::db/remove-deleted false})))))

(t/deftest missing-profile-does-not-authorize-team-purge
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 2 {:profile-id (:id profile)}))
        reason {:version 1 :root {:type :profile :id (uuid/next)}}]
    (th/db-update! :team {:deleted-at (ct/in-past "30m")} {:id team-id})
    (t/is (= {:deleted false} (:result (submit-profile-reason :purge-team
                                                              {:team-id team-id :reason reason}))))
    (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest an-organization-style-default-without-a-profile-reference-is-not-blocked
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 2 {:profile-id (:id profile)})
        team-id (:id team)
        at      (ct/in-past "30m")]
    (th/db-update! :team {:is-default true} {:id team-id})
    (th/db-update! :team {:deleted-at at} {:id team-id})
    (th/db-update! :project {:deleted-at at} {:id (:default-project-id team)})
    (t/is (= {:deleted true} (run-reason-purge :project (:default-project-id team))))
    (t/is (= {:deleted true} (run-reason-purge :team team-id)))
    (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest an-unmarked-child-does-not-block-file-deletion
  ;; A child left without a deletion mark used to abort the chunk. The file
  ;; row wins now: it and the child are purged in the same run.
  (let [profile (th/create-profile* 1)
        blocked (create-deleted-file! profile 1 (ct/in-past "30m"))
        clean   (create-deleted-file! profile 2 (ct/in-past "20m"))

        _       (block-file! blocked)]
    (t/is (= {:deleted true} (run-reason-purge :file (:id blocked))))
    (t/is (= {:deleted true} (run-reason-purge :file (:id clean))))

    (t/testing "both files are deleted"
      (t/is (nil? (find-file (:id clean))))
      (t/is (nil? (find-file (:id blocked)))))

    (t/testing "the unmarked child is gone"
      (t/is (empty? (th/db-query :file-media-object {:file-id (:id blocked)}
                                 {::db/remove-deleted false}))))))

(t/deftest hard-delete-removes-descendants-with-later-dates
  ;; Every descendant goes with the file even when its own deletion date is
  ;; still in the future or it was never marked at all.
  (let [profile        (th/create-profile* 1)
        file           (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)})
        file-id        (:id file)
        media-row      (block-file! file)
        media-object   (:media-id media-row)
        fmo-thumb      (create-storage-object "fmo-thumb")
        file-thumb     (create-storage-object "file-thumb")
        tagged-object  (create-storage-object "tagged-object")
        fragment       (create-storage-object "fragment")
        shared         (th/create-file* 2 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)})
        future         (ct/in-future {:days 2})
        released       [media-object (:id fmo-thumb) (:id file-thumb)
                        (:id tagged-object) (:id fragment)]]
    (th/db-update! :file {:deleted-at (ct/in-past "10m")} {:id file-id})
    (th/db-update! :file-media-object {:thumbnail-id (:id fmo-thumb)}
                   {:id (:id media-row)})
    (th/create-file-media-object* {:file-id (:id shared)
                                   :media-id media-object})

    (th/insert-history {:file-id file-id :kind fchanges/revision-kind :deleted-at future})
    (th/db-insert! :file-data
                   {:file-id file-id
                    :id (uuid/next)
                    :type "fragment"
                    :storage-object-id (:id fragment)
                    :deleted-at future})
    (th/db-insert! :file-thumbnail
                   {:file-id file-id
                    :revn 1
                    :media-id (:id file-thumb)
                    :deleted-at future})
    (th/db-insert! :file-tagged-object-thumbnail
                   {:file-id file-id
                    :object-id "frame-1"
                    :media-id (:id tagged-object)})

    (t/is (every? #(nil? (:touched-at (th/db-get :storage-object {:id %})))
                  released))

    (let [result (run-reason-purge :file file-id)]
      (t/is (= {:deleted true} result))
      (t/is (nil? (find-file file-id)))
      (doseq [[table params] [[:file-change {:file-id file-id}]
                              [:file-data {:file-id file-id}]
                              [:file-media-object {:file-id file-id}]
                              [:file-thumbnail {:file-id file-id}]
                              [:file-tagged-object-thumbnail {:file-id file-id}]]]
        (t/is (empty? (th/db-query table params {::db/remove-deleted false}))
              (str table " still has rows for the deleted file")))

      (t/testing "every released storage object is touched"
        (doseq [id released]
          (t/is (some? (:touched-at (th/db-get :storage-object {:id id})))
                (str id " was not touched"))))

      (t/testing "a shared storage object keeps its other reference"
        (t/is (some? (th/db-get :file-media-object {:file-id (:id shared)})))
        (t/is (nil? (:deleted-at (th/db-get :storage-object {:id media-object}))))))))

(defn- submitted-events
  [audit-mock]
  (->> (:call-args-list @audit-mock)
       (map second)))

(defn- events-named
  [audit-mock event-name]
  (filter #(= event-name (:name %))
          (submitted-events audit-mock)))

(t/deftest gc-emits-hard-delete-objects-for-teams
  ;; When the GC physically deletes a team, the projection must drop its row,
  ;; so the event carries the purged ids.
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile (th/create-profile* 1 {:is-active true})
            team    (th/create-team* 71 {:profile-id (:id profile)})]
        ;; A legacy mark has no authority over the project's deadline.
        (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id (:id team)})
        (th/db-update! :project {:deleted-at (ct/in-past "1h")}
                       {:id (:default-project-id team)})
        (th/reset-mock! audit-mock)
        (t/is (= {:deleted true} (run-reason-purge :project (:default-project-id team))))
        (t/is (= {:deleted true} (run-reason-purge :team (:id team))))
        (t/is (nil? (th/db-get :team {:id (:id team)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :team-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          ;; Each job reports its own entity key and its reason; no flat
          ;; team-ids are resolved after the delete.
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects :reason} (set (keys (:props event)))))
            (t/is (= {:team-ids [(:id team)]} (get-in event [:props :objects])))
            (t/is (= "purge-team" (get-in event [:context :triggered-by])))))))))

(t/deftest gc-emits-hard-delete-objects-for-projects
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile (th/create-profile* 1 {:is-active true})
            team    (th/create-team* 72 {:profile-id (:id profile)})
            project (th/create-project* 72 {:profile-id (:id profile)
                                            :team-id (:id team)})]
        (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id (:id project)})
        (th/reset-mock! audit-mock)
        (t/is (= {:deleted true} (run-reason-purge :project (:id project))))
        (t/is (nil? (th/db-get :project {:id (:id project)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :project-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects :reason} (set (keys (:props event)))))
            (t/is (= {:project-ids [(:id project)]} (get-in event [:props :objects])))
            (t/is (= "purge-project" (get-in event [:context :triggered-by])))))))))

(t/deftest gc-emits-hard-delete-objects-for-files
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile (th/create-profile* 1 {:is-active true})
            team    (th/create-team* 73 {:profile-id (:id profile)})
            project (th/create-project* 73 {:profile-id (:id profile)
                                            :team-id (:id team)})
            file    (th/create-file* 73 {:profile-id (:id profile)
                                         :project-id (:id project)})]
        (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id file)})
        (th/reset-mock! audit-mock)
        (t/is (= {:deleted true} (run-reason-purge :file (:id file))))
        (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :file-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects :reason} (set (keys (:props event)))))
            (t/is (= {:file-ids [(:id file)]} (get-in event [:props :objects])))
            (t/is (= "purge-file" (get-in event [:context :triggered-by])))))))))

(t/deftest gc-emits-no-event-without-a-consumer
  ;; The GC must stay silent when the audit log is off, even though the row is
  ;; still purged.
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team    (th/create-team* 74 {:profile-id (:id profile)})]
      (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id (:id team)})
      (th/db-update! :project {:deleted-at (ct/in-past "1h")}
                     {:id (:default-project-id team)})
      (th/reset-mock! audit-mock)
      (t/is (= {:deleted true} (run-reason-purge :project (:default-project-id team))))
      (t/is (= {:deleted true} (run-reason-purge :team (:id team))))
      (t/is (nil? (th/db-get :team {:id (:id team)} {::db/remove-deleted false})))
      (t/is (empty? (:call-args-list @audit-mock))))))

(t/deftest marked-main-payload-remains-until-file-purge
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        expiry  (ct/in-past "30m")
        sobject (sto/put-object! (::sto/storage th/*system*)
                                 {::sto/content (sto/content "file-data")
                                  :content-type "application/octet-stream"
                                  :bucket "file-data"
                                  :file-id (:id file)
                                  :id (:id file)})]

    ;; A main row goes to the trash with its file, not by itself.
    (th/db-update! :file {:deleted-at expiry} {:id (:id file)})
    (th/db-update! :file-data
                   {:backend "storage"
                    :data nil
                    :storage-object-id (:id sobject)
                    :deleted-at expiry}
                   {:file-id (:id file) :id (:id file)})

    (t/is (some? (th/db-get :file-data {:file-id (:id file) :id (:id file)}
                            {::db/remove-deleted false})))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:id sobject)}))))
    (t/is (= {:deleted true} (run-reason-purge :file (:id file))))

    (t/testing "the row is purged"
      (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id (:id file)}
                             {::db/remove-deleted false}))))

    (t/testing "the storage object is touched for the storage GC"
      (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id sobject)})))))))

(t/deftest purge-emits-one-event-per-confirmed-file
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile  (th/create-profile* 1)
            first-a  (create-deleted-file! profile 1 (ct/in-past "30m"))
            first-b  (create-deleted-file! profile 2 (ct/in-past "20m"))
            third    (create-deleted-file! profile 3 (ct/in-past "10m"))]
        (block-file! first-b)
        (th/reset-mock! audit-mock)
        (doseq [{:keys [id]} [first-a first-b third]]
          (t/is (= {:deleted true} (run-reason-purge :file id))))
        (let [events (filter #(contains? (get-in % [:props :objects]) :file-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/testing "every file is purged with its children"
            (t/is (nil? (find-file (:id first-a))))
            (t/is (nil? (find-file (:id first-b))))
            (t/is (nil? (find-file (:id third)))))
          (t/testing "each committed job reports its own file id"
            (t/is (= [[(:id first-a)] [(:id first-b)] [(:id third)]]
                     (mapv #(get-in % [:props :objects :file-ids]) events)))))))))

(t/deftest purge-rolls-back-file-and-touch-when-audit-fails
  ;; A failure after the first event is written must roll back both the purge
  ;; and the storage touches, leaving no persisted event for that chunk.
  (let [original-submit real-audit-submit
        fail-once (atom false)]
    (th/with-audit-config
      (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (let [result (original-submit cfg event)]
                        (when @fail-once
                          (reset! fail-once false)
                          (throw (ex-info "audit down" {})))
                        result))]
      (let [profile (th/create-profile* 1)
            first-b (create-deleted-file! profile 2 (ct/in-past "20m"))
            third   (create-deleted-file! profile 3 (ct/in-past "10m"))
            media   (block-file! first-b)]
        (reset! fail-once true)
        (t/is (nil? (run-reason-purge :file (:id first-b))))
        (t/is (= {:deleted true} (run-reason-purge :file (:id third))))
        (let [events (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name = ? AND source = 'backend'"
                                        "hard-delete-objects"])
                          (mapv #(update % :props db/decode-transit-pgobject)))]
          (t/testing "the failed job keeps its file, children and marks"
            (t/is (some? (find-file (:id first-b))))
            (t/is (some? (th/db-get :file-media-object {:file-id (:id first-b)})))
            (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:media-id media)})))))

          (t/testing "only the committed job leaves a persisted event"
            (t/is (nil? (find-file (:id third))))
            (t/is (= 1 (count events)))
            (t/is (= #{(:id third)}
                     (set (get-in (first events) [:props :objects :file-ids]))))))))))

(t/deftest file-reason-job-rechecks-the-deadline
  ;; The ids passed to the chunk come from an earlier scan. A file restored
  ;; between the scan and the lock keeps its row and all its descendants.
  (let [profile  (th/create-profile* 1)
        eligible (create-deleted-file! profile 1 (ct/in-past "10m"))
        restored (create-deleted-file! profile 2 (ct/in-past "20m"))
        media    (block-file! restored)]
    (th/db-update! :file {:deleted-at nil} {:id (:id restored)})
    (th/insert-history {:file-id (:id restored) :kind fchanges/revision-kind
                        :deleted-at (ct/in-future {:days 2})})

    (let [result (run-reason-purge :file (:id eligible))]
      (t/is (= {:deleted true} result))
      (t/is (= {:deleted false} (run-reason-purge :file (:id restored))))
      (t/is (nil? (find-file (:id eligible))))
      (t/is (some? (find-file (:id restored))))
      (t/is (some? (th/db-get :file-media-object {:file-id (:id restored)})))
      (t/is (some? (th/db-get :file-change {:file-id (:id restored)}
                              {::db/remove-deleted false})))
      (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:media-id media)})))))))

(t/deftest poisoned-storage-metadata-does-not-roll-back-the-chunk
  ;; A child pointing at a storage object with corrupt metadata must not
  ;; take the other files of the chunk with it.
  (let [profile  (th/create-profile* 1)
        poisoned (create-deleted-file! profile 1 (ct/in-past "30m"))
        clean    (create-deleted-file! profile 2 (ct/in-past "20m"))
        media    (block-file! poisoned)]
    (th/db-exec-one! ["UPDATE storage_object SET metadata = '[]'::jsonb WHERE id = ?"
                      (:media-id media)])
    (let [result (run-reason-purge :file (:id poisoned))]
      (t/is (= {:deleted true} result))
      (t/is (= {:deleted true} (run-reason-purge :file (:id clean))))
      (t/is (nil? (find-file (:id poisoned))))
      (t/is (nil? (find-file (:id clean))))
      (let [row (th/db-exec-one! ["SELECT metadata::text AS metadata, touched_at
                                     FROM storage_object WHERE id = ?"
                                  (:media-id media)])]
        (t/is (some? (:touched-at row)))
        (t/is (= "[]" (:metadata row)))))))

(t/deftest invalid-transit-metadata-does-not-roll-back-the-chunk
  (let [profile  (th/create-profile* 1)
        poisoned (create-deleted-file! profile 1 (ct/in-past "30m"))
        clean    (create-deleted-file! profile 2 (ct/in-past "20m"))
        media    (block-file! poisoned)
        id       (:media-id media)]
    (th/db-exec-one! ["UPDATE storage_object SET metadata = '{\"~:bucket\":\"~ufoo\"}'::jsonb WHERE id = ?" id])
    (let [result (run-reason-purge :file (:id poisoned))
          row    (th/db-exec-one! ["SELECT touched_at, metadata = '{\"~:bucket\":\"~ufoo\"}'::jsonb AS unchanged FROM storage_object WHERE id = ?" id])]
      (t/is (= {:deleted true} result))
      (t/is (= {:deleted true} (run-reason-purge :file (:id clean))))
      (t/is (nil? (find-file (:id poisoned))))
      (t/is (nil? (find-file (:id clean))))
      (t/is (some? (:touched-at row)))
      (t/is (:unchanged row)))))

(t/deftest purge-and-storage-gc-touched-can-interleave
  ;; Put the larger id first in the touch order, so omitting the ordered
  ;; pre-lock cannot accidentally pass this test.
  (let [profile (th/create-profile* 1)
        file    (create-deleted-file! profile 1 (ct/in-past "30m"))
        media   (block-file! file)
        other   (create-storage-object "second lock order object")
        ids     (mapv :id (th/db-exec! ["SELECT id FROM storage_object
                                        WHERE id IN (?, ?) ORDER BY id"
                                        (:media-id media) (:id other)]))
        [a b]   ids
        purger  (atom nil)]
    (th/db-update! :file-media-object {:media-id b :thumbnail-id a} {:id (:id media)})
    (try
      (with-open [conn (db/open th/*pool*)]
        (db/tx-run! conn
                    (fn [{:keys [::db/conn]}]
                      (db/exec-one! conn ["SELECT id FROM storage_object WHERE id = ? FOR UPDATE" a])
                      (let [holder-pid (:pid (db/exec-one! conn ["SELECT pg_backend_pid() AS pid"]))
                            deadline   (+ (System/nanoTime) 5000000000)]
                        (reset! purger (future (run-reason-purge :file (:id file))))
                        (let [blocked (loop []
                                        (let [row (th/db-exec-one!
                                                   ["SELECT pid FROM pg_stat_activity
                                                     WHERE ? = ANY(pg_blocking_pids(pid))"
                                                    holder-pid])]
                                          (cond
                                            row true
                                            (> (System/nanoTime) deadline) false
                                            :else (do (Thread/yield) (recur)))))]
                          (t/is blocked "purge must wait for the transaction holding A")
                          (when blocked
                            (t/is
                             (= :free
                                (try
                                  (with-open [probe (db/open th/*pool*)]
                                    (db/tx-run! probe
                                                (fn [{:keys [::db/conn]}]
                                                  (db/exec-one! conn ["SELECT id FROM storage_object WHERE id = ? FOR UPDATE NOWAIT" b])
                                                  :free)))
                                  (catch java.sql.SQLException e
                                    (if (= "55P03" (.getSQLState e))
                                      :locked
                                      (throw e)))))
                             "B must remain unlocked while purge waits for A")))))))
      (finally
        (when-let [task @purger]
          (let [result (deref task 10000 ::timeout)]
            (when (= ::timeout result)
              (future-cancel task))
            (t/is (= {:deleted true} result) "purge must complete after A is released")))))
    (t/is (nil? (find-file (:id file))))
    (doseq [id ids]
      (t/is (some? (:touched-at (th/db-get :storage-object {:id id})))))))
