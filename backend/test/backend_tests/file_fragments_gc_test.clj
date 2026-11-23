;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-fragments-gc-test
  (:require
   [app.common.exceptions :as ex]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-change-refs :as refs]
   [app.features.file-changes :as fchanges]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.loggers.audit.consumers :as consumers]
   [app.loggers.audit.consumers.file-change :as file-change-consumer]
   [app.tasks.file-fragments-gc :as gc]
   [app.tasks.reconcile-file-fragments-gc :as pending]
   [app.util.blob :as blob]
   [app.worker :as wrk]
   [app.worker.cron :as cron]
   [app.worker.dispatcher :as dispatcher]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private submit-audit audit/submit)

(defn- fixture-file
  ([] (fixture-file 1))
  ([i]
   (let [profile (th/create-profile* i)
         file    (th/create-file* i {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})]
     (th/db-exec-one! ["UPDATE file SET modified_at = ? WHERE id = ?"
                       (ct/in-past "72h") (:id file)])
     file)))

(defn- fragment
  [file-id]
  (let [id (uuid/next)]
    (th/db-insert! :file-data {:file-id file-id :id id
                               :type "fragment" :backend "db"
                               :data (blob/encode {})})
    id))

(defn- marked?
  [file-id fragment-id]
  (some? (:deleted-at (th/db-exec-one!
                       ["SELECT deleted_at FROM file_data WHERE file_id = ? AND id = ?"
                        file-id fragment-id]))))

(defn- get-jobs
  [name]
  (th/db-exec! ["SELECT * FROM job WHERE name = ?" name]))

(defn- save-main
  [cfg file-id fragment-id]
  (db/exec-one! cfg
                ["UPDATE file_data SET data = ? WHERE file_id = ? AND id = ?"
                 (blob/encode {:components (th/fragment-pointer file-id fragment-id)})
                 file-id file-id]))

(defn- insert-snapshot
  [cfg {:keys [id revn]} snapshot-id fragment-id]
  (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" id])
  (db/insert! cfg :file-change {:id snapshot-id :file-id id
                                :kind fchanges/snapshot-kind
                                :revn revn :label "snapshot"
                                :deleted-at (ct/in-future "24h")})
  (db/insert! cfg :file-data {:file-id id :id snapshot-id
                              :type "snapshot" :backend "db"
                              :data (blob/encode {:components (th/fragment-pointer id fragment-id)})}))

(defn- run-gc
  [file-id]
  (th/run-task! :file-fragments-gc {:file-id file-id}))

(defn- execute-queued-job
  [job]
  (#'runner/execute-job (assoc th/*system*
                               ::runner/id "fragment-gc-test"
                               ::runner/queue (:queue job)
                               ::wrk/tenant (:tenant job))
                        job))

(defn- finish-queued-job
  [job]
  (let [{:keys [status result error]} (execute-queued-job job)]
    (when-not (= "completed" status)
      (throw (ex-info "queued job did not complete" {:status status} error)))
    (t/is (= 1 (jobs/complete th/*system* :job-id (:id job) :result result)))
    (let [completed (jobs/get-job th/*system* (:id job))]
      (t/is (= "completed" (:status completed)))
      (t/is (= result (:result completed)))
      completed)))

(defn- get-pending-fragment-gc
  []
  (let [jobs (th/db-query :job {:name "file-fragments-gc" :status "new"})]
    (t/is (= 1 (count jobs)))
    (first jobs)))

(defn- register-pending
  [file-id]
  (pending/register th/*system* file-id))

(defn- get-pending
  [file-id]
  (th/db-get :file-fragment-gc-pending {:file-id file-id}))

(defn- reconcile
  []
  (let [job-id (cron/submit-cron-job th/*system* {:id :reconcile-file-fragments-gc
                                                  :job :reconcile-file-fragments-gc})]
    (:result (finish-queued-job (th/db-get :job {:id job-id})))))

(defn- abort-on-expired-lease
  [job-id]
  (th/db-update! :job {:modified-at (ct/in-past "2h")} {:id job-id})
  (db/tx-run! (assoc th/*system*
                     ::dispatcher/timestamp (ct/now)
                     ::dispatcher/lease (ct/duration "1m")
                     ::wrk/tenant (cf/get :tenant))
              #'dispatcher/mark-orphan-jobs)
  (t/is (= "aborted" (:status (jobs/get-job th/*system* job-id)))))

(t/deftest an-expired-snapshot-releases-its-fragment-without-another-save
  (th/with-audit-config (conj cf/flags :feature-fdata-pointer-map
                              :file-snapshots-purged-audit :file-fragments-gc-reconciliation)
    [audit/submit submit-audit]
    (let [{:keys [id revn] :as file} (fixture-file)
          main-refs   (mapv :id (th/db-query :file-data {:file-id id :type "fragment"}))
          expired-ref (fragment id)
          kept-ref    (fragment id)
          expired     (uuid/next)
          kept        (uuid/next)
          kept-revn   (inc revn)
          expiry      (ct/in-past "1h")]
      (t/is (seq main-refs))
      (db/tx-run! th/*system* insert-snapshot file expired expired-ref)
      (th/db-update! :file {:revn kept-revn} {:id id})
      (db/tx-run! th/*system* insert-snapshot (assoc file :revn kept-revn) kept kept-ref)
      (db/run! th/*system* refs/index-change id expired)
      (db/run! th/*system* refs/index-change id kept)
      (th/db-update! :file-change {:deleted-at expiry} {:file-id id :id expired})
      (th/db-update! :file-data {:deleted-at expiry} {:file-id id :id expired})
      (th/run-task! :objects-gc)
      (t/is (nil? (th/db-get :file-change {:file-id id :id expired} {::db/remove-deleted false})))
      (t/is (some? (th/db-get :file-data {:file-id id :id expired-ref})))

      (consumers/run-pass th/*system* file-change-consumer/consumer)
      (let [{job-id :id :keys [scheduled-at]} (get-pending-fragment-gc)]
        (t/is (= 1 (jobs/claim th/*system* job-id scheduled-at)))
        (abort-on-expired-lease job-id))
      (t/is (some? (get-pending id)))
      (t/is (= {:scheduled 0} (reconcile)))
      (t/is (not (marked? id expired-ref)))

      (binding [ct/*clock* (ct/fixed-clock (:next-attempt-at (get-pending id)))]
        (t/is (= {:scheduled 1} (reconcile)))
        (let [result (:result (finish-queued-job (get-pending-fragment-gc)))]
          (t/is (= [:complete 1] ((juxt :status :marked) result))))
        (t/is (marked? id expired-ref))
        (t/is (nil? (get-pending id)))
        (th/run-task! :objects-gc))
      (t/is (nil? (th/db-get :file-data {:file-id id :id expired-ref} {::db/remove-deleted false})))
      (t/is (some? (th/db-get :file-data {:file-id id :id kept-ref})))
      (t/is (some? (th/db-get :file-data {:file-id id :id kept})))
      (t/is (every? #(th/db-get :file-data {:file-id id :id %}) main-refs)))))

(t/deftest reconciliation-recovers-exhausted-fragment-gc-without-a-save
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)
          orphan (fragment id)]
      (register-pending id)
      (t/is (= {:scheduled 1} (reconcile)))
      (let [job  (get-pending-fragment-gc)
            data (:data (th/db-get :file-data {:file-id id :id id}))]
        ;; Fail the attempt with real validation, then repair the input without a save.
        (th/db-update! :file-data {:data nil} {:file-id id :id id})
        (let [{:keys [status error]} (execute-queued-job (assoc job :max-retries 0))]
          (t/is (= "failed" status))
          (t/is (= 1 (jobs/fail th/*system* (:id job)
                                (select-keys (ex-data error) [:type :code :hint])))))
        (t/is (= "failed" (:status (jobs/get-job th/*system* (:id job)))))
        (th/db-update! :file-data {:data data} {:file-id id :id id})
        (t/is (= {:scheduled 0} (reconcile)))
        (t/is (not (marked? id orphan)))
        (binding [ct/*clock* (ct/fixed-clock (:next-attempt-at (get-pending id)))]
          (t/is (= {:scheduled 1} (reconcile)))
          (let [job (finish-queued-job (get-pending-fragment-gc))]
            (t/is (= :complete (get-in job [:result :status])))
            (t/is (= 1 (get-in job [:result :marked])))))
        (t/is (marked? id orphan))
        (t/is (nil? (get-pending id)))))))

(t/deftest reconciliation-keeps-a-save-job-deadline
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)
          deadline (ct/in-future "6h")
          job-id   (jobs/submit th/*system* {::jobs/name :file-fragments-gc
                                             ::jobs/params {:file-id id}
                                             ::jobs/label (str id)
                                             ::jobs/debounce true
                                             ::jobs/delay (ct/duration "6h")})
          original (:scheduled-at (jobs/get-job th/*system* job-id))]
      (register-pending id)
      (t/is (= {:scheduled 0} (reconcile)))
      (t/is (= [job-id] (mapv :id (get-jobs "file-fragments-gc"))))
      (t/is (= original (:scheduled-at (jobs/get-job th/*system* job-id))))
      (t/is (ct/is-before? (:next-attempt-at (get-pending id)) deadline)))))

(t/deftest reconciliation-does-not-pile-up-behind-a-live-job
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)]
      (register-pending id)
      (t/is (= {:scheduled 1} (reconcile)))
      (let [{job-id :id :keys [scheduled-at]} (get-pending-fragment-gc)]
        (th/db-update! :job {:status "scheduled"} {:id job-id})
        (binding [ct/*clock* (ct/fixed-clock (:next-attempt-at (get-pending id)))]
          (t/is (= {:scheduled 0} (reconcile))))
        (jobs/claim th/*system* job-id scheduled-at)
        (binding [ct/*clock* (ct/fixed-clock (:next-attempt-at (get-pending id)))]
          (t/is (= {:scheduled 0} (reconcile))))
        (t/is (= [job-id] (mapv :id (get-jobs "file-fragments-gc"))))))))

(t/deftest pending-work-survives-an-abort-even-after-the-handler-returns
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)]
      (register-pending id)
      (t/is (= {:scheduled 1} (reconcile)))
      (let [{job-id :id :as job} (get-pending-fragment-gc)
            {:keys [status result]} (execute-queued-job job)]
        (t/is (= "completed" status))
        (t/is (= :complete (:status result)))
        (abort-on-expired-lease job-id)
        (t/is (zero? (jobs/complete th/*system* :job-id job-id :result result)))
        (t/is (some? (get-pending id)))
        (binding [ct/*clock* (ct/fixed-clock (:next-attempt-at (get-pending id)))]
          (t/is (= {:scheduled 1} (reconcile)))
          (finish-queued-job (get-pending-fragment-gc)))
        (t/is (nil? (get-pending id)))))))

(t/deftest reconciliation-rolls-back-the-deadline-together-with-the-job
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)
          submit jobs/submit]
      (register-pending id)
      (let [before (get-pending id)]
        (with-redefs [jobs/submit (fn [cfg opts]
                                    (submit cfg opts)
                                    (throw (ex-info "could not finish scheduling" {})))]
          (t/is (thrown-with-msg? Exception #"could not finish scheduling"
                                  (th/run-task! :reconcile-file-fragments-gc))))
        (t/is (= before (get-pending id)))
        (t/is (empty? (get-jobs "file-fragments-gc")))
        (t/is (= {:scheduled 1} (reconcile)))))))

(t/deftest reconcile-only-a-bounded-batch-of-due-pending-files
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)
            ct/*clock* (ct/fixed-clock (ct/inst "2026-12-03T12:00:00Z"))]
    (let [{older :id} (fixture-file)
          {due :id}   (fixture-file 2)
          {later :id} (fixture-file 3)]
      (binding [ct/*clock* (ct/fixed-clock (ct/in-past "1m"))]
        (register-pending older))
      (register-pending due)
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future "1m"))]
        (register-pending later))
      (with-redefs [pending/batch-size 1]
        (t/is (= {:scheduled 1} (reconcile)))
        (t/is (= (str older) (:label (get-pending-fragment-gc))))
        (t/is (= {:scheduled 1} (reconcile)))
        (t/is (= #{(str older) (str due)} (into #{} (map :label) (get-jobs "file-fragments-gc"))))
        (t/is (= {:scheduled 0} (reconcile)))))))

(t/deftest reconciliation-and-marking-leave-pending-work-alone-with-pointer-maps-disabled
  (binding [cf/flags (-> cf/flags
                         (disj :feature-fdata-pointer-map)
                         (conj :file-fragments-gc-reconciliation))]
    (let [{:keys [id]} (fixture-file)
          orphan (fragment id)]
      (register-pending id)
      (let [before (get-pending id)]
        (t/is (= {:scheduled 0} (reconcile)))
        (t/is (empty? (get-jobs "file-fragments-gc")))
        (t/is (= {:status :disabled :file-id id :marked 0} (run-gc id)))
        (t/is (= before (get-pending id)))
        (t/is (not (marked? id orphan)))))))

(t/deftest pending-work-cascades-with-the-file-and-cannot-be-registered-again
  (let [{:keys [id]} (fixture-file)]
    (register-pending id)
    (t/is (some? (get-pending id)))
    (th/db-update! :file {:deleted-at (ct/in-past "1h") :deletion-state "trashed"} {:id id})
    (th/run-task! :objects-gc {:skip-delay true})
    (t/is (nil? (th/db-get :file {:id id} {::db/remove-deleted false})))
    (t/is (nil? (get-pending id)))
    (register-pending id)
    (t/is (nil? (get-pending id)))))

(t/deftest a-full-candidate-lot-does-not-confirm-even-if-it-marks-fewer-rows
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)
          orphan (fragment id)
          mark   (deref #'gc/mark-lot)]
      (fragment id)
      (register-pending id)
      (reconcile)
      (with-redefs [gc/max-fragment-candidates-per-run 2
                    gc/mark-lot (fn [cfg lot]
                                  (th/db-update! :file-data {:deleted-at (ct/now)}
                                                 {:file-id id :id orphan})
                                  (mark cfg lot))]
        (t/is (= {:status :complete :file-id id :marked 1}
                 (:result (finish-queued-job (get-pending-fragment-gc))))))
      (t/is (some? (get-pending id)))
      (t/is (empty? (th/db-query :job {:name "file-fragments-gc" :status "new"})))
      (binding [ct/*clock* (ct/fixed-clock (:next-attempt-at (get-pending id)))]
        (t/is (= {:scheduled 1} (reconcile)))
        (finish-queued-job (get-pending-fragment-gc)))
      (t/is (nil? (get-pending id))))))

(t/deftest a-signal-committed-while-reading-roots-survives-the-old-pass
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)
          orphan    (fragment id)
          read-main (deref #'gc/get-main-fragment-ids)
          entered   (promise)
          proceed   (promise)]
      (register-pending id)
      (reconcile)
      (let [initial (get-pending id)
            job     (get-pending-fragment-gc)]
        (with-redefs [gc/get-main-fragment-ids (fn [cfg main]
                                                 (deliver entered true)
                                                 (when-not (deref proceed 10000 nil)
                                                   (throw (ex-info "test did not release GC" {})))
                                                 (read-main cfg main))]
          (let [pass (future (finish-queued-job job))]
            (try
              (t/is (true? (deref entered 10000 nil)))
              (register-pending id)
              (finally (deliver proceed true)))
            (t/is (= (:generation initial)
                     (get-in (deref pass 10000 nil) [:result :pending-generation])))))
        (let [pending (get-pending id)]
          (t/is (marked? id orphan))
          (t/is (some? pending))
          (t/is (not= (:generation initial) (:generation pending)))
          (t/is (= (:next-attempt-at initial) (:next-attempt-at pending))))))))

(t/deftest a-late-completion-cannot-clear-work-registered-after-confirmation
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)
          ready   (promise)
          proceed (promise)]
      (register-pending id)
      (reconcile)
      (let [job        (get-pending-fragment-gc)
            generation (:generation (get-pending id))
            late       (future
                         (let [{:keys [result]} (execute-queued-job job)]
                           (deliver ready result)
                           (when-not (deref proceed 10000 nil)
                             (throw (ex-info "test did not release completion" {})))
                           (jobs/complete th/*system* :job-id (:id job) :result result)))]
        (try
          (t/is (= generation (:pending-generation (deref ready 10000 nil))))
          (let [job-id (jobs/submit th/*system* {::jobs/name :file-fragments-gc
                                                 ::jobs/params {:file-id id}})]
            (finish-queued-job (th/db-get :job {:id job-id})))
          (t/is (nil? (get-pending id)))
          (register-pending id)
          (t/is (not= generation (:generation (get-pending id))))
          (finally (deliver proceed true)))
        (t/is (= 1 (deref late 10000 nil)))
        (t/is (some? (get-pending id)))))))

(t/deftest a-busy-file-keeps-its-pending-check
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)
          orphan (fragment id)]
      (register-pending id)
      (reconcile)
      (let [job (get-pending-fragment-gc)]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" id])
                      (t/is (= {:status :busy :file-id id :marked 0}
                               (:result (finish-queued-job job)))))))
      (t/is (some? (get-pending id)))
      (t/is (not (marked? id orphan)))
      (t/is (empty? (th/db-query :job {:name "file-fragments-gc" :status "new"}))))))

(t/deftest a-recent-file-defers-its-pending-check-until-it-is-inactive
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)
          orphan   (fragment id)
          modified (ct/truncate (ct/now) :millisecond)
          deadline (ct/plus modified (cf/get-file-clean-delay))]
      (th/db-update! :file {:modified-at modified} {:id id})
      (register-pending id)
      (reconcile)
      (t/is (= {:status :recent :file-id id :marked 0}
               (:result (finish-queued-job (get-pending-fragment-gc)))))
      (t/is (= deadline (:next-attempt-at (get-pending id))))
      (t/is (not (marked? id orphan)))
      (t/is (empty? (th/db-query :job {:name "file-fragments-gc" :status "new"}))))))

(t/deftest pending-work-survives-missing-history-coverage-until-indexing-finishes
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id] :as file} (fixture-file)
          orphan      (fragment id)
          history-ref (fragment id)
          snapshot-id (uuid/next)]
      (db/tx-run! th/*system* insert-snapshot file snapshot-id history-ref)
      (register-pending id)
      (reconcile)
      (t/is (= {:status :waiting-for-index :file-id id :marked 0}
               (:result (finish-queued-job (get-pending-fragment-gc)))))
      (t/is (not (marked? id orphan)))
      (t/is (empty? (th/db-query :job {:name "file-fragments-gc" :status "new"})))
      (finish-queued-job (first (get-jobs "index-file-change-refs-scheduler")))
      (finish-queued-job (first (get-jobs "index-file-change-refs")))
      (binding [ct/*clock* (ct/fixed-clock (:next-attempt-at (get-pending id)))]
        (t/is (= {:scheduled 1} (reconcile)))
        (finish-queued-job (get-pending-fragment-gc)))
      (t/is (marked? id orphan))
      (t/is (not (marked? id history-ref)))
      (t/is (nil? (get-pending id))))))

(t/deftest a-save-job-still-reschedules-with-a-pending-check-when-reconciliation-is-off
  (binding [cf/flags (-> cf/flags
                         (disj :file-fragments-gc-reconciliation)
                         (conj :feature-fdata-pointer-map))
            ct/*clock* (ct/fixed-clock (ct/inst "2026-12-03T12:00:00Z"))]
    (let [{:keys [id] :as file} (fixture-file)
          snapshot-id (uuid/next)
          orphan      (fragment id)
          job-id      (jobs/submit th/*system* {::jobs/name :file-fragments-gc
                                                ::jobs/params {:file-id id}
                                                ::jobs/label (str id)
                                                ::jobs/debounce true})]
      (db/tx-run! th/*system* insert-snapshot file snapshot-id (fragment id))
      (register-pending id)
      (t/is (= {:scheduled 0} (reconcile)))
      (t/is (= {:status :waiting-for-index :file-id id :marked 0}
               (:result (finish-queued-job (th/db-get :job {:id job-id})))))
      (t/is (some? (get-pending id)))
      (when-let [next (get-pending-fragment-gc)]
        (t/is (= (ct/in-future "1m") (:scheduled-at next)))
        (finish-queued-job (first (get-jobs "index-file-change-refs-scheduler")))
        (finish-queued-job (first (get-jobs "index-file-change-refs")))
        (binding [ct/*clock* (ct/fixed-clock (:scheduled-at next))]
          (t/is (= :complete (get-in (finish-queued-job next) [:result :status])))))
      (t/is (marked? id orphan))
      (t/is (nil? (get-pending id))))))

(t/deftest a-file-in-trash-keeps-its-pending-check-after-a-gone-result
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :file-fragments-gc-reconciliation)]
    (let [{:keys [id]} (fixture-file)
          orphan (fragment id)]
      (register-pending id)
      (th/db-update! :file {:deleted-at (ct/in-future "1h") :deletion-state "trashed"} {:id id})
      (reconcile)
      (t/is (= {:status :gone :file-id id :marked 0}
               (:result (finish-queued-job (get-pending-fragment-gc)))))
      (t/is (not (marked? id orphan)))
      (t/is (= {:scheduled 0} (reconcile)))
      (th/db-update! :file {:deleted-at nil :deletion-state nil} {:id id})
      (binding [ct/*clock* (ct/fixed-clock (:next-attempt-at (get-pending id)))]
        (t/is (= {:scheduled 1} (reconcile)))
        (finish-queued-job (get-pending-fragment-gc)))
      (t/is (marked? id orphan))
      (t/is (nil? (get-pending id))))))

(t/deftest fragment-gc-result-is-validated-and-decoded
  (let [{file-id :id} (fixture-file)
        cfg    th/*system*
        job-id (jobs/submit cfg {::jobs/name :file-fragments-gc
                                 ::jobs/params {:file-id file-id}})]
    (jobs/claim cfg job-id (:scheduled-at (jobs/get-job cfg job-id)))
    (t/testing "a result without a marked count does not complete the job"
      (let [failure (ex/try! (jobs/complete cfg :job-id job-id
                                            :result {:status :complete :file-id file-id}))]
        (t/is (= :invalid-result (:code (ex-data failure))))
        (t/is (= "running" (:status (jobs/get-job cfg job-id))))))
    (t/testing "an invalid result does not complete the job"
      (let [failure (ex/try! (jobs/complete cfg :job-id job-id
                                            :result {:status :complete :file-id file-id :marked -1}))]
        (t/is (= :invalid-result (:code (ex-data failure))))
        (t/is (= "running" (:status (jobs/get-job cfg job-id))))))
    (t/testing "a stored result keeps its keyword status and UUID on read"
      (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
        (t/is (= 1 (jobs/complete cfg :job-id job-id :result (run-gc file-id))))
        (t/is (= {:status :complete :file-id file-id :marked 0}
                 (:result (jobs/get-job cfg job-id))))))))

(t/deftest marks-only-unreferenced-fragments-when-the-index-is-complete
  (let [{:keys [id] :as file} (fixture-file)
        main-ref    (fragment id)
        history-ref (fragment id)
        orphan      (fragment id)
        snapshot-id (uuid/next)]
    (save-main th/*system* id main-ref)
    (db/tx-run! th/*system* insert-snapshot file snapshot-id history-ref)
    (db/run! th/*system* refs/index-change id snapshot-id)
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (run-gc id)
      (run-gc id))
    (t/is (marked? id orphan))
    (t/is (not (marked? id main-ref)))
    (t/is (not (marked? id history-ref)))
    (t/is (empty? (get-jobs "file-fragments-gc")))))

(t/deftest a-live-file-without-a-live-main-fails-without-marking
  (let [{:keys [id]} (fixture-file)
        candidate   (fragment id)]
    (th/db-update! :file-data {:deleted-at (ct/now)} {:file-id id :id id})
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (let [failure (ex/try! (run-gc id))]
        (t/is (= {:type :internal :code :missing-main-file-data :file-id id}
                 (select-keys (ex-data failure) [:type :code :file-id])))))
    (t/is (not (marked? id candidate)))))

(t/deftest a-live-main-without-a-payload-fails-without-marking
  (let [{:keys [id]} (fixture-file)
        candidate   (fragment id)]
    (th/db-update! :file-data {:data nil} {:file-id id :id id})
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (let [failure (ex/try! (run-gc id))]
        (t/is (= {:type :internal :code :invalid-main-payload :file-id id}
                 (select-keys (ex-data failure) [:type :code :file-id])))))
    (t/is (not (marked? id candidate)))))

(t/deftest a-job-for-a-gone-file-returns-gone-without-rescheduling
  (let [file-id (uuid/next)]
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (t/is (= {:status :gone :file-id file-id :marked 0} (run-gc file-id))))
    (t/is (empty? (get-jobs "file-fragments-gc")))))

(t/deftest a-completed-full-preparation-schedules-another-run
  (let [{:keys [id]} (fixture-file)
        fragments   [(fragment id) (fragment id) (fragment id)]]
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [gc/max-fragment-candidates-per-run 2]
        (t/is (= {:status :complete :file-id id :marked 2} (run-gc id)))))
    (t/is (= 2 (count (filter #(marked? id %) fragments))))
    (t/is (= [(str id)] (mapv :label (get-jobs "file-fragments-gc"))))))

(t/deftest missing-refs-reschedule-fragment-gc-until-coverage-is-complete
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)
            ct/*clock* (ct/fixed-clock (ct/inst "2026-12-03T12:00:00Z"))]
    (let [{:keys [id] :as file} (fixture-file)
          main-refs   (mapv :id (th/db-query :file-data {:file-id id :type "fragment"}))
          orphan      (fragment id)
          history-ref (fragment id)
          snapshot-id (uuid/next)
          submit      {::jobs/name :file-fragments-gc
                       ::jobs/params {:file-id id}
                       ::jobs/label (str id)
                       ::jobs/dedupe true}]
      (t/is (seq main-refs))
      (db/tx-run! th/*system* insert-snapshot file snapshot-id history-ref)
      (jobs/submit th/*system* submit)

      (let [initial   (get-pending-fragment-gc)
            ;; Stay uncovered past the initial job's entire retry budget.
            successor (reduce (fn [job _]
                                (binding [ct/*clock* (ct/fixed-clock (:scheduled-at job))]
                                  (let [completed (finish-queued-job job)
                                        next      (get-pending-fragment-gc)]
                                    (t/is (= {:status :waiting-for-index :file-id id :marked 0}
                                             (:result completed)))
                                    (t/is (zero? (:retry-num completed)))
                                    (t/is (nil? (:error completed)))
                                    (t/is (not (marked? id orphan)))
                                    (t/is (not (marked? id history-ref)))
                                    (t/is (not= (:id job) (:id next)))
                                    (t/is (= (select-keys initial [:tenant :queue :name :label])
                                             (select-keys next [:tenant :queue :name :label])))
                                    (t/is (= {:file-id (str id)}
                                             (db/decode-json-pgobject (:params next))))
                                    (t/is (= (ct/in-future "1m") (:scheduled-at next)))
                                    next)))
                              initial
                              (range (+ 2 (:max-retries initial))))]
        (binding [ct/*clock* (ct/fixed-clock (ct/minus (:scheduled-at successor) (ct/duration "30s")))]
          (t/is (= 1 (count (get-jobs "index-file-change-refs-scheduler"))))
          (t/is (empty? (get-jobs "index-file-change-refs")))
          (t/is (= {:file-id id :scheduled 1}
                   (-> (get-jobs "index-file-change-refs-scheduler") first finish-queued-job :result)))
          (let [[index-job] (get-jobs "index-file-change-refs")]
            (t/is (= {:file-id id :change-id snapshot-id :indexed true}
                     (:result (finish-queued-job index-job)))))
          (t/is (empty? (refs/get-missing-change-ids th/*system* id 1)))
          (t/is (= (:id successor) (:id (get-pending-fragment-gc)))))
        (binding [ct/*clock* (ct/fixed-clock (:scheduled-at successor))]
          (t/is (= {:status :complete :file-id id :marked 1}
                   (:result (finish-queued-job successor)))))
        (t/is (empty? (th/db-query :job {:name "file-fragments-gc" :status "new"}))))

      (t/is (marked? id orphan))
      (t/is (not-any? #(marked? id %) main-refs))
      (t/is (not (marked? id history-ref))))))

(t/deftest waiting-for-index-keeps-the-deadline-of-pending-fragment-gc
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)
            ct/*clock* (ct/fixed-clock (ct/inst "2026-12-03T12:00:00Z"))]
    (let [{:keys [id] :as file} (fixture-file)
          submit    {::jobs/name :file-fragments-gc
                     ::jobs/params {:file-id id}
                     ::jobs/label (str id)}
          active-id (jobs/submit th/*system* (assoc submit ::jobs/dedupe true))]
      (db/tx-run! th/*system* insert-snapshot file (uuid/next) (fragment id))
      (th/db-update! :job {:status "scheduled"} {:id active-id})
      (let [pending-id (jobs/submit th/*system* (assoc submit ::jobs/debounce true ::jobs/delay (ct/duration "6h")))
            result     (:result (finish-queued-job (th/db-get :job {:id active-id})))
            pending    (get-pending-fragment-gc)]
        (t/is (= {:status :waiting-for-index :file-id id :marked 0} result))
        (t/is (= pending-id (:id pending)))
        (t/is (= (ct/in-future "6h") (:scheduled-at pending)))))))

(t/deftest a-fragment-gc-failure-still-uses-the-worker-retry-policy
  (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
    (let [{:keys [id]} (fixture-file)
          orphan (fragment id)
          job-id (jobs/submit th/*system* {::jobs/name :file-fragments-gc
                                           ::jobs/params {:file-id id}})]
      (th/db-update! :file-data {:data nil} {:file-id id :id id})
      (let [{:keys [status error]} (execute-queued-job (th/db-get :job {:id job-id}))]
        (t/is (= "retry" status))
        (t/is (= :invalid-main-payload (:code (ex-data error)))))
      (t/is (= 1 (count (get-jobs "file-fragments-gc"))))
      (t/is (not (marked? id orphan))))))

(t/deftest a-snapshot-committed-between-preparation-and-file-lock-invalidates-the-lot
  (let [{:keys [id] :as file} (fixture-file)
        main-ref    (fragment id)
        orphan      (fragment id)
        snapshot-id (uuid/next)
        prepare     (deref #'gc/prepare-lot)
        prepared    (promise)
        proceed     (promise)]
    (save-main th/*system* id main-ref)
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [gc/prepare-lot (fn [cfg file-id]
                                     (let [lot (prepare cfg file-id)]
                                       (deliver prepared lot)
                                       (when-not (deref proceed 10000 nil)
                                         (throw (ex-info "test did not release GC" {})))
                                       lot))]
        (let [run (atom nil)]
          (try
            (db/tx-run! th/*system*
                        (fn [cfg]
                          (insert-snapshot cfg file snapshot-id main-ref)
                          (reset! run (future (run-gc id)))
                          (t/is (contains? (set (:ids (deref prepared 10000 nil))) orphan))))
            (finally (deliver proceed true)))
          (t/is (= :stale (:status (deref @run 10000 nil)))))))
    (t/is (not (marked? id orphan)))
    (t/is (= 1 (count (get-jobs "file-fragments-gc"))))))

(t/deftest a-snapshot-committed-after-the-coverage-check-invalidates-the-lot
  (let [{:keys [id] :as file} (fixture-file)
        candidate             (fragment id)
        snapshot-id           (uuid/next)
        get-main-fragment-ids (deref #'gc/get-main-fragment-ids)]
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [gc/get-main-fragment-ids (fn [cfg main]
                                               (db/tx-run! th/*system* insert-snapshot file snapshot-id candidate)
                                               (get-main-fragment-ids cfg main))]
        (t/is (= :stale (:status (run-gc id))))))
    (t/is (not (marked? id candidate)))
    (t/is (= 1 (count (get-jobs "file-fragments-gc"))))))

(t/deftest changing-the-main-payload-without-changing-revn-invalidates-the-lot
  (let [{:keys [id]} (fixture-file)
        orphan       (fragment id)
        prepare      (deref #'gc/prepare-lot)]
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [gc/prepare-lot (fn [cfg file-id]
                                     (let [lot (prepare cfg file-id)]
                                       (db/tx-run! (db/own-transaction cfg)
                                                   (fn [cfg]
                                                     (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" id])
                                                     (save-main cfg id orphan)))
                                       lot))]
        (t/is (= :stale (:status (run-gc id))))))
    (t/is (not (marked? id orphan)))))

(t/deftest each-lot-revalidates-before-marking
  (let [{:keys [id] :as file} (fixture-file)
        main-ref (fragment id)
        snapshot (uuid/next)
        mark     (deref #'gc/mark-lot)
        lots     (atom 0)]
    (save-main th/*system* id main-ref)
    (fragment id)
    (fragment id)
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [gc/max-fragments-per-marking-transaction 1
                    gc/mark-lot (fn [cfg lot]
                                  (let [result (mark cfg lot)]
                                    (when (= 1 (swap! lots inc))
                                      (insert-snapshot cfg file snapshot main-ref))
                                    result))]
        (t/is (= {:status :stale :file-id id :marked 1} (run-gc id)))))
    (t/is (= 2 @lots))
    (t/is (= 1 (:total (th/db-exec-one!
                        ["SELECT COUNT(*) AS total FROM file_data
                          WHERE file_id = ? AND type = 'fragment' AND deleted_at IS NOT NULL" id]))))
    (t/is (= 1 (count (get-jobs "file-fragments-gc"))))))

(t/deftest a-recent-save-defers-fragment-marking
  (let [{:keys [id]} (fixture-file)
        orphan (fragment id)]
    (th/db-exec-one! ["UPDATE file SET modified_at = ? WHERE id = ?" (ct/now) id])
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (t/is (= {:status :recent :file-id id :marked 0} (run-gc id))))
    (t/is (not (marked? id orphan)))
    (t/is (ct/is-after? (:scheduled-at (first (get-jobs "file-fragments-gc")))
                        (ct/in-future "47h")))))

(t/deftest queued-fragment-gc-skips-preparation-without-pointer-maps
  (let [{:keys [id]} (fixture-file)
        orphan (fragment id)]
    (jobs/submit th/*system* {::jobs/name :file-fragments-gc
                              ::jobs/params {:file-id id}})
    (binding [cf/flags (disj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [gc/prepare-lot (fn [& _] (throw (ex-info "disabled job prepared a lot" {})))]
        (t/is (= {:status :disabled :file-id id :marked 0} (run-gc id)))))
    (t/is (not (marked? id orphan)))))

(t/deftest pointer-maps-enable-fragment-marking-with-pending-offload
  (let [{:keys [id]} (fixture-file)
        orphan (fragment id)]
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map :tiered-file-data-storage)]
      (jobs/submit th/*system* {::jobs/name :offload-file-data
                                ::jobs/params {:file-id id}})
      (t/is (= {:status :complete :file-id id :marked 1}
               (th/run-task! :file-fragments-gc {:file-id id}))))
    (t/is (marked? id orphan))))
