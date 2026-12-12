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
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.tasks.purge-queue :as queue]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(defn- flags []
  (conj cf/flags :file-purge-jobs :deletion-generations :preserve-deleted-libraries))

(defn- create-root [n]
  (let [profile (th/create-profile* n)
        id      (:id (th/create-file* n {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (db/tx-run! th/*system* (fn [cfg]
                              (db/update! cfg :file {:deleted-at (ct/in-past "1h")} {:id id})
                              (model/record cfg :file id)))
    {:profile profile :id id}))

(defn- get-purge []
  (first (th/db-query :job {:name "purge-file" :status "new"})))

(defn- execute [job]
  (#'runner/execute-job th/*system* job))

(defn- create-legacy-file [n]
  (let [profile    (th/create-profile* n)
        project-id (:default-project-id profile)
        file-id    (:id (th/create-file* n {:profile-id (:id profile)
                                            :project-id project-id}))]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    {:file-id file-id :project-id project-id}))

(t/deftest scheduler-purges-a-due-file-without-a-deletion-record
  (let [{:keys [file-id]} (create-legacy-file 1)]
    (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
    (when-let [job (get-purge)]
      (t/is (= {:file-id (str file-id) :legacy true}
               (:params (jobs/get-job th/*system* (:id job)))))
      (t/is (= {:deleted true} (:result (execute job)))))
    (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false})))))

(t/deftest fallback-worker-rechecks-the-current-deadline
  (let [{:keys [file-id]} (create-legacy-file 1)]
    (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
    (when-let [job (get-purge)]
      (th/db-update! :file {:deleted-at nil} {:id file-id})
      (t/is (= {:deleted false} (:result (execute job)))))
    (t/is (some? (th/db-get :file {:id file-id})))))

(t/deftest fallback-worker-defers-to-a-project-that-acquired-a-marker
  (let [{:keys [file-id project-id]} (create-legacy-file 1)]
    (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
    (when-let [job (get-purge)]
      (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
      (model/record th/*system* :project project-id)
      (t/is (= {:deleted false} (:result (execute job)))))
    (t/is (some? (th/db-get :file {:id file-id} {::db/remove-deleted false})))))

(t/deftest fallback-admits-a-propagated-inherited-order-without-an-owner
  (let [{:keys [file-id project-id]} (create-legacy-file 1)
        generation (uuid/next)]
    (orders/record-order th/*system* :file file-id
                         {:root-type :project :root-id project-id :generation generation})
    (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
    (orders/record-propagation th/*system* :file file-id generation)
    (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
    (when-let [job (get-purge)]
      (t/is (= {:deleted true} (:result (execute job)))))
    (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false})))))

(t/deftest fallback-does-not-duplicate-active-work-for-the-same-file
  (let [{:keys [file-id]} (create-legacy-file 1)]
    (jobs/submit th/*system* {::jobs/name :purge-file
                              ::jobs/queue :purge
                              ::jobs/params {:file-id file-id :generation (uuid/next)}})
    (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
    (t/is (= 1 (count (th/db-query :job {:name "purge-file"}))))))

(t/deftest legacy-scan-skips-protected-rows-and-uses-spare-capacity
  (let [{:keys [file-id project-id]} (create-legacy-file 1)
        more  (mapv #(create-legacy-file %) (range 10 14))
        ready (mapv #(create-legacy-file %) (range 20 22))]
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (model/record th/*system* :project project-id)
    (th/db-update! :file {:deleted-at (ct/in-past "2h")} {:id file-id})
    (doseq [{:keys [file-id project-id]} more]
      (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
      (model/record th/*system* :project project-id)
      (th/db-update! :file {:deleted-at (ct/in-past "2h")} {:id file-id}))
    (t/is (= {:admitted 2} (th/run-task! :file-purge-scheduler {})))
    (t/is (= (into #{} (map (comp str :file-id)) ready)
             (into #{} (map #(get-in (jobs/get-job th/*system* (:id %)) [:params :file-id]))
                   (th/db-query :job {:name "purge-file"}))))))

(t/deftest legacy-sweep-revisits-skipped-files-before-new-backdated-marks
  (let [{first-id :file-id} (create-legacy-file 1)
        {second-id :file-id} (create-legacy-file 2)
        {third-id :file-id} (create-legacy-file 3)
        active (jobs/submit th/*system* {::jobs/name :purge-file
                                         ::jobs/queue :purge
                                         ::jobs/params {:file-id first-id :legacy true}})]
    (th/db-update! :file {:deleted-at (ct/in-past "3h")} {:id first-id})
    (th/db-update! :file {:deleted-at (ct/in-past "2h")} {:id second-id})
    (with-redefs [queue/get-free-slots (constantly 1)]
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
      (t/is (= #{{:file-id (str first-id) :legacy true}
                 {:file-id (str second-id) :legacy true}}
               (into #{} (map #(:params (jobs/get-job th/*system* (:id %))))
                     (th/db-query :job {:name "purge-file" :status "new"}))))
      (let [{new-id :file-id} (create-legacy-file 4)]
        (th/db-update! :file {:deleted-at (ct/in-past "90m")} {:id new-id})
        (th/db-update! :job {:status "failed"} {:id active})
        (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
        (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
        (t/is (= (set (map str [first-id second-id third-id]))
                 (into #{} (map #(get-in (jobs/get-job th/*system* (:id %)) [:params :file-id]))
                       (th/db-query :job {:name "purge-file" :status "new"}))))))))

(t/deftest scheduler-submits-reason-and-job-deletes-with-audit
  (let [{:keys [id]} (create-root 1)
        reason {:version 1 :root {:type :file :id id}}]
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit real-audit-submit]
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
      (let [job (get-purge)]
        (t/is (= {:file-id (str id) :reason {:version 1 :root {:type "file" :id (str id)}}}
                 (:params (jobs/get-job th/*system* (:id job)))))
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (nil? (th/db-get :file {:id id} {::db/remove-deleted false})))
        (t/is (not (model/registered? th/*system* :file id)))
        (let [row (first (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"]))]
          (t/is (= reason (:reason (db/decode-transit-pgobject (:props row))))))))))

(t/deftest restore-before-job-prevents-delete
  (let [{:keys [id]} (create-root 1)]
    (with-redefs [cf/flags (flags)]
      (th/run-task! :file-purge-scheduler {})
      (let [job (get-purge)]
        (db/tx-run! th/*system* (fn [cfg]
                                  (db/update! cfg :file {:deleted-at nil} {:id id})
                                  (model/forget cfg :file id)))
        (t/is (= {:deleted false} (:result (execute job))))
        (t/is (some? (th/db-get :file {:id id})))))))

(t/deftest moved-file-keeps-its-own-current-root-authority
  (let [{:keys [id]} (create-root 1)
        other       (th/create-profile* 2)]
    (with-redefs [cf/flags (flags)]
      (th/run-task! :file-purge-scheduler {})
      (let [job (get-purge)]
        (th/db-update! :file {:project-id (:default-project-id other)} {:id id})
        (t/is (= {:deleted true} (:result (execute job))))))))

(t/deftest stale-job-without-current-marker-cannot-delete
  (let [{:keys [id]} (create-root 1)]
    (with-redefs [cf/flags (flags)]
      (th/run-task! :file-purge-scheduler {})
      (let [job (get-purge)]
        (model/forget th/*system* :file id)
        (t/is (= {:deleted false} (:result (execute job))))
        (t/is (some? (th/db-get :file {:id id} {::db/remove-deleted false})))))))

(t/deftest legacy-active-job-defers-root-admission
  (let [{:keys [id]} (create-root 1)]
    (with-redefs [cf/flags (flags)]
      (let [job-id (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                             ::jobs/params {:file-id id :generation (uuid/next)}})]
        (doseq [status ["new" "scheduled" "running" "retry"]]
          (th/db-update! :job {:status status} {:id job-id})
          (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
          (t/is (= 1 (count (th/db-query :job {:name "purge-file"})))))))))

(t/deftest full-queue-defers-root-until-recovery
  (let [{:keys [id]} (create-root 1)]
    (with-redefs [cf/flags (flags)]
      (dotimes [_ 32]
        (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                  ::jobs/params {:file-id (uuid/next) :generation (uuid/next)}}))
      (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
      (t/is (nil? (db/exec-one! th/*system* ["SELECT file_id FROM purge_file_discovery WHERE file_id = ?" id])))
      (th/db-exec! ["UPDATE job SET status = 'completed' WHERE queue = 'purge'"])
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {}))))))

(t/deftest overlapping-ticks-do-not-duplicate-active-root-work
  (create-root 1)
  (with-redefs [cf/flags (flags)]
    (let [start (promise)
          a     (future @start (th/run-task! :file-purge-scheduler {}))
          b     (future @start (th/run-task! :file-purge-scheduler {}))]
      (deliver start true)
      (t/is (= 1 (+ (:admitted @a) (:admitted @b))))
      (t/is (= 1 (count (th/db-query :job {:name "purge-file" :status "new"})))))))

(t/deftest failed-submission-rolls-back-discovery-and-cursor
  (let [{:keys [id]} (create-root 1)]
    (with-redefs [cf/flags (flags)
                  queue/submit-root-file (fn [& _] (throw (ex-info "rollback" {})))]
      (t/is (thrown? clojure.lang.ExceptionInfo (th/run-task! :file-purge-scheduler {})))
      (t/is (nil? (db/exec-one! th/*system* ["SELECT file_id FROM purge_file_discovery WHERE file_id = ?" id])))
      (t/is (nil? (db/exec-one! th/*system* ["SELECT object_type FROM purge_discovery_cursor WHERE object_type = 'file'"])))
      (t/is (nil? (get-purge))))))

(t/deftest failed-work-is-rediscovered-after-cooldown
  (let [{:keys [id]} (create-root 1)]
    (with-redefs [cf/flags (flags)]
      (th/run-task! :file-purge-scheduler {})
      (th/db-exec! ["UPDATE job SET status = 'failed' WHERE name = 'purge-file'"])
      (th/db-exec! ["UPDATE purge_file_discovery SET checked_at = ? WHERE file_id = ?" (ct/in-past "2m") id])
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-file" :status "new"})))))))

(t/deftest retry-page-continues-with-delay-and-stops-at-end-of-sweep
  (let [{first-id :id} (create-root 1)
        {second-id :id} (create-root 2)]
    (th/db-exec! ["INSERT INTO purge_file_discovery (file_id, checked_at) VALUES (?, ?), (?, ?)"
                  first-id (ct/in-past "2m") second-id (ct/in-past "2m")])
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 2} (th/run-task! :file-purge-scheduler {})))
      (let [job (first (th/db-query :job {:name "file-purge-scheduler" :status "new"}))]
        (t/is (ct/is-after? (:scheduled-at job) (ct/plus (:created-at job) (ct/duration "1s"))))
        (t/is (= "completed" (:status (execute job))))
        (t/is (empty? (th/db-query :job {:name "file-purge-scheduler" :status "new"})))))))

(t/deftest many-retry-candidates-use-delayed-continuations
  (let [profile (th/create-profile* 1)
        project (:default-project-id profile)]
    (th/db-exec! ["INSERT INTO file (id, project_id, name, deleted_at)
                   SELECT gen_random_uuid(), ?, 'Retry', ? FROM generate_series(1, 64)"
                  project (ct/in-past "1h")])
    (th/db-exec! ["INSERT INTO root_only_deletion_marker (object_type, object_id)
                   SELECT 'file', id FROM file WHERE project_id = ? AND deleted_at IS NOT NULL" project])
    (th/db-exec! ["INSERT INTO purge_file_discovery (file_id, checked_at)
                   SELECT id, ? FROM file WHERE project_id = ? AND deleted_at IS NOT NULL"
                  (ct/in-past "2m") project])
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 2} (th/run-task! :file-purge-scheduler {})))
      (let [job (first (th/db-query :job {:name "file-purge-scheduler" :status "new"}))]
        (t/is (ct/is-after? (:scheduled-at job) (ct/plus (:created-at job) (ct/duration "1s"))))))))

(t/deftest finite-retry-sweep-does-not-resubmit-permanent-failures
  (let [profile (th/create-profile* 1)
        project (:default-project-id profile)]
    (th/db-exec! ["INSERT INTO file (id, project_id, name, deleted_at)
                   SELECT gen_random_uuid(), ?, 'Retry', ? FROM generate_series(1, 5)"
                  project (ct/in-past "1h")])
    (th/db-exec! ["INSERT INTO root_only_deletion_marker (object_type, object_id)
                   SELECT 'file', id FROM file WHERE project_id = ? AND deleted_at IS NOT NULL" project])
    (th/db-exec! ["INSERT INTO purge_file_discovery (file_id, checked_at)
                   SELECT id, ? FROM file WHERE project_id = ? AND deleted_at IS NOT NULL"
                  (ct/in-past "2m") project])
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 2} (th/run-task! :file-purge-scheduler {})))
      (th/db-exec! ["UPDATE job SET status = 'failed' WHERE name = 'purge-file'"])
      (t/is (= "completed" (:status (execute (first (th/db-query :job {:name "file-purge-scheduler" :status "new"}))))))
      (th/db-exec! ["UPDATE job SET status = 'failed' WHERE name = 'purge-file'"])
      (t/is (= "completed" (:status (execute (first (th/db-query :job {:name "file-purge-scheduler" :status "new"}))))))
      (t/is (= 5 (count (th/db-query :job {:name "purge-file"}))))
      (t/is (empty? (th/db-query :job {:name "file-purge-scheduler" :status "new"}))))))

(t/deftest fresh-work-and-overdue-retry-both-progress
  (let [{retry-id :id} (create-root 1)
        {fresh-id :id} (create-root 2)]
    (th/db-exec! ["INSERT INTO purge_file_discovery (file_id, checked_at) VALUES (?, ?)"
                  retry-id (ct/in-past "2m")])
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 2} (th/run-task! :file-purge-scheduler {})))
      (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE label = ?" (str "file-root:" retry-id)])))
      (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE label = ?" (str "file-root:" fresh-id)]))))))

(t/deftest incoming-fresh-work-does-not-starve-overdue-retries
  (let [retries (mapv #(-> (create-root %) :id) [1 2 3])]
    (doseq [id retries]
      (th/db-exec! ["INSERT INTO purge_file_discovery (file_id, checked_at) VALUES (?, ?)"
                    id (ct/in-past "2m")]))
    (with-redefs [cf/flags (flags)]
      (doseq [n [4 5 6]]
        (let [fresh-id (:id (create-root n))]
          (t/is (= {:admitted 2} (th/run-task! :file-purge-scheduler {})))
          (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE label = ?" (str "file-root:" fresh-id)])))
          (th/db-exec! ["UPDATE job SET status = 'failed' WHERE name = 'purge-file'"])))
      (doseq [id retries]
        (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE label = ?" (str "file-root:" id)]))))
      (t/is (= 6 (count (th/db-query :job {:name "purge-file"})))))))

(t/deftest single-queue-slot-alternates-fresh-and-retry
  (let [{retry-id :id} (create-root 1)
        {fresh-id :id} (create-root 2)]
    (th/db-exec! ["INSERT INTO purge_file_discovery (file_id, checked_at) VALUES (?, ?)"
                  retry-id (ct/in-past "2m")])
    (with-redefs [cf/flags (flags)]
      (dotimes [_ 31]
        (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                  ::jobs/params {:file-id (uuid/next) :generation (uuid/next)}}))
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
      (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE label = ?" (str "file-root:" fresh-id)])))
      (t/is (= 32 (count (th/db-query :job {:queue "purge" :status "new"}))))
      (th/db-exec! ["UPDATE job SET status = 'failed' WHERE label = ?" (str "file-root:" fresh-id)])
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
      (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE label = ?" (str "file-root:" retry-id)])))
      (t/is (= 32 (count (th/db-query :job {:queue "purge" :status "new"})))))))

(t/deftest fresh-root-backlog-continues-in-bounded-pages
  (let [profile (th/create-profile* 1)]
    (dotimes [n 5]
      (let [id (:id (th/create-file* (+ n 10) {:profile-id (:id profile)
                                               :project-id (:default-project-id profile)}))]
        (db/tx-run! th/*system* (fn [cfg]
                                  (db/update! cfg :file {:deleted-at (ct/in-past "1h")} {:id id})
                                  (model/record cfg :file id)))))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 2} (th/run-task! :file-purge-scheduler {})))
      (t/is (= "completed" (:status (execute (first (th/db-query :job {:name "file-purge-scheduler" :status "new"}))))))
      (t/is (= "completed" (:status (execute (first (th/db-query :job {:name "file-purge-scheduler" :status "new"}))))))
      (t/is (= 5 (count (th/db-query :job {:name "purge-file" :status "new"})))))))

(t/deftest active-root-work-defers-legacy-admission
  (let [{:keys [id]} (create-root 1)]
    (with-redefs [cf/flags (flags)]
      (th/run-task! :file-purge-scheduler {})
      (let [job (get-purge)]
        (doseq [status ["new" "scheduled" "running" "retry"]]
          (th/db-update! :job {:status status} {:id (:id job)})
          (t/is (nil? (db/tx-run! th/*system*
                                  #(queue/submit-file % {:file-id id :generation (uuid/next)})))))))))

(t/deftest single-free-slot-alternates-legacy-and-root
  (let [{:keys [id profile]} (create-root 1)
        legacy (:id (th/create-file* 2 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)}))
        due    (ct/in-past "1h")
        gen    (uuid/next)]
    (db/tx-run! th/*system* (fn [cfg]
                              (db/update! cfg :file {:deleted-at due} {:id legacy})
                              (orders/record-order cfg :file legacy {:generation gen :root-type :file :root-id legacy})
                              (orders/record-propagation cfg :file legacy gen)))
    (with-redefs [cf/flags (flags)]
      (dotimes [_ 31]
        (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                  ::jobs/params {:file-id (uuid/next) :generation (uuid/next)}}))
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
      (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE label = ?" (str "file-root:" id)])))
      (th/db-exec! ["UPDATE job SET status = 'completed' WHERE label = ?" (str "file-root:" id)])
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
      (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE label = ?" (str "file:" legacy ":" gen)]))))))
