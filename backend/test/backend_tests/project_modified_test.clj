;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.project-modified-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.project-modified :as pending]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.metrics :as-alias mtx]
   [app.msgbus :as-alias mbus]
   [app.rpc :as-alias rpc]
   [app.tasks.project-modified :as task]
   [app.worker :as-alias wrk]
   [app.worker.cron :as cron]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [integrant.core :as ig])
  (:import
   java.util.concurrent.Semaphore
   java.util.concurrent.TimeUnit))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-context
  []
  (let [id      (uuid/next)
        profile (th/create-profile* id {:is-active true})
        file    (th/create-file* id {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})]
    {:profile-id (:id profile)
     :team-id (:default-team-id profile)
     :project-id (:default-project-id profile)
     :file-id (:id file)
     :page-id (first (:pages (:data file)))}))

(defn- save
  [{:keys [profile-id file-id page-id]}]
  (th/command! {::th/type :update-file-v2
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/next)
                :revn 0
                :vern 0
                :features (cfeat/get-enabled-features cf/flags)
                :commits [(th/editor-commit [{:type :mod-page :id page-id :name "Updated"}])]}))

(defn- get-pending
  [project-id]
  (db/exec-one! th/*system* ["SELECT * FROM project_modified_pending WHERE project_id = ?" project-id]))

(t/deftest save-does-not-wait-for-project-row
  (let [{:keys [project-id file-id] :as ctx} (create-context)
        locked  (promise)
        release (promise)
        holder  (future
                  (db/tx-run! th/*system*
                              (fn [{:keys [::db/conn]}]
                                (db/exec-one! conn ["SELECT id FROM project WHERE id = ? FOR UPDATE" project-id])
                                (deliver locked true)
                                @release)))]
    (try
      (t/is (= true (deref locked 10000 :timeout)))
      (let [result (deref (future (save ctx)) 10000 :timeout)]
        (t/is (not= :timeout result))
        (t/is (th/success? result))
        (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
        (t/is (some? (get-pending project-id)))
        (t/is (= {:processed 0} (task/run-pass th/*system*))))
      (finally
        (deliver release true)
        @holder))
    (t/is (= {:processed 1} (task/run-pass th/*system*)))
    (t/is (nil? (get-pending project-id)))))

(t/deftest registration-is-coalesced-and-rollback-safe
  (let [{:keys [project-id]} (create-context)
        first-time (ct/now)
        later-time (ct/plus first-time (ct/duration {:seconds 5}))]
    (db/tx-run! th/*system* #(pending/register % project-id later-time))
    (db/tx-run! th/*system* #(pending/register % project-id first-time))
    (t/is (= (inst-ms later-time) (inst-ms (:modified-at (get-pending project-id)))))
    (t/is (thrown? Exception
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (pending/register cfg project-id (ct/plus later-time (ct/duration {:seconds 5})))
                                 (throw (ex-info "rollback" {}))))))
    (t/is (= (inst-ms later-time) (inst-ms (:modified-at (get-pending project-id)))))
    (task/run-pass th/*system*)
    (t/is (<= (inst-ms later-time) (inst-ms (:modified-at (th/db-get :project {:id project-id})))))
    (t/is (nil? (get-pending project-id)))))

(t/deftest consumer-rollback-preserves-the-request
  (let [{:keys [project-id]} (create-context)
        time (ct/plus (ct/now) (ct/duration {:seconds 10}))]
    (db/tx-run! th/*system* #(pending/register % project-id time))
    (t/is (thrown? Exception
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (task/run-pass cfg)
                                 (throw (ex-info "rollback" {}))))))
    (t/is (some? (get-pending project-id)))
    (task/run-pass th/*system*)
    (t/is (nil? (get-pending project-id)))
    (t/is (<= (inst-ms time) (inst-ms (:modified-at (th/db-get :project {:id project-id})))))))

(t/deftest newer-request-survives-consumer-commit
  (let [{:keys [project-id]} (create-context)
        time    (ct/now)
        later   (ct/plus time (ct/duration {:seconds 10}))
        applied (promise)
        release (promise)]
    (db/tx-run! th/*system* #(pending/register % project-id time))
    (let [consumer (future
                     (db/tx-run! th/*system*
                                 (fn [cfg]
                                   (task/run-pass cfg)
                                   (deliver applied true)
                                   @release)))]
      (try
        (t/is (= true (deref applied 10000 :timeout)))
        (let [writer (future (db/tx-run! th/*system* #(pending/register % project-id later)))]
          (deliver release true)
          (t/is (not= :timeout (deref writer 10000 :timeout))))
        (finally (deliver release true) @consumer)))
    (t/is (= (inst-ms later) (inst-ms (:modified-at (get-pending project-id)))))
    (task/run-pass th/*system*)
    (t/is (<= (inst-ms later) (inst-ms (:modified-at (th/db-get :project {:id project-id})))))))

(defn- get-project-modified-entry
  []
  (->> (main/worker-cron-entries)
       (some #(when (= :project-modified (:job %)) (assoc % :id :project-modified)))))

(t/deftest project-modified-cron-tick-uses-the-maintenance-queue
  (let [id (cron/submit-cron-job th/*system* (get-project-modified-entry))]
    (t/is (= "postgres/cron" (:queue (th/db-get :job {:id id}))))))

(defn- await-value
  [p]
  (let [result (deref p 10000 ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "timed out waiting for a maintenance test job" {})))
    result))

(defn- on-terminal
  [signal]
  (fn [cfg job]
    (db/after-commit #(deliver signal (:status job)))))

(defn- with-runners
  [cfg queues ^Semaphore permits f]
  (let [cfg    (assoc (select-keys cfg [::db/pool ::mtx/metrics ::mbus/msgbus ::jobs/defs ::wrk/executor])
                      ::wrk/tenant (cf/get :tenant)
                      ::wrk/queues queues)
        system (ig/init {::wrk/runners cfg})]
    (try
      (f)
      (finally
        (.release permits 5)
        (ig/halt! system)))))

(defn- exercise-maintenance-capacity
  "Run the same workload with separate or shared maintenance capacity.
  The optional sample window is for an isolated comparison, not a deadline."
  [shared? sample-ms]
  (let [queues     (if shared?
                     {:default 1 :restore 1 :webhooks 1 :binfile 1 :cron 4}
                     {:default 1 :restore 1 :webhooks 1 :binfile 1 :cron 2 :purge 1 :project-modified 1})
        purge-queue (if shared? :cron :purge)
        expected   (if shared? 4 3)
        permits    (Semaphore. 0)
        occupied   (promise)
        saved      (promise)
        restored   (promise)
        sent       (promise)
        started    (atom 0)
        {:keys [project-id file-id] :as ctx} (create-context)
        restore    (create-context)
        restore-path [::jobs/defs :restore-deleted-team-files ::jobs/handler]
        run-restore (get-in th/*system* restore-path)
        definition (get-in th/*system* [::jobs/defs :project-modified])
        block      (fn [_ _]
                     (when (= expected (swap! started inc))
                       (deliver occupied true))
                     (when-not (.tryAcquire permits 30 TimeUnit/SECONDS)
                       (throw (ex-info "timed out waiting to release maintenance capacity" {})))
                     {:processed 0})
        cfg        (-> th/*system*
                       (assoc-in [::jobs/defs :test-maintenance-blocker]
                                 (assoc definition ::jobs/name :test-maintenance-blocker ::jobs/handler block))
                       (assoc-in [::jobs/defs :project-modified ::jobs/on-terminal] (on-terminal saved))
                       (assoc-in restore-path (fn [ctx params]
                                                (let [result (run-restore ctx params)]
                                                  (deliver restored (:id ctx))
                                                  result)))
                       (assoc-in [::jobs/defs :sendmail ::jobs/on-terminal] (on-terminal sent))
                       (assoc-in [::jobs/defs :sendmail ::jobs/handler] (fn [_ _] nil)))
        admit      (fn [queue label priority]
                     (jobs/submit cfg {::jobs/name :test-maintenance-blocker
                                       ::jobs/queue queue ::jobs/label label ::jobs/priority priority
                                       ::jobs/params {}}))]
    (dotimes [_ 2]
      (admit :cron "scheduled-work" 200)
      (admit purge-queue "purge-work" 200))
    (with-runners
      cfg queues permits
      (fn []
        (await-value occupied)
        (t/is (th/success? (save ctx)))
        (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
        (let [registered (:modified-at (get-pending project-id))
              purges     (count (th/db-query :job {:name "test-maintenance-blocker"
                                                   :label "purge-work" :status "running"}))
              entry      (cond-> (get-project-modified-entry) (not shared?) (assoc :queue :project-modified))
              job-id     (cron/submit-cron-job cfg entry)
              extra      (admit purge-queue "extra" 50)]
          (t/is (some? registered))
          (jobs/submit cfg {::jobs/name :sendmail
                            ::jobs/params {:to ["test@example.invalid"] :subject "Test" :body "Test"}})
          (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id (:file-id restore)})
          (t/is (th/success? (th/command! {::th/type :restore-deleted-team-files
                                           ::rpc/profile-id (:profile-id restore)
                                           :team-id (:team-id restore)
                                           :ids #{(:file-id restore)}})))
          (t/is (= "completed" (:status (jobs/get-job cfg (await-value restored)))))
          (t/is (= "completed" (await-value sent)))
          (when shared?
            (t/is (= "new" (:status (jobs/get-job cfg job-id))))
            (t/is (= "new" (:status (jobs/get-job cfg extra))))
            (t/is (some? (get-pending project-id)))
            (t/is (= expected @started))
            (when (pos? sample-ms)
              (t/is (= ::waiting (deref saved sample-ms ::waiting))))
            (.release permits))
          (t/is (= "completed" (await-value saved)))
          (t/is (nil? (get-pending project-id)))
          (t/is (= registered (:modified-at (th/db-get :project {:id project-id}))))
          (let [{:keys [started-at scheduled-at completed-at]} (th/db-get :job {:id job-id})]
            {:claim-wait-ms (- (inst-ms started-at) (inst-ms scheduled-at))
             :pending-age-ms (- (inst-ms completed-at) (inst-ms registered))
             :occupied-at-save expected
             :purge-probes-running-at-save purges
             :held-without-capacity shared?}))))))

(t/deftest shared-maintenance-slots-delay-project-timestamps-without-blocking-users
  (exercise-maintenance-capacity true 0))

(t/deftest signal-arriving-after-consumer-read-is-not-deleted
  (let [{:keys [project-id]} (create-context)
        time     (ct/now)
        later    (ct/plus time (ct/duration {:seconds 10}))
        selected (promise)
        started  (promise)
        release  (promise)
        execute  db/exec!]
    (db/tx-run! th/*system* #(pending/register % project-id time))
    (with-redefs [db/exec! (fn [conn query & opts]
                             (let [result (apply execute conn query opts)]
                               (when (str/includes? (first query) "FROM project_modified_pending AS r")
                                 (deliver selected true)
                                 @release)
                               result))]
      (let [consumer (future (task/run-pass th/*system*))]
        (try
          (t/is (= true (deref selected 10000 :timeout)))
          (let [writer (future
                         (deliver started true)
                         (db/tx-run! th/*system* #(pending/register % project-id later)))]
            (t/is (= true (deref started 10000 :timeout)))
            (deliver release true)
            (t/is (not= :timeout (deref writer 10000 :timeout))))
          (finally
            (deliver release true)
            @consumer))))
    (t/is (= (inst-ms later) (inst-ms (:modified-at (get-pending project-id)))))
    (task/run-pass th/*system*)
    (t/is (nil? (get-pending project-id)))
    (t/is (<= (inst-ms later) (inst-ms (:modified-at (th/db-get :project {:id project-id})))))))

(t/deftest failed-save-rolls-back-the-signal-and-revision
  (let [{:keys [project-id file-id] :as ctx} (create-context)
        register pending/register]
    (with-redefs [pending/register (fn [& args]
                                     (apply register args)
                                     (throw (ex-info "save interrupted" {})))]
      (t/is (some? (:error (save ctx)))))
    (t/is (nil? (get-pending project-id)))
    (t/is (zero? (:revn (th/db-get :file {:id file-id}))))
    (t/is (empty? (filter :changes (th/db-query :file-change {:file-id file-id}))))))

(t/deftest marked-project-applies-pending-timestamps-monotonically
  (let [{:keys [project-id]} (create-context)
        time       (ct/plus (ct/now) (ct/duration {:seconds 10}))
        earlier    (ct/minus time (ct/duration {:seconds 5}))
        deleted-at (ct/now)]
    (db/tx-run! th/*system* #(pending/register % project-id time))
    (th/db-update! :project {:deleted-at deleted-at} {:id project-id})
    (t/is (= {:processed 1} (task/run-pass th/*system*)))
    (let [project (th/db-get :project {:id project-id} {::db/remove-deleted false})]
      (t/is (= (inst-ms time) (inst-ms (:modified-at project))))
      (t/is (= (inst-ms deleted-at) (inst-ms (:deleted-at project)))))
    (t/is (nil? (get-pending project-id)))
    (db/tx-run! th/*system* #(pending/register % project-id earlier))
    (t/is (= {:processed 1} (task/run-pass th/*system*)))
    (let [project (th/db-get :project {:id project-id} {::db/remove-deleted false})]
      (t/is (= (inst-ms time) (inst-ms (:modified-at project))))
      (t/is (= (inst-ms deleted-at) (inst-ms (:deleted-at project)))))
    (t/is (nil? (get-pending project-id)))
    (th/db-update! :project {:deleted-at nil} {:id project-id})
    (t/is (= (inst-ms time)
             (inst-ms (:modified-at (th/db-get :project {:id project-id})))))))

(t/deftest save-may-finish-after-project-deletion
  (let [{:keys [project-id file-id] :as ctx} (create-context)
        checked         (promise)
        release         (promise)
        before          (ct/minus (ct/now) (ct/duration {:minutes 1}))
        deleted-at      (ct/now)
        get-permissions bfc/get-file-permissions-for-path]
    (th/db-update! :project {:modified-at before} {:id project-id})
    (with-redefs [bfc/get-file-permissions-for-path
                  (fn [& args]
                    (let [result (apply get-permissions args)]
                      (deliver checked true)
                      @release
                      result))]
      (let [writer (future (save ctx))]
        (try
          (t/is (= true (deref checked 10000 :timeout)))
          (th/db-update! :project {:deleted-at deleted-at} {:id project-id})
          (deliver release true)
          (let [result (deref writer 10000 :timeout)]
            (t/is (not= :timeout result))
            (t/is (th/success? result))
            (t/is (= 1 (:revn (th/db-get :file {:id file-id})))))
          (finally (deliver release true) @writer))))
    (let [saved-at (:modified-at (get-pending project-id))]
      (t/is (some? saved-at))
      (t/is (= {:processed 1} (task/run-pass th/*system*)))
      (let [project (th/db-get :project {:id project-id} {::db/remove-deleted false})]
        (t/is (= (inst-ms saved-at) (inst-ms (:modified-at project))))
        (t/is (= (inst-ms deleted-at) (inst-ms (:deleted-at project)))))
      (t/is (nil? (get-pending project-id)))
      (th/db-update! :project {:deleted-at nil} {:id project-id})
      (t/is (= (inst-ms saved-at)
               (inst-ms (:modified-at (th/db-get :project {:id project-id}))))))))

(t/deftest save-rejects-a-project-deleted-before-the-check
  (let [{:keys [project-id file-id] :as ctx} (create-context)]
    (th/db-update! :project {:deleted-at (ct/now)} {:id project-id})
    (t/is (some? (:error (save ctx))))
    (t/is (zero? (:revn (th/db-get :file {:id file-id}))))
    (t/is (nil? (get-pending project-id)))))

(t/deftest save-may-finish-after-project-move
  (let [{:keys [project-id profile-id file-id] :as ctx} (create-context)
        destination (:id (th/create-team* 2 {:profile-id profile-id}))
        checked (promise)
        release (promise)
        get-permissions bfc/get-file-permissions-for-path]
    (with-redefs [bfc/get-file-permissions-for-path
                  (fn [& args]
                    (let [result (apply get-permissions args)]
                      (deliver checked true)
                      @release
                      result))]
      (let [writer (future (save ctx))]
        (try
          (t/is (= true (deref checked 10000 :timeout)))
          (th/db-update! :project {:team-id destination} {:id project-id})
          (deliver release true)
          (let [result (deref writer 10000 :timeout)]
            (t/is (not= :timeout result))
            (t/is (th/success? result))
            (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
            (t/is (= destination (:team-id (th/db-get :project {:id project-id})))))
          (finally (deliver release true) @writer))))))

(t/deftest save-may-finish-after-permission-revocation
  (let [{:keys [profile-id project-id file-id] :as ctx} (create-context)
        checked (promise)
        release (promise)
        get-permissions bfc/get-file-permissions-for-path]
    (with-redefs [bfc/get-file-permissions-for-path
                  (fn [& args]
                    (let [result (apply get-permissions args)]
                      (deliver checked true)
                      @release
                      result))]
      (let [writer (future (save ctx))]
        (try
          (t/is (= true (deref checked 10000 :timeout)))
          (let [team-id (:team-id (th/db-get :project {:id project-id}))
                flags {:is-owner false :is-admin false :can-edit false}]
            (th/db-update! :team-profile-rel flags {:team-id team-id :profile-id profile-id})
            (th/db-update! :project-profile-rel flags {:project-id project-id :profile-id profile-id})
            (th/db-update! :file-profile-rel flags {:file-id file-id :profile-id profile-id}))
          (deliver release true)
          (let [result (deref writer 10000 :timeout)]
            (t/is (not= :timeout result))
            (t/is (th/success? result))
            (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
            (t/is (some? (:error (save ctx)))))
          (finally (deliver release true) @writer))))))

(t/deftest drain-processes-full-pages-and-skips-locked-projects
  (let [{:keys [project-id]} (create-context)
        team-id (:team-id (th/db-get :project {:id project-id}))
        rows (th/db-exec! ["INSERT INTO project (team_id, name)
                            SELECT ?, 'pending backlog' FROM generate_series(1, 130)
                            RETURNING id" team-id])
        locked-id (:id (first rows))
        locked (promise)
        release (promise)]
    (th/db-exec! ["INSERT INTO project_modified_pending (project_id, modified_at, token)
                   SELECT id, clock_timestamp(), gen_random_uuid()
                     FROM project WHERE team_id = ? AND name = 'pending backlog'" team-id])
    (let [holder (future
                   (db/tx-run! th/*system*
                               (fn [{:keys [::db/conn]}]
                                 (db/exec-one! conn ["SELECT id FROM project WHERE id = ? FOR UPDATE" locked-id])
                                 (deliver locked true)
                                 @release)))]
      (try
        (t/is (= true (deref locked 10000 :timeout)))
        (t/is (= {:processed 129} (task/drain th/*system*)))
        (t/is (some? (get-pending locked-id)))
        (t/is (= 1 (count (th/db-exec! ["SELECT project_id FROM project_modified_pending"]))))
        (finally (deliver release true) @holder)))
    (t/is (= {:processed 1} (task/drain th/*system*)))
    (t/is (empty? (th/db-exec! ["SELECT project_id FROM project_modified_pending"])))))

(t/deftest drain-cleans-more-than-one-page-of-missing-projects
  (th/db-exec! ["INSERT INTO project_modified_pending (project_id, modified_at, token)
                 SELECT gen_random_uuid(), clock_timestamp(), gen_random_uuid()
                   FROM generate_series(1, 130)"])
  (t/is (= {:processed 130} (task/drain th/*system*)))
  (t/is (empty? (th/db-exec! ["SELECT project_id FROM project_modified_pending"]))))

(t/deftest drain-skips-a-locked-pending-row
  (let [rows (th/db-exec! ["INSERT INTO project_modified_pending (project_id, modified_at, token)
                            SELECT gen_random_uuid(), clock_timestamp(), gen_random_uuid()
                              FROM generate_series(1, 130) RETURNING project_id"])
        locked-id (:project-id (first rows))
        locked (promise)
        release (promise)
        holder (future
                 (db/tx-run! th/*system*
                             (fn [{:keys [::db/conn]}]
                               (db/exec-one! conn ["SELECT project_id FROM project_modified_pending
                                                     WHERE project_id = ? FOR UPDATE" locked-id])
                               (deliver locked true)
                               @release)))]
    (try
      (t/is (= true (deref locked 10000 :timeout)))
      (t/is (= {:processed 129} (task/drain th/*system*)))
      (t/is (some? (get-pending locked-id)))
      (finally (deliver release true) @holder))
    (t/is (= {:processed 1} (task/drain th/*system*)))
    (t/is (nil? (get-pending locked-id)))))

(t/deftest drain-recovers-after-an-interruption-between-pages
  (th/db-exec! ["INSERT INTO project_modified_pending (project_id, modified_at, token)
                 SELECT gen_random_uuid(), clock_timestamp(), gen_random_uuid()
                   FROM generate_series(1, 130)"])
  (let [run-pass task/run-pass
        calls    (atom 0)]
    (with-redefs [task/run-pass (fn [cfg]
                                  (when (= 2 (swap! calls inc))
                                    (throw (ex-info "interrupted" {})))
                                  (run-pass cfg))]
      (t/is (thrown? Exception (task/drain th/*system*)))))
  (t/is (= 2 (count (th/db-exec! ["SELECT project_id FROM project_modified_pending"]))))
  (t/is (= {:processed 2} (task/drain th/*system*)))
  (t/is (empty? (th/db-exec! ["SELECT project_id FROM project_modified_pending"]))))

(t/deftest file-creation-does-not-decrease-project-timestamp
  (let [{:keys [profile-id project-id]} (create-context)
        future-time (ct/plus (ct/now) (ct/duration {:minutes 1}))]
    (th/db-update! :project {:modified-at future-time} {:id project-id})
    (th/create-file* 2 {:profile-id profile-id :project-id project-id})
    (t/is (= (inst-ms future-time)
             (inst-ms (:modified-at (th/db-get :project {:id project-id})))))))

(t/deftest move-files-does-not-decrease-project-timestamps
  (let [{:keys [profile-id project-id file-id]} (create-context)
        team-id (:team-id (th/db-get :project {:id project-id}))
        destination (:id (th/create-project* 2 {:profile-id profile-id :team-id team-id}))
        future-time (ct/plus (ct/now) (ct/duration {:minutes 1}))]
    (th/db-update! :project {:modified-at future-time} {:id project-id})
    (th/db-update! :project {:modified-at future-time} {:id destination})
    (let [result (th/command! {::th/type :move-files
                               ::rpc/profile-id profile-id
                               :project-id destination
                               :ids #{file-id}})]
      (t/is (th/success? result))
      (t/is (= destination (:project-id (th/db-get :file {:id file-id}))))
      (t/is (= (inst-ms future-time)
               (inst-ms (:modified-at (th/db-get :project {:id project-id})))))
      (t/is (< (inst-ms future-time)
               (inst-ms (:modified-at (th/db-get :project {:id destination}))))))))
