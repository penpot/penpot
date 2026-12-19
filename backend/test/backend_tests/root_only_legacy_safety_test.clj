;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.root-only-legacy-safety-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.jobs :as jobs]
   [app.rpc.commands.files :as files]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-row [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- mark-team [id]
  (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- submit-restore [profile file-id]
  (#'files/submit-restore-order th/*system* (:id profile) (:default-team-id profile) #{file-id}))

(defn- run-restore [id]
  (th/claim-job th/*system* id)
  (th/run-claimed-handler th/*system* id (:params (get-row :job id))))

(defn- mark-object [object id at]
  (th/db-update! object {:deleted-at at} {:id id}))

(defn- check-stale-restore [object change-deadline]
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        target-id  (if (= object :file) file-id project-id)]
    (mark-object object target-id (ct/in-future "48h"))
    (let [at         (:deleted-at (get-row object target-id))
          new-at     (if change-deadline (ct/plus at "1h") at)
          stale-job  (submit-restore profile file-id)
          fresh-job  (submit-restore profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (run-restore fresh-job))))
      (t/is (nil? (:deleted-at (get-row object target-id))))
      (mark-object object target-id new-at)
      (t/is (= new-at (:deleted-at (get-row object target-id))))
      (t/is (= #{file-id} (with-redefs [cf/flags #{}]
                            (run-restore stale-job))))
      (t/is (nil? (:deleted-at (get-row object target-id)))))))

(defn- check-current-restore [object]
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        target-id  (if (= object :file) file-id project-id)]
    (mark-object object target-id (ct/in-future "48h"))
    (let [job-id (submit-restore profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (run-restore job-id))))
      (t/is (nil? (:deleted-at (get-row object target-id)))))))

(t/deftest queued-file-restore-accepts-redeletion-with-same-deadline
  (check-stale-restore :file false))

(t/deftest queued-file-restore-accepts-redeletion-with-changed-deadline
  (check-stale-restore :file true))

(t/deftest queued-project-restore-accepts-redeletion-with-same-deadline
  (check-stale-restore :project false))

(t/deftest queued-project-restore-accepts-redeletion-with-changed-deadline
  (check-stale-restore :project true))

(t/deftest queued-current-file-restore-succeeds
  (check-current-restore :file))

(t/deftest queued-current-project-restore-succeeds
  (check-current-restore :project))

(t/deftest queued-restore-rechecks-the-file-path
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [job-id (submit-restore profile file-id)]
      (th/db-update! :file {:project-id (:id project)} {:id file-id})
      (let [error (try (run-restore job-id) (catch Throwable cause cause))]
        (t/is (th/ex-of-code? error :restore-scope-changed))
        (t/is (some? (:deleted-at (get-row :file file-id))))))))

(t/deftest queued-restore-rechecks-the-deadline
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [job-id (submit-restore profile file-id)]
      (mark-object :file file-id (ct/in-past "1h"))
      (let [error (try (run-restore job-id) (catch Throwable cause cause))]
        (t/is (th/ex-of-code? error :restore-deadline-expired))
        (t/is (some? (:deleted-at (get-row :file file-id))))))))

(t/deftest queued-restore-rechecks-current-permissions
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [job-id (submit-restore profile file-id)]
      (th/db-update! :team-profile-rel {:is-owner false :is-admin false :can-edit false}
                     {:team-id team-id :profile-id (:id profile)})
      (let [error (try (run-restore job-id) (catch Throwable cause cause))]
        (t/is (instance? Throwable error))
        (t/is (some? (:deleted-at (get-row :file file-id))))))))

(t/deftest queued-current-legacy-file-restore-succeeds
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [job-id (submit-restore profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (run-restore job-id))))
      (t/is (nil? (:deleted-at (get-row :file file-id)))))))

(t/deftest queued-restore-uses-a-dedicated-queue
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [job-id (submit-restore profile file-id)]
      (t/is (= "postgres/restore" (:queue (get-row :job job-id)))))))

(t/deftest restore-payload-accepts-older-marker-identities
  (let [job-def (jobs/get-job-def (jobs/get-defs th/*system*) :restore-deleted-team-files)
        entry   {:id (uuid/next) :project-id (uuid/next)
                 :file-marker-id nil :project-marker-id nil}
        params  {:profile-id (uuid/next) :team-id (uuid/next) :selection [entry]}
        valid?  (::jobs/validator job-def)]
    (t/is (valid? params))
    (t/is (valid? (assoc params :selection [(dissoc entry :file-marker-id :project-marker-id)])))
    (t/is (false? (valid? (assoc params :selection [(assoc entry :project-marker-id "invalid")]))))))

(t/deftest submitted-restore-records-the-path-without-marker-identities
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        job-def    (jobs/get-job-def (jobs/get-defs th/*system*) :restore-deleted-team-files)
        get-entry  (fn [job-id]
                     (->> (:params (get-row :job job-id))
                          (jobs/decode-params job-def)
                          (jobs/validate-params job-def)
                          :selection
                          first))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [entry (get-entry (submit-restore profile file-id))]
      (t/is (= {:id file-id :project-id project-id} entry)))
    (mark-object :file file-id (ct/in-future "72h"))
    (let [entry (get-entry (submit-restore profile file-id))]
      (t/is (= {:id file-id :project-id project-id} entry)))))

(t/deftest legacy-profile-cannot-orphan-a-shared-marked-team
  (let [owner   (th/create-profile* 1)
        member  (th/create-profile* 2)
        team-id (:id (th/create-team* 1 {:profile-id (:id owner)}))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id member) :can-edit true})
    (mark-team team-id)
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
      (let [job (first (th/db-query :job {:name "purge-profile" :status "new"}))]
        (t/is (= "retry" (:status (th/execute-job th/*system* job)))))
      (t/is (= {:deleted false} (th/run-legacy-purge :profile (:id owner)))))
    (t/is (some? (get-row :profile (:id owner))))
    (t/is (true? (:is-owner (th/db-get :team-profile-rel {:team-id team-id :profile-id (:id owner)}))))
    (t/is (some? (th/db-get :team-profile-rel {:team-id team-id :profile-id (:id member)})))
    (t/is (some? (:deleted-at (get-row :team team-id))))
    (t/is (nil? (db/exec-one! th/*system* ["SELECT id FROM job WHERE name = 'purge-team'
                                            AND status = 'new' AND params->>'team-id' = ?"
                                           (str team-id)])))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id (:id owner)})))))

(t/deftest due-profile-schedules-sole-owned-marked-team
  (let [owner   (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id owner)}))
        project (:id (th/create-project* 1 {:profile-id (:id owner) :team-id team-id}))]
    (mark-team team-id)
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
      (let [job (first (th/db-query :job {:name "purge-profile" :status "new"}))]
        (t/is (= "retry" (:status (th/execute-job th/*system* job)))))
      (t/is (= {:deleted false} (th/run-legacy-purge :profile (:id owner)))))
    (t/is (some? (get-row :profile (:id owner))))
    (t/is (some? (get-row :team team-id)))
    (t/is (some? (:deleted-at (get-row :team team-id))))
    (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE name = 'purge-team'
                                             AND status = 'new' AND params->>'team-id' = ?"
                                            (str team-id)])))
    (t/is (nil? (:deleted-at (get-row :project project))))))

(t/deftest queued-restore-executes-with-generations-disabled
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [job-id (submit-restore profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (run-restore job-id))))
      (t/is (nil? (:deleted-at (get-row :file file-id))))
      (t/is (= "completed" (:status (jobs/get-job th/*system* job-id)))))))

(t/deftest queued-restore-accepts-a-changed-deadline-with-generations-disabled
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [job-id (submit-restore profile file-id)]
      (mark-object :file file-id (ct/in-future "72h"))
      (t/is (= #{file-id} (with-redefs [cf/flags #{}] (run-restore job-id))))
      (t/is (nil? (:deleted-at (get-row :file file-id)))))))

(t/deftest queued-propagation-is-a-no-op-and-marked-siblings-are-discovered
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        opts       {:profile-id (:id profile) :project-id project-id}
        pending    (:id (th/create-file* 2 opts))
        sibling    (:id (th/create-file* 4 opts))
        stale      (:id (th/create-file* 3 opts))
        generation (uuid/next)
        revision   (uuid/next)
        deadline   (ct/truncate (ct/in-past "1h") :micros)]
    (th/db-update! :file {:deleted-at deadline} {:id pending})
    (th/db-update! :file {:deleted-at deadline} {:id sibling})
    (th/insert-history {:id revision :file-id pending :revn 1 :kind fchanges/revision-kind}
                       {:type "revision"})
    (let [job-id (jobs/submit th/*system* {::jobs/name :propagate-restore-file-deletions
                                           ::jobs/params {:generation generation}})
          job    (th/db-get :job {:id job-id})]
      (t/is (= "completed" (:status (th/execute-job th/*system* job))))
      (t/is (= deadline (:deleted-at (get-row :file pending))))
      (t/is (= deadline (:deleted-at (get-row :file sibling))))
      (t/is (nil? (:deleted-at (get-row :file stale))))
      (t/is (nil? (:deleted-at (th/db-get :file-change {:file-id pending :id revision}
                                          {::db/remove-deleted false}))))
      (t/is (nil? (:deleted-at (th/db-get :file-data {:file-id pending :id revision}
                                          {::db/remove-deleted false}))))
      (t/is (<= 2 (:admitted (th/run-task! :purge-file-scheduler {}))))
      (let [job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-file)
            jobs    (th/db-query :job {:name "purge-file" :status "new"})
            roots   (into #{} (map #(-> (jobs/decode-params job-def (:params %)) :reason :root :id)) jobs)]
        (t/is (contains? roots pending))
        (t/is (contains? roots sibling))
        (t/is (not (contains? roots stale)))))))
