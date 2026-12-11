;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.hierarchy-purge-scheduler-reason-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.tasks.purge-continuation :as continuation]
   [app.tasks.purge-queue :as queue]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- flags []
  (conj cf/flags :file-purge-jobs :project-purge-jobs :team-purge-jobs
        :deletion-generations :preserve-deleted-libraries))

(defn- branch []
  (let [profile (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})]
    {:profile-id (:id profile) :team-id (:id team) :project-id (:id project)}))

(defn- mark [object id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg object {:deleted-at (ct/in-past "1h")} {:id id})
                (model/record cfg object id))))

(defn- execute [job]
  (#'runner/execute-job th/*system* job))

(t/deftest project-root-scheduler-executes-handler
  (let [{:keys [project-id]} (branch)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (let [job (first (th/db-query :job {:name "purge-project" :status "new"}))]
        (t/is (= {:project-id (str project-id)
                  :reason {:version 1 :root {:type "project" :id (str project-id)}}}
                 (:params (jobs/get-job th/*system* (:id job)))))
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (nil? (th/db-get :project {:id project-id} {::db/remove-deleted false})))))))

(t/deftest team-root-scheduler-admits-project-branch
  (let [{:keys [team-id project-id]} (branch)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
      (let [job (first (th/db-query :job {:name "purge-team" :status "new"}))]
        (t/is (= {:deleted false :waiting true} (:result (execute job))))
        (t/is (some? (db/exec-one! th/*system*
                                   ["SELECT id FROM job WHERE name = 'purge-project' AND params->>'project-id' = ?"
                                    (str project-id)])))))))

(t/deftest stale-root-does-not-delete
  (let [{:keys [project-id]} (branch)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (th/run-task! :project-purge-scheduler {})
      (let [job (first (th/db-query :job {:name "purge-project" :status "new"}))]
        (model/forget th/*system* :project project-id)
        (t/is (= {:deleted false} (:result (execute job))))
        (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))))))

(t/deftest active-other-scope-defers-root
  (let [{:keys [team-id project-id]} (branch)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (jobs/submit th/*system* {::jobs/name :purge-project ::jobs/queue :purge
                                ::jobs/params {:project-id project-id :team-id team-id
                                               :reason {:version 1 :root {:type :team :id team-id}}}})
      (t/is (= {:admitted 0} (th/run-task! :project-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-project"})))))))

(t/deftest collector-work-does-not-adopt-a-later-root-marker
  (let [{:keys [project-id]} (branch)]
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project-id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (model/record th/*system* :project project-id)
      (let [job (first (th/db-query :job {:name "purge-project" :status "new"}))]
        (t/is (= {:deleted false} (:result (execute job))))
        (th/db-update! :job {:created-at (ct/in-past "2m")} {:id (:id job)})))
    (with-redefs [cf/flags (disj (flags) :project-purge-jobs)]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-project" :status "new"})))))))

(t/deftest failed-admission-rolls-back-cursors
  (let [{:keys [team-id]} (branch)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)
                  queue/submit-hierarchy (fn [& _] (throw (ex-info "rollback" {})))]
      (t/is (thrown? clojure.lang.ExceptionInfo (th/run-task! :team-purge-scheduler {})))
      (t/is (empty? (th/db-exec! ["SELECT object_type FROM purge_discovery_cursor WHERE object_type LIKE 'team%'"])))
      (t/is (empty? (th/db-query :job {:name "purge-team"}))))))

(t/deftest full-queue-leaves-root-for-retry
  (let [{:keys [team-id]} (branch)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (dotimes [_ 32]
        (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                  ::jobs/params {:file-id (uuid/next) :generation (uuid/next)}}))
      (t/is (= {:admitted 0} (th/run-task! :team-purge-scheduler {})))
      (th/db-exec! ["UPDATE job SET status = 'completed' WHERE queue = 'purge'"])
      (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {}))))))

(t/deftest legacy-and-root-projects-both-progress
  (let [{:keys [team-id project-id]} (branch)
        profile (th/create-profile* 2)
        legacy (:id (th/create-project* 2 {:profile-id (:id profile) :team-id team-id}))
        generation (uuid/next)]
    (mark :project project-id)
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :project {:deleted-at (ct/in-past "1h")} {:id legacy})
                  (orders/record-order cfg :project legacy {:generation generation :root-type :project :root-id legacy})
                  (orders/record-propagation cfg :project legacy generation)))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 2} (th/run-task! :project-purge-scheduler {})))
      (t/is (= 2 (count (th/db-query :job {:name "purge-project" :status "new"})))))))

(t/deftest failed-root-waits-for-cooldown
  (let [{:keys [project-id]} (branch)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (th/db-exec! ["UPDATE job SET status = 'failed' WHERE name = 'purge-project'"])
      (t/is (= {:admitted 0} (th/run-task! :project-purge-scheduler {})))
      (th/db-exec! ["UPDATE job SET created_at = ? WHERE name = 'purge-project'" (ct/in-past "2m")])
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {}))))))

(t/deftest project-root-schedules-and-executes-file
  (let [{:keys [project-id]} (branch)
        profile (th/create-profile* 2)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (t/is (= {:deleted false :waiting true}
               (:result (execute (first (th/db-query :job {:name "purge-project" :status "new"}))))))
      (let [job (first (th/db-query :job {:name "purge-file" :status "new"}))]
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false})))))))

(t/deftest fresh-root-and-retry-both-progress
  (let [{:keys [profile-id team-id project-id]} (branch)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (th/db-exec! ["UPDATE job SET status = 'failed', created_at = ? WHERE name = 'purge-project'"
                    (ct/in-past "2m")])
      (let [fresh (:id (th/create-project* 2 {:profile-id profile-id :team-id team-id}))]
        (mark :project fresh)
        (t/is (= {:admitted 2} (th/run-task! :project-purge-scheduler {})))
        (t/is (= 2 (count (th/db-query :job {:name "purge-project" :status "new"}))))))))

(t/deftest locked-root-is-deferred
  (let [{:keys [project-id]} (branch)
        locked (promise)
        release (promise)]
    (mark :project project-id)
    (let [holder (future
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (db/exec-one! cfg ["SELECT id FROM project WHERE id = ? FOR UPDATE" project-id])
                                 (deliver locked true)
                                 @release)))]
      (try
        @locked
        (with-redefs [cf/flags (flags)]
          (t/is (= {:admitted 0} (th/run-task! :project-purge-scheduler {}))))
        (finally
          (deliver release true)
          @holder)))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {}))))))

(t/deftest empty-team-root-is-deleted
  (let [{:keys [team-id]} (branch)]
    (doseq [{:keys [id]} (th/db-exec! ["SELECT id FROM project WHERE team_id = ?" team-id])]
      (th/db-force-delete :project {:id id}))
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
      (t/is (= {:deleted true}
               (:result (execute (first (th/db-query :job {:name "purge-team" :status "new"}))))))
      (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest team-root-with-fonts-waits
  (let [{:keys [team-id]} (branch)
        font-id (uuid/next)]
    (doseq [{:keys [id]} (th/db-exec! ["SELECT id FROM project WHERE team_id = ?" team-id])]
      (th/db-force-delete :project {:id id}))
    (th/db-insert! :team-font-variant {:id font-id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
      (t/is (= {:deleted false :waiting true}
               (:result (execute (first (th/db-query :job {:name "purge-team" :status "new"}))))))
      (t/is (some? (th/db-get :team-font-variant {:id font-id})))
      (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))
      (t/is (= 1 (count (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" team-id]))))
      (let [queued (th/db-query :job {:name "purge-team-font-variant" :status "new"})
            job (first queued)
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font-variant)]
        (t/is (= 1 (count queued)))
        (when job
          (t/is (= {:team-id team-id :font-variant-id font-id
                    :reason {:version 1 :root {:type :team :id team-id}}}
                   (jobs/decode-params job-def (:params job))))
          (t/is (= {:deleted true} (:result (execute job))))))
      (t/is (nil? (th/db-get :team-font-variant {:id font-id} {::db/remove-deleted false})))
      (th/db-exec! ["UPDATE purge_continuation SET next_attempt_at = clock_timestamp() - interval '1 second' WHERE object_id = ?" team-id])
      ;; The scheduler's pending fairness turn runs before the continuation.
      (t/is (= {:admitted 0} (continuation/run-pass th/*system*)))
      (t/is (= {:admitted 0} (th/run-task! :team-purge-scheduler {})))
      (t/is (= {:admitted 1} (continuation/run-pass th/*system*)))
      (let [job (first (th/db-query :job {:name "purge-team" :status "new"}))]
        (t/is (some? job))
        (when job
          (t/is (= {:deleted true} (:result (execute job))))))
      (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))
      (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" team-id]))))))
