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
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as orders]
   [app.features.file-changes :as fchanges]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [app.tasks.delete-object :as dobj]
   [app.tasks.legacy-purge :as legacy-purge]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]])
  (:import
   (java.util.concurrent CountDownLatch TimeUnit)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(defn- create-deleted-file!
  "Creates a file and applies the deletion cascade on it (the same task the RPC
  uses), so its children are marked as deleted for the given date. Returns the
  file."
  [profile i deleted-at]
  (let [file (th/create-file* i {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)})]
    (th/run-task! :delete-object {:object :file
                                  :deleted-at deleted-at
                                  :id (:id file)})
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
    (:result (#'runner/execute-job th/*system* row))))

(defn- purge-handed-off-team
  [profile has-file]
  (let [team-id (:default-team-id profile)
        project-id (:default-project-id profile)
        generation (:generation (th/db-get :profile-purge-target {:team-id team-id}))]
    (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
    (t/is (:waiting (run-purge-job "purge-team")))
    (if has-file
      (do
        (t/is (:waiting (run-purge-job "purge-project")))
        (t/is (= {:deleted true} (run-purge-job "purge-file")))
        (jobs/submit th/*system* {::jobs/name :purge-project ::jobs/queue :purge
                                  ::jobs/params {:team-id team-id :project-id project-id
                                                 :generation generation}})
        (t/is (= {:deleted true} (run-purge-job "purge-project"))))
      (t/is (= {:deleted true} (run-purge-job "purge-project"))))
    (jobs/submit th/*system* {::jobs/name :purge-team ::jobs/queue :purge
                              ::jobs/params {:team-id team-id :generation generation}})
    (t/is (= {:deleted true} (run-purge-job "purge-team")))))

(t/deftest deletes-the-pending-files
  (let [profile (th/create-profile* 1)
        file    (create-deleted-file! profile 1 (ct/in-past "10m"))
        result  (th/run-legacy-purge :file (:id file))]

    (t/is (= {:deleted true} result))
    (t/is (nil? (find-file (:id file))))))

(t/deftest root-only-file-is-deferred-while-legacy-file-is-purged
  (let [profile (th/create-profile* 1)
        root    (create-deleted-file! profile 1 (ct/in-past "10m"))
        legacy  (create-deleted-file! profile 2 (ct/in-past "10m"))]
    (deletion-model/record th/*system* :file (:id root))
    (with-redefs [cf/flags (disj cf/flags :root-only-deletion)]
      (t/is (= {:deleted false} (th/run-legacy-purge :file (:id root))))
      (t/is (= {:deleted true} (th/run-legacy-purge :file (:id legacy)))))
    (t/is (some? (find-file (:id root))))
    (t/is (nil? (find-file (:id legacy))))
    (t/is (deletion-model/registered? th/*system* :file (:id root)))))

(t/deftest root-only-project-protects-its-marked-file
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        old     (ct/in-past "10m")]
    (th/db-update! :project {:deleted-at old} {:id (:id project)})
    (th/db-update! :file {:deleted-at old} {:id (:id file)})
    (deletion-model/record th/*system* :project (:id project))
    (t/is (= {:deleted false} (th/run-legacy-purge :file (:id file))))
    (t/is (= {:deleted false} (th/run-legacy-purge :project (:id project))))
    (t/is (some? (find-file (:id file))))
    (t/is (some? (th/db-get :project {:id (:id project)} {::db/remove-deleted false})))))

(t/deftest marker-retirement-shares-the-delete-transaction
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        id      (:id file)]
    (deletion-model/record th/*system* :file id)
    (t/is (thrown? Exception
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (orders/forget-orders cfg :file [id])
                                 (throw (ex-info "rollback" {}))))))
    (t/is (deletion-model/registered? th/*system* :file id))
    (db/tx-run! th/*system* #(orders/forget-orders % :file [id]))
    (t/is (not (deletion-model/registered? th/*system* :file id)))))

(t/deftest root-only-profile-is-not-handed-off-by-legacy-gc
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (th/db-update! :profile {:deleted-at (ct/in-past "10m")} {:id id})
    (deletion-model/record th/*system* :profile id)
    (t/is (= {:deleted false :blocked "root-only-profile"} (th/run-legacy-purge :profile id)))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (t/is (nil? (:deleted-at (th/db-get :team {:id (:default-team-id profile)}
                                        {::db/remove-deleted false}))))))

(t/deftest root-only-profile-protects-owned-team-descendants
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        id      (:id profile)]
    (th/db-update! :profile {:deleted-at (ct/in-past "10m")} {:id id})
    (th/db-update! :file {:deleted-at (ct/in-past "10m")} {:id (:id file)})
    (deletion-model/record th/*system* :profile id)
    (t/is (= {:deleted false} (th/run-legacy-purge :file (:id file))))
    (t/is (some? (find-file (:id file))))
    (t/is (deletion-model/registered? th/*system* :profile id))))

(t/deftest independently-expired-file-can-commit-after-profile-marker
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        at       (ct/in-past "1h")
        selected (promise)
        release  (CountDownLatch. 1)
        original legacy-purge/get-unblocked-rows
        task     (atom nil)]
    (th/db-update! :file {:deleted-at at} {:id file-id})
    (let [deadline (:deleted-at (find-file file-id))]
      (try
        (with-redefs-fn
          {#'legacy-purge/get-unblocked-rows
           (fn [cfg object id-fn rows]
             (let [result (original cfg object id-fn rows)]
               (when (and (= :file object) (= :id id-fn))
                 (deliver selected (mapv :id result))
                 (when-not (.await release 10 TimeUnit/SECONDS)
                   (throw (ex-info "collector release timed out" {}))))
               result))}
          (fn []
            (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
              (reset! task (future (th/run-legacy-purge :file file-id)))
              (let [ids (deref selected 10000 ::timeout)]
                (t/is (= [file-id] ids) "collector must select the expired file")
                (when (= [file-id] ids)
                  (let [response (th/command! {::th/type :delete-profile
                                               ::rpc/profile-id (:id profile)})]
                    (t/is (nil? (:error response)))
                    (t/is (deletion-model/registered? th/*system* :profile (:id profile)))
                    (t/is (= deadline (:deleted-at (find-file file-id)))
                          "profile deletion must not clear the file's expired mark")
                    (t/is (some? (find-file file-id)) "collector has not committed")))))))
        (finally
          (.countDown release)
          (when-let [collector @task]
            (let [result (deref collector 10000 ::timeout)]
              (when (= ::timeout result) (future-cancel collector))
              (t/is (= {:deleted true} result) "purge must commit after the marker")))))
      (t/is (nil? (find-file file-id))))))

(t/deftest committed-profile-marker-defers-an-expired-file
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (:id file)]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (let [deadline (:deleted-at (find-file file-id))]
      (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
        (t/is (nil? (:error (th/command! {::th/type :delete-profile
                                          ::rpc/profile-id (:id profile)}))))
        (t/is (deletion-model/registered? th/*system* :profile (:id profile)))
        (t/is (= deadline (:deleted-at (find-file file-id))))
        (t/is (= {:deleted false} (th/run-legacy-purge :file file-id)))
        (t/is (= deadline (:deleted-at (find-file file-id))))))))

(t/deftest root-only-expired-file-protects-undated-retained-revision
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        revision (uuid/next)]
    (th/db-insert! :file-change {:id revision :file-id file-id
                                 :kind fchanges/revision-kind})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (deletion-model/record th/*system* :file file-id)
    (t/is (= {:deleted false} (th/run-legacy-purge :file file-id)))
    (t/is (= {:processed 0} (th/run-task! :file-history-gc {})))
    (t/is (some? (find-file file-id)))
    (t/is (some? (th/db-get :file-change {:id revision :file-id file-id}
                            {::db/remove-deleted false})))))

(t/deftest root-only-expired-file-allows-independent-legacy-revision-expiry
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        revision (uuid/next)]
    (th/db-insert! :file-change {:id revision :file-id file-id
                                 :kind fchanges/revision-kind
                                 :deleted-at (ct/in-past "2h")})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (deletion-model/record th/*system* :file file-id)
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
    (th/db-insert! :file-change {:id revision :file-id file-id
                                 :kind fchanges/revision-kind :deleted-at deadline})
    (th/db-update! :file {:deleted-at deadline} {:id file-id})
    (deletion-model/record th/*system* :file file-id)
    (t/is (= {:deleted false} (th/run-legacy-purge :file file-id)))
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
    (th/db-insert! :file-change {:id revision :file-id file-id
                                 :kind fchanges/revision-kind :deleted-at at})
    (th/db-insert! :file-change {:id snapshot :file-id file-id
                                 :kind fchanges/snapshot-kind :label "snapshot" :deleted-at at})
    (with-redefs [cf/flags (disj cf/flags :preserve-deleted-libraries)]
      (th/run-task! :delete-object {:object :file :id file-id :deleted-at at}))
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
    (t/is (= {:processed 0} (th/run-task! :file-data-gc {})))
    (t/is (some? (th/db-get :file-data {:id fragment :file-id file-id}
                            {::db/remove-deleted false})))
    (t/is (= {:deleted true} (th/run-legacy-purge :file file-id)))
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

        _       (th/db-insert! :file-change
                               {:file-id (:id file)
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
    (th/db-insert! :file-change {:id rev-id
                                 :file-id (:id file)
                                 :kind fchanges/revision-kind})
    (th/db-insert! :file-data {:file-id (:id file)
                               :id rev-id
                               :type "revision"
                               :backend "db"})
    (th/db-update! :file {:deleted-at (ct/in-past "10m")} {:id (:id file)})
    (let [result (th/run-legacy-purge :file (:id file))]
      (t/is (= {:deleted true} result))
      (t/is (nil? (th/db-get :file-change {:id rev-id} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id rev-id}
                             {::db/remove-deleted false}))))))

(t/deftest a-dated-main-of-a-live-file-survives-the-collector
  ;; A date on main data never sets its own schedule, even if an older
  ;; writer left one behind on an active file.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]

    (th/db-update! :file-data {:deleted-at (ct/in-past "10m")}
                   {:file-id (:id file) :id (:id file)})

    (th/run-task! :file-data-gc {})

    (t/testing "the file content is still there"
      (t/is (some? (th/db-get :file-data {:file-id (:id file) :id (:id file)}
                              {::db/remove-deleted false}))))

    (t/testing "and so is the file"
      (t/is (some? (find-file (:id file)))))))

(t/deftest deletes-the-pending-file-changes-of-several-chunks
  ;; More pending rows than the chunk size: the plan walks the cursor and each
  ;; chunk locks its own rows, one query per file, with a constant `file_id`
  ;; so the planner prunes the partition.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        _       (dotimes [revn 5]
                  (th/db-insert! :file-change
                                 {:file-id (:id file)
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
                    (th/db-insert! :file-change
                                   {:file-id (:id file)
                                    :revn revn
                                    :kind fchanges/revision-kind
                                    :deleted-at (ct/in-past "10m")})))

        ;; one chunk holds the rows of both files
        result  (th/run-task! :file-history-gc {:chunk-size 4})]

    (t/is (pos? (:processed result)))
    (doseq [file files]
      (t/is (empty? (th/db-query :file-change {:file-id (:id file)}
                                 {::db/remove-deleted false}))))))

(t/deftest profile-cascade-keeps-profile-deletion-date
  ;; The cascade marks the owned rows with the deletion date of the profile,
  ;; like the RPC delete-profile flow does, not with the timestamp of the run.
  ;; The team survives because only the profile job runs here, so its row
  ;; still shows that date.
  (let [profile (th/create-profile* 1)
        _       (th/db-update! :profile {:deleted-at (ct/in-past "30m")} {:id (:id profile)})

        deleted-at (:deleted-at (th/db-get :profile {:id (:id profile)}
                                           {::db/remove-deleted false}))

        result (th/run-legacy-purge :profile (:id profile))]

    (t/testing "the profile is gone and the job reports it"
      (t/is (= {:deleted true} result))
      (t/is (nil? (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))

    (t/testing "the owned team keeps the deletion date of the profile"
      (t/is (= deleted-at (:deleted-at (th/db-get :team {:id (:default-team-id profile)}
                                                  {::db/remove-deleted false})))))

    (t/testing "its handoff survives loss of the profile and its memberships"
      (let [team-id (:default-team-id profile)
            handoff (th/db-get :profile-purge-target {:profile-id (:id profile) :team-id team-id})
            order   (orders/get-deletion-order th/*system* :team team-id)]
        (t/is (= (:default-project-id profile) (:default-project-id handoff)))
        (t/is (= (:id profile) (:root-id order)))
        (t/is (= (:generation order) (:generation handoff)))
        (t/is (uuid? (:generation handoff)))
        (t/is (empty? (th/db-query :team-profile-rel {:profile-id (:id profile)})))
        (t/is (= {:deleted false} (th/run-legacy-purge :team team-id)))
        (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))
        (purge-handed-off-team profile false)
        (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))
        (t/is (nil? (th/db-get :profile-purge-target {:team-id team-id})))))))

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
    (th/db-insert! :file-change {:id revision :file-id (:id file)
                                 :kind fchanges/revision-kind :deleted-at at})
    (th/db-update! :project {:deleted-at at} {:id project-id})
    (th/db-update! :team {:deleted-at at} {:id team-id})
    (t/is (= {:deleted false} (th/run-legacy-purge :file (:id file))))
    (t/is (= {:deleted true} (th/run-legacy-purge :file (:id unrelated))))
    (t/is (= {:deleted false} (th/run-legacy-purge :project project-id)))
    (t/is (= {:deleted false} (th/run-legacy-purge :team team-id)))
    (t/is (= {:processed 0} (th/run-task! :file-assets-gc {})))
    (t/is (= {:processed 0} (th/run-task! :file-data-gc {})))
    (t/is (= {:processed 0} (th/run-task! :file-history-gc {})))
    (t/is (= {:admitted 0} (th/run-task! :font-variant-purge-scheduler {})))
    (t/is (some? (find-file (:id file))))
    (t/is (nil? (find-file (:id unrelated))))
    (t/is (seq (th/db-query :file-data {:file-id (:id file)} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :file-media-object {:id (:id media)} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :team-font-variant {:id font-id} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :file-change {:id revision :file-id (:id file)} {::db/remove-deleted false})))
    (t/is (= project-id (:default-project-id (th/db-get :profile {:id (:id profile)}))))
    (t/is (= team-id (:default-team-id (th/db-get :profile {:id (:id profile)}))))))

(t/deftest a-terminal-job-survives-the-account-handoff-and-session-purge
  (let [profile   (th/create-profile* 1)
        file      (create-deleted-file! profile 1 (ct/in-past "30m"))
        id        (:id profile)
        job-id    (th/create-job* :export-binfile {:profile-id id})
        session   (th/command! {::th/type :create-upload-session
                                ::rpc/profile-id id
                                :total-chunks 1})
        session-id (get-in session [:result :session-id])
        at        (ct/in-past "30m")
        delete    db/delete!]
    (t/is (nil? (:error session)))
    (th/db-update! :job {:status "completed"} {:id job-id})
    (th/db-update! :team {:deleted-at at} {:id (:default-team-id profile)})
    (th/db-update! :profile {:deleted-at at} {:id id})
    (t/testing "a failed profile deletion rolls back the handoff and session purge"
      (with-redefs [db/delete! (fn [cfg table where & opts]
                                 (if (and (= :profile table) (= {:id id} where))
                                   (throw (java.sql.SQLException. "profile still referenced" "23503"))
                                   (apply delete cfg table where opts)))]
        (t/is (nil? (th/run-legacy-purge :profile id))))
      (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
      (t/is (some? (find-file (:id file))))
      (t/is (some? (th/db-get :upload-session {:id session-id})))
      (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))
      (t/is (= id (:profile-id (th/db-get :job {:id job-id})))))
    (t/testing "the profile is deleted with its session and a verified handoff"
      (t/is (= {:deleted true} (th/run-legacy-purge :profile id)))
      (t/is (nil? (th/db-get :profile {:id id} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :upload-session {:id session-id})))
      (t/is (some? (find-file (:id file))))
      (let [team-id (:default-team-id profile)
            handoff (th/db-get :profile-purge-target {:profile-id id :team-id team-id})
            order   (orders/get-deletion-order th/*system* :team team-id)
            job     (th/db-get :job {:id job-id})]
        (t/is (= (:default-project-id profile) (:default-project-id handoff)))
        (t/is (= id (:root-id order)))
        (t/is (uuid? (:generation handoff)))
        (t/is (= (:generation order) (:generation handoff)))
        (t/is (= "completed" (:status job)))
        (t/is (nil? (:profile-id job)))
        (t/is (true? (:is-user-job job)))))
    (t/testing "the handoff authorizes descendant cleanup"
      (t/is (= {:deleted false} (th/run-legacy-purge :file (:id file))))
      (t/is (some? (find-file (:id file))))
      (purge-handed-off-team profile true)
      (t/is (nil? (find-file (:id file))))
      (t/is (nil? (th/db-get :project {:id (:default-project-id profile)} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :team {:id (:default-team-id profile)} {::db/remove-deleted false})))
      (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))
      (t/is (= "completed" (:status (th/db-get :job {:id job-id})))))))

(t/deftest a-changed-default-team-owner-blocks-the-account-handoff
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id id})
    (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id id})
    (t/is (false? (:deleted (th/run-legacy-purge :profile id))))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (t/is (nil? (:deleted-at (th/db-get :team {:id team-id}))))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))))

(t/deftest a-profile-handoff-holds-the-verified-ownership-until-the-delete
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)
        delete  db/delete!
        state   (atom nil)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id id})
    (with-redefs [db/delete! (fn [cfg table where & opts]
                               (when (and (= :profile table) (= {:id id} where))
                                 (reset! state
                                         (try (db/tx-run! th/*system*
                                                          (fn [other]
                                                            (db/exec-one! other ["SET LOCAL lock_timeout = '100ms'"])
                                                            (db/update! other :team-profile-rel {:is-owner false}
                                                                        {:team-id team-id :profile-id id})))
                                              (catch java.sql.SQLException cause
                                                (.getSQLState cause)))))
                               (apply delete cfg table where opts))]
      (t/is (= {:deleted true} (th/run-legacy-purge :profile id))))
    (t/is (= "55P03" @state))
    (t/is (some? (th/db-get :profile-purge-target {:team-id team-id :profile-id id})))))

(t/deftest a-profile-delete-failure-rolls-back-the-handoff-and-session-reclamation
  (let [profile    (th/create-profile* 1)
        id         (:id profile)
        team-id    (:default-team-id profile)
        session-id (get-in (th/command! {::th/type :create-upload-session
                                         ::rpc/profile-id id
                                         :total-chunks 1})
                           [:result :session-id])
        delete     db/delete!
        existed    (atom false)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id id})
    (with-redefs [db/delete! (fn [cfg table where & opts]
                               (if (and (= :profile table) (= {:id id} where))
                                 (do (reset! existed (some? (db/get* cfg :profile-purge-target {:team-id team-id})))
                                     (throw (java.sql.SQLException. "profile still referenced" "23503")))
                                 (apply delete cfg table where opts)))]
      (t/is (nil? (th/run-legacy-purge :profile id))))
    (t/is (true? @existed))
    (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :upload-session {:id session-id})))
    (t/is (nil? (:deleted-at (th/db-get :team {:id team-id}))))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))))

(t/deftest a-legacy-handoff-keeps-a-verified-owned-teams-earlier-deadline
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:id (th/create-team* 2 {:profile-id id}))]
    (th/db-update! :team {:deleted-at (ct/in-past "48h")} {:id team-id})
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (let [at (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false}))]
      (t/is (= {:deleted true} (th/run-legacy-purge :profile id)))
      (t/is (= at (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false}))))
      (t/is (some? (th/db-get :profile-purge-target {:team-id team-id :profile-id id}))))))

(t/deftest a-generated-handoff-preserves-the-current-generation
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)
        at      (ct/in-past "1h")]
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (let [order (db/tx-run! th/*system*
                              (fn [cfg]
                                (db/update! cfg :profile {:deleted-at at} {:id id})
                                (orders/admit-delete cfg :profile id at)))]
        (t/is (= {:deleted false} (th/run-legacy-purge :profile id)))
        (jobs/submit th/*system* {::jobs/name :purge-profile ::jobs/queue :purge
                                  ::jobs/params {:profile-id id :generation (:generation order)}})
        (t/is (= {:deleted true} (run-purge-job "purge-profile")))
        (t/is (= (:generation order)
                 (:generation (th/db-get :profile-purge-target {:team-id team-id :profile-id id}))))
        (t/is (nil? (orders/get-deletion-order th/*system* :profile id)))
        (t/is (= {:deleted false} (th/run-legacy-purge :team team-id)))
        (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))
        (purge-handed-off-team profile false)
        (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))))

(t/deftest absence-of-a-profile-does-not-prove-a-handoff
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 2 {:profile-id (:id profile)}))
        project (:id (th/create-project* 2 {:profile-id (:id profile) :team-id team-id}))
        file-id (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project}))
        at      (ct/in-past "30m")]
    (th/db-update! :file {:deleted-at at} {:id file-id})
    (th/db-update! :team {:deleted-at at} {:id team-id})
    (orders/record-order th/*system* :team team-id {:root-type :profile
                                                    :root-id (uuid/next)
                                                    :generation (uuid/next)})
    (t/is (= {:deleted false} (th/run-legacy-purge :file file-id)))
    (t/is (= {:deleted false} (th/run-legacy-purge :team team-id)))
    (t/is (some? (find-file file-id)))
    (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest an-organization-style-default-without-a-profile-reference-is-not-blocked
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 2 {:profile-id (:id profile)})
        team-id (:id team)
        at      (ct/in-past "30m")]
    (th/db-update! :team {:is-default true} {:id team-id})
    (th/run-task! :delete-object {:object :team :id team-id :deleted-at at})
    (t/is (= {:deleted true} (th/run-legacy-purge :project (:default-project-id team))))
    (t/is (= {:deleted true} (th/run-legacy-purge :team team-id)))
    (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest an-unmarked-child-does-not-block-file-deletion
  ;; A child left without a deletion mark used to abort the chunk. The file
  ;; row wins now: it and the child are purged in the same run.
  (let [profile (th/create-profile* 1)
        blocked (create-deleted-file! profile 1 (ct/in-past "30m"))
        clean   (create-deleted-file! profile 2 (ct/in-past "20m"))

        _       (block-file! blocked)]
    (t/is (= {:deleted true} (th/run-legacy-purge :file (:id blocked))))
    (t/is (= {:deleted true} (th/run-legacy-purge :file (:id clean))))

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

    (th/db-insert! :file-change
                   {:file-id file-id
                    :kind fchanges/revision-kind
                    :deleted-at future})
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

    (let [result (th/run-legacy-purge :file file-id)]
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
        (t/is (= {:deleted true} (th/run-legacy-purge :project (:default-project-id team))))
        (t/is (= {:deleted true} (th/run-legacy-purge :team (:id team))))
        (t/is (nil? (th/db-get :team {:id (:id team)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :team-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          ;; Every chunk carries exactly its own entity key and nothing
          ;; else: no flat team-ids are resolved after the delete.
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects} (set (keys (:props event)))))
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
        (t/is (= {:deleted true} (th/run-legacy-purge :project (:id project))))
        (t/is (nil? (th/db-get :project {:id (:id project)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :project-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects} (set (keys (:props event)))))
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
        (t/is (= {:deleted true} (th/run-legacy-purge :file (:id file))))
        (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :file-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects} (set (keys (:props event)))))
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
      (t/is (= {:deleted true} (th/run-legacy-purge :project (:default-project-id team))))
      (t/is (= {:deleted true} (th/run-legacy-purge :team (:id team))))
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

    (t/is (= {:processed 0} (th/run-task! :file-data-gc {})))
    (t/is (some? (th/db-get :file-data {:file-id (:id file) :id (:id file)}
                            {::db/remove-deleted false})))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:id sobject)}))))
    (t/is (= {:deleted true} (th/run-legacy-purge :file (:id file))))

    (t/testing "the row is purged"
      (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id (:id file)}
                             {::db/remove-deleted false}))))

    (t/testing "the storage object is touched for the storage GC"
      (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id sobject)})))))))

(t/deftest gc-deletes-expired-orphan-fragment-and-touches-storage
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        id       (uuid/next)
        sobject  (sto/put-object! (::sto/storage th/*system*)
                                  {::sto/content (sto/content "fragment")
                                   :content-type "application/octet-stream"
                                   :bucket "file-data"
                                   :file-id (:id file)
                                   :id id})]
    (th/db-insert! :file-data {:file-id (:id file) :id id :type "fragment"
                               :backend "storage" :storage-object-id (:id sobject)
                               :deleted-at (ct/in-past "30m")})
    (t/is (= {:processed 1} (th/run-task! :file-data-gc {})))
    (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id id}
                           {::db/remove-deleted false})))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id sobject)}))))))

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
          (t/is (= {:deleted true} (th/run-legacy-purge :file id))))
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
        (t/is (nil? (th/run-legacy-purge :file (:id first-b))))
        (t/is (= {:deleted true} (th/run-legacy-purge :file (:id third))))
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

(t/deftest legacy-file-job-rechecks-the-deadline
  ;; The ids passed to the chunk come from an earlier scan. A file restored
  ;; between the scan and the lock keeps its row and all its descendants.
  (let [profile  (th/create-profile* 1)
        eligible (create-deleted-file! profile 1 (ct/in-past "10m"))
        restored (create-deleted-file! profile 2 (ct/in-past "20m"))
        media    (block-file! restored)]
    (th/db-update! :file {:deleted-at nil} {:id (:id restored)})
    (th/db-insert! :file-change
                   {:file-id (:id restored)
                    :kind fchanges/revision-kind
                    :deleted-at (ct/in-future {:days 2})})

    (let [result (th/run-legacy-purge :file (:id eligible))]
      (t/is (= {:deleted true} result))
      (t/is (= {:deleted false} (th/run-legacy-purge :file (:id restored))))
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
    (let [result (th/run-legacy-purge :file (:id poisoned))]
      (t/is (= {:deleted true} result))
      (t/is (= {:deleted true} (th/run-legacy-purge :file (:id clean))))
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
    (let [result (th/run-legacy-purge :file (:id poisoned))
          row    (th/db-exec-one! ["SELECT touched_at, metadata = '{\"~:bucket\":\"~ufoo\"}'::jsonb AS unchanged FROM storage_object WHERE id = ?" id])]
      (t/is (= {:deleted true} result))
      (t/is (= {:deleted true} (th/run-legacy-purge :file (:id clean))))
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
                        (reset! purger (future (th/run-legacy-purge :file (:id file))))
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

(t/deftest snapshot-deletion-and-purge-lock-rows-in-the-same-order
  (let [profile    (th/create-profile* 1)
        file       (create-deleted-file! profile 1 (ct/in-past "30m"))
        file-id    (:id file)
        snapshot   (uuid/next)
        object     (create-storage-object "snapshot")
        locked     (promise)
        release    (CountDownLatch. 1)
        original   db/update!
        job        (atom nil)
        purge      (atom nil)]
    (th/db-insert! :file-change {:id snapshot :file-id file-id :kind fchanges/revision-kind})
    (th/db-insert! :file-data {:id snapshot :file-id file-id :type "snapshot"
                               :storage-object-id (:id object)})
    (try
      (with-redefs [db/update! (fn [conn table & args]
                                 (let [result (apply original conn table args)]
                                   (when (= :file-change table)
                                     (deliver locked (:pid (db/exec-one! conn ["SELECT pg_backend_pid() AS pid"])))
                                     (when-not (.await release 10 TimeUnit/SECONDS)
                                       (throw (ex-info "snapshot lock release timed out" {}))))
                                   result))]
        (reset! job
                (future
                  (with-open [conn (db/open th/*pool*)]
                    (db/tx-run! conn
                                (fn [{:keys [::db/conn] :as tx}]
                                  (db/exec-one! conn ["SET LOCAL lock_timeout = '8s'"])
                                  (dobj/delete-object tx {:object :snapshot :id snapshot
                                                          :file-id file-id :deleted-at (ct/now)})
                                  :completed)))))
        (let [pid (deref locked 10000 ::timeout)]
          (t/is (not= ::timeout pid) "snapshot must lock file_change")
          (when (not= ::timeout pid)
            (reset! purge (future (th/run-legacy-purge :file file-id)))
            (let [deadline (+ (System/nanoTime) 5000000000)
                  waiting  (loop []
                             (let [row (th/db-exec-one! ["SELECT pid FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))" pid])]
                               (cond
                                 row true
                                 (> (System/nanoTime) deadline) false
                                 :else (do (Thread/yield) (recur)))))]
              (t/is waiting "purge must wait for snapshot")
              (when waiting
                (t/is (= :free
                         (try
                           (with-open [conn (db/open th/*pool*)]
                             (db/tx-run! conn
                                         (fn [{:keys [::db/conn]}]
                                           (db/exec-one! conn ["SELECT id FROM file_data WHERE file_id = ? AND id = ? FOR UPDATE NOWAIT"
                                                               file-id snapshot])
                                           :free)))
                           (catch java.sql.SQLException e
                             (if (= "55P03" (.getSQLState e))
                               :locked
                               (throw e)))))
                      "purge must not hold file_data while waiting for file_change"))))))
      (finally
        (.countDown release)
        (when-let [task @job]
          (let [result (deref task 10000 ::timeout)]
            (when (= ::timeout result) (future-cancel task))
            (t/is (= :completed result) "snapshot job must complete")))
        (when-let [task @purge]
          (let [result (deref task 10000 ::timeout)]
            (when (= ::timeout result) (future-cancel task))
            (t/is (= {:deleted true} result) "purge must complete")))))
    (t/is (nil? (find-file file-id)))
    (t/is (empty? (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})))
    (t/is (empty? (th/db-query :file-data {:file-id file-id} {::db/remove-deleted false})))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id object)}))))))
