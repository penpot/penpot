;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.consumer.api
  "The backend management API client.

  The only place of the worker that speaks HTTP: every method of the
  backend ledger (claim, progress, session, settle) travels through
  here, with the shared key the exporter was configured with. Rendering
  uses a separate exporter service session, not the requester's session. Request
  bodies travel as transit+json (except the artifact form of
  `complete-job`, which is multipart, like every other upload) and the
  answers come back as transit too. There are no promesa chains in
  this namespace."
  (:require
   ["node:async_hooks" :as async-hooks]
   ["node:fs" :as fs]
   ["undici" :as http]
   [app.common.exceptions :as ex]
   [app.common.transit :as t]
   [app.common.uri :as u]
   [cljs.core :as c]
   [exporter.config :as cf]))

(def fetch
  "The network entry point of the client: a plain def, redefined by the
  tests of the client, which never need a network."
  http/fetch)

;; ---- THE REQUEST

;; ---- THE CONNECTION

(def ^:private call-timeout-ms
  "A management call that has not answered by then is treated as failed:
  the beat path already knows how to carry on without it."
  10000)

(def ^:private upload-timeout-ms
  "The artifact upload carries the whole render, so it gets room."
  120000)

(defonce ^:private generation-storage
  (new async-hooks/AsyncLocalStorage))

(defonce ^:private active-generation (atom nil))

(defn open-generation
  "Create the management-client generation used by new work."
  []
  (let [generation (atom {:closed false :agent nil})]
    (reset! active-generation generation)
    generation))

(defn current-generation
  "Return the generation inherited by this work, or the active generation."
  []
  (or (.getStore generation-storage)
      @active-generation
      (open-generation)))

(defn with-generation
  "Run work in its original management-client generation."
  [generation f]
  (.run generation-storage generation f))

(defn generation-open?
  [generation]
  (not (:closed @generation)))

(defn client-generation
  [agent]
  (unchecked-get agent "__generation"))

(defn get-client
  "Return the current management agent, creating it on first use."
  []
  (let [generation (current-generation)]
    (when (:closed @generation)
      (throw (ex-info "management client generation is closed" {})))
    (or (:agent @generation)
        (let [agent (new http/Agent #js {:connect #js {:rejectUnauthorized false}})]
          (unchecked-set agent "__generation" generation)
          (swap! generation assoc :agent agent)
          agent))))

(defn- retire-generation
  [agent]
  (when-let [generation (unchecked-get agent "__generation")]
    (swap! generation assoc :closed true)))

(defn close-client
  "Close the given agent and retire its generation."
  [agent]
  (when agent
    (retire-generation agent)
    (.close ^js agent)))

(defn destroy-client
  "Destroy the given agent without affecting a newer one."
  [agent]
  (when agent
    (retire-generation agent)
    (.destroy ^js agent)))

(defn close-current-client
  "Release the connections of the process. Called from the shutdown path."
  []
  (when-let [generation @active-generation]
    (when-let [agent (:agent @generation)]
      (close-client agent))))

(defn- dispatcher
  "The agent of every request. Certificate verification is off on the
  management calls (authenticated with the exporter shared key), the
  same way the existing uploads already accept self-signed certificates.
  Conscious posture for first-party deployers with self-signed TLS;
  revisit if the threat model changes."
  []
  (get-client))

(defn- method-uri
  [method]
  (-> (cf/get-internal-uri)
      (u/ensure-path-slash)
      (u/join (str "api/management/methods/" (c/name method)))
      (str)))

(defn- shared-key
  "Management credentials and the configured tenant, sent separately."
  []
  #js {"X-Shared-Key"    (str "exporter " cf/management-key)
       "X-Penpot-Tenant" (cf/get :tenant)
       "Accept"          "application/transit+json"})

(defn- ^:async parse-response
  "The answer of a management call: transit when it lands. A non-200 is
  the failure of the call, with the error body the backend answered;
  a body that does not decode stays as the plain text it came as."
  [response]
  (let [status (.-status response)
        text   (await (.text response))
        body   (let [decoded (ex/try! (t/decode-str text))]
                 (if-not (ex/exception? decoded) decoded text))]
    (if (= status 200)
      body
      (throw (ex/error :type :internal
                       :code :failed-management-request
                       :status status
                       :response body)))))

(defn- ^:async request
  "POST `params` to a management method as transit+json. The content
  type travels on every call: without it the backend never parses the
  body as transit and validates an empty map. A call that does not
  answer in time is aborted and rejects like any other failure."
  [method params]
  (let [response (await (fetch (method-uri method)
                               #js {:method     "POST"
                                    :headers    (doto (shared-key)
                                                  (unchecked-set "Content-Type" "application/transit+json"))
                                    :body       (t/encode-str params)
                                    :signal     (js/AbortSignal.timeout call-timeout-ms)
                                    :dispatcher (dispatcher)}))]
    (await (parse-response response))))

(defn- ^:async request-multipart
  "POST a FormData body to a management method. The content type is
  settled by the FormData itself (boundary included), so only the
  shared key goes in the headers. The artifact carries the whole render,
  so this call gets the longer timeout."
  [method form-data]
  (let [response (await (fetch (method-uri method)
                               #js {:method     "POST"
                                    :headers    (shared-key)
                                    :body       form-data
                                    :signal     (js/AbortSignal.timeout upload-timeout-ms)
                                    :dispatcher (dispatcher)}))]
    (await (parse-response response))))

;; ---- THE METHODS

(defn ^:async claim-job
  "Request a queued job from the backend. The answer is either
  `{:action :run :name ... :params ...}` (this poller owns the job) or
  `{:action :skip ...}` (something else won it, or it is gone)."
  [job-id scheduled-at]
  (await (request :claim-job {:job-id job-id :scheduled-at scheduled-at})))

(defn ^:async report-job-progress
  "The heartbeat of a running job: the stage hitos of the progress
  contract plus the counters of the current work. A `:skip` says the
  job can no longer hear the worker (cancelled, aborted, settled)."
  [job-id progress]
  (await (request :report-job-progress {:job-id job-id :progress progress})))

(defn ^:async create-job-session
  "Mint an exporter service session for the render of a running job."
  [job-id]
  (await (request :create-job-session {:job-id job-id})))

(defn ^:async complete-job-with-artifact
  "Close a job whose result is the artifact itself: the backend stores
  the bytes and derives the result descriptor. `artifact` says what it
  is (`:path`, `:filename`, `:mtype`); `ctx` names the job and, when
  the worker rendered with a session, the one the backend tries to close."
  [{:keys [job-id session-id]} {:keys [path filename mtype]}]
  ;; The part is the single source of name and type: they travel in the
  ;; part itself (name in the disposition, type in the Blob), never as
  ;; separate text fields.
  (let [blob   (await (fs/openAsBlob (str path) #js {:type (str mtype)}))
        fdata  (new http/FormData)]
    (.append fdata "job-id" (str job-id))
    (.append fdata "content" blob filename)
    (when session-id
      (.append fdata "session-id" (str session-id)))
    (await (request-multipart :complete-job fdata))))

(defn ^:async fail-job
  "Close a job as failed with the rich error the backend stores for
  `job.error`. The backend tries to close the render session named by
  `:session-id`; session cleanup is best effort."
  [job-id error & {:keys [session-id]}]
  (await (request :fail-job
                  (cond-> {:job-id job-id :error error}
                    (some? session-id) (assoc :session-id session-id)))))
