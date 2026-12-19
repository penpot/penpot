;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.worker.runner
  "Demand-driven execution of PostgreSQL jobs."
  (:require
   [app.common.data :as d]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.metrics :as jobs-metrics]
   [app.metrics :as-alias mtx]
   [app.msgbus :as-alias mbus]
   [app.worker :as wrk]
   [integrant.core :as ig]
   [promesa.exec :as px])
  (:import
   java.sql.SQLException))

(set! *warn-on-reflection* true)

(defn- job-report
  [job]
  (-> job
      (dissoc :attempt-token)
      (update :params
              (fn [params]
                (if (db/pgobject? params)
                  (try
                    (db/decode-json-pgobject params)
                    (catch Exception _
                      (.getValue ^org.postgresql.util.PGobject params)))
                  params)))))

(defn- error-report
  [cause]
  (let [{:keys [type code hint max]} (ex-data cause)]
    (jobs/check-job-error
     (cond-> {:type (or (some-> type keyword) :internal)
              :code (or (some-> code keyword) :failed)
              :hint (or hint (ex-message cause) (str cause))}
       (number? max) (assoc :max max)))))

(defn- get-validated-params
  [definition job]
  (try
    (->> (:params job)
         (jobs/decode-params definition)
         (jobs/validate-params definition))
    (catch Exception cause
      (throw (ex-info "job params failed validation"
                      {:type :assertion :code :data-validation}
                      cause)))))

(defn- failure-outcome
  [{:keys [id name retry-num max-retries replay-safe] :as job} cause]
  (let [{:keys [code] :as data} (ex-data cause)]
    (if (and (not (::wrk/non-retryable data)) (wrk/owner-busy-retry? job data))
      {:status :suspended :error (error-report cause)}
      (do
        (l/err :hint (str "unhandled exception on job " name)
               ::l/context (assoc (cf/logging-context) :params (job-report job))
               :name name
               :job-id (str id)
               :cause cause)
        {:status (if (and replay-safe
                          (< retry-num max-retries)
                          (not (::wrk/non-retryable data))
                          (not (contains? #{:no-job-definition :data-validation} code)))
                   :retry
                   :failed)
         :error (error-report cause)}))))

(defn- execute-job
  [cfg {:keys [id name attempt-no attempt-token] :as job}]
  (try
    (binding [jobs/*job-id* id
              jobs/*attempt-token* attempt-token]
      (jobs/check-active cfg id)
      (let [definition (jobs/get-job-def (::jobs/defs cfg) name)
            params     (get-validated-params definition job)
            context    (jobs/make-context job)
            tpoint     (ct/tpoint)]
        (try
          {:status :completed
           :result ((::jobs/handler definition) context params)}
          (catch AssertionError cause
            (failure-outcome job cause))
          (finally
            (jobs-metrics/record-execution cfg name (inst-ms (tpoint)))
            (jobs-metrics/record-legacy-execution cfg name (inst-ms (tpoint)))))))
    (catch InterruptedException cause
      (throw cause))
    (catch Exception cause
      (if (= :interrupt (:type (ex-data cause)))
        (do (l/dbg :hint "job attempt interrupted" :job-id (str id) :attempt attempt-no)
            {:status :interrupted})
        (failure-outcome job cause)))))

(defn- save-outcome
  [cfg job {:keys [status result error]}]
  (case status
    :interrupted nil
    :completed (if (and (map? result) (contains? result :resource-id))
                 (jobs/complete cfg
                                :job-id (:id job)
                                :result (:result result)
                                :resource-id (:resource-id result))
                 (jobs/complete cfg :job-id (:id job) :result result))
    :failed (jobs/fail cfg (:id job) error)
    :suspended (jobs/retry-job cfg (:id job) (:retry-num job) (ct/in-future "1s") error :noop)
    :retry (let [next-retry (inc (:retry-num job))
                 delay-ms   (* 1000 (bit-shift-left 1 (min 8 (dec next-retry))))
                 scheduled  (ct/plus (ct/now) (ct/duration delay-ms))]
             (jobs/retry-job cfg (:id job) next-retry scheduled error :backoff))))

(defn- run-job
  [cfg job]
  (let [cfg (assoc cfg ::jobs/attempt-token (:attempt-token job))]
    (try
      (let [outcome (execute-job cfg job)]
        (loop []
          (let [retry (try
                        (save-outcome cfg job outcome)
                        false
                        (catch Exception cause
                          (if (or (db/connection-error? cause)
                                  (db/serialization-error? cause)
                                  (and (db/sql-exception? cause)
                                       (= "40P01" (.getSQLState ^SQLException cause))))
                            true
                            (throw cause))))]
            (when retry
              ;; An uncertain completion is not a reason to invoke the handler again.
              (px/sleep (ct/duration "1s"))
              (recur)))))
      (finally
        (jobs/cleanup-throttle (:id job) (:attempt-token job))))))

(defn- start-thread
  [{:keys [::id ::wrk/queue ::wrk/tenant] :as cfg}]
  (px/thread
    {:name (str "penpot/job-runner/" id)}
    (l/inf :hint "started" :id id :tenant tenant :queue queue)
    (try
      (loop [idle-ms 50]
        (when-not (px/interrupted?)
          (let [ran? (try
                       (when-let [job (jobs/claim-next cfg {:tenant tenant :queue queue})]
                         (run-job cfg job)
                         true)
                       (catch InterruptedException cause
                         (throw cause))
                       (catch Exception cause
                         (l/err :hint "unable to claim or settle job"
                                :tenant tenant :queue queue :cause cause)
                         ;; The claim may have committed without a response;
                         ;; do not execute an unconfirmed job.
                         false))]
            (when-not ran?
              (px/sleep (ct/duration (+ idle-ms (rand-int idle-ms)))))
            (recur (if ran? 50 (min 1000 (* 2 idle-ms)))))))
      (catch InterruptedException _)
      (finally
        (l/inf :hint "terminated" :id id :tenant tenant :queue queue)))))

(def ^:private schema:params
  [:map
   [::wrk/parallelism {:optional true} ::sm/int]
   [::wrk/queue :keyword]
   [::wrk/tenant ::sm/text]
   ::jobs/defs
   ::mtx/metrics
   ::db/pool
   ::mbus/msgbus])

(defmethod ig/assert-key ::wrk/runner
  [_ params]
  (assert (sm/check schema:params params)))

(defmethod ig/expand-key ::wrk/runner
  [k v]
  {k (merge {::wrk/parallelism 1} (d/without-nils v))})

(defmethod ig/init-key ::wrk/runner
  [_ {:keys [::db/pool ::wrk/queue ::wrk/parallelism ::wrk/tenant] :as cfg}]
  (if (db/read-only? pool)
    (l/wrn :hint "not started (db is read-only)"
           :tenant tenant :queue queue :parallelism parallelism)
    (mapv #(start-thread (assoc cfg ::id (str (name queue) "/" %)))
          (range parallelism))))

(defmethod ig/halt-key! ::wrk/runner
  [_ threads]
  (run! px/interrupt! threads))
