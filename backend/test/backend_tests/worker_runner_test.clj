;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.worker-runner-test
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.metrics :as mtx]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [app.worker :as wrk]
   [app.worker.reconciler]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.test :as t]
   [integrant.core :as ig]
   [promesa.exec :as px]
   [promesa.exec.csp :as sp])
  (:import
   io.prometheus.client.CollectorRegistry
   java.io.InputStream
   java.sql.SQLException
   java.util.Arrays
   java.util.concurrent.Executors
   java.util.concurrent.TimeUnit))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(def ^:private schema:params
  [:map [:kind :keyword] [:id ::sm/uuid]])

(defn- make-cfg
  [handler]
  {::db/pool th/*pool*
   ::mtx/metrics (::mtx/metrics th/*system*)
   ::mbus/msgbus (::mbus/msgbus th/*system*)
   ::jobs/defs {:echo {::jobs/name :echo
                       ::jobs/handler handler
                       ::jobs/schema schema:params
                       ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
                       ::jobs/validator (sm/validator schema:params)}}})

(defn- replayable
  [cfg]
  (assoc-in cfg [::jobs/defs :echo ::jobs/replay-safe] true))

(defn- get-scope
  []
  {:tenant (cf/get :tenant) :queue :application})

(defn- submit
  [cfg options]
  (jobs/submit cfg (merge {::jobs/name :echo
                           ::jobs/queue :application
                           ::jobs/params {:kind :test :id (uuid/next)}}
                          options)))

(defn- run-one
  [cfg]
  (when-let [job (jobs/claim cfg (get-scope))]
    (#'runner/run-job cfg job)
    true))

(defn- get-events
  [id]
  (mapv :kind (db/exec! th/*system*
                        ["SELECT kind FROM job_event WHERE job_id = ? ORDER BY id" id])))

(def ^:private wait-ms 15000)

(defn- await-value
  [signal]
  (let [result (deref signal wait-ms ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "timed out waiting for the worker signal" {})))
    result))

(defn- await-condition
  [description check]
  (let [deadline (+ (System/nanoTime) (* 1000000 wait-ms))]
    (loop []
      (or (check)
          (if (< (System/nanoTime) deadline)
            (do (Thread/sleep 20)
                (recur))
            (throw (ex-info "timed out waiting for worker state" {:expected description})))))))

(defn- await-status
  [cfg id status]
  (await-condition [id status]
                   (fn []
                     (let [job (jobs/get-job cfg id)]
                       (when (= status (:status job))
                         job)))))

(defn- with-component
  [key cfg f]
  (let [system    (ig/init {key (assoc cfg ::wrk/tenant (cf/get :tenant))})
        component (get system key)
        threads   (if (vector? component) component [component])]
    (try
      (f)
      (finally
        (ig/halt! system)
        (doseq [^Thread thread threads]
          (.join thread wait-ms)
          (t/is (not (.isAlive thread)) "the component stopped before test teardown"))))))

(defn- with-runner
  [cfg queue parallelism f]
  (let [cfg    (merge {::wrk/executor (::wrk/executor th/*system*)}
                      cfg
                      {::wrk/tenant (cf/get :tenant)
                       ::wrk/queues {queue parallelism}})
        system (ig/init {::wrk/runners cfg})]
    (try
      (f)
      (finally
        (ig/halt! system)))))

(defn- with-reconciler
  [cfg f]
  (with-component ::wrk/reconciler cfg f))

(t/deftest end-event-assertion-does-not-stop-the-reconciler
  (let [cfg     (make-cfg (fn [_ params] params))
        bad     (submit cfg {})
        good    (submit cfg {})
        entered (promise)
        insert  @#'jobs/insert-event]
    (t/is (= bad (:id (jobs/claim cfg (get-scope)))))
    (t/is (= good (:id (jobs/claim cfg (get-scope)))))
    (th/db-update! :job {:lease-until (ct/in-past "2m")} {:id bad})
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id good})
    (with-redefs [jobs/insert-event
                  (fn [tx id kind payload]
                    (when (and (= bad id) (= "end" kind))
                      (deliver entered true)
                      (throw (AssertionError. "end event failed")))
                    (insert tx id kind payload))]
      (with-reconciler cfg
        (fn []
          (t/is (true? (await-value entered)))
          (await-status cfg good "aborted")
          (t/is (= "running" (:status (jobs/get-job cfg bad))))
          (t/is (= ["start"] (get-events bad))))))
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (t/is (= "aborted" (:status (jobs/get-job cfg bad))))
    (t/is (= ["start" "end"] (get-events bad) (get-events good)))))

(defn- expire-attempt
  [cfg id]
  (db/exec-one! cfg ["UPDATE job SET lease_until = clock_timestamp() - interval '1 second'
                      WHERE id = ? AND status = 'running'" id]))

(defn- await-message
  [channel]
  (let [[value port] (sp/alts! [channel (sp/timeout-chan wait-ms)])]
    (when-not (identical? channel port)
      (throw (ex-info "timed out waiting for the job notification" {})))
    value))

(defn- with-job-notifications
  [{:keys [::mbus/msgbus]} profile-id id f]
  (let [events    (sp/chan :buf 32 :xf (filter #(and (= :job-event (:type %))
                                                     (= id (:job-id %)))))
        confirmed (sp/chan :buf 1)]
    (try
      (mbus/subscribe-confirmed msgbus profile-id events confirmed)
      (when-not (true? (await-message confirmed))
        (throw (ex-info "could not subscribe to job notifications" {:job-id id})))
      (f events)
      (finally
        (sp/close! events)
        (sp/close! confirmed)
        (mbus/purge! msgbus [events])))))

(defn- check-notifications
  [cfg id channel]
  (let [events (db/exec! cfg ["SELECT id AS event_id, kind, payload
                                FROM job_event WHERE job_id = ? ORDER BY id" id])
        decode (fn [{:keys [kind] :as event}]
                 (update event :payload (if (= "progress" kind)
                                          jobs/decode-progress
                                          db/decode-json-pgobject)))]
    ;; The bus does not order publications across transactions.
    (t/is (= (into #{} (map decode) events)
             (into #{} (repeatedly (count events)
                                   #(select-keys (await-message channel) [:event-id :kind :payload])))))))

(defn- get-metric
  [cfg name labels values]
  (let [^CollectorRegistry registry (mtx/get-registry (::mtx/metrics cfg))]
    (or (.getSampleValue registry name (into-array String labels) (into-array String values))
        0.0)))

(defn- get-reconciliation-count
  [cfg job-name reason]
  (get-metric cfg "penpot_jobs_reconciled_total" ["name" "reason"] [job-name reason]))

(defn- get-terminal-count
  [cfg job-name outcome]
  (get-metric cfg "penpot_jobs_total_ms_count" ["name" "outcome"] [job-name outcome]))

(defn- check-metric-increment
  [before get-count]
  (t/is (= (inc before)
           (await-condition :metric
                            #(let [n (get-count)]
                               (when (> n before) n))))))

(defn- check-unknown-attempt
  [cfg id]
  (let [row (await-status cfg id "aborted")]
    (t/is (nil? (:result row)))
    (t/is (nil? (:lease-until row)))
    (t/is (= :attempt-result-unknown (:code (jobs/decode-job-error (:error row)))))
    (t/is (= ["start" "end"] (get-events id)))))

(t/deftest runner-executes-with-typed-params-and-no-valkey-client
  (let [received (promise)
        cfg      (make-cfg (fn [context params]
                             (deliver received [context params])
                             {:ok true}))
        params   {:kind :test :id (uuid/next)}
        id       (submit cfg {::jobs/params params ::jobs/label "runner-label"})]
    (run-one cfg)
    (t/is (= [{:id id :label "runner-label" :name "echo" :profile-id nil :resource-id nil} params]
             (deref received 0 nil)))
    (t/is (= {:ok true} (:result (jobs/get-job cfg id))))
    (t/is (= ["start" "end"] (get-events id)))))

(t/deftest runner-does-not-retry-a-failure-without-replay-permission
  (let [handler (fn [_ _] (throw (ex-info "uncertain" {:code :uncertain})))
        cfg     (make-cfg handler)
        id      (submit cfg {})]
    (run-one cfg)
    (let [row (jobs/get-job cfg id)]
      (t/is (= "failed" (:status row)))
      (t/is (= 0 (:retry-num row)))
      (t/is (= :uncertain (:code (jobs/decode-job-error (:error row)))))
      (t/is (= ["start" "end"] (get-events id))))))

(t/deftest runner-retries-real-failures-within-the-budget-but-does-not-count-waiting
  (let [calls   (atom 0)
        handler (fn [_ _]
                  (if (= 2 (swap! calls inc))
                    (jobs/reschedule (ct/duration "30s") :waiting-children)
                    (throw (ex-info "temporary failure" {:code :temporary}))))
        cfg     (make-cfg handler)
        id      (submit (replayable cfg) {::jobs/max-retries 1})
        advance #(db/exec-one! cfg ["UPDATE job SET scheduled_at = now() - interval '1 second' WHERE id = ?" id])]
    (run-one cfg)
    (let [row (jobs/get-job cfg id)]
      (t/is (= "retry" (:status row)))
      (t/is (= 1 (:retry-num row)))
      (t/is (= :temporary (:code (jobs/decode-job-error (:error row)))))
      (t/is (= ["start" "retry"] (get-events id))))
    (advance)
    (run-one cfg)
    (let [row (jobs/get-job cfg id)]
      (t/is (= "retry" (:status row)))
      (t/is (= 1 (:retry-num row)))
      (t/is (nil? (:error row)))
      (t/is (= ["start" "retry" "start" "retry"] (get-events id))))
    (advance)
    (run-one cfg)
    (let [row (jobs/get-job cfg id)]
      (t/is (= "failed" (:status row)))
      (t/is (= 3 (:attempt-no row)))
      (t/is (= 1 (:retry-num row)))
      (t/is (= :temporary (:code (jobs/decode-job-error (:error row)))))
      (t/is (= ["start" "retry" "start" "retry" "start" "end"] (get-events id))))))

(t/deftest runner-reschedules-after-the-handler-commits-children
  (let [base-cfg (make-cfg nil)
        handler  (fn [_ {:keys [kind]}]
                   (if (= kind :child)
                     {:child true}
                     (db/tx-run! base-cfg
                                 (fn [tx-cfg]
                                   (submit tx-cfg {::jobs/params {:kind :child :id (uuid/next)}})
                                   (t/is (nil? (jobs/claim base-cfg (get-scope))))
                                   (jobs/reschedule (ct/duration "30s") :waiting-children)))))
        cfg      (assoc-in base-cfg [::jobs/defs :echo ::jobs/handler] handler)
        id       (submit (replayable cfg) {::jobs/priority 200})
        attempt  (jobs/claim cfg (get-scope))
        terminal (get-terminal-count cfg "echo" "completed")]
    (#'runner/run-job cfg attempt)
    (let [row (jobs/get-job cfg id)]
      (t/is (= "retry" (:status row)))
      (t/is (nil? (:result row)))
      (t/is (= ["start" "retry"] (get-events id)))
      (t/is (= terminal (get-terminal-count cfg "echo" "completed"))))
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (t/is (= ["start" "retry"] (get-events id)))
    (let [child (jobs/claim cfg (get-scope))]
      (t/is (some? child))
      (t/is (not= id (:id child)))
      (#'runner/run-job cfg child)
      (t/is (= {:child true} (:result (jobs/get-job cfg (:id child))))))
    (t/is (nil? (jobs/claim cfg (get-scope))))
    (db/exec-one! cfg ["UPDATE job SET scheduled_at = now() - interval '1 second' WHERE id = ?" id])
    (let [reclaimed (jobs/claim cfg (get-scope))]
      (t/is (= id (:id reclaimed)))
      (t/is (= 2 (:attempt-no reclaimed)))
      (t/is (not= (:attempt-token attempt) (:attempt-token reclaimed))))))

(t/deftest runner-ignores-a-late-handler-failure-after-a-new-attempt-starts
  (let [started  (promise)
        release  (promise)
        handler  (fn [_ _]
                   (deliver started true)
                   (await-value release)
                   (throw (ex-info "failure after lease recovery" {:code :late-failure})))
        cfg      (make-cfg handler)
        id       (submit (replayable cfg) {::jobs/max-retries 0})
        terminal (get-terminal-count cfg "echo" "failed")
        old-pass (future (run-one cfg))]
    (try
      (await-value started)
      (db/exec-one! cfg ["UPDATE job SET lease_until = clock_timestamp() WHERE id = ?" id])
      (jobs/reconcile-expired cfg (cf/get :tenant))
      (db/exec-one! cfg ["UPDATE job SET scheduled_at = now() - interval '1 second' WHERE id = ?" id])
      (let [reclaimed (jobs/claim cfg (get-scope))]
        (t/is (= id (:id reclaimed)))
        (t/is (= 2 (:attempt-no reclaimed)))
        (deliver release true)
        (t/is (true? (await-value old-pass)))
        (t/is (= (select-keys reclaimed [:status :attempt-token :lease-until])
                 (select-keys (db/get* cfg :job {:id id}) [:status :attempt-token :lease-until])))
        (t/is (= ["start" "retry" "start"] (get-events id)))
        (t/is (= terminal (get-terminal-count cfg "echo" "failed"))))
      (finally
        (deliver release true)
        (await-value old-pass)))))

(t/deftest runner-does-not-reschedule-an-export-on-a-legacy-retry-request
  (let [handler (fn [_ _]
                  (throw (ex-info "job owner is busy"
                                  {:type ::wrk/retry :strategy ::wrk/noop :code :job-owner-busy})))
        cfg     (let [cfg (make-cfg handler)]
                  (assoc-in cfg [::jobs/defs :export-binfile]
                            (assoc (get-in cfg [::jobs/defs :echo]) ::jobs/name :export-binfile)))
        id      (submit cfg {::jobs/name :export-binfile ::jobs/max-retries 0})]
    (run-one cfg)
    (let [row (jobs/get-job cfg id)]
      (t/is (= "failed" (:status row)))
      (t/is (= 0 (:retry-num row)))
      (t/is (false? (:replay-safe row)))
      (t/is (= 1 (:attempt-no row)))
      (t/is (= ["start" "end"] (get-events id))))))

(defn- with-first-read-failure
  [claim cause on-pause run]
  (let [check      jobs/check-active
        first-read (atom true)]
    (with-redefs [jobs/check-active
                  (fn [cfg id]
                    (t/is (= (:id claim) id jobs/*job-id*))
                    (t/is (= (:attempt-token claim) jobs/*attempt-token*))
                    (if (compare-and-set! first-read true false)
                      (throw cause)
                      (check cfg id)))
                  px/sleep (fn [delay]
                             (t/is (= (ct/duration "1s") delay))
                             (on-pause))]
      (run))))

(defn- check-recovered-read
  [state]
  (let [calls  (atom 0)
        pauses (atom 0)
        cfg    (make-cfg (fn [_ _] (swap! calls inc) {:ok true}))
        id     (submit cfg {})
        claim  (jobs/claim cfg (get-scope))]
    (with-first-read-failure claim (SQLException. "read failed" ^String state)
      #(swap! pauses inc)
      #(#'runner/run-job cfg claim))
    (t/is (= 1 @pauses @calls))
    (t/is (= "completed" (:status (jobs/get-job cfg id))))
    (t/is (= ["start" "end"] (get-events id)))))

(t/deftest runner-rechecks-after-a-serialization-failure
  (check-recovered-read "40001"))

(t/deftest runner-rechecks-after-a-deadlock
  (check-recovered-read "40P01"))

(defn- check-interrupted-read
  [on-pause status events]
  (let [calls (atom 0)
        cfg   (make-cfg (fn [_ _] (swap! calls inc) {:ok true}))
        id    (submit cfg {})
        claim (jobs/claim cfg (get-scope))]
    (t/is (thrown? InterruptedException
                   (with-first-read-failure claim (SQLException. "lost connection" "08006")
                     #(on-pause cfg id)
                     #(#'runner/run-job cfg claim))))
    (t/is (zero? @calls))
    (t/is (= {:status status :result nil :retry-num 0 :attempt-no 1}
             (select-keys (jobs/get-job cfg id) [:status :result :retry-num :attempt-no])))
    (t/is (= events (get-events id)))))

(t/deftest cancellation-during-read-backoff-prevents-execution
  (check-interrupted-read jobs/cancel "cancelled" ["start" "end"]))

(t/deftest lease-expiry-during-read-backoff-prevents-execution
  (check-interrupted-read expire-attempt "running" ["start"]))

(t/deftest token-replacement-during-read-backoff-prevents-execution
  (check-interrupted-read (fn [cfg id] (db/update! cfg :job {:attempt-token (uuid/next)} {:id id}))
                          "running" ["start"]))

(t/deftest interruption-during-read-backoff-prevents-execution
  (check-interrupted-read (fn [_ _] (throw (InterruptedException.))) "running" ["start"]))

(t/deftest wrapped-interruption-during-initial-read-skips-backoff
  (let [cfg   (make-cfg (fn [_ _] (t/is false "handler started")))
        id    (submit cfg {})
        claim (jobs/claim cfg (get-scope))
        cause (SQLException. "checkout interrupted" "08006" (InterruptedException.))]
    (t/is (thrown? InterruptedException
                   (with-first-read-failure claim cause
                     #(t/is false "retried an interrupted checkout")
                     #(#'runner/run-job cfg claim))))
    (t/is (= ["start"] (get-events id)))))

(t/deftest permanent-initial-read-error-fails-the-attempt
  (let [cfg   (make-cfg (fn [_ _] (t/is false "handler started")))
        id    (submit cfg {})
        claim (jobs/claim cfg (get-scope))]
    (with-first-read-failure claim (SQLException. "permission denied" "42501")
      #(t/is false "retried a permanent failure")
      #(#'runner/run-job cfg claim))
    (t/is (= "failed" (:status (jobs/get-job cfg id))))
    (t/is (= ["start" "end"] (get-events id)))))

(t/deftest connection-loss-inside-the-handler-is-not-a-read-retry
  (let [calls (atom 0)
        cfg   (make-cfg (fn [_ _]
                          (when (= 1 (swap! calls inc))
                            (throw (SQLException. "lost connection" "08006")))
                          {:ok true}))
        id    (submit cfg {})]
    (run-one cfg)
    (t/is (= 1 @calls))
    (t/is (= "failed" (:status (jobs/get-job cfg id))))
    (t/is (= ["start" "end"] (get-events id)))))

(t/deftest nil-is-a-successful-handler-result
  (let [cfg (make-cfg (constantly nil))
        id  (submit cfg {})]
    (run-one cfg)
    (t/is (= ["completed" nil] ((juxt :status :result) (jobs/get-job cfg id))))
    (t/is (= ["start" "end"] (get-events id)))))

(t/deftest resource-publication-preserves-an-ordinary-result-map
  (let [resource (:id (th/db-insert! :storage-object {:id (uuid/next) :backend "test"}))
        result   {:reschedule 30 :reason "waiting-children"}
        cfg      (make-cfg (constantly {:resource-id resource :result result}))
        id       (submit cfg {})]
    (run-one cfg)
    (t/is (= ["completed" resource result] ((juxt :status :resource-id :result) (jobs/get-job cfg id))))
    (t/is (= ["start" "end"] (get-events id)))))

(t/deftest lost-completion-reply-retries-only-the-write
  (let [calls    (atom 0)
        writes   (atom [])
        cfg      (make-cfg (fn [_ _] (swap! calls inc) {:ok true}))
        id       (submit cfg {})
        complete jobs/complete]
    (with-redefs [jobs/complete (fn [& args]
                                  (let [rows (apply complete args)]
                                    (when (= [1] (swap! writes conj rows))
                                      (throw (SQLException. "reply lost after commit" "08006")))
                                    rows))]
      (run-one cfg))
    (t/is (= [1 0] @writes))
    (t/is (= 1 @calls))
    (t/is (= {:status "completed" :attempt-no 1 :retry-num 0}
             (select-keys (jobs/get-job cfg id) [:status :attempt-no :retry-num])))
    (t/is (= ["start" "end"] (get-events id)))))

(defn- check-lost-wait-reply
  [safe status event]
  (let [calls  (atom 0)
        writes (atom [])
        cfg    (replayable (make-cfg (fn [_ _]
                                       (swap! calls inc)
                                       (jobs/reschedule (ct/duration "30s") :waiting-children))))
        id     (submit (assoc-in cfg [::jobs/defs :echo ::jobs/replay-safe] safe) {})
        write  jobs/reschedule-job]
    (with-redefs [jobs/reschedule-job
                  (fn [& args]
                    (let [rows (apply write args)]
                      (when (= [1] (swap! writes conj rows))
                        (throw (SQLException. "reply lost after commit" "08006")))
                      rows))]
      (run-one cfg))
    (t/is (= [1 0] @writes))
    (t/is (= 1 @calls))
    (let [row (jobs/get-job cfg id)]
      (t/is (= [status 1 0] ((juxt :status :attempt-no :retry-num) row)))
      (when-not safe
        (t/is (= :job-not-replay-safe (:code (jobs/decode-job-error (:error row)))))))
    (t/is (= ["start" event] (get-events id)))))

(t/deftest lost-wait-reply-retries-only-the-write
  (check-lost-wait-reply true "retry" "retry"))

(t/deftest historical-non-replayable-wait-fails-once-despite-lost-reply
  (check-lost-wait-reply false "failed" "end"))

(t/deftest runner-skips-work-when-the-confirmed-attempt-was-revoked
  (let [cfg (make-cfg (fn [_ _] (t/is false "stale handler started")))
        id  (submit (replayable cfg) {::jobs/max-retries 1})
        job (jobs/claim cfg (get-scope))]
    (t/is (= 1 (jobs/cancel cfg id)))
    (t/is (thrown? InterruptedException (#'runner/run-job cfg job)))
    (t/is (not (.isInterrupted (Thread/currentThread))))
    (t/is (= {:status "cancelled" :retry-num 0}
             (select-keys (jobs/get-job cfg id) [:status :retry-num])))
    (t/is (= ["start" "end"] (get-events id)))))

(t/deftest runner-does-not-adopt-a-result-after-an-attempt-expires
  (let [handler (fn [{:keys [id]} _]
                  (db/exec-one! th/*system*
                                ["UPDATE job SET lease_until = now() - interval '1 second'
                                  WHERE id = ?" id])
                  {:ok true})
        cfg     (make-cfg handler)
        id      (submit cfg {})]
    (run-one cfg)
    (let [row (jobs/get-job cfg id)]
      (t/is (= "running" (:status row)))
      (t/is (nil? (:result row)))
      (t/is (= ["start"] (get-events id))))
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (t/is (= "aborted" (:status (jobs/get-job cfg id))))))

(t/deftest runner-does-not-burn-retries-on-invalid-stored-params
  (let [cfg (make-cfg (fn [_ _] (throw (AssertionError. "handler should not run"))))
        id  (submit (replayable cfg) {})]
    (db/exec-one! cfg ["UPDATE job SET params = '{}' WHERE id = ?" id])
    (run-one cfg)
    (let [row (jobs/get-job cfg id)]
      (t/is (= "failed" (:status row)))
      (t/is (= :data-validation (:code (jobs/decode-job-error (:error row)))))
      (t/is (zero? (:retry-num row))))))

(t/deftest runner-does-not-replay-a-retry-after-the-next-claim
  (let [calls        (atom 0)
        writes       (atom [])
        next-attempt (atom nil)
        cfg          (make-cfg (fn [_ _]
                                 (swap! calls inc)
                                 (throw (ex-info "transient failure" {}))))
        id           (submit (replayable cfg) {})
        retry-count  #(get-metric cfg "penpot_jobs_retries_total"
                                  ["name" "reason"] ["echo" "backoff"])
        before       (retry-count)
        retry-job    jobs/retry-job]
    (with-redefs [jobs/retry-job
                  (fn [& args]
                    (let [rows (apply retry-job args)]
                      (when (= [1] (swap! writes conj rows))
                        ;; Lose the reply after the commit and the next claim.
                        (th/db-update! :job {:scheduled-at (ct/in-past "1m")} {:id id})
                        (reset! next-attempt (jobs/claim cfg (get-scope)))
                        (throw (SQLException. "connection lost after commit" "08006")))
                      rows))]
      (run-one cfg))
    (let [row  (th/db-get :job {:id id})
          keys [:status :attempt-no :attempt-token :lease-until :retry-num :scheduled-at]]
      (t/is (= id (:id @next-attempt)))
      (t/is (= "running" (:status row)))
      (t/is (= 2 (:attempt-no row)))
      (t/is (= (select-keys @next-attempt keys) (select-keys row keys))))
    (t/is (= [1 0] @writes))
    (t/is (= 1 @calls))
    (t/is (= ["start" "retry" "start"] (get-events id)))
    (t/is (= (inc before) (retry-count)))))

(t/deftest runner-completes-a-paused-file-gc-scheduler-without-retry
  (let [cfg (assoc (make-cfg nil) ::jobs/defs (jobs/get-defs th/*system*))
        id  (jobs/submit cfg {::jobs/name :file-gc-scheduler
                              ::jobs/queue :application
                              ::jobs/params {:min-age "1h"}})]
    (run-one cfg)
    (let [{:keys [status retry-num result error]} (jobs/get-job cfg id)]
      (t/is (= "completed" status))
      (t/is (zero? retry-num))
      (t/is (nil? result))
      (t/is (nil? error)))))

(t/deftest runner-completes-a-paused-file-gc-job-without-retry
  (let [cfg (assoc (make-cfg nil) ::jobs/defs (jobs/get-defs th/*system*))
        id  (jobs/submit cfg {::jobs/name :file-gc
                              ::jobs/queue :application
                              ::jobs/params {:file-id (uuid/next) :revn 0}})]
    (run-one cfg)
    (let [{:keys [status retry-num result error]} (jobs/get-job cfg id)]
      (t/is (= "completed" status))
      (t/is (zero? retry-num))
      (t/is (nil? result))
      (t/is (nil? error)))))

(t/deftest runner-does-not-claim-a-future-job
  (let [cfg (make-cfg (fn [_ _] (throw (AssertionError. "future job should not run"))))
        id  (submit cfg {::jobs/delay (ct/duration "1h")})]
    (run-one cfg)
    (t/is (= "new" (:status (jobs/get-job cfg id))))
    (t/is (empty? (get-events id)))))

(t/deftest runner-fails-an-assertion-and-keeps-the-same-slot
  (let [calls     (atom [])
        cfg       (make-cfg (fn [{:keys [id]} {:keys [kind]}]
                              (swap! calls conj id)
                              (when (= kind :assert)
                                (throw (AssertionError. "handler assertion")))
                              {:ok true}))
        failed-id (submit cfg {::jobs/priority 200
                               ::jobs/params {:kind :assert :id (uuid/next)}})
        next-id   (submit cfg {})]
    (with-runner cfg :application 1
      (fn []
        (let [failed (await-status cfg failed-id "failed")
              result (await-status cfg next-id "completed")]
          (t/is (= :failed (:code (jobs/decode-job-error (:error failed)))))
          (t/is (= {:ok true} (:result result)))
          (t/is (= [failed-id next-id] @calls))
          (t/is (= ["start" "end"] (get-events failed-id)))
          (t/is (= ["start" "end"] (get-events next-id))))))))

(t/deftest runner-does-not-turn-a-linkage-error-into-a-job-failure
  (let [cfg     (make-cfg (fn [_ {:keys [kind]}]
                            (when (= kind :linkage-error)
                              (throw (LinkageError. "handler linkage failure")))
                            {}))
        id      (submit cfg {::jobs/priority 200
                             ::jobs/params {:kind :linkage-error :id (uuid/next)}})
        next-id (submit cfg {})]
    (with-runner cfg :application 1
      (fn []
        (await-status cfg next-id "completed")
        (t/is (= "running" (:status (jobs/get-job cfg id))))
        (t/is (= ["start"] (get-events id)))))))

(t/deftest a-wrapped-jdbc-interruption-does-not-spend-a-retry
  (let [cfg     (make-cfg (fn [_ {:keys [kind]}]
                            (when (= kind :interrupted-checkout)
                              (throw (SQLException. "interrupted during connection acquisition"
                                                    (InterruptedException.))))
                            {}))
        id      (submit (replayable cfg) {::jobs/priority 200
                                          ::jobs/max-retries 1
                                          ::jobs/params {:kind :interrupted-checkout :id (uuid/next)}})
        next-id (submit cfg {})]
    (with-runner cfg :application 1
      (fn []
        ;; The only slot is available again, but the first attempt did not settle.
        (await-status cfg next-id "completed")
        (t/is (= {:status "running" :retry-num 0}
                 (select-keys (jobs/get-job cfg id) [:status :retry-num])))
        (t/is (= ["start"] (get-events id)))))
    (expire-attempt cfg id)
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (t/is (= {:status "retry" :retry-num 0}
             (select-keys (jobs/get-job cfg id) [:status :retry-num])))
    (t/is (= ["start" "retry"] (get-events id)))
    (t/is (= "lease-recovery"
             (:reason (db/exec-one! cfg ["SELECT payload->>'reason' AS reason
                                           FROM job_event WHERE job_id = ? AND kind = 'retry'" id]))))))

(defn- with-outcome-deadlock
  [cfg f]
  (let [writes             (atom 0)
        resume-observation (promise)
        cfg                (assoc-in cfg [::jobs/defs :echo ::jobs/on-terminal]
                                     (fn [tx-cfg {:keys [status]}]
                                       (when (and (= "completed" status)
                                                  (= 1 (swap! writes inc)))
                                         ;; Raise a JDBC deadlock error after the outcome UPDATE,
                                         ;; inside the real terminal transaction.
                                         (db/exec-one! tx-cfg ["DO $$ BEGIN
                                                               RAISE EXCEPTION 'test deadlock' USING ERRCODE = '40P01';
                                                             END; $$"]))))]
    ;; Hold the observer until the runner stops; a missing row would signal lease loss.
    (with-redefs [jobs/get-job-execution-states (fn [_ _] (await-value resume-observation))]
      (try
        (f cfg writes)
        (finally
          (deliver resume-observation {}))))))
(t/deftest runner-rejects-pending-retired-deletion-job
  (let [cfg (assoc (make-cfg nil) ::jobs/defs (jobs/get-defs th/*system*))
        id  (:id (th/db-insert! :job {:name "delete-object"
                                      :tenant (cf/get :tenant)
                                      :queue "application"
                                      :delivery-mode "postgres"
                                      :params (db/json {:object "file" :id (uuid/next)})}))]
    (t/is (not (contains? (jobs/get-defs cfg) :delete-object)))
    (run-one cfg)
    (let [row   (jobs/get-job cfg id)
          error (jobs/decode-job-error (:error row))]
      (t/is (= "failed" (:status row)))
      (t/is (= 0 (:retry-num row)))
      (t/is (= :not-found (:type error)))
      (t/is (= :no-job-definition (:code error)))
      (t/is (= ["start" "end"] (get-events id))))))

(t/deftest runner-retries-the-outcome-without-waiting-for-progress-after-a-deadlock
  (let [calls (atom 0)
        cfg   (make-cfg (fn [_ _]
                          (swap! calls inc)
                          (jobs/heartbeat {} :progress {:stage :work})
                          {:ok true}))]
    (with-outcome-deadlock cfg
      (fn [cfg writes]
        (let [id (submit cfg {})]
          (with-runner cfg :application 1
            (fn []
              (t/is (= {:ok true} (:result (await-status cfg id "completed"))))
              (t/is (= 2 @writes))
              (t/is (= 1 @calls))
              (t/is (= ["start" "end"] (get-events id))))))))))

(t/deftest runner-cannot-store-an-outcome-after-revocation-during-deadlock-retry
  (let [calls    (atom 0)
        cfg      (make-cfg (fn [_ _]
                             (swap! calls inc)
                             {:ok true}))
        tokens   (atom [])
        retrying (promise)
        release  (promise)
        settled  (promise)
        complete jobs/complete]
    (with-outcome-deadlock cfg
      (fn [cfg writes]
        (let [id (submit cfg {})]
          (with-redefs [jobs/complete
                        (fn [cfg & args]
                          (if (= 2 (count (swap! tokens conj (::jobs/attempt-token cfg))))
                            (do (deliver retrying true)
                                (await-value release)
                                (let [result (apply complete cfg args)]
                                  (deliver settled result)
                                  result))
                            (apply complete cfg args)))]
            (with-runner cfg :application 1
              (fn []
                (try
                  (await-value retrying)
                  (let [row (jobs/get-job cfg id)]
                    (t/is (= "running" (:status row)))
                    (t/is (nil? (:result row)))
                    (t/is (= ["start"] (get-events id))))
                  (t/is (= 1 (jobs/cancel cfg id)))
                  (deliver release true)
                  (t/is (= 0 (await-value settled)))
                  (let [row (jobs/get-job cfg id)]
                    (t/is (= "cancelled" (:status row)))
                    (t/is (nil? (:result row))))
                  (t/is (= 1 @writes))
                  (t/is (= 1 @calls))
                  (t/is (= 2 (count @tokens)))
                  (t/is (some? (first @tokens)))
                  (t/is (apply = @tokens))
                  (t/is (= ["start" "end"] (get-events id)))
                  (finally
                    (deliver release true)))))))))))

(defn- with-unconfirmed-claim
  [replay-safe f]
  (let [calls      (atom [])
        cfg        (make-cfg (fn [{:keys [id]} _]
                               (swap! calls conj [id jobs/*attempt-token*])
                               {:ok true}))
        lost       (promise)
        claim      jobs/claim
        profile-id (:id (th/create-profile* 1))
        id         (submit (assoc-in cfg [::jobs/defs :echo ::jobs/replay-safe] replay-safe)
                           {::jobs/priority 200
                            ::jobs/profile-id profile-id})
        next-id    (submit cfg {})]
    (with-job-notifications cfg profile-id id
      (fn [events]
        (with-redefs [jobs/claim
                      (fn [cfg scope]
                        (let [job (claim cfg scope)]
                          (when (and (= id (:id job)) (= 1 (:attempt-no job)))
                            (deliver lost (:attempt-token job))
                            (throw (SQLException. "claim confirmation lost" "08006")))
                          job))]
          ;; Hold a separate connection before claiming to observe the
          ;; committed row without handing its token back to the runner.
          (db/run! cfg
                   (fn [observer]
                     (with-runner cfg :application 1
                       (fn []
                         (let [token (await-value lost)]
                           (t/is (some? token))
                           (t/is (= "running" (:status (jobs/get-job observer id))))
                           (t/is (= ["start"] (get-events id)))
                           (await-status observer next-id "completed")
                           (t/is (= [next-id] (mapv first @calls)))
                           (f cfg id token calls events)))))))))))

(t/deftest runner-aborts-an-unconfirmed-claim-without-replay-permission
  (with-unconfirmed-claim false
    (fn [cfg id _ calls events]
      (let [metric #(get-reconciliation-count cfg "echo" "attempt-result-unknown")
            before (metric)]
        (expire-attempt cfg id)
        (with-reconciler cfg
          (fn []
            (check-unknown-attempt cfg id)
            (check-notifications cfg id events)
            (check-metric-increment before metric)
            (t/is (= 1 (count @calls)))))))))

(t/deftest runner-reclaims-the-same-row-after-an-unconfirmed-replay-safe-claim
  (with-unconfirmed-claim true
    (fn [cfg id old-token calls events]
      (let [before (get-reconciliation-count cfg "echo" "lease-recovery")]
        (expire-attempt cfg id)
        (with-reconciler cfg
          (fn []
            (let [row       (await-status cfg id "completed")
                  new-token (second (second @calls))]
              (t/is (= 2 (:attempt-no row)))
              (t/is (= 0 (:retry-num row)))
              (t/is (= id (first (second @calls))))
              (t/is (some? new-token))
              (t/is (not= old-token new-token))
              (t/is (= 2 (count @calls)))
              (t/is (= ["start" "retry" "start" "end"] (get-events id)))
              (check-notifications cfg id events)
              (t/is (= (inc before) (get-reconciliation-count cfg "echo" "lease-recovery"))))))))))

(t/deftest reconciler-aborts-an-expired-attempt-while-every-runner-slot-is-busy
  (let [entered    (atom #{})
        full       (promise)
        release    (promise)
        cfg        (make-cfg (fn [{:keys [id]} _]
                               (when (= 2 (count (swap! entered conj id)))
                                 (deliver full true))
                               (await-value release)
                               {:ok true}))
        profile-id (:id (th/create-profile* 1))
        id         (submit cfg {::jobs/queue :maintenance
                                ::jobs/profile-id profile-id})
        first-id   (submit cfg {::jobs/priority 200})
        second-id  (submit cfg {::jobs/priority 200})
        pending-id (submit cfg {})
        metric     #(get-terminal-count cfg "echo" "aborted")
        before     (metric)]
    (with-job-notifications cfg profile-id id
      (fn [events]
        (t/is (= id (:id (jobs/claim cfg (assoc (get-scope) :queue :maintenance)))))
        (with-runner cfg :application 2
          (fn []
            (try
              (await-value full)
              (t/is (= #{first-id second-id} @entered))
              (expire-attempt cfg id)
              (with-reconciler cfg
                (fn []
                  (check-unknown-attempt cfg id)
                  (check-notifications cfg id events)
                  (check-metric-increment before metric)
                  (t/is (= "running" (:status (jobs/get-job cfg first-id))))
                  (t/is (= "running" (:status (jobs/get-job cfg second-id))))
                  (t/is (= "new" (:status (jobs/get-job cfg pending-id))))))
              (finally
                (deliver release true)))))))))

(t/deftest shutdown-leaves-a-confirmed-attempt-for-reconciliation
  (let [entered    (promise)
        release    (promise)
        continued  (promise)
        cfg        (make-cfg (fn [_ _]
                               (deliver entered true)
                               (await-value release)
                               (jobs/heartbeat {})
                               (deliver continued true)))
        profile-id (:id (th/create-profile* 1))
        id         (submit cfg {::jobs/profile-id profile-id})
        metric     #(get-terminal-count cfg "echo" "aborted")
        before     (metric)]
    (with-job-notifications cfg profile-id id
      (fn [events]
        (with-open [executor (Executors/newSingleThreadExecutor)]
          (try
            (with-runner (assoc cfg ::wrk/executor executor) :application 1
              #(t/is (true? (await-value entered))))
            (deliver release true)
            (.get (.submit executor ^Runnable (fn [] nil)) wait-ms TimeUnit/MILLISECONDS)
            (t/is (not (realized? continued)))
            (t/is (= "running" (:status (jobs/get-job cfg id))))
            (t/is (= ["start"] (get-events id)))
            (expire-attempt cfg id)
            (with-reconciler cfg
              (fn []
                (check-unknown-attempt cfg id)
                (check-notifications cfg id events)
                (check-metric-increment before metric)))
            (finally
              (deliver release true))))))))

(defn- get-package-bytes
  []
  (let [resource (io/resource "backend_tests/test_files/svg-attrs-camel-case.penpot")]
    (with-open [^InputStream in (io/input-stream resource)]
      (.readAllBytes in))))

(defn- create-upload-import
  [profile]
  (let [cfg        (select-keys th/*system* [::db/pool ::mtx/metrics ::mbus/msgbus ::jobs/defs])
        profile-id (:id profile)
        project-id (:default-project-id profile)
        upload-id  (-> (th/command! {::th/type       :create-upload-session
                                     ::rpc/profile-id profile-id
                                     :total-chunks    2})
                       :result :session-id)
        storage    (sto/resolve th/*system*)
        bytes      (get-package-bytes)
        half       (quot (alength bytes) 2)
        chunks     (mapv (fn [index ^bytes content]
                           (let [object (sto/put-object! storage
                                                         {::sto/content      (sto/content content)
                                                          ::sto/deduplicate? false
                                                          :bucket            sto/upload-session-bucket
                                                          :content-type      "application/zip"})]
                             (db/insert! cfg :upload-session-chunk
                                         {:session-id  upload-id
                                          :chunk-index index
                                          :object-id   (:id object)})
                             (:id object)))
                         [0 1]
                         [(Arrays/copyOfRange ^bytes bytes (int 0) (int half))
                          (Arrays/copyOfRange ^bytes bytes (int half) (alength bytes))])]
    {:cfg        cfg
     :project-id project-id
     :upload-id  upload-id
     :chunks     chunks
     :id         (jobs/submit cfg {::jobs/name :import-binfile
                                   ::jobs/queue :binfile-processing
                                   ::jobs/profile-id profile-id
                                   ::jobs/params {:name "imported"
                                                  :project-id project-id
                                                  :team-id (:default-team-id profile)
                                                  :upload-id upload-id}})}))

(t/deftest import-keeps-its-upload-and-attempt-while-retrying-the-initial-read
  (let [{:keys [cfg id upload-id chunks]} (create-upload-import (th/create-profile* 1))
        claim    (th/claim-job cfg id)
        path     [::jobs/defs :import-binfile ::jobs/handler]
        handler  (get-in cfg path)
        calls    (atom 0)
        pauses   (atom 0)
        beats    (atom 0)
        cfg      (assoc-in cfg path
                           (fn [context params]
                             (swap! calls inc)
                             (t/is (= id jobs/*job-id*))
                             (t/is (= (:attempt-token claim) jobs/*attempt-token*))
                             (handler context params)))
        on-pause (fn []
                   (swap! pauses inc)
                   (t/is (zero? @calls))
                   (t/is (zero? @beats))
                   (t/is (= ["start"] (get-events id)))
                   (let [fields [:id :attempt-token :lease-until :attempt-no :retry-num :status]]
                     (t/is (= (select-keys claim fields)
                              (select-keys (th/db-get :job {:id id}) fields))))
                   (t/is (some? (th/db-get :upload-session {:id upload-id})))
                   (t/is (= (set chunks) (set (map :object-id (th/db-query :upload-session-chunk
                                                                           {:session-id upload-id}))))))]
    (with-first-read-failure claim (SQLException. "lost connection" "08006")
      on-pause
      #(#'runner/run-job cfg claim {:heartbeat-sink (fn [_] (swap! beats inc))}))
    (t/is (= 1 @calls @pauses))
    (t/is (= {:status "completed" :attempt-no 1 :retry-num 0}
             (select-keys (jobs/get-job cfg id) [:status :attempt-no :retry-num])))
    (t/is (= ["start" "end"] (get-events id)))))

(defn- get-db-clock
  [cfg]
  (:at (db/exec-one! cfg ["SELECT clock_timestamp() AS at"])))

(defn- await-db-clock
  [cfg deadline]
  (await-condition deadline #(not (ct/is-before? (get-db-clock cfg) deadline))))

(defn- get-project-files
  [cfg project-id]
  (mapv :id (db/exec! cfg ["SELECT id FROM file WHERE project_id = ? AND deleted_at IS NULL" project-id])))

(t/deftest import-runner-keeps-its-attempt-past-the-initial-lease-with-chunk-heartbeats
  (let [profile         (th/create-profile* 1)
        {:keys [cfg id project-id upload-id chunks]} (create-upload-import profile)
        [first-chunk second-chunk] chunks
        initial-lease   (promise)
        at-first-chunk  (promise)
        release-first   (promise)
        at-second-chunk (promise)
        release-second  (promise)
        claim           jobs/claim
        read-chunk      sto/get-object-bytes
        completed-count #(get-terminal-count cfg "import-binfile" "completed")
        before          (completed-count)]
    (binding [cf/config (assoc cf/config :jobs-lease (ct/duration "7s"))]
      (with-redefs [jobs/claim (fn [cfg scope]
                                 (let [row (claim cfg scope)]
                                   (when (= id (:id row))
                                     (deliver initial-lease (:lease-until row)))
                                   row))
                    sto/get-object-bytes (fn [storage object & args]
                                           (condp = (:id object)
                                             first-chunk  (do (deliver at-first-chunk true)
                                                              (await-value release-first))
                                             second-chunk (do (deliver at-second-chunk true)
                                                              (await-value release-second))
                                             nil)
                                           (apply read-chunk storage object args))]
        (with-job-notifications cfg (:id profile) id
          (fn [events]
            (with-reconciler cfg
              (fn []
                (with-runner cfg :binfile-processing 1
                  (fn []
                    (try
                      (await-value at-first-chunk)
                      (let [lease         (await-value initial-lease)
                            first-renewal (:modified-at (jobs/get-job cfg id))]
                        ;; Pass the real heartbeat throttle while the first
                        ;; chunk is paused, then let assembly reach the next.
                        (await-db-clock cfg (ct/plus first-renewal (ct/duration 4000)))
                        (deliver release-first true)
                        (await-value at-second-chunk)
                        (let [row (await-condition :renewed
                                                   #(let [row (jobs/get-job cfg id)]
                                                      (when (ct/is-after? (:lease-until row) lease)
                                                        row)))]
                          (t/is (ct/is-after? (:modified-at row) first-renewal))
                          (t/is (ct/is-after? (:lease-until row) lease))
                          (t/is (= 1 (:attempt-no row))))
                        (await-db-clock cfg lease)
                        (let [row (jobs/get-job cfg id)]
                          (t/is (= "running" (:status row)))
                          (t/is (ct/is-after? (:lease-until row) (get-db-clock cfg)))))
                      (deliver release-second true)
                      (let [row   (await-status cfg id "completed")
                            files (get-project-files cfg project-id)]
                        (t/is (= 1 (:attempt-no row)))
                        (t/is (= (set files) (set (get-in row [:result :file-ids]))))
                        (t/is (seq files))
                        (t/is (some? (:deleted-at (db/get* cfg :upload-session {:id upload-id}
                                                           {::db/remove-deleted false})))))
                      (let [kinds (get-events id)]
                        (t/is (= "start" (first kinds)))
                        (t/is (= "end" (last kinds)))
                        (t/is (every? #{"progress"} (butlast (rest kinds)))))
                      (check-notifications cfg id events)
                      (check-metric-increment before completed-count)
                      (finally
                        (deliver release-first true)
                        (deliver release-second true)))))))))))))

(t/deftest import-runner-does-not-renew-a-lease-during-stalled-chunk-io
  (let [profile       (th/create-profile* 1)
        {:keys [cfg id project-id chunks]} (create-upload-import profile)
        reading       (promise)
        release       (promise)
        read-chunk    sto/get-object-bytes
        aborted-count #(get-terminal-count cfg "import-binfile" "aborted")
        before        (aborted-count)]
    (binding [cf/config (assoc cf/config :jobs-lease (ct/duration "4s"))]
      (with-redefs [sto/get-object-bytes (fn [storage object & args]
                                           (when (= (first chunks) (:id object))
                                             (deliver reading true)
                                             (await-value release))
                                           (apply read-chunk storage object args))]
        (with-job-notifications cfg (:id profile) id
          (fn [events]
            (with-reconciler cfg
              (fn []
                (with-runner cfg :binfile-processing 1
                  (fn []
                    (try
                      (await-value reading)
                      (let [before-io (jobs/get-job cfg id)]
                        (await-db-clock cfg (:lease-until before-io))
                        ;; The upload's transaction may defer reconciliation
                        ;; until it releases the upload lock. It must not
                        ;; keep the attempt alive while waiting for bytes.
                        (let [{:keys [status lease-until modified-at]} (jobs/get-job cfg id)]
                          (when (= "running" status)
                            (t/is (= (:lease-until before-io) lease-until))
                            (t/is (= (:modified-at before-io) modified-at)))
                          (t/is (contains? #{"running" "aborted"} status)))
                        (t/is (not (realized? release)))
                        (t/is (empty? (get-project-files cfg project-id))))
                      (deliver release true)
                      (check-unknown-attempt cfg id)
                      (t/is (nil? (get-in (jobs/get-job cfg id) [:params :version])))
                      (t/is (empty? (get-project-files cfg project-id)))
                      (check-notifications cfg id events)
                      (check-metric-increment before aborted-count)
                      (finally
                        (deliver release true)))))))))))))

(t/deftest runners-process-an-aged-backlog-without-claiming-future-jobs
  (let [cfg    (make-cfg (fn [_ _] {:ok true}))
        tenant (cf/get :tenant)
        params (db/json {:kind :test :id (uuid/next)})]
    (db/exec-one! cfg
                  ["INSERT INTO job (name, tenant, queue, delivery_mode, params,
                                     scheduled_at, created_at, modified_at)
                    SELECT 'echo', ?, 'application', 'postgres', ?,
                           now() - interval '2 days', now() - interval '2 days',
                           now() - interval '2 days'
                      FROM generate_series(1, 20000)"
                   tenant params])
    (db/exec-one! cfg
                  ["INSERT INTO job (name, tenant, queue, delivery_mode, params,
                                     scheduled_at, priority)
                    SELECT 'echo', ?, 'application', 'postgres', ?,
                           now() + interval '2 days', 1000
                      FROM generate_series(1, 2000)"
                   tenant params])
    (db/exec-one! cfg ["ANALYZE job"])
    (jobs/reconcile-expired cfg tenant)
    (let [slots (mapv (fn [_] (future (while (run-one cfg)))) (range 4))]
      (run! deref slots))
    (let [counts (into {} (map (juxt :status :count))
                       (db/exec! cfg ["SELECT status, count(*) FROM job
                                        WHERE tenant = ? GROUP BY status" tenant]))]
      (t/is (= {"new" 2000 "completed" 20000} counts)))))

(t/deftest a-wrapped-interruption-stops-outcome-retries
  (let [cause       (InterruptedException.)
        first-write (atom true)
        hook        (fn [_ _]
                      (when (compare-and-set! first-write true false)
                        (throw (SQLException. "checkout interrupted" "08006" cause))))
        cfg         (assoc-in (make-cfg (fn [_ _] {:ok true})) [::jobs/defs :echo ::jobs/on-terminal] hook)
        id          (submit cfg {})]
    (t/is (identical? cause (try (run-one cfg)
                                 (catch InterruptedException interrupted interrupted))))
    (t/is (= "running" (:status (jobs/get-job cfg id))))
    (t/is (nil? (:result (jobs/get-job cfg id))))
    (t/is (= ["start"] (get-events id)))))
