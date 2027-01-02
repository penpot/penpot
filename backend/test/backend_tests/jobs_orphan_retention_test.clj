;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.jobs-orphan-retention-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.jobs.gc :as gc]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [next.jdbc :as jdbc]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-profile []
  (:id (th/db-insert! :profile {:id (uuid/next)
                                :email (str (uuid/next) "@example.test")
                                :password "test"})))

(defn- create-job [attrs]
  (:id (th/db-insert! :job (merge {:id (uuid/next)
                                   :name "test-job"
                                   :tenant "test"
                                   :queue "default"
                                   :modified-at (ct/in-past {:days 30})}
                                  attrs))))

(defn- create-resource []
  (:id (th/db-insert! :storage-object {:id (uuid/next) :backend "test"})))

(defn- get-job [id]
  (th/db-get :job {:id id}))

(defn- get-resource [id]
  (th/db-get :storage-object {:id id}))

(defn- delete-profile [id]
  (th/db-force-delete :profile {:id id}))

(defn- get-detached-retention
  "Compare the compatibility retention predicate with expiry two days after settlement."
  [retention ttl]
  (let [profile-id (create-profile)
        settled    (ct/inst "2025-02-01T00:00:00Z")
        job-id     (create-job {:profile-id profile-id
                                :delivery-mode "postgres"
                                :status "completed"
                                :modified-at settled
                                :expires-at (ct/plus settled (ct/duration ttl))})]
    (delete-profile profile-id)
    (db/exec-one! th/*pool*
                  ["SELECT status IN ('completed', 'failed', 'cancelled', 'aborted')
                           AND profile_id IS NULL
                           AND modified_at < observed_at - ?::interval AS eligible_by_age,
                           expires_at < observed_at AS expired, is_user_job
                      FROM job CROSS JOIN (SELECT TIMESTAMPTZ '2025-02-03 00:00:00+00' AS observed_at) AS clock
                     WHERE id = ? AND delivery_mode = 'postgres'"
                   (db/interval (ct/duration retention)) job-id])))

(t/deftest compatibility-retention-matches-default-user-expiry
  (t/is (= {:eligible-by-age false :expired false :is-user-job true}
           (get-detached-retention {:days 7} {:days 7}))))

(t/deftest shorter-compatibility-retention-selects-unexpired-user-job
  (t/is (= {:eligible-by-age true :expired false :is-user-job true}
           (get-detached-retention {:days 1} {:days 30}))))

(t/deftest migration-backfills-existing-rows
  (let [profile-id  (create-profile)
        owned-id    (create-job {:profile-id profile-id})
        internal-id (create-job {})]
    ;; Recreate the previous schema only within this rollback-only transaction.
    (jdbc/with-transaction [conn th/*pool* {:rollback-only true}]
      (db/exec! conn ["DROP TRIGGER job_classify_user_job__tgr ON job"])
      (db/exec! conn ["DROP FUNCTION job_classify_user_job()"])
      (db/exec! conn ["DROP INDEX job__internal_retention__idx"])
      (db/exec! conn ["ALTER TABLE job DROP COLUMN is_user_job"])
      (db/exec! conn ["ALTER TABLE job DROP CONSTRAINT job_profile_id_fkey"])
      (db/exec! conn ["ALTER TABLE job ADD CONSTRAINT job_profile_id_fkey
                       FOREIGN KEY (profile_id) REFERENCES profile(id) ON DELETE NO ACTION DEFERRABLE"])
      ((mg/resource "app/migrations/sql/0163-add-job-ownership.sql") conn)
      (t/is (true? (:is-user-job (db/get* conn :job {:id owned-id}))))
      (t/is (false? (:is-user-job (db/get* conn :job {:id internal-id}))))
      (t/is (= {:condeferrable true :confdeltype "n"}
               (db/exec-one! conn ["SELECT condeferrable, confdeltype FROM pg_constraint
                                    WHERE conrelid = 'job'::regclass
                                      AND conname = 'job_profile_id_fkey'"])))
      (let [indexes (->> (db/exec! conn ["SELECT indexname, indexdef FROM pg_indexes
                                         WHERE schemaname = 'public' AND tablename = 'job'
                                           AND indexname IN ('job__retention__idx', 'job__internal_retention__idx')"])
                         (map (juxt :indexname :indexdef))
                         (into {}))]
        (t/is (re-find #"profile_id IS NULL" (get indexes "job__retention__idx" "")))
        (t/is (re-find #"NOT is_user_job" (get indexes "job__internal_retention__idx" "")))))))

(t/deftest old-writers-classify-owners-and-preserve-classification
  (let [profile-id (create-profile)
        job-id     (create-job {:profile-id profile-id})
        internal   (create-job {})]
    (t/is (true? (:is-user-job (get-job job-id))))
    (t/is (false? (:is-user-job (get-job internal))))
    (th/db-update! :job {:profile-id profile-id} {:id internal})
    (t/is (true? (:is-user-job (get-job internal))))
    (delete-profile profile-id)
    (t/is (nil? (:profile-id (get-job job-id))))
    (t/is (true? (:is-user-job (get-job job-id))))
    (th/db-update! :job {:is-user-job false} {:id job-id})
    (t/is (true? (:is-user-job (get-job job-id))))))

(t/deftest orphan-without-expiry-keeps-ledger-and-resource
  (let [profile-id  (create-profile)
        resource-id (create-resource)
        job-id      (create-job {:profile-id profile-id
                                 :resource-id resource-id
                                 :status "completed"})]
    (delete-profile profile-id)
    (th/run-task! :jobs-gc {:min-age "1h"})
    (t/is (some? (get-job job-id)))
    (t/is (nil? (:touched-at (get-resource resource-id))))))

(t/deftest expired-orphan-is-deleted-and-resource-touched
  (let [profile-id  (create-profile)
        resource-id (create-resource)
        job-id      (create-job {:profile-id profile-id
                                 :resource-id resource-id
                                 :status "failed"
                                 :expires-at (ct/in-past {:hours 1})})]
    (delete-profile profile-id)
    (th/run-task! :jobs-gc {:min-age "1h"})
    (t/is (nil? (get-job job-id)))
    (t/is (some? (:touched-at (get-resource resource-id))))))

(t/deftest running-and-retry-orphans-are-not-expired
  (let [profile-id (create-profile)
        running    (create-job {:profile-id profile-id :status "running"
                                :expires-at (ct/in-past {:hours 1})})
        retry      (create-job {:profile-id profile-id :status "retry"
                                :expires-at (ct/in-past {:hours 1})})]
    (delete-profile profile-id)
    (th/run-task! :jobs-gc {:min-age "1h"})
    (t/is (some? (get-job running)))
    (t/is (some? (get-job retry)))))

(t/deftest internal-terminal-retention-remains-unchanged
  (let [resource-id (create-resource)
        job-id      (create-job {:resource-id resource-id :status "cancelled"})]
    (th/run-task! :jobs-gc {:min-age "1h"})
    (t/is (nil? (get-job job-id)))
    (t/is (some? (:touched-at (get-resource resource-id))))))

(t/deftest resource-touch-failure-rolls-back-orphan-deletion
  (let [profile-id  (create-profile)
        resource-id (create-resource)
        job-id      (create-job {:profile-id profile-id
                                 :resource-id resource-id
                                 :status "aborted"
                                 :expires-at (ct/in-past {:hours 1})})
        touch       @#'gc/touch-resources]
    (delete-profile profile-id)
    (with-redefs-fn {#'gc/touch-resources (fn [conn ids]
                                            (touch conn ids)
                                            (throw (ex-info "failed" {})))}
      #(t/is (thrown? Exception (th/run-task! :jobs-gc {:min-age "1h"}))))
    (t/is (some? (get-job job-id)))
    (t/is (nil? (:touched-at (get-resource resource-id))))))
