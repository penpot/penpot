;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.consumer.worker
  "The consumer of the backend `:exporter` queue.

  K pollers run in parallel, each one owning its Redis connection: the
  blocking BLPOP of a poller holds that connection for the whole wait,
  and the poller does not come back to the queue until the job it
  claimed has settled, so the connection is both the semaphore of the
  slot and the backpressure — nothing the queue receives can appear
  twice taken, and no process ever runs more exports than it has
  connections.

  The dispatcher pushes `[job-id, scheduled-at]` as JSON into
  `penpot.worker.queue:<tenant>:exporter`. Corrupt payloads are logged
  and dropped; a Redis hiccup is a lost turn, not a lost job: the
  poller waits a bit and pops again (what was already delivered is
  claimed, and the loop does not stop the process). Stopping falls the
  running flag and waits up to the turn timeout for pollers before
  quitting connections. The worker attempts to return a payload received
  after stop unless force-disconnect already occurred; a late BLPOP
  response after force is discarded.

  The worker is a system component (`:exporter.consumer/worker`): its
  config carries the queue knobs (`:concurrency`, `:queue-key`, the
  `:connect` factory) and the `:renderer` it renders through (the
  `:exporter/renderer` service, injected by ref). There are no promesa
  chains in this namespace."
  (:require
   ["ioredis" :as redis]
   [app.common.export :as export]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.types.job :as ctj]
   [exporter.config :as cf]
   [exporter.consumer :as consumer]
   [exporter.consumer.api :as api]
   [exporter.consumer.config :as ccfg]
   [exporter.utils.system :as system]))

(def ^:private poll-timeout-s 5)
(def ^:private reconnect-delay-ms 1000)
(def ^:private drain-poll-ms 100)

(def ^:private decode-params
  (sm/decoder export/schema:internal-params sm/json-transformer))

(def ^:private valid-params?
  (sm/validator export/schema:internal-params))
(def ^:private default-shutdown-grace-ms 30000)

(defn- wait-retry
  [handle]
  (js/Promise.
   (fn [resolve]
     (let [cancel (atom nil)
           timer  (js/setTimeout
                   (fn []
                     (swap! (:retries handle) disj @cancel)
                     (resolve nil))
                   reconnect-delay-ms)]
       (reset! cancel
               (fn []
                 (js/clearTimeout timer)
                 (swap! (:retries handle) disj @cancel)
                 (resolve nil)))
       (swap! (:retries handle) conj @cancel)))))

(defn- cancel-retries
  [handle]
  (when-let [retries (:retries handle)]
    (doseq [cancel @retries]
      (cancel))))

(defn- wait-for-turn
  [handle turn-ms]
  (let [timer   (atom nil)
        timeout (js/Promise. (fn [resolve]
                               (reset! timer (js/setTimeout resolve turn-ms))))
        loops   (js/Promise.allSettled @(or (:loops handle) (atom [])))
        waits   (cond-> [loops timeout]
                  (:forced handle) (conj (:forced handle)))]
    (.finally (js/Promise.race (clj->js waits))
              (fn [] (js/clearTimeout @timer)))))

(defn read-payload
  "The JSON payload of the dispatcher: `job-id` and the `scheduled-at`
  of the row when it was pushed, decoded against the shape both sides
  share (`app.common.types.job`). Anything else is a corrupt payload:
  none, and the caller drops it."
  [payload]
  (try
    (let [decoded (js->clj (js/JSON.parse payload))]
      ;; `sm/decoder` hands an invalid value back untouched, so the shape
      ;; is checked first: a payload that is not the pair is dropped, not
      ;; turned into a claim with nil ids.
      (if (ctj/valid-queue-payload? decoded)
        (let [[job-id scheduled-at] (ctj/decode-queue-payload decoded)]
          {:job-id job-id :scheduled-at scheduled-at})
        (throw (ex-info "unexpected queue payload" {:payload decoded}))))
    (catch :default cause
      (l/warn :hint "corrupt queue payload dropped"
              :payload (str payload) :cause cause)
      nil)))

(defn ^:async process
  "One payload of the queue: claim the job, and when the backend gives
  it to this poller, run the export to its settle. `skip` means
  something else won it (or it is gone): the payload is dropped, with
  the state the backend says."
  [cfg {:keys [job-id scheduled-at]}]
  (let [answer (await (api/claim-job job-id scheduled-at))]
    (case (:action answer)
      :skip
      (l/info :hint "skipping job" :job-id (str job-id)
              :name (:name answer) :status (:status answer))

      :run
      (when-not (some-> (:stop-forced cfg) deref)
        (let [params (decode-params (:params answer))]
          (when-not (and (= "export-assets" (:name answer))
                         (valid-params? params))
            (throw (ex-info "invalid claim response" {:job-id job-id})))
          (l/info :hint "running job" :job-id (str job-id) :name (:name answer))
          (await (consumer/run-export (:renderer cfg) (:exporter/tmpdir cfg)
                                      {:job-id job-id :register-force (:register-force cfg)}
                                      params))
          (l/info :hint "job settled" :job-id (str job-id))
          nil))

      (throw (ex-info "invalid claim response" {:job-id job-id})))))

;; ---- THE POLLER

(defn ^:async poll-once
  "One turn: pop the queue, claim what came, and wait for the settle.
  An empty pop and a dropped payload both resolve; a claimed job is
  awaited the whole run. For a payload popped after stop, the worker
  attempts LPUSH unless force-disconnect has already occurred; a late
  BLPOP response after force is discarded."
  [handle conn key on-payload]
  (let [answer  (await (.blpop ^js conn key poll-timeout-s))
        payload (second answer)]
    (if (and (some? payload) (not @(:running handle)))
      (do
        (when-not (some-> (:disconnected handle) deref)
          (await (.lpush ^js conn key payload))
          (l/info :hint "payload handed back to the queue" :key key))
        nil)
      (let [claim (when (some? payload) (read-payload payload))]
        (when (some? claim)
          (await (on-payload claim))
          nil)))))

(defn- ^:async poll-loop
  "The wait of one poller, turn after turn, until the handle stops. A
  failed turn (Redis down, a bug) is logged, never allowed to end the
  loop; a delay keeps the retry from spinning while the connection
  rebuilds. An explicit loop, not recursion: a self-call under `await`
  would retain one async frame per turn on a process that lives for
  weeks."
  [handle conn key on-payload]
  (loop []
    (when @(:running handle)
      (try
        (await (poll-once handle conn key on-payload))
        (catch :default cause
          (l/error :hint "poller turn failed" :key key :cause cause)
          (when @(:running handle)
            (await (wait-retry handle)))))
      (recur))))

(defn- open-connection
  "One Redis connection of one poller. ioredis reconnects on its own
  strategy, so a fallen Redis comes back with this process doing
  nothing but wait (and the failed pop comes right after)."
  []
  (new redis/default (cf/get :redis-uri)))

;; ---- THE START

(declare force-disconnect)

(defn register-force
  "Register a callback until the job settles. Invoke it immediately if
  the worker was already forced. Returns an unregister function."
  [handle callback]
  (if @(:disconnected handle)
    (do (callback) (constantly nil))
    (do
      (swap! (:force-handlers handle) conj callback)
      (fn [] (swap! (:force-handlers handle) disj callback)))))

(defn ^:async start
  "Launches the pollers over the queue and resolves the handle their
  `stop` needs. In the production system, tmpdir initializes first and
  removes managed entries older than the TTL, except those still tracked
  by active jobs."
  [{:keys [concurrency queue-key connect] :as cfg}]
  (let [generation (api/current-generation)
        running    (atom true)
        inflight   (atom 0)
        force      (atom nil)
        forced     (js/Promise. (fn [resolve] (reset! force resolve)))
        handle     {:running running :conns (atom []) :loops (atom [])
                    :inflight inflight :retries (atom #{})
                    :stop-promise (atom nil) :disconnected (atom false)
                    :force-handlers (atom #{})
                    :stopped (atom false)
                    :forced forced :force @force}
        on-payload (^:async fn [claim]
                     (swap! inflight inc)
                     (try
                       (await (api/with-generation
                                generation
                                #(process (assoc cfg
                                                 :stop-forced (:disconnected handle)
                                                 :register-force (partial register-force handle))
                                          claim)))
                       (finally
                         (swap! inflight dec))))
        open       (or connect open-connection)
        k          (or concurrency (ccfg/concurrency))]
    (l/info :hint "worker started" :pollers k :queue queue-key)
    (try
      (doseq [_ (range k)]
        (let [conn (open)
              _    (swap! (:conns handle) conj conn)
              loop (.catch (poll-loop handle conn queue-key on-payload)
                           (fn [cause]
                             (l/error :hint "poller failed" :key queue-key :cause cause)))]
          (swap! (:loops handle) conj loop)))
      handle
      (catch :default cause
        (reset! running false)
        (cancel-retries handle)
        (force-disconnect handle)
        (throw cause)))))

(defn- ^:async drain-inflight
  [handle deadline]
  (let [inflight (or (:inflight handle) (atom 0))]
    (when (and (pos? @inflight)
               (< (js/Date.now) deadline)
               (not (some-> (:disconnected handle) deref)))
      (let [timer (atom nil)
            tick  (js/Promise. (fn [resolve]
                                 (reset! timer (js/setTimeout resolve drain-poll-ms))))
            waits (cond-> [tick]
                    (:forced handle) (conj (:forced handle)))]
        (try
          (await (js/Promise.race (clj->js waits)))
          (finally
            (js/clearTimeout @timer))))
      (await (drain-inflight handle deadline)))))

(defn force-disconnect
  "Interrupt Redis connections and notify active jobs during stop.
  Pending Redis replies may be lost."
  [handle]
  (when @(:running handle)
    (throw (ex-info "worker must be stopping before disconnect" {})))
  (when (compare-and-set! (:disconnected handle) false true)
    (let [handlers @(:force-handlers handle)]
      (reset! (:force-handlers handle) #{})
      (doseq [handler handlers]
        (try
          (handler)
          (catch :default cause
            (l/warn :hint "job force callback failed" :cause cause)))))
    (doseq [conn @(:conns handle)]
      (try
        (.catch (js/Promise.resolve (.disconnect ^js conn))
                (fn [cause]
                  (l/warn :hint "redis disconnect failed" :cause cause)))
        (catch :default cause
          (l/warn :hint "redis disconnect failed" :cause cause))))
    ((:force handle) nil)))

(defn- ^:async stop-worker
  [handle {:keys [grace-ms turn-ms]
           :or {grace-ms default-shutdown-grace-ms
                turn-ms (* 1000 (inc poll-timeout-s))}}]
  (when (and (some? handle)
             (compare-and-set! (:running handle) true false))
    (cancel-retries handle)
    (await (wait-for-turn handle turn-ms))
    (when-not (some-> (:disconnected handle) deref)
      (let [quits (js/Promise.allSettled
                   (mapv (fn [conn] (.quit ^js conn)) @(:conns handle)))]
        (if-let [forced (:forced handle)]
          (await (js/Promise.race #js [quits forced]))
          (await quits))))
    (await (drain-inflight handle (+ (js/Date.now) grace-ms)))
    nil))

(defn stop
  "Stops intake and waits up to the turn timeout for pollers before
  quitting connections. The worker attempts to return a payload received
  after stop unless force-disconnect has occurred; a late BLPOP response
  after force is discarded. Waits up to the grace period for in-flight
  runs; force-disconnect can interrupt that wait.
  Concurrent calls share the same stop promise."
  ([handle] (stop handle nil))
  ([handle opts]
   (if-let [result (:stop-promise handle)]
     (or @result
         (let [stopping (.finally (stop-worker handle opts)
                                  (fn [] (reset! (:stopped handle) true)))]
           (reset! result stopping)
           stopping))
     (stop-worker handle opts))))

(defmethod system/init-key ::consumer/worker
  [_ cfg]
  (start cfg))

(defmethod system/halt-key ::consumer/worker
  [_ handle]
  (stop handle))
