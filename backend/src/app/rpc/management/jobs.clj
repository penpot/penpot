;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.management.jobs
  "Durable job management for the external exporter worker. The management
  route authenticates the exporter shared key. The server selects the jobs
  that key can claim, and each write requires proof of the active attempt."
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.loggers.audit :as-alias audit]
   [app.rpc :as-alias rpc]
   [app.rpc.doc :as doc]
   [app.storage.schema :as stsch]
   [app.util.services :as sv]))

(def ^:private allowed-shared-key-ids
  "Only the exporter worker claims and settles durable jobs today."
  #{:exporter})

(defn- get-exporter-scope
  []
  {:tenant (cf/get :tenant)
   :queue :exporter
   :names #{"export-assets"}})

(defn- with-exporter-scope
  [cfg]
  (assoc cfg ::jobs/attempt-scope (get-exporter-scope)))

(def ^:private schema:mutation-result
  [:map {:title "job-mutation-result" :closed true}
   [:action [:enum :run :skip]]])

(defn- mutation-result
  [writes]
  (if (pos? writes)
    {:action :run}
    {:action :skip}))

;; Job transitions record their own durable events. Do not add RPC audit
;; events that would capture attempt tokens from request params.

;; ---- RPC METHOD: CLAIM-JOB

(def ^:private schema:claim-job-params
  [:map {:title "claim-job-params" :closed true}])

(def ^:private schema:claim-job-result
  [:or {:title "claim-job-result"}
   [:map {:closed true}
    [:action [:enum :skip]]]
   [:map {:closed true}
    [:action [:enum :run]]
    [:job-id ::sm/uuid]
    [:name ::sm/text]
    [:params :any]
    [:attempt-no ::sm/int]
    [:attempt-token ::sm/uuid]]])

(sv/defmethod ::claim-job
  "Claim the next job for this worker, or return :skip if none is ready.
  Keep the returned attempt-token private and use it to renew or settle the
  claimed attempt. If the response is lost, a later claim does not recover
  its token. The params are plain JSON, not decoded by the job-def."
  {::doc/added "2.20"
   ::sm/params schema:claim-job-params
   ::sm/result schema:claim-job-result
   ::audit/skip true
   ::rpc/auth false
   ::rpc/schema-only-validation-error true
   ::rpc/allowed-shared-keys allowed-shared-key-ids}
  [cfg _]
  (if-let [{:keys [id name params attempt-no attempt-token]}
           (jobs/claim-next cfg (get-exporter-scope))]
    {:action :run
     :job-id id
     :name name
     :params (cond-> params (db/pgobject? params) db/decode-json-pgobject)
     :attempt-no attempt-no
     :attempt-token attempt-token}
    {:action :skip}))

;; ---- RPC METHOD: REPORT-JOB-PROGRESS

(def ^:private schema:report-job-progress-params
  [:map {:title "report-job-progress-params" :closed true}
   [:job-id ::sm/uuid]
   [:attempt-token ::sm/uuid]
   [:progress {:optional true} jobs/schema:progress]])

(sv/defmethod ::report-job-progress
  "Renew the lease for a claimed attempt and optionally report progress.
  Return :skip if the attempt no longer owns the job."
  {::doc/added "2.20"
   ::sm/params schema:report-job-progress-params
   ::sm/result schema:mutation-result
   ::audit/skip true
   ::rpc/auth false
   ::rpc/schema-only-validation-error true
   ::rpc/allowed-shared-keys allowed-shared-key-ids}
  [cfg {:keys [job-id attempt-token progress]}]
  (try
    (mutation-result (jobs/heartbeat (with-exporter-scope cfg)
                                     :job-id job-id
                                     :attempt-token attempt-token
                                     :progress progress
                                     ::jobs/force? true))
    (catch clojure.lang.ExceptionInfo cause
      (if (= :interrupt (:type (ex-data cause)))
        {:action :skip}
        (throw cause)))))

;; ---- RPC METHOD: COMPLETE-JOB

(def ^:private schema:complete-job-params
  [:map {:title "complete-job-params" :closed true}
   [:job-id ::sm/uuid]
   [:attempt-token ::sm/uuid]
   ;; Per-job result: any JSON-encodable value, nil when the job returns
   ;; nothing. Nested maps and vectors are allowed; unserializable
   ;; values are dropped to nil by jobs/encode-result with a warning. A
   ;; job whose job-def declares a result schema has its result validated
   ;; against it: one that does not conform is rejected and the job is
   ;; not completed.
   [:result [:maybe :any]]
   ;; A valid job-resource owned by the job's profile. A resource is only
   ;; set, never replaced: a job that already has one is rejected.
   [:resource-id {:optional true} ::sm/uuid]])

(defn- validate-resource
  [cfg {:keys [profile-id]} resource-id]
  (let [row (when profile-id
              (db/exec-one! cfg ["SELECT metadata FROM storage_object
                                  WHERE id = ? AND status = 'valid' AND deleted_at IS NULL
                                  FOR UPDATE" resource-id]))
        mdata (some-> (:metadata row) stsch/decode-metadata)]
    (when-not (and (= stsch/job-resource-bucket (:bucket mdata))
                   (= profile-id (:profile-id mdata)))
      (ex/raise :type :validation
                :code :invalid-resource-id
                :hint "resource is not available to this job"))))

(sv/defmethod ::complete-job
  "Complete a claimed attempt with its result and optional resource.

  If the job-def declares a result schema, validate the result before
  storing it. A resource must be a live job-resource owned by the job's
  profile. Return :skip if the attempt no longer owns the job."
  {::doc/added "2.20"
   ::sm/params schema:complete-job-params
   ::sm/result schema:mutation-result
   ::audit/skip true
   ::rpc/auth false
   ::rpc/schema-only-validation-error true
   ::rpc/allowed-shared-keys allowed-shared-key-ids}
  [cfg {:keys [job-id attempt-token result resource-id]}]
  (mutation-result (jobs/complete (with-exporter-scope cfg)
                                  :job-id job-id
                                  :attempt-token attempt-token
                                  :result result
                                  :resource-id resource-id
                                  :resource-validator validate-resource)))

;; ---- RPC METHOD: FAIL-JOB

(def ^:private schema:fail-job-params
  [:map {:title "fail-job-params" :closed true}
   [:job-id ::sm/uuid]
   [:attempt-token ::sm/uuid]
   ;; Rich error report: type/code/hint are required, the map stays
   ;; open to worker-defined details (see jobs/fail).
   [:error jobs/schema:job-error]])

(sv/defmethod ::fail-job
  "Fail a claimed attempt with a structured error, or return :skip if the
  attempt no longer owns the job."
  {::doc/added "2.20"
   ::sm/params schema:fail-job-params
   ::sm/result schema:mutation-result
   ::audit/skip true
   ::rpc/auth false
   ::rpc/schema-only-validation-error true
   ::rpc/allowed-shared-keys allowed-shared-key-ids}
  [cfg {:keys [job-id attempt-token error]}]
  (let [cfg (assoc (with-exporter-scope cfg) ::jobs/attempt-token attempt-token)]
    (mutation-result (jobs/fail cfg job-id error))))
