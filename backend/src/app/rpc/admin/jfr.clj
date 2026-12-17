;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.admin.jfr
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as-alias sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.features.jfr :as jfr]
   [app.loggers.audit :as audit]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.util.services :as sv]
   [clojure.java.io :as io]
   [yetti.response :as yres]
   [yetti.util :as yu])
  (:import
   io.undertow.server.ExchangeCompletionListener
   io.undertow.server.ExchangeCompletionListener$NextListener
   io.undertow.server.HttpServerExchange
   java.io.IOException
   java.io.OutputStream
   java.nio.ByteBuffer
   java.util.Base64
   java.util.concurrent.Future
   java.util.UUID))

(def ^:private schema:start-params
  [:map {:title "start-jfr-recording-params" :closed true}
   [:duration-seconds {:optional true} [:int {:min 1 :max 120}]]])

(def ^:private schema:recording-id
  ;; Two UUIDs in unpadded Base64url. The last character has two zero padding bits.
  [:and [:string {:min 43 :max 43}]
   [:re #"[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]"]])

(def ^:private schema:recording-params
  [:map {:title "jfr-recording-params" :closed true}
   [:recording-id schema:recording-id]])

(def ^:private schema:status
  [:map
   [:recording-id schema:recording-id]
   [:status [:enum :recording :finalizing :ready :failed]]
   [:started-at ct/schema:inst]
   [:ends-at ct/schema:inst]
   [:expires-at {:optional true} ct/schema:inst]
   [:size-bytes {:optional true} ::sm/int]
   [:failure-code {:optional true} :keyword]])

(defn- encode-recording-id
  [instance-id recording-id]
  (let [buffer (ByteBuffer/allocate 32)]
    (.put buffer ^bytes (uuid/get-bytes instance-id))
    (.put buffer ^bytes (uuid/get-bytes recording-id))
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (.array buffer))))

(defn- decode-recording-id
  [^String id]
  (let [buffer (ByteBuffer/wrap (.decode (Base64/getUrlDecoder) id))]
    [(UUID. (.getLong buffer) (.getLong buffer))
     (UUID. (.getLong buffer) (.getLong buffer))]))

(defn- public-status
  [{:keys [instance-id recording-id] :as recording}]
  (-> recording
      (dissoc :instance-id)
      (assoc :recording-id (encode-recording-id instance-id recording-id))))

(defn- audit-recording
  [cfg params name recording]
  (when-not cf/audit-persist?
    (ex/raise :type :restriction
              :code :jfr-audit-unavailable
              :hint "jfr requires persistent audit events"))
  (audit/insert cfg
                (assoc (audit/event-from-rpc-params params)
                       :name name
                       :props (select-keys recording [:instance-id :recording-id :started-at :ends-at]))))

(sv/defmethod ::start-jfr-recording
  {::doc/added "2.20"
   ::audit/skip true
   ::sm/params schema:start-params
   ::sm/result schema:status}
  [{:keys [::jfr/service] :as cfg} {:keys [duration-seconds] :or {duration-seconds 30} :as params}]
  (public-status
   (jfr/start service duration-seconds
              (fn [record]
                (audit-recording cfg params "admin-start-jfr-recording" record)))))

(sv/defmethod ::get-jfr-recording-status
  {::doc/added "2.20"
   ::audit/skip true
   ::sm/params schema:recording-params
   ::sm/result schema:status}
  [{:keys [::jfr/service]} {:keys [recording-id]}]
  (let [[instance id] (decode-recording-id recording-id)]
    (public-status (jfr/get-status service instance id))))

(defn- download-headers
  [id size]
  {"content-type" "application/octet-stream"
   "content-disposition" (str "attachment; filename=\"penpot-" id ".jfr\"")
   "content-length" (str size)
   "cache-control" "no-store"})

(defn- stream-download
  [service request {:keys [input release]}]
  (let [^HttpServerExchange exchange (yu/get-exchange request)
        finished (atom false)
        deadline (jfr/schedule-download-timeout
                  service
                  (fn []
                    (when (compare-and-set! finished false true)
                      (try
                        (when exchange
                          (.close (.getConnection exchange)))
                        (catch IOException _)
                        (finally
                          (release))))))
        finish   (fn []
                   (when (compare-and-set! finished false true)
                     (.cancel ^Future deadline false)
                     (release)))]
    (try
      (when exchange
        (.addExchangeCompleteListener exchange
                                      (reify ExchangeCompletionListener
                                        (exchangeEvent [_ _ next-listener]
                                          (try
                                            (finish)
                                            (finally
                                              (.proceed ^ExchangeCompletionListener$NextListener next-listener)))))))
      (rph/stream (fn [_ output]
                    (try
                      (with-open [^OutputStream out output]
                        (io/copy input out))
                      (catch IOException _)
                      (finally
                        (finish)))))
      (catch Throwable cause
        (finish)
        (throw cause)))))

(sv/defmethod ::get-jfr-recording
  {::doc/added "2.20"
   ::audit/skip true
   ::sm/params schema:recording-params}
  [{:keys [::jfr/service] :as cfg} {:keys [recording-id] :as params}]
  (let [[instance id] (decode-recording-id recording-id)]
    (fn [request]
      (if (= :head (:method request))
        {::yres/status 200
         ::yres/headers (download-headers recording-id (jfr/get-download-size service instance id))}
        (let [{:keys [size-bytes release] :as download} (jfr/open-download service instance id)]
          (try
            (audit-recording cfg params "admin-download-jfr-recording"
                             {:instance-id instance :recording-id id})
            {::yres/status 200
             ::yres/headers (download-headers recording-id size-bytes)
             ::yres/body (stream-download service request download)}
            (catch Throwable cause
              (release)
              (throw cause))))))))
