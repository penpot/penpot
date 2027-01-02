;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-purge-scheduler-reason-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(defn- create-root [n]
  (let [profile    (th/create-profile* n)
        project-id (:default-project-id profile)
        file-id    (:id (th/create-file* n {:profile-id (:id profile) :project-id project-id}))]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    {:file-id file-id :project-id project-id}))

(defn- get-file-jobs [file-id]
  (th/db-query :job {:name "purge-file" :label (str "file:" file-id)}))

(defn- get-pending-purge [file-id]
  (th/db-get :job {:name "purge-file" :label (str "file:" file-id) :status "new"}))

(defn- get-job-params [job-id]
  (:params (jobs/get-job th/*system* job-id)))

(defn- get-file [file-id]
  (th/db-get :file {:id file-id} {::db/remove-deleted false}))

(defn- execute [job]
  (th/execute-job th/*system* job))

(defn- schedule []
  (th/run-task! :purge-file-scheduler))

(defn- root-params [file-id]
  {:file-id (str file-id) :deletion-source {:type "file" :id (str file-id)}})

(t/deftest scheduler-purges-a-due-file-without-a-deletion-record
  (let [{:keys [file-id]} (create-root 1)]
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-pending-purge file-id)]
      (t/is (= (root-params file-id) (get-job-params (:id job))))
      (t/is (= {:deleted true} (:result (execute job)))))
    (t/is (nil? (get-file file-id)))))

(t/deftest a-due-file-is-purged-while-its-project-remains-restorable
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)}))
        params     {:profile-id (:id profile) :project-id project-id}
        file-id    (:id (th/create-file* 1 params))
        sibling    (th/create-file* 2 params)
        deadline   (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (th/db-update! :project {:deleted-at deadline} {:id project-id})
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-pending-purge file-id)]
      (t/is (= (root-params file-id) (get-job-params (:id job))))
      (t/is (= {:deleted true} (:result (execute job)))))
    (t/is (nil? (get-file file-id)))
    (t/is (= deadline (:deleted-at (th/db-get :project {:id project-id} {::db/remove-deleted false}))))
    (t/is (= #{(:id sibling)} (th/request-restore profile sibling)))
    (t/is (some? (th/db-get :project {:id project-id})))
    (t/is (nil? (get-file file-id)))))

(t/deftest active-project-reason-defers-only-its-own-file
  (let [{:keys [file-id project-id]} (create-root 1)
        second-id                   (:file-id (create-root 2))
        third-id                    (:file-id (create-root 3))
        active                      (purge/submit-job th/*system* :file file-id
                                                      {:file-id file-id :project-id project-id
                                                       :deletion-source {:type :project :id project-id}})]
    (t/is (= {:admitted 2} (schedule)))
    (t/is (= [active] (mapv :id (get-file-jobs file-id))))
    (t/is (= {:file-id (str file-id) :project-id (str project-id)
              :deletion-source {:type "project" :id (str project-id)}}
             (get-job-params active)))
    (t/is (= (root-params second-id) (get-job-params (:id (get-pending-purge second-id)))))
    (t/is (= (root-params third-id) (get-job-params (:id (get-pending-purge third-id)))))
    (t/is (= {:deleted false} (:result (execute {:id active}))))
    (t/is (some? (get-file file-id)))
    (t/is (= {:admitted 1} (schedule)))
    (t/is (= (root-params file-id) (get-job-params (:id (get-pending-purge file-id)))))))

(t/deftest restored-file-is-skipped-until-its-new-deadline-is-due
  (let [{:keys [file-id]} (create-root 1)]
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-pending-purge file-id)]
      (th/db-update! :file {:deleted-at nil} {:id file-id})
      (t/is (= {:deleted false} (:result (execute job))))
      (t/is (some? (get-file file-id)))
      (t/is (= {:admitted 0} (schedule)))
      (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
      (t/is (= {:admitted 0} (schedule)))
      (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
      (t/is (= {:admitted 1} (schedule))))))

(t/deftest scheduler-submits-reason-and-job-deletes-with-audit
  (let [{:keys [file-id]} (create-root 1)
        source            {:type :file :id file-id}]
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit real-audit-submit]
      (t/is (= {:admitted 1} (schedule)))
      (let [job (get-pending-purge file-id)]
        (t/is (= (root-params file-id) (get-job-params (:id job))))
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (nil? (get-file file-id)))
        (let [row (first (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"]))]
          (t/is (= source (:deletion-source (db/decode-transit-pgobject (:props row))))))))))

(t/deftest moved-file-keeps-its-own-current-root-authority
  (let [{:keys [file-id]} (create-root 1)
        other             (th/create-profile* 2)]
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-pending-purge file-id)]
      (th/db-update! :file {:project-id (:default-project-id other)} {:id file-id})
      (t/is (= {:deleted true} (:result (execute job)))))))

(t/deftest scheduler-admits-every-due-file-despite-an-existing-purge-backlog
  (let [profile (th/create-profile* 1)
        due     (ct/in-past "1h")
        ids     (into #{} (map :id)
                      (th/db-exec! ["INSERT INTO file (project_id, name, deleted_at)
                                     SELECT ?, 'Expired file', ? FROM generate_series(1, 40)
                                     RETURNING id" (:default-project-id profile) due]))]
    (dotimes [_ 33]
      (let [id (uuid/next)]
        (purge/submit-job th/*system* :team id
                          {:team-id id :deletion-source {:type :team :id id}})))
    (t/is (= {:admitted 40} (schedule)))
    (t/is (= (into #{} (map #(str "file:" %)) ids)
             (into #{} (map :label) (th/db-query :job {:name "purge-file"}))))
    (t/is (= {:admitted 0} (schedule)))))

(t/deftest submission-failure-rolls-back-the-file-scheduler-pass
  (create-root 1)
  (create-root 2)
  (let [inserted (atom [])
        submit   purge/submit-job]
    (with-redefs [purge/submit-job (fn [cfg object id params]
                                     (let [job-id (submit cfg object id params)]
                                       (when (= 2 (count (swap! inserted conj job-id)))
                                         (throw (ex-info "Rollback after inserting both jobs" {})))
                                       job-id))]
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Rollback after inserting"
                              (schedule))))
    (t/is (= 2 (count @inserted)))
    (t/is (every? uuid? @inserted))
    (t/is (empty? (th/db-query :job {:name "purge-file"})))
    (t/is (= {:admitted 2} (schedule)))))

(t/deftest next-cron-tick-admits-failed-and-fresh-files
  (let [{retry-id :file-id} (create-root 1)]
    (t/is (= {:admitted 1} (schedule)))
    (let [old-id              (:id (get-pending-purge retry-id))
          attempt             (th/claim-job th/*system* old-id)
          {fresh-id :file-id} (create-root 2)]
      (t/is (= 1 (jobs/fail (assoc th/*system* ::jobs/attempt-token (:attempt-token attempt))
                            old-id {:type :internal :code :test-failure :hint "Fixture failure"})))
      (t/is (= {:admitted 2} (schedule)))
      (t/is (not= old-id (:id (get-pending-purge retry-id))))
      (t/is (= (root-params fresh-id) (get-job-params (:id (get-pending-purge fresh-id))))))))

(defn- create-overlapping-roots []
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 2 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        source     {:type :project :id project-id}]
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project-id})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    {:project-id project-id :file-id file-id :deletion-source source}))

(defn- await-result [signal]
  (let [result (deref signal 10000 ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "Timed out waiting for a purge producer" {})))
    result))

(defn- overlap-with-cron [file-id parent-id]
  (let [inserted  (promise)
        contender (promise)
        release   (promise)
        submit    purge/submit-job]
    (with-redefs [purge/submit-job
                  (fn [cfg object id params]
                    (if (= [:file file-id] [object id])
                      (let [{:keys [pid]} (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])]
                        (if (= :file (get-in params [:deletion-source :type]))
                          (let [job-id (submit cfg object id params)]
                            (deliver inserted {:pid pid :id job-id})
                            (await-result release)
                            job-id)
                          (do
                            (deliver contender pid)
                            (submit cfg object id params))))
                      (submit cfg object id params)))]
      (let [cron   (future (schedule))
            second (future (await-result inserted) (execute {:id parent-id}))]
        (try
          (let [{cron-pid :pid job-id :id} (await-result inserted)
                pid                       (await-result contender)]
            (t/is (not= cron-pid pid))
            (t/is (th/wait-for
                   #(:blocked (db/exec-one! th/*system*
                                            ["SELECT ? = ANY(pg_blocking_pids(?)) AS blocked" cron-pid pid]))
                   2000))
            (t/is (empty? (get-file-jobs file-id)))
            (deliver release true)
            (t/is (= {:admitted 1} (await-result cron)))
            (let [outcome (await-result second)]
              (t/is (= [job-id] (mapv :id (get-file-jobs file-id))))
              (t/is (= (root-params file-id) (get-job-params job-id)))
              outcome))
          (finally
            (deliver release true)
            (try
              (await-result cron)
              (finally (await-result second)))))))))

(t/deftest file-cron-and-waiting-project-share-the-exclusive-job
  (let [{:keys [file-id project-id] source :deletion-source} (create-overlapping-roots)
        parent-id (purge/submit-job th/*system* :project project-id {:project-id project-id :deletion-source source})
        row       (overlap-with-cron file-id parent-id)]
    (t/is (= parent-id (:id row)))
    (t/is (= "retry" (:status row)))
    (t/is (nil? (:result row)))))

(t/deftest a-project-purge-does-not-block-discovery-of-other-files
  (let [{:keys [file-id project-id] source :deletion-source} (create-overlapping-roots)
        parent-id (purge/submit-job th/*system* :project project-id {:project-id project-id :deletion-source source})]
    (t/is (= "retry" (:status (execute {:id parent-id}))))
    (let [id                  (:id (get-pending-purge file-id))
          {fresh-id :file-id} (create-root 2)]
      (t/is (= {:admitted 1} (schedule)))
      (t/is (= [id] (mapv :id (get-file-jobs file-id))))
      (t/is (= {:type "project" :id (str project-id)} (:deletion-source (get-job-params id))))
      (t/is (= (root-params fresh-id) (get-job-params (:id (get-pending-purge fresh-id))))))))

(t/deftest active-file-job-keeps-its-original-reason-until-the-stale-attempt-completes
  (let [{:keys [file-id project-id] source :deletion-source} (create-overlapping-roots)
        parent-id (purge/submit-job th/*system* :project project-id {:project-id project-id :deletion-source source})]
    (t/is (= "retry" (:status (execute {:id parent-id}))))
    (let [id           (:id (get-pending-purge file-id))
          original     (get-job-params id)
          check-active (fn [status]
                         (t/is (= {:admitted 0} (schedule)))
                         (t/is (= [{:id id :status status}]
                                  (mapv #(select-keys % [:id :status]) (get-file-jobs file-id))))
                         (t/is (= original (get-job-params id))))]
      (t/is (= {:file-id (str file-id) :project-id (str project-id)
                :deletion-source {:type "project" :id (str project-id)}}
               original))
      (check-active "new")
      (let [attempt (th/claim-job th/*system* id)]
        (t/is (= id (:id attempt)))
        (check-active "running")
        (t/is (= 1 (jobs/retry-job (assoc th/*system* ::jobs/attempt-token (:attempt-token attempt))
                                   id 1 (ct/in-future "1h")
                                   {:type :internal :code :test-failure :hint "Fixture failure"} :backoff))))
      (check-active "retry")
      (th/db-update! :project {:deleted-at nil} {:id project-id})
      (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id id})
      (t/is (= {:deleted false} (:result (execute {:id id}))))
      (t/is (some? (get-file file-id)))
      (t/is (= {:admitted 1} (schedule)))
      (let [job-id (:id (get-pending-purge file-id))]
        (t/is (not= id job-id))
        (t/is (= (root-params file-id) (get-job-params job-id)))
        (t/is (= {:admitted 0} (schedule)))
        (t/is (= {:deleted true} (:result (execute {:id job-id}))))
        (t/is (nil? (get-file file-id)))))))
