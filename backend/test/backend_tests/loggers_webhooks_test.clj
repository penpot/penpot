;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.loggers-webhooks-test
  (:require
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http.client :as http.client]
   [app.jobs :as jobs]
   [app.loggers.webhooks :as webhooks]
   [app.util.json :as json]
   [backend-tests.helpers :as th]
   [backend-tests.job-attempt-fixture :as attempt]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]])
  (:import
   java.io.InputStream
   java.io.IOException
   java.sql.SQLException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn decode-row
  [{:keys [props context] :as row}]
  (cond-> row
    (db/pgobject? props) (assoc :props (db/decode-transit-pgobject props))
    (db/pgobject? context) (assoc :context (db/decode-transit-pgobject context))))

(t/deftest process-event-handler-with-no-webhooks
  (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
    (let [prof (th/create-profile* 1 {:is-active true})
          res  (th/run-task! :process-webhook-event
                             {:event-blob
                              (transit/encode-str
                               {:type "command"
                                :name "create-project"
                                :props {:team-id (:default-team-id prof)}})})]

      (t/is (= 0 (:call-count @submit-mock)))
      (t/is (nil? res)))))

(t/deftest process-event-handler
  (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
    (let [prof (th/create-profile* 1 {:is-active true})
          whk  (th/create-webhook* {:team-id (:default-team-id prof)})
          res  (th/run-task! :process-webhook-event
                             {:event-blob
                              (transit/encode-str
                               {:type "command"
                                :name "create-project"
                                :props {:team-id (:default-team-id prof)}})})]

      (t/is (= 1 (:call-count @submit-mock)))
      (t/is (nil? res)))))

(t/deftest process-event-submits-consumed-config-subset
  (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
    (let [prof (th/create-profile* 1 {:is-active true})
          whk  (th/create-webhook* {:team-id (:default-team-id prof)})]
      (th/run-task! :process-webhook-event
                    {:event-blob
                     (transit/encode-str
                      {:type "command"
                       :name "create-project"
                       :props {:team-id (:default-team-id prof)}})})
      (t/is (= 1 (:call-count @submit-mock)))
      (let [options (second (:call-args @submit-mock))
            config  (get-in options [::jobs/params :config])]
        (t/is (= #{:id :uri :mtype} (set (keys config))))
        (t/is (= (:id whk) (:id config)))
        (t/is (= (:uri whk) (:uri config)))
        (t/is (= (:mtype whk) (:mtype config)))))))

(t/deftest process-event-falls-back-to-file-without-changing-json-payload
  (let [prof    (th/create-profile* 1 {:is-active true})
        other   (th/create-profile* 2 {:is-active true})
        project (th/create-project* 1 {:profile-id (:id prof)
                                       :team-id (:default-team-id prof)})
        file    (th/create-file* 1 {:profile-id (:id prof) :project-id (:id project)})
        whk     (th/create-webhook* {:team-id (:default-team-id other)})
        _       (th/create-webhook* {:team-id (:default-team-id prof)})
        event   {:type "command" :name "rename-file" :profile-id (:id prof)
                 :props {:file-id (:id file)}}]
    (th/db-exec! ["update project set team_id = ? where id = ?"
                  (:default-team-id other) (:id project)])
    (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}
                 http-mock   {:target 'app.http.client/req :return {:status 200}}]
      (th/run-task! :process-webhook-event {:event-blob (transit/encode-str event)})
      (let [delivery (-> @submit-mock :call-args second ::jobs/params)]
        (t/is (= 1 (:call-count @submit-mock)))
        (t/is (= (:id whk) (get-in delivery [:config :id])))
        (t/is (= event (transit/decode-str (:event delivery))))
        (th/run-task! :run-webhook delivery)
        (let [payload (-> @http-mock :call-args second :body json/decode)]
          (t/is (= 1 (:call-count @http-mock)))
          (t/is (= (str (:id file)) (get-in payload [:props :fileId])))
          (t/is (not (contains? (:props payload) :teamId))))))))

(t/deftest process-event-falls-back-to-project-without-adding-team
  (let [prof    (th/create-profile* 1 {:is-active true})
        project (th/create-project* 1 {:profile-id (:id prof)
                                       :team-id (:default-team-id prof)})
        whk     (th/create-webhook* {:team-id (:default-team-id prof)})
        event   {:type "command" :name "rename-file" :profile-id (:id prof)
                 :props {:project-id (:id project)}}]
    (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
      (th/run-task! :process-webhook-event {:event-blob (transit/encode-str event)})
      (let [delivery (-> @submit-mock :call-args second ::jobs/params)]
        (t/is (= 1 (:call-count @submit-mock)))
        (t/is (= (:id whk) (get-in delivery [:config :id])))
        (t/is (= event (transit/decode-str (:event delivery))))))))

(t/deftest process-event-file-fallback-cannot-route-after-hard-delete
  (let [prof    (th/create-profile* 1 {:is-active true})
        project (th/create-project* 1 {:profile-id (:id prof)
                                       :team-id (:default-team-id prof)})
        file    (th/create-file* 1 {:profile-id (:id prof) :project-id (:id project)})
        event   {:type "command" :name "rename-file" :profile-id (:id prof)
                 :props {:file-id (:id file)}}]
    (th/create-webhook* {:team-id (:default-team-id prof)})
    (th/delete-initial-file-base (:id file))
    (th/db-force-delete :file-data {:file-id (:id file)})
    (th/db-force-delete :file {:id (:id file)})
    (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
      (th/run-task! :process-webhook-event {:event-blob (transit/encode-str event)})
      (t/is (zero? (:call-count @submit-mock))))))

(t/deftest run-webhook-handler-1
  (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
    (let [prof (th/create-profile* 1 {:is-active true})
          whk  (th/create-webhook* {:team-id (:default-team-id prof)})
          evt  {:type "command"
                :name "create-project"
                :props {:team-id (:default-team-id prof)}}
          res  (th/run-task! :run-webhook
                             {:event (transit/encode-str evt)
                              :config whk})]

      (t/is (= 1 (:call-count @http-mock)))

      (let [rows (th/db-exec! ["select * from webhook_delivery where webhook_id=?"
                               (:id whk)])]
        (t/is (= 1 (count rows)))
        (t/is (nil? (-> rows first :error-code))))

      ;; Refresh webhook
      (let [whk' (th/db-get :webhook {:id (:id whk)})]
        (t/is (nil? (:error-code whk')))))))

(t/deftest run-webhook-handler-2
  (with-mocks [http-mock {:target 'app.http.client/req :return {:status 400}}]
    (let [prof (th/create-profile* 1 {:is-active true})
          whk  (th/create-webhook* {:team-id (:default-team-id prof)})
          evt  {:type "command"
                :name "create-project"
                :props {:team-id (:default-team-id prof)}}
          res  (th/run-task! :run-webhook
                             {:event (transit/encode-str evt)
                              :config whk})]

      (t/is (= 1 (:call-count @http-mock)))

      (let [rows (th/db-query :webhook-delivery {:webhook-id (:id whk)})]
        (t/is (= 1 (count rows)))
        (t/is (= "unexpected-status:400" (-> rows first :error-code))))

      ;; Refresh webhook
      (let [whk' (th/db-get :webhook {:id (:id whk)})]
        (t/is (= "unexpected-status:400" (:error-code whk')))
        (t/is (= 1 (:error-count whk'))))


      ;; RUN 2 times more

      (th/run-task! :run-webhook
                    {:event (transit/encode-str evt)
                     :config whk})

      (th/run-task! :run-webhook
                    {:event (transit/encode-str evt)
                     :config whk})


      (let [rows (th/db-query :webhook-delivery {:webhook-id (:id whk)})]
        (t/is (= 3 (count rows)))
        (t/is (= "unexpected-status:400" (-> rows first :error-code))))

      ;; Refresh webhook
      (let [whk' (th/db-get :webhook {:id (:id whk)})]
        (t/is (= "unexpected-status:400" (:error-code whk')))
        (t/is (= 3 (:error-count whk')))
        (t/is (false? (:is-active whk')))))))

(t/deftest webhook-json-round-trip-preserves-uuid-types
  "Integration test: drives process-webhook-event through the real pipeline
  (submit → decode → handler) to verify uuid types survive: the JSON hop
  carries only the opaque transit blob, and the handler decodes the typed
  event from it."
  (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
    (let [prof (th/create-profile* 1 {:is-active true})
          whk  (th/create-webhook* {:team-id (:default-team-id prof)})
          evt  {:type "command"
                :name "create-project"
                :props {:team-id (:default-team-id prof)}}]

      ;; Submit the job through the real pipeline (this creates a job row)
      (th/run-task! :process-webhook-event
                    {:event-blob (transit/encode-str evt)})

      ;; Now run the pending jobs (simulates dispatcher + runner)
      ;; This will decode the params from JSON and invoke the handler
      (th/run-pending-jobs)

      ;; The handler should have been invoked and created a webhook_delivery row
      ;; If uuid types were lost, the lookup would fail with a type error
      (let [rows (th/db-query :webhook-delivery {:webhook-id (:id whk)})]
        (t/is (= 1 (count rows)))
        (t/is (nil? (-> rows first :error-code))))

      ;; Refresh webhook
      (let [whk' (th/db-get :webhook {:id (:id whk)})]
        (t/is (nil? (:error-code whk')))))))

(t/deftest webhook-transit-round-trip-preserves-uuid-types
  "The run-webhook event travels as the original transit blob inside the
  JSON job props, so transit deliveries keep instant/UUID types (no wire
  change vs the legacy worker), whatever shape the event has."
  (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
    (let [prof (th/create-profile* 1 {:is-active true})
          whk  (th/create-webhook* {:team-id (:default-team-id prof)
                                    :mtype "application/transit+json"})
          evt  {:type "command"
                :name "create-project"
                :created-at (ct/now)
                :tracked-at (ct/now)
                :props {:team-id (:default-team-id prof)
                        :comment-id (uuid/next)}}]

      ;; through the real pipeline: process submits run-webhook, the
      ;; runner decodes it from JSON and delivers it
      (th/run-task! :process-webhook-event
                    {:event-blob (transit/encode-str evt)})
      (th/run-pending-jobs)

      (t/is (= 1 (:call-count @http-mock)))
      (let [req   (second (:call-args @http-mock))
            event (transit/decode-str (:body req))]
        (t/is (= "application/transit+json" (get-in req [:headers "content-type"])))
        (t/is (uuid? (get-in event [:props :team-id])))
        (t/is (uuid? (get-in event [:props :comment-id])))
        (t/is (inst? (:created-at event)))
        (t/is (inst? (:tracked-at event)))))))

(defn- create-delivery-fixture
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id profile)
        webhook (th/create-webhook* {:team-id team-id :mtype "application/transit+json"})
        event   {:id (uuid/next)
                 :type "command"
                 :name "create-project"
                 :profile-id (:id profile)
                 :created-at (ct/inst "2025-10-31T00:00:00Z")
                 :props {:team-id team-id :ids #{(uuid/next)}}}]
    {:webhook webhook :event event :blob (transit/encode-str event)}))

(defn- get-trigger-audit
  []
  (mapv decode-row (th/db-query :audit-log {:name "webhook" :type "trigger"})))

(defn- get-delivery-jobs
  []
  (th/db-query :job {:name "run-webhook"}))

(t/deftest revoked-webhook-event-rolls-back-delivery-jobs-and-audit
  (let [{:keys [blob]} (create-delivery-fixture)
        params         {:event-blob blob}
        job-id         (attempt/submit-and-claim :process-webhook-event :webhook-delivery params)
        submit         jobs/submit]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [cause (attempt/run-with-revocation
                   job-id
                   (fn [pause]
                     (with-redefs [jobs/submit (fn [cfg options]
                                                 (let [id (submit cfg options)]
                                                   (when (= :run-webhook (::jobs/name options))
                                                     (pause))
                                                   id))]
                       (th/run-claimed-handler th/*system* job-id params))))]
        (t/is (instance? InterruptedException cause))
        (t/is (empty? (get-delivery-jobs)))
        (t/is (empty? (get-trigger-audit)))
        (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))))))

(t/deftest active-webhook-event-commits-typed-delivery-and-audit
  (let [{:keys [event blob webhook]} (create-delivery-fixture)
        params                      {:event-blob blob}
        job-id                      (attempt/submit-and-claim :process-webhook-event :webhook-delivery params)
        unrelated                   (th/create-profile* 2 {:is-active true})]
    (th/create-webhook* {:team-id (:default-team-id unrelated)})
    (th/with-audit-config (conj cf/flags :nexus)
      (th/run-claimed-handler th/*system* job-id params))
    (let [rows   (get-delivery-jobs)
          job    (some->> rows first :id (jobs/get-job th/*system*))
          audits (get-trigger-audit)]
      (t/is (= 1 (count rows)))
      (t/is (= "webhook-delivery" (:queue job)))
      (t/is (= (update (select-keys webhook [:id :uri :mtype]) :id str)
               (get-in job [:params :config])))
      (t/is (= event (some-> job :params :event transit/decode-str)))
      (t/is (= 1 (count audits)))
      (t/is (= {:name (:name event) :event-id (:id event) :total-affected 1}
               (:props (first audits)))))))

(defn- submit-delivery
  []
  (let [{:keys [webhook blob]} (create-delivery-fixture)
        params                {:event blob :config (select-keys webhook [:id :uri :mtype])}
        id                    (:id webhook)
        job-id                (attempt/submit-and-claim :run-webhook :webhook-delivery params)]
    (th/db-update! :webhook {:error-count 2 :error-code "old-error"} {:id id})
    {:params params :job-id job-id :webhook-id id}))

(t/deftest revoked-webhook-delivery-does-not-record-the-http-response
  (let [{:keys [params job-id webhook-id]} (submit-delivery)
        webhook                          (th/db-get :webhook {:id webhook-id})
        calls                            (atom 0)
        interpret-response               webhooks/interpret-response
        run-handler                      (fn [pause]
                                           (with-redefs [http.client/req (fn [& _]
                                                                           (swap! calls inc)
                                                                           {:status 400})
                                                         webhooks/interpret-response
                                                         (fn [rsp]
                                                           ;; The HTTP call has returned.
                                                           (pause)
                                                           (interpret-response rsp))]
                                             (th/run-claimed-handler th/*system* job-id params)))
        cause                            (attempt/run-with-revocation job-id run-handler)]
    (t/is (instance? InterruptedException cause))
    (t/is (= 1 @calls))
    (t/is (empty? (th/db-query :webhook-delivery {:webhook-id webhook-id})))
    (t/is (= webhook (th/db-get :webhook {:id webhook-id})))
    (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))))

(t/deftest active-webhook-delivery-records-failure-and-deactivates
  (let [{:keys [params job-id webhook-id]} (submit-delivery)]
    (with-mocks [http-mock {:target 'app.http.client/req :return {:status 400}}]
      (th/run-claimed-handler th/*system* job-id params)
      (t/is (= 1 (:call-count @http-mock))))
    (let [rows    (th/db-query :webhook-delivery {:webhook-id webhook-id})
          webhook (th/db-get :webhook {:id webhook-id})]
      (t/is (= ["unexpected-status:400"] (mapv :error-code rows)))
      (t/is (= "unexpected-status:400" (:error-code webhook)))
      (t/is (= 3 (:error-count webhook)))
      (t/is (false? (:is-active webhook))))))

(defn- check-streamed-delivery
  [status close-fails?]
  (let [{:keys [params job-id webhook-id]} (submit-delivery)
        reads                            (atom 0)
        closes                           (atom 0)
        body                             (proxy [InputStream] []
                                           (read []
                                             (swap! reads inc)
                                             -1)
                                           (close []
                                             (swap! closes inc)
                                             (when close-fails?
                                               (throw (IOException. "response close failed")))))
        response                         {:status status :body body :headers {"content-type" ["text/plain"]}}]
    (with-mocks [http-mock {:target 'app.http.client/req :return response}]
      (th/run-claimed-handler th/*system* job-id params)
      (t/is (= 1 (:call-count @http-mock))))
    (t/is (= 0 @reads))
    (t/is (= 1 @closes))
    (let [[delivery :as deliveries] (th/db-query :webhook-delivery {:webhook-id webhook-id})]
      (t/is (= 1 (count deliveries)))
      (t/is (= {:status status} (some-> (:rsp-data delivery) db/decode-transit-pgobject)))
      [delivery (th/db-get :webhook {:id webhook-id})])))

(t/deftest streamed-webhook-success-records-only-the-status
  (let [[delivery webhook] (check-streamed-delivery 200 false)]
    (t/is (nil? (:error-code delivery)))
    (t/is (nil? (:error-code webhook)))
    (t/is (= 0 (:error-count webhook)))))

(t/deftest streamed-webhook-error-records-the-status-and-updates-the-counter
  (let [[delivery webhook] (check-streamed-delivery 400 false)]
    (t/is (= "unexpected-status:400" (:error-code delivery)))
    (t/is (= "unexpected-status:400" (:error-code webhook)))
    (t/is (= 3 (:error-count webhook)))
    (t/is (false? (:is-active webhook)))))

(t/deftest webhook-keeps-the-known-status-when-closing-the-stream-fails
  (let [[delivery webhook] (check-streamed-delivery 204 true)]
    (t/is (nil? (:error-code delivery)))
    (t/is (= 0 (:error-count webhook)))))

(t/deftest webhook-local-write-failure-rolls-back-delivery-and-does-not-repeat-it
  (let [{:keys [params job-id webhook-id]} (submit-delivery)
        webhook                          (th/db-get :webhook {:id webhook-id})
        update-row                       db/update!]
    (with-mocks [http-mock {:target 'app.http.client/req :return {:status 400}}]
      (with-redefs [db/update! (fn [conn table changes & args]
                                 (if (and (= :webhook table) (= false (:is-active changes)))
                                   ;; Fail the last write after delivery insertion
                                   ;; and incrementing the webhook's error count.
                                   (db/exec-one! conn ["SELECT 1 / 0"])
                                   (apply update-row conn table changes args)))]
        (t/is (thrown-with-msg? SQLException #"division by zero"
                                (th/run-claimed-handler th/*system* job-id params))))
      (t/is (= 1 (:call-count @http-mock))))
    (t/is (empty? (th/db-query :webhook-delivery {:webhook-id webhook-id})))
    (t/is (= webhook (th/db-get :webhook {:id webhook-id})))))

