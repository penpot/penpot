;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-audit-test
  (:require
   [app.common.pprint :as pp]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http.client :as http]
   [app.jobs :as-alias jobs]
   [app.loggers.audit :as audit]
   [app.loggers.database :as logdb]
   [app.loggers.mattermost :as logmm]
   [app.loggers.webhooks :as-alias webhooks]
   [app.main :as main]
   [app.metrics :as mtx]
   [app.metrics.definition :as-alias mdef]
   [app.rpc :as rpc]
   [app.rpc.climit :as climit]
   [app.rpc.commands.audit :as cmd-audit]
   [app.util.json :as json]
   [app.util.services :as sv]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [integrant.core :as ig]
   [mockery.core :refer [with-mocks]]
   [promesa.exec.csp :as sp]
   [yetti.request])
  (:import
   io.prometheus.client.Collector$MetricFamilySamples
   io.prometheus.client.CollectorRegistry
   io.prometheus.client.Counter
   io.prometheus.client.Counter$Child))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(defn decode-row
  [{:keys [props context] :as row}]
  (cond-> row
    (db/pgobject? props) (assoc :props (db/decode-transit-pgobject props))
    (db/pgobject? context) (assoc :context (db/decode-transit-pgobject context))))

(def http-request
  (reify
    yetti.request/IRequest
    (get-header [_ name]
      (case name
        "x-forwarded-for" "127.0.0.44"
        "x-real-ip" "127.0.0.43"))))

(t/deftest get-team-ids-resolves-mixed-entity-ids
  (let [project-owner (th/create-profile* 1 {:is-active true})
        file-owner    (th/create-profile* 2 {:is-active true})
        direct-owner  (th/create-profile* 3 {:is-active true})
        project       (th/create-project* 1 {:team-id (:default-team-id project-owner)
                                             :profile-id (:id project-owner)})
        file-project  (th/create-project* 2 {:team-id (:default-team-id file-owner)
                                             :profile-id (:id file-owner)})
        file          (th/create-file* 1 {:profile-id (:id file-owner)
                                          :project-id (:id file-project)})]
    (t/is (= #{(:default-team-id project-owner)
               (:default-team-id file-owner)
               (:default-team-id direct-owner)}
             (audit/get-team-ids th/*system* {:team-ids [(:default-team-id direct-owner)]
                                              :project-ids [(:id project)]
                                              :file-ids [(:id file)]})))))

(t/deftest duplicate-file-emits-one-projectable-event
  (th/with-audit-config #{:nexus :webhooks} [audit/submit real-audit-submit]
    (let [profile (th/create-profile* 1 {:is-active true})
          project (th/create-project* 1 {:team-id (:default-team-id profile)
                                         :profile-id (:id profile)})
          source  (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:id project)})]
      (binding [th/*system* (assoc th/*system* :app.rpc/methods (#'rpc/resolve-methods th/*system*))]
        (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
          (let [out       (th/command! {::th/type :duplicate-file
                                        ::rpc/profile-id (:id profile)
                                        :file-id (:id source)
                                        :name "Copy"})
                copy      (:result out)
                rows      (->> (th/db-exec! ["select * from audit_log where name in ('duplicate-file', 'create-file')"])
                               (mapv decode-row))
                event     (first rows)
                task      (-> @submit-mock :call-args-list first second ::jobs/params)
                webhook   (some-> (:event-blob task) transit/decode-str)]
            (t/is (nil? (:error out)))
            (t/is (uuid? (:id copy)))
            (t/is (not= (:id source) (:id copy)))
            (t/is (not (contains? copy :data)))
            (t/is (= 1 (count rows)))
            (t/is (= "duplicate-file" (:name event)))
            (t/is (= "command" (:type event)))
            (t/is (= "backend" (:source event)))
            (t/is (= (:id profile) (:profile-id event)))
            (t/is (= {:id (:id copy)
                      :file-id (:id source)
                      :project-id (:id project)
                      :team-id (:default-team-id profile)
                      :name (:name copy)
                      :created-at (ct/truncate (:created-at copy) :millisecond)
                      :modified-at (ct/truncate (:modified-at copy) :millisecond)
                      :revn (:revn copy)}
                     (select-keys (:props event) [:id :file-id :project-id :team-id :name
                                                  :created-at :modified-at :revn])))
            (t/is (= 1 (:call-count @submit-mock)))
            (t/is (= (:id event) (:id webhook)))
            (t/is (= (:props event) (:props webhook)))))))))

(t/deftest duplicate-file-ignores-forged-team-id-for-audit-and-webhooks
  (th/with-audit-config #{:nexus :webhooks} [audit/submit real-audit-submit]
    (let [profile       (th/create-profile* 1 {:is-active true})
          other-profile (th/create-profile* 2 {:is-active true})
          team-id       (:default-team-id profile)
          forged-id     (:default-team-id other-profile)
          project       (th/create-project* 1 {:team-id team-id
                                               :profile-id (:id profile)})
          source        (th/create-file* 1 {:profile-id (:id profile)
                                            :project-id (:id project)})
          webhook       (th/create-webhook* {:team-id team-id})
          _             (th/create-webhook* {:team-id forged-id})]
      (binding [th/*system* (assoc th/*system* :app.rpc/methods (#'rpc/resolve-methods th/*system*))]
        (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
          (let [out   (th/command! {::th/type :duplicate-file
                                    ::rpc/profile-id (:id profile)
                                    :file-id (:id source)
                                    :team-id forged-id
                                    :source-team-id forged-id
                                    :dest-team-id forged-id})
                rows  (->> (th/db-exec! ["select * from audit_log where name in ('duplicate-file', 'create-file')"])
                           (mapv decode-row))
                event (first rows)
                task  (-> @submit-mock :call-args-list first second ::jobs/params)
                blob  (:event-blob task)]
            (t/is (nil? (:error out)))
            (t/is (not= team-id forged-id))
            (t/is (= 1 (count rows)))
            (t/is (= (:id source) (get-in event [:props :file-id])))
            (t/is (= (get-in out [:result :id]) (get-in event [:props :id])))
            (t/is (= (:id profile) (:profile-id event)))
            (t/is (= (:id project) (get-in event [:props :project-id])))
            (t/is (= team-id (get-in event [:props :team-id])))
            (t/is (= team-id (get-in event [:props :source-team-id])))
            (t/is (= team-id (get-in event [:props :dest-team-id])))
            (t/is (= team-id (get-in (transit/decode-str blob) [:props :team-id])))
            (t/is (= 1 (:call-count @submit-mock)))
            (th/run-task! :process-webhook-event {:event-blob blob})
            (let [calls    (:call-args-list @submit-mock)
                  delivery (-> calls second second ::jobs/params)]
              (t/is (= 2 (count calls)))
              (t/is (= (:id webhook) (get-in delivery [:config :id])))
              (t/is (= (transit/decode-str blob)
                       (transit/decode-str (:event delivery)))))))))))

(t/deftest duplicate-file-keeps-loaded-team-after-project-moves
  (th/with-audit-config #{:nexus :webhooks} [audit/submit real-audit-submit]
    (let [profile       (th/create-profile* 1 {:is-active true})
          other-profile (th/create-profile* 2 {:is-active true})
          team-id       (:default-team-id profile)
          other-team-id (:default-team-id other-profile)
          project       (th/create-project* 1 {:team-id team-id :profile-id (:id profile)})
          source        (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
          webhook       (th/create-webhook* {:team-id team-id})
          _             (th/create-webhook* {:team-id other-team-id})
          prepare       audit/prepare-rpc-event]
      (binding [th/*system* (assoc th/*system* :app.rpc/methods (#'rpc/resolve-methods th/*system*))]
        (with-redefs [audit/get-team-ids
                      (fn [& _] (throw (ex-info "unexpected audit lookup" {})))
                      audit/prepare-rpc-event
                      (fn [cfg mdata params result]
                        (th/db-exec! ["update project set team_id = ? where id = ?"
                                      other-team-id (:id project)])
                        (prepare cfg mdata params result))]
          (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
            (let [out   (th/command! {::th/type :duplicate-file
                                      ::rpc/profile-id (:id profile)
                                      :file-id (:id source)})
                  rows  (mapv decode-row (th/db-exec! ["select * from audit_log where name = 'duplicate-file'"]))
                  event (first rows)
                  blob  (-> @submit-mock :call-args-list first second ::jobs/params :event-blob)]
              (t/is (nil? (:error out)))
              (t/is (= 1 (count rows)))
              (t/is (= team-id (get-in event [:props :team-id])))
              (t/is (= team-id (get-in event [:props :source-team-id])))
              (t/is (= team-id (get-in event [:props :dest-team-id])))
              (th/run-task! :process-webhook-event {:event-blob blob})
              (let [delivery (-> @submit-mock :call-args-list second second ::jobs/params)]
                (t/is (= (:id webhook) (get-in delivery [:config :id])))
                (t/is (= (:props event) (:props (transit/decode-str (:event delivery)))))))))))))

(defn check-file-producer-webhook
  [command initial-shared]
  (th/with-audit-config #{:nexus :webhooks} [audit/submit real-audit-submit]
    (let [profile       (th/create-profile* 1 {:is-active true})
          other-profile (th/create-profile* 2 {:is-active true})
          team-id       (:default-team-id profile)
          other-team-id (:default-team-id other-profile)
          project       (th/create-project* 1 {:team-id team-id :profile-id (:id profile)})
          file          (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
          library       (th/create-file* 2 {:profile-id (:id profile)
                                            :project-id (:id project)
                                            :is-shared true})
          webhook       (th/create-webhook* {:team-id team-id})
          _             (th/create-webhook* {:team-id other-team-id})]
      (when initial-shared
        (th/db-exec! ["update file set is_shared = true where id = ?" (:id file)]))
      (binding [th/*system* (assoc th/*system* :app.rpc/methods (#'rpc/resolve-methods th/*system*))]
        (with-redefs [audit/get-team-ids (fn [& _] (throw (ex-info "unexpected audit lookup" {})))]
          (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
            (let [params (merge {::rpc/profile-id (:id profile)
                                 :id (:id file)
                                 :file-id (:id file)
                                 :library-id (:id library)}
                                command)
                  out    (th/command! params)
                  rows   (mapv decode-row (th/db-exec! ["select * from audit_log where name = ?" (name (::th/type command))]))
                  event  (first rows)
                  blob   (-> @submit-mock :call-args-list first second ::jobs/params :event-blob)]
              (t/is (nil? (:error out)))
              (t/is (= 1 (count rows)))
              (t/is (= (:id profile) (:profile-id event)))
              (t/is (= team-id (get-in event [:props :team-id])))
              (th/db-exec! ["update project set team_id = ? where id = ?" other-team-id (:id project)])
              (th/run-task! :process-webhook-event {:event-blob blob})
              (let [calls    (:call-args-list @submit-mock)
                    delivery (-> calls second second ::jobs/params)]
                (t/is (= 2 (count calls)))
                (t/is (= (:id webhook) (get-in delivery [:config :id])))
                (t/is (= (:props event) (:props (transit/decode-str (:event delivery)))))))))))))

(t/deftest rename-file-webhook-keeps-operation-team
  (check-file-producer-webhook {::th/type :rename-file :name "Renamed"} false))

(t/deftest rename-file-webhook-survives-hard-delete-with-json-payload
  (th/with-audit-config #{:nexus :webhooks} [audit/submit real-audit-submit]
    (let [profile (th/create-profile* 1 {:is-active true})
          other   (th/create-profile* 2 {:is-active true})
          team-id (:default-team-id profile)
          project (th/create-project* 1 {:team-id team-id :profile-id (:id profile)})
          file    (th/create-file* 1 {:project-id (:id project) :profile-id (:id profile)})
          webhook (th/create-webhook* {:team-id team-id})
          _       (th/create-webhook* {:team-id (:default-team-id other)})]
      (binding [th/*system* (assoc th/*system* :app.rpc/methods (#'rpc/resolve-methods th/*system*))]
        (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}
                     http-mock   {:target 'app.http.client/req :return {:status 200}}]
          (let [out   (th/command! {::th/type :rename-file
                                    ::rpc/profile-id (:id profile)
                                    :id (:id file)
                                    :name "Renamed"})
                row   (-> (th/db-exec! ["select * from audit_log where name = 'rename-file'"]) first decode-row)
                blob  (-> @submit-mock :call-args-list first second ::jobs/params :event-blob)]
            (t/is (nil? (:error out)))
            (t/is (= team-id (get-in row [:props :team-id])))
            (th/delete-initial-file-base (:id file))
            (th/db-force-delete :file-data {:file-id (:id file)})
            (th/db-force-delete :file {:id (:id file)})
            (th/run-task! :process-webhook-event {:event-blob blob})
            (let [calls    (:call-args-list @submit-mock)
                  delivery (-> calls second second ::jobs/params)]
              (t/is (= 2 (count calls)))
              (t/is (= (:id webhook) (get-in delivery [:config :id])))
              (t/is (= (:props row) (:props (transit/decode-str (:event delivery)))))
              (th/run-task! :run-webhook delivery)
              (let [request (second (:call-args @http-mock))
                    payload (json/decode (:body request))]
                (t/is (= 1 (:call-count @http-mock)))
                (t/is (= "application/json" (get-in request [:headers "content-type"])))
                (t/is (= (str (:id row)) (:id payload)))
                (t/is (= (str (:id profile)) (:profileId payload)))
                (t/is (= (str team-id) (get-in payload [:props :teamId])))
                (t/is (= (str (:id project)) (get-in payload [:props :projectId])))
                (t/is (= (str (:id file)) (get-in payload [:props :id])))))))))))

(t/deftest unshare-file-webhook-keeps-operation-team
  (check-file-producer-webhook {::th/type :set-file-shared :is-shared false} true))

(t/deftest link-library-webhook-keeps-operation-team
  (check-file-producer-webhook {::th/type :link-file-to-library} false))

(t/deftest unlink-library-webhook-keeps-operation-team
  (check-file-producer-webhook {::th/type :unlink-file-from-library} false))

(t/deftest legacy-export-webhook-keeps-operation-team
  (check-file-producer-webhook {::th/type :export-binfile} false))

(defn check-lightweight-shared-webhook
  [initial-shared desired-shared]
  (th/with-audit-config #{:nexus :webhooks} [audit/submit real-audit-submit]
    (let [profile (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id profile)
          project (th/create-project* 1 {:team-id team-id :profile-id (:id profile)})
          file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
          webhook (th/create-webhook* {:team-id team-id})]
      (when initial-shared
        (th/db-exec! ["update file set is_shared = true where id = ?" (:id file)]))
      (binding [th/*system* (assoc th/*system* :app.rpc/methods (#'rpc/resolve-methods th/*system*))]
        (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
          (let [out   (th/command! {::th/type :set-file-shared ::rpc/profile-id (:id profile)
                                    :id (:id file) :is-shared desired-shared})
                blob  (-> @submit-mock :call-args-list first second ::jobs/params :event-blob)
                event (transit/decode-str blob)]
            (t/is (nil? (:error out)))
            (t/is (= team-id (get-in event [:props :team-id])))
            (th/run-task! :process-webhook-event {:event-blob blob})
            (let [calls    (:call-args-list @submit-mock)
                  delivery (-> calls second second ::jobs/params)]
              (t/is (= 2 (count calls)))
              (t/is (= (:id webhook) (get-in delivery [:config :id])))
              (t/is (= (:props event) (:props (transit/decode-str (:event delivery))))))))))))

(t/deftest share-file-webhook-has-operation-team
  (check-lightweight-shared-webhook false true))

(t/deftest already-shared-file-webhook-has-operation-team
  (check-lightweight-shared-webhook true true))

(t/deftest already-unshared-file-webhook-has-operation-team
  (check-lightweight-shared-webhook false false))

(t/deftest push-audit-events-limit-is-keyed-by-profile
  ;; Regression guard. This command asks for a per-profile limit, but it used
  ;; to declare it as a plain keyword next to `::climit/key-fn`, metadata that
  ;; `climit/wrap` does not read: it takes the key only from the positional
  ;; `key-fn` of the vector form. That silently turned the limit into a single
  ;; shared one, so one stuck call ended up rejecting the audit batches of
  ;; every profile on the instance. Two profiles must not share a limiter.
  (th/with-climit [climit {:submit-audit-events/by-profile
                           {:permits 1 :queue 1 :timeout 30000}}]
    (let [;; The metadata declared by the command itself, that is what the test
          ;; has to cover.
          mdata   (meta (ns-resolve 'app.rpc.commands.audit 'sm$push-audit-events))

          gate    (promise)
          entered (promise)
          calls   (atom 0)
          handler (fn [_ _]
                    (when (= 1 (swap! calls inc))
                      (deliver entered true)
                      @gate)
                    :ok)
          wrapped (climit/wrap {::rpc/climit climit} handler mdata)
          call    (fn [profile-id]
                    (wrapped {::rpc/climit climit} {::rpc/profile-id profile-id}))
          pid-a   (uuid/next)
          pid-b   (uuid/next)
          holder  (future (call pid-a))]

      ;; The first call stays inside the handler holding the only permit.
      (t/is (true? (deref entered 2000 false)))

      ;; Another call from the SAME profile shares the limiter, so it waits.
      (let [same (future (call pid-a))]
        (t/is (= :waiting (deref same 300 :waiting))))

      ;; A different profile owns a different limiter and is served right away.
      ;; With the shared limiter (the bug) this one waits too and times out.
      (t/is (= :ok (deref (future (call pid-b)) 2000 :timeout)))

      (deliver gate true)
      (t/is (= :ok (deref holder 2000 :timeout))))))

(t/deftest prepare-context-initiator-is-plain-string
  ;; The initiator must always be a plain string, never a keyword: shared-key
  ;; authenticated callers (exporter, admin-console) arrive as keywords on
  ;; :app.http/auth-key-id and transit would persist them as "~:exporter".
  (let [base {:headers {"x-forwarded-for" "127.0.0.44"}}]
    (t/is (= "app" (:initiator (audit/prepare-context-from-request base))))
    (t/is (= "exporter"
             (:initiator (audit/prepare-context-from-request
                          (assoc base :app.http/auth-key-id :exporter)))))
    (t/is (= "admin-console"
             (:initiator (audit/prepare-context-from-request
                          (assoc base :app.http/auth-key-id :admin-console)))))
    (t/is (string? (:initiator (audit/prepare-context-from-request
                                (assoc base :app.http/auth-key-id :nexus)))))))

(t/deftest push-events-1
  (th/with-audit-config #{:nexus}
    (let [prof    (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id prof)
          proj-id (:default-project-id prof)

          params  {::th/type :push-audit-events
                   ::rpc/profile-id (:id prof)
                   :events [{:name "navigate"
                             :props {:project-id (str proj-id)
                                     :team-id (str team-id)
                                     :route "dashboard-files"}
                             :context {:engine "blink"}
                             :profile-id (:id prof)
                             :timestamp (ct/now)
                             :type "action"}]}

          params  (with-meta params
                    {:app.http/request http-request})

          out     (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))

      (let [[row :as rows] (->> (th/db-exec! ["select * from audit_log"])
                                (mapv decode-row))]
        ;; (pp/pprint rows)
        (t/is (= 1 (count rows)))
        (t/is (= (:id prof) (:profile-id row)))
        (t/is (= "navigate" (:name row)))
        (t/is (= "frontend" (:source row)))))))

(t/deftest push-events-2
  (th/with-audit-config #{:nexus}
    (let [prof    (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id prof)
          proj-id (:default-project-id prof)

          params  {::th/type :push-audit-events
                   ::rpc/profile-id (:id prof)
                   :events [{:name "navigate"
                             :props {:project-id (str proj-id)
                                     :team-id (str team-id)
                                     :route "dashboard-files"}
                             :context {:engine "blink"}
                             :profile-id uuid/zero
                             :timestamp (ct/now)
                             :type "action"}]}
          params  (with-meta params
                    {:app.http/request http-request})
          out     (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))

      (let [[row :as rows] (->> (th/db-exec! ["select * from audit_log"])
                                (mapv decode-row))]
        ;; (pp/pprint rows)
        (t/is (= 1 (count rows)))
        (t/is (= (:id prof) (:profile-id row)))
        (t/is (= "navigate" (:name row)))
        (t/is (= "frontend" (:source row)))))))

(t/deftest push-events-preserves-missing-team-in-full-and-shadow
  (th/with-audit-config #{:nexus :telemetry}
    (let [profile (th/create-profile* 1 {:is-active true})
          project-id (:default-project-id profile)
          params {::th/type :push-audit-events
                  ::rpc/profile-id (:id profile)
                  :events [{:name "use-library-color"
                            :props {:project-id project-id}
                            :timestamp (ct/now)
                            :type "action"}]}
          out (th/command! (with-meta params {:app.http/request http-request}))
          rows (mapv decode-row (th/db-exec! ["select * from audit_log"]))]
      (t/is (nil? (:error out)))
      (t/is (= #{"frontend" "telemetry:frontend"} (set (map :source rows))))
      (t/is (every? #(not (contains? (:props %) :team-id)) rows))
      (t/is (every? #(= project-id (get-in % [:props :project-id])) rows)))))

(t/deftest push-events-preserves-foreign-and-malformed-entity-props
  (th/with-audit-config #{:nexus}
    (let [prof       (th/create-profile* 1 {:is-active true})
          other      (th/create-profile* 2 {:is-active true})
          file       (th/create-file* 1 {:profile-id (:id prof)
                                         :project-id (:default-project-id prof)})
          params     {::th/type :push-audit-events
                      ::rpc/profile-id (:id prof)
                      :events [{:name "foreign-project"
                                :props {:project-id (str (:default-project-id other))}
                                :timestamp (ct/now)
                                :type "action"}
                               {:name "foreign-project-own-file"
                                :props {:project-id (str (:default-project-id other))
                                        :file-id (str (:id file))}
                                :timestamp (ct/now)
                                :type "action"}
                               {:name "malformed-project"
                                :props {:project-id "garbage"}
                                :timestamp (ct/now)
                                :type "action"}]}
          params     (with-meta params {:app.http/request http-request})
          out        (th/command! params)]
      (t/is (nil? (:error out)))
      (let [rows   (mapv decode-row (th/db-exec! ["select * from audit_log"]))
            by-name (into {} (map (juxt :name :props)) rows)]
        (t/is (= 3 (count rows)))
        (t/is (not (contains? (get by-name "foreign-project") :team-id)))
        (t/is (not (contains? (get by-name "foreign-project-own-file") :team-id)))
        (t/is (= (str (:id file)) (get-in by-name ["foreign-project-own-file" :file-id])))
        (t/is (= "garbage" (get-in by-name ["malformed-project" :project-id])))
        (t/is (not (contains? (get by-name "malformed-project") :team-id)))))))

(t/deftest push-events-enrichment-preserves-explicit-team-id
  (th/with-audit-config #{:nexus}
    (let [prof    (th/create-profile* 1 {:is-active true})
          other   (th/create-profile* 2 {:is-active true})
          params  {::th/type :push-audit-events
                   ::rpc/profile-id (:id prof)
                   :events [{:name "navigate"
                             :props {:team-id (str (:default-team-id other))
                                     :project-id (str (:default-project-id prof))
                                     :route "workspace"}
                             :timestamp (ct/now)
                             :type "action"}]}
          params  (with-meta params {:app.http/request http-request})
          out     (th/command! params)]
      (t/is (nil? (:error out)))
      (let [[row] (mapv decode-row (th/db-exec! ["select * from audit_log"]))]
        (t/is (= (str (:default-team-id other)) (get-in row [:props :team-id])))))))

(t/deftest public-ingest-preserves-repeated-team-route-params
  (th/with-audit-config #{:nexus}
    (let [profile  (th/create-profile* 1 {:is-active true})
          teams    [(str (uuid/next)) (str (:default-team-id profile))]
          params   {::th/type :push-audit-events
                    ::rpc/profile-id (:id profile)
                    :events [{:name "navigate"
                              :type "action"
                              :timestamp (ct/now)
                              :props {:team-id teams
                                      :project-id (:default-project-id profile)}}]}
          out      (th/command! (with-meta params {:app.http/request http-request}))
          rows     (mapv decode-row (th/db-exec! ["select * from audit_log"]))]
      (t/is (nil? (:error out)))
      (t/is (= 1 (count rows)))
      (t/is (= teams (get-in (first rows) [:props :team-id]))))))

(t/deftest push-events-preserves-client-team-in-telemetry
  (th/with-audit-config #{:nexus :telemetry}
    (let [profile (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id profile)
          params  {::th/type :push-audit-events
                   ::rpc/profile-id (:id profile)
                   :events [{:name "use-library-color"
                             :props {:team-id team-id}
                             :timestamp (ct/now)
                             :type "action"}]}
          out     (th/command! (with-meta params {:app.http/request http-request}))
          rows    (->> (th/db-exec! ["select * from audit_log"])
                       (mapv decode-row))]
      (t/is (nil? (:error out)))
      (t/is (= #{"frontend" "telemetry:frontend"} (set (map :source rows))))
      (t/is (every? #(= team-id (get-in % [:props :team-id])) rows)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TELEMETRY MODE (frontend ingest)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest push-events-telemetry-mode-stores-anonymized-row
  ;; Without an audit consumer, telemetry stores only a reduced shadow row.
  (th/with-audit-config #{:telemetry}
    (let [prof    (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id prof)
          proj-id (:default-project-id prof)

          params  {::th/type :push-audit-events
                   ::rpc/profile-id (:id prof)
                   :events [{:name "navigate"
                             :props {:project-id (str proj-id)
                                     :team-id (str team-id)
                                     :route "dashboard-files"}
                             :context {:browser "Chrome"
                                       :browser-version "120.0"
                                       :os "Linux"
                                       :version "2.0.0"
                                       :session "should-be-stripped"
                                       :external-session-id "also-stripped"
                                       :initiator "app"}
                             :timestamp (ct/now)
                             :type "action"}]}

          params  (with-meta params
                    {:app.http/request http-request})
          out     (th/command! params)]

      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))

      (let [[row :as rows] (->> (th/db-exec! ["select * from audit_log"])
                                (mapv decode-row))]
        (t/is (= 1 (count rows)))
        ;; source is telemetry:frontend, not frontend
        (t/is (= "telemetry:frontend" (:source row)))
        ;; profile-id preserved
        (t/is (= (:id prof) (:profile-id row)))
        ;; event name preserved
        (t/is (= "navigate" (:name row)))
        ;; navigate events keep route and team-id; other keys stripped
        (t/is (= {:route "dashboard-files"
                  :team-id (str team-id)}
                 (:props row)))
        ;; ip zeroed
        (t/is (= "0.0.0.0" (str (:ip-addr row))))
        ;; timestamps truncated to day precision
        (let [day-now (ct/truncate (ct/now) :days)]
          (t/is (= day-now (:created-at row)))
          (t/is (= day-now (:tracked-at row))))
        ;; context only contains safe keys
        (let [ctx (:context row)]
          (t/is (contains? ctx :browser))
          (t/is (= "Chrome" (:browser ctx)))
          (t/is (contains? ctx :os))
          (t/is (= "Linux" (:os ctx)))
          ;; session-linking keys stripped
          (t/is (not (contains? ctx :session)))
          (t/is (not (contains? ctx :external-session-id))))))))

(t/deftest push-events-both-flags-creates-two-rows
  ;; A consumer and telemetry together produce full and reduced rows.
  ;; The profile is created before enabling :admin-console: team
  ;; bootstrap calls the real nitrate client, which is unconfigured
  ;; in tests.
  (let [prof (th/create-profile* 1 {:is-active true})]
    (th/with-audit-config #{:telemetry :nexus :admin-console}
      (let [params {::th/type :push-audit-events
                    ::rpc/profile-id (:id prof)
                    :events [{:name "navigate"
                              :props {:route "dashboard"}
                              :context {:browser "Chrome"
                                        :version "2.0.0"
                                        :initiator "app"}
                              :timestamp (ct/now)
                              :type "action"}]}
            params (with-meta params
                     {:app.http/request http-request})
            out    (th/command! params)]

        (t/is (nil? (:error out)))

        (let [[row1 row2 :as rows] (->> (th/db-exec! ["select * from audit_log order by source"])
                                        (mapv decode-row))]
          (t/is (= 2 (count rows)))
          ;; First row: full audit-log entry
          (t/is (= "frontend" (:source row1)))
          (t/is (contains? (:props row1) :route))
          (t/is (not= "0.0.0.0" (str (:ip-addr row1))))
          ;; Second row: telemetry entry
          (t/is (= "telemetry:frontend" (:source row2)))
          (t/is (= "0.0.0.0" (str (:ip-addr row2))))
          (let [day-now (ct/truncate (ct/now) :days)]
            (t/is (= day-now (:created-at row2)))
            (t/is (= day-now (:tracked-at row2)))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; BACKEND PROCESS-EVENT PATH (RPC commands)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest backend-process-event-only-persisted-rows
  (th/with-audit-config #{:nexus}
    (let [prof  (th/create-profile* 1 {:is-active true})
          event {:id (uuid/next)
                 :type "action"
                 :name "test-cmd"
                 :profile-id (:id prof)
                 :props {:full-key "full-val"}
                 :context {:version "2.0.0" :initiator "app"}
                 :tracked-at (ct/now)
                 :created-at (ct/now)
                 :source "backend"}]
      (audit/submit* th/*system* event)
      (let [[row :as rows] (->> (th/db-exec! ["select * from audit_log"])
                                (mapv decode-row))]
        (t/is (= 1 (count rows)))
        (t/is (= "backend" (:source row)))
        (t/is (= "full-val" (get-in row [:props :full-key])))
        (t/is (not= "0.0.0.0" (str (:ip-addr row))))))))

(t/deftest backend-process-event-only-telemetry
  (th/with-audit-config #{:telemetry}
    (let [prof  (th/create-profile* 1 {:is-active true})
          event {:id (uuid/next)
                 :type "action"
                 :name "test-cmd"
                 :profile-id (:id prof)
                 :props {:full-key "full-val"}
                 :context {:version "2.0.0" :initiator "app"}
                 :tracked-at (ct/now)
                 :created-at (ct/now)
                 :source "backend"}]
      (audit/submit* th/*system* event)
      (let [[row :as rows] (->> (th/db-exec! ["select * from audit_log"])
                                (mapv decode-row))]
        (t/is (= 1 (count rows)))
        (t/is (= "telemetry:backend" (:source row)))
        (t/is (= "0.0.0.0" (str (:ip-addr row))))))))

(t/deftest backend-process-event-both-flags-creates-two-rows
  ;; When persistence and :telemetry are active, the backend
  ;; process-event must store two rows: one full audit entry and one
  ;; telemetry entry.
  (th/with-audit-config #{:nexus :telemetry}
    (let [prof  (th/create-profile* 1 {:is-active true})
          event {:id (uuid/next)
                 :type "action"
                 :name "test-cmd"
                 :profile-id (:id prof)
                 :props {:keep-me "important"}
                 :context {:version "2.0.0" :initiator "app"}
                 :tracked-at (ct/now)
                 :created-at (ct/now)
                 :source "backend"}]
      (audit/submit* th/*system* event)
      (let [[row1 row2 :as rows] (->> (th/db-exec! ["select * from audit_log order by source"])
                                      (mapv decode-row))]
        (t/is (= 2 (count rows)))
        ;; First row: full audit-log entry
        (t/is (= "backend" (:source row1)))
        (t/is (= "important" (get-in row1 [:props :keep-me])))
        (t/is (not= "0.0.0.0" (str (:ip-addr row1))))
        ;; Second row: telemetry entry
        (t/is (= "telemetry:backend" (:source row2)))
        (t/is (= "0.0.0.0" (str (:ip-addr row2))))
        (let [day-now (ct/truncate (ct/now) :days)]
          (t/is (= day-now (:created-at row2)))
          (t/is (= day-now (:tracked-at row2))))))))

(t/deftest backend-process-event-forwards-id-to-webhook-task
  ;; The `webhook/trigger` row links back to its origin event through
  ;; props `:event-id`, so `process-event` must forward the stored row
  ;; id to the `:process-webhook-event` worker task. Regression test:
  ;; the id used to be generated inside `append-audit-entry` without
  ;; ever reaching the worker params, so `:event-id` always landed nil.
  (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
    (th/with-audit-config #{:nexus :webhooks}
      (let [prof  (th/create-profile* 1 {:is-active true})
            event {:type "action"
                   :name "delete-project"
                   :profile-id (:id prof)
                   :props {:team-id (:default-team-id prof)}
                   :context {:version "2.0.0" :initiator "app"}
                   :tracked-at (ct/now)
                   :created-at (ct/now)
                   :source "backend"
                   :app.loggers.webhooks/event? true}]
        (audit/submit* th/*system* event)
        (let [[row :as rows] (->> (th/db-exec! ["select * from audit_log"])
                                  (mapv decode-row))]
          (t/is (= 1 (count rows)))
          (t/is (= 1 (:call-count @submit-mock)))
          (let [params (-> @submit-mock :call-args-list first second ::jobs/params)
                task-event (transit/decode-str (:event-blob params))]
            (t/is (some? (:id task-event)))
            (t/is (= (:id row) (:id task-event)))))))))

(t/deftest backend-process-event-telemetry-row-gets-own-id
  ;; When persistence and `:telemetry` are active, the shadow
  ;; telemetry row must not reuse the full row id (shared PK), while
  ;; the webhook task still carries the full row id.
  (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
    (th/with-audit-config #{:nexus :telemetry :webhooks}
      (let [prof  (th/create-profile* 1 {:is-active true})
            event {:type "action"
                   :name "delete-project"
                   :profile-id (:id prof)
                   :props {:team-id (:default-team-id prof)}
                   :context {:version "2.0.0" :initiator "app"}
                   :tracked-at (ct/now)
                   :created-at (ct/now)
                   :source "backend"
                   :app.loggers.webhooks/event? true}]
        (audit/submit* th/*system* event)
        (let [[row1 row2 :as rows] (->> (th/db-exec! ["select * from audit_log order by source"])
                                        (mapv decode-row))]
          (t/is (= 2 (count rows)))
          (t/is (not= (:id row1) (:id row2)))
          (let [params (-> @submit-mock :call-args-list first second ::jobs/params)
                task-event (transit/decode-str (:event-blob params))]
            (t/is (= (:id (first (filter #(= "backend" (:source %)) rows)))
                     (:id task-event)))))))))

(t/deftest process-event-stores-no-row-without-a-consumer
  ;; No cursor consumer means no full row, even when a webhook is active:
  ;; the webhook job carries the event blob and does not read the buffer.
  (with-mocks [submit-mock {:target 'app.jobs/submit :return nil}]
    (th/with-audit-config #{:webhooks}
      (let [prof  (th/create-profile* 1 {:is-active true})
            event {:type "action"
                   :name "delete-project"
                   :profile-id (:id prof)
                   :props {:team-id (:default-team-id prof)}
                   :context {:version "2.0.0" :initiator "app"}
                   :tracked-at (ct/now)
                   :created-at (ct/now)
                   :source "backend"
                   :app.loggers.webhooks/event? true}]
        (audit/submit* th/*system* event)
        (t/is (= 0 (count (th/db-exec! ["select * from audit_log"]))))
        (t/is (= 1 (:call-count @submit-mock)))))))

(t/deftest process-event-stores-row-with-a-single-consumer
  ;; A single consumer is enough to make the backend persist full rows.
  (th/with-audit-config #{:nexus}
    (let [prof  (th/create-profile* 1 {:is-active true})
          event {:type "action"
                 :name "delete-project"
                 :profile-id (:id prof)
                 :props {:team-id (:default-team-id prof)}
                 :context {:version "2.0.0" :initiator "app"}
                 :tracked-at (ct/now)
                 :created-at (ct/now)
                 :source "backend"}]
      (audit/submit* th/*system* event)
      (let [[row :as rows] (->> (th/db-exec! ["select * from audit_log"])
                                (mapv decode-row))]
        (t/is (= 1 (count rows)))
        (t/is (= "backend" (:source row)))))))

(t/deftest push-events-disabled-when-no-flags-and-no-telemetry
  ;; When neither persistence nor telemetry is enabled, no rows should
  ;; be stored.
  (th/with-audit-config #{}
    (let [prof   (th/create-profile* 1 {:is-active true})
          params {::th/type :push-audit-events
                  ::rpc/profile-id (:id prof)
                  :events [{:name "navigate"
                            :props {:route "dashboard"}
                            :timestamp (ct/now)
                            :type "action"}]}
          params (with-meta params
                   {:app.http/request http-request})
          out    (th/command! params)]

      (t/is (nil? (:error out)))
      (t/is (= 0 (count (th/db-exec! ["select * from audit_log"])))))))

(t/deftest push-events-error-reporting-without-a-consumer
  ;; :error-reporting tells the frontend to collect events, so the ingest
  ;; must accept the batch and hand crash events to the reporters even
  ;; with no cursor consumer and no telemetry. No rows are stored.
  (with-mocks [db-emit {:target 'app.loggers.database/emit :return nil}
               mm-emit {:target 'app.loggers.mattermost/emit :return nil}]
    (th/with-audit-config #{:error-reporting}
      (let [prof   (th/create-profile* 1 {:is-active true})
            params {::th/type :push-audit-events
                    ::rpc/profile-id (:id prof)
                    :events [{:name "unhandled-exception"
                              :props {:hint "crash"}
                              :timestamp (ct/now)
                              :type "action"}]}
            params (with-meta params
                     {:app.http/request http-request})
            out    (th/command! params)]
        (t/is (nil? (:error out)))
        (t/is (= 1 (:call-count @db-emit)))
        (t/is (= 1 (:call-count @mm-emit)))
        (t/is (= 0 (count (th/db-exec! ["select * from audit_log"]))))))))

(defn- check-frontend-error-reports
  [flags persist?]
  (let [profile  (th/create-profile* 1 {:is-active true})
        requests (atom [])
        real-get @#'cf/get]
    (th/with-audit-config flags
      [logdb/enabled (atom true)
       logmm/enabled (atom true)
       cf/get (fn
                ([k] (if (= k :error-report-webhook) "https://example.invalid/hook" (real-get k)))
                ([k default] (if (= k :error-report-webhook) "https://example.invalid/hook" (real-get k default))))
       http/req (fn [_ request _]
                  (swap! requests conj (json/decode (:body request)))
                  {:status 200})]
      (let [db-input  (sp/chan)
            mm-input  (sp/chan)
            db-report (with-redefs [sp/chan (constantly db-input)]
                        (ig/init-key :app.loggers.database/reporter {::db/pool th/*pool*}))
            mm-report (with-redefs [sp/chan (constantly mm-input)]
                        (ig/init-key :app.loggers.mattermost/reporter {::http/client :dummy}))
            db-thread ^Thread (::logdb/thread db-report)
            mm-thread ^Thread (::logmm/thread mm-report)
            sentinel  (with-meta {:id (uuid/next) :type "action" :name "sentinel"
                                  :context {} :props {:hint "sentinel"}}
                        {::audit/event true})]
        (try
          (let [cfg       (assoc th/*system*
                                 ::logdb/reporter db-report
                                 ::logmm/reporter mm-report
                                 ::rpc/module "main"
                                 ::rpc/type "command"
                                 ::rpc/metrics-id :rpc-main-timing)
                method    (ns-resolve 'app.rpc.commands.audit 'sm$push-audit-events)
                process   (ns-resolve 'app.rpc 'process-method)
                wrap      (ns-resolve 'app.rpc 'wrap)
                [key rpc] (process cfg wrap [@method (meta method)])
                system    (assoc-in th/*system* [:app.rpc/methods key] rpc)
                event     (fn [name type hint]
                            {:name name :type type :props {:hint hint}
                             :context {:version "test"} :timestamp (ct/now)})
                result    (binding [th/*system* system]
                            (th/command! {::th/type :push-audit-events
                                          ::rpc/profile-id (:id profile)
                                          :events [(event "unhandled-exception" "action" "first crash")
                                                   (event "exception-page" "action" "second crash")
                                                   (event "navigate" "action" "ordinary")
                                                   (event "unhandled-exception" "trigger" "wrong type")]}))]
            (t/is (nil? (:error result)))
            ;; A second unbuffered put completes after the preceding item has
            ;; been processed, so the sentinel bounds both asynchronous loops.
            (t/is (true? (sp/put! db-input (assoc sentinel :id (uuid/next)) 5000 ::timeout)))
            (t/is (true? (sp/put! db-input sentinel 5000 ::timeout)))
            (t/is (true? (sp/put! mm-input sentinel 5000 ::timeout)))
            (t/is (true? (sp/put! mm-input sentinel 5000 ::timeout)))
            (let [stored     (->> (th/db-exec! ["select * from server_error_report"])
                                  (map #(update % :content db/decode-transit-pgobject))
                                  (remove #(= "sentinel" (get-in % [:content :hint]))))
                  reports    (into {} (map (juxt #(get-in % [:content :hint]) identity)) stored)
                  bodies     (map :text @requests)
                  rows       (mapv decode-row (th/db-exec! ["select * from audit_log"]))
                  sources    (group-by :source rows)
                  telemetry? (contains? flags :telemetry)]
              (t/is (= 2 (count stored)))
              (t/is (= #{"first crash" "second crash"} (set (keys reports))))
              (t/is (every? uuid? (map :id (vals reports))))
              (t/is (= 2 (count (set (map :id (vals reports))))))
              (doseq [[hint kind] [["first crash" "unhandled-exception"]
                                   ["second crash" "exception-page"]]]
                (let [report (get reports hint)
                      body   (first (filter #(str/includes? % hint) bodies))]
                  (t/is (= kind (get-in report [:content :kind])))
                  (t/is (= 4 (:source report)))
                  (t/is (and body (:id report)
                             (str/includes? body (str "dbg/error/" (:id report)))))))
              (t/is (= 2 (count (remove #(str/includes? % "sentinel") bodies))))
              (t/is (= (cond-> {}
                         persist? (assoc "frontend" 4)
                         telemetry? (assoc "telemetry:frontend" 4))
                       (frequencies (map :source rows))))
              (doseq [[hint kind] [["first crash" "unhandled-exception"]
                                   ["second crash" "exception-page"]]]
                (let [report              (get reports hint)
                      matches?            #(and (= kind (:name %)) (= "action" (:type %)))
                      [full :as full-rows] (filter matches? (get sources "frontend"))
                      [shadow :as shadows] (filter matches? (get sources "telemetry:frontend"))]
                  (t/is (= (if persist? 1 0) (count full-rows)))
                  (when persist?
                    (t/is (= hint (get-in full [:props :hint])))
                    (t/is (uuid? (:id full)))
                    (t/is (not= (:id report) (:id full))))
                  (when telemetry?
                    (t/is (= 1 (count shadows)))
                    (t/is (uuid? (:id shadow)))
                    (t/is (not= (:id report) (:id shadow)))
                    (when persist?
                      (t/is (not= (:id full) (:id shadow)))))))))
          (finally
            (sp/close db-input)
            (sp/close mm-input)
            (.join db-thread 5000)
            (.join mm-thread 5000)
            (ig/halt-key! :app.loggers.database/reporter db-report)
            (ig/halt-key! :app.loggers.mattermost/reporter mm-report)
            (t/is (not (.isAlive db-thread)))
            (t/is (not (.isAlive mm-thread)))))))))

(t/deftest frontend-error-reports-without-audit-rows
  (check-frontend-error-reports #{:error-reporting} false))

(t/deftest frontend-error-reports-with-telemetry-only
  (check-frontend-error-reports #{:error-reporting :telemetry} false))

(t/deftest frontend-error-reports-with-audit-only
  (check-frontend-error-reports #{:error-reporting :nexus} true))

(t/deftest frontend-error-reports-with-audit-and-telemetry
  (check-frontend-error-reports #{:error-reporting :nexus :telemetry} true))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; GET-ENVIRONMENT-DATA
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest get-environment-data-returns-selfhost-by-default
  (th/with-audit-config #{:nexus}
    (let [out (th/command! {::th/type :get-environment-data})]
      (t/is (th/success? out))
      (t/is (= "selfhost" (-> out :result :deployment))))))

(t/deftest get-environment-data-returns-saas-when-configured
  (th/with-audit-config #{:telemetry}
    (binding [cf/config (assoc cf/config :is-saas true)]
      (let [out (th/command! {::th/type :get-environment-data})]
        (t/is (th/success? out))
        (t/is (= "saas" (-> out :result :deployment)))))))

(t/deftest get-environment-data-only-exposes-event-flags
  (th/with-audit-config #{:nexus :telemetry :graph :nrepl-server}
    (let [out (th/command! {::th/type :get-environment-data})]
      (t/is (th/success? out))
      (t/is (= #{:audit-log :telemetry} (-> out :result :flags))))))

(t/deftest get-environment-data-returns-empty-flags-when-none-enabled
  (th/with-audit-config #{:graph}
    (let [out (th/command! {::th/type :get-environment-data})]
      (t/is (th/success? out))
      (t/is (= #{} (-> out :result :flags))))))

(t/deftest get-enabled-flags-still-returns-flat-set
  (th/with-audit-config #{:nexus :telemetry :graph}
    (let [out (th/command! {::th/type :get-enabled-flags})]
      (t/is (th/success? out))
      (t/is (= #{:audit-log :telemetry} (:result out))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PURE HELPER UNIT TESTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest extract-utm-params-utm
  ;; UTM params are namespaced under :penpot
  (let [result (audit/extract-utm-params {:utm_source "google"
                                          :utm_medium "cpc"
                                          :utm_campaign "spring"
                                          :other "ignored"})]
    (t/is (= "google" (:penpot/utm-source result)))
    (t/is (= "cpc" (:penpot/utm-medium result)))
    (t/is (= "spring" (:penpot/utm-campaign result)))
    (t/is (not (contains? result :other)))))

(t/deftest extract-utm-params-mtm
  ;; MTM params are also namespaced under :penpot
  (let [result (audit/extract-utm-params {:mtm_source "newsletter"
                                          :mtm_medium "email"})]
    (t/is (= "newsletter" (:penpot/mtm-source result)))
    (t/is (= "email" (:penpot/mtm-medium result)))))

(t/deftest extract-utm-params-empty
  (t/is (= {} (audit/extract-utm-params {})))
  (t/is (= {} (audit/extract-utm-params {:foo "bar" :baz 42}))))

(t/deftest profile->props-selects-and-merges
  ;; Selects profile-props keys and merges with (:props profile)
  (let [profile {:id (uuid/next)
                 :fullname "John"
                 :email "john@example.com"
                 :is-active true
                 :lang "en"
                 :deleted-field "gone"
                 :props {:custom-key "custom-val"
                         :newsletter-updates true}}
        result  (audit/profile->props profile)]
    ;; Selected keys from profile
    (t/is (= "John" (:fullname result)))
    (t/is (= "john@example.com" (:email result)))
    (t/is (true? (:is-active result)))
    (t/is (= "en" (:lang result)))
    ;; Merged from (:props profile)
    (t/is (= "custom-val" (:custom-key result)))
    (t/is (true? (:newsletter-updates result)))
    ;; Keys not in profile-props are excluded
    (t/is (not (contains? result :deleted-field)))))

(t/deftest profile->props-removes-nils
  (let [profile {:id (uuid/next) :fullname nil :email "a@b.com"}
        result  (audit/profile->props profile)]
    (t/is (not (contains? result :fullname)))
    (t/is (= "a@b.com" (:email result)))))

(t/deftest clean-props-removes-reserved
  ;; Reserved props (:session-id, :password, :old-password, :token) are stripped
  (let [props {:name "test"
               :session-id "sess-123"
               :password "secret"
               :old-password "old-secret"
               :token "tok-456"
               :valid-key "kept"}
        result (audit/clean-props props)]
    (t/is (= "test" (:name result)))
    (t/is (= "kept" (:valid-key result)))
    (t/is (not (contains? result :session-id)))
    (t/is (not (contains? result :password)))
    (t/is (not (contains? result :old-password)))
    (t/is (not (contains? result :token)))))

(t/deftest clean-props-removes-qualified-keys
  ;; Qualified keywords (namespaced) are stripped
  (let [props {:simple "kept"
               ::namespaced "stripped"
               :app.rpc/also-stripped true}
        result (audit/clean-props props)]
    (t/is (= "kept" (:simple result)))
    (t/is (not (contains? result ::namespaced)))
    (t/is (not (contains? result :app.rpc/also-stripped)))))

(t/deftest clean-props-removes-nils
  (let [props {:a nil :b "val" :c nil}
        result (audit/clean-props props)]
    (t/is (= "val" (:b result)))
    (t/is (not (contains? result :a)))
    (t/is (not (contains? result :c)))))

(t/deftest get-external-session-id-valid
  (let [request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-external-session-id" "abc-123")))]
    (t/is (= "abc-123" (audit/get-external-session-id request)))))

(t/deftest get-external-session-id-nil-when-missing
  (let [request (reify yetti.request/IRequest
                  (get-header [_ _] nil))]
    (t/is (nil? (audit/get-external-session-id request)))))

(t/deftest get-external-session-id-nil-when-null-string
  (let [request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-external-session-id" "null")))]
    (t/is (nil? (audit/get-external-session-id request)))))

(t/deftest get-external-session-id-nil-when-blank
  (let [request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-external-session-id" "   ")))]
    (t/is (nil? (audit/get-external-session-id request)))))

(t/deftest get-external-session-id-nil-when-too-long
  (let [long-id (apply str (repeat 300 "x"))
        request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-external-session-id" long-id)))]
    (t/is (nil? (audit/get-external-session-id request)))))

(t/deftest get-client-user-agent-valid
  (let [request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "user-agent" "Mozilla/5.0 (Test)")))]
    (t/is (= "Mozilla/5.0 (Test)" (audit/get-client-user-agent request)))))

(t/deftest get-client-user-agent-nil-when-missing
  (let [request (reify yetti.request/IRequest
                  (get-header [_ _] nil))]
    (t/is (nil? (audit/get-client-user-agent request)))))

(t/deftest get-client-user-agent-truncates-long
  (let [long-ua (apply str (repeat 600 "x"))
        request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "user-agent" long-ua)))]
    (t/is (<= (count (audit/get-client-user-agent request)) 500))))

(t/deftest get-client-event-origin-valid
  (let [get-client-event-origin (ns-resolve 'app.loggers.audit 'get-client-event-origin)
        request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-event-origin" "workspace")))]
    (t/is (= "workspace" (get-client-event-origin request)))))

(t/deftest get-client-event-origin-nil-when-null
  (let [get-client-event-origin (ns-resolve 'app.loggers.audit 'get-client-event-origin)
        request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-event-origin" "null")))]
    (t/is (nil? (get-client-event-origin request)))))

(t/deftest get-client-event-origin-nil-when-blank
  (let [get-client-event-origin (ns-resolve 'app.loggers.audit 'get-client-event-origin)
        request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-event-origin" "  ")))]
    (t/is (nil? (get-client-event-origin request)))))

(t/deftest get-client-event-origin-truncates-long
  (let [get-client-event-origin (ns-resolve 'app.loggers.audit 'get-client-event-origin)
        long-origin (apply str (repeat 300 "a"))
        request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-event-origin" long-origin)))]
    (t/is (<= (count (get-client-event-origin request)) 200))))

(t/deftest get-client-version-valid
  (let [get-client-version (ns-resolve 'app.loggers.audit 'get-client-version)
        request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-frontend-version" "2.0.0")))]
    (t/is (= "2.0.0" (get-client-version request)))))

(t/deftest get-client-version-nil-when-null
  (let [get-client-version (ns-resolve 'app.loggers.audit 'get-client-version)
        request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-frontend-version" "null")))]
    (t/is (nil? (get-client-version request)))))

(t/deftest get-client-version-nil-when-blank
  (let [get-client-version (ns-resolve 'app.loggers.audit 'get-client-version)
        request (reify yetti.request/IRequest
                  (get-header [_ name]
                    (case name "x-frontend-version" "  ")))]
    (t/is (nil? (get-client-version request)))))

(t/deftest get-client-initiator-from-x-client
  (let [request (fn [client]
                  (reify yetti.request/IRequest
                    (get-header [_ name]
                      (case name "x-client" client))))]
    (t/is (= "app" (audit/get-client-initiator (request nil))))
    (t/is (= "app" (audit/get-client-initiator (request "penpot-frontend/2.19.0"))))
    (t/is (= "admin-console" (audit/get-client-initiator (request "penpot-admin-console/2.19.0"))))
    (t/is (= "admin-console" (audit/get-client-initiator (request "penpot-nitrate/2.19.0"))))
    (t/is (= "admin-console" (audit/get-client-initiator (request "Penpot-Admin-Console/2.19.0"))))
    (t/is (= "app" (audit/get-client-initiator (request "something-else/1.0"))))))

(t/deftest push-events-assigns-initiator-from-x-client
  (th/with-audit-config #{:nexus}
    (let [prof   (th/create-profile* 1 {:is-active true})
          params {::th/type :push-audit-events
                  ::rpc/profile-id (:id prof)
                  :events [{:name "navigate"
                            :props {:route "dashboard"}
                            :context {:engine "blink"
                                      :initiator "fake-client-value"}
                            :type "action"
                            :timestamp (ct/now)}]}
          params (with-meta params
                   {:app.http/request
                    (th/make-dummy-request
                     :headers {"x-client" "penpot-admin-console/2.19.0"})})
          out    (th/command! params)]
      (t/is (nil? (:error out)))
      (let [[row] (->> (th/db-exec! ["select * from audit_log"])
                       (mapv decode-row))]
        ;; The server overwrites whatever initiator the client sends.
        (t/is (= "admin-console" (-> row :context :initiator)))))))

(t/deftest push-events-initiator-defaults-to-app
  (th/with-audit-config #{:nexus}
    (let [prof   (th/create-profile* 1 {:is-active true})
          params {::th/type :push-audit-events
                  ::rpc/profile-id (:id prof)
                  :events [{:name "navigate"
                            :props {:route "dashboard"}
                            :context {:engine "blink"}
                            :type "action"
                            :timestamp (ct/now)}]}
          params (with-meta params
                   {:app.http/request (th/make-dummy-request)})
          out    (th/command! params)]
      (t/is (nil? (:error out)))
      (let [[row] (->> (th/db-exec! ["select * from audit_log"])
                       (mapv decode-row))]
        (t/is (= "app" (-> row :context :initiator)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; INSERT DEFAULTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest insert-only-runs-when-a-consumer-is-enabled
  ;; insert must be a no-op when no consumer is enabled
  (with-redefs [app.config/flags #{:telemetry}]
    (audit/insert th/*system* {:name "test" :type "action"})
    (t/is (= 0 (count (th/db-exec! ["select * from audit_log"]))))))

(t/deftest insert-sets-defaults
  ;; insert must set defaults and persist when a consumer is enabled
  (th/with-audit-config #{:nexus}
    (audit/insert th/*system* {:name "test-action" :type "action"})
    (let [[row] (->> (th/db-exec! ["select * from audit_log"])
                     (mapv decode-row))]
      (t/is (some? row))
      (t/is (= "test-action" (:name row)))
      (t/is (= "action" (:type row)))
      (t/is (= "backend" (:source row)))
      (t/is (some? (:id row)))
      (t/is (some? (:created-at row)))
      (t/is (some? (:tracked-at row)))
      (t/is (= {} (:props row)))
      (t/is (= {} (:context row))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PREPARE-RPC-EVENT PROFILE-ID RESOLUTION
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- prepare-event
  "Call prepare-rpc-event with a bare request, returning the built event."
  ([caller result]
   (prepare-event caller "test-cmd" result))
  ([caller cmd-name result]
   (let [mdata    {::sv/name cmd-name}
         params   {::rpc/profile-id caller
                   ::rpc/request-id (uuid/next)
                   ::rpc/request-at (ct/now)}
         mock-req (reify
                    yetti.request/IRequest
                    (get-header [_ _] nil)
                    (remote-addr [_] "127.0.0.1"))
         params   (with-meta params {:app.http/request mock-req})]
     ;; Production always resolves commands with `::module` set ("main" or
     ;; "management"): the event name (and the read exclusion) depends on it.
     (audit/prepare-rpc-event (assoc th/*system* ::rpc/module "main")
                              mdata params result))))

(t/deftest prepare-rpc-event-ignores-profile-id-from-result
  ;; An audit event belongs to the caller, never to whatever `:profile-id`
  ;; the response carries. `get-error-report` returns the report with its
  ;; decoded content merged in, and that content can hold the profile that
  ;; owned the report, so honoring it attributed the call to somebody who
  ;; never made it.
  (let [caller (th/create-profile* 1 {:is-active true})]
    (t/is (= (:id caller)
             (:profile-id (prepare-event (:id caller)
                                         {:profile-id "33601240-a00b-11ea-ba1b-c554cc60e361"
                                          :some-data "value"}))))
    ;; an unparseable one must not break the event either
    (t/is (= (:id caller)
             (:profile-id (prepare-event (:id caller)
                                         {:profile-id "not-a-valid-uuid"}))))))

(t/deftest prepare-rpc-event-uses-metadata-profile-id
  ;; `::audit/profile-id` metadata is the only sanctioned override: it is
  ;; how commands that authenticate somebody else (login, verify-token)
  ;; attribute the event to the right profile.
  (let [caller (th/create-profile* 1 {:is-active true})
        target (th/create-profile* 2 {:is-active true})
        result (with-meta {:some-data "value"}
                 {::audit/profile-id (:id target)})]
    (t/is (= (:id target)
             (:profile-id (prepare-event (:id caller) result))))))

(t/deftest prepare-rpc-event-falls-back-to-zero-for-anonymous-callers
  ;; With no metadata and no authenticated caller there is nobody to
  ;; attribute the event to, so it lands on the zero uuid.
  (t/is (= uuid/zero
           (:profile-id (prepare-event nil {:some-data "value"})))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PREPARE-RPC-EVENT TEAM CONTEXT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest prepare-rpc-event-keeps-project-without-team-or-lookup
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 10 {:profile-id (:id profile)})
        project (th/create-project* 10 {:profile-id (:id profile)
                                        :team-id (:id team)})
        result  (with-meta {} {::audit/props {:project-id (:id project)}})]
    (with-redefs [audit/get-team-ids (fn [& _] (throw (ex-info "unexpected audit lookup" {})))]
      (let [event (prepare-event (:id profile) result)]
        (t/is (= (:id project) (get-in event [:props :project-id])))
        (t/is (not (contains? (:props event) :team-id)))))))

(t/deftest prepare-rpc-event-keeps-file-without-team-or-lookup
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 11 {:profile-id (:id profile)})
        project (th/create-project* 11 {:profile-id (:id profile)
                                        :team-id (:id team)})
        file    (th/create-file* 11 {:profile-id (:id profile)
                                     :project-id (:id project)})
        result  (with-meta {} {::audit/props {:file-id (:id file)}})]
    (with-redefs [audit/get-team-ids (fn [& _] (throw (ex-info "unexpected audit lookup" {})))]
      (let [event (prepare-event (:id profile) result)]
        (t/is (= (:id file) (get-in event [:props :file-id])))
        (t/is (not (contains? (:props event) :team-id)))))))

(t/deftest prepare-rpc-event-keeps-existing-team-id
  ;; The producer's team remains part of the event.
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 12 {:profile-id (:id profile)})
        project (th/create-project* 12 {:profile-id (:id profile)
                                        :team-id (:id team)})
        result  (with-meta {} {::audit/props {:team-id (:id team)
                                              :project-id (:id project)}})
        event   (prepare-event (:id profile) result)]
    (t/is (= (:id team) (get-in event [:props :team-id])))))

(t/deftest prepare-rpc-event-keeps-malformed-team-without-lookup
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (uuid/next)
        result  (with-meta {} {::audit/props {:team-id "invalid-team"
                                              :file-id file-id}})
        calls   (atom 0)]
    (with-redefs [audit/get-team-ids (fn [& _] (swap! calls inc) #{})]
      (let [event (prepare-event (:id profile) result)]
        (t/is (= "invalid-team" (get-in event [:props :team-id])))
        (t/is (= file-id (get-in event [:props :file-id])))
        (t/is (zero? @calls))))))

(t/deftest prepare-rpc-event-keeps-id-without-team
  (let [profile (th/create-profile* 1 {:is-active true})
        result  (with-meta {} {::audit/props {:id (uuid/next)}})
        event   (prepare-event (:id profile) result)]
    (t/is (not (contains? (:props event) :team-id)))))

(t/deftest prepare-rpc-event-keeps-read-events-unscoped
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 13 {:profile-id (:id profile)})
        project (th/create-project* 13 {:profile-id (:id profile)
                                        :team-id (:id team)})
        file    (th/create-file* 13 {:profile-id (:id profile)
                                     :project-id (:id project)})]
    (doseq [cmd-name ["get-file-fragment" "get-comments" "has-file-libraries"]
            props    [{:file-id (:id file)} {:project-id (:id project)}]]
      (let [result (with-meta {} {::audit/props props})
            event  (prepare-event (:id profile) cmd-name result)]
        (t/is (not (contains? (:props event) :team-id))
              (str cmd-name " with " (keys props) " must remain unscoped"))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PREPARE-RPC-EVENT PROFILE-ID COERCION
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest prepare-rpc-event-coerces-string-metadata-profile-id
  ;; `::audit/profile-id` is set by hand in a dozen commands, and some of
  ;; them read the value from token claims or other stringly-typed sources.
  ;; The audit schema demands a uuid, and `submit*` propagates the validation
  ;; error, so an unconverted string would fail the response instead of only
  ;; losing the event.
  (let [caller (th/create-profile* 1 {:is-active true})
        target "33601240-a00b-11ea-ba1b-c554cc60e361"
        result (with-meta {:some-data "value"}
                 {::audit/profile-id target})]
    (t/is (= #uuid "33601240-a00b-11ea-ba1b-c554cc60e361"
             (:profile-id (prepare-event (:id caller) result))))
    (t/is (uuid? (:profile-id (prepare-event (:id caller) result))))))

(t/deftest prepare-rpc-event-discards-unusable-metadata-profile-id
  ;; An override that cannot be turned into a uuid is dropped, not honoured
  ;; and not propagated: the event falls back to the caller, which is always
  ;; a valid uuid, instead of failing the schema check and losing the row.
  (let [caller (th/create-profile* 1 {:is-active true})]
    (doseq [bad ["not-a-valid-uuid" "" "  " 42 {} [] :whatever nil false]]
      (let [result (with-meta {:some-data "value"}
                     (cond-> {::audit/profile-id bad}
                       (nil? bad) (dissoc ::audit/profile-id)))]
        (t/is (= (:id caller)
                 (:profile-id (prepare-event (:id caller) result)))
              (str "override " (pr-str bad) " must fall back to the caller"))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; INGEST METRICS (bulk frontend path)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; handle-events resolves its metrics from the cfg (same pattern as
;; the jobs substrate), so these tests drive it directly with an
;; isolated registry instead of the shared test-system one.
(defn- make-ingest-metrics
  []
  (ig/init-key :app.metrics/metrics
               {:default (select-keys main/default-metrics [:audit-ingest-events])}))

(defn- ingest-counter
  [metrics kind outcome]
  (let [collector (mtx/get-collector metrics :audit-ingest-events)
        instance  (::mdef/instance collector)
        child     (.labels ^Counter instance (into-array String [kind outcome]))]
    (.get ^Counter$Child child)))

(defn- counter-label-sets
  "Exact label sets present for the ingest counter, read off the
  registry so phantom series cannot hide. Matches the family by
  prefix (Prometheus strips the `_total` suffix from the family
  name) and only counts `_total` samples, not `_created` ones."
  [metrics]
  (let [full (get main/default-metrics :audit-ingest-events)
        base (str/replace (::mdef/name full) #"_total$" "")]
    (->> (enumeration-seq
          (.metricFamilySamples ^CollectorRegistry (mtx/get-registry metrics)))
         (filter (fn [^Collector$MetricFamilySamples family]
                   (str/starts-with? (.-name family) base)))
         (mapcat (fn [^Collector$MetricFamilySamples family]
                   (.samples family)))
         (filter (fn [sample] (str/ends-with? (.-name sample) "_total")))
         (into #{} (map (fn [sample] (vec (.-labelValues sample))))))))

(defn- push-params
  [profile-id]
  (with-meta {::rpc/profile-id profile-id
              ::rpc/request-at (ct/now)
              :events [{:name "navigate" :type "action"
                        :props {:route "dashboard"}
                        :timestamp (ct/now)}]}
    ;; A map request (like th/command! builds): the reify IRequest
    ;; stub only serves the IP headers and blows up on x-client.
    {:app.http/request (th/make-dummy-request)}))

(t/deftest push-handle-events-records-inserted
  (let [prof    (th/create-profile* 1 {:is-active true})
        metrics (make-ingest-metrics)]
    (th/with-audit-config #{:telemetry :nexus :admin-console}
      (@#'cmd-audit/handle-events {::db/pool th/*pool* ::mtx/metrics metrics}
                                  (push-params (:id prof)))
      (t/is (= 1.0 (ingest-counter metrics "full" "inserted")))
      (t/is (= 1.0 (ingest-counter metrics "shadow" "inserted")))
      (t/is (= 2 (count (th/db-exec! ["select * from audit_log"])))))))

(t/deftest push-handle-events-records-failed-on-error
  (let [prof    (th/create-profile* 1 {:is-active true})
        metrics (make-ingest-metrics)]
    (th/with-audit-config #{:telemetry :nexus :admin-console}
      (with-mocks [insert-mock {:target 'app.db/insert-many!
                                :throw (ex-info "boom" {})}]
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (@#'cmd-audit/handle-events {::db/pool th/*pool* ::mtx/metrics metrics}
                                                   (push-params (:id prof)))))
        (t/is (= 1.0 (ingest-counter metrics "full" "failed")))
        (t/is (= 1.0 (ingest-counter metrics "shadow" "failed")))
        (t/is (= 0 (count (th/db-exec! ["select * from audit_log"]))))))))

(t/deftest push-handle-events-single-face-emits-no-empty-series
  ;; With a consumer enabled and telemetry off, exactly one ingest series exists: the
  ;; pos? guard in record-ingested emits no phantom shadow series.
  ;; (No send flags either, so R3 leaves the row pending-less.)
  (let [prof    (th/create-profile* 1 {:is-active true})
        metrics (make-ingest-metrics)]
    (th/with-audit-config #{:nexus}
      (@#'cmd-audit/handle-events {::db/pool th/*pool* ::mtx/metrics metrics}
                                  (push-params (:id prof)))
      (t/is (= 1.0 (ingest-counter metrics "full" "inserted")))
      (t/is (= #{["full" "inserted"]} (counter-label-sets metrics)))
      (t/is (= 1 (count (th/db-exec! ["select * from audit_log"])))))))

(t/deftest backend-webhook-batch-debounces-on-the-pending-job
  ;; Two events of the same batch key share one pending job: the second
  ;; moves its schedule and leaves the last payload behind, so the
  ;; receiver is told once about the burst and with the newest event.
  (th/with-audit-config #{:webhooks}
    (let [prof  (th/create-profile* 1 {:is-active true})
          label "rpc:update-file:the-key"
          event (fn [n batch-timeout]
                  {:id (uuid/next)
                   :type "action"
                   :name "update-file"
                   :profile-id (:id prof)
                   :props {:n n}
                   :context {:version "2.0.0" :initiator "app"}
                   :tracked-at (ct/now)
                   :created-at (ct/now)
                   :source "backend"
                   ::webhooks/event? true
                   ::webhooks/batch-key "the-key"
                   ::webhooks/batch-timeout batch-timeout})]
      (audit/submit* th/*system* (event 1 (ct/duration "2m")))
      (let [[row1 :as rows] (th/db-exec! ["select * from job where label = ?" label])]
        (t/is (= 1 (count rows)))
        (audit/submit* th/*system* (event 2 (ct/duration "1h")))
        (let [[row2 :as rows] (th/db-exec! ["select * from job where label = ?" label])]
          (t/is (= 1 (count rows)) "the burst keeps a single pending job")
          (t/is (= (:id row1) (:id row2)) "and the job keeps its id")
          (t/is (pos? (compare (:scheduled-at row2) (:scheduled-at row1)))
                "the second event slides the window to its own delay")
          (let [params (db/decode-json-pgobject (:params row2))
                blob   (transit/decode-str (:event-blob params))]
            (t/is (= 2 (get-in blob [:props :n]))
                  "and the payload delivered is the last event")))))))
