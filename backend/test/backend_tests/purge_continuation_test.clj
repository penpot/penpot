;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.purge-continuation-test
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
  (jobs/claim-next th/*system* {:tenant (cf/get :tenant) :queue :purge}))

(defn- run-claim
  [{:keys [id] :as attempt}]
  (#'runner/run-job th/*system* attempt)
  (jobs/get-job th/*system* id))

(defn- wake
  [{:keys [id]}]
  (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" id]))

(defn- get-events
  [id]
  (th/db-exec! ["SELECT kind, payload->>'reason' AS reason FROM job_event WHERE job_id = ? ORDER BY id" id]))

(defn- get-history
  [project-id]
  (th/db-get :purge-continuation {:tenant (cf/get :tenant)
                                  :object-type "project"
                                  :object-id project-id}))

(defn- seed-history
  [profile-id team-id project-id]
  (let [input {:team-id team-id :project-id project-id
               :reason {:version 1 :root {:type :profile :id profile-id}}}
        id    (jobs/submit th/*system* {::jobs/name :purge-project ::jobs/queue :purge
                                        ::jobs/params input ::jobs/replay-safe true
                                        ::jobs/label (str "project:" project-id)
                                        ::jobs/skip-if-active true})]
    (th/db-insert! :purge-continuation {:tenant (cf/get :tenant)
                                        :object-type "project" :object-id project-id
                                        :params (db/json input) :next-attempt-at (ct/in-past "1h")})
    (let [attempt (claim)
          cfg     (assoc th/*system* ::jobs/attempt-token (:attempt-token attempt))]
      (t/is (= id (:id attempt)))
      (t/is (= 1 (jobs/complete cfg :job-id id :result {:deleted false :waiting true}))))
    id))

(t/deftest root-cron-rebuilds-a-cascade-with-a-historical-completed-parent
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id id :project-id default-project-id}))
        old-id  (seed-history id default-team-id default-project-id)
        old-row (get-history default-project-id)]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (t/is (nil? (:deleted-at (get-row :team default-team-id))))
    (t/is (nil? (:deleted-at (get-row :project default-project-id))))
    (t/is (nil? (claim)))
    (t/is (= {:deleted false :waiting true} (:result (jobs/get-job th/*system* old-id))))
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler)))
    (let [profile (run-claim (claim))
          team    (run-claim (claim))
          project (run-claim (claim))]
      (t/is (= ["purge-profile" "purge-team" "purge-project"] (mapv :name [profile team project])))
      (t/is (every? #(= "retry" (:status %)) [profile team project]))
      (t/is (not= old-id (:id project)))
      (t/is (= {:team-id default-team-id :project-id default-project-id
                :reason {:version 1 :root {:type :profile :id id}}}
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
    (t/is (some? old-row))
    (t/is (= old-row (get-history default-project-id)))
    (t/is (= {:deleted false :waiting true} (:result (jobs/get-job th/*system* old-id))))))

(t/deftest historical-continuation-does-not-authorize-a-restored-root
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (seed-history id default-team-id default-project-id)
    (let [old-row (get-history default-project-id)]
      (th/db-update! :profile {:deleted-at nil} {:id id})
      (t/is (= {:admitted 0} (th/run-task! :purge-profile-scheduler)))
      (t/is (nil? (claim)))
      (t/is (some? (get-row :project default-project-id)))
      (t/is (= old-row (get-history default-project-id))))))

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
          (try
            (th/run-claimed-handler th/*system* (:id attempt) (db/decode-json-pgobject (:params attempt)))
            (finally
              (jobs/cleanup-throttle (:id attempt) (:attempt-token attempt))))
          (let [project (get-row :job (:id attempt))
                file    (claim)]
            (t/is (= "retry" (:status project)))
            (t/is (nil? (:lease-until project)))
            (t/is (nil? (:result project)))
            (t/is (ct/is-after? (:scheduled-at project) (:modified-at project)))
            (t/is (= "waiting-children" (:reason (last (get-events (:id project))))))
            (t/is (= "purge-file" (:name file)))
            (t/is (nil? (claim)))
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
