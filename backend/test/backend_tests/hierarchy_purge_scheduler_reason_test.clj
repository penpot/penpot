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
   [app.jobs :as jobs]
   [app.tasks.purge-queue :as queue]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- branch []
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})]
    {:profile-id (:id profile) :team-id (:id team) :project-id (:id project)}))

(defn- mark [object id]
  (th/db-update! object {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- get-pending-job [object id]
  (th/db-get :job {:name (str "purge-" (name object)) :label (str (name object) ":" id) :status "new"}))

(defn- get-params [job]
  (:params (jobs/get-job th/*system* (:id job))))

(defn- execute [job]
  (th/execute-job th/*system* job))

(defn- make-ready [job]
  (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id (:id job)}))

(defn- check-waiting [job row]
  (t/is (= (:id job) (:id row)))
  (t/is (= "retry" (:status row)))
  (t/is (nil? (:result row)))
  (t/is (zero? (:retry-num row)))
  (t/is (ct/is-after? (:scheduled-at row) (:modified-at row))))

(t/deftest project-root-scheduler-executes-handler
  (let [{:keys [project-id]} (branch)]
    (mark :project project-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
    (let [job (get-pending-job :project project-id)]
      (t/is (= {:project-id (str project-id)
                :reason {:version 1 :root {:type "project" :id (str project-id)}}}
               (get-params job)))
      (t/is (= {:deleted true} (:result (execute job))))
      (t/is (nil? (th/db-get :project {:id project-id} {::db/remove-deleted false}))))))

(t/deftest team-root-scheduler-admits-project-branch
  (let [{:keys [team-id project-id]} (branch)]
    (mark :team team-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-team-scheduler)))
    (let [job (get-pending-job :team team-id)]
      (check-waiting job (execute job))
      (t/is (= {:project-id (str project-id) :team-id (str team-id)
                :reason {:version 1 :root {:type "team" :id (str team-id)}}}
               (get-params (get-pending-job :project project-id)))))))

(t/deftest stale-root-does-not-delete
  (let [{:keys [project-id]} (branch)]
    (mark :project project-id)
    (th/run-task! :purge-project-scheduler)
    (let [job (get-pending-job :project project-id)]
      (th/db-update! :project {:deleted-at nil} {:id project-id})
      (t/is (= {:deleted false} (:result (execute job))))
      (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false}))))))

(t/deftest marked-project-scheduler-admits-a-reason-with-flag-off
  (let [{:keys [project-id]} (branch)]
    (mark :project project-id)
    (with-redefs [cf/flags (disj cf/flags :project-purge-jobs)]
      (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
      (let [job (get-pending-job :project project-id)]
        (t/is (= {:project-id (str project-id)
                  :reason {:version 1 :root {:type "project" :id (str project-id)}}}
                 (get-params job)))
        (t/is (= {:deleted true} (:result (execute job))))))))

(t/deftest marked-team-scheduler-discovers-its-projects-with-flag-off
  (let [{:keys [team-id project-id]} (branch)]
    (mark :team team-id)
    (with-redefs [cf/flags (disj cf/flags :team-purge-jobs)]
      (t/is (= {:admitted 1} (th/run-task! :purge-team-scheduler)))
      (let [job (get-pending-job :team team-id)]
        (check-waiting job (execute job))
        (t/is (some? (get-pending-job :project project-id)))))))

(t/deftest active-other-scope-defers-root-without-changing-the-job
  (let [{:keys [team-id project-id]} (branch)
        old-id (queue/submit-hierarchy th/*system* :project project-id
                                       {:project-id project-id :team-id team-id
                                        :reason {:version 1 :root {:type :team :id team-id}}})]
    (mark :project project-id)
    (t/is (= {:admitted 0} (th/run-task! :purge-project-scheduler)))
    (t/is (= [old-id] (mapv :id (th/db-query :job {:name "purge-project"}))))
    (t/is (= {:project-id (str project-id) :team-id (str team-id)
              :reason {:version 1 :root {:type "team" :id (str team-id)}}}
             (get-params {:id old-id})))
    (t/is (= {:deleted false} (:result (execute {:id old-id}))))
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
    (t/is (= {:deleted true} (:result (execute (get-pending-job :project project-id)))))))

(t/deftest collector-work-is-a-no-op-and-root-is-rediscovered
  (let [{:keys [project-id]} (branch)
        old-id (queue/submit-hierarchy th/*system* :project project-id
                                       {:project-id project-id :legacy true})]
    (mark :project project-id)
    (t/is (= {:admitted 0} (th/run-task! :purge-project-scheduler)))
    (t/is (= {:deleted false} (:result (execute {:id old-id}))))
    (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
    (t/is (= {:deleted true} (:result (execute (get-pending-job :project project-id)))))))

(t/deftest submission-failure-rolls-back-the-team-scheduler-pass
  (let [{:keys [team-id profile-id]} (branch)
        other-id (:id (th/create-team* 2 {:profile-id profile-id}))
        inserted (atom [])
        submit   queue/submit-hierarchy]
    (mark :team team-id)
    (mark :team other-id)
    (with-redefs [queue/submit-hierarchy (fn [cfg object id params]
                                           (let [job-id (submit cfg object id params)]
                                             (when (= 2 (count (swap! inserted conj job-id)))
                                               (throw (ex-info "Rollback after inserting both jobs" {})))
                                             job-id))]
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Rollback after inserting"
                              (th/run-task! :purge-team-scheduler))))
    (t/is (= 2 (count @inserted)))
    (t/is (every? uuid? @inserted))
    (t/is (empty? (th/db-query :job {:name "purge-team"})))
    (t/is (= {:admitted 2} (th/run-task! :purge-team-scheduler)))))

(t/deftest active-generation-job-defers-only-its-target
  (let [{:keys [profile-id team-id project-id]} (branch)
        other-id (:id (th/create-project* 2 {:profile-id profile-id :team-id team-id}))
        old-id   (queue/submit-hierarchy th/*system* :project project-id
                                         {:project-id project-id :generation (uuid/next)})]
    (mark :project project-id)
    (mark :project other-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
    (t/is (some? (get-pending-job :project other-id)))
    (t/is (= {:deleted false} (:result (execute {:id old-id}))))
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
    (t/is (some? (get-pending-job :project project-id)))))

(t/deftest project-root-schedules-file-and-resumes-the-same-row
  (let [{:keys [project-id profile-id]} (branch)
        file-id (:id (th/create-file* 1 {:profile-id profile-id :project-id project-id}))]
    (mark :project project-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
    (let [parent (get-pending-job :project project-id)]
      (check-waiting parent (execute parent))
      (t/is (= {:admitted 0} (th/run-task! :purge-project-scheduler)))
      (t/is (= {:deleted true} (:result (execute (get-pending-job :file file-id)))))
      (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false})))
      (make-ready parent)
      (t/is (= {:deleted true} (:result (execute parent))))
      (t/is (= 1 (count (th/db-query :job {:name "purge-project"})))))))

(t/deftest fresh-root-and-failed-root-both-progress-on-the-next-tick
  (let [{:keys [profile-id team-id project-id]} (branch)]
    (mark :project project-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
    (let [id      (:id (get-pending-job :project project-id))
          attempt (th/claim-job th/*system* id)
          fresh   (:id (th/create-project* 2 {:profile-id profile-id :team-id team-id}))]
      (t/is (= 1 (jobs/fail (assoc th/*system* ::jobs/attempt-token (:attempt-token attempt))
                            id {:type :internal :code :test-failure :hint "Fixture failure"})))
      (mark :project fresh)
      (t/is (= {:admitted 2} (th/run-task! :purge-project-scheduler)))
      (t/is (not= id (:id (get-pending-job :project project-id))))
      (t/is (some? (get-pending-job :project fresh))))))

(t/deftest locked-root-is-discovered-but-cannot-be-deleted-under-the-lock
  (let [{:keys [project-id]} (branch)
        locked  (promise)
        release (promise)]
    (mark :project project-id)
    (let [holder (future
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (db/exec-one! cfg ["SELECT id FROM project WHERE id = ? FOR UPDATE" project-id])
                                 (deliver locked true)
                                 (deref release 10000 false))))]
      (try
        (t/is (true? (deref locked 10000 false)))
        (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
        (let [job    (get-pending-job :project project-id)
              failed (execute job)]
          (t/is (= "retry" (:status failed)))
          (t/is (= 1 (:retry-num failed)))
          (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false}))))
        (finally
          (deliver release true)
          (deref holder 10000 ::timeout))))
    (let [job (th/db-get :job {:name "purge-project" :status "retry"})]
      (make-ready job)
      (t/is (= {:deleted true} (:result (execute job)))))))

(t/deftest empty-team-root-is-deleted
  (let [{:keys [team-id]} (branch)]
    (doseq [{:keys [id]} (th/db-exec! ["SELECT id FROM project WHERE team_id = ?" team-id])]
      (th/db-force-delete :project {:id id}))
    (mark :team team-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-team-scheduler)))
    (t/is (= {:deleted true} (:result (execute (get-pending-job :team team-id)))))
    (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest team-root-waits-on-the-same-row-for-projects-and-fonts
  (let [{:keys [team-id]} (branch)
        font-id     (uuid/next)
        project-ids (mapv :id (th/db-query :project {:team-id team-id}))]
    (th/db-insert! :team-font-variant {:id font-id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (mark :team team-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-team-scheduler)))
    (let [parent (get-pending-job :team team-id)]
      (check-waiting parent (execute parent))
      (t/is (some? (th/db-get :team-font-variant {:id font-id})))
      (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))
      (t/is (seq project-ids))
      (doseq [project-id project-ids]
        (t/is (= {:deleted true} (:result (execute (get-pending-job :project project-id))))))
      (let [font-job (get-pending-job :team-font-variant font-id)]
        (t/is (= {:team-id (str team-id) :font-variant-id (str font-id)
                  :reason {:version 1 :root {:type "team" :id (str team-id)}}}
                 (get-params font-job)))
        (t/is (= {:deleted true} (:result (execute font-job)))))
      (t/is (nil? (th/db-get :team-font-variant {:id font-id} {::db/remove-deleted false})))
      (make-ready parent)
      (t/is (= {:deleted true} (:result (execute parent))))
      (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-team"})))))))
