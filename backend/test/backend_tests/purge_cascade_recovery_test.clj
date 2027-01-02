;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-cascade-recovery-test
  (:require
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-row
  [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- get-job
  [name label]
  (th/db-get :job {:name name :label label}))

(defn- claim
  []
  (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :maintenance}))

(defn- run-claim
  [{:keys [id] :as attempt}]
  (#'runner/run-job th/*system* attempt {:heartbeat-sink (constantly true)})
  (jobs/get-job th/*system* id))

(defn- wake
  [{:keys [id]}]
  (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" id]))

(defn- get-events
  [id]
  (th/db-exec! ["SELECT kind, payload->>'reason' AS reason FROM job_event WHERE job_id = ? ORDER BY id" id]))

(defn- fail-project-attempt
  [profile-id team-id project-id]
  (let [input {:team-id team-id :project-id project-id
               :deletion-source {:type :profile :id profile-id}}
        id    (jobs/submit th/*system* {::jobs/name :purge-project ::jobs/queue :maintenance
                                        ::jobs/params input
                                        ::jobs/label (str "project:" project-id)
                                        ::jobs/skip-if-active true})]
    (let [attempt (claim)
          cfg     (assoc th/*system* ::jobs/attempt-token (:attempt-token attempt))]
      (t/is (= id (:id attempt)))
      (t/is (= 1 (jobs/fail cfg id {:type :internal :code :fixture-failure :hint "fixture failure"}))))
    id))

(t/deftest root-cron-rebuilds-a-cascade-after-a-project-purge-fails
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id id :project-id default-project-id}))
        old-id  (fail-project-attempt id default-team-id default-project-id)
        old-row (get-row :job old-id)]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (t/is (nil? (:deleted-at (get-row :team default-team-id))))
    (t/is (nil? (:deleted-at (get-row :project default-project-id))))
    (t/is (nil? (claim)))
    (t/is (= "failed" (:status old-row)))
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler)))
    (let [profile (run-claim (claim))
          team    (run-claim (claim))
          project (run-claim (claim))]
      (t/is (= ["purge-profile" "purge-team" "purge-project"] (mapv :name [profile team project])))
      (t/is (every? #(= "retry" (:status %)) [profile team project]))
      (t/is (not= old-id (:id project)))
      (t/is (= {:team-id default-team-id :project-id default-project-id
                :deletion-source {:type :profile :id id}}
               (jobs/decode-params (jobs/get-job-def (jobs/get-defs th/*system*) :purge-project)
                                   (:params project))))
      (t/is (= {:deleted true} (:result (run-claim (claim)))))
      (t/is (nil? (get-row :file file-id)))
      (wake project)
      (t/is (= {:deleted true} (:result (run-claim (claim)))))
      (wake team)
      (t/is (= {:deleted true} (:result (run-claim (claim)))))
      (wake profile)
      (t/is (= {:deleted true} (:result (run-claim (claim)))))
      (t/is (nil? (claim))))
    (t/is (nil? (get-row :profile id)))
    (t/is (nil? (get-row :team default-team-id)))
    (t/is (nil? (get-row :project default-project-id)))
    (t/is (= old-row (get-row :job old-id)))))

(t/deftest a-failed-project-purge-does-not-authorize-a-restored-root
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (let [old-id  (fail-project-attempt id default-team-id default-project-id)
          old-row (get-row :job old-id)]
      (th/db-update! :profile {:deleted-at nil} {:id id})
      (t/is (= {:admitted 0} (th/run-task! :purge-profile-scheduler)))
      (t/is (nil? (claim)))
      (t/is (some? (get-row :project default-project-id)))
      (t/is (= old-row (get-row :job old-id))))))

(t/deftest profile-cascade-survives-lost-attempts-without-another-parent-job
  (let [{:keys [id default-project-id]} (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id id :project-id default-project-id}))]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler)))
    (let [lost (claim)]
      (t/is (= "purge-profile" (:name lost)))
      (th/db-exec! ["UPDATE job SET lease_until = clock_timestamp() - interval '1 second' WHERE id = ?" (:id lost)])
      (jobs/reconcile-expired th/*system* (cf/get :tenant))
      (let [parent (jobs/get-job th/*system* (:id lost))]
        (t/is (= "retry" (:status parent)))
        (t/is (= "lease-recovery" (:reason (last (get-events (:id parent))))))
        (wake parent)
        (let [profile (run-claim (claim))
              team    (run-claim (claim))
              attempt (claim)]
          (t/is (= (:id lost) (:id profile)))
          (t/is (= 2 (:attempt-no profile)))
          (t/is (= "retry" (:status team)))
          (t/is (= "purge-project" (:name attempt)))
          ;; Kill the worker after the handler commits but before it settles its outcome.
          (t/is (= (jobs/reschedule (ct/duration "30s") :waiting-children)
                   (th/run-claimed-handler th/*system* (:id attempt) (db/decode-json-pgobject (:params attempt)))))
          (t/is (= "running" (:status (get-row :job (:id attempt)))))
          (t/is (= ["start"] (mapv :kind (get-events (:id attempt)))))
          (t/is (= "waiting-children" (:reason (last (get-events (:id team))))))
          (th/db-exec! ["UPDATE job SET lease_until = clock_timestamp() WHERE id = ?" (:id attempt)])
          (jobs/reconcile-expired th/*system* (cf/get :tenant))
          (let [project (get-row :job (:id attempt))
                file    (claim)]
            (t/is (= "retry" (:status project)))
            (t/is (nil? (:lease-until project)))
            (t/is (nil? (:result project)))
            (t/is (= "lease-recovery" (:reason (last (get-events (:id project))))))
            (t/is (= "purge-file" (:name file)))
            (t/is (= 1 (count (th/db-query :job {:name "purge-file"}))))
            (t/is (= {:deleted true} (:result (run-claim file))))
            (t/is (nil? (get-row :file file-id)))
            (wake project)
            (let [next-attempt (claim)]
              (t/is (= (:id project) (:id next-attempt)))
              (t/is (not= (:attempt-token attempt) (:attempt-token next-attempt)))
              (t/is (= {:deleted true} (:result (run-claim next-attempt))))
              (wake team)
              (t/is (= {:deleted true} (:result (run-claim (claim)))))
              (wake profile)
              (t/is (= {:deleted true} (:result (run-claim (claim)))))
              (t/is (nil? (claim)))
              (t/is (= "completed" (:status (get-job "purge-profile" (str "profile:" id)))))
              (t/is (= ["start" "retry" "start" "end"] (mapv :kind (get-events (:id project))))))))))))
