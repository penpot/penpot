;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.loggers.webhooks
  "A mattermost integration for error reporting."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.transit :as t]
   [app.common.uri :as uri]
   [app.config :as cf]
   [app.db :as db]
   [app.http.client :as http]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [clojure.data.json :as json]
   [cuerdas.core :as str]
   [integrant.core :as ig])
  (:import
   java.io.InputStream
   java.io.IOException))

;; --- HELPERS

(defn key-fn
  [k & keys]
  (fn [params]
    (reduce #(dm/str %1 ":" (get params %2))
            (dm/str (get params k))
            keys)))

;; --- PROC

(defn- lookup-webhooks-by-team
  [pool team-id]
  (db/exec! pool ["select w.* from webhook as w where team_id=? and is_active=true" team-id]))

(defn- lookup-webhooks-by-project
  [pool project-id]
  (let [sql [(str "select w.* from webhook as w"
                  "  join project as p on (p.team_id = w.team_id)"
                  " where p.id = ? and w.is_active = true")
             project-id]]
    (db/exec! pool sql)))

(defn- lookup-webhooks-by-file
  [pool file-id]
  (let [sql [(str "select w.* from webhook as w"
                  "  join project as p on (p.team_id = w.team_id)"
                  "  join file as f on (f.project_id = p.id)"
                  " where f.id = ? and w.is_active = true")
             file-id]]
    (db/exec! pool sql)))

(defn- lookup-webhooks
  [{:keys [::db/pool]} {:keys [props] :as event}]
  (or (some->> (:team-id props) (lookup-webhooks-by-team pool))
      (some->> (:project-id props) (lookup-webhooks-by-project pool))
      (some->> (:file-id props) (lookup-webhooks-by-file pool))))

(defmethod ig/assert-key ::process-webhook-event-job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expect valid database pool")
  (assert (http/client? (::http/client params)) "expect valid http client"))

(defn process-event-impl
  [cfg {:keys [event-blob]}]
  ;; The blob carries the original typed event; decode it once for the
  ;; lookups below and forward it untouched so deliveries keep the
  ;; exact instant/UUID/set types of the legacy worker.
  (let [props (t/decode-str event-blob)
        items (lookup-webhooks cfg props)
        event {:profile-id (:profile-id props)
               :name "webhook"
               :type "trigger"
               :props {:name (get props :name)
                       :event-id (get props :id)
                       :total-affected (count items)}}]

    (when items
      (l/trc :hint "webhooks found for event" :total (count items)))
    (db/tx-run! cfg
                (fn [cfg]
                  (audit/insert cfg event)
                  (doseq [item items]
                    (jobs/submit cfg
                                 {::jobs/name :run-webhook
                                  ::jobs/queue :webhooks
                                  ::jobs/max-retries 3
                                  ::jobs/params {:event event-blob
                                                 :config (select-keys item [:id :uri :mtype])}}))
                  (when jobs/*job-id*
                    (jobs/protect-attempt cfg jobs/*job-id*))
                  nil))))


(def schema:process-webhook-event-params
  "The audited event travels as an opaque transit blob: transit
  preserves the instant/UUID/set types that plain JSON props cannot
  carry, so no per-key type declarations are needed."
  [:map [:event-blob :string]])

(defmethod ig/init-key ::process-webhook-event-job-def
  [_ cfg]
  {::jobs/name      :process-webhook-event
   ::jobs/schema    schema:process-webhook-event-params
   ::jobs/handler
   (fn [_context params]
     (process-event-impl cfg params))
   ::jobs/decoder   (sm/decoder schema:process-webhook-event-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:process-webhook-event-params)})
;; --- RUN

(declare interpret-exception)
(declare interpret-response)

(def json-write-opts
  {:key-fn str/camel
   :indent true})

(defmethod ig/assert-key ::run-webhook-job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expect valid database pool")
  (assert (http/client? (::http/client params)) "expect valid http client"))

(defmethod ig/expand-key ::run-webhook-job-def
  [k v]
  {k (merge {::max-errors 3} (d/without-nils v))})

(defn- update-webhook
  [{:keys [::db/conn ::max-errors]} webhook-id err]
  (if err
    (let [sql [(str "update webhook "
                    "   set error_code=?, "
                    "       error_count=error_count+1 "
                    " where id=?")
               err
               webhook-id]
          res (db/exec-one! conn sql {::db/return-keys true})]
      (when (>= (:error-count res) max-errors)
        (db/update! conn :webhook
                    {:is-active false}
                    {:id webhook-id})))

    (db/update! conn :webhook
                {:updated-at (ct/now)
                 :error-code nil
                 :error-count 0}
                {:id webhook-id})))

(defn- send-webhook
  [cfg req]
  (try
    (let [{:keys [status body]} (http/req cfg req {:response-type :input-stream :sync? true})
          response              {:status status}]
      (when (some? body)
        (try
          (.close ^InputStream body)
          (catch IOException cause
            ;; The recipient has already responded. Keep that outcome.
            (l/wrn :hint "unable to close webhook response body" :cause cause))))
      [response (interpret-response response)])
    (catch InterruptedException cause
      (throw cause))
    (catch Exception cause
      (let [err (interpret-exception cause)]
        (when (= err "unknown")
          (l/err :hint "unknown error on webhook request"
                 :cause cause))
        [nil err]))))

(defn run-webhook-impl
  [cfg props]
  (let [event (t/decode-str (:event props))
        whook (:config props)
        body  (case (:mtype whook)
                "application/json" (json/write-str event json-write-opts)
                "application/transit+json" (t/encode-str event)
                "application/x-www-form-urlencoded" (uri/map->query-string event))]

    (l/dbg :hint "run webhook"
           :event-name (:name event)
           :webhook-id (str (:id whook))
           :webhook-uri (:uri whook)
           :webhook-mtype (:mtype whook))

    (let [req       {:uri (:uri whook)
                     :headers {"content-type" (:mtype whook)
                               "user-agent" (str/ffmt "penpot/%" (:main cf/version))}
                     :timeout (ct/duration "4s")
                     :method :post
                     :body body}
          [rsp err] (send-webhook cfg req)
          id        (:id whook)]
      ;; A failure to record the result is not a failure of the HTTP request.
      (db/tx-run! cfg
                  (fn [{:keys [::db/conn] :as cfg}]
                    (db/insert! conn :webhook-delivery
                                {:webhook-id id
                                 :created-at (ct/now)
                                 :error-code err
                                 :req-data (db/tjson req)
                                 :rsp-data (db/tjson rsp)})
                    (let [result (update-webhook cfg id err)]
                      (when jobs/*job-id*
                        (jobs/protect-attempt cfg jobs/*job-id*))
                      (when rsp result)))))))


(def schema:run-webhook-config
  "Subset of the webhook row consumed by the run-webhook job. The uri
  stays text on purpose: configs come straight from the database and
  submit! validates raw params without coercion."
  [:map
   [:id ::sm/uuid]
   [:uri ::sm/text]
   [:mtype ::sm/text]])

(def schema:run-webhook-params
  "The event travels as the original transit blob inside the JSON job
  props: process-webhook-event receives the transit-encoded audited
  event and forwards it untouched, and the handler transit-decodes it
  before delivery. This keeps the wire payload identical to the legacy
  worker for every mtype, whatever shape the event has."
  [:map
   [:event :string]
   [:config schema:run-webhook-config]])

(defmethod ig/init-key ::run-webhook-job-def
  [_ cfg]
  {::jobs/name      :run-webhook
   ::jobs/schema    schema:run-webhook-params
   ::jobs/handler
   (fn [_context params]
     (run-webhook-impl cfg params))
   ::jobs/decoder   (sm/decoder schema:run-webhook-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:run-webhook-params)})

(defn interpret-response
  [{:keys [status] :as response}]
  (when-not (or (= 200 status)
                (= 204 status))
    (str/ffmt "unexpected-status:%" status)))

(defn interpret-exception
  [cause]
  (cond
    (instance? javax.net.ssl.SSLHandshakeException cause)
    "ssl-validation-error"

    (instance? java.net.ConnectException cause)
    "connection-error"

    (instance? java.lang.IllegalArgumentException cause)
    "invalid-uri"

    (instance? java.net.http.HttpConnectTimeoutException cause)
    "timeout"

    :else
    (let [data (ex-data cause)]
      (if (and (= :validation (:type data))
               (= :ssrf-blocked-target (:code data)))
        (str "blocked-request:" (:hint data))
        nil))))
