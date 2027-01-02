;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You may obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.worker-controller-test
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.metrics :as metrics]
   [app.metrics :as mtx]
   [app.msgbus :as-alias mbus]
   [app.worker :as wrk]
   [app.worker.controller :as controller]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [integrant.core :as ig]
   [promesa.core :as p]
   [promesa.exec :as px]
   [promesa.exec.csp :as sp]
   [promesa.protocols :as pt])
  (:import
   com.zaxxer.hikari.HikariDataSource
   java.sql.SQLException
   java.util.concurrent.Callable
   java.util.concurrent.CompletableFuture
   java.util.concurrent.Executors
   java.util.concurrent.ExecutorService
   java.util.concurrent.LinkedBlockingQueue
   java.util.concurrent.ThreadPoolExecutor
   java.util.concurrent.TimeUnit))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(def ^:private wait-ms 10000)

(def ^:dynamic ^:private *probe-context* :root)
(def ^:dynamic ^:private *controller-context* :root)

(defn- call-executor
  [executor f]
  (.get (.submit ^ExecutorService executor ^Callable f) wait-ms TimeUnit/MILLISECONDS))

(t/deftest promesa-submit-restores-the-executor-thread-bindings
  (with-open [executor (Executors/newSingleThreadExecutor)]
    (let [read-context (fn [] [(Thread/currentThread) *probe-context*])
          task         (binding [*probe-context* :submitted]
                         (px/submit! executor read-context))
          [thread ctx] (.get ^CompletableFuture task wait-ms TimeUnit/MILLISECONDS)
          [reused ctx-after] (call-executor executor read-context)]
      (t/is (= :submitted ctx))
      (t/is (identical? thread reused))
      (t/is (= :root ctx-after)))))

(defn- await-value
  [signal]
  (let [result (deref signal wait-ms ::timeout)]
    (when (= result ::timeout)
      (throw (ex-info "timed out waiting for a worker" {})))
    result))

(defn- observe-put
  [ch on-put]
  (reify pt/IWriteChannel
    (-put [_ value handler]
      (let [result (pt/-put ch value handler)]
        (on-put value)
        result))))

(defn- definition
  [name handler]
  (let [schema [:map {:closed true}]]
    {::jobs/name name
     ::jobs/handler handler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)}))

(defn- get-cfg
  [handlers]
  {::db/pool th/*pool*
   ::wrk/executor (::wrk/executor th/*system*)
   ::mtx/metrics (::mtx/metrics th/*system*)
   ::mbus/msgbus (::mbus/msgbus th/*system*)
   ::jobs/defs (into {} (map (fn [[name handler]] [name (definition name handler)])) handlers)
   ::wrk/tenant (cf/get :tenant)})

(t/deftest monitor-starts-without-dispatchers-on-a-read-only-pool
  (with-open [pool (doto (HikariDataSource.)
                     (.setReadOnly true))]
    (with-redefs-fn {#'controller/start-queue (fn [& _] (throw (ex-info "unexpected dispatcher" {})))}
      (fn []
        (let [cfg    (assoc (get-cfg {}) ::db/pool pool ::wrk/queues {:maintenance 4})
              system (ig/init {::wrk/runners cfg})]
          (try
            (t/is (not (sp/closed? (::controller/close-ch (::wrk/runners system)))))
            (finally
              (ig/halt! system))))))))

(t/deftest zero-capacity-leaves-the-local-dispatcher-without-permits
  (with-redefs-fn {#'controller/dispatch-queue (fn [& _])}
    (fn []
      (let [cfg      (get-cfg {})
            disabled (#'controller/start-queue cfg :maintenance 0)
            enabled  (#'controller/start-queue cfg :application 1)]
        (t/is (nil? (sp/poll (:permit-ch disabled))))
        (t/is (= :permit (sp/poll (:permit-ch enabled))))))))

(defn- with-controller
  ([cfg silence f]
   (with-controller cfg silence 1 f))
  ([cfg silence capacity f]
   (binding [cf/config (cond-> cf/config silence (assoc :jobs-lease silence))]
     (let [system (ig/init {::wrk/runners (assoc cfg ::wrk/queues {:application capacity})})]
       (try
         (f)
         (finally
           (ig/halt! system)))))))

(defn- submit
  [cfg name priority]
  (jobs/submit cfg {::jobs/name name
                    ::jobs/queue :application
                    ::jobs/priority priority
                    ::jobs/params {}}))

(defn- get-row
  [cfg id]
  (db/get* cfg :job {:id id}))

(defn- get-event-kinds
  [cfg id]
  (mapv :kind (db/exec! cfg ["SELECT kind FROM job_event WHERE job_id = ? ORDER BY id" id])))

(defn- with-claimed-job
  ([handler f]
   (with-claimed-job handler false f))
  ([handler replay-safe f]
   (with-open [executor (Executors/newSingleThreadExecutor)]
     (let [cfg       (assoc (get-cfg {:probe handler}) ::wrk/executor executor)
           cfg       (assoc-in cfg [::jobs/defs :probe ::jobs/replay-safe] replay-safe)
           _         (jobs/submit cfg {::jobs/name :probe ::jobs/queue :application
                                       ::jobs/params {}})
           job       (jobs/claim cfg {:tenant (::wrk/tenant cfg) :queue :application})
           inbox-ch  (sp/chan :buf (sp/fixed-buffer 4))
           close-ch  (sp/chan)
           ;; Read the inbox from the test to control when events are processed.
           monitor   (assoc cfg ::controller/inbox-ch inbox-ch ::controller/close-ch close-ch
                            ::controller/lease-ms 30000 ::controller/run-job #'runner/run-job)]
       (try
         (f monitor job executor)
         (finally
           (controller/stop monitor)
           (sp/close inbox-ch)))))))

(defn- await-executor
  [executor]
  (call-executor executor (constantly nil)))

(defn- start-claimed-attempt
  [monitor queue job]
  (#'controller/start-job monitor queue (sp/chan :buf 1) job))

(t/deftest an-attempt-isolates-and-restores-an-existing-executor-thread-context
  (let [action-context  (promise)
        attempt-context (promise)
        context         (fn [] [(Thread/currentThread) *probe-context* *controller-context*])]
    (with-claimed-job
      (fn [_ _] {})
      (fn [{::controller/keys [inbox-ch] :as monitor} job executor]
        (binding [*probe-context* :previous]
          (send-via executor (agent nil)
                    (fn [state]
                      (deliver action-context (context))
                      state)))
        (let [[thread :as previous] (await-value action-context)
              attempt               [(:id job) (:attempt-no job)]]
          (t/is (= [thread :previous :root] previous))
          (t/is (= previous (call-executor executor context)))
          (binding [*controller-context* :controller]
            (start-claimed-attempt
             (assoc monitor ::controller/run-job (fn [& _] (deliver attempt-context (context))))
             :application job))
          (t/is (= [thread :root :controller] (await-value attempt-context)))
          (t/is (= {:type :exited :attempt attempt}
                   (select-keys (sp/<! inbox-ch wait-ms ::timeout) [:type :attempt])))
          ;; Receiving :exited does not mean the wrapper has returned.
          (t/is (= previous (call-executor executor context))))))))

(t/deftest shutdown-does-not-cancel-a-job-already-submitted-to-the-executor
  (let [release (promise)
        entered (promise)]
    (with-claimed-job
      (fn [_ _] (deliver entered true) {:done true})
      (fn [{::controller/keys [inbox-ch] :as monitor} job executor]
        (.execute ^ExecutorService executor (fn [] (await-value release)))
        (try
          (start-claimed-attempt monitor :application job)
          (controller/stop monitor)
          (deliver release true)
          (await-executor executor)
          (t/is (true? (await-value entered)))
          (t/is (nil? (sp/poll inbox-ch)))
          (t/is (= {:status "completed" :result {:done true}}
                   (select-keys (jobs/get-job monitor (:id job)) [:status :result])))
          (finally
            (deliver release true)))))))

(t/deftest the-runner-does-not-start-the-handler-for-a-revoked-claim
  (let [checking     (promise)
        entered      (promise)
        release      (promise)
        check-active jobs/check-active]
    (with-redefs [jobs/check-active (fn [cfg id]
                                      (deliver checking id)
                                      (await-value release)
                                      (check-active cfg id))]
      (with-claimed-job
        (fn [_ _] (deliver entered true) {})
        (fn [monitor job executor]
          (try
            (start-claimed-attempt monitor :application job)
            (t/is (= (:id job) (await-value checking)))
            ;; No observer can cancel this attempt before the real lease check.
            (t/is (= 1 (jobs/cancel monitor (:id job))))
            (deliver release true)
            (await-executor executor)
            (t/is (not (realized? entered)))
            (t/is (= "cancelled" (:status (get-row monitor (:id job)))))
            (finally
              (controller/stop monitor)
              (deliver release true)
              (await-executor executor))))))))

(t/deftest enqueuing-a-checkpoint-does-not-wait-for-processing-or-persist-progress
  (let [writes (promise)
        finish (promise)]
    (with-claimed-job
      (fn [_ _]
        (deliver writes (jobs/heartbeat {} :progress {:stage :work}))
        (await-value finish)
        {})
      (fn [{::controller/keys [inbox-ch] :as monitor} job executor]
        (try
          (let [attempt [(:id job) (:attempt-no job)]
                handle  (start-claimed-attempt monitor :application job)]
            (t/is (= :application (:queue handle)))
            (t/is (= "application" (get-in handle [:claim :queue])))
            (t/is (nil? (:heartbeat-at handle)) "admission is not a heartbeat")
            (t/is (= 0 (await-value writes)))
            (t/is (= ["start"] (get-event-kinds monitor (:id job))))
            (t/is (= {:type :checkpoint :attempt attempt :progress {:stage :work}}
                     (select-keys (sp/<! inbox-ch wait-ms ::timeout) [:type :attempt :progress])))
            (deliver finish true)
            (t/is (= :exited (:type (sp/<! inbox-ch wait-ms ::timeout))))
            (t/is (= ["start" "end"] (get-event-kinds monitor (:id job)))))
          (finally
            (deliver finish true)
            (controller/stop monitor)
            (await-executor executor)))))))

(t/deftest a-checkpoint-does-not-recreate-an-exited-attempt
  (let [event {:type :checkpoint :attempt [:probe 1] :at 10}
        state {:jobs {}}]
    (t/is (nil? (#'controller/handle-event {} state event)))))

(t/deftest a-late-notice-does-not-change-the-current-attempt
  (let [state {:jobs {:probe {:claim {:attempt-no 2}}}}]
    (t/is (nil? (#'controller/handle-event {} state {:type :checkpoint :attempt [:probe 1] :at 10})))
    (t/is (nil? (#'controller/handle-event {} state {:type :lease-lost :attempt [:probe 1]})))
    (t/is (nil? (#'controller/handle-event {} state {:type :attempt-finished :attempt [:probe 1]})))))

(t/deftest silent-handler-keeps-its-slot-until-it-exits
  (let [entered    (promise)
        stopped    (promise)
        first-gate (promise)
        exit-gate  (promise)
        second     (promise)
        clock      (atom 0)
        abort      p/abort
        cfg        (get-cfg {:silent (fn [_ _]
                                       (deliver entered true)
                                       (try
                                         (await-value first-gate)
                                         (catch InterruptedException _
                                           (deliver stopped (Thread/currentThread))
                                           (await-value exit-gate)))
                                       {:late true})
                             :legacy (fn [_ _]
                                       (let [thread (Thread/currentThread)]
                                         (deliver second [thread (.isInterrupted thread)]))
                                       {})})
        silent-id  (submit cfg :silent 200)
        legacy-id  (submit cfg :legacy 100)]
    (with-redefs-fn
      {#'controller/monotonic-now (fn [] @clock)
       #'p/abort (fn [task]
                   (abort task)
                   ;; Keep this thread occupied so the next job reuses the handler's thread.
                   (await-value second))}
      (fn []
        (with-open [executor (Executors/newFixedThreadPool 2)]
          (with-controller (assoc cfg ::wrk/executor executor) (ct/duration "30s")
            (fn []
              (try
                (t/is (true? (await-value entered)))
                (reset! clock 30000000000)
                (let [worker (await-value stopped)]
                  (t/is (= "new" (:status (get-row cfg legacy-id))))
                  (t/is (= "running" (:status (get-row cfg silent-id))))
                  (deliver exit-gate true)
                  (t/is (= [worker false] (await-value second))
                        "the next job reuses the thread without inheriting the interrupt"))
                (t/is (= {:status "completed" :result {:late true}}
                         (select-keys (jobs/get-job cfg silent-id) [:status :result]))
                      "a handler that handles the interrupt can still complete with a live lease")
                (finally
                  (deliver first-gate true)
                  (deliver exit-gate true)
                  (deliver second ::cleanup))))))))))

(t/deftest renews-a-lease-from-local-signals
  (let [entered   (promise)
        renewed   (promise)
        finish    (promise)
        supervise jobs/check-and-update-attempt
        cfg       (get-cfg {:managed (fn [_ _]
                                       (jobs/heartbeat {})
                                       (deliver entered true)
                                       (await-value finish)
                                       {})})
        id        (submit cfg :managed 100)]
    (with-redefs [jobs/check-and-update-attempt
                  (fn [cfg job options]
                    (let [outcome (supervise cfg job options)]
                      (when (= :renewed outcome)
                        (db/after-commit #(deliver renewed true)))
                      outcome))]
      (with-controller cfg (ct/duration "30s")
        (fn []
          (try
            (t/is (true? (await-value entered)))
            (let [{:keys [lease-until]}
                  (db/exec-one! cfg ["UPDATE job SET lease_until = clock_timestamp() + interval '5 seconds'
                                      WHERE id = ? RETURNING lease_until" id])]
              (t/is (true? (await-value renewed)))
              (t/is (ct/is-after? (:lease-until (get-row cfg id)) lease-until)))
            (finally
              (deliver finish true))))))))

(defn- observe-controller-events
  [signals]
  (let [process @#'controller/handle-event]
    (fn [monitor state {:keys [type attempt] :as event}]
      (let [next-state (process monitor state event)
            job-id     (first attempt)]
        (when-let [signal (get signals [job-id type])]
          (deliver signal [(get-in state [:jobs job-id :claim :attempt-no])
                           (get-in (or next-state state) [:jobs job-id :claim :attempt-no])]))
        next-state))))

(t/deftest observing-completion-does-not-interrupt-post-commit-callbacks
  (let [committed    (promise)
        observed     (promise)
        finish       (promise)
        next         (promise)
        interrupted  (promise)
        terminal     (fn [_ _]
                       (db/after-commit
                        #(do
                           (deliver committed true)
                           (try
                             (await-value finish)
                             (catch InterruptedException _
                               (deliver interrupted true))))))
        cfg          (-> (get-cfg {:managed (fn [_ _] {})
                                   :next (fn [_ _] (deliver next true) {})})
                         (assoc-in [::jobs/defs :managed ::jobs/on-terminal] terminal))
        id           (submit cfg :managed 200)]
    (submit cfg :next 100)
    (with-redefs-fn
      {#'controller/handle-event (observe-controller-events {[id :attempt-finished] observed})}
      (fn []
        (with-controller cfg nil
          (fn []
            (try
              (t/is (true? (await-value committed)))
              (t/is (= [1 nil] (await-value observed)))
              (t/is (not (realized? next)))
              (deliver finish true)
              (t/is (true? (await-value next)))
              (t/is (not (realized? interrupted)))
              (finally
                (deliver finish true)))))))))

(t/deftest observing-failure-does-not-interrupt-post-commit-callbacks
  (let [committed   (promise)
        observed    (promise)
        finish      (promise)
        next        (promise)
        interrupted (promise)
        terminal    (fn [_ _]
                      (db/after-commit
                       #(do
                          (deliver committed true)
                          (try
                            (await-value finish)
                            (catch InterruptedException _
                              (deliver interrupted true))))))
        cfg         (-> (get-cfg {:managed (fn [_ _] (throw (ex-info "job failed" {})))
                                  :next (fn [_ _] (deliver next true) {})})
                        (assoc-in [::jobs/defs :managed ::jobs/on-terminal] terminal))
        id          (submit cfg :managed 200)]
    (submit cfg :next 100)
    (with-redefs-fn
      {#'controller/handle-event (observe-controller-events {[id :attempt-finished] observed})}
      (fn []
        (with-controller cfg nil
          (fn []
            (try
              (await-value committed)
              (t/is (= [1 nil] (await-value observed)))
              (t/is (= "failed" (:status (get-row cfg id))))
              (t/is (not (realized? next)))
              (deliver finish true)
              (t/is (true? (await-value next)))
              (t/is (not (realized? interrupted)))
              (finally
                (deliver finish true)))))))))

(t/deftest external-cancellation-interrupts-the-active-handler
  (let [entered  (promise)
        stopped  (promise)
        finish   (promise)
        next     (promise)
        target   (promise)
        rejected (promise)
        cfg      (get-cfg {:managed (fn [{:keys [id]} _]
                                      (deliver entered true)
                                      (try
                                        (await-value finish)
                                        (catch InterruptedException _
                                          (deliver stopped true)
                                          (await-value finish)))
                                      (try
                                        (db/tx-run! {::db/pool th/*pool*}
                                                    (fn [tx-cfg]
                                                      (db/exec-one! tx-cfg ["UPDATE job SET label = 'protected-mutation'
                                                                              WHERE id = ?" (await-value target)])
                                                      (jobs/protect-attempt tx-cfg id)))
                                        (catch InterruptedException cause
                                          (deliver rejected cause)))
                                      {:late true})
                           :next (fn [_ _] (deliver next true) {})})
        id       (submit cfg :managed 200)
        next-id  (submit cfg :next 100)
        label    (:label (get-row cfg next-id))]
    (deliver target next-id)
    (with-controller cfg nil
      (fn []
        (try
          (t/is (true? (await-value entered)))
          (t/is (= 1 (jobs/cancel cfg id)))
          (t/is (true? (await-value stopped)))
          (t/is (= "new" (:status (get-row cfg next-id))))
          (deliver finish true)
          (t/is (instance? InterruptedException (await-value rejected)))
          (t/is (true? (await-value next)))
          (t/is (= label (:label (get-row cfg next-id))))
          (t/is (= "cancelled" (:status (get-row cfg id))))
          (t/is (= ["start" "end"] (get-event-kinds cfg id)))
          (finally
            (deliver finish true)))))))

(t/deftest silence-in-the-executor-queue-does-not-return-the-permit-early
  (let [submitted (promise)]
    (with-open [executor (proxy [ThreadPoolExecutor] [1 1 0 TimeUnit/MILLISECONDS
                                                      (LinkedBlockingQueue.)]
                           (execute [command]
                             (if (realized? submitted)
                               (proxy-super execute command)
                               (deliver submitted command))))]
      (let [cancelled  (promise)
            entered    (promise)
            returned   (promise)
            next-exit  (promise)
            clock      (atom 0)
            abort      p/abort
            cfg        (assoc (get-cfg {:first (fn [_ _] (deliver entered true) {})
                                        :next (fn [_ _] {})})
                              ::wrk/executor executor)
            first-id   (submit cfg :first 200)
            next-id    (submit cfg :next 100)
            return     @#'controller/return-permit
            held       (volatile! true)
            run-first  (fn []
                         (when (and @held (realized? submitted))
                           (vreset! held false)
                           (.execute ^ExecutorService executor @submitted)))]
        (with-redefs-fn
          {#'controller/monotonic-now (fn [] @clock)
           #'controller/handle-event (observe-controller-events {[next-id :exited] next-exit})
           #'controller/return-permit (fn [permit-ch queue]
                                        (return permit-ch queue)
                                        (when (realized? submitted)
                                          (deliver returned queue)))
           #'p/abort (fn [task] (deliver cancelled (abort task)))}
          (fn []
            (try
              (with-controller cfg (ct/duration "30s")
                (fn []
                  (await-value submitted)
                  (reset! clock 30000000000)
                  (t/is (p/cancelled? (await-value cancelled)))
                  (t/is (not (realized? returned)))
                  (t/is (= "new" (:status (get-row cfg next-id))))
                  (run-first)
                  (t/is (= :application (await-value returned)))
                  (await-value next-exit)
                  (t/is (not (realized? entered)))
                  (t/is (= "running" (:status (get-row cfg first-id))))
                  (t/is (= ["start"] (get-event-kinds cfg first-id)))
                  (t/is (= "completed" (:status (get-row cfg next-id))))))
              (finally
                (when (realized? submitted)
                  (run-first)
                  (await-executor executor))))))))))

(t/deftest cancelling-an-exited-attempt-does-not-interrupt-the-next-job-on-its-thread
  (with-open [executor (Executors/newFixedThreadPool 2)]
    (let [first-entry    (promise)
          next-entry     (promise)
          revoked        (promise)
          next-exit      (promise)
          first-release  (promise)
          next-release   (promise)
          cancel-ready   (promise)
          cancel-release (promise)
          cancel-result  (promise)
          interrupted    (promise)
          abort          p/abort
          cfg            (assoc (get-cfg {:first (fn [_ _]
                                                   (deliver first-entry (Thread/currentThread))
                                                   (await-value first-release)
                                                   {})
                                          :next (fn [_ _]
                                                  (deliver next-entry (Thread/currentThread))
                                                  (try
                                                    (await-value next-release)
                                                    (deliver interrupted (.isInterrupted (Thread/currentThread)))
                                                    {}
                                                    (catch InterruptedException cause
                                                      (deliver interrupted true)
                                                      (throw cause))))})
                                ::wrk/executor executor)
          first-id       (submit cfg :first 200)
          next-id        (submit cfg :next 100)]
      (with-redefs-fn
        {#'controller/handle-event (observe-controller-events
                                    {[first-id :lease-lost] revoked
                                     [next-id :exited] next-exit})
         #'p/abort (fn [task]
                     (deliver cancel-ready (Thread/currentThread))
                     (await-value cancel-release)
                     (deliver cancel-result (abort task)))}
        (fn []
          (try
            (with-controller cfg nil
              (fn []
                (let [thread (await-value first-entry)]
                  (t/is (= 1 (jobs/cancel cfg first-id)))
                  (t/is (= [1 nil] (await-value revoked)))
                  (t/is (not (.isVirtual ^Thread (await-value cancel-ready))))
                  (deliver first-release true)
                  (t/is (identical? thread (await-value next-entry)))
                  (deliver cancel-release true)
                  (t/is (not (p/cancelled? (await-value cancel-result))))
                  (deliver next-release true)
                  (t/is (false? (await-value interrupted)))
                  (await-value next-exit)
                  (t/is (= "cancelled" (:status (get-row cfg first-id))))
                  (t/is (= "completed" (:status (get-row cfg next-id)))))))
            (finally
              (deliver first-release true)
              (deliver next-release true)
              (deliver cancel-release true)
              (when (realized? cancel-ready)
                (await-value cancel-result))
              (await-executor executor))))))))

(t/deftest silence-is-observed-while-database-observation-is-blocked
  (let [entered   (promise)
        observing (promise)
        blocked   (promise)
        stopped   (promise)
        clock     (atom 0)
        observe   jobs/get-job-execution-states
        cfg       (get-cfg {:managed (fn [_ _]
                                       (deliver entered true)
                                       (try
                                         (await-value blocked)
                                         (catch InterruptedException _
                                           (deliver stopped true)))
                                       {})})]
    (submit cfg :managed 100)
    (with-redefs-fn
      {#'controller/monotonic-now (fn [] @clock)
       #'jobs/get-job-execution-states
       (fn [& args]
         (deliver observing true)
         (await-value blocked)
         (apply observe args))}
      (fn []
        (with-controller cfg (ct/duration "30s")
          (fn []
            (try
              (t/is (true? (await-value entered)))
              ;; The first tick may have scheduled an empty observation.
              (swap! clock + 1000000000)
              (t/is (true? (await-value observing)))
              (reset! clock 30000000000)
              (t/is (true? (await-value stopped)))
              (finally
                (deliver blocked true)))))))))

(t/deftest a-lost-claim-check-reply-keeps-the-same-non-replayable-attempt
  (let [checks   (atom 0)
        calls    (atom 0)
        settled  (promise)
        cfg      (-> (get-cfg {:legacy (fn [_ _] (swap! calls inc) {})})
                     (assoc-in [::jobs/defs :legacy ::jobs/on-terminal]
                               (fn [_ job] (db/after-commit #(deliver settled (:status job))))))
        id       (submit cfg :legacy 100)
        check    jobs/check-active]
    (with-redefs [jobs/check-active (fn [cfg job-id]
                                      (when (and (= job-id id) (= 1 (swap! checks inc)))
                                        (throw (SQLException. "claim check response lost" "08006")))
                                      (check cfg job-id))]
      (with-controller cfg nil
        (fn []
          (t/is (= "completed" (await-value settled)))
          (t/is (= [2 1] [@checks @calls]))
          (t/is (= [1 0 false] ((juxt :attempt-no :retry-num :replay-safe) (get-row cfg id))))
          (t/is (= ["start" "end"] (get-event-kinds cfg id))))))))

(t/deftest a-permanent-claim-check-error-still-records-failure
  (let [checked (promise)
        settled (promise)
        calls   (atom 0)
        cfg     (get-cfg {:legacy (fn [_ _] (swap! calls inc) {})})
        id      (submit cfg :legacy 100)
        check   jobs/check-active
        fail    jobs/fail]
    (with-redefs [jobs/check-active (fn [cfg job-id]
                                      (if (and (= job-id id) (deliver checked true))
                                        (throw (SQLException. "claim check denied" "42501"))
                                        (check cfg job-id)))
                  jobs/fail (fn [cfg job-id error]
                              (let [n (fail cfg job-id error)]
                                (when (= job-id id)
                                  (deliver settled n))
                                n))]
      (with-controller cfg nil
        (fn []
          (t/is (true? (await-value checked)))
          (t/is (= 1 (await-value settled)))
          (t/is (= "failed" (:status (get-row cfg id))))
          (t/is (zero? @calls)))))))

(t/deftest retrying-an-uncertain-save-does-not-run-the-handler-again
  (let [retried (promise)
        writes  (atom 0)
        calls   (atom 0)
        cfg     (get-cfg {:managed (fn [_ _] (swap! calls inc) {:ok true})})
        id      (submit cfg :managed 100)
        complete jobs/complete]
    (with-redefs [jobs/complete
                  (fn [cfg & {:keys [job-id] :as options}]
                    (let [n (complete cfg options)]
                      (when (= id job-id)
                        (if (= 1 (swap! writes inc))
                          (throw (SQLException. "completion response lost" "08006"))
                          (deliver retried n)))
                      n))]
      (with-controller cfg (ct/duration "30s")
        (fn []
          (t/is (zero? (await-value retried)))
          (t/is (= "completed" (:status (get-row cfg id))))
          (t/is (= 1 @calls))
          (t/is (= ["start" "end"]
                   (mapv :kind (db/exec! cfg ["SELECT kind FROM job_event WHERE job_id = ? ORDER BY id" id])))))))))

(t/deftest halt-leaves-an-in-flight-observation-without-waiting-or-starting-pending-work
  (let [paused         (promise)
        resume         (promise)
        finished       (promise)
        reads          (atom 0)
        checks         (atom 0)
        observe        @#'controller/observe-attempts
        get-rows       jobs/get-job-execution-states
        supervise      jobs/check-and-update-attempt
        cfg            (get-cfg {:probe (fn [_ _] {})})
        id             (submit cfg :probe 100)
        job            (th/claim-job cfg id)
        close-ch       (sp/chan)
        observation-ch (sp/chan :buf 1)
        monitor        (assoc cfg ::controller/close-ch close-ch
                              ::controller/inbox-ch (sp/chan :buf 1)
                              ::controller/observation-ch observation-ch)
        observation    {:jobs-to-check {id {:claim job}}
                        :due-at (System/nanoTime)}]
    ;; An expired row would trigger another operation after the read.
    (db/exec-one! cfg ["UPDATE job SET lease_until = clock_timestamp() - interval '1 second'
                       WHERE id = ?" id])
    (with-redefs-fn
      {#'controller/observe-attempts
       (fn [& args]
         (try
           (apply observe args)
           (finally
             (deliver finished true))))
       #'jobs/get-job-execution-states
       (fn [& args]
         (swap! reads inc)
         (deliver paused true)
         (await-value resume)
         (apply get-rows args))
       #'jobs/check-and-update-attempt
       (fn [& args]
         (swap! checks inc)
         (apply supervise args))}
      (fn []
        (let [observer (#'controller/start-observer monitor)]
          (try
            (sp/offer observation-ch observation)
            (await-value paused)
            (sp/offer observation-ch observation)
            (let [halt (future (controller/stop monitor))]
              (try
                (t/is (nil? (sp/<! close-ch wait-ms ::timeout)))
                (t/is (nil? (deref halt 500 ::waiting)))
                (t/is (nil? (p/await observer 500 ::timeout)))
                (t/is (not (realized? finished)))
                (finally
                  (deliver resume true)
                  (await-value halt))))
            (await-value finished)
            (t/is (= 1 @reads))
            (t/is (= 1 @checks))
            (finally
              (deliver resume true)
              (controller/stop monitor))))))))

(t/deftest an-interrupted-attempt-reports-exit-without-waiting-for-inbox-space
  (let [inbox-ch (sp/chan :buf (sp/fixed-buffer 1))
        close-ch (sp/chan)
        permit-ch (sp/chan :buf 1)
        finish   (promise)
        job      {:id :probe :attempt-no 1 :queue "application"}]
    (with-open [executor (Executors/newSingleThreadExecutor)]
      (try
        (#'controller/start-job
         {::controller/inbox-ch inbox-ch
          ::controller/close-ch close-ch
          ::wrk/executor executor
          ::controller/run-job (fn [& _]
                                 (await-value finish)
                                 (.interrupt (Thread/currentThread)))}
         :application permit-ch job)
        (t/is (sp/offer inbox-ch :full))
        (deliver finish true)
        (await-executor executor)
        (t/is (= :permit (sp/poll permit-ch)))
        (t/is (= :full (sp/<! inbox-ch wait-ms ::timeout)))
        (t/is (= {:type :exited :attempt [:probe 1]}
                 (select-keys (sp/<! inbox-ch wait-ms ::timeout) [:type :attempt])))
        (finally
          (deliver finish true)
          (sp/close close-ch)
          (sp/close inbox-ch))))))

(defn- set-lease
  [cfg id offset]
  (:lease-until (db/exec-one! cfg ["UPDATE job SET lease_until = clock_timestamp() + ?::interval
                                  WHERE id = ? RETURNING lease_until"
                                   offset id])))

(defn- check-expired-attempt-observation
  [replay-safe reconcile expected-status expected-event]
  (let [entered        (promise)
        inspect        (promise)
        observed       (promise)
        interrupted    (promise)
        finish         (promise)
        next           (promise)
        observe        @#'controller/observe-attempts
        cfg            (get-cfg {:managed (fn [_ _]
                                            (deliver entered true)
                                            (try
                                              (await-value finish)
                                              (catch InterruptedException _
                                                (deliver interrupted true)
                                                (await-value finish)))
                                            {:late true})
                                 :next (fn [_ _] (deliver next true) {})})
        cfg            (assoc-in cfg [::jobs/defs :managed ::jobs/replay-safe] replay-safe)
        id             (jobs/submit cfg {::jobs/name :managed
                                         ::jobs/queue :application
                                         ::jobs/params {}})]
    (with-redefs-fn
      {#'controller/observe-attempts (fn [& args]
                                       (when (realized? inspect)
                                         (apply observe args)))
       #'controller/handle-event (observe-controller-events {[id expected-event] observed})}
      (fn []
        (with-controller cfg (ct/duration "30s")
          (fn []
            (try
              (await-value entered)
              (let [next-id (submit cfg :next 200)
                    lease   (set-lease cfg id "-1 second")]
                (when reconcile
                  (jobs/reconcile-expired cfg (::wrk/tenant cfg)))
                (deliver inspect true)
                (t/is (= [1 nil] (await-value observed)))
                (t/is (true? (await-value interrupted)))
                (t/is (= "new" (:status (get-row cfg next-id))))
                (let [row (get-row cfg id)]
                  (t/is (= expected-status (:status row)))
                  (t/is (= 1 (:attempt-no row)))
                  (t/is (= (when (= "running" expected-status) lease) (:lease-until row))))
                (when (= "retry" expected-status)
                  (t/is (= "lease-recovery"
                           (-> (db/exec-one! cfg ["SELECT payload FROM job_event WHERE job_id = ? AND kind = 'retry'" id])
                               :payload db/decode-json-pgobject :reason))))
                (deliver finish true)
                (t/is (true? (await-value next))))
              (finally
                (deliver finish true)))))))))

(t/deftest a-running-attempt-with-an-expired-lease-is-interrupted
  (check-expired-attempt-observation false false "running" :lease-lost))

(t/deftest lease-recovery-to-retry-interrupts-the-old-handler
  (check-expired-attempt-observation true true "retry" :lease-lost))

(t/deftest lease-recovery-to-aborted-interrupts-the-old-handler
  (check-expired-attempt-observation false true "aborted" :lease-lost))

(t/deftest a-recovered-job-does-not-wait-for-its-old-task-to-exit
  (let [calls           (atom 0)
        first-started   (promise)
        first-stopped   (promise)
        first-release   (promise)
        first-exit      (promise)
        next-attempt    (promise)
        next-release    (promise)
        other-job       (promise)
        cfg             (get-cfg {:managed (fn [_ _]
                                             (if (= 1 (swap! calls inc))
                                               (do
                                                 (deliver first-started true)
                                                 (try
                                                   (await-value first-release)
                                                   (catch InterruptedException _
                                                     (deliver first-stopped true)
                                                     (await-value first-release))))
                                               (do
                                                 (deliver next-attempt true)
                                                 (await-value next-release)))
                                             {})
                                  :other (fn [_ _] (deliver other-job true) {})})
        cfg             (assoc-in cfg [::jobs/defs :managed ::jobs/replay-safe] true)
        id              (jobs/submit cfg {::jobs/name :managed
                                          ::jobs/queue :application
                                          ::jobs/params {}})]
    (with-redefs-fn
      {#'controller/handle-event (observe-controller-events {[id :exited] first-exit})}
      (fn []
        (with-controller cfg nil 2
          (fn []
            (try
              (await-value first-started)
              (set-lease cfg id "-1 second")
              (jobs/reconcile-expired cfg (::wrk/tenant cfg))
              (t/is (true? (await-value first-stopped)))
              (t/is (true? (await-value next-attempt)))
              (let [other-id (submit cfg :other 100)]
                (t/is (= "new" (:status (get-row cfg other-id))))
                (deliver first-release true)
                (t/is (= [2 2] (await-value first-exit)))
                (t/is (= ["running" 2] ((juxt :status :attempt-no) (get-row cfg id))))
                (t/is (= ["start" "retry" "start"] (get-event-kinds cfg id)))
                (t/is (true? (await-value other-job))))
              (finally
                (deliver first-release true)
                (deliver next-release true)))))))))

(defn- observe-once
  [{::controller/keys [inbox-ch] :as monitor} {:keys [claim] :as local-attempt}]
  (#'controller/observe-attempts (assoc monitor ::controller/half-lease (ct/duration "15s"))
                                 {(:id claim) local-attempt})
  (loop [events []]
    (if-let [event (sp/poll inbox-ch)]
      (recur (conj events event))
      events)))

(defn- check-attempt-changed-before-observer-lock
  [operation transition expected-event expected-kind]
  (with-claimed-job
    (fn [_ _] {})
    (= "retry" expected-kind)
    (fn [monitor {:keys [id attempt-no attempt-token] :as job} _]
      (let [supervise   jobs/check-and-update-attempt
            changed     (promise)
            attempt-cfg (assoc monitor ::jobs/attempt-token attempt-token)
            at          (System/nanoTime)
            handle      (cond-> {:claim job :heartbeat-at at}
                          (= :progress operation) (assoc :pending-progress {:stage :work}))]
        ;; The initial row read must select the operation we want to race.
        (set-lease monitor id (if (= :renewal operation) "10 seconds" "25 seconds"))
        (with-redefs [jobs/check-and-update-attempt
                      (fn [tx-cfg job options]
                        (transition attempt-cfg id)
                        (deliver changed true)
                        (supervise tx-cfg job options))]
          (let [events (observe-once monitor handle)]
            (t/is (true? (realized? changed)))
            (t/is (= [[expected-event [id attempt-no]]]
                     (mapv (juxt :type :attempt) events)))
            (t/is (= ["start" expected-kind] (get-event-kinds monitor id)))))))))

(defn- complete-attempt
  [cfg id]
  (jobs/complete cfg :job-id id :result {:done true}))

(t/deftest a-completion-between-the-first-read-and-the-renewal-lock-is-not-a-lease-loss
  (check-attempt-changed-before-observer-lock :renewal complete-attempt :attempt-finished "end"))

(t/deftest a-completion-between-the-first-read-and-the-progress-lock-is-not-a-lease-loss
  (check-attempt-changed-before-observer-lock :progress complete-attempt :attempt-finished "end"))

(t/deftest a-retry-between-the-first-read-and-the-progress-lock-is-not-a-lease-loss
  (check-attempt-changed-before-observer-lock
   :progress
   (fn [cfg id] (jobs/reschedule-job cfg id (jobs/reschedule (ct/duration "30s") :waiting-children)))
   :attempt-finished "retry"))

(t/deftest an-abort-between-the-first-read-and-the-renewal-lock-is-a-lease-loss
  (check-attempt-changed-before-observer-lock
   :renewal
   (fn [cfg id]
     (set-lease cfg id "-1 second")
     (jobs/reconcile-expired cfg (::wrk/tenant cfg)))
   :lease-lost "end"))

(t/deftest a-locked-row-defers-renewal-and-skips-progress
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor job _]
      (let [at      (System/nanoTime)
            handle  {:claim job :heartbeat-at at
                     :pending-progress {:stage :work}}
            id      (:id job)
            lease   (set-lease monitor id "10 seconds")]
        (db/tx-run! monitor
                    (fn [locked]
                      (db/exec-one! locked ["SELECT id FROM job WHERE id = ? FOR UPDATE" id])
                      (t/is (empty? (observe-once monitor handle)))
                      (t/is (= lease (:lease-until (get-row monitor id))))
                      (t/is (= ["start"] (get-event-kinds monitor id)))))
        (t/is (empty? (observe-once monitor (dissoc handle :pending-progress))))
        (t/is (ct/is-after? (:lease-until (get-row monitor id)) lease))
        (t/is (= ["start"] (get-event-kinds monitor id)))))))

(t/deftest admission-alone-does-not-renew-an-eligible-lease
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor job _]
      (let [lease  (set-lease monitor (:id job) "10 seconds")
            handle {:claim job :submitted-at (System/nanoTime)}]
        (t/is (empty? (observe-once monitor handle)))
        (t/is (= lease (:lease-until (get-row monitor (:id job)))))))))

(t/deftest a-fresh-heartbeat-can-renew-again-when-the-lease-is-due
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor {:keys [id] :as job} _]
      (let [local-attempt {:claim job :heartbeat-at (System/nanoTime)}
            lease         (set-lease monitor id "10 seconds")]
        (observe-once monitor local-attempt)
        (t/is (ct/is-after? (:lease-until (get-row monitor id)) lease))
        (let [lease (set-lease monitor id "10 seconds")]
          (observe-once monitor local-attempt)
          (t/is (ct/is-after? (:lease-until (get-row monitor id)) lease)))))))

(t/deftest a-fresh-checkpoint-does-not-lock-a-lease-before-its-renewal-window
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor job _]
      (set-lease monitor (:id job) "25 seconds")
      (with-redefs [jobs/check-and-update-attempt
                    (fn [& _]
                      (throw (ex-info "Unexpected job row lock" {})))]
        (t/is (empty? (observe-once monitor {:claim job
                                             :heartbeat-at (System/nanoTime)})))))))

(t/deftest progress-is-not-published-with-an-expired-lease
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor job _]
      (set-lease monitor (:id job) "-1 second")
      (let [at     (System/nanoTime)
            events (observe-once monitor
                                 {:claim job :heartbeat-at at
                                  :pending-progress {:stage :work}})]
        (t/is (some #(= :lease-lost (:type %)) events))
        (t/is (= ["start"] (get-event-kinds monitor (:id job))))))))

(t/deftest progress-can-be-written-if-the-silence-limit-passes-after-the-local-check
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor {:keys [id] :as job} _]
      (let [clock        (atom 29000000000)
            check-update jobs/check-and-update-attempt]
        (set-lease monitor id "25 seconds")
        (with-redefs-fn
          {#'controller/monotonic-now (fn [] @clock)
           #'jobs/check-and-update-attempt
           (fn [& args]
             (reset! clock 30000000000)
             (apply check-update args))}
          (fn []
            (observe-once monitor {:claim job :heartbeat-at 0
                                   :pending-progress {:stage :work}})
            (t/is (= ["start" "progress"] (get-event-kinds monitor id)))))))))

(t/deftest an-unconfirmed-renewal-does-not-record-success
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor job _]
      (let [supervise   jobs/check-and-update-attempt
            outcomes    (atom [])
            at          (System/nanoTime)
            handle      {:claim job :heartbeat-at at}
            monitor     (assoc monitor ::controller/half-lease (ct/duration "15s"))
            observation {:jobs-to-check {(:id job) handle} :due-at (System/nanoTime)}
            lease       (set-lease monitor (:id job) "10 seconds")]
        (with-redefs-fn
          {#'jobs/check-and-update-attempt
           (fn [& args]
             (let [result (apply supervise args)]
               (if (= :renewed result)
                 (throw (SQLException. "renewal commit response lost" "08006"))
                 result)))
           #'metrics/record-controller-renewal
           (fn [_ _ outcome _]
             (swap! outcomes conj outcome))}
          (fn []
            (let [done-ch (#'controller/start-observation monitor observation)]
              (t/is (nil? (sp/<! done-ch wait-ms ::timeout)))
              (t/is (empty? @outcomes))
              (t/is (ct/is-after? (:lease-until (get-row monitor (:id job))) lease)))))))))

(t/deftest a-checkpoint-that-expires-before-the-row-lock-cannot-renew
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor job _]
      (let [clock     (atom (System/nanoTime))
            offered   (promise)
            supervise jobs/check-and-update-attempt
            lease     (set-lease monitor (:id job) "10 seconds")
            signal-at (- @clock 29000000000)]
        (with-redefs-fn
          {#'controller/monotonic-now (fn [] @clock)
           #'jobs/check-and-update-attempt
           (fn [& args]
             (deliver offered true)
             (swap! clock + 1000000000)
             (apply supervise args))}
          (fn []
            (t/is (empty? (observe-once monitor {:claim job :heartbeat-at signal-at})))
            (t/is (true? (realized? offered)))
            (t/is (= lease (:lease-until (get-row monitor (:id job)))))))))))

(t/deftest the-renewal-rechecks-the-durable-half-lease-threshold-under-lock
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor job _]
      (let [extended  (promise)
            supervise jobs/check-and-update-attempt]
        (set-lease monitor (:id job) "10 seconds")
        (with-redefs [jobs/check-and-update-attempt
                      (fn [& args]
                        (deliver extended (set-lease monitor (:id job) "25 seconds"))
                        (apply supervise args))]
          (t/is (empty? (observe-once monitor {:claim job
                                               :heartbeat-at (System/nanoTime)})))
          (t/is (= (await-value extended) (:lease-until (get-row monitor (:id job))))))))))

(t/deftest rolled-back-progress-is-not-retried-but-a-new-sample-is-published
  (with-claimed-job
    (fn [_ _] {})
    (fn [monitor job _]
      (let [observation-ch (sp/chan :buf 1)
            monitor        (assoc monitor ::controller/observation-ch observation-ch ::controller/poll-ms 10)
            job-id         (:id job)
            local-attempt  {:claim job :heartbeat-at (System/nanoTime)
                            :pending-progress {:stage :work}}
            state          {:jobs {job-id local-attempt} :next-poll 0}
            supervise      jobs/check-and-update-attempt
            observe        (fn []
                             (observe-once monitor (get-in (sp/poll observation-ch) [:jobs-to-check job-id])))
            state          (#'controller/schedule-observation monitor state 0)]
        (with-redefs [jobs/check-and-update-attempt
                      (fn [cfg job options]
                        (db/tx-run! cfg
                                    (fn [tx-cfg]
                                      (supervise tx-cfg job options)
                                      (throw (SQLException. "progress transaction failed" "40001")))))]
          (t/is (thrown-with-msg? SQLException #"progress transaction failed" (observe)))
          (t/is (= ["start"] (get-event-kinds monitor (:id job)))))
        (let [state (#'controller/schedule-observation monitor state 10000000)]
          (t/is (empty? (observe)))
          (t/is (= ["start"] (get-event-kinds monitor (:id job))))
          (#'controller/schedule-observation
           monitor (update state :jobs update job-id assoc :pending-progress {:stage :newer}) 20000000)
          (t/is (empty? (observe)))
          (t/is (= ["start" "progress"] (get-event-kinds monitor (:id job)))))))))

(t/deftest the-observer-keeps-receiving-snapshots-during-a-database-pass
  (let [close-ch       (sp/chan)
        observation-ch (sp/chan :buf (sp/sliding-buffer 1))
        first-pass     (promise)
        resume         (promise)
        next-pass      (promise)
        received       {2 (promise) 3 (promise)}
        alts           sp/alts!
        monitor        (assoc (get-cfg {}) ::controller/close-ch close-ch
                              ::controller/observation-ch observation-ch
                              ::controller/poll-ms 10)
        job-id         :job
        tick           (fn [state now heartbeat-at]
                         (#'controller/schedule-observation
                          monitor (update state :jobs assoc job-id {:heartbeat-at heartbeat-at}) now))]
    (with-redefs-fn
      {#'controller/observe-attempts
       (fn [_ attempts]
         (let [heartbeat-at (get-in attempts [job-id :heartbeat-at])]
           (if (= 1 heartbeat-at)
             (do (deliver first-pass true)
                 (await-value resume))
             (deliver next-pass heartbeat-at))))
       #'sp/alts! (fn [ports & opts]
                    (let [[observation port :as selected] (apply alts ports opts)]
                      (when (identical? port observation-ch)
                        (when-let [signal (get received (get-in observation [:jobs-to-check job-id :heartbeat-at]))]
                          (deliver signal true)))
                      selected))}
      (fn []
        (let [observer (#'controller/start-observer monitor)]
          (try
            (let [state (tick {:jobs {} :next-poll 0} 0 1)]
              (t/is (true? (await-value first-pass)))
              (let [state (tick state 10000000 2)]
                (t/is (true? (deref (get received 2) 1000 false)))
                (tick state 20000000 3)
                (t/is (true? (deref (get received 3) 1000 false))))
              (t/is (not (realized? next-pass)))
              (deliver resume true)
              (t/is (= 3 (await-value next-pass))))
            (finally
              (deliver resume true)
              (sp/close close-ch)
              (p/await observer wait-ms))))))))

(t/deftest a-failed-observation-does-not-report-lease-loss-or-stop-the-observer
  (let [failed         (promise)
        close-ch       (sp/chan)
        inbox-ch       (sp/chan :buf 1)
        observation-ch (sp/chan :buf (sp/sliding-buffer 1))
        monitor        (assoc (get-cfg {}) ::controller/close-ch close-ch
                              ::controller/inbox-ch inbox-ch
                              ::controller/observation-ch observation-ch)
        offer          (fn [id]
                         (sp/offer observation-ch {:jobs-to-check {id {:claim {:id id :attempt-no 1}}}
                                                   :due-at (System/nanoTime)}))]
    (with-redefs [jobs/get-job-execution-states (fn [_ ids]
                                                  (when (= [:first] ids)
                                                    (deliver failed true)
                                                    (throw (SQLException. "database read failed")))
                                                  {})]
      (let [observer (#'controller/start-observer monitor)]
        (try
          (offer :first)
          (await-value failed)
          (offer :second)
          (t/is (= {:type :lease-lost :attempt [:second 1]}
                   (sp/<! inbox-ch wait-ms ::timeout)))
          (finally
            (sp/close close-ch)
            (p/await observer wait-ms)))))))

(t/deftest handler-runs-on-a-platform-thread
  (let [handler-thread (promise)
        cfg (get-cfg {:managed (fn [_ _]
                                 (deliver handler-thread (Thread/currentThread))
                                 {})})]
    (submit cfg :managed 100)
    (with-controller cfg nil
      (fn []
        (t/is (not (.isVirtual ^Thread (await-value handler-thread))))))))

(t/deftest a-late-exit-does-not-remove-the-current-job
  (let [monitor (get-cfg {})
        state   {:jobs {:job {:claim {:attempt-no 2}}}}
        event   {:type :exited :attempt [:job 1] :queue :application :stop-at (volatile! nil)}]
    (with-redefs [metrics/adjust-controller-slots (constantly nil)]
      (t/is (nil? (#'controller/handle-event monitor state event))))))

(t/deftest a-queue-with-two-permits-admits-the-next-job-after-a-handler-exits
  (let [first-ran   (promise)
        second-ran  (promise)
        third-ran   (promise)
        first-gate  (promise)
        second-gate (promise)
        cfg         (get-cfg {:first (fn [_ _]
                                       (deliver first-ran true)
                                       (await-value first-gate)
                                       {})
                              :second (fn [_ _]
                                        (deliver second-ran true)
                                        (await-value second-gate)
                                        {})
                              :third (fn [_ _] (deliver third-ran true) {})})]
    (submit cfg :first 300)
    (submit cfg :second 200)
    (let [third-id (submit cfg :third 100)
          system   (ig/init {::wrk/runners (assoc cfg ::wrk/queues {:application 2})})]
      (try
        (t/is (true? (await-value first-ran)))
        (t/is (true? (await-value second-ran)))
        (t/is (= "new" (:status (get-row cfg third-id))))
        (deliver first-gate true)
        (t/is (true? (await-value third-ran)))
        (finally
          (deliver first-gate true)
          (deliver second-gate true)
          (ig/halt! system))))))

(t/deftest an-empty-claim-returns-the-permit-without-sending-a-job-event
  (let [ran          (promise)
        first-claim  (atom true)
        cfg          (get-cfg {:probe (fn [_ _] (deliver ran true) {})})
        id           (submit cfg :probe 100)
        claim        jobs/claim
        handle-event @#'controller/handle-event
        received     (atom [])]
    (with-redefs-fn
      {#'jobs/claim (fn [cfg scope]
                      (when-not (compare-and-set! first-claim true false)
                        (claim cfg scope)))
       #'controller/handle-event
       (fn [monitor state {:keys [type job] :as event}]
         (when (contains? #{:job :claim-result} type)
           (swap! received conj [type (:id job)]))
         (handle-event monitor state event))}
      (fn []
        (with-controller cfg nil
          (fn []
            (t/is (true? (await-value ran)))
            (t/is (= [[:job id]] @received))))))))

(t/deftest a-rejected-attempt-closes-the-controller-without-failing-the-loop
  (with-open [executor (Executors/newSingleThreadExecutor)]
    (.shutdown executor)
    (let [ran      (promise)
          cfg      (assoc (get-cfg {:probe (fn [_ _] (deliver ran true) {})})
                          ::wrk/executor executor
                          ::wrk/queues {:application 1})
          first-id (submit cfg :probe 200)
          next-id  (submit cfg :probe 100)
          monitor  (controller/start cfg #'runner/run-job)]
      (try
        (t/is (nil? (p/await (::controller/loop monitor) wait-ms ::timeout)))
        (t/is (sp/closed? (::controller/close-ch monitor)))
        (t/is (not (realized? ran)))
        (t/is (= "running" (:status (get-row cfg first-id))))
        (t/is (= ["start"] (get-event-kinds cfg first-id)))
        (t/is (= "new" (:status (get-row cfg next-id))))
        (finally
          (controller/stop monitor))))))

(t/deftest shutdown-releases-a-dispatcher-waiting-for-capacity
  (let [close-ch  (sp/chan)
        permit-ch (sp/chan)
        waiting   (promise)
        claiming  (promise)
        alts!     sp/alts!]
    (with-redefs [jobs/claim (fn [& _] (deliver claiming true) nil)
                  sp/alts! (fn [ports & opts]
                             (when (= [close-ch permit-ch] ports)
                               (deliver waiting true))
                             (apply alts! ports opts))]
      (let [dispatcher (#'controller/dispatch-queue (assoc (get-cfg {}) ::controller/close-ch close-ch)
                                                    :application permit-ch)]
        (try
          (t/is (true? (await-value waiting)))
          (t/is (p/pending? dispatcher))
          (sp/close close-ch)
          (t/is (nil? (p/await dispatcher wait-ms ::timeout)))
          (t/is (not (realized? claiming)))
          (finally
            (sp/close close-ch)))))))

(t/deftest an-interrupted-claim-stops-the-dispatcher
  (let [close-ch  (sp/chan)
        permit-ch (sp/chan :buf 1)
        monitor   (assoc (get-cfg {}) ::controller/close-ch close-ch)
        cause     (InterruptedException.)]
    (sp/offer permit-ch :permit)
    (with-redefs [jobs/claim (fn [& _] (throw cause))]
      (let [dispatcher (#'controller/dispatch-queue monitor :application permit-ch)]
        (try
          (let [result (p/await dispatcher wait-ms ::timeout)]
            (t/is (p/rejected? dispatcher))
            (t/is (and (instance? Throwable result) (identical? cause (ex-cause result)))))
          (finally
            (sp/close close-ch)))))))

(t/deftest a-dispatcher-delivers-jobs-without-waiting-for-an-acknowledgment
  (let [close-ch  (sp/chan)
        inbox-ch  (sp/chan :buf (sp/fixed-buffer 2))
        permit-ch (sp/chan :buf (sp/fixed-buffer 2))
        jobs      (atom [{:id :first} {:id :second}])
        claims    (atom 0)
        monitor   (assoc (get-cfg {}) ::controller/close-ch close-ch ::controller/inbox-ch inbox-ch)]
    (dotimes [_ 2]
      (sp/offer permit-ch :permit))
    (with-redefs [jobs/claim (fn [& _]
                               (swap! claims inc)
                               (first (first (swap-vals! jobs next))))]
      ;; No event loop reads the inbox or acknowledges a job.
      (let [dispatcher (#'controller/dispatch-queue monitor :application permit-ch)]
        (try
          (t/is (= {:type :job :queue :application :job {:id :first}}
                   (sp/<! inbox-ch wait-ms ::timeout)))
          (t/is (= {:type :job :queue :application :job {:id :second}}
                   (sp/<! inbox-ch wait-ms ::timeout)))
          (finally
            (sp/close close-ch)
            (sp/close inbox-ch)
            (t/is (nil? (p/await dispatcher wait-ms ::timeout)))))
        (t/is (= 2 @claims))))))

(t/deftest a-blocked-claim-does-not-prevent-another-queue-from-running
  (let [claimed  (promise)
        release  (promise)
        ran      (promise)
        claim    jobs/claim
        cfg      (get-cfg {:managed (fn [_ _] (deliver ran true) {})})
        runners  (assoc cfg ::wrk/queues {:maintenance 1 :application 1})]
    (submit cfg :managed 100)
    (with-redefs [jobs/claim
                  (fn [cfg {:keys [queue] :as scope}]
                    (when (= :maintenance queue)
                      (deliver claimed true)
                      (await-value release))
                    (claim cfg scope))]
      (let [system (ig/init {::wrk/runners runners})]
        (try
          (t/is (true? (await-value claimed)))
          (t/is (true? (await-value ran)))
          (finally
            (deliver release true)
            (ig/halt! system)))))))

(t/deftest shutdown-with-a-full-inbox-does-not-start-a-confirmed-claim
  (let [resume        (promise)
        paused        (promise)
        claim-gate    (promise)
        claim-entered (promise)
        claim-queued  (promise)
        closed-ran    (promise)
        claims        (atom 0)
        cfg           (get-cfg {:closed (fn [_ _] (deliver closed-ran true) {})})
        id            (submit cfg :closed 100)
        claim         jobs/claim
        handle-event  @#'controller/handle-event
        fixed-buffer  sp/fixed-buffer
        alts!         sp/alts!
        test-thread   (Thread/currentThread)]
    (with-redefs-fn
      {#'sp/fixed-buffer (fn [size] (fixed-buffer (if (identical? test-thread (Thread/currentThread)) 1 size)))
       #'sp/alts! (fn [ports & opts]
                    (when (some #(and (vector? %) (= :tick (:type (second %)))) ports)
                      (await-value resume))
                    (let [[sent :as selection] (apply alts! ports opts)]
                      (when (some #(and (vector? %)
                                        (= :job (:type (second %)))
                                        (= id (get-in (second %) [:job :id])))
                                  ports)
                        (deliver claim-queued sent))
                      selection))
       #'jobs/claim (fn [cfg {:keys [queue] :as scope}]
                      (when (= :application queue)
                        (swap! claims inc)
                        (deliver claim-entered true)
                        (await-value claim-gate))
                      (claim cfg scope))
       #'controller/handle-event
       (fn [monitor state event]
         (if (= :pause (:type event))
           (do (deliver paused true) (await-value resume) state)
           (handle-event monitor state event)))}
      (fn []
        (let [monitor (controller/start (assoc cfg ::wrk/queues {:application 1}) #'runner/run-job)]
          (try
            (t/is (true? (await-value claim-entered)))
            (sp/put! (::controller/inbox-ch monitor) {:type :pause})
            (await-value paused)
            (deliver claim-gate true)
            (t/is (true? (await-value claim-queued)))
            (let [halt (future (controller/stop monitor))]
              (t/is (nil? (sp/<! (::controller/close-ch monitor) wait-ms ::timeout)))
              (t/is (nil? (deref halt 500 ::waiting)))
              (deliver resume true)
              (t/is (nil? (p/await (::controller/loop monitor) wait-ms ::timeout))))
            (t/is (= "running" (:status (get-row cfg id))))
            (t/is (not (realized? closed-ran)))
            (t/is (= 1 @claims))
            (t/is (= ["start"] (get-event-kinds cfg id)))
            (finally
              (deliver claim-gate true)
              (deliver resume true)
              (controller/stop monitor))))))))

(t/deftest shutdown-does-not-wait-for-a-dispatchers-claim
  (let [claiming (promise)
        resume   (promise)
        ran      (promise)
        cfg      (get-cfg {:probe (fn [_ _] (deliver ran true) {})})
        id       (submit cfg :probe 100)
        claim    jobs/claim]
    (with-redefs [jobs/claim (fn [cfg scope]
                               (deliver claiming (Thread/currentThread))
                               (await-value resume)
                               (claim cfg scope))]
      (let [monitor (controller/start (assoc cfg ::wrk/queues {:application 1}) #'runner/run-job)]
        (try
          (let [^Thread dispatcher (await-value claiming)]
            (controller/stop monitor)
            (t/is (.isAlive dispatcher))
            (t/is (not (.isInterrupted dispatcher)))
            (deliver resume true)
            (.join dispatcher wait-ms)
            (t/is (not (.isAlive dispatcher)))
            (t/is (not (realized? ran)))
            (t/is (= ["start"] (get-event-kinds cfg id))))
          (finally
            (deliver resume true)
            (when (realized? claiming)
              (.join ^Thread @claiming wait-ms))
            (controller/stop monitor)))))))

(t/deftest shutdown-does-not-interrupt-or-wait-for-an-admitted-handler
  (let [entered    (promise)
        finish     (promise)
        cleaned    (promise)
        next       (promise)
        cfg        (get-cfg {:batch (fn [_ _]
                                      (deliver entered true)
                                      (await-value finish)
                                      (deliver cleaned true)
                                      {})
                             :next (fn [_ _] (deliver next true) {})})
        id         (submit cfg :batch 200)
        next-id    (submit cfg :next 100)]
    (with-open [executor (Executors/newSingleThreadExecutor)]
      (let [monitor (controller/start (assoc cfg
                                             ::wrk/executor executor
                                             ::wrk/queues {:application 1})
                                      #'runner/run-job)]
        (try
          (t/is (true? (await-value entered)))
          (controller/stop monitor)
          (t/is (not (realized? cleaned)))
          (t/is (= "new" (:status (get-row cfg next-id))))
          (deliver finish true)
          ;; The previously admitted attempt finishes before the next task on this executor.
          (await-executor executor)
          (t/is (true? (await-value cleaned)))
          (t/is (not (realized? next)))
          (t/is (= ["start" "end"] (get-event-kinds cfg id)))
          (finally
            (deliver finish true)
            (controller/stop monitor)))))))

(t/deftest the-event-loop-closes-both-channels-on-failure
  (let [inbox-ch (sp/chan :buf (sp/fixed-buffer 1))
        close-ch (sp/chan)
        cause    (ex-info "event handler failed" {})]
    (with-redefs-fn {#'controller/handle-event (fn [& _] (throw cause))}
      (fn []
        (let [task (#'controller/start-event-loop {::controller/inbox-ch inbox-ch
                                                   ::controller/close-ch close-ch} {})]
          (try
            (t/is (sp/offer inbox-ch {:type :tick}))
            (let [result (p/await task wait-ms ::timeout)]
              (t/is (p/rejected? task))
              (t/is (and (instance? Throwable result) (identical? cause (ex-cause result))))
              (t/is (sp/closed? close-ch))
              (t/is (sp/closed? inbox-ch)))
            (finally
              (sp/close close-ch)
              (sp/close inbox-ch))))))))

(t/deftest the-tick-loop-emits-without-a-reply
  (let [inbox-ch (sp/chan :buf (sp/fixed-buffer 1))
        close-ch (sp/chan)
        ticker   (#'controller/start-tick-loop 10 inbox-ch close-ch)]
    (try
      (t/is (= :tick (:type (sp/take! inbox-ch wait-ms))))
      (t/is (= :tick (:type (sp/take! inbox-ch wait-ms))))
      (finally
        (sp/close close-ch)
        (t/is (nil? (await-value ticker)))
        (sp/close inbox-ch)))))

(t/deftest the-tick-loop-prefers-closure-over-a-ready-inbox
  (let [inbox-ch (sp/chan :buf (sp/fixed-buffer 1))
        close-ch (sp/chan)]
    (sp/close close-ch)
    (try
      (t/is (nil? (p/await (#'controller/start-tick-loop 10 inbox-ch close-ch) wait-ms ::timeout)))
      (t/is (nil? (sp/poll inbox-ch)))
      (finally
        (sp/close inbox-ch)))))

(t/deftest closing-releases-a-tick-waiting-for-inbox-space
  (let [inbox-ch   (sp/chan :buf (sp/fixed-buffer 1))
        close-ch   (sp/chan)
        registered (promise)
        alts!      sp/alts!]
    (sp/>! inbox-ch :occupied)
    (with-redefs [sp/alts! (fn [ports & opts]
                             ;; A halted controller's ticker can still be exiting.
                             (if (identical? close-ch (first ports))
                               (let [selection (apply sp/alts ports opts)]
                                 (deliver registered selection)
                                 @selection)
                               (apply alts! ports opts)))]
      (let [ticker (#'controller/start-tick-loop 10 inbox-ch close-ch)]
        (try
          (t/is (p/pending? (await-value registered)))
          (sp/close close-ch)
          (t/is (nil? (await-value ticker)))
          (t/is (= :occupied (sp/<! inbox-ch)))
          (t/is (nil? (sp/poll inbox-ch)))
          (finally
            (sp/close close-ch)
            (sp/close inbox-ch)))))))

(t/deftest a-checkpoint-waiting-for-buffer-space-precedes-the-tick
  (let [inbox-ch (sp/chan :buf (sp/fixed-buffer 1))
        monitor  {::controller/lease-ms 30}
        handle   {:submitted-at 0}
        beat     {:type :checkpoint :at 29000000 :progress {:stage :work}}
        tick     {:type :tick :at 31000000}]
    (sp/put! inbox-ch :occupied)
    (let [checkpoint-put (sp/put inbox-ch beat)
          tick-put       (sp/put inbox-ch tick)]
      (t/is (not (.isDone ^CompletableFuture checkpoint-put)))
      (t/is (not (.isDone ^CompletableFuture tick-put)))
      (t/is (= :occupied (sp/take! inbox-ch)))
      (let [handle (#'controller/record-checkpoint monitor handle (sp/take! inbox-ch))]
        (t/is (= 29000000 (:heartbeat-at handle)))
        (let [tick (sp/take! inbox-ch)
              live (#'controller/check-silence monitor {:jobs {:job handle}} (:at tick))]
          (t/is (= handle (get-in live [:jobs :job]))))))))

(t/deftest a-checkpoint-after-the-deadline-does-not-renew-before-a-tick
  (let [monitor {::controller/lease-ms 30}
        handle  {:submitted-at 0}
        event   {:type :checkpoint :at 30000000 :progress {:stage :late}}]
    (t/is (= handle (#'controller/record-checkpoint monitor handle event)))))

(t/deftest an-interrupted-producer-cancels-its-pending-put
  (let [inbox-ch   (sp/chan :buf (sp/fixed-buffer 1))
        close-ch   (sp/chan)
        registered (promise)
        result     (promise)
        watched    (observe-put inbox-ch (fn [_] (deliver registered true)))
        monitor    {::controller/inbox-ch watched ::controller/close-ch close-ch}]
    (sp/put! inbox-ch :occupied)
    (let [^Thread producer
          (px/thread {:virtual true}
            (try
              (#'controller/send-event monitor {:type :checkpoint})
              (catch InterruptedException _
                (deliver result :interrupted))))]
      (try
        (await-value registered)
        (.interrupt producer)
        (t/is (= :interrupted (await-value result)))
        (t/is (= :occupied (sp/take! inbox-ch)))
        (t/is (nil? (sp/poll inbox-ch)))
        (finally
          (sp/close close-ch)
          (sp/close inbox-ch))))))

(t/deftest shutdown-releases-a-producer-waiting-for-buffer-space
  (let [inbox-ch   (sp/chan :buf (sp/fixed-buffer 1))
        close-ch   (sp/chan)
        registered (promise)
        result     (promise)
        watched    (observe-put inbox-ch (fn [_] (deliver registered true)))
        monitor    {::controller/inbox-ch watched ::controller/close-ch close-ch}]
    (sp/put! inbox-ch :occupied)
    (try
      (px/thread {:virtual true}
        (deliver result (#'controller/send-event monitor {:type :checkpoint})))
      (await-value registered)
      (sp/close close-ch)
      (t/is (nil? (await-value result)))
      (t/is (= :occupied (sp/take! inbox-ch)))
      (t/is (nil? (sp/poll inbox-ch)))
      (finally
        (sp/close close-ch)
        (sp/close inbox-ch)))))

(t/deftest shutdown-wins-over-a-send-to-an-available-inbox
  (let [close-ch (sp/chan)
        inbox-ch (sp/chan :buf 1)]
    (sp/close close-ch)
    (t/is (nil? (#'controller/send-event {::controller/close-ch close-ch ::controller/inbox-ch inbox-ch}
                                         {:type :checkpoint})))
    (t/is (nil? (sp/poll inbox-ch)))))
