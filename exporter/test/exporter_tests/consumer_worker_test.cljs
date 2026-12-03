;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.consumer-worker-test
  "The queue loop of the new tree: the payload it reads, the claim it
  makes, and the handoff to the runner, over a fake redis connection
  and a fake management http."
  (:require
   ["node:fs/promises" :as fsp]
   ["node:os" :as os]
   ["undici" :as http]
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as cstr]
   [exporter.consumer :as consumer]
   [exporter.consumer.api :as api]
   [exporter.consumer.worker :as worker]))

;; ---- THE MANAGEMENT FAKE

(def ^:private calls
  "One entry per management call: [method, body]."
  (atom []))

(defn- fake-fetch
  [respond]
  (reset! calls [])
  (let [original api/fetch]
    (set! api/fetch
          (fn [uri request]
            (let [method (last (cstr/split (str uri) "/"))
                  body   (if (instance? http/FormData (.-body request))
                           (.-body request)
                           (transit/decode-str (.-body request)))]
              (swap! calls conj [method body])
              (js/Promise.resolve #js {:status 200
                                       :text   (constantly
                                                (js/Promise.resolve
                                                 (transit/encode-str
                                                  (respond method body))))}))))
    (fn [] (set! api/fetch original))))

;; ---- THE QUEUE FAKE

(defn- fake-conn
  [queue]
  #js {:blpop (fn [_key _timeout-s]
                (if-let [payload (first @queue)]
                  (do
                    (swap! queue rest)
                    (js/Promise.resolve #js ["the.queue.key" payload]))
                  (js/Promise.resolve nil)))
       :quit  (fn [] (js/Promise.resolve nil))})

(defn- encoded-claim
  "The dispatcher payload as the backend emits it
  (`app.worker.dispatcher/encode-payload`): a JSON array of exactly two
  items, `[job-id scheduled-at]` with the instant in `ct/format-inst`
  shape. Byte-identical literals are asserted on the backend side;
  `scheduled-at` travels back untouched on claim."
  [job-id scheduled-at]
  (js/JSON.stringify #js [(str job-id) scheduled-at]))

(defn- test-cfg
  [extra]
  (merge {:concurrency    1
          :queue-key      "the.queue.key"
          :exporter/tmpdir (os/tmpdir)}
         extra))

(t/deftest read-decodes-the-dispatcher-payload
  (t/testing "a payload in shape names the job and when it was pushed"
    (let [job-id (uuid/next)]
      (t/is (= {:job-id       (str job-id)
                :scheduled-at "2026-10-07T09:00:00Z"}
               (worker/read-payload (encoded-claim job-id
                                                   "2026-10-07T09:00:00Z"))))))
  (t/testing "a corrupt payload is dropped, not thrown at the loop"
    (t/is (nil? (worker/read-payload "{not a payload"))))
  (t/testing "valid JSON of another shape is corrupt too"
    (doseq [payload ["{}" "null" "[]" "\"foo\"" "[1,2]" "[\"a\",\"b\",\"c\"]"]]
      (t/is (nil? (worker/read-payload payload)) payload))))

(t/deftest ^:async poll-once-awaits-what-it-claims
  (try
    (let [queue   (atom [(encoded-claim (uuid/next) "2026-10-07T09:00:00Z")])
          conn    (fake-conn queue)
          handle  {:running (atom true)}
          handled (atom [])]
      (await (worker/poll-once handle
                               conn
                               "the.queue.key"
                               (fn [claim]
                                 (swap! handled conj claim)
                                 (js/Promise.resolve nil))))
      (t/is (= 1 (count @handled))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async poll-once-hands-back-a-payload-popped-after-the-stop
  ;; The pop cannot be cancelled, so the payload it returns during the
  ;; shutdown goes back to the queue: the export is not started by a
  ;; process that is about to halt.
  (try
    (let [payload (encoded-claim (uuid/next) "2026-10-07T09:00:00Z")
          queue   (atom [payload])
          conn    (fake-conn queue)
          pushed  (atom [])
          handle  {:running (atom false)}]
      (set! (.-lpush conn)
            (fn [key value]
              (swap! pushed conj [key value])
              (js/Promise.resolve 1)))
      (await (worker/poll-once handle conn "the.queue.key"
                               (fn [_claim]
                                 (t/is false "a stopping poller must not claim"))))
      (t/testing "the payload went back to the same queue, untouched"
        (t/is (= [["the.queue.key" payload]] @pushed)))
      (t/testing "and nothing was handled"
        (t/is (empty? @queue))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async poll-once-drops-empty-pops-and-corrupt-payloads
  (try
    (let [queue  (atom ["{corrupt"])
          conn   (fake-conn queue)
          handle {:running (atom true)}]
      (await (worker/poll-once handle
                               conn
                               "the.queue.key"
                               (fn [_claim]
                                 (t/is false "corrupt must not be handled"))))
      (await (worker/poll-once handle
                               conn
                               "the.queue.key"
                               (fn [_claim]
                                 (t/is false "a corrupt pop has nothing to handle"))))
      (t/is (empty? @queue)))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async process-drops-a-claim-the-worker-never-won
  (let [restore-fetch (fake-fetch
                       (fn [method _body]
                         (case method
                           "claim-job" {:action :skip :status "cancelled"}
                           {:action :run})))]
    (try
      (await (worker/process (test-cfg {})
                             {:job-id      (uuid/next)
                              :scheduled-at "2026-10-07T09:00:00Z"}))
      (t/testing "only the claim traveled: no run, no render"
        (t/is (= ["claim-job"] (mapv first @calls))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async process-rejects-an-invalid-claim-response
  (let [restore-fetch (fake-fetch (fn [_method _body] {:action :unexpected}))]
    (try
      (let [cause (try
                    (await (worker/process (test-cfg {})
                                           {:job-id      (uuid/next)
                                            :scheduled-at "2026-10-07T09:00:00Z"}))
                    nil
                    (catch :default cause cause))]
        (t/is (some? cause))
        (t/is (= ["claim-job"] (mapv first @calls))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async process-rejects-a-run-without-export-params
  (let [restore-fetch (fake-fetch (fn [_method _body] {:action :run :name "export-assets"}))]
    (try
      (let [cause (try
                    (await (worker/process (test-cfg {})
                                           {:job-id      (uuid/next)
                                            :scheduled-at "2026-10-07T09:00:00Z"}))
                    nil
                    (catch :default cause cause))]
        (t/is (some? cause))
        (t/is (= ["claim-job"] (mapv first @calls))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async process-rejects-a-run-for-another-job
  (let [restore-fetch (fake-fetch (fn [_method _body]
                                    {:action :run :name "other-job"
                                     :params {:exports [{}]}}))]
    (try
      (let [cause (try
                    (await (worker/process (test-cfg {})
                                           {:job-id      (uuid/next)
                                            :scheduled-at "2026-10-07T09:00:00Z"}))
                    nil
                    (catch :default cause cause))]
        (t/is (some? cause))
        (t/is (= ["claim-job"] (mapv first @calls))))
      (finally
        (restore-fetch)))))

(defn- ^:async check-lost-claim-response
  [accepted]
  (let [original api/fetch
        payload  (encoded-claim (uuid/next) "2026-10-07T09:00:00Z")
        queue    (atom [payload])
        conn     (fake-conn queue)
        pushed   (atom [])
        requests (atom 0)
        state    (atom :scheduled)
        rendered (atom false)]
    (set! api/fetch
          (fn [_uri _request]
            (swap! requests inc)
            (when accepted (reset! state :running))
            (js/Promise.reject (js/Error. "claim response lost"))))
    (set! (.-lpush conn)
          (fn [key value]
            (swap! pushed conj [key value])
            (js/Promise.resolve 1)))
    (try
      (let [cause (try
                    (await (worker/poll-once {:running (atom true)} conn "the.queue.key"
                                             #(worker/process (test-cfg {:renderer (fn [_] (reset! rendered true))}) %)))
                    nil
                    (catch :default cause cause))]
        (t/is (some? cause))
        (t/is (= 1 @requests))
        (t/is (= (if accepted :running :scheduled) @state))
        (t/is (false? @rendered))
        (t/is (empty? @queue))
        (t/is (empty? @pushed)))
      (finally
        (set! api/fetch original)))))

(t/deftest ^:async lost-claim-before-backend-acceptance-does-not-run-or-requeue
  (await (check-lost-claim-response false)))

(t/deftest ^:async lost-claim-after-backend-acceptance-does-not-run-or-requeue
  (await (check-lost-claim-response true)))

(t/deftest ^:async accepted-claim-after-force-stop-does-not-run
  (let [restore-fetch (fake-fetch (fn [_ _] {:action :run :name "export-assets"}))
        original      consumer/run-export
        ran           (atom false)]
    (set! consumer/run-export (fn [& _] (reset! ran true)))
    (try
      (await (worker/process (test-cfg {:stop-forced (atom true)})
                             {:job-id (str (uuid/next))
                              :scheduled-at "2026-10-07T09:00:00Z"}))
      (t/is (false? @ran))
      (t/is (= ["claim-job"] (mapv first @calls)))
      (finally
        (set! consumer/run-export original)
        (restore-fetch)))))

(t/deftest ^:async process-accepts-legacy-params-without-public-uri
  (let [restore-fetch (fake-fetch
                       (fn [_method _body]
                         {:action :run
                          :name "export-assets"
                          :params {:exports [{:file-id (str (uuid/next))
                                              :page-id (str (uuid/next))
                                              :object-id (str (uuid/next))
                                              :type "png"
                                              :name "shape"
                                              :suffix ""
                                              :scale 1}]}}))
        original      consumer/run-export
        received      (atom nil)]
    (set! consumer/run-export
          (fn [_renderer _tmpdir _claim params]
            (reset! received params)
            (js/Promise.resolve nil)))
    (try
      (await (worker/process (test-cfg {}) {:job-id (str (uuid/next))
                                            :scheduled-at "2026-10-07T09:00:00Z"}))
      (t/is (= 1 (count (:exports @received))))
      (t/is (not (contains? @received :public-uri)))
      (finally
        (set! consumer/run-export original)
        (restore-fetch)))))

(t/deftest ^:async process-renders-the-claim-through-the-injected-renderer
  ;; the whole vertical slice over fakes: the claim, the runner, the
  ;; injected render fn and the multipart settle
  (let [restore-fetch (fake-fetch
                       (fn [method _body]
                         (case method
                           "claim-job"          {:action :run
                                                 :name   "export-assets"
                                                 :params {:exports [{:file-id   (str (uuid/next))
                                                                     :page-id   (str (uuid/next))
                                                                     :object-id (str (uuid/next))
                                                                     :type      "png"
                                                                     :name      "test shape"
                                                                     :suffix    ""
                                                                     :scale     1}]
                                                          :name    "the export"
                                                          :public-uri "https://example.test/alias/"}}
                           "create-job-session" {:session-id   (uuid/next)
                                                 :session-token "session-token"}
                           {:action :run})))
        ran           (atom nil)
        render        (fn [{:keys [exports on-object public-uri]}]
                        (reset! ran {:exports exports :public-uri public-uri})
                        (js/Promise.
                         (fn [resolve reject]
                           (-> (.then (fsp/writeFile "/tmp/penpot-worker-render.png" "rendered!")
                                      (fn [_]
                                        (on-object {:path     "/tmp/penpot-worker-render.png"
                                                    :filename "rendered.png"})))
                               (.then (fn [_] (resolve nil)) reject)))))]
    (try
      (let [job-id (uuid/next)]
        (await (worker/process (test-cfg {:renderer render})
                               {:job-id      (str job-id)
                                :scheduled-at "2026-10-07T09:00:00Z"}))
        (t/testing "the one shape rendered with uuids and the job stamped"
          (t/is (= 1 (count (:exports @ran))))
          (t/is (= "https://example.test/alias/" (str (:public-uri @ran))))
          (let [export (first (:exports @ran))]
            (t/is (uuid? (:file-id export)))
            (t/is (= job-id (:job-id export)))))
        (t/testing "the run settled as a complete"
          (t/is (= "complete-job" (last (mapv first @calls))))))
      (catch :default cause
        (t/is false (str "unexpected failure: " (ex-message cause))))
      (finally
        (restore-fetch)))))

(t/deftest ^:async start-opens-one-connection-per-poller-and-stop-quits-them
  (try
    (let [opened (atom [])
          quit   (atom [])
          conn   (fn []
                   (let [c (fake-conn (atom []))]
                     (swap! opened conj c)
                     (set! (.-quit c) (fn [] (swap! quit conj c) (js/Promise.resolve nil)))
                     ;; the first pop never answers: the pollers sit in
                     ;; it, so the test never races their loop
                     (set! (.-blpop c) (fn [_k _t] (js/Promise. (fn [_res _rej]))))
                     c))
          handle (await (worker/start (test-cfg {:concurrency 2 :connect conn})))]
      (t/is (= 2 (count @opened)))
      (await (worker/stop handle {:turn-ms 20}))
      (t/is (= 2 (count @quit)))
      (t/testing "a second stop is a no-op"
        (await (worker/stop handle {:turn-ms 20}))
        (t/is (= 2 (count @quit)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async stop-waits-for-in-flight-runs-within-the-grace
  (try
    (let [handle {:running  (atom true)
                  :conns    (atom [])
                  :inflight (atom 1)}]
      (js/setTimeout (fn [] (reset! (:inflight handle) 0)) 20)
      (await (worker/stop handle {:grace-ms 2000}))
      (t/is (zero? @(:inflight handle)))
      (t/is (false? @(:running handle))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async stop-gives-up-after-the-grace-period
  (try
    (let [handle {:running  (atom true)
                  :conns    (atom [])
                  :inflight (atom 1)}]
      (await (worker/stop handle {:grace-ms 30}))
      (t/is (= 1 @(:inflight handle))
            "the grace expired with work still in flight")
      (t/is (false? @(:running handle))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))
