;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.purge-profile-reason-test
  (:require
   [app.binfile.v3 :as v3]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.storage :as job-storage]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(defn- flags
  []
  (conj cf/flags :file-purge-jobs :project-purge-jobs :team-purge-jobs
        :profile-purge-jobs :deletion-generations :preserve-deleted-libraries))

(defn- params
  [id]
  {:profile-id id :reason {:version 1 :root {:type :profile :id id}}})

(defn- mark-profile
  [id]
  (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- execute
  [params]
  (let [id (jobs/submit th/*system* {::jobs/name :purge-profile ::jobs/queue :purge
                                     ::jobs/replay-safe true
                                     ::jobs/params params})]
    (th/execute-job th/*system* (th/db-get :job {:id id}))))

(defn- resume
  [job]
  (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)])
  (th/execute-job th/*system* job))

(defn- waiting?
  [{:keys [status retry-num result error]}]
  (and (= "retry" status) (zero? retry-num) (nil? result) (nil? error)))

(defn- get-profile
  [id]
  (th/db-get :profile {:id id} {::db/remove-deleted false}))

(defn- get-team-jobs
  []
  (th/db-query :job {:name "purge-team"}))

(defn- get-team-job-ids
  []
  (into #{} (map #(-> % :params db/decode-json-pgobject :team-id uuid/parse)) (get-team-jobs)))

(t/deftest due-profile-enqueues-owned-team-and-retains-relations
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (t/is (waiting? (execute (params id))))
      (t/is (some? (get-profile id)))
      (t/is (some? (th/db-get :team-profile-rel {:profile-id id :team-id default-team-id})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-team" :status "new"})))))))

(t/deftest shared-owned-team-is-never-enqueued
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:profile-id other :team-id default-team-id})
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :blocked "owned-team-has-participants"}
               (:result (execute (params id)))))
      (t/is (empty? (th/db-query :job {:name "purge-team"})))
      (t/is (some? (get-profile id))))))

(t/deftest restored-profile-is-not-authorized
  (let [{:keys [id]} (th/create-profile* 1)]
    (mark-profile id)
    (th/db-update! :profile {:deleted-at nil} {:id id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (params id)))))
      (t/is (empty? (th/db-query :job {:name "purge-team"}))))))

(t/deftest profile-schedules-all-exclusively-owned-teams-in-one-pass
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        teams (into #{default-team-id} (map #(:id (th/create-team* % {:profile-id id}))) (range 1 12))]
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (t/is (waiting? (execute (params id))))
      (t/is (= teams (get-team-job-ids)))
      (t/is (= (count teams) (count (get-team-jobs)))))))

(t/deftest failed-reschedule-rolls-back-admitted-children
  (let [{:keys [id]} (th/create-profile* 1)]
    (mark-profile id)
    (with-redefs [cf/flags (flags)
                  jobs/reschedule-with-write (fn [& _] (throw (ex-info "failed reschedule" {})))]
      (t/is (= 1 (:retry-num (execute (params id)))))
      (t/is (empty? (th/db-query :job {:name "purge-team"})))
      (t/is (some? (get-profile id))))))

(t/deftest non-owned-defaults-block-finalization
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (mark-profile id)
    (th/db-update! :team-profile-rel {:is-owner false} {:profile-id id :team-id default-team-id})
    (with-redefs [cf/flags (flags)]
      (let [row (execute (params id))]
        (t/is (= "completed" (:status row)))
        (t/is (= {:deleted false :blocked "unverified-defaults"} (:result row))))
      (t/is (some? (get-profile id)))
      (t/is (some? (:deleted-at (get-profile id))))
      (t/is (some? (th/db-get :team-profile-rel {:profile-id id :team-id default-team-id}))))))

(defn- execute-new-job
  [name]
  (th/execute-job th/*system* (first (th/db-query :job {:name name :status "new"}))))

(t/deftest legacy-generation-is-rediscovered-as-reason-work
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)]
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (let [old-job (jobs/submit th/*system* {::jobs/name :purge-profile ::jobs/queue :purge
                                              ::jobs/params {:profile-id id :generation (uuid/next)}})]
        (t/is (= {:deleted false} (:result (th/execute-job th/*system* (th/db-get :job {:id old-job})))))
        (t/is (some? (get-profile id)))
        (t/is (some? (th/db-get :team {:id default-team-id})))
        (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
        (let [profile-job (execute-new-job "purge-profile")
              team-job    (execute-new-job "purge-team")]
          (t/is (waiting? profile-job))
          (t/is (waiting? team-job))
          (t/is (= {:deleted true} (:result (execute-new-job "purge-project"))))
          (t/is (nil? (th/db-get :project {:id default-project-id} {::db/remove-deleted false})))
          (t/is (= {:deleted true} (:result (resume team-job))))
          (t/is (some? (get-profile id)))
          (t/is (= {:deleted true} (:result (resume profile-job)))))
        (t/is (nil? (get-profile id)))))))

(t/deftest profile-delete-retries-while-import-holds-owner-lock
  (let [{:keys [id]} (th/create-profile* 1)
        owner   (th/create-profile* 2)
        team-id (:default-team-id owner)
        project-id (:default-project-id owner)
        job-id  (th/create-job* :import-binfile {:profile-id id})
        import-params {:project-id project-id :team-id team-id :name "package" :version 3}
        entered (promise)
        release (promise)]
    (th/db-update! :profile {:default-team-id nil :default-project-id nil} {:id id})
    (db/delete! th/*system* :team-profile-rel {:profile-id id})
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id id :can-edit true})
    (th/db-update! :job {:params (db/json import-params)} {:id job-id})
    (with-redefs [cf/flags (flags)
                  job-storage/load-input (fn [& _] (tmp/tempfile*))
                  job-storage/release-input (fn [& _] nil)
                  v3/import-files! (fn [_]
                                     (deliver entered true)
                                     (when-not (= true (deref release 10000 ::timeout))
                                       (throw (ex-info "import release timed out" {})))
                                     {:file-ids []})]
      (let [worker (future (th/run-claimed-handler th/*system* job-id import-params))]
        (try
          (t/is (= true (deref entered 10000 ::timeout)))
          (mark-profile id)
          (t/is (= "retry" (:status (execute (params id)))))
          (t/is (some? (get-profile id)))
          (finally (deliver release true)))
        (t/is (map? (deref worker 10000 ::timeout)))
        ;; The direct handler does not perform the runner's completion.
        (t/is (= "running" (:status (jobs/get-job th/*system* job-id))))
        (t/is (= {:deleted true} (:result (execute (params id)))))
        (t/is (nil? (:profile-id (jobs/get-job th/*system* job-id))))))))

(t/deftest profile-delete-during-export-upload-prevents-adoption
  (let [{:keys [id]} (th/create-profile* 1)
        job-id       (th/create-job* :export-binfile {:profile-id id})
        cfg          (th/get-attempt-cfg th/*system* job-id)
        created      (atom nil)
        outcome      (atom nil)
        put          job-storage/put-resource]
    (th/db-update! :profile {:default-team-id nil :default-project-id nil} {:id id})
    (db/delete! th/*system* :team-profile-rel {:profile-id id})
    (mark-profile id)
    (with-redefs [cf/flags (flags)
                  v3/export-files! (fn [_] nil)
                  job-storage/put-resource (fn [& args]
                                             (let [resource (apply put args)]
                                               (reset! created (:resource-id resource))
                                               (reset! outcome (execute (params id)))
                                               resource))]
      (let [{:keys [result resource-id]}
            (th/run-claimed-handler cfg job-id {:file-ids #{} :export-type :detach-libraries})]
        (t/is (= {:deleted true} (:result @outcome)))
        (t/is (= @created resource-id))
        (t/is (= 0 (jobs/complete cfg :job-id job-id :result result :resource-id resource-id)))
        (let [{:keys [status profile-id resource-id result]} (jobs/get-job cfg job-id)]
          (t/is (= "cancelled" status))
          (t/is (nil? profile-id))
          (t/is (nil? resource-id))
          (t/is (nil? result)))
        (t/is (some? (:touched-at (th/db-get :storage-object {:id @created}))))))))

(t/deftest profile-finalizes-after-default-project-and-team-are-deleted
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (th/create-profile* 2)
        session (uuid/next)
        storage (::sto/storage th/*system*)
        photo (:id (sto/put-object! storage {::sto/content (sto/content "profile photo")
                                             :content-type "text/plain" :bucket "profile"}))
        chunk (:id (sto/put-object! storage {::sto/content (sto/content "profile upload")
                                             :content-type "text/plain" :bucket "upload-session"}))
        running (th/create-job* :export-binfile {:profile-id id})
        terminal (th/create-job* :export-binfile {:profile-id id})]
    (th/db-update! :job {:status "completed"} {:id terminal})
    (th/db-update! :profile {:photo-id photo} {:id id})
    (th/db-insert! :upload-session {:id session :profile-id id :total-chunks 1})
    (th/db-insert! :upload-session-chunk {:session-id session :object-id chunk :chunk-index 0})
    (mark-profile id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit real-audit-submit]
      (let [profile-job (execute (params id))
            team-job    (execute-new-job "purge-team")]
        (t/is (waiting? profile-job))
        (t/is (waiting? team-job))
        (t/is (= {:deleted true} (:result (execute-new-job "purge-project"))))
        (t/is (nil? (:default-project-id (get-profile id))))
        (t/is (= default-team-id (:default-team-id (get-profile id))))
        (t/is (= {:deleted true} (:result (resume team-job))))
        (t/is (nil? (:default-team-id (get-profile id))))
        (t/is (= {:deleted true} (:result (resume profile-job)))))
      (t/is (nil? (get-profile id)))
      (t/is (nil? (th/db-get :upload-session {:id session})))
      (t/is (nil? (th/db-get :upload-session-chunk {:session-id session :chunk-index 0})))
      (t/is (some? (:touched-at (th/db-get :storage-object {:id photo}))))
      (t/is (some? (:touched-at (th/db-get :storage-object {:id chunk}))))
      (t/is (nil? (:profile-id (th/db-get :job {:id running}))))
      (t/is (nil? (:profile-id (th/db-get :job {:id terminal}))))
      (t/is (some? (get-profile (:id other))))
      (t/is (some? (th/db-get :team {:id (:default-team-id other)})))
      (let [events (map #(db/decode-transit-pgobject (:props %))
                        (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"]))]
        (t/is (= 1 (count (filter #(= [id] (get-in % [:objects :profile-ids])) events))))
        (t/is (some #(= (:reason (params id)) (:reason %)) events))))))

(t/deftest final-profile-cleanup-rolls-back-when-audit-fails
  (let [{:keys [id]} (th/create-profile* 1)
        session (uuid/next)
        job     (th/create-job* :export-binfile {:profile-id id})
        object  (:id (sto/put-object! (::sto/storage th/*system*)
                                      {::sto/content (sto/content "rollback chunk")
                                       :content-type "text/plain" :bucket "upload-session"}))]
    (th/db-update! :profile {:default-team-id nil :default-project-id nil} {:id id})
    (db/delete! th/*system* :team-profile-rel {:profile-id id})
    (th/db-insert! :upload-session {:id session :profile-id id :total-chunks 1})
    (th/db-insert! :upload-session-chunk {:session-id session :object-id object :chunk-index 0})
    (mark-profile id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit (fn [_ _] (throw (ex-info "audit unavailable" {})))]
      (t/is (= "retry" (:status (execute (params id)))))
      (t/is (some? (get-profile id)))
      (t/is (some? (th/db-get :upload-session {:id session})))
      (t/is (some? (th/db-get :upload-session-chunk {:session-id session :chunk-index 0})))
      (t/is (nil? (:touched-at (th/db-get :storage-object {:id object}))))
      (t/is (= id (:profile-id (th/db-get :job {:id job}))))
      (t/is (some? (:deleted-at (get-profile id)))))))

(t/deftest locked-job-reference-retries-without-partial-cleanup
  (let [{:keys [id]} (th/create-profile* 1)
        job     (th/create-job* :export-binfile {:profile-id id})
        locked  (promise)
        release (promise)]
    (th/db-update! :profile {:default-team-id nil :default-project-id nil} {:id id})
    (db/delete! th/*system* :team-profile-rel {:profile-id id})
    (mark-profile id)
    (let [holder (future
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (db/exec-one! cfg ["SELECT id FROM job WHERE id = ? FOR UPDATE" job])
                                 (deliver locked true)
                                 (deref release 15000 ::timeout))))]
      (try
        (t/is (= true (deref locked 10000 ::timeout)))
        (with-redefs [cf/flags (flags)]
          (t/is (= "retry" (:status (execute (params id)))))
          (t/is (some? (get-profile id)))
          (t/is (= id (:profile-id (jobs/get-job th/*system* job))))
          (t/is (some? (:deleted-at (get-profile id)))))
        (finally (deliver release true) (deref holder 10000 ::timeout))))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (params id)))))
      (t/is (nil? (:profile-id (jobs/get-job th/*system* job)))))))

(t/deftest another-profiles-default-protects-the-team
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (th/db-update! :profile {:default-team-id default-team-id} {:id other})
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (t/is (waiting? (execute (params id))))
      (t/is (= "retry" (:status (execute-new-job "purge-team"))))
      (t/is (some? (get-profile id)))
      (t/is (= default-team-id (:default-team-id (get-profile other))))
      (t/is (some? (th/db-get :team {:id default-team-id}))))))

(t/deftest current-deadline-governs-a-restored-and-redeleted-profile
  (let [{:keys [id]} (th/create-profile* 1)]
    (th/db-update! :profile {:default-team-id nil :default-project-id nil} {:id id})
    (db/delete! th/*system* :team-profile-rel {:profile-id id})
    (mark-profile id)
    (th/db-update! :profile {:deleted-at nil} {:id id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (params id)))))
      (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id id})
      (t/is (= {:deleted false} (:result (execute (params id)))))
      (t/is (some? (get-profile id)))
      (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
      (t/is (= {:deleted true} (:result (execute (params id)))))
      (t/is (nil? (get-profile id))))))

(t/deftest finalization-preserves-another-owners-team
  (let [{:keys [id]} (th/create-profile* 1)
        owner (:id (th/create-profile* 2))
        team  (:id (th/create-team* 3 {:profile-id owner}))]
    (th/db-update! :profile {:default-team-id nil :default-project-id nil} {:id id})
    (db/delete! th/*system* :team-profile-rel {:profile-id id})
    (th/db-insert! :team-profile-rel {:team-id team :profile-id id})
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (params id)))))
      (t/is (nil? (get-profile id)))
      (t/is (some? (th/db-get :team {:id team})))
      (t/is (some? (th/db-get :team-profile-rel {:team-id team :profile-id owner}))))))

(t/deftest retry-keeps-one-child-and-one-parent-job
  (let [{:keys [id]} (th/create-profile* 1)]
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (let [parent (execute (params id))
            child  (:id (first (get-team-jobs)))]
        (t/is (waiting? parent))
        (t/is (waiting? (resume parent)))
        (t/is (= [(:id parent)] (mapv :id (th/db-query :job {:name "purge-profile"}))))
        (t/is (= [child] (mapv :id (get-team-jobs))))))))

(t/deftest restoring-the-profile-invalidates-the-waiting-parent-and-its-child
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (let [parent (execute (params id))]
        (t/is (waiting? parent))
        (th/db-update! :profile {:deleted-at nil} {:id id})
        (t/is (= {:deleted false} (:result (resume parent))))
        (t/is (= {:deleted false} (:result (execute-new-job "purge-team"))))
        (t/is (some? (get-profile id)))
        (t/is (some? (th/db-get :team {:id default-team-id})))))))

(t/deftest locked-team-causes-a-retry-without-admitting-work
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        parent  (atom nil)
        locked  (promise)
        release (promise)]
    (mark-profile id)
    (let [holder (future
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (db/exec-one! cfg ["SELECT id FROM team WHERE id = ? FOR UPDATE" default-team-id])
                                 (deliver locked true)
                                 (deref release 10000 ::timeout))))]
      (try
        (t/is (= true (deref locked 10000 ::timeout)))
        (with-redefs [cf/flags (flags)]
          (reset! parent (execute (params id)))
          (t/is (= "retry" (:status @parent)))
          (t/is (= 1 (:retry-num @parent)))
          (t/is (empty? (get-team-jobs))))
        (finally (deliver release true) (deref holder 10000 ::timeout))))
    (with-redefs [cf/flags (flags)]
      (let [row (resume @parent)]
        (t/is (= "retry" (:status row)))
        (t/is (= 1 (:retry-num row)))
        (t/is (nil? (:error row)))
        (t/is (= #{default-team-id} (get-team-job-ids)))))))

(t/deftest mixed-owned-teams-wait-for-exclusive-teams-then-complete-as-blocked
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other  (:id (th/create-profile* 2))
        shared (:id (th/create-team* 3 {:profile-id id}))]
    (th/db-insert! :team-profile-rel {:profile-id other :team-id shared})
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (let [profile-job (execute (params id))]
        (t/is (waiting? profile-job))
        (t/is (= #{default-team-id} (get-team-job-ids)))
        (let [team-job (execute-new-job "purge-team")]
          (t/is (waiting? team-job))
          (t/is (= {:deleted true} (:result (execute-new-job "purge-project"))))
          (t/is (= {:deleted true} (:result (resume team-job)))))
        (let [profile (resume profile-job)]
          (t/is (= "completed" (:status profile)))
          (t/is (= {:deleted false :blocked "owned-team-has-participants"} (:result profile))))
        (t/is (some? (get-profile id)))
        (t/is (some? (th/db-get :team-profile-rel {:team-id shared :profile-id other})))))))

(t/deftest formerly-eligible-team-is-revalidated-after-it-becomes-shared
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (let [parent (execute (params id))]
        (t/is (waiting? parent))
        (th/db-insert! :team-profile-rel {:profile-id other :team-id default-team-id})
        (t/is (= {:deleted false} (:result (execute-new-job "purge-team"))))
        (let [row (resume parent)]
          (t/is (= "completed" (:status row)))
          (t/is (= {:deleted false :blocked "owned-team-has-participants"} (:result row)))))
      (t/is (some? (get-profile id)))
      (t/is (some? (th/db-get :team {:id default-team-id}))))))

(t/deftest formerly-shared-team-becomes-eligible
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:profile-id other :team-id default-team-id})
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler)))
      (let [blocked (execute-new-job "purge-profile")]
        (t/is (= "completed" (:status blocked)))
        (t/is (= {:deleted false :blocked "owned-team-has-participants"} (:result blocked)))
        (db/delete! th/*system* :team-profile-rel {:profile-id other :team-id default-team-id})
        (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler)))
        (let [current (execute-new-job "purge-profile")]
          (t/is (waiting? current))
          (t/is (not= (:id blocked) (:id current)))))
      (t/is (= #{default-team-id} (get-team-job-ids)))
      (t/is (some? (get-profile id))))))

(t/deftest root-cron-readmits-a-profile-after-terminal-failure
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)]
    (mark-profile id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler)))
      (let [parent (execute-new-job "purge-profile")
            team   (execute-new-job "purge-team")]
        (t/is (waiting? parent))
        (t/is (waiting? team))
        (with-redefs [jobs/reschedule-with-write (fn [& _] (throw (ex-info "failed waiting" {})))]
          (dotimes [_ (:max-retries parent)]
            (t/is (= "retry" (:status (resume parent)))))
          (t/is (= "failed" (:status (resume parent)))))
        (t/is (nil? (:deleted-at (th/db-get :team {:id default-team-id}))))
        (t/is (nil? (:deleted-at (th/db-get :project {:id default-project-id}))))
        (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler)))
        (let [replacement (execute-new-job "purge-profile")]
          (t/is (waiting? replacement))
          (t/is (not= (:id parent) (:id replacement)))
          (t/is (= [(:id team)] (mapv :id (get-team-jobs))))
          (t/is (= {:deleted true} (:result (execute-new-job "purge-project"))))
          (t/is (= {:deleted true} (:result (resume team))))
          (t/is (= {:deleted true} (:result (resume replacement))))
          (t/is (nil? (get-profile id))))))))
