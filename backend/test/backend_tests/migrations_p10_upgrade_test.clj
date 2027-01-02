;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-p10-upgrade-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.migrations :as migrations]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [backend-tests.runbook :as runbook]
   [clojure.test :as t]
   [next.jdbc :as jdbc]))

(t/use-fixtures :once th/state-init)

(def ^:private upgrade-steps
  ["0163-add-job-ownership"
   "0164-add-postgres-job-attempts"
   "0165-add-storage-object-deleting-status"
   "0166-cleanup-private-library-links"
   "0167-delete-legacy-jobs"])

(defn- get-applied-steps
  [conn]
  (into #{} (map :step)
        (db/exec! conn ["SELECT step FROM migrations WHERE module = 'main'"])))

(t/deftest clean-install-registers-upgrade-steps
  (let [applied (get-applied-steps th/*pool*)]
    (t/is (every? applied upgrade-steps))))

(defn- get-steps
  [names]
  (filterv (comp names :name) migrations/migrations))

(defn- get-upgrade-steps
  []
  (let [names (mapv :name migrations/migrations)
        lower (.indexOf names "0160-ensure-file-change-kind-and-revision-uniqueness")
        upper (.indexOf names "0167-delete-legacy-jobs")]
    (when-not (< -1 lower upper)
      (throw (ex-info "Missing or unordered upgrade boundaries" {:lower lower :upper upper})))
    (let [steps  (subvec migrations/migrations (inc lower) (inc upper))
          actual (mapv :name steps)]
      (when-not (= upgrade-steps actual)
        (throw (ex-info "Unexpected upgrade steps" {:expected upgrade-steps :actual actual})))
      steps)))

(defn- with-pre-p10-schema
  [f]
  (let [schema (str "test_p10_" (subs (str (uuid/next)) 24))]
    (with-open [conn (db/open th/*pool*)]
      (db/exec! conn [(str "CREATE SCHEMA " schema)])
      (try
        ;; No public fallback: all application objects must resolve here.
        (db/exec! conn [(str "SET search_path TO " schema)])
        (db/exec! conn ["CREATE TABLE profile (
                           id uuid PRIMARY KEY,
                           deleted_at timestamptz);
                         CREATE TABLE file (id uuid PRIMARY KEY, is_shared boolean);
                         CREATE TABLE file_library_rel (file_id uuid, library_file_id uuid);
                         CREATE TABLE file_library_sync (file_id uuid, library_file_id uuid);
                         CREATE TABLE storage_object (
                           id uuid PRIMARY KEY,
                           backend text NOT NULL,
                           size bigint NOT NULL DEFAULT 0,
                           metadata jsonb,
                           touched_at timestamptz,
                           deleted_at timestamptz,
                           status text NOT NULL DEFAULT 'valid',
                           CONSTRAINT storage_object_status_check CHECK (status IN ('valid', 'pending')));"])
        (mg/setup! conn)
        (mg/migrate! conn {:name "main"
                           :steps (get-steps #{"0019-add-improved-scheduled-tasks"
                                               "0107-add-deletion-protection-trigger-function"
                                               "0154-add-job-table"})})
        ;; The job portion of 0159-consumer-generalization; the audit
        ;; consumer schema is not part of this fixture.
        (db/exec! conn ["ALTER TABLE job ADD COLUMN exclusive boolean NOT NULL DEFAULT false;
                         ALTER TABLE job ADD COLUMN dedupe boolean NOT NULL DEFAULT false;
                         CREATE UNIQUE INDEX job__live_exclusive__uniq ON job (tenant, name, queue, label)
                           WHERE exclusive AND status IN ('new', 'scheduled', 'running', 'retry');
                         CREATE UNIQUE INDEX job__new_dedupe__uniq ON job (tenant, name, queue, label)
                           WHERE dedupe AND status = 'new';
                         CREATE INDEX job__scheduled__idx ON job (tenant, modified_at)
                           WHERE status = 'scheduled';"])
        (f conn schema)
        (finally
          (db/exec! conn ["RESET search_path"])
          (db/exec! conn [(str "DROP SCHEMA " schema " CASCADE")]))))))

(defn- get-upgrade-snapshot
  [conn]
  {:jobs (db/exec! conn ["SELECT id, name, tenant, queue, label, status, profile_id, resource_id,
                                params::text AS params, result::text AS result, exclusive, dedupe,
                                scheduled_at, created_at, modified_at, started_at, completed_at, expires_at
                           FROM job ORDER BY id"])
   :events (db/exec! conn ["SELECT id, job_id, kind, payload::text AS payload, created_at
                             FROM job_event ORDER BY id"])
   :storage (db/exec! conn ["SELECT id, status, deleted_at, backend, size, metadata::text AS metadata
                              FROM storage_object ORDER BY id"])})

(defn- execute-runbook-block
  "Keep function bodies intact and run each concurrent build alone in autocommit."
  [^java.sql.Connection conn schema heading]
  (let [sql (runbook/get-sql heading {"public." (str schema ".")})]
    (with-open [stmt (.createStatement conn)]
      (try
        (.execute stmt sql)
        (catch java.sql.SQLException cause
          (.execute stmt "ROLLBACK")
          (throw cause))))))

(defn- build-index
  [schema heading]
  (with-open [conn (db/open th/*pool*)]
    (t/is (.getAutoCommit ^java.sql.Connection conn))
    (try
      (db/exec! conn ["SET lock_timeout = '250ms'"])
      (execute-runbook-block conn schema heading)
      (finally
        (db/exec! conn ["RESET lock_timeout"])))))

(defn- get-upgrade-schema
  [conn]
  {:columns (db/exec! conn ["SELECT column_name, data_type, is_nullable, column_default
                               FROM information_schema.columns
                              WHERE table_schema = current_schema() AND table_name = 'job'
                              ORDER BY ordinal_position"])
   :indexes (db/exec! conn ["SELECT replace(pg_get_indexdef(indexrelid), current_schema() || '.', '') AS definition,
                                    indisready, indisvalid, indislive
                               FROM pg_index WHERE indrelid = 'job'::regclass ORDER BY definition"])
   :owner   (db/exec-one! conn ["SELECT pg_get_constraintdef(oid) AS definition, convalidated
                                   FROM pg_constraint WHERE conrelid = 'job'::regclass
                                    AND conname = 'job_profile_id_fkey'"])
   :triggers (db/exec! conn ["SELECT replace(pg_get_triggerdef(oid), current_schema() || '.', '') AS definition,
                                     replace(pg_get_functiondef(tgfoid), current_schema() || '.', '') AS function,
                                     tgenabled
                                FROM pg_trigger
                               WHERE (tgrelid = 'job'::regclass AND tgname = 'job_classify_user_job__tgr')
                                  OR (tgrelid = 'storage_object'::regclass
                                      AND tgname = 'storage_object__prevent_deleting_status_change__tgr')
                               ORDER BY tgname"])
   :storage (db/exec-one! conn ["SELECT pg_get_constraintdef(oid) AS definition, convalidated
                                   FROM pg_constraint WHERE conrelid = 'storage_object'::regclass
                                    AND conname = 'storage_object_status_check'"])
   :steps   (get-applied-steps conn)})

(defn- check-storage-protection
  [conn upload-id deleted-at]
  (t/is (thrown-with-msg? java.sql.SQLException #"storage_object_status_check"
                          (db/update! conn :storage-object {:status "deleting"} {:id upload-id})))
  (db/update! conn :storage-object {:status "deleting" :deleted-at deleted-at} {:id upload-id})
  (t/is (thrown-with-msg? java.sql.SQLException #"cannot change the status of a deleting storage object"
                          (db/update! conn :storage-object {:status "valid"} {:id upload-id})))
  (t/is (= {:status "deleting" :deleted-at deleted-at}
           (db/exec-one! conn ["SELECT status, deleted_at FROM storage_object WHERE id = ?" upload-id]))))

(t/deftest storage-ddl-timeout-leaves-the-previous-contract-and-can-resume
  (with-pre-p10-schema
    (fn [conn schema]
      (let [before  (get-upgrade-schema conn)
            inspect #(db/exec! conn [(runbook/get-sql % {"public." (str schema ".")})])
            check   #(inspect "#### Inspect the Storage status check")
            guard   #(inspect "#### Inspect the Storage promotion guard")
            run     #(execute-runbook-block conn schema "#### Install Storage deletion protection")]
        (jdbc/with-transaction [writer th/*pool*]
          (db/exec! writer [(str "LOCK TABLE " schema ".storage_object IN ROW EXCLUSIVE MODE")])
          (t/is (= "55P03" (try (run) nil (catch java.sql.SQLException e (.getSQLState e)))))
          (t/is (= before (get-upgrade-schema conn))))
        (t/is (= [true] (mapv :convalidated (check))))
        (t/is (empty? (guard)))
        (run)
        (t/is (= [false] (mapv :convalidated (check))))
        (t/is (= ["O"] (mapv :tgenabled (guard))))
        (t/is (= (:steps before) (get-applied-steps conn)))
        (execute-runbook-block conn schema "#### Register Storage deletion protection")
        (t/is (= (conj (:steps before) "0165-add-storage-object-deleting-status")
                 (get-applied-steps conn)))))))

(t/deftest interrupted-concurrent-build-can-resume-without-losing-writes
  (with-pre-p10-schema
    (fn [conn schema]
      (let [job-id (uuid/next)
            build  #(build-index schema "#### Build the claim index")
            index  #(db/exec-one! conn ["SELECT indisvalid FROM pg_index
                                         WHERE indexrelid = to_regclass('job__postgres_claim__idx')"])]
        (mg/migrate! conn {:name "main" :steps (get-steps #{"0163-add-job-ownership"})})
        (execute-runbook-block conn schema "#### Add PostgreSQL attempt columns")
        ;; The builder publishes an invalid index, then waits for this writer
        ;; before its first scan. No timer or scheduling race controls the writer.
        (jdbc/with-transaction [writer th/*pool*]
          (db/exec! writer [(str "SET LOCAL search_path TO " schema)])
          (db/insert! writer :job {:id job-id :name "export-binfile" :queue "binfile" :tenant "test"})
          (t/is (= "55P03" (try (build) nil (catch java.sql.SQLException e (.getSQLState e)))))
          (db/update! writer :job {:status "scheduled"} {:id job-id}))
        (t/is (= {:indisvalid false} (index)))
        (t/is (not (contains? (get-applied-steps conn) "0164-add-postgres-job-attempts")))
        (execute-runbook-block conn schema "#### Remove an invalid claim index")
        (build)
        (t/is (= {:indisvalid true} (index)))
        (t/is (= "scheduled" (:status (db/get* conn :job {:id job-id}))))))))

(t/deftest rolling-upgrade-resumes-after-locked-owners-and-defers-legacy-cleanup
  (with-pre-p10-schema
    (fn [conn schema]
      (let [profile-id (uuid/next)
            locked-id  (uuid/next)
            assigned   (uuid/next)
            upload-id  (uuid/next)
            library-id (uuid/next)
            link       {:file-id (uuid/next) :library-file-id library-id}
            job        {:name "export-binfile" :queue "binfile" :tenant "test"}
            owned      (assoc job :profile-id profile-id)
            run        #(execute-runbook-block conn schema %)
            overrides  {"public." (str schema ".")}
            batch      (runbook/get-statements "#### Classify a batch of jobs" overrides)
            classify   #(-> (runbook/run-transaction {::db/conn conn} batch) first :classified)
            remaining  #(-> (db/exec-one! conn [(runbook/get-sql "#### Check unclassified jobs" overrides)])
                            :unclassified)]
        ;; The history preparation preceding P10 leaves this cursor for Cleanup.
        (db/exec! conn ["CREATE TABLE file_change_upgrade_state (name text PRIMARY KEY)"])
        (db/insert! conn :storage-object {:id upload-id :backend "fs" :status "pending"})
        (db/insert! conn :file {:id library-id :is-shared false})
        (db/insert! conn :file-library-rel link)
        (db/insert! conn :file-library-sync link)
        (db/insert! conn :scheduled-task {:id "objects-gc" :cron-expr "0 0 1 * * ?"})
        (db/insert! conn :scheduled-task-history {:task-id "objects-gc"})
        (db/insert! conn :profile {:id profile-id})
        (db/insert! conn :job (assoc owned :id locked-id :status "completed" :result (db/json {:size 42})))
        (db/insert! conn :job-event {:job-id locked-id :kind "end" :payload (db/json {:outcome "completed"})})
        (db/insert! conn :job owned)
        (db/insert! conn :job (assoc job :id assigned))
        (run "#### Install job classification")
        (jdbc/with-transaction [writer th/*pool*]
          (db/exec! writer [(str "SET LOCAL search_path TO " schema)])
          (db/exec! writer ["SELECT id FROM job WHERE id = ? FOR UPDATE" locked-id])
          ;; Hold the first batch open through the old writer's insert and
          ;; assignment. A table lock left by the ALTER would block both.
          (db/exec! writer ["SET LOCAL lock_timeout = '1s'"])
          (let [[begin timeout update-batch commit] batch]
            (db/exec! conn [begin])
            (try
              (db/exec! conn [timeout])
              (t/is (= 1 (:classified (db/exec-one! conn [update-batch]))))
              (let [inserted (db/insert! writer :job owned)]
                (t/is (true? (:is-user-job inserted))))
              (db/update! writer :job {:profile-id profile-id} {:id assigned})
              (t/is (true? (:is-user-job (db/get* writer :job {:id assigned}))))
              (db/exec! conn [commit])
              (catch Throwable cause
                (db/exec! conn ["ROLLBACK"])
                (throw cause))))
          (t/is (zero? (classify)))
          (t/is (= 1 (remaining))))
        (t/is (thrown-with-msg? java.sql.SQLException #"job_profile_id_fkey"
                                (db/delete! conn :profile {:id profile-id})))
        (t/is (= 1 (classify)))
        (t/is (zero? (remaining)))
        (let [snapshot (get-upgrade-snapshot conn)]
          (run "#### Replace the job owner foreign key")
          (run "#### Validate the job owner foreign key")
          (build-index schema "#### Build the internal retention index")
          (run "#### Register job ownership")
          (run "#### Add PostgreSQL attempt columns")
          (build-index schema "#### Build the claim index")
          (build-index schema "#### Build the lease index")
          (build-index schema "#### Build the handoff index")
          (run "#### Register PostgreSQL attempts")
          (run "#### Install Storage deletion protection")
          (run "#### Register Storage deletion protection")
          (run "### 1.10 Register `0166` and remove historical private library links")
          (run "#### Remove private library links in batches")
          (t/is (empty? (db/exec! conn ["SELECT * FROM file_library_rel"])))
          (t/is (empty? (db/exec! conn ["SELECT * FROM file_library_sync"])))
          (run "### 1.11 Register `0167` without deleting jobs")
          ;; An old writer can recreate this link before the public switch.
          (db/insert! conn :file-library-rel link)
          (db/insert! conn :file-library-sync link)
          (t/is (every? (get-applied-steps conn) upgrade-steps))
          (mg/migrate! conn {:name "main" :steps (get-upgrade-steps)})
          (t/is (= [link] (db/exec! conn ["SELECT * FROM file_library_rel"])))
          (t/is (= [{:id "objects-gc"}] (db/exec! conn ["SELECT id FROM scheduled_task"])))
          (t/is (= snapshot (get-upgrade-snapshot conn)))
          (db/delete! conn :profile {:id profile-id})
          (t/is (= (update snapshot :jobs #(mapv (fn [row] (dissoc row :profile-id)) %))
                   (get-upgrade-snapshot conn)))
          (t/is (= 4 (:n (db/exec-one! conn ["SELECT count(*) AS n FROM job WHERE is_user_job"])))))
        (check-storage-protection conn upload-id (ct/inst "2025-03-01T00:00:00Z"))
        (run "#### Remove private library links in batches")
        (t/is (empty? (db/exec! conn ["SELECT * FROM file_library_rel"])))
        (t/is (empty? (db/exec! conn ["SELECT * FROM file_library_sync"])))
        (run "#### Remove the objects-gc schedule")
        (run "#### Delete legacy jobs in batches")
        (t/is (= {:legacy-history 0 :legacy-schedule 0 :legacy-jobs 0}
                 (db/exec-one! conn [(runbook/get-sql "#### Verify legacy cleanup" overrides)])))
        (t/is (empty? (db/exec! conn ["SELECT * FROM job_event"])))
        (run "## 3. Cleanup")
        (t/is (true? (:removed (db/exec-one! conn ["SELECT to_regclass('file_change_upgrade_state') IS NULL AS removed"]))))
        (with-pre-p10-schema
          (fn [automatic _]
            (mg/migrate! automatic {:name "main" :steps (get-upgrade-steps)})
            (t/is (= (get-upgrade-schema automatic) (get-upgrade-schema conn)))))))))

(t/deftest upgrade-from-legacy-job-schema
  (with-pre-p10-schema
    (fn [conn _schema]
      (let [profile-id  (uuid/next)
            pending-id  (uuid/next)
            terminal-id (uuid/next)
            resource-id (uuid/next)
            upload-id   (uuid/next)
            queued-at   (ct/inst "2025-02-01T00:00:00Z")
            started-at  (ct/inst "2025-02-01T00:01:00Z")
            ended-at    (ct/inst "2025-02-01T00:02:00Z")
            deleted-at  (ct/inst "2025-03-01T00:00:00Z")]
        (db/insert! conn :profile {:id profile-id :deleted-at deleted-at})
        (db/insert! conn :storage-object
                    {:id resource-id :backend "fs" :size 1024
                     :metadata (db/json {:bucket "job-resource" :profile-id profile-id})})
        (db/insert! conn :storage-object {:id upload-id :backend "fs" :status "pending"})
        (db/insert! conn :job
                    {:id pending-id :name "jobs-gc" :tenant "test" :queue "cron" :status "new"
                     :label "jobs-gc" :exclusive true :params (db/json {:min-age 3600000})})
        (db/insert! conn :job
                    {:id terminal-id :name "export-binfile" :tenant "test" :queue "binfile" :status "completed"
                     :profile-id profile-id :resource-id resource-id :max-retries 0
                     :params (db/json {:file-ids [(uuid/next)] :export-type "detach-libraries"})
                     :result (db/json {:resource-uri (str "https://example.test/assets/by-id/" resource-id)
                                       :filename "export.penpot" :mtype "application/zip" :size 1024})
                     :created-at queued-at :scheduled-at queued-at :started-at started-at
                     :completed-at ended-at :modified-at ended-at
                     :expires-at (ct/inst "2025-02-02T00:02:00Z")})
        (db/insert! conn :job-event
                    {:job-id terminal-id :kind "start" :created-at started-at :payload (db/json {:attempt 1})})
        (db/insert! conn :job-event
                    {:job-id terminal-id :kind "end" :created-at ended-at :payload (db/json {:outcome "completed"})})

        (let [snapshot (get-upgrade-snapshot conn)
              applied  (get-applied-steps conn)
              steps    (get-upgrade-steps)]
          (mg/migrate! conn {:name "main" :steps (pop steps)})

          (t/is (= (into applied (pop upgrade-steps)) (get-applied-steps conn)))

          (t/testing "Steps before 0167 preserve the profile mark, job history and storage"
            (t/is (= {:deleted-at deleted-at}
                     (db/exec-one! conn ["SELECT deleted_at FROM profile WHERE id = ?" profile-id])))
            (t/is (= snapshot (get-upgrade-snapshot conn))))

          (t/testing "0164 leaves Valkey jobs without PostgreSQL delivery or attempt state"
            (t/is (empty? (db/exec! conn ["SELECT 1 FROM information_schema.columns
                                           WHERE table_schema = current_schema() AND table_name = 'job'
                                             AND column_name = 'start_before'"])))
            (t/is (empty? (db/exec! conn ["SELECT 1 FROM pg_indexes WHERE schemaname = current_schema()
                                             AND indexname = 'job__postgres_deadline__idx'"])))
            (t/is (= {pending-id  [nil false 0 nil nil]
                      terminal-id [nil false 0 nil nil]}
                     (into {}
                           (map (juxt :id (juxt :delivery-mode :replay-safe
                                                :attempt-no :attempt-token :lease-until)))
                           (db/exec! conn ["SELECT id, delivery_mode, replay_safe,
                                                  attempt_no, attempt_token, lease_until
                                             FROM job"])))))

          (t/testing "0163 classifies existing ownership and retains it after detachment"
            (t/is (= {pending-id false terminal-id true}
                     (into {} (map (juxt :id :is-user-job))
                           (db/exec! conn ["SELECT id, is_user_job FROM job"]))))
            (db/delete! conn :profile {:id profile-id})
            (let [job (db/exec-one! conn ["SELECT profile_id, is_user_job FROM job WHERE id = ?" terminal-id])]
              (t/is (nil? (:profile-id job)))
              (t/is (true? (:is-user-job job)))))

          (t/testing "0167 deletes pending and terminal jobs with their events and touches only released resources"
            (mg/migrate! conn {:name "main" :steps steps})
            (t/is (= (into applied upgrade-steps) (get-applied-steps conn)))
            (t/is (empty? (db/exec! conn ["SELECT id FROM job"])))
            (t/is (empty? (db/exec! conn ["SELECT id FROM job_event"])))
            (t/is (= [{:id resource-id}]
                     (db/exec! conn ["SELECT id FROM storage_object WHERE touched_at IS NOT NULL"]))))

          (t/testing "0165 accepts a deletion mark and rejects legacy promotion"
            (let [upload (db/exec-one! conn ["SELECT status, deleted_at FROM storage_object WHERE id = ?" upload-id])]
              (t/is (= "pending" (:status upload)))
              (t/is (nil? (:deleted-at upload))))
            (check-storage-protection conn upload-id deleted-at)))))))

(t/deftest legacy-cleanup-preserves-postgres-jobs-and-their-events
  (doseq [mode [:migration :runbook]]
    (with-pre-p10-schema
      (fn [conn schema]
        (let [steps    (get-upgrade-steps)
              resource (uuid/next)
              kept     (uuid/next)]
          (mg/migrate! conn {:name "main" :steps (pop steps)})
          (db/insert! conn :storage-object {:id resource :backend "fs"})
          (doseq [id ["objects-gc" "jobs-gc"]]
            (db/insert! conn :scheduled-task {:id id :cron-expr "0 0 1 * * ?"})
            (db/insert! conn :scheduled-task-history {:task-id id}))
          (doseq [[id delivery status] [[kept "postgres" "new"]
                                        [(uuid/next) nil "running"]
                                        [(uuid/next) "valkey" "failed"]]]
            (db/insert! conn :job {:id id :tenant (str id) :queue "application" :name "objects-gc"
                                   :params (db/json {}) :delivery-mode delivery :status status
                                   :resource-id (when-not (= kept id) resource)})
            (db/insert! conn :job-event {:job-id id :kind "start" :payload (db/json {})}))
          (case mode
            :migration (mg/migrate! conn {:name "main" :steps steps})
            :runbook (let [replacements {"public." (str schema ".") "LIMIT 1000" "LIMIT 1"}
                           cleanup      (runbook/get-statements "#### Remove the objects-gc schedule" replacements)
                           sql          (runbook/get-statements "#### Delete legacy jobs in batches" replacements)
                           run          #(-> (runbook/run-transaction {::db/conn conn} sql) first :deleted-jobs)]
                       (runbook/run-transaction {::db/conn conn} cleanup)
                       (t/is (= [1 1 0] [(run) (run) (run)]))))
          (t/is (= [{:id "jobs-gc"}] (db/exec! conn ["SELECT id FROM scheduled_task"])))
          (t/is (= [{:task-id "jobs-gc"}] (db/exec! conn ["SELECT task_id FROM scheduled_task_history"])))
          (t/is (= [{:id kept}] (db/exec! conn ["SELECT id FROM job"])))
          (t/is (= [{:job-id kept}] (db/exec! conn ["SELECT job_id FROM job_event"])))
          (t/is (some? (:touched-at (db/exec-one! conn ["SELECT touched_at FROM storage_object WHERE id = ?" resource])))))))))
