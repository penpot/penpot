;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-discovery-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.tasks.purge-discovery :as discovery]
   [app.tasks.purge-queue :as queue]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-file
  [profile n]
  (:id (th/create-file* n {:profile-id (:id profile)
                           :project-id (:default-project-id profile)})))

(defn- get-page
  [type cursor size]
  (db/tx-run! th/*system* #(discovery/get-page % type cursor size)))

(defn- mark-propagated
  [cfg type id]
  (let [generation (uuid/next)]
    (orders/record-order cfg type id {:generation generation :root-type type :root-id id})
    (orders/record-propagation cfg type id generation)))

(t/deftest due-marks-are-discovered-for-each-entity-without-orders
  (let [profile (th/create-profile* 1)
        file-id (create-file profile 1)
        due     (ct/in-past "1h")
        future  (create-file profile 2)
        targets [[:profile (:id profile)] [:team (:default-team-id profile)]
                 [:project (:default-project-id profile)] [:file file-id]]]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (doseq [[type id] targets]
                    (db/update! cfg type {:deleted-at due} {:id id})
                    (model/record cfg type id))
                  (db/update! cfg :file {:deleted-at (ct/in-future "1h")} {:id future})))
    (doseq [[type id] targets]
      (let [rows (:rows (get-page type nil 10))]
        (t/is (= [id] (mapv :id rows)))
        (t/is (true? (:root-only (first rows))))
        (t/is (nil? (orders/get-deletion-order th/*system* type id)))))))

(t/deftest marker-is-independent-of-order-and-does-not-fabricate-lineage
  (let [profile (th/create-profile* 1)
        legacy  (create-file profile 1)
        root    (create-file profile 2)
        due     (ct/in-past "1h")]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :file {:deleted-at due} {:id legacy})
                  (db/update! cfg :file {:deleted-at due} {:id root})
                  (model/record cfg :file root)))
    (let [rows (into {} (map (juxt :id identity)) (:rows (get-page :file nil 10)))]
      (t/is (false? (:root-only (get rows legacy))))
      (t/is (true? (:root-only (get rows root))))
      (t/is (= #{:id :deleted-at :root-only} (set (keys (get rows root)))))
      (t/is (nil? (orders/get-deletion-order th/*system* :file root))))))

(t/deftest keyset-pages-resume-partial-processing-and-wrap
  (let [profile (th/create-profile* 1)
        ids     [(create-file profile 1) (create-file profile 2) (create-file profile 3)]
        due     (ct/truncate (ct/in-past "1h") :micros)]
    (db/tx-run! th/*system* #(doseq [id ids] (db/update! % :file {:deleted-at due} {:id id})))
    (let [page    (get-page :file nil 2)
          row     (first (:rows page))
          partial [(:deleted-at row) (:id row)]
          rest    (get-page :file partial 2)
          end     (get-page :file (:next rest) 2)]
      (t/is (= 2 (count (:rows page))))
      (t/is (= (second (:rows page)) (first (:rows rest))))
      (t/is (= (set ids) (set (map :id (concat [row] (:rows rest))))))
      (t/is (empty? (:rows end)))
      (t/is (nil? (:next end)))
      (t/is (= page (get-page :file nil 2))))))

(t/deftest restore-and-redelete-are-seen-on-a-new-sweep
  (let [profile (th/create-profile* 1)
        id      (create-file profile 1)]
    (db/tx-run! th/*system* #(do (db/update! % :file {:deleted-at (ct/in-past "2h")} {:id id})
                                 (model/record % :file id)))
    (let [old (first (:rows (get-page :file nil 10)))]
      (db/tx-run! th/*system* #(do (db/update! % :file {:deleted-at nil} {:id id})
                                   (model/forget % :file id)))
      (t/is (empty? (:rows (get-page :file nil 10))))
      (db/tx-run! th/*system* #(db/update! % :file {:deleted-at (ct/in-past "1h")} {:id id}))
      (let [row (first (:rows (get-page :file nil 10)))]
        (t/is (= id (:id row)))
        (t/is (false? (:root-only row)))
        (t/is (not= (:deleted-at old) (:deleted-at row)))))))

(t/deftest arguments-are-bounded-and-table-selection-is-closed
  (t/is (thrown? clojure.lang.ExceptionInfo (get-page :snapshot nil 1)))
  (t/is (thrown? clojure.lang.ExceptionInfo (get-page :file nil 0)))
  (t/is (thrown? clojure.lang.ExceptionInfo (get-page :file nil 129)))
  (t/is (thrown? clojure.lang.ExceptionInfo (get-page :file [(ct/now) (str (uuid/next))] 1))))

(defn- check-scheduler
  [type task id]
  (db/tx-run! th/*system* (fn [cfg]
                            (db/update! cfg type {:deleted-at (ct/in-past "1h")} {:id id})
                            (model/record cfg type id)))
  (with-redefs [cf/flags (into cf/flags [:file-purge-jobs :project-purge-jobs :team-purge-jobs
                                         :profile-purge-jobs :deletion-generations :preserve-deleted-libraries])]
    (t/is (= {:admitted 1} (th/run-task! task {})))
    (t/is (some? (db/exec-one! th/*system* ["SELECT object_type FROM purge_discovery_cursor WHERE object_type = ?" (name type)])))
    (let [rows (th/db-query :job {:queue "purge"})
          job  (first rows)]
      (t/is (= 1 (count rows)))
      (t/is (= (str "purge-" (name type)) (:name job)))
      (t/is (= "new" (:status job)))
      (t/is (= {(keyword (str (name type) "-id")) (str id)
                :reason {:version 1 :root {:type (name type) :id (str id)}}}
               (:params (jobs/get-job th/*system* (:id job)))))
      (t/is (nil? (orders/get-deletion-order th/*system* type id))))))

(t/deftest file-scheduler-scans-root-without-order
  (let [profile (th/create-profile* 1)
        id      (create-file profile 1)]
    (db/tx-run! th/*system* (fn [cfg]
                              (db/update! cfg :file {:deleted-at (ct/in-past "1h")} {:id id})
                              (model/record cfg :file id)))
    (with-redefs [cf/flags (into cf/flags [:file-purge-jobs :deletion-generations :preserve-deleted-libraries])]
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-file" :status "new"})))))))

(t/deftest project-scheduler-scans-root-without-order
  (let [profile (th/create-profile* 1)]
    (check-scheduler :project :project-purge-scheduler (:default-project-id profile))))

(t/deftest team-scheduler-scans-root-without-order
  (let [profile (th/create-profile* 1)]
    (check-scheduler :team :team-purge-scheduler (:default-team-id profile))))

(t/deftest profile-scheduler-scans-root-without-order
  (let [profile (th/create-profile* 1)]
    (check-scheduler :profile :profile-purge-scheduler (:id profile))))

(t/deftest scheduler-cursor-wraps-after-a-bounded-page
  (let [profile (th/create-profile* 1)
        project (:default-project-id profile)]
    (th/db-exec! ["INSERT INTO file (id, project_id, name, deleted_at)
                   SELECT gen_random_uuid(), ?, 'Due', ? FROM generate_series(1, 33)"
                  project (ct/in-past "1h")])
    (with-redefs [cf/flags (into cf/flags [:file-purge-jobs :deletion-generations :preserve-deleted-libraries])]
      (th/run-task! :file-purge-scheduler {})
      (t/is (some? (:after-id (db/exec-one! th/*system* ["SELECT after_id FROM purge_discovery_cursor WHERE object_type = 'file'"]))))
      (th/run-task! :file-purge-scheduler {})
      (t/is (nil? (:after-id (db/exec-one! th/*system* ["SELECT after_id FROM purge_discovery_cursor WHERE object_type = 'file'"])))))))

(t/deftest full-queue-does-not-rotate-legacy-admission
  (let [profile (th/create-profile* 1)
        file-id (create-file profile 1)
        due     (ct/in-past "1h")]
    (db/tx-run! th/*system* (fn [cfg]
                              (db/update! cfg :file {:deleted-at due} {:id file-id})
                              (mark-propagated cfg :file file-id)))
    (dotimes [_ 32]
      (jobs/submit th/*system* {::jobs/name :purge-file
                                ::jobs/queue :purge
                                ::jobs/params {:file-id (uuid/next) :generation (uuid/next)}}))
    (with-redefs [cf/flags (into cf/flags [:file-purge-jobs :deletion-generations :preserve-deleted-libraries])]
      (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
      (t/is (nil? (:purge-checked-at (db/exec-one! th/*system* ["SELECT purge_checked_at FROM object_deletion_order WHERE object_type = 'file' AND object_id = ?" file-id]))))
      (t/is (= 32 (count (th/db-query :job {:queue "purge"})))))))

(t/deftest overlapping-project-ticks-serialize-cursor-updates
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        start   (promise)]
    (th/db-exec! ["INSERT INTO project (id, team_id, name, deleted_at)
                   SELECT gen_random_uuid(), ?, 'Due', ? FROM generate_series(1, 64)"
                  team-id (ct/in-past "1h")])
    (th/db-exec! ["INSERT INTO object_deletion_order
                   (object_type, object_id, generation, root_type, root_id)
                   SELECT 'project', id, gen_random_uuid(), 'project', id
                     FROM project WHERE team_id = ? AND deleted_at IS NOT NULL" team-id])
    (with-redefs [cf/flags (into cf/flags [:file-purge-jobs :project-purge-jobs
                                           :deletion-generations :preserve-deleted-libraries])]
      (let [run (fn [] @start (th/run-task! :project-purge-scheduler {}))
            a   (future (run))
            b   (future (run))]
        (deliver start true)
        (t/is (= {:admitted 0} @a @b))
        (let [cursor (:after-id (db/exec-one! th/*system* ["SELECT after_id FROM purge_discovery_cursor WHERE object_type = 'project'"]))
              last-id (:id (db/exec-one! th/*system* ["SELECT id FROM project WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC, id DESC LIMIT 1"]))]
          (t/is (= last-id cursor)))))))

(defn- all-purge-flags
  []
  (into cf/flags [:file-purge-jobs :project-purge-jobs :team-purge-jobs
                  :profile-purge-jobs :deletion-generations :preserve-deleted-libraries]))

(defn- pending-job
  [name]
  (first (th/db-query :job {:name (clojure.core/name name) :status "new"})))

(t/deftest contending-schedulers-persist-distinct-delayed-continuations
  (let [locked  (promise)
        release (promise)
        holder  (future
                  (db/tx-run! th/*system*
                              (fn [{:keys [::db/conn]}]
                                (queue/get-free-slots conn (cf/get :tenant))
                                (deliver locked true)
                                @release)))]
    @locked
    (try
      (with-redefs [cf/flags (all-purge-flags)]
        (let [start (promise)
              a     (future @start (th/run-task! :file-purge-scheduler {}))
              b     (future @start (th/run-task! :project-purge-scheduler {}))]
          (deliver start true)
          (t/is (= {:admitted 0} @a @b))
          (doseq [task [:file-purge-scheduler :project-purge-scheduler]]
            (let [job (pending-job task)]
              (t/is (some? job))
              (t/is (= "cron" (:queue job)))
              (t/is (ct/is-after? (:scheduled-at job) (:created-at job)))))))
      (finally
        (deliver release true)
        @holder))))

(t/deftest continuation-admits-more-than-four-projects
  (let [profile (th/create-profile* 1)
        due     (ct/in-past "1h")]
    (dotimes [i 6]
      (let [id (:id (th/create-project* (+ 10 i) {:profile-id (:id profile)
                                                  :team-id (:default-team-id profile)}))]
        (db/tx-run! th/*system* (fn [cfg]
                                  (db/update! cfg :project {:deleted-at due} {:id id})
                                  (mark-propagated cfg :project id)))))
    (with-redefs [cf/flags (all-purge-flags)]
      (t/is (= {:admitted 2} (th/run-task! :project-purge-scheduler {})))
      (let [job (pending-job :project-purge-scheduler)]
        (t/is (some? job))
        (t/is (ct/is-before? (:scheduled-at job) (ct/plus (:created-at job) (ct/duration "1h"))))
        (t/is (= "completed" (:status (#'runner/execute-job th/*system* job)))))
      (t/is (= 4 (count (th/db-query :job {:name "purge-project" :status "new"}))))
      (let [job (pending-job :project-purge-scheduler)]
        (t/is (some? job))
        (t/is (= "completed" (:status (#'runner/execute-job th/*system* job)))))
      (t/is (= 6 (count (th/db-query :job {:name "purge-project" :status "new"})))))))

(t/deftest waiting-scheduler-gets-a-turn-before-a-second-page
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 2 {:profile-id (:id profile)}))
        due     (ct/in-past "1h")
        locked  (promise)
        release (promise)]
    (dotimes [i 5]
      (let [id (:id (th/create-project* (+ 10 i) {:profile-id (:id profile)
                                                  :team-id (:default-team-id profile)}))]
        (db/tx-run! th/*system* (fn [cfg]
                                  (db/update! cfg :project {:deleted-at due} {:id id})
                                  (mark-propagated cfg :project id)))))
    (db/tx-run! th/*system* (fn [cfg]
                              (db/update! cfg :team {:deleted-at due} {:id team-id})
                              (mark-propagated cfg :team team-id)))
    (let [holder (future (db/tx-run! th/*system*
                                     (fn [{:keys [::db/conn]}]
                                       (queue/get-free-slots conn (cf/get :tenant))
                                       (deliver locked true)
                                       @release)))]
      @locked
      (try
        (with-redefs [cf/flags (all-purge-flags)]
          (th/run-task! :project-purge-scheduler {})
          (th/run-task! :team-purge-scheduler {}))
        (finally (deliver release true) @holder)))
    (with-redefs [cf/flags (all-purge-flags)]
      (t/is (= {:admitted 2} (th/run-task! :project-purge-scheduler {})))
      (t/is (= 2 (count (th/db-query :job {:name "purge-project" :status "new"}))))
      (t/is (= {:admitted 0} (th/run-task! :project-purge-scheduler {})))
      (t/is (= 2 (count (th/db-query :job {:name "purge-project" :status "new"}))))
      (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-team" :status "new"}))))
      (t/is (= {:admitted 2} (th/run-task! :project-purge-scheduler {})))
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (t/is (= 5 (count (th/db-query :job {:name "purge-project" :status "new"})))))))

(t/deftest full-queue-continuation-survives-and-recovers
  (let [profile (th/create-profile* 1)
        id      (:id (th/create-project* 2 {:profile-id (:id profile)
                                            :team-id (:default-team-id profile)}))
        due     (ct/in-past "1h")]
    (db/tx-run! th/*system* (fn [cfg]
                              (db/update! cfg :project {:deleted-at due} {:id id})
                              (mark-propagated cfg :project id)))
    (dotimes [_ 32]
      (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                ::jobs/params {:file-id (uuid/next) :generation (uuid/next)}}))
    (with-redefs [cf/flags (all-purge-flags)]
      (t/is (= {:admitted 0} (th/run-task! :project-purge-scheduler {})))
      (let [job (pending-job :project-purge-scheduler)]
        (t/is (some? job))
        ;; Simulate available capacity after a process restart: the continuation
        ;; is a database row, not an in-memory timer.
        (th/db-exec! ["UPDATE job SET status = 'completed' WHERE queue = 'purge'"])
        (t/is (= "completed" (:status (#'runner/execute-job th/*system* job))))
        (t/is (= 1 (count (th/db-query :job {:name "purge-project" :status "new"}))))))))

(t/deftest failed-admission-rolls-back-cursor-and-continuation
  (let [profile (th/create-profile* 1)
        id      (:id (th/create-project* 2 {:profile-id (:id profile)
                                            :team-id (:default-team-id profile)}))
        cursor  (uuid/next)]
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id id})
    (th/db-exec! ["INSERT INTO purge_discovery_cursor (object_type, after_at, after_id) VALUES ('project', ?, ?)"
                  (ct/in-past "2h") cursor])
    (with-redefs [cf/flags (all-purge-flags)
                  queue/admit-hierarchy (fn [& _] (throw (ex-info "rollback" {})))]
      (t/is (thrown? clojure.lang.ExceptionInfo (th/run-task! :project-purge-scheduler {})))
      (t/is (= cursor (:after-id (db/exec-one! th/*system* ["SELECT after_id FROM purge_discovery_cursor WHERE object_type = 'project'"]))))
      (t/is (nil? (pending-job :project-purge-scheduler))))))

(t/deftest deferred-marks-do-not-start-a-continuation-cycle
  (let [profile (th/create-profile* 1)
        project (:default-project-id profile)]
    (th/db-exec! ["INSERT INTO file (id, project_id, name, deleted_at)
                   SELECT gen_random_uuid(), ?, 'Deferred', ? FROM generate_series(1, 64)"
                  project (ct/in-past "1h")])
    (th/db-exec! ["INSERT INTO object_deletion_order
                   (object_type, object_id, generation, root_type, root_id)
                   SELECT 'file', id, gen_random_uuid(), 'file', id
                     FROM file WHERE project_id = ? AND deleted_at IS NOT NULL" project])
    (with-redefs [cf/flags (all-purge-flags)]
      (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
      (t/is (some? (:after-id (db/exec-one! th/*system* ["SELECT after_id FROM purge_discovery_cursor WHERE object_type = 'file'"]))))
      (t/is (nil? (pending-job :file-purge-scheduler)))
      (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
      (t/is (nil? (pending-job :file-purge-scheduler)))
      (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
      (t/is (nil? (pending-job :file-purge-scheduler))))))

(t/deftest ineligible-orders-do-not-start-a-continuation-cycle
  (let [profile (th/create-profile* 1)
        team    (:default-team-id profile)
        project (:default-project-id profile)
        due     (ct/in-past "1h")]
    (db/tx-run! th/*system* (fn [cfg]
                              (db/update! cfg :team {:deleted-at due} {:id team})
                              (mark-propagated cfg :team team)))
    (th/db-exec! ["INSERT INTO file (id, project_id, name, deleted_at)
                   SELECT gen_random_uuid(), ?, 'Ineligible', ? FROM generate_series(1, 64)"
                  project due])
    (th/db-exec! ["INSERT INTO object_deletion_order
                   (object_type, object_id, generation, root_type, root_id, propagated_at)
                   SELECT 'file', id, gen_random_uuid(), 'file', id, now()
                     FROM file WHERE project_id = ? AND deleted_at IS NOT NULL" project])
    (with-redefs [cf/flags (all-purge-flags)]
      (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
      (t/is (nil? (pending-job :file-purge-scheduler))))))

(defn- check-empty-turn
  [object scheduler flag]
  (let [cursor (uuid/next)]
    (th/db-exec! ["INSERT INTO purge_discovery_cursor
                    (object_type, after_at, after_id, waiting_at, heartbeat_at)
                   VALUES (?, now(), ?, now(), now())" (name object) cursor])
    (with-redefs [cf/flags (disj (all-purge-flags) flag)]
      (t/is (= {:admitted 0} (th/run-task! scheduler {}))))
    (let [row (db/exec-one! th/*system* ["SELECT * FROM purge_discovery_cursor WHERE object_type = ?" (name object)])]
      (t/is (nil? (:waiting-at row)))
      (t/is (nil? (:heartbeat-at row))))))

(t/deftest file-scheduler-clears-empty-turn-without-flag
  (check-empty-turn :file :file-purge-scheduler :file-purge-jobs))

(t/deftest project-scheduler-clears-empty-turn-without-flag
  (check-empty-turn :project :project-purge-scheduler :project-purge-jobs))

(t/deftest team-scheduler-clears-empty-turn-without-flag
  (check-empty-turn :team :team-purge-scheduler :team-purge-jobs))

(t/deftest profile-scheduler-clears-empty-turn-without-flag
  (check-empty-turn :profile :profile-purge-scheduler :profile-purge-jobs))

(t/deftest empty-waiter-does-not-block-another-scheduler
  (let [profile (th/create-profile* 1)
        id      (:id (th/create-project* 2 {:profile-id (:id profile)
                                            :team-id (:default-team-id profile)}))
        due     (ct/in-past "1h")]
    (db/tx-run! th/*system* (fn [cfg]
                              (db/update! cfg :project {:deleted-at due} {:id id})
                              (mark-propagated cfg :project id)))
    (th/db-exec! ["INSERT INTO purge_discovery_cursor (object_type, waiting_at, heartbeat_at)
                   VALUES ('team', clock_timestamp() - interval '1 minute', clock_timestamp())"])
    (with-redefs [cf/flags (disj (all-purge-flags) :team-purge-jobs)]
      (t/is (= {:admitted 0} (th/run-task! :team-purge-scheduler {})))
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-project" :status "new"})))))))
