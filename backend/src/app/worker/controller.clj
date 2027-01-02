;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You may obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.worker.controller
  "Local admission and lease supervision for internal PostgreSQL runners."
  (:require
   [app.common.data :as d]
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.jobs :as jobs]
   [app.jobs.metrics :as metrics]
   [app.worker :as-alias wrk]
   [promesa.core :as p]
   [promesa.exec :as px]
   [promesa.exec.csp :as sp]))

(set! *warn-on-reflection* true)

(def ^:private signal-tick-ms 50)
(def ^:private nanos-per-ms 1000000)

(defn- monotonic-now
  "Read the process-local clock for measuring elapsed time, not wall time."
  []
  (System/nanoTime))

(defn- elapsed-ms
  "Return the whole milliseconds between two monotonic clock readings."
  [start now]
  (quot (unchecked-subtract (long now) (long start)) nanos-per-ms))

(defn- attempt-ref
  "Identify the execution a notice belongs to as [job-id attempt-no]."
  [{:keys [id attempt-no]}]
  [id attempt-no])

(defn- send-event
  "Send an event to the controller, waiting for inbox space but not a reply.
  Return the send result, or nil if shutdown wins the selection."
  [{::keys [inbox-ch close-ch]} event]
  (let [[sent port-ch] (sp/alts! [close-ch [inbox-ch event]] :priority true)]
    (when (identical? port-ch inbox-ch)
      sent)))

(defn- post-event
  "Register a notice without waiting for inbox space or a reply.
  Return the selection promise; shutdown can end a pending send."
  [{::keys [inbox-ch close-ch]} event]
  (sp/alts [close-ch [inbox-ch event]] :priority true))

(defn- get-last-signal-at
  "Return the heartbeat's emission time, or the submission time before the
  handler sends its first heartbeat."
  [{:keys [heartbeat-at submitted-at]}]
  (or heartbeat-at submitted-at))

(defn- running-with-signal?
  "Check whether a local attempt is still within its silence limit.
  This does not check the persisted lease or token."
  [{::keys [lease-ms]} local-attempt now]
  (< (elapsed-ms (get-last-signal-at local-attempt) now) lease-ms))

(defn- record-checkpoint
  "Update the local heartbeat time and replace pending progress if supplied.
  Ignore a checkpoint emitted after the silence limit."
  [monitor local-attempt {:keys [at progress]}]
  (if (running-with-signal? monitor local-attempt at)
    (cond-> (assoc local-attempt :heartbeat-at at)
      (some? progress) (assoc :pending-progress progress))
    local-attempt))

(defn- run-attempt
  "Run a claimed job through the runner. Its heartbeat sink sends checkpoint
  events to the controller; the runner writes the outcome to PostgreSQL."
  [{::keys [run-job] :as monitor} {:keys [id attempt-no queue] :as job}]
  (let [attempt (attempt-ref job)]
    (try
      (run-job monitor job
               {:heartbeat-sink (fn [progress]
                                  (send-event monitor {:type :checkpoint :attempt attempt
                                                       :at (monotonic-now) :progress progress}))})
      (catch InterruptedException _
        (l/dbg :hint "job attempt interrupted"
               :job-id (str id) :attempt attempt-no :queue queue))
      (catch Throwable cause
        ;; FutureTask captures failures; log them even though nobody waits on the future.
        (l/err :hint "unable to run a controlled attempt"
               :job-id (str id) :attempt attempt-no :queue queue :cause cause)))))

(defn- return-permit
  "Return one slot to its queue without waiting. Fail if the channel cannot
  accept the permit."
  [permit-ch queue]
  (when-not (sp/offer permit-ch :permit)
    (throw (ex-info "unable to return a job queue permit" {:queue queue}))))

(defn- start-job
  "Submit a claimed job with the queue permit taken by the dispatcher.
  Return the local attempt stored under the job ID in the controller's :jobs:

    {:claim {:id job-id :attempt-no n :attempt-token token
             :queue stored-queue-name :tenant tenant}
     :queue queue-key
     :task task
     :submitted-at submitted-at
     :stop-at stop-at}

  The claim identifies the execution in PostgreSQL. The task is the FutureTask
  the controller can interrupt. The timing fields use the monotonic clock;
  :stop-at is a volatile holding nil until a stop is requested.
  `record-checkpoint` adds :heartbeat-at and, when supplied, :pending-progress.

  When FutureTask.run returns, the callback posts :exited and returns the
  permit without consulting the local job map. If submission fails, it
  posts :submission-rejected instead."
  [{::wrk/keys [executor] :as monitor} queue permit-ch job]
  (let [attempt       (attempt-ref job)
        task          (px/future-task #(run-attempt monitor job))
        submitted-at  (monotonic-now)
        stop-at       (volatile! nil)]
    (->> (px/run executor #(.run task))
         (p/fnly (fn [_ cause]
                   (if cause
                     (post-event monitor {:type :submission-rejected :attempt attempt :queue queue
                                          :cause cause :stop-at stop-at})
                     (do
                       (post-event monitor {:type :exited :attempt attempt :queue queue
                                            :at (monotonic-now) :stop-at stop-at})
                       (return-permit permit-ch queue))))))

    {:submitted-at submitted-at
     :queue queue
     :task task
     :stop-at stop-at
     :claim (select-keys job [:id :attempt-no :attempt-token :queue :tenant])}))

(defn- request-stop
  "Record when interruption was requested and submit it to the shared executor.
  Do not wait for the task to exit or release its permit."
  [cfg {:keys [task stop-at queue]} now]
  (vreset! stop-at now)
  (metrics/adjust-controller-slots cfg queue "stopping" 1)
  ;; Interrupting a handler can close its NIO channel on the caller's thread.
  (px/exec (::wrk/executor cfg) #(p/abort task)))

(defn- check-silence
  "Request interruption for silent jobs and remove them from the local map.
  Their tasks keep their permits until they exit."
  [monitor state now]
  (update state :jobs
          (fn [jobs]
            (reduce-kv (fn [jobs job-id local-attempt]
                         (if (running-with-signal? monitor local-attempt now)
                           jobs
                           (let [{:keys [attempt-no queue]} (:claim local-attempt)]
                             (l/dbg :hint "job attempt exceeded its silence limit"
                                    :job-id (str job-id) :attempt attempt-no :queue queue
                                    :silence-ms (elapsed-ms (get-last-signal-at local-attempt) now))
                             (request-stop monitor local-attempt now)
                             (dissoc jobs job-id))))
                       jobs jobs))))

(defn- report-attempt-state
  "Notify the controller of lease loss or settlement. Other outcomes do not
  require a controller event."
  [monitor claim state]
  (case state
    :lost (post-event monitor {:type :lease-lost :attempt (attempt-ref claim)})
    :finished (post-event monitor {:type :attempt-finished :attempt (attempt-ref claim)})
    nil))

(defn- supervise-observed
  "Compare the local attempt's stored claim with the job's current execution state.

  Send `:attempt-finished` when the same attempt is completed, failed or in retry
  without a lease or token, except when reconciliation queued a retry after
  lease expiry. Send `:lease-lost` when the attempt lost its authorization.

  For a running attempt, confirm an apparently expired lease under the row lock.
  Otherwise try to renew in the second half of the lease if the handler has sent
  a heartbeat. Under the lock, `jobs/check-and-update-attempt` rechecks the
  token, lease and renewal window, and the callback rechecks the silence limit.

  Return nil if no check or renewal is needed. Progress and permits are handled
  elsewhere."
  [{::keys [half-lease] :as monitor}
   {:keys [claim heartbeat-at] :as local-attempt}
   {:keys [lease-until attempt-at] :as job-state}]
  (let [claim-status (jobs/classify-attempt-claim claim job-state)
        outcome      (cond
                       (not= :running claim-status)
                       claim-status

                       (not (and lease-until (ct/is-after? lease-until attempt-at)))
                       (jobs/check-and-update-attempt monitor claim {})

                       (and heartbeat-at
                            (not (ct/is-after? lease-until (ct/plus attempt-at half-lease))))
                       (let [start  (monotonic-now)
                             result (jobs/check-and-update-attempt
                                     monitor claim {:half-lease half-lease
                                                    :renew-before #(running-with-signal? monitor local-attempt (monotonic-now))})]
                         (metrics/record-controller-renewal monitor (:queue claim) result
                                                            (elapsed-ms start (monotonic-now)))
                         result))]
    (report-attempt-state monitor claim outcome)
    outcome))

(defn- persist-progress
  "Try once to write the progress sample handed to this observation.
  Check silence before opening the transaction. PostgreSQL rechecks the
  claim and lease before accepting the sample.
  A skipped or failed write does not put the sample back in local state."
  [monitor {:keys [claim pending-progress] :as local-attempt}]
  (when (and (some? pending-progress)
             (running-with-signal? monitor local-attempt (monotonic-now)))
    (let [outcome (jobs/check-and-update-attempt monitor claim {:progress pending-progress})]
      (report-attempt-state monitor claim outcome))))

(def ^:private xf:map-key
  (map key))

(defn- observe-attempts
  "Check jobs-to-check, a map of {job-id local-attempt}, against PostgreSQL.
  See `start-job` for the shape of a local attempt. Check claims and leases in
  lease order before trying any progress writes."
  [monitor jobs-to-check]
  (let [job-ids    (into [] xf:map-key jobs-to-check)
        job-states (jobs/get-job-execution-states monitor job-ids)

        eligible   (->> jobs-to-check
                        (sort-by (fn [[id]] (:lease-until (get job-states id))))

                        ;; Collect the local attempts that neither lost their
                        ;; claim nor settled. Keep just the maps: :claim already
                        ;; holds the job ID needed to try writing progress.
                        (reduce (fn [eligible [id local-attempt]]
                                  (let [job-state (get job-states id)
                                        outcome   (supervise-observed monitor local-attempt job-state)]
                                    (cond-> eligible
                                      (not (contains? #{:lost :finished} outcome))
                                      (conj local-attempt))))
                                []))]

    (doseq [local-attempt eligible]
      (persist-progress monitor local-attempt))))

(defn- start-observation
  "Run one PostgreSQL pass for :jobs-to-check. The :due-at timestamp is only
  for measuring scheduling lag. Return a channel that closes without a value
  when the pass ends, including after a handled database error."
  [{::wrk/keys [tenant] :as monitor} {:keys [jobs-to-check due-at]}]
  (sp/go-chan
   (let [start (monotonic-now)]
     (l/trc :hint "job observation pass started"
            :tenant tenant :attempts (count jobs-to-check))
     (metrics/record-controller-db monitor :lag (max 0 (elapsed-ms due-at start)))
     (try
       (observe-attempts monitor jobs-to-check)
       (catch InterruptedException _)
       (catch Exception cause
         (l/dbg :hint "job observation pass failed"
                :tenant tenant :error-class (str (class cause))))
       (finally
         (let [duration-ms (elapsed-ms start (monotonic-now))]
           (metrics/record-controller-db monitor :pass duration-ms)
           (l/trc :hint "job observation pass ended"
                  :tenant tenant :duration-ms duration-ms))))
     nil)))

(defn- start-observer
  "Run at most one PostgreSQL pass at a time. While it runs, keep only the
  latest message from ::observation-ch as current-observation. This is the
  work to run next, not the pass already running. On shutdown, discard it
  without waiting for that pass."
  [{::keys [close-ch observation-ch] :as monitor}]
  (sp/go-loop [current-observation nil
               done-ch             nil]
    (let [ports           (cond-> [close-ch observation-ch]
                            done-ch (conj done-ch))
          [value port-ch] (sp/alts! ports :priority true)]
      (cond
        ;; Shutdown: ignore the value and drop the pending observation.
        (identical? port-ch close-ch)
        nil

        ;; value contains the jobs to check: {:jobs-to-check {job-id local-attempt}
        ;;                                    :due-at poll-time}.
        (identical? port-ch observation-ch)
        (if done-ch
          (recur value done-ch)
          (recur nil (when (seq (:jobs-to-check value))
                       (start-observation monitor value))))

        ;; The database pass is done. It does not return a value.
        (identical? port-ch done-ch)
        (recur nil (when (seq (:jobs-to-check current-observation))
                     (start-observation monitor current-observation)))))))

(defn- sample-signal-age
  "Record how long current local jobs have gone without a heartbeat."
  [cfg jobs]
  (let [now (monotonic-now)]
    (doseq [{:keys [claim] :as local-attempt} (vals jobs)
            :let [signal-at (get-last-signal-at local-attempt)]
            :when signal-at]
      (metrics/record-controller-signal-age cfg (:queue claim) (elapsed-ms signal-at now)))))

(defn- schedule-observation
  "When polling is due, offer the current local jobs to the observer and
  remove the handed-off progress samples from local state. Do not wait for
  PostgreSQL or keep samples for a later pass."
  [{::keys [poll-ms observation-ch] :as monitor} {:keys [next-poll jobs] :as state} now]
  (if (< now next-poll)
    state
    (do
      (sample-signal-age monitor jobs)
      ;; An empty observation also replaces pending work for attempts that have exited.
      (sp/offer observation-ch {:jobs-to-check jobs :due-at next-poll})
      ;; The observation owns these best-effort samples now, even if it is replaced.
      (-> state
          (update :jobs update-vals #(dissoc % :pending-progress))
          (assoc :next-poll (+ now (* poll-ms nanos-per-ms)))))))

(defn- handle-event
  "Apply one controller event to the loop state, or return nil to keep it.
  The :jobs map holds the current local attempt per job ID. An attempt notice
  can change that entry only if its attempt number still matches. Exit
  notices count task completion even after their local entry is gone."
  [{::keys [close-ch] :as monitor}
   {:keys [queues jobs] :as state}
   event]
  (let [[job-id attempt-no] (:attempt event)
        local-attempt      (get jobs job-id)
        current?           (and local-attempt (= attempt-no (get-in local-attempt [:claim :attempt-no])))]
    (case (:type event)
      :job
      (let [{:keys [queue job]} event
            id                  (:id job)
            previous            (get jobs id)
            permit-ch           (:permit-ch (get queues queue))]
        ;; A new claim supersedes the previous local claim, even before the
        ;; observer notices. The old task still owns its own permit.
        (when previous
          (request-stop monitor previous (monotonic-now)))

        (metrics/adjust-controller-slots monitor queue "occupied" 1)
        (update state :jobs assoc id (start-job monitor queue permit-ch job)))

      :checkpoint
      (when current?
        (update state :jobs assoc job-id (record-checkpoint monitor local-attempt event)))

      :tick
      (schedule-observation monitor (check-silence monitor state (:at event)) (monotonic-now))

      :lease-lost
      (when current?
        (l/dbg :hint "job attempt lost its lease"
               :job-id (str job-id) :attempt attempt-no :queue (d/name (:queue local-attempt)))
        (request-stop monitor local-attempt (monotonic-now))
        (update state :jobs dissoc job-id))

      :attempt-finished
      (when current?
        (update state :jobs dissoc job-id))

      :submission-rejected
      (let [{:keys [queue cause stop-at]} event]
        (metrics/adjust-controller-slots monitor queue "occupied" -1)
        (when @stop-at
          (metrics/adjust-controller-slots monitor queue "stopping" -1))
        (l/wrn :hint "job executor rejected attempt; closing admission"
               :job-id (str job-id) :attempt attempt-no :queue (d/name queue) :cause cause)
        (sp/close close-ch)
        (when current?
          (update state :jobs dissoc job-id)))

      :exited
      (let [{:keys [queue at stop-at]} event]
        (l/trc :hint "job attempt exited"
               :job-id (str job-id) :attempt attempt-no :queue (d/name queue))
        (metrics/adjust-controller-slots monitor queue "occupied" -1)
        (when-let [requested-at @stop-at]
          (metrics/adjust-controller-slots monitor queue "stopping" -1)
          (metrics/record-controller-stop monitor queue (elapsed-ms requested-at at)))
        (when current?
          (update state :jobs dissoc job-id)))

      nil)))

(defn- start-event-loop
  "Run the controller loop with all queue channels in place. The loop owns
  the local job map and applies events in inbox order until shutdown."
  [{::keys [inbox-ch close-ch] ::wrk/keys [tenant] :as monitor} queues]
  (let [now (monotonic-now)]
    (->> (sp/go-loop [state {:queues queues :jobs {} :next-poll now}]
           (let [[event port-ch] (sp/alts! [close-ch inbox-ch] :priority true)]
             (when-not (identical? port-ch close-ch)
               (let [state' (handle-event monitor state event)]
                 (recur (or state' state))))))
         (p/fnly (fn [_ cause]
                   (sp/close close-ch)
                   (sp/close inbox-ch)
                   (if cause
                     (l/err :hint "job controller event loop failed" :tenant tenant :cause cause)
                     (l/inf :hint "job controller event loop stopped" :tenant tenant)))))))

(defn- start-tick-loop
  "Send ticks for silence checks and observation scheduling until shutdown."
  [poll-ms inbox-ch close-ch]
  (let [interval-ms (min signal-tick-ms poll-ms)
        make-msg    (fn []
                      {:type :tick :at (monotonic-now)})]

    (l/dbg :hint "job ticker started" :interval-ms interval-ms)

    (->> (sp/go-loop []
           (px/sleep interval-ms)
           (let [[_ port-ch] (sp/alts! [close-ch [inbox-ch (make-msg)]] :priority true)]
             (when-not (identical? port-ch close-ch)
               (recur))))
         (p/fnly (fn [_ cause]
                   (if cause
                     (l/err :hint "job ticker failed" :cause cause)
                     (l/dbg :hint "job ticker stopped")))))))

(defn- dispatch-queue
  "Claim jobs for one queue only when a local permit is available. Hand the
  permit to the controller with a confirmed claim. If no claim is confirmed,
  return the permit and back off before polling again. An interruption ends
  the dispatcher instead of polling again."
  [{::keys [close-ch] ::wrk/keys [tenant] :as monitor} queue permit-ch]
  (let [initial-delay 50]
    (l/dbg :hint "job dispatcher started" :tenant tenant :queue (d/name queue))
    (->> (sp/go-loop [idle-ms initial-delay]
           (let [[_ port-ch] (sp/alts! [close-ch permit-ch] :priority true)]
             (when (identical? port-ch permit-ch)
               (if-let [job (try
                              (jobs/claim monitor {:tenant tenant :queue queue})
                              (catch InterruptedException cause
                                (throw cause))
                              (catch Exception cause
                                (l/err :hint "unable to claim a controlled attempt"
                                       :tenant tenant :queue (d/name queue) :cause cause)
                                nil))]
                 (do
                   (l/trc :hint "job claim confirmed"
                          :job-id (str (:id job)) :attempt (:attempt-no job) :queue (d/name queue))
                   ;; Delivering the event transfers the permit to the controller.
                   (when (send-event monitor {:type :job :queue queue :job job})
                     (recur initial-delay)))
                 (do
                   (return-permit permit-ch queue)
                   (let [delay-ms (+ idle-ms (rand-int idle-ms))]
                     (when (= idle-ms initial-delay)
                       (l/trc :hint "job dispatcher entered backoff"
                              :tenant tenant :queue (d/name queue) :delay-ms delay-ms
                              :reason :no-confirmed-claim))
                     (px/sleep delay-ms))
                   (recur (min 1000 (* 2 idle-ms))))))))
         (p/fnly (fn [_ cause]
                   (if (and cause (not (instance? InterruptedException cause)))
                     (l/err :hint "job dispatcher failed" :tenant tenant :queue (d/name queue) :cause cause)
                     (l/dbg :hint "job dispatcher stopped" :tenant tenant :queue (d/name queue))))))))

(defn- start-queue
  "Fill a queue's permit channel before starting its dispatcher.
  Return the channel in the initial queue state for the event loop."
  [monitor queue capacity]
  (let [permit-ch (if (pos? capacity)
                    (sp/chan :buf (sp/fixed-buffer capacity))
                    (sp/chan))]
    (metrics/record-controller-capacity monitor queue 0 0)

    (dotimes [_ capacity]
      (return-permit permit-ch queue))

    (dispatch-queue monitor queue permit-ch)

    {:permit-ch permit-ch}))

(defn start
  "Start the controller for the runner queues in cfg.
  Use ::wrk/queues to build the queue channels and pass them to the event loop.
  Return the remaining cfg extended with the controller's channels, timing
  settings and event loop."
  [{::wrk/keys [queues] :as cfg} run-job]
  (let [lease    (inst-ms (cf/get-jobs-lease))
        poll-ms  (max 1 (min 1000 (quot lease 3)))
        inbox-ch (sp/chan :buf (sp/fixed-buffer 64))
        close-ch (sp/chan)
        monitor  (assoc (dissoc cfg ::wrk/queues)
                        ::run-job run-job
                        ::inbox-ch inbox-ch
                        ::close-ch close-ch
                        ::observation-ch (sp/chan :buf (sp/sliding-buffer 1))
                        ::lease-ms lease
                        ::half-lease (ct/duration (quot lease 2))
                        ::poll-ms poll-ms)]
    (try
      (l/inf :hint "starting job controller"
             :tenant (::wrk/tenant cfg) :queue-capacities queues :lease-ms lease)

      (start-tick-loop poll-ms inbox-ch close-ch)
      (start-observer monitor)

      ;; Dispatchers may already have sent jobs. Start the loop with all
      ;; queue channels in place before it handles any job.
      (let [queue-state (reduce-kv
                         (fn [state queue capacity]
                           (assoc state queue (start-queue monitor queue capacity)))
                         {} queues)]
        (assoc monitor ::loop (start-event-loop monitor queue-state)))

      (catch Throwable cause
        (sp/close close-ch)
        (sp/close inbox-ch)
        (throw cause)))))

(defn stop
  "Close the controller's shutdown channel. Do not cancel or wait for work
  already submitted to the executor or PostgreSQL."
  [{::keys [close-ch] ::wrk/keys [tenant]}]
  (l/dbg :hint "job controller close requested" :tenant tenant)
  (sp/close close-ch))
