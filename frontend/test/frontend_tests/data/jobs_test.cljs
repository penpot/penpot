;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.jobs-test
  "Following a job: the progress the websocket publishes and the outcome
  the row holds."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.jobs :as dj]
   [app.main.repo :as rp]
   [app.util.http :as http]
   [app.util.websocket :as ws]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as hva]
   [frontend-tests.helpers.mock :as mock]))

(def ^:private job-id
  (uuid/next))

(defn- job
  "The row of a job, as `get-job` answers it."
  [status & {:as extra}]
  (merge {:id job-id :status status :name "export-binfile"} extra))

(defn- event
  ([kind payload] (event job-id kind payload))
  ([id kind payload]
   {:type   :job-event
    :job-id id
    :kind   kind
    :payload payload}))

(defn- message
  [payload]
  {:type :message :payload payload})

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; FOLLOWING A JOB
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest ^:async progress-events-are-emitted-and-the-outcome-ends-the-stream
  (let [ws-stream (rx/subject)
        row       (atom (job "running"))
        seen      (atom [])]

    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [_ _] (rx/of @row)))
        ws/get-rcv-stream (mock/stub (fn [_] ws-stream))}

       (let [done (hva/observe (dj/watch-job nil job-id)
                               {:on-next #(swap! seen conj %)})]

         (rx/push! ws-stream
                   (message (event :progress {:stage    :pages
                                              :counters {:pages {:current 1 :total 2}}})))

         (t/testing "an event of another job is not part of this stream"
           (rx/push! ws-stream
                     (message (event (uuid/next) :progress {:stage :media})))
           (await (hva/settle))
           (t/is (= [{:kind :progress
                      :payload {:stage    :pages
                                :counters {:pages {:current 1 :total 2}}}}]
                    @seen)))

         (t/testing "the closing event makes the stream read the row and end"
           (reset! row (job "completed" :result {:resource-uri "uri"}))
           (rx/push! ws-stream (message (event :end {:outcome "completed"})))
           (await done)

           (t/is (= [{:kind :progress
                      :payload {:stage    :pages
                                :counters {:pages {:current 1 :total 2}}}}
                     {:status "completed" :result {:resource-uri "uri"}}]
                    @seen))))))))

(t/deftest ^:async a-job-that-already-ended-needs-no-event
  (let [ws-stream (rx/subject)
        seen      (atom [])]

    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [_ _]
                             (rx/of (job "completed" :result {:resource-uri "uri"}))))
        ws/get-rcv-stream (mock/stub (fn [_] ws-stream))}

       (let [done (hva/observe (dj/watch-job nil job-id)
                               {:on-next #(swap! seen conj %)})]
         (await done)

         (t/testing "the first read of the row is the outcome"
           (t/is (= [{:status "completed" :result {:resource-uri "uri"}}]
                    @seen))))))))

(t/deftest ^:async a-reconnect-reads-the-row-again
  (let [ws-stream (rx/subject)
        row       (atom (job "running"))
        seen      (atom [])]

    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [_ _] (rx/of @row)))
        ws/get-rcv-stream (mock/stub (fn [_] ws-stream))}

       (let [done (hva/observe (dj/watch-job nil job-id)
                               {:on-next #(swap! seen conj %)})]
         (await (hva/settle))

         (t/testing "a job that is still running reports nothing"
           (t/is (= [] @seen)))

         (t/testing "a reconnect answers for a job that failed while away"
           (reset! row (job "failed" :error {:type :internal
                                             :code :boom
                                             :hint "boom"}))
           (rx/push! ws-stream {:type :opened})
           (await done)

           (t/is (= [{:status "failed"
                      :error {:type :internal :code :boom :hint "boom"}}]
                    @seen))))))))

(t/deftest ^:async aborted-end-event-waits-for-the-terminal-row
  (let [ws-stream (rx/subject)
        terminal  (rx/subject)
        calls     (atom [])
        seen      (atom [])
        completed (atom false)
        error     {:type :internal :code :orphan :hint "job execution lease expired"}]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [cmd params]
                   (swap! calls conj [cmd params])
                   (if (= 1 (count @calls))
                     (rx/of (job "running"))
                     terminal)))
        ws/get-rcv-stream (mock/stub (fn [_] ws-stream))}
       (let [done (hva/observe (dj/watch-job nil job-id)
                               :on-next #(swap! seen conj %)
                               :on-complete #(reset! completed true))]
         (await (hva/wait-for #(= 1 (count @calls)) "the initial get-job"))
         (rx/push! ws-stream (message (event :end {:outcome "aborted"})))
         (await (hva/wait-for #(= 2 (count @calls)) "the terminal get-job starts"))
         (await (hva/settle))
         (t/is (= [[:get-job {:id job-id}] [:get-job {:id job-id}]] @calls))
         (t/is (empty? @seen) "the event itself is not the terminal row")
         (t/is (false? @completed) "the subscription waits for get-job")
         (rx/push! terminal (job "failed" :error error))
         (await done)
         (t/is @completed)
         (t/is (= [{:status "failed" :error error}] @seen)))))))

(t/deftest ^:async aborted-job-is-read-on-subscription
  (let [ws-stream (rx/subject)
        terminal  (rx/subject)
        calls     (atom [])
        seen      (atom [])
        error     {:type :internal :code :lost :hint "job was not claimed after being scheduled"}]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             terminal))
        ws/get-rcv-stream (mock/stub (fn [_] ws-stream))}
       (let [done (hva/observe (dj/watch-job nil job-id)
                               :on-next #(swap! seen conj %))]
         (await (hva/wait-for #(= 1 (count @calls)) "the initial get-job"))
         (rx/push! terminal (job "failed" :error error))
         (await done)
         (t/is (= [[:get-job {:id job-id}]] @calls))
         (t/is (= [{:status "failed" :error error}] @seen)))))))

(t/deftest ^:async reconnect-waits-for-the-aborted-terminal-row
  (let [ws-stream (rx/subject)
        terminal  (rx/subject)
        calls     (atom [])
        seen      (atom [])
        completed (atom false)
        error     {:type :internal :code :orphan :hint "job execution lease expired"}]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [cmd params]
                   (swap! calls conj [cmd params])
                   (if (= 1 (count @calls))
                     (rx/of (job "running"))
                     terminal)))
        ws/get-rcv-stream (mock/stub (fn [_] ws-stream))}
       (let [done (hva/observe (dj/watch-job nil job-id)
                               :on-next #(swap! seen conj %)
                               :on-complete #(reset! completed true))]
         (await (hva/wait-for #(= 1 (count @calls)) "the initial get-job"))
         (rx/push! ws-stream {:type :opened})
         (await (hva/wait-for #(= 2 (count @calls)) "the reconnect get-job starts"))
         (await (hva/settle))
         (t/is (= [[:get-job {:id job-id}] [:get-job {:id job-id}]] @calls))
         (t/is (empty? @seen))
         (t/is (false? @completed))
         (rx/push! terminal (job "failed" :error error))
         (await done)
         (t/is @completed)
         (t/is (= [{:status "failed" :error error}] @seen)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TERMINAL OUTCOMES AS VALUES
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest outcome-result-returns-the-artifact-on-completed
  (t/is (= {:resource-uri "uri"}
           (dj/outcome-result {:status "completed"
                               :result {:resource-uri "uri"}}))))

(t/deftest outcome-result-throws-on-failed-instead-of-hanging
  (try
    (dj/outcome-result {:status "failed"
                        :error {:type :internal :code :boom :hint "boom"}})
    (t/is false "a failed outcome must throw, never resolve empty")
    (catch :default cause
      (t/is (= :boom (:code (ex-data cause)))))))

(t/deftest outcome-result-throws-a-generic-error-on-failed-without-error
  ;; A cancelled export arrives as "failed" with no error (shared
  ;; user-status); one-shot readers still settle, with a generic error.
  (try
    (dj/outcome-result {:status "failed"})
    (t/is false "a failed outcome without error must still throw")
    (catch :default cause
      (t/is (= :export-failed (:code (ex-data cause)))))))

(t/deftest outcome-result-throws-on-cancelled
  (try
    (dj/outcome-result {:status "cancelled"})
    (t/is false "a cancelled outcome must throw, never resolve empty")
    (catch :default cause
      (t/is (= :export-failed (:code (ex-data cause)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; THE COMMANDS THAT FEED IT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- capture-requests!
  [requests]
  (fn [request]
    (swap! requests conj request)
    (rx/of {:status  200
            :uri     (:uri request)
            :headers {"content-type" "application/json"}
            :body    "{}"})))

(t/deftest ^:async the-commands-point-at-the-jobs-api
  (let [requests (atom [])]

    (await
     (mock/with-mocks*
       {http/fetch (mock/stub (capture-requests! requests))
        http/response->map (mock/stub identity)
        http/process-response-type (mock/stub (fn [_ response] (rx/of response)))}

       (await (hva/->promise (rp/cmd! :create-export-binfile-job
                                      {:file-ids #{job-id} :export-type :detach-libraries})))
       (await (hva/->promise (rp/cmd! :create-import-binfile-job {:project-id (str job-id)})))
       (await (hva/->promise (rp/cmd! :get-job {:id (str job-id)})))
       (await (hva/->promise (rp/cmd! :create-export-assets-job
                                      {:params {:exports []}})))

       (let [[export import read assets] @requests]
         (t/testing "the binfile export asks the backend, not the exporter service"
           (t/is (= :post (:method export)))
           (t/is (str/ends-with? (:path (:uri export))
                                 "/api/main/methods/create-export-binfile-job")))

         (t/testing "the import job needs no override: its name is the method"
           (t/is (= :post (:method import)))
           (t/is (str/ends-with? (:path (:uri import))
                                 "/api/main/methods/create-import-binfile-job")))

         (t/testing "the read is a get with the id of the job"
           (t/is (= :get (:method read)))
           (t/is (str/ends-with? (:path (:uri read))
                                 "/api/main/methods/get-job"))
           (t/is (= (str job-id) (:id (:query read)))))

         (t/testing "and the assets export joins the same door"
           (t/is (= :post (:method assets)))
           (t/is (str/ends-with? (:path (:uri assets))
                                 "/api/main/methods/create-export-assets-job"))))))))
