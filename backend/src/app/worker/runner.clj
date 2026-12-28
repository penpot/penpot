;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.worker.runner
  "Demand-driven execution of PostgreSQL jobs."
  (:require
   [app.common.exceptions :as ex]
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
   [app.worker.controller :as controller]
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
  [cfg {:keys [id name queue attempt-no attempt-token] :as job}
   & [{:keys [heartbeat-sink]}]]
  (try
    (binding [jobs/*job-id* id
              jobs/*attempt-token* attempt-token]
      (let [definition (jobs/get-job-def (::jobs/defs cfg) name)
            params     (get-validated-params definition job)
            context    (jobs/make-context job)]
        (jobs/check-active cfg id)
        (l/trc :hint "job handler started"
               :job-id (str id) :attempt attempt-no :queue queue :name name)
        (let [tpoint (ct/tpoint)]
          (try
            (let [result (binding [jobs/*heartbeat-thread* (Thread/currentThread)
                                   jobs/*heartbeat-sink* heartbeat-sink]
                           ((::jobs/handler definition) context params))]
              {:status :completed :result result})
            (catch AssertionError cause
              (failure-outcome job cause))
            (finally
              (jobs-metrics/record-execution cfg name (inst-ms (tpoint)))
              (jobs-metrics/record-legacy-execution cfg name (inst-ms (tpoint))))))))
    (catch Exception cause
      (if-let [interrupted (ex/instance? InterruptedException cause)]
        (throw interrupted)
        (if (= :interrupt (:type (ex-data cause)))
          (do (l/dbg :hint "job attempt interrupted"
                     :job-id (str id) :attempt attempt-no :queue queue)
              {:status :interrupted})
          (failure-outcome job cause))))))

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
  [cfg {:keys [id attempt-no attempt-token queue] :as job} & [options]]
  (let [cfg     (assoc cfg ::jobs/attempt-token attempt-token)
        outcome (execute-job cfg job options)
        status  (:status outcome)]
    (if (= :interrupted status)
      (l/trc :hint "job outcome will not be written"
             :job-id (str id) :attempt attempt-no :queue queue :outcome status)
      (loop []
        (let [retry (try
                      (let [rows (save-outcome cfg job outcome)]
                        (l/trc :hint "job outcome write returned"
                               :job-id (str id) :attempt attempt-no :queue queue
                               :outcome status :rows-affected rows)
                        false)
                      (catch Exception cause
                        (if (or (db/connection-error? cause)
                                (db/serialization-error? cause)
                                (and (db/sql-exception? cause)
                                     (= "40P01" (.getSQLState ^SQLException cause))))
                          (do
                            (l/dbg :hint "retrying job outcome write"
                                   :job-id (str id) :attempt attempt-no :queue queue
                                   :outcome status :error-class (.getName (class cause)))
                            true)
                          (throw cause))))]
          (when retry
            ;; An uncertain completion is not a reason to invoke the handler again.
            (px/sleep (ct/duration "1s"))
            (recur)))))))

(def ^:private schema:params
  [:map
   [::wrk/queues [:map-of :keyword ::sm/int]]
   [::wrk/tenant ::sm/text]
   ::wrk/executor
   ::jobs/defs
   ::mtx/metrics
   ::db/pool
   ::mbus/msgbus])

(defmethod ig/assert-key ::wrk/runners
  [_ params]
  (assert (sm/check schema:params params)))

(defmethod ig/init-key ::wrk/runners
  [_ {:keys [::db/pool ::wrk/tenant] :as cfg}]
  (let [cfg (if (db/read-only? pool)
              (do
                (l/wrn :hint "job dispatchers not started (db is read-only)" :tenant tenant)
                (assoc cfg ::wrk/queues {}))
              cfg)]
    (controller/start cfg run-job)))

(defmethod ig/halt-key! ::wrk/runners
  [_ controller]
  (controller/stop controller))
