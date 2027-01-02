;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.jobs-test
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.metrics :as-alias mtx]
   [app.msgbus :as mbus]
   [app.worker :as-alias wrk]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [integrant.core :as ig]))

(t/use-fixtures :once th/state-init)

(defn- test-fixture [next]
  (th/database-reset next))

(t/use-fixtures :each test-fixture)

(defn- raised
  "Run `f` and answer with the exception it raised, or nil when it did not."
  [f]
  (try (f) nil (catch Throwable cause cause)))

(defn- race
  "Run every thunk on a thread of its own and return what each returned,
  in the order they were given. They all wait on the same gate, so they
  contend for whatever they share instead of running one after another."
  [& thunks]
  (let [gate    (promise)
        results (mapv (fn [f]
                        (future
                          @gate
                          (f)))
                      thunks)]
    (deliver gate true)
    (mapv deref results)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; JOB-DEF (plain handler + precompiled init-key)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn echo-handler
  "Signal from the current attempt, if the handler runs in a durable job."
  [cfg params]
  (jobs/heartbeat cfg)
  (jobs/heartbeat cfg :progress {:stage :half
                                 :counters {:work {:current 1 :total 2}}})
  params)

(def schema:echo-params
  [:map
   [:text ::sm/text]
   [:object :keyword]
   [:deleted-at ::ct/inst]
   [:id ::sm/uuid]
   [:file-id {:optional true} ::sm/uuid]])

(defmethod ig/init-key ::echo-job
  [_ cfg]
  {::jobs/name      :echo
   ::jobs/schema    schema:echo-params
   ::jobs/handler   (fn [_context params]
                      (echo-handler cfg params))
   ::jobs/decoder   (sm/decoder schema:echo-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:echo-params)})

(def schema:typed-result
  "A result with a uuid keyed map, the shape that needs a declared schema
  to survive the plain JSON round trip of the `job.result` column."
  [:map
   [:file-ids   [:vector ::sm/uuid]]
   [:resolution [:map-of ::sm/uuid [:map [:id ::sm/uuid]]]]])

(defmethod ig/init-key ::typed-job
  [_ cfg]
  {::jobs/name          :typed
   ::jobs/schema        schema:echo-params
   ::jobs/handler       (fn [_context params]
                          (echo-handler cfg params))
   ::jobs/decoder       (sm/decoder schema:echo-params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:echo-params)
   ;; the substrate compiles the decoder from this schema and checks the
   ;; result against it before storing it
   ::jobs/result-schema schema:typed-result})

(defn- get-job-defs
  []
  (-> {::jobs/defs {:echo  (ig/ref ::echo-job)
                    :typed (ig/ref ::typed-job)}
       ::echo-job  {::db/pool th/*pool*}
       ::typed-job {::db/pool th/*pool*}}
      (ig/expand)
      (ig/init)
      (get ::jobs/defs)))

(defn- make-cfg
  [defs]
  {::jobs/defs   defs
   ::db/pool     th/*pool*
   ::mtx/metrics (get th/*system* :app.metrics/metrics)})

(defn- make-params
  []
  {:text      "hello"
   :object    :snapshot
   :deleted-at (ct/now)
   :id        (uuid/next)
   :file-id   (uuid/next)})

(defn- claim
  ([cfg]
   (claim cfg {}))
  ([cfg options]
   (jobs/claim cfg (merge {:tenant (cf/get :tenant) :queue :application} options))))

(defn- check-queue-roundtrip
  [queue]
  (let [cfg     (make-cfg (get-job-defs))
        id      (jobs/submit cfg {::jobs/name :echo ::jobs/queue queue ::jobs/params (make-params)})
        attempt (claim cfg {:queue (keyword queue)})]
    (t/is (= (name queue) (:queue (th/db-get :job {:id id}))))
    (t/is (= (name queue) (:queue (jobs/get-job cfg id))))
    (t/is (= [id (name queue)] ((juxt :id :queue) attempt)))
    (t/is (= 1 (jobs/complete cfg :job-id id :attempt-token (:attempt-token attempt))))
    (t/is (= "completed" (:status (jobs/get-job cfg id))))))

(t/deftest application-queue-roundtrip
  (check-queue-roundtrip "application"))

(t/deftest webhook-queue-roundtrip
  (check-queue-roundtrip :webhook-delivery))

(t/deftest binfile-queue-roundtrip
  (check-queue-roundtrip "binfile-processing"))

(t/deftest maintenance-queue-roundtrip
  (check-queue-roundtrip :maintenance))

(t/deftest submit-rejects-noncanonical-queues-before-insertion
  (let [cfg    (make-cfg (get-job-defs))
        submit #(jobs/submit cfg {::jobs/name :echo ::jobs/queue % ::jobs/params (make-params)})]
    (t/is (thrown? clojure.lang.ExceptionInfo (submit :default)))
    (t/is (thrown? clojure.lang.ExceptionInfo (submit "webhooks")))
    (t/is (thrown? clojure.lang.ExceptionInfo (submit :binfile)))
    (t/is (thrown? clojure.lang.ExceptionInfo (submit "cron")))
    (t/is (thrown? clojure.lang.ExceptionInfo (submit :exporter)))
    (t/is (thrown? clojure.lang.ExceptionInfo (submit :media)))
    (t/is (thrown? clojure.lang.ExceptionInfo (submit :other/application)))
    (t/is (empty? (th/db-query :job {:name "echo"})))))

(defn- claim-attempt
  [cfg job-id]
  (let [attempt (th/claim-job cfg job-id)]
    (t/is (= job-id (:id attempt)))
    (assoc cfg ::jobs/attempt-token (:attempt-token attempt))))

(defn- mk-running
  "Submit and claim a job by ID. Return the token-bearing cfg and ID."
  ([cfg] (mk-running cfg {}))
  ([cfg options]
   (let [job-id (jobs/submit cfg (merge {::jobs/name :echo
                                         ::jobs/params (make-params)}
                                        options))]
     [(claim-attempt cfg job-id) job-id])))

(defn- replayable
  [cfg]
  (assoc-in cfg [::jobs/defs :echo ::jobs/replay-safe] true))

(defn- report-progress
  "Exercise the external SQL path with the test job's explicit scope."
  [cfg job-id & {:keys [progress attempt-token]}]
  (let [{:keys [tenant queue name]} (jobs/get-job cfg job-id)
        scope (if name
                {:tenant tenant :queue queue :names #{name}}
                {:tenant (cf/get :tenant) :queue :application :names #{"echo"}})]
    (jobs/report-external-progress (assoc cfg ::jobs/attempt-scope scope)
                                   :job-id job-id
                                   :attempt-token (or attempt-token (::jobs/attempt-token cfg))
                                   :progress progress)))

(t/deftest protect-attempt-ignores-configured-id-without-a-bound-job
  (let [cfg {::jobs/job-id (uuid/random) ::jobs/attempt-token (uuid/random)}]
    (t/is (identical? cfg (jobs/protect-attempt cfg)))))

(t/deftest protect-attempt-uses-the-bound-job-and-token
  (let [cfg          (make-cfg (get-job-defs))
        [attempt id] (mk-running cfg)]
    (binding [jobs/*job-id* id
              jobs/*attempt-token* (::jobs/attempt-token attempt)]
      (db/tx-run! cfg (fn [tx]
                        (t/is (identical? tx (jobs/protect-attempt tx))))))))

(t/deftest protect-attempt-rolls-back-without-the-bound-token
  (let [cfg    (make-cfg (get-job-defs))
        [_ id] (mk-running cfg)
        label  (:label (jobs/get-job cfg id))]
    (binding [jobs/*job-id* id]
      (t/is (thrown? InterruptedException
                     (db/tx-run! cfg (fn [tx]
                                       (db/update! tx :job {:label "uncommitted"} {:id id})
                                       (jobs/protect-attempt tx))))))
    (t/is (= label (:label (jobs/get-job cfg id))))))

(t/deftest submission-cannot-enable-replay-for-an-undeclared-job
  (let [cfg (make-cfg (get-job-defs))
        id  (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params) ::jobs/replay-safe true})]
    (t/is (false? (:replay-safe (jobs/get-job cfg id))))))

(t/deftest submit-persists-postgres-delivery-and-policy
  (let [cfg      (replayable (make-cfg (get-job-defs)))
        id       (jobs/submit cfg {::jobs/name :echo
                                   ::jobs/queue :webhook-delivery
                                   ::jobs/params (make-params)
                                   ::jobs/replay-safe false})
        row      (jobs/get-job cfg id)]
    (t/is (= "postgres" (:delivery-mode row)))
    (t/is (true? (:replay-safe row)))
    (t/is (zero? (:attempt-no row)))
    (t/is (nil? (:lease-until row)))))

(def ^:private test-error
  {:type :internal
   :code :boom
   :hint "boom"})

(defn- get-progresss
  "Progress events of a job, oldest first, with decoded payloads."
  [job-id]
  (->> (th/db-exec! ["SELECT payload FROM job_event
                      WHERE job_id = ? AND kind = 'progress'
                      ORDER BY created_at ASC, id ASC"
                     job-id])
       (mapv #(jobs/decode-progress (:payload %)))))

(defn- get-events
  "Every event of a job, in insertion order."
  [job-id]
  (->> (th/db-exec! ["SELECT kind, payload FROM job_event
                      WHERE job_id = ? ORDER BY id ASC" job-id])
       (mapv (fn [{:keys [kind payload]}]
               {:kind kind :payload (db/decode-json-pgobject payload)}))))

(defn- get-outcomes
  "Outcomes of the end events of a job, oldest first."
  [job-id]
  (mapv (comp :outcome :payload) (filter #(= "end" (:kind %)) (get-events job-id))))

(defn- get-kinds
  [job-id]
  (mapv :kind (get-events job-id)))

(defn- get-job-columns
  "The raw ledger state, including the attempt token for rollback checks."
  [job-id]
  (th/db-get :job {:id job-id}))

(defn- fake-msgbus
  "A minimal msgbus that records every publication on the atom."
  [messages]
  (reify mbus/IMsgBus
    (-sub [_ _ _] nil)
    (-pub [_ topic message]
      (swap! messages conj {:topic topic :message message})
      nil)
    (-purge [_ _] nil)))

(t/deftest terminal-hooks-run-in-the-winning-transaction
  (doseq [[status transition terminal-status result error]
          [["running" (fn [cfg id] (jobs/complete cfg :job-id id :result {:value 1}))
            "completed" {:value 1} nil]
           ["running" (fn [cfg id] (jobs/fail cfg id test-error))
            "failed" nil test-error]
           ["new" jobs/cancel "cancelled" nil nil]]]
    (let [seen   (atom [])
          defs   (assoc-in (get-job-defs) [:echo ::jobs/on-terminal]
                           (fn [tx-cfg job]
                             (swap! seen conj job)
                             (db/exec-one! tx-cfg ["UPDATE job SET label = ? WHERE id = ?"
                                                   "hook-ran" (:id job)])))
          cfg    (make-cfg defs)
          params (make-params)
          id     (jobs/submit cfg {::jobs/name :echo ::jobs/params params})]
      (let [cfg (if (= status "running") (claim-attempt cfg id) cfg)]
        (t/is (= 1 (transition cfg id)))
        (t/is (= 0 (transition cfg id)))
        (t/is (= 1 (count @seen)))
        (t/is (= id (:id (first @seen))))
        (t/is (= params (:params (first @seen))))
        (t/is (= terminal-status (:status (first @seen))))
        (t/is (= result (:result (first @seen))))
        (t/is (= error (:error (first @seen))))
        (t/is (= (= terminal-status "completed") (contains? (first @seen) :result)))
        (t/is (= (= terminal-status "failed") (contains? (first @seen) :error)))
        (t/is (not (contains? (first @seen) :attempt-token)))
        (t/is (= "hook-ran" (:label (jobs/get-job cfg id))))))))

(t/deftest terminal-hook-failure-rolls-back-transition-and-writes
  (doseq [[status transition]
          [["running" (fn [cfg id] (jobs/complete cfg :job-id id :result nil))]
           ["running" (fn [cfg id] (jobs/fail cfg id test-error))]
           ["new" jobs/cancel]]]
    (let [defs (assoc-in (get-job-defs) [:echo ::jobs/on-terminal]
                         (fn [tx-cfg job]
                           (db/exec-one! tx-cfg ["UPDATE job SET label = ? WHERE id = ?"
                                                 "rolled-back" (:id job)])
                           (throw (ex-info "hook failed" {}))))
          cfg  (make-cfg defs)
          id   (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})]
      (let [cfg (if (= status "running") (claim-attempt cfg id) cfg)]
        (t/is (some? (raised #(transition cfg id))))
        (t/is (= status (:status (jobs/get-job cfg id))))
        (t/is (not= "rolled-back" (:label (jobs/get-job cfg id))))
        (t/is (empty? (get-outcomes id)))))))

(t/deftest business-rollback-leaves-the-attempt-running
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))
        profile      (th/create-profile* 1)
        project-id   (:default-project-id profile)
        rollback     (ex-info "Roll back the write" {})]
    (binding [jobs/*job-id* job-id
              jobs/*attempt-token* (::jobs/attempt-token cfg)]
      (t/is (identical? rollback
                        (raised #(db/tx-run! cfg
                                             (fn [tx-cfg]
                                               (db/update! tx-cfg :project {:name "Uncommitted"} {:id project-id})
                                               (jobs/protect-attempt tx-cfg job-id)
                                               (throw rollback)))))))
    (t/is (= "running" (:status (jobs/get-job cfg job-id))))
    (t/is (= ["start"] (get-kinds job-id)))
    (t/is (not= "Uncommitted" (:name (th/db-get :project {:id project-id}))))))

(t/deftest current-attempt-commits-the-result-after-the-business-write
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))
        profile      (th/create-profile* 1)
        project-id   (:default-project-id profile)
        result       {:ok true}]
    (binding [jobs/*job-id* job-id
              jobs/*attempt-token* (::jobs/attempt-token cfg)]
      (db/tx-run! cfg
                  (fn [tx-cfg]
                    (db/update! tx-cfg :project {:name "Committed"} {:id project-id})
                    (jobs/protect-attempt tx-cfg job-id))))
    (t/is (= "running" (:status (jobs/get-job cfg job-id))))
    (t/is (= 1 (jobs/complete cfg :job-id job-id :result result)))
    (t/is (= "Committed" (:name (th/db-get :project {:id project-id}))))
    (t/is (= result (:result (jobs/get-job cfg job-id))))
    (t/is (= 0 (jobs/complete cfg :job-id job-id :result {:ok false})))
    (t/is (= ["start" "end"] (get-kinds job-id)))
    (t/is (= ["completed"] (get-outcomes job-id)))))

(t/deftest completion-does-not-accept-an-observers-late-progress
  (let [[cfg id] (mk-running (make-cfg (get-job-defs)))
        job      (assoc (jobs/get-job cfg id) :attempt-token (::jobs/attempt-token cfg))]
    (t/is (= 1 (jobs/complete cfg :job-id id)))
    (t/is (= :finished (jobs/check-and-update-attempt cfg job {:progress {:stage :work}})))
    (t/is (= ["start" "end"] (get-kinds id)))))

(t/deftest terminal-job-cannot-commit-a-new-business-write
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))
        profile      (th/create-profile* 1)
        project-id   (:default-project-id profile)]
    (jobs/cancel cfg job-id)
    (let [error (raised #(db/tx-run! cfg
                                     (fn [tx-cfg]
                                       (db/update! tx-cfg :project {:name "Uncommitted"} {:id project-id})
                                       (jobs/protect-attempt tx-cfg job-id))))]
      (t/is (instance? InterruptedException error)))
    (t/is (= "cancelled" (:status (jobs/get-job cfg job-id))))
    (t/is (= ["cancelled"] (get-outcomes job-id)))
    (t/is (not= "Uncommitted" (:name (th/db-get :project {:id project-id}))))))

(t/deftest wrong-token-cannot-commit-a-business-write
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))
        stale        (assoc cfg ::jobs/attempt-token (uuid/random))
        profile      (th/create-profile* 1)
        project-id   (:default-project-id profile)]
    (let [error (raised #(db/tx-run! stale
                                     (fn [tx-cfg]
                                       (db/update! tx-cfg :project {:name "Uncommitted"} {:id project-id})
                                       (jobs/protect-attempt tx-cfg job-id))))]
      (t/is (instance? InterruptedException error)))
    (t/is (= "running" (:status (jobs/get-job cfg job-id))))
    (t/is (empty? (get-outcomes job-id)))
    (t/is (not= "Uncommitted" (:name (th/db-get :project {:id project-id}))))))

(t/deftest terminal-transitions-allow-a-missing-definition-or-hook
  (doseq [remove-definition [false true]]
    (let [defs (get-job-defs)
          cfg  (make-cfg defs)
          id   (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})
          cfg  (if remove-definition (assoc cfg ::jobs/defs {}) cfg)]
      (t/is (= 1 (jobs/cancel cfg id)))
      (t/is (= ["cancelled"] (get-outcomes id))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TESTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest submit-persists-optional-profile-and-resource-references
  (let [cfg          (make-cfg (get-job-defs))
        profile-id   (:id (th/create-profile* 1))
        resource-id  (uuid/next)]
    ;; the resource reference points to a real storage object: the column
    ;; is a foreign key kept for garbage collection
    (th/db-insert! :storage-object {:id resource-id :backend "test"})
    (let [internal-id  (jobs/submit cfg {::jobs/name   :echo
                                         ::jobs/params (make-params)})
          owned-id     (jobs/submit cfg {::jobs/name        :echo
                                         ::jobs/params      (make-params)
                                         ::jobs/profile-id  profile-id
                                         ::jobs/resource-id resource-id})
          internal-row (jobs/get-job cfg internal-id)
          owned-row    (jobs/get-job cfg owned-id)]

      (t/testing "profile_id stays nullable for internal jobs"
        (t/is (nil? (:profile-id internal-row)))
        (t/is (nil? (:resource-id internal-row))))

      (t/testing "an explicit profile is persisted as the owner of the job"
        (t/is (= profile-id (:profile-id owned-row))))

      (t/testing "the resource reference is a column, not part of params"
        (t/is (= resource-id (:resource-id owned-row)))
        (t/is (not (contains? (:params owned-row) :resource-id)))))))

(t/deftest submit-rejects-invalid-profile-and-resource-references
  (let [cfg (make-cfg (get-job-defs))]
    (t/testing "a non uuid profile-id is rejected before the insert"
      (t/is (thrown? Exception
                     (jobs/submit cfg {::jobs/name       :echo
                                       ::jobs/params     (make-params)
                                       ::jobs/profile-id "not-a-uuid"}))))
    (t/testing "a non uuid resource-id is rejected before the insert"
      (t/is (thrown? Exception
                     (jobs/submit cfg {::jobs/name        :echo
                                       ::jobs/params      (make-params)
                                       ::jobs/resource-id "not-a-uuid"}))))
    (t/testing "no job row was created by the rejected submits"
      (t/is (= 0 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job"])))))))

(t/deftest user-job-retention-defaults-to-seven-days-from-completion
  (let [profile-id   (:id (th/create-profile* 1))
        cfg          (assoc (make-cfg (get-job-defs)) ::mbus/msgbus (fake-msgbus (atom [])))
        [cfg job-id] (mk-running cfg {::jobs/profile-id profile-id})]
    (t/is (nil? (:expires-at (jobs/get-job cfg job-id))))
    (binding [cf/config (dissoc cf/config :jobs-user-ttl)]
      (t/is (= 1 (jobs/complete cfg :job-id job-id))))
    (let [{:keys [completed-at expires-at]} (jobs/get-job cfg job-id)]
      (t/is (= (ct/plus completed-at (ct/duration "168h")) expires-at)))))

(t/deftest internal-job-has-no-expiry
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (t/is (= 1 (jobs/complete cfg :job-id job-id)))
    (t/is (nil? (:expires-at (jobs/get-job cfg job-id))))))

(t/deftest progress-report-validates-its-payload
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]

    (t/testing "stage is mandatory"
      (t/is (thrown? Exception
                     (report-progress cfg job-id :progress {:counters {:work {:current 1}}}))))

    (t/testing "stage must be a keyword, not a label"
      (t/is (thrown? Exception
                     (report-progress cfg job-id :progress {:stage "work"}))))

    (t/testing "unknown keys are rejected, at the top and inside a counter"
      (t/is (thrown? Exception
                     (report-progress cfg job-id :progress {:stage :work :step 1})))
      (t/is (thrown? Exception
                     (report-progress cfg job-id :progress {:stage :work
                                                            :counters {:work {:current 1
                                                                              :step 1}}}))))

    (t/testing "a counter current must not be negative"
      (t/is (thrown-with-msg? Exception #"negative"
                              (report-progress cfg job-id :progress {:stage :work
                                                                     :counters {:work {:current -1}}}))))

    (t/testing "a counter total must be positive"
      (t/is (thrown-with-msg? Exception #"positive"
                              (report-progress cfg job-id :progress {:stage :work
                                                                     :counters {:work {:current 0
                                                                                       :total 0}}}))))

    (t/testing "a counter current must not be greater than its total"
      (t/is (thrown-with-msg? Exception #"not lower than current"
                              (report-progress cfg job-id :progress {:stage :work
                                                                     :counters {:work {:current 5
                                                                                       :total 4}}}))))

    (t/testing "keys are limited to a name and not a payload"
      (t/is (thrown-with-msg? Exception #"64"
                              (report-progress cfg job-id
                                               :progress {:stage (keyword (apply str (repeat 65 "x")))}))))

    (t/testing "a milestone without counters is accepted"
      (t/is (= 2 (report-progress cfg job-id :progress {:stage :relations}))))

    (t/testing "a milestone with counters is accepted and stored as it is"
      (t/is (= 2 (report-progress cfg job-id :progress {:stage :pages
                                                        :counters {:files {:current 2 :total 5}
                                                                   :pages {:current 3 :total 8}}})))
      (t/is (= [{:stage :relations}
                {:stage :pages
                 :counters {:files {:current 2 :total 5}
                            :pages {:current 3 :total 8}}}]
               (get-progresss job-id))))

    (t/testing "a rejected report never reaches the durable log"
      (t/is (= 2 (count (get-progresss job-id)))))))

(t/deftest progress-event-publishes-msgbus-for-profile-jobs
  (let [cfg        (make-cfg (get-job-defs))
        profile-id (:id (th/create-profile* 1))
        messages   (atom [])
        job-cfg    (assoc cfg ::mbus/msgbus (fake-msgbus messages))
        job-id     (jobs/submit job-cfg {::jobs/name       :echo
                                         ::jobs/params     (make-params)
                                         ::jobs/profile-id profile-id})
        job-cfg    (claim-attempt job-cfg job-id)]
    (reset! messages [])
    (t/is (pos? (report-progress job-cfg job-id :progress {:stage :pages
                                                           :counters {:files {:current 3 :total 7}}})))
    (t/testing "the event is published on the topic of the job profile"
      (t/is (= 1 (count @messages)))
      (let [{:keys [topic message]} (first @messages)]
        (t/is (= profile-id topic))
        (t/is (= :job-event (:type message)))
        (t/is (= job-id (:job-id message)))
        (t/is (= profile-id (:profile-id message)))
        (t/is (= "progress" (:kind message)))
        (t/is (= {:stage :pages
                  :counters {:files {:current 3 :total 7}}}
                 (:payload message)))
        (t/is (some? (:event-id message)))
        (t/is (some? (:created-at message)))))))

(t/deftest progress-event-of-internal-job-is-not-published
  (let [cfg      (make-cfg (get-job-defs))
        messages (atom [])
        job-cfg  (assoc cfg ::mbus/msgbus (fake-msgbus messages))
        [job-cfg job-id] (mk-running job-cfg)]
    (t/is (pos? (report-progress job-cfg job-id :progress {:stage :work})))
    (t/testing "the event is stored but nothing is published"
      (t/is (= 1 (count (get-progresss job-id))))
      (t/is (= [] @messages)))))

(t/deftest progress-event-of-profile-job-requires-msgbus
  (let [cfg          (assoc (make-cfg (get-job-defs)) ::mbus/msgbus (fake-msgbus (atom [])))
        profile-id   (:id (th/create-profile* 1))
        [cfg job-id] (mk-running cfg {::jobs/profile-id profile-id})
        cfg          (dissoc cfg ::mbus/msgbus)
        before       (jobs/get-job cfg job-id)]
    (t/is (thrown-with-msg? Exception #"require ::mbus/msgbus"
                            (report-progress cfg job-id :progress {:stage :work})))
    (t/is (= (:lease-until before) (:lease-until (jobs/get-job cfg job-id))))
    (t/is (empty? (get-progresss job-id)))))

(t/deftest submit-validates-params-with-job-schema
  (let [cfg (make-cfg (get-job-defs))]
    (t/is (thrown-with-msg? Exception #"check error"
                            (jobs/submit cfg {::jobs/name   :echo
                                              ::jobs/params {:text "hello"
                                                             :object :snapshot
                                                             :deleted-at (ct/now)
                                                             :id (uuid/next)
                                                             :file-id "not-an-uuid"}}))))

  (t/testing "missing job definition raises a clear error"
    (let [cfg (make-cfg (get-job-defs))]
      (t/is (thrown-with-msg? Exception #"no job definition"
                              (jobs/submit cfg {::jobs/name   :unknown
                                                ::jobs/params {}})))))

  (t/testing "the job name is a keyword, and only a keyword"
    (let [cfg (make-cfg (get-job-defs))]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (jobs/submit cfg {::jobs/name   "echo"
                                       ::jobs/params {}})))
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (jobs/invoke (assoc cfg
                                         ::jobs/name "echo"
                                         ::jobs/params {})))))))

(t/deftest submit-persists-row-with-json-params
  (let [cfg   (make-cfg (get-job-defs))
        params (make-params)
        job-id (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params params
                                 ::jobs/queue  :webhook-delivery
                                 ::jobs/delay  1000
                                 ::jobs/priority 200
                                 ::jobs/label  "test-label"
                                 ::jobs/max-retries 5})
        row    (jobs/get-job cfg job-id)]

    (t/is (uuid? job-id))
    (t/is (= "echo" (:name row)))
    (t/is (= (cf/get :tenant) (:tenant row)))
    (t/is (= "webhook-delivery" (:queue row)))
    (t/is (= "webhook-delivery" (:queue (th/db-get :job {:id job-id}))))
    (t/is (= "test-label" (:label row)))
    (t/is (= 200 (:priority row)))
    (t/is (= 5 (:max-retries row)))
    (t/is (= "new" (:status row)))

    (t/testing "scheduled_at respects the submitted delay"
      (t/is (= 1000 (- (inst-ms (:scheduled-at row))
                       (inst-ms (:created-at row))))))

    (t/testing "the row exposes params and no legacy columns"
      (t/is (some? (:params row)))
      (t/is (not (contains? row :props)))
      (t/is (not (contains? row :progress)))
      (t/is (not (contains? row :target))))

    (t/testing "params are stored as plain JSON (no transit tags) and decoded"
      (let [params (:params row)]
        (t/is (map? params))
        (t/is (nil? (some-> (th/db-exec-one! ["SELECT params::text FROM job WHERE id = ?"
                                              job-id])
                            :params
                            (str/index-of "~#"))))

        (t/testing "round-trip: decoded values have proper clojure types"
          (let [decoded (jobs/decode-params (jobs/get-job-def (get cfg ::jobs/defs) :echo)
                                            (:params row))]
            (t/is (keyword? (:object decoded)))
            (t/is (= :snapshot (:object decoded)))
            (t/is (uuid? (:id decoded)))
            (t/is (uuid? (:file-id decoded)))
            (t/is (ct/inst? (:deleted-at decoded)))))))))

;; --- DEDUPE / DEBOUNCE

(t/deftest submit-dedupe-skips-a-pending-job
  (let [cfg    (make-cfg (get-job-defs))
        label  "dedupe-label"
        opts   {::jobs/name   :echo
                ::jobs/label  label
                ::jobs/dedupe true
                ::jobs/delay  10000}
        id1    (jobs/submit cfg (assoc opts ::jobs/params (make-params)))
        row1   (jobs/get-job cfg id1)
        id2    (jobs/submit cfg (assoc opts
                                       ::jobs/params (assoc (make-params)
                                                            :text "second")))]

    (t/is (uuid? id1))
    (t/testing "the pending job is not touched and nothing is inserted"
      (t/is (nil? id2))
      (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                          WHERE label = ?" label]))))
      (let [row2 (jobs/get-job cfg id1)]
        (t/is (= (:scheduled-at row1) (:scheduled-at row2))
              "the schedule of the pending job does not move")
        (t/is (= "hello" (:text (:params row2)))
              "and it keeps its own params")))))

(t/deftest submit-dedupe-checks-any-schedule
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)]

    (t/testing "a due `new` row still counts as pending"
      (let [label "dedupe-due-label"
            id1   (jobs/submit cfg {::jobs/name   :echo
                                    ::jobs/params params
                                    ::jobs/label  label
                                    ::jobs/dedupe true
                                    ::jobs/delay  10000})
            _     (th/db-update! :job {:scheduled-at (ct/minus (ct/now)
                                                               (ct/duration {:seconds 5}))}
                                 {:id id1})
            id2   (jobs/submit cfg {::jobs/name   :echo
                                    ::jobs/params params
                                    ::jobs/label  label
                                    ::jobs/dedupe true})]
        (t/is (nil? id2))
        (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                            WHERE label = ?" label]))))))

    (t/testing "a started row does not block the next one"
      (doseq [status ["scheduled" "running" "retry"]]
        (let [label (str "dedupe-started-" status)
              id1   (jobs/submit cfg {::jobs/name   :echo
                                      ::jobs/params params
                                      ::jobs/label  label
                                      ::jobs/dedupe true})
              _     (th/db-update! :job {:status status} {:id id1})
              id2   (jobs/submit cfg {::jobs/name   :echo
                                      ::jobs/params params
                                      ::jobs/label  label
                                      ::jobs/dedupe true})]
          (t/is (uuid? id2))
          (t/is (= 2 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                              WHERE label = ?" label])))))))))

(t/deftest submit-dedupe-leaves-another-tenants-rows-alone
  ;; The tenant is part of the key of the index. Without it this submit
  ;; would see the not-started job of another instance sharing the
  ;; database and skip its own work.
  (let [cfg        (make-cfg (get-job-defs))
        params     (make-params)
        label      "dedupe-shared-label"
        foreign-id (uuid/next)]
    (th/db-insert! :job {:id           foreign-id
                         :name         "echo"
                         :tenant       "other-tenant"
                         :queue        "application"
                         :delivery-mode "postgres"
                         :label        label
                         :params       (db/json params)
                         :status       "new"
                         :priority     100
                         :max-retries  3
                         :retry-num    0
                         :dedupe       true
                         :scheduled-at (ct/plus (ct/now) (ct/duration {:seconds 10}))
                         :created-at   (ct/now)
                         :modified-at  (ct/now)})
    (let [id (jobs/submit cfg {::jobs/name   :echo
                               ::jobs/params params
                               ::jobs/queue  :application
                               ::jobs/label  label
                               ::jobs/dedupe true
                               ::jobs/delay  10000})]
      (t/is (uuid? id))
      (t/is (some? (jobs/get-job cfg foreign-id))
            "another tenant's matching job must survive our submit")
      (t/testing "and only our own row was written"
        (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                            WHERE label = ?
                                              AND tenant = ?"
                                           label (cf/get :tenant)]))))))))

(t/deftest submit-dedupe-does-not-block-on-plain-jobs
  ;; Only the jobs submitted with the option are part of its key, so the
  ;; label of an ordinary job stays a label.
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)
        label  "dedupe-over-plain"]
    (t/is (uuid? (jobs/submit cfg {::jobs/name   :echo
                                   ::jobs/params params
                                   ::jobs/label  label})))
    (t/is (uuid? (jobs/submit cfg {::jobs/name   :echo
                                   ::jobs/params params
                                   ::jobs/label  label
                                   ::jobs/dedupe true})))
    (t/is (= 2 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                        WHERE label = ?" label]))))))

(t/deftest two-concurrent-dedupe-submits-leave-one-row
  ;; The exclusion is the index, not a read before the write: two
  ;; backends submitting the same key at the same time cannot both win.
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)
        label  "dedupe-race"
        submit #(jobs/submit cfg {::jobs/name   :echo
                                  ::jobs/params params
                                  ::jobs/label  label
                                  ::jobs/dedupe true})]
    (let [[a b] (race submit submit)]
      (t/is (= 1 (count (filter uuid? [a b])))
            "exactly one of the two submits got a job")
      (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                          WHERE label = ?" label])))))))

(t/deftest submit-debounce-refreshes-the-pending-job
  (let [cfg    (make-cfg (get-job-defs))
        label  "debounce-label"
        opts   {::jobs/name     :echo
                ::jobs/label    label
                ::jobs/debounce true}
        id1    (jobs/submit cfg (assoc opts
                                       ::jobs/params (make-params)
                                       ::jobs/delay  10000))
        row1   (jobs/get-job cfg id1)
        id2    (jobs/submit cfg (assoc opts
                                       ::jobs/params (assoc (make-params)
                                                            :text "second")
                                       ::jobs/delay  60000))
        row2   (jobs/get-job cfg id1)]

    (t/is (= id1 id2)
          "a refresh answers with the id the row already had")
    (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                        WHERE label = ?" label]))))
    (t/testing "the pending job keeps its id and its creation date"
      (t/is (some? row2))
      (t/is (= (:id row1) (:id row2)))
      (t/is (= (:created-at row1) (:created-at row2))))
    (t/testing "and takes the new schedule and the new params"
      (t/is (pos? (compare (:scheduled-at row2) (:scheduled-at row1))))
      (t/is (= "second" (:text (:params row2)))))))

(t/deftest submit-debounce-inserts-when-nothing-is-pending
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)
        label  "debounce-idle-label"
        id     (jobs/submit cfg {::jobs/name     :echo
                                 ::jobs/params   params
                                 ::jobs/label    label
                                 ::jobs/debounce true})]
    (t/is (uuid? id))
    (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                        WHERE label = ?" label]))))))

(t/deftest submit-debounce-inserts-past-started-rows
  (doseq [status ["scheduled" "running" "retry"]]
    (t/testing (str "started status " status)
      (let [cfg    (make-cfg (get-job-defs))
            params (make-params)
            label  (str "debounce-started-" status)
            id1    (jobs/submit cfg {::jobs/name     :echo
                                     ::jobs/params   params
                                     ::jobs/label    label
                                     ::jobs/debounce true})
            _      (th/db-update! :job {:status status} {:id id1})
            id2    (jobs/submit cfg {::jobs/name     :echo
                                     ::jobs/params   params
                                     ::jobs/label    label
                                     ::jobs/debounce true})]
        (t/is (uuid? id2))
        (t/is (not= id1 id2))
        (t/is (= 2 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                            WHERE label = ?" label]))))))))

(t/deftest submit-keyed-options-need-a-label-and-are-exclusive
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)]
    (t/testing "dedupe"
      (t/is (thrown-with-msg? Exception #"dedupe requires"
                              (jobs/submit cfg {::jobs/name   :echo
                                                ::jobs/params params
                                                ::jobs/dedupe true})))
      (t/is (thrown-with-msg? Exception #"dedupe requires"
                              (jobs/submit cfg {::jobs/name   :echo
                                                ::jobs/params params
                                                ::jobs/label  "   "
                                                ::jobs/dedupe true}))))
    (t/testing "debounce"
      (t/is (thrown-with-msg? Exception #"debounce requires"
                              (jobs/submit cfg {::jobs/name     :echo
                                                ::jobs/params   params
                                                ::jobs/debounce true}))))
    (t/testing "and they contradict each other"
      (t/is (thrown-with-msg? Exception #"cannot be used together"
                              (jobs/submit cfg {::jobs/name     :echo
                                                ::jobs/params   params
                                                ::jobs/label    "both-label"
                                                ::jobs/dedupe   true
                                                ::jobs/debounce true}))))
    (t/testing "and neither fits an exclusive submit"
      (t/is (thrown-with-msg? Exception #"cannot be combined"
                              (jobs/submit cfg {::jobs/name          :echo
                                                ::jobs/params        params
                                                ::jobs/label         "both-label"
                                                ::jobs/dedupe        true
                                                ::jobs/skip-if-active true}))))))

(t/deftest submit-skip-if-active-skips-live-jobs
  (doseq [status ["new" "scheduled" "running" "retry"]]
    (t/testing (str "live status " status)
      (let [cfg    (make-cfg (get-job-defs))
            params (make-params)
            label  (str "skip-active-" status)
            id1    (jobs/submit cfg {::jobs/name          :echo
                                     ::jobs/params        params
                                     ::jobs/label         label
                                     ::jobs/skip-if-active true})
            _      (th/db-update! :job {:status status} {:id id1})
            id2    (jobs/submit cfg {::jobs/name          :echo
                                     ::jobs/params        params
                                     ::jobs/label         label
                                     ::jobs/skip-if-active true})]
        (t/is (nil? id2))
        (t/testing "no row deleted, none inserted"
          (t/is (some? (jobs/get-job cfg id1)))
          (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                              WHERE label = ?" label])))))))))

(t/deftest submit-skip-if-active-inserts-past-terminal-jobs
  (doseq [status ["completed" "failed" "cancelled" "aborted"]]
    (t/testing (str "terminal status " status)
      (let [cfg    (make-cfg (get-job-defs))
            params (make-params)
            label  (str "skip-terminal-" status)
            id1    (jobs/submit cfg {::jobs/name          :echo
                                     ::jobs/params        params
                                     ::jobs/label         label
                                     ::jobs/skip-if-active true})
            _      (th/db-update! :job {:status status} {:id id1})
            id2    (jobs/submit cfg {::jobs/name          :echo
                                     ::jobs/params        params
                                     ::jobs/label         label
                                     ::jobs/skip-if-active true})]
        (t/is (uuid? id2))
        (t/is (= 2 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                            WHERE label = ?" label]))))))))

(t/deftest submit-skip-if-active-does-not-block-on-plain-jobs
  ;; The exclusion is between the jobs that asked for it: a live job
  ;; that was not submitted as exclusive (a webhook delivery, a
  ;; notification) does not block an exclusive submit. The label stays
  ;; a label, and two plain jobs can share it.
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)
        label  "skip-over-plain"
        plain  (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params params
                                 ::jobs/label  label})
        excl   (jobs/submit cfg {::jobs/name          :echo
                                 ::jobs/params        params
                                 ::jobs/label         label
                                 ::jobs/skip-if-active true})]
    (t/is (uuid? plain))
    (t/is (uuid? excl))
    (t/is (= 2 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                        WHERE label = ?" label]))))
    (t/testing "and two plain jobs share the label too"
      (let [other (jobs/submit cfg {::jobs/name   :echo
                                    ::jobs/params params
                                    ::jobs/label  label})]
        (t/is (uuid? other))
        (t/is (= 3 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                            WHERE label = ?" label]))))))))

(t/deftest exclusive-jobs-are-scoped-by-their-key
  ;; The key of the exclusion is (tenant, name, queue, label): a job
  ;; that differs in any of them is a different job and lives with the
  ;; first one.
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)
        base   {::jobs/name          :echo
                ::jobs/params        params
                ::jobs/skip-if-active true}]
    (t/is (uuid? (jobs/submit cfg (assoc base ::jobs/label "scope-a"))))
    (t/is (uuid? (jobs/submit cfg (assoc base ::jobs/label "scope-a"
                                         ::jobs/queue :maintenance))))
    (t/is (uuid? (jobs/submit cfg (assoc base ::jobs/label "scope-a"
                                         ::jobs/name :typed))))
    (t/is (nil? (jobs/submit cfg (assoc base ::jobs/label "scope-a"))))))

(t/deftest the-job-table-refuses-two-live-exclusive-rows
  ;; The exclusion does not live in the submit: the unique index of the
  ;; live exclusive jobs refuses the second row, whoever writes it.
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)
        label  "db-enforced"
        id1    (jobs/submit cfg {::jobs/name          :echo
                                 ::jobs/params        params
                                 ::jobs/label         label
                                 ::jobs/skip-if-active true})
        row    {:name         "echo"
                :tenant       (cf/get :tenant)
                :queue        "application"
                :delivery-mode "postgres"
                :label        label
                :params       (db/json params)
                :priority     100
                :max-retries  3
                :retry-num    0
                :exclusive    true
                :scheduled-at (ct/now)
                :created-at   (ct/now)
                :modified-at  (ct/now)}]
    (t/is (uuid? id1))
    (t/is (thrown? Exception
                   (th/db-insert! :job (assoc row :id (uuid/next)))))
    (t/testing "and the row that was there is untouched"
      (t/is (some? (jobs/get-job cfg id1)))
      (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                          WHERE label = ?" label])))))))

(t/deftest two-concurrent-exclusive-submits-leave-one-row
  ;; The check and the insert are the same statement, so two backends
  ;; submitting the same exclusive key at the same time cannot both
  ;; win: the second one is rejected by the index.
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)
        label  "exclusive-race"
        submit #(jobs/submit cfg {::jobs/name          :echo
                                  ::jobs/params        params
                                  ::jobs/label         label
                                  ::jobs/skip-if-active true})]
    (let [[a b] (race submit submit)]
      (t/is (= 1 (count (filter uuid? [a b])))
            "exactly one of the two submits got a job")
      (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                          WHERE label = ?" label])))))))

(t/deftest submit-skip-if-active-requires-an-explicit-label
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)]
    (t/is (thrown-with-msg? Exception #"skip-if-active requires"
                            (jobs/submit cfg {::jobs/name   :echo
                                              ::jobs/params params
                                              ::jobs/skip-if-active true})))
    (t/is (thrown-with-msg? Exception #"skip-if-active requires"
                            (jobs/submit cfg {::jobs/name   :echo
                                              ::jobs/params params
                                              ::jobs/label  "   "
                                              ::jobs/skip-if-active true})))))

(t/deftest submit-skip-if-active-inserts-when-nothing-is-live
  (let [cfg    (make-cfg (get-job-defs))
        params (make-params)
        label  "skip-idle-label"
        id1    (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params params
                                 ::jobs/label  label
                                 ::jobs/skip-if-active true})]
    (t/is (uuid? id1))
    (t/is (= 1 (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job
                                        WHERE label = ?" label]))))))

(t/deftest submit-requires-metrics-on-bare-connectable
  (let [defs (get-job-defs)
        prev @@#'jobs/defs-registry]
    (try
      (reset! @#'jobs/defs-registry defs)
      (t/is (= :missing-metrics
               (th/ex-code (raised #(jobs/submit th/*pool* {::jobs/name :echo
                                                            ::jobs/params (make-params)})))))
      (finally
        (reset! @#'jobs/defs-registry prev)))))

(t/deftest plain-handler-is-testable-without-integrant
  (let [params (make-params)]
    (t/is (= params (echo-handler {} params))))

  (let [params  (make-params)
        signals (atom [])]
    (t/testing "the handler can signal progress for a claimed attempt"
      (binding [jobs/*job-id* (uuid/next)
                jobs/*attempt-token* (uuid/random)
                jobs/*heartbeat-thread* (Thread/currentThread)
                jobs/*heartbeat-sink* #(swap! signals conj %)]
        (t/is (= params (echo-handler {} params))))
      (t/is (= [nil {:stage :half :counters {:work {:current 1 :total 2}}}]
               @signals)))))

(t/deftest submit-strips-rollback-testing-flag-from-params
  (let [cfg    (make-cfg (get-job-defs))
        params (assoc (make-params) :rollback? true)
        job-id (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params params})]
    (t/testing "durable rows never carry the in-process escape hatch"
      (t/is (nil? (:rollback? (:params (jobs/get-job cfg job-id))))))))

(defn- claim-supervised-job
  [cfg]
  (let [id (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})]
    (th/claim-job cfg id)))

(t/deftest supervised-handler-heartbeats-only-signal-locally
  (let [cfg     (make-cfg (get-job-defs))
        job     (claim-supervised-job cfg)
        id      (:id job)
        token   (:attempt-token job)
        signals (atom [])
        sample  {:stage :work}]
    (binding [jobs/*job-id* id
              jobs/*attempt-token* token
              jobs/*heartbeat-thread* (Thread/currentThread)
              jobs/*heartbeat-sink* #(swap! signals conj %)]
      (t/is (= 0 (jobs/heartbeat {})))
      (t/is (= 0 (jobs/heartbeat {} :progress sample)))
      (t/is (= 0 (jobs/heartbeat {} :job-id id :attempt-token token)))
      (t/is (instance? InterruptedException (raised #(jobs/heartbeat {} :attempt-token (uuid/random)))))
      (t/is (instance? InterruptedException (raised #(jobs/heartbeat {} :job-id (uuid/next)))))
      (let [result (future (raised #(jobs/heartbeat {} :job-id id :attempt-token token)))]
        (t/is (instance? InterruptedException (deref result 3000 nil)))))
    (t/is (= [nil sample nil] @signals))
    (t/is (= (:lease-until job) (:lease-until (get-job-columns id))))
    (t/is (= ["start"] (get-kinds id)))))

(t/deftest a-valid-token-without-the-local-emitter-cannot-renew-an-internal-job
  (let [cfg (make-cfg (get-job-defs))
        job (claim-supervised-job cfg)
        id  (:id job)]
    (t/is (instance? InterruptedException (raised #(jobs/heartbeat cfg :job-id id :attempt-token (:attempt-token job)))))
    (t/is (= (:lease-until job) (:lease-until (get-job-columns id))))
    (t/is (= ["start"] (get-kinds id)))))

(t/deftest a-rejected-local-checkpoint-interrupts-the-handler
  (binding [jobs/*job-id* (uuid/next)
            jobs/*attempt-token* (uuid/random)
            jobs/*heartbeat-thread* (Thread/currentThread)
            jobs/*heartbeat-sink* (constantly false)]
    (t/is (instance? InterruptedException (raised #(jobs/heartbeat {}))))))

(t/deftest external-progress-requires-explicit-proof-and-scope
  (let [cfg   (make-cfg (get-job-defs))
        job   (claim-supervised-job cfg)
        id    (:id job)
        token (:attempt-token job)
        scope (select-keys job [:tenant :queue])]
    (t/is (zero? (jobs/report-external-progress cfg :job-id id :attempt-token token)))
    (binding [jobs/*job-id* id
              jobs/*attempt-token* token]
      (t/is (zero? (jobs/report-external-progress
                    (assoc cfg ::jobs/attempt-scope (assoc scope :names #{"echo"}))
                    :job-id id))))
    (t/is (= (:lease-until job) (:lease-until (get-job-columns id))))
    (t/is (= ["start"] (get-kinds id)))))

(t/deftest job-execution-states-only-read-requested-ids-in-the-configured-tenant
  (let [cfg        (make-cfg (get-job-defs))
        job        (claim-supervised-job cfg)
        other      (claim-supervised-job cfg)
        {:keys [id tenant]} job
        fields     [:id :status :attempt-token :attempt-no :tenant :queue :lease-until]
        result     (jobs/get-job-execution-states (assoc cfg ::wrk/tenant tenant) [id (uuid/random)])
        observed   (get result id)]
    (t/is (= #{id} (set (keys result))))
    (t/is (= (select-keys job fields) (select-keys observed fields)))
    (t/is (ct/is-after? (:lease-until observed) (:attempt-at observed)))
    (t/is (empty? (jobs/get-job-execution-states (assoc cfg ::wrk/tenant (str tenant "-other")) [id (:id other)])))
    (t/is (empty? (jobs/get-job-execution-states {} [])))))

(defn- renewal-options
  []
  {:half-lease (ct/duration "2h")
   :renew-before (constantly true)})

(t/deftest supervised-renewal-checks-exact-attempt-scope
  (binding [cf/config (assoc cf/config :jobs-lease (ct/duration "2h"))]
    (let [cfg    (make-cfg (get-job-defs))
          job    (claim-supervised-job cfg)
          id     (:id job)
          before (:lease-until (th/db-exec-one! ["UPDATE job SET lease_until = clock_timestamp() + interval '1 hour'
                                                 WHERE id = ? RETURNING lease_until"
                                                 id]))
          opts   (renewal-options)]
      (t/is (= :lost (jobs/check-and-update-attempt cfg (update job :tenant str "-other") opts)))
      (t/is (= :lost (jobs/check-and-update-attempt cfg (update job :queue str "-other") opts)))
      (t/is (= :lost (jobs/check-and-update-attempt cfg (update job :attempt-no inc) opts)))
      (t/is (= :lost (jobs/check-and-update-attempt cfg (assoc job :attempt-token (uuid/random)) opts)))
      (t/is (= :active (jobs/check-and-update-attempt cfg job {})))
      (t/is (= before (:lease-until (get-job-columns id))))
      (t/is (= :renewed (jobs/check-and-update-attempt cfg job opts)))
      (t/is (ct/is-after? (:lease-until (get-job-columns id)) before))
      (t/is (= ["start"] (get-kinds id))))))

(t/deftest supervised-renewal-uses-the-database-clock-after-locking
  (let [cfg (make-cfg (get-job-defs))
        job (claim-supervised-job cfg)
        id  (:id job)]
    (db/tx-run! cfg
                (fn [tx-cfg]
                  (let [{:keys [lease-until tx-at]}
                        (db/exec-one! tx-cfg ["UPDATE job SET lease_until = clock_timestamp()
                                               WHERE id = ? RETURNING lease_until, transaction_timestamp() AS tx_at"
                                              id])]
                    (t/is (ct/is-after? lease-until tx-at))
                    (t/is (= :lost (jobs/check-and-update-attempt tx-cfg job (renewal-options))))
                    (t/is (= lease-until (:lease-until (db/get* tx-cfg :job {:id id})))))))))

(t/deftest a-checkpoint-that-expired-while-acquiring-the-lock-does-not-renew
  (let [cfg    (make-cfg (get-job-defs))
        job    (claim-supervised-job cfg)
        before (get-job-columns (:id job))
        opts   (assoc (renewal-options)
                      :renew-before (fn []
                                      (t/is (= :deferred (jobs/check-and-update-attempt cfg job {})))
                                      false))]
    (t/is (= :inactive (jobs/check-and-update-attempt cfg job opts)))
    (t/is (= (:lease-until before) (:lease-until (get-job-columns (:id job)))))))

(t/deftest supervised-renewal-rechecks-the-half-lease-threshold-under-lock
  (let [cfg      (make-cfg (get-job-defs))
        job      (claim-supervised-job cfg)
        id       (:id job)
        extended (:lease-until (th/db-exec-one! ["UPDATE job SET lease_until = clock_timestamp() + interval '2 hours'
                                                   WHERE id = ? RETURNING lease_until" id]))
        tried    (atom false)
        opts     (assoc (renewal-options) :half-lease (ct/duration "1h") :renew-before #(reset! tried true))]
    (t/is (= :inactive (jobs/check-and-update-attempt cfg job opts)))
    (t/is (false? @tried))
    (t/is (= extended (:lease-until (get-job-columns id))))))

(t/deftest supervised-progress-does-not-write-a-sample-after-the-lease-expires
  (let [cfg (make-cfg (get-job-defs))
        job (claim-supervised-job cfg)]
    (with-redefs [jobs/get-db-now (constantly (:lease-until job))]
      (t/is (= :lost (jobs/check-and-update-attempt cfg job {:progress {:stage :work}}))))
    (t/is (= ["start"] (get-kinds (:id job))))))

(t/deftest supervised-progress-deduplicates-within-an-attempt-only
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))
        sample   {:stage :work}
        opts     {:progress sample}
        job      (assoc (jobs/get-job cfg id) :attempt-token (::jobs/attempt-token cfg))]
    (t/is (= :progress (jobs/check-and-update-attempt cfg job opts)))
    (t/is (= :active (jobs/check-and-update-attempt cfg job opts)))
    (t/is (= 1 (jobs/retry-job cfg id 1 (ct/in-past "1m") test-error :backoff)))
    (let [attempt (claim cfg {:queue (:queue job)})]
      (t/is (= :progress (jobs/check-and-update-attempt cfg attempt opts)))
      (t/is (= [sample sample] (get-progresss id))))))

(t/deftest supervised-progress-joins-the-caller-and-does-not-renew
  (let [cfg    (make-cfg (get-job-defs))
        job    (claim-supervised-job cfg)
        id     (:id job)
        sample {:stage :work}
        opts   {:progress sample}]
    (db/tx-run! (assoc cfg ::db/rollback true)
                (fn [tx-cfg]
                  (t/is (= :progress (jobs/check-and-update-attempt tx-cfg job opts)))))
    (t/is (= ["start"] (get-kinds id)))
    (t/is (= :progress (jobs/check-and-update-attempt cfg job opts)))
    (t/is (= [sample] (get-progresss id)))
    (t/is (= (:lease-until job) (:lease-until (get-job-columns id))))
    (t/is (= 1 (jobs/cancel cfg id)))
    (t/is (= :lost (jobs/check-and-update-attempt cfg job opts)))
    (t/is (= ["start" "progress" "end"] (get-kinds id)))))

(t/deftest protected-write-rolls-back-after-lease-expiry
  (let [[cfg id] (mk-running (make-cfg (get-job-defs)))
        before   (get-job-columns id)
        project  (:default-project-id (th/create-profile* 1))]
    (with-redefs [jobs/get-db-now (constantly (:lease-until before))]
      (t/is (thrown? InterruptedException
                     (db/tx-run! cfg
                                 (fn [tx-cfg]
                                   (db/update! tx-cfg :project {:name "Uncommitted"} {:id project})
                                   (jobs/protect-attempt tx-cfg id))))))
    (t/is (not= "Uncommitted" (:name (th/db-get :project {:id project}))))
    (t/is (= before (get-job-columns id)))
    (t/is (= ["start"] (get-kinds id)))))

(t/deftest normal-completion-does-not-write-after-lease-expiry
  (let [[cfg id] (mk-running (make-cfg (get-job-defs)))
        before   (get-job-columns id)]
    (with-redefs [jobs/get-db-now (constantly (:lease-until before))]
      (t/is (= 0 (jobs/complete cfg :job-id id))))
    (t/is (= before (get-job-columns id)))
    (t/is (= ["start"] (get-kinds id)))))

(t/deftest failure-does-not-write-after-lease-expiry
  (let [[cfg id] (mk-running (make-cfg (get-job-defs)))
        before   (get-job-columns id)]
    (with-redefs [jobs/get-db-now (constantly (:lease-until before))]
      (t/is (= 0 (jobs/fail cfg id test-error))))
    (t/is (= before (get-job-columns id)))
    (t/is (= ["start"] (get-kinds id)))))

(t/deftest retry-does-not-spend-a-retry-after-lease-expiry
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))
        before   (get-job-columns id)]
    (with-redefs [jobs/get-db-now (constantly (:lease-until before))]
      (t/is (= 0 (jobs/retry-job cfg id 1 (ct/now) test-error :backoff))))
    (t/is (= before (get-job-columns id)))
    (t/is (= ["start"] (get-kinds id)))))

(t/deftest external-renewal-skips-terminal-jobs
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (t/is (= 1 (jobs/complete cfg :job-id job-id)))
    (let [before (get-job-columns job-id)]
      (t/is (zero? (report-progress cfg job-id)))
      (t/is (= before (get-job-columns job-id))))))

(t/deftest external-renewal-skips-missing-jobs
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (th/db-force-delete :job {:id job-id})
    (t/is (zero? (report-progress cfg job-id)))))

(t/deftest cancel-skips-terminal-jobs
  (let [cfg    (make-cfg (get-job-defs))
        job-id (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params (make-params)})]

    (t/testing "pending job can be cancelled"
      (t/is (= 1 (jobs/cancel cfg job-id)))
      (t/is (= "cancelled" (:status (jobs/get-job cfg job-id))))
      (t/is (= ["cancelled"] (get-outcomes job-id)))
      (t/testing "already cancelled job is not affected again"
        (t/is (zero? (jobs/cancel cfg job-id)))
        (t/is (= ["cancelled"] (get-outcomes job-id))))))
  (doseq [status ["completed" "failed"]]
    (t/testing (str status " job cannot be cancelled")
      (let [cfg    (make-cfg (get-job-defs))
            job-id (jobs/submit cfg {::jobs/name   :echo
                                     ::jobs/params (make-params)})]
        (th/db-update! :job {:status status} {:id job-id})
        (t/is (zero? (jobs/cancel cfg job-id)))
        (t/is (= status (:status (jobs/get-job cfg job-id))))
        (t/is (= [] (get-outcomes job-id)))))))

(t/deftest cancel-affects-pending-and-running-jobs
  (let [cfg (make-cfg (get-job-defs))]
    (doseq [status ["scheduled" "retry" "running"]]
      (t/testing (str status " job can be cancelled")
        (let [job-id (jobs/submit cfg {::jobs/name   :echo
                                       ::jobs/params (make-params)})]
          (th/db-update! :job {:status status} {:id job-id})
          (t/is (= 1 (jobs/cancel cfg job-id)))
          (t/is (= "cancelled" (:status (jobs/get-job cfg job-id))))
          (t/is (= ["cancelled"] (get-outcomes job-id))))))))

(t/deftest get-user-status-maps-internal-statuses
  (t/are [status expected] (= expected (jobs/get-user-status status))
    "new"       "pending"
    "scheduled" "pending"
    "retry"     "pending"
    :new        "pending"
    "running"   "running"
    "completed" "completed"
    "failed"    "failed"
    "cancelled" "failed"
    "aborted"   "failed"))

(t/deftest job-defs-registry-validates-definitions
  (t/testing "valid job-def map passes the assert"
    (t/is (some? (get-job-defs))))

  (t/testing "registry name mismatch is detected"
    (t/is (thrown? Exception
                   (ig/init {::jobs/defs {::echo-job
                                          {::jobs/name      :other
                                           ::jobs/schema    schema:echo-params
                                           ::jobs/handler   (fn [_context params]
                                                              (echo-handler nil params))
                                           ::jobs/decoder   (sm/decoder schema:echo-params sm/json-transformer)
                                           ::jobs/validator (sm/validator schema:echo-params)}}}))))

  (t/testing "missing decoder/validator is detected"
    (t/is (thrown? Exception
                   (ig/init {::jobs/defs {::echo-job
                                          {::jobs/name    :echo
                                           ::jobs/schema  schema:echo-params
                                           ::jobs/handler (fn [_context params]
                                                            params)}}})))))

(t/deftest job-def-carries-optional-family-and-resource-role
  (let [job-def {::jobs/name          :echo
                 ::jobs/family        :export
                 ::jobs/resource-role :output
                 ::jobs/schema        schema:echo-params
                 ::jobs/handler       (fn [_context params] params)
                 ::jobs/decoder       (sm/decoder schema:echo-params sm/json-transformer)
                 ::jobs/validator     (sm/validator schema:echo-params)}]

    (t/testing "the metadata is accepted and readable from the registry"
      (let [defs (-> (ig/init {::jobs/defs {:echo job-def}})
                     (get ::jobs/defs))
            echo (jobs/get-job-def defs :echo)]
        (t/is (= :export (::jobs/family echo)))
        (t/is (= :output (::jobs/resource-role echo)))))

    (t/testing "a family is a keyword, not a free string"
      (t/is (thrown? Exception
                     (ig/init {::jobs/defs {:echo (assoc job-def
                                                         ::jobs/family "export")}}))))

    (t/testing "a resource role is a keyword too"
      (t/is (thrown? Exception
                     (ig/init {::jobs/defs {:echo (assoc job-def
                                                         ::jobs/resource-role "output")}}))))))

(t/deftest generic-schema-round-trip-preserves-type-sensitive-fields
  "For each registered job-def, verify that type-sensitive fields (uuids, insts)
  survive the JSON round-trip (db/json → decode). This catches the F2 class of
  bug where uuid types are lost during the transit→JSON switch."
  (let [defs (get-job-defs)]
    (t/is (pos? (count defs)) "should have at least one job-def")

    ;; Test the echo job-def which we know exists in the test registry
    (t/testing "echo job-def preserves types through JSON round-trip"
      (let [echo-def (get defs :echo)
            _        (t/is (some? echo-def) "echo job-def should exist")
            ;; Create a representative params map with type-sensitive fields
            sample-params {:text "test"
                           :object :snapshot
                           :deleted-at (ct/now)
                           :id (uuid/random)
                           :file-id (uuid/random)}

            ;; Round-trip through JSON (simulates the job table storage)
            ;; db/json returns a PGobject, which is what decode-params expects
            pg-obj  (db/json sample-params)
            decoded (jobs/decode-params echo-def pg-obj)]

        ;; Verify type-sensitive fields survived
        (t/is (uuid? (:id decoded)) "id should be uuid after decode")
        (t/is (uuid? (:file-id decoded)) "file-id should be uuid after decode")
        (t/is (inst? (:deleted-at decoded)) "deleted-at should be inst after decode")))))

(t/deftest invoke-falls-back-to-global-registry
  "Verify that invoke! uses the global registry fallback when ::defs is not
  on the cfg, consistent with submit!."
  ;; Rebind the private registry atom instead of overwriting global state:
  ;; it auto-restores on exit, so no later test can observe it. Note
  ;; get-job-defs itself populates the global via ig/init (established
  ;; pattern, also used by the sibling tests); the snapshot below is
  ;; taken after that, so it pins exactly this test's rebinding.
  (let [defs   (get-job-defs)
        before @@#'jobs/defs-registry]
    (with-redefs [jobs/defs-registry (atom defs)]
      ;; cfg WITHOUT ::jobs/defs to exercise the fallback; the echo
      ;; job-def is known to exist in the rebound registry
      (let [cfg    {::db/pool th/*pool*}
            result (jobs/invoke (assoc cfg ::jobs/name :echo
                                       ::jobs/params (make-params)))]
        ;; Should not throw; should find the job-def via the fallback.
        ;; The result is the params map (echo-handler returns params).
        (t/is (some? result))))
    (t/testing "global registry untouched"
      (t/is (= before @@#'jobs/defs-registry)))))

(t/deftest heartbeat-and-progress-noop-when-job-id-nil
  "An in-process invocation without a job row never signals a checkpoint."
  (let [cfg    (make-cfg (get-job-defs))
        job-id (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params (make-params)})]

    (t/testing "heartbeat is a no-op when *job-id* is nil"
      (let [row-before (jobs/get-job cfg job-id)]
        (binding [jobs/*job-id* nil]
          (jobs/heartbeat cfg))
        (let [row-after (jobs/get-job cfg job-id)]
          (t/is (= (inst-ms (:modified-at row-before))
                   (inst-ms (:modified-at row-after)))
                "modified-at should not change"))))

    (t/testing "progress reporting is a no-op when *job-id* is nil"
      (binding [jobs/*job-id* nil]
        (t/is (nil? (jobs/heartbeat cfg :progress {:stage :work}))))
      (t/is (= [] (get-progresss job-id))
            "no progress event should be stored"))))

(t/deftest progress-skips-on-terminal-states
  "A progress report never stores an event when the job is already in a
  terminal state (completed, failed, cancelled, aborted): the row is locked and
  checked before the insert, so a report can never race a terminal
  transition, and the beat returns zero instead."
  (let [cfg (make-cfg (get-job-defs))]
    (doseq [status ["completed" "failed" "cancelled" "aborted"]]
      (t/testing (str "progress skips " status " status")
        (let [[attempt-cfg job-id] (mk-running cfg)]
          (th/db-update! :job {:status status} {:id job-id})
          (t/is (zero? (report-progress attempt-cfg job-id :progress {:stage :work})))
          (t/is (= [] (get-progresss job-id))))))))

(t/deftest defs-halt-clears-module-registry
  (let [prev @@#'jobs/defs-registry]
    ;; init populates the module registry
    (get-job-defs)
    (t/is (contains? @@#'jobs/defs-registry :echo))
    (try
      (ig/halt-key! ::jobs/defs nil)
      (t/is (= {} @@#'jobs/defs-registry))
      (finally
        (reset! @#'jobs/defs-registry prev)))))

(t/deftest external-renewal-bypasses-caller-transaction
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))
        backdated    (ct/in-past {:minutes 5})]
    ;; backdate so the beat is strictly greater (no same-millis flake)
    (th/db-update! :job {:modified-at backdated} {:id job-id})
    ;; beat inside a transaction that is rolled back: the beat must
    ;; still be visible (it went through the pool, not the tx)
    (db/tx-run! (assoc cfg ::db/rollback true)
                (fn [{:keys [::db/conn]}]
                  (report-progress (assoc cfg ::db/conn conn) job-id)))
    (let [row (jobs/get-job cfg job-id)]
      (t/is (ct/is-after? (:modified-at row) backdated)))))

(t/deftest progress-bypasses-caller-transaction
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (db/tx-run! (assoc cfg ::db/rollback true)
                (fn [{:keys [::db/conn]}]
                  (report-progress (assoc cfg ::db/conn conn) job-id :progress {:stage :work})))
    (t/is (= [{:stage :work}] (get-progresss job-id)))))

(t/deftest progress-notification-survives-a-rolled-back-caller
  (let [cfg              (make-cfg (get-job-defs))
        profile-id       (:id (th/create-profile* 1))
        messages         (atom [])
        [job-cfg job-id] (mk-running (assoc cfg ::mbus/msgbus (fake-msgbus messages))
                                     {::jobs/profile-id profile-id})]
    (reset! messages [])
    ;; the report owns its transaction, so it commits and publishes even
    ;; though the transaction that triggered it rolls back
    (db/tx-run! (assoc job-cfg ::db/rollback true)
                (fn [{:keys [::db/conn]}]
                  (report-progress (assoc job-cfg ::db/conn conn) job-id :progress {:stage :work})))
    (t/testing "the event is stored"
      (t/is (= [{:stage :work}] (get-progresss job-id))))
    (t/testing "and the notification went out with its own commit"
      (t/is (= 1 (count @messages)))
      (t/is (= "progress" (:kind (:message (first @messages))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HANDLER CONTEXT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- mk-row
  "A job row as the runner and make-context see it."
  [overrides]
  (merge {:id          (uuid/next)
          :name        "echo"
          :tenant      (cf/get :tenant)
          :queue       "application"
          :label       nil
          :profile-id  nil
          :resource-id nil
          :retry-num   0
          :max-retries 3}
         overrides))

(t/deftest make-context-selects-exactly-the-agreed-keys
  (let [context (jobs/make-context (mk-row {}))]
    (t/is (= #{:id :name :label :resource-id :profile-id} (set (keys context))))
    (t/testing "the queue is a routing detail of the dispatcher, not context"
      (t/is (not (contains? context :queue))))
    (t/testing "nor is the tenant that owns the queue"
      (t/is (not (contains? context :tenant))))
    (t/testing "the retry keys belong to the runner, not to a handler"
      (t/is (not (contains? context :retry-num)))
      (t/is (not (contains? context :max-retries)))
      (t/is (not (contains? context :attempt))))
    (t/testing "the context is a plain map, not the row"
      (t/is (not= (set (keys (mk-row {}))) (set (keys context)))))))

(t/deftest make-context-normalizes-an-empty-label
  (t/testing "the empty label is the submit default for no label"
    (t/is (nil? (:label (jobs/make-context (mk-row {:label ""})))))
    (t/is (nil? (:label (jobs/make-context (mk-row {:label nil}))))))
  (t/testing "a real label is carried as is"
    (t/is (= "my-label" (:label (jobs/make-context (mk-row {:label "my-label"})))))))

(t/deftest make-context-always-carries-the-resource-reference
  (t/testing "the key exists even when there is no resource"
    (let [context (jobs/make-context (mk-row {}))]
      (t/is (contains? context :resource-id))
      (t/is (nil? (:resource-id context)))))
  (t/testing "a resource reference is carried as is"
    (let [resource-id (uuid/next)]
      (t/is (= resource-id
               (:resource-id (jobs/make-context (mk-row {:resource-id resource-id}))))))))

(t/deftest make-context-carries-the-job-owner
  (t/testing "the key exists even when the job has no owner"
    (let [context (jobs/make-context (mk-row {}))]
      (t/is (contains? context :profile-id))
      (t/is (nil? (:profile-id context)))))
  (t/testing "the owner of a user job is carried as is"
    (let [profile-id (uuid/next)]
      (t/is (= profile-id
               (:profile-id (jobs/make-context (mk-row {:profile-id profile-id}))))))))

(t/deftest make-context-rejects-invalid-rows
  (t/testing "a missing id is rejected"
    (t/is (thrown? Exception (jobs/make-context (mk-row {:id nil})))))
  (t/testing "a missing name is rejected"
    (t/is (thrown? Exception (jobs/make-context (mk-row {:name nil})))))
  (t/testing "a non uuid owner is rejected"
    (t/is (thrown? Exception (jobs/make-context (mk-row {:profile-id "nope"})))))
  (t/testing "a non uuid resource reference is rejected"
    (t/is (thrown? Exception (jobs/make-context (mk-row {:resource-id "nope"}))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; IN-PROCESS INVOCATION
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def received-contexts (atom []))

(defn- capture-defs
  "Job-defs whose handler records the context it receives."
  []
  {:echo {::jobs/name      :echo
          ::jobs/schema    schema:echo-params
          ::jobs/handler   (fn [context params]
                             (swap! received-contexts conj context)
                             params)
          ::jobs/decoder   (sm/decoder schema:echo-params sm/json-transformer)
          ::jobs/validator (sm/validator schema:echo-params)}})

(t/deftest invoke-delivers-a-nil-context-without-a-row
  (reset! received-contexts [])
  (let [cfg    (make-cfg (capture-defs))
        params (make-params)]
    (t/is (= params (jobs/invoke (assoc cfg ::jobs/name :echo
                                        ::jobs/params params))))
    (t/is (= [nil] @received-contexts))))

(t/deftest invoke-does-not-inherit-supervised-heartbeat-authority
  (let [cfg   (make-cfg (capture-defs))
        job   (claim-supervised-job cfg)
        id    (:id job)
        token (:attempt-token job)
        run   (fn [_ _]
                [jobs/*heartbeat-sink*
                 (jobs/heartbeat {})
                 (class (raised #(jobs/heartbeat {} :job-id id :attempt-token token)))])]
    (binding [jobs/*job-id* id
              jobs/*attempt-token* token
              jobs/*heartbeat-thread* (Thread/currentThread)
              jobs/*heartbeat-sink* (fn [_] (t/is false "nested invocation signalled its caller"))]
      (t/is (= [nil nil InterruptedException]
               (jobs/invoke (-> cfg
                                (assoc-in [::jobs/defs :echo ::jobs/handler] run)
                                (assoc ::jobs/name :echo
                                       ::jobs/params (make-params)))))))))

(t/deftest invoke-delivers-an-explicit-context
  (reset! received-contexts [])
  (let [cfg     (make-cfg (capture-defs))
        params  (make-params)
        context (jobs/make-context (mk-row {}))]
    (jobs/invoke (assoc cfg ::jobs/name :echo
                        ::jobs/params params
                        ::jobs/context context))
    (t/is (= [context] @received-contexts))
    (t/testing "an explicit context does not enable heartbeat by itself"
      (t/is (= [] (get-progresss (:id context)))))))

(t/deftest invoke-validates-an-explicit-context
  (let [cfg (make-cfg (capture-defs))]
    (t/testing "a partial context is rejected"
      (t/is (thrown? Exception
                     (jobs/invoke (assoc cfg
                                         ::jobs/name :echo
                                         ::jobs/params (make-params)
                                         ::jobs/context {:id (uuid/next)})))))
    (t/testing "an extra key is rejected: the schema is closed"
      (t/is (thrown? Exception
                     (jobs/invoke (assoc cfg
                                         ::jobs/name :echo
                                         ::jobs/params (make-params)
                                         ::jobs/context
                                         (assoc (jobs/make-context (mk-row {}))
                                                :params {}))))))))

(t/deftest invoke-refuses-to-run-for-a-durable-job
  (reset! received-contexts [])
  (let [cfg    (make-cfg (capture-defs))
        params (make-params)
        job-id (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params params})]
    (let [cause (raised #(jobs/invoke (assoc cfg ::jobs/name :echo
                                             ::jobs/params params
                                             ::jobs/job-id job-id)))]
      (t/is (= :durable-job-requires-claim (th/ex-code cause)))
      (t/is (empty? @received-contexts))
      (t/is (= "new" (:status (jobs/get-job cfg job-id))))
      (t/is (empty? (get-events job-id))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; LIFECYCLE EVENTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest lifecycle-writers-require-metrics
  ;; Every one of the six writers must check the metrics instance before
  ;; it writes. Their metric lands inside a `db/after-commit` callback,
  ;; and those swallow exceptions, so without the check a miswired cfg
  ;; persists the row and loses the count with nothing but a log line.
  (let [cfg        (make-cfg (get-job-defs))
        bare       (dissoc cfg ::mtx/metrics)
        count-jobs (fn [] (:cnt (th/db-exec-one! ["SELECT count(*) AS cnt FROM job"])))
        state      (fn [id] (:status (jobs/get-job cfg id)))
        rejected?  (fn [f] (= :missing-metrics (th/ex-code (raised f))))]
    (t/testing "the guards exist at all"
      ;; They are `clojure.core/assert` forms, and those are elided when
      ;; *assert* is false at compile time. Without the flag the checks
      ;; are not in the compiled code and every assertion below would
      ;; fail for a reason that has nothing to do with the writers.
      (t/is (true? *assert*)
            "run the suite with PENPOT_FLAGS=\"enable-backend-asserts\""))

    (t/testing "submit never reaches the insert, and writes no row"
      (let [before (count-jobs)]
        (t/is (rejected? #(jobs/submit bare {::jobs/name :echo ::jobs/params (make-params)})))
        (t/is (= before (count-jobs)))))

    (t/testing "claim leaves the pending job pending"
      (let [id (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params (make-params)})]
        (t/is (rejected? #(claim bare)))
        (t/is (= "new" (state id)))
        (t/is (= [] (get-kinds id)))))

    (t/testing "retry-job leaves the running job alone"
      (let [[cfg id] (mk-running (replayable cfg))]
        (t/is (rejected? #(jobs/retry-job (dissoc cfg ::mtx/metrics) id 1 (ct/in-past "1m")
                                          test-error :backoff)))
        (t/is (= "running" (state id)))
        (t/is (= ["start"] (get-kinds id)))))

    (t/testing "complete leaves the running job alone"
      (let [[cfg id] (mk-running cfg)]
        (t/is (rejected? #(jobs/complete (dissoc cfg ::mtx/metrics) :job-id id :result {:v 1})))
        (t/is (= "running" (state id)))
        (t/is (= ["start"] (get-kinds id)))))

    (t/testing "fail leaves the running job alone"
      (let [[cfg id] (mk-running cfg)]
        (t/is (rejected? #(jobs/fail (dissoc cfg ::mtx/metrics) id test-error)))
        (t/is (= "running" (state id)))
        (t/is (= ["start"] (get-kinds id)))))

    (t/testing "cancel leaves the pending job pending"
      (let [id (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params (make-params)})]
        (t/is (rejected? #(jobs/cancel bare id)))
        (t/is (= "new" (state id)))
        (t/is (= [] (get-kinds id)))))))

(t/deftest lifecycle-writes-own-their-transaction
  (let [cfg (make-cfg (get-job-defs))
        ;; a lifecycle write reports on work that already happened, so it
        ;; never joins the transaction of whoever called it. The row it
        ;; needs is committed beforehand: an independent connection
        ;; cannot see the uncommitted work of the transaction around it.
        rolled-back
        (fn [cfg f]
          (db/tx-run! (assoc cfg ::db/rollback true)
                      (fn [{:keys [::db/conn]}]
                        (f (assoc cfg ::db/conn conn)))))
        state (fn [job-id]
                {:status (:status (jobs/get-job cfg job-id))
                 :kinds  (get-kinds job-id)})]

    (t/testing "claim starts the job and stores the start event"
      (let [job-id (jobs/submit cfg {::jobs/name   :echo
                                     ::jobs/params (make-params)})]
        (t/is (= job-id (:id (rolled-back cfg claim))))
        (t/is (= {:status "running" :kinds ["start"]} (state job-id)))))

    (t/testing "retry-job schedules the next attempt and stores the retry event"
      (let [[cfg job-id] (mk-running (replayable cfg))]
        (t/is (= 1 (rolled-back cfg #(jobs/retry-job % job-id 1 (ct/now) test-error :backoff))))
        (t/is (= {:status "retry" :kinds ["start" "retry"]} (state job-id)))))

    (t/testing "complete stores the end event with its result"
      (let [[cfg job-id] (mk-running cfg)]
        (t/is (= 1 (rolled-back cfg #(jobs/complete % :job-id job-id :result {:v 1}))))
        (t/is (= {:status "completed" :kinds ["start" "end"]} (state job-id)))))

    (t/testing "fail stores the end event with its error"
      (let [[cfg job-id] (mk-running cfg)]
        (t/is (= 1 (rolled-back cfg #(jobs/fail % job-id test-error))))
        (t/is (= {:status "failed" :kinds ["start" "end"]} (state job-id)))))

    (t/testing "cancel stores the end event"
      (let [job-id (jobs/submit cfg {::jobs/name   :echo
                                     ::jobs/params (make-params)})]
        (t/is (= 1 (rolled-back cfg #(jobs/cancel % job-id))))
        (t/is (= {:status "cancelled" :kinds ["end"]} (state job-id)))))))

(t/deftest claim-records-a-start-event-with-the-attempt
  (let [cfg     (make-cfg (get-job-defs))
        job-id  (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})
        attempt (claim cfg)
        row     (jobs/get-job cfg job-id)]
    (t/is (= job-id (:id attempt)))
    (t/is (= "running" (:status row)))
    (t/is (= 1 (:attempt-no attempt) (:attempt-no row)))
    (t/is (= 0 (:retry-num row)))
    (t/is (ct/is-after? (:lease-until row) (:started-at row)))
    (t/is (uuid? (:attempt-token attempt)))
    (t/is (= (:attempt-token attempt) (:attempt-token (th/db-get :job {:id job-id}))))
    (t/is (not (contains? row :attempt-token)))
    (t/is (= [{:kind "start" :payload {:attempt 1}}] (get-events job-id)))))

(t/deftest claim-that-affects-no-row-writes-no-event
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))
        queue        (:queue (jobs/get-job cfg job-id))]
    (t/is (nil? (claim cfg {:queue queue})))
    (t/is (= ["start"] (get-kinds job-id)))))

(t/deftest claim-skips-legacy-delivery-even-in-a-postgres-queue
  (let [cfg    (make-cfg (get-job-defs))
        job-id (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})]
    (th/db-update! :job {:delivery-mode nil} {:id job-id})
    (t/is (nil? (claim cfg)))
    (t/is (= "new" (:status (jobs/get-job cfg job-id))))
    (t/is (empty? (get-events job-id)))))

(t/deftest claim-is-tenant-scoped
  (let [cfg    (make-cfg (get-job-defs))
        job-id (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})
        tenant (str (cf/get :tenant) "-other")]
    (th/db-update! :job {:tenant tenant} {:id job-id})
    (t/is (nil? (claim cfg)))
    (t/is (empty? (get-events job-id)))
    (t/is (= job-id (:id (claim cfg {:tenant tenant}))))))

(t/deftest claim-is-queue-scoped
  (let [cfg    (make-cfg (get-job-defs))
        job-id (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params) ::jobs/queue :webhook-delivery})]
    (t/is (nil? (claim cfg)))
    (t/is (empty? (get-events job-id)))
    (t/is (= job-id (:id (claim cfg {:queue "webhook-delivery"}))))))

(t/deftest claim-honors-the-name-allowlist
  (let [cfg  (make-cfg (get-job-defs))
        echo (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params) ::jobs/priority 200})
        job  (jobs/submit cfg {::jobs/name :typed ::jobs/params (make-params)})]
    (t/is (nil? (claim cfg {:names []})))
    (t/is (= job (:id (claim cfg {:names ["typed"]}))))
    (t/is (empty? (get-events echo)))
    (t/is (= echo (:id (claim cfg))))))

(t/deftest waiting-does-not-consume-attempts-or-expire-ready-work
  (let [cfg    (make-cfg (get-job-defs))
        opts   {::jobs/name :echo ::jobs/params (make-params)}
        future (jobs/submit cfg (assoc opts ::jobs/delay (ct/duration "1h") ::jobs/priority 200))
        ready  (jobs/submit cfg opts)
        old    (ct/in-past "720h")]
    (th/db-update! :job {:created-at old :scheduled-at old :modified-at old} {:id ready})
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (t/is (= ["new" 0 0] ((juxt :status :attempt-no :retry-num) (get-job-columns ready))))
    (t/is (= ready (:id (claim cfg))))
    (t/is (= ["start"] (get-kinds ready)))
    (t/is (nil? (claim cfg)))
    (t/is (= ["new" 0 0] ((juxt :status :attempt-no :retry-num) (get-job-columns future))))
    (t/is (empty? (get-events future)))))

(t/deftest claim-orders-ready-work-by-priority-then-schedule-and-id
  (let [cfg     (make-cfg (get-job-defs))
        submit  (fn [priority minutes-ago]
                  (jobs/submit cfg {::jobs/name :echo
                                    ::jobs/params (make-params)
                                    ::jobs/delay (- (* minutes-ago 60000))
                                    ::jobs/priority priority}))
        low     (submit 50 10)
        later   (submit 100 1)
        first   (submit 100 2)
        second  (submit 100 2)
        tied-at (ct/in-past "2m")]
    (th/db-update! :job {:scheduled-at tied-at} {:id first})
    (th/db-update! :job {:scheduled-at tied-at} {:id second})
    (t/is (= (into (vec (sort [first second])) [later low])
             (mapv (fn [_] (:id (claim cfg))) (range 4))))))

(t/deftest claim-returns-the-latest-debounced-payload
  (let [cfg    (make-cfg (get-job-defs))
        opts   {::jobs/name :echo ::jobs/label "debounce" ::jobs/debounce true}
        job-id (jobs/submit cfg (assoc opts ::jobs/params (make-params)
                                       ::jobs/delay (ct/duration "1h")))
        fresh  (assoc (make-params) :text "replacement")]
    (t/is (= job-id (jobs/submit cfg (assoc opts ::jobs/params fresh))))
    (let [attempt (claim cfg)]
      (t/is (= job-id (:id attempt)))
      (t/is (= fresh (jobs/decode-params (jobs/get-job-def (get cfg ::jobs/defs) :echo)
                                         (:params attempt)))))))

(t/deftest claim-skips-a-locked-candidate-and-picks-the-next-job
  (let [cfg  (make-cfg (get-job-defs))
        opts {::jobs/name :echo ::jobs/params (make-params)}
        high (jobs/submit cfg (assoc opts ::jobs/priority 200))
        low  (jobs/submit cfg opts)]
    (db/tx-run! cfg (fn [tx-cfg]
                      (db/exec-one! tx-cfg ["SELECT id FROM job WHERE id = ? FOR UPDATE" high])
                      (t/is (= low (:id (claim tx-cfg))))))
    (t/is (= high (:id (claim cfg))))))

(t/deftest replayed-retry-does-not-reschedule-a-later-claim-with-the-same-schedule
  (let [[cfg job-id] (mk-running (replayable (make-cfg (get-job-defs))))
        scheduled-at (:scheduled-at (jobs/get-job cfg job-id))]
    (t/is (= 1 (jobs/retry-job cfg job-id 1 scheduled-at test-error :backoff)))
    (let [next-cfg (claim-attempt cfg job-id)
          before   (get-job-columns job-id)]
      (t/is (not= (::jobs/attempt-token cfg) (::jobs/attempt-token next-cfg)))
      (t/is (= scheduled-at (:scheduled-at before)))
      (t/is (= "running" (:status before)))
      (t/is (zero? (jobs/retry-job cfg job-id 1 (ct/in-future "1h") test-error :backoff)))
      (t/is (= before (get-job-columns job-id)))
      (t/is (= ["start" "retry" "start"] (get-kinds job-id))))))

(t/deftest replayed-retry-does-not-change-a-pending-retry
  (let [[cfg job-id] (mk-running (replayable (make-cfg (get-job-defs))))]
    (t/is (= 1 (jobs/retry-job cfg job-id 1 (ct/now) test-error :backoff)))
    (let [before (get-job-columns job-id)]
      (t/is (= "retry" (:status before)))
      (t/is (zero? (jobs/retry-job cfg job-id 1 (ct/in-future "1h") test-error :backoff)))
      (t/is (= before (get-job-columns job-id)))
      (t/is (= ["start" "retry"] (get-kinds job-id))))))

(t/deftest concurrent-retries-of-one-attempt-write-one-event
  (let [[cfg job-id] (mk-running (replayable (make-cfg (get-job-defs))))
        retry        #(jobs/retry-job cfg job-id 1 (ct/now) test-error :backoff)]
    (t/is (= [0 1] (sort (race retry retry))))
    (t/is (= "retry" (:status (jobs/get-job cfg job-id))))
    (t/is (= ["start" "retry"] (get-kinds job-id)))))

(t/deftest retry-job-records-backoff-for-each-attempt
  (let [[cfg job-id] (mk-running (replayable (make-cfg (get-job-defs))))]
    (t/testing "a backoff increments the retry budget used and records the move from the first attempt"
      (t/is (= 1 (jobs/retry-job cfg job-id 1 (ct/in-past "1m") test-error :backoff)))
      (t/is (= {:attempt 1 :reason "backoff"}
               (:payload (last (get-events job-id))))))

    (t/testing "the next failure spends another retry"
      (let [next-cfg (claim-attempt cfg job-id)]
        (t/is (= 2 (:attempt-no (jobs/get-job cfg job-id))))
        (t/is (= 1 (jobs/retry-job next-cfg job-id 2 (ct/in-past "1m") test-error :backoff)))
        (t/is (= {:attempt 2 :reason "backoff"} (:payload (last (get-events job-id)))))
        (t/is (= 2 (:retry-num (jobs/get-job cfg job-id))))
        (t/is (= ["start" "retry" "start" "retry"] (get-kinds job-id)))))))

(t/deftest retry-job-refuses-an-attempt-that-is-not-replay-safe
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (t/is (= 0 (jobs/retry-job cfg job-id 1 (ct/now) test-error :backoff)))
    (t/is (= "running" (:status (jobs/get-job cfg job-id))))
    (t/is (= ["start"] (get-kinds job-id)))))

(t/deftest retry-job-publishes-no-unsaved-progress
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))
        job      (assoc (jobs/get-job cfg id) :attempt-token (::jobs/attempt-token cfg))]
    (t/is (= 1 (jobs/retry-job cfg id 1 (ct/now) test-error :backoff)))
    (t/is (= :finished (jobs/check-and-update-attempt cfg job {:progress {:stage :work}})))
    (t/is (= ["start" "retry"] (get-kinds id)))))

(t/deftest retry-job-rejects-new-noop-events
  (let [[cfg job-id] (mk-running (replayable (make-cfg (get-job-defs))))
        cause        (t/is (thrown? clojure.lang.ExceptionInfo
                                    (jobs/retry-job cfg job-id 0 (ct/now) test-error :noop)))]
    (t/is (= :invalid-job-event (:code (ex-data cause))))
    (t/is (= "running" (:status (jobs/get-job cfg job-id))))
    (t/is (= ["start"] (get-kinds job-id)))))

(defn- submit-dependent-job
  [cfg]
  (jobs/submit cfg {::jobs/name :echo
                    ::jobs/queue :maintenance
                    ::jobs/params (make-params)}))

(defn- reschedule-after-submitting
  [cfg job-id]
  (db/tx-run! cfg submit-dependent-job)
  (jobs/reschedule-job cfg job-id (jobs/reschedule (ct/duration "30s") :waiting-children)))

(t/deftest waiting-for-children-skips-terminal-upload-lookup
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))
        execute  db/exec-one!
        lookups  (atom 0)]
    (with-redefs [db/exec-one!
                  (fn [ds query & [opts]]
                    (when (= [@#'jobs/sql:terminal-upload-candidate id] query)
                      (swap! lookups inc))
                    (execute ds query opts))]
      (t/is (= 1 (reschedule-after-submitting cfg id)))
      (t/is (zero? @lookups))
      (t/is (= 1 (jobs/cancel cfg id)))
      (t/is (= 1 @lookups)))))

(t/deftest rescheduling-keeps-children-after-lease-expiry
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))
        before   (get-job-columns id)]
    (with-redefs [jobs/get-db-now (constantly (:lease-until before))]
      (t/is (zero? (reschedule-after-submitting cfg id))))
    (t/is (some? (claim cfg {:queue :maintenance})))
    (t/is (= before (get-job-columns id)))
    (t/is (= ["start"] (get-kinds id)))))

(t/deftest rescheduling-preserves-the-job-and-clears-the-previous-error
  (let [on-terminal (atom [])
        defs        (assoc-in (get-job-defs) [:echo ::jobs/on-terminal]
                              (fn [_ job] (swap! on-terminal conj job)))
        [cfg id]    (mk-running (replayable (make-cfg defs))
                                {::jobs/max-retries 1
                                 ::jobs/label "waiting-parent"
                                 ::jobs/skip-if-active true})
        delay       (ct/duration "30s")]
    (jobs/retry-job cfg id 1 (ct/in-past "1m") test-error :backoff)
    (let [next-cfg (claim-attempt cfg id)
          before   (get-job-columns id)
          stable   [:id :name :tenant :queue :label :params :replay-safe :exclusive
                    :retry-num :max-retries :attempt-no]]
      (t/is (= 1 (:retry-num before) (:max-retries before)))
      (t/is (= test-error (jobs/decode-job-error (:error before))))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-past "24h"))
                jobs/*job-id* id
                jobs/*attempt-token* (::jobs/attempt-token next-cfg)]
        (jobs/reschedule-job next-cfg id (jobs/reschedule delay :waiting-children)))
      (let [row (get-job-columns id)]
        (t/is (= "retry" (:status row)))
        (t/is (= (select-keys before stable) (select-keys row stable)))
        (t/is (ct/is-after? (:modified-at row) (:started-at before)))
        (t/is (= (ct/plus (:modified-at row) delay) (:scheduled-at row)))
        (t/is (nil? (:attempt-token row)))
        (t/is (nil? (:lease-until row)))
        (t/is (nil? (:error row)))
        (t/is (nil? (:result row)))
        (t/is (nil? (:completed-at row)))
        (t/is (nil? (:expires-at row))))
      (t/is (empty? @on-terminal))
      (t/is (= ["start" "retry" "start" "retry"] (get-kinds id)))
      (t/is (= {:attempt 2 :reason "waiting-children"} (:payload (last (get-events id))))))))

(t/deftest explicit-attempt-token-owns-the-reschedule
  (let [cfg               (make-cfg (get-job-defs))
        [outer-cfg outer] (mk-running cfg)
        [inner-cfg inner] (mk-running (replayable cfg))]
    (binding [jobs/*job-id* outer
              jobs/*attempt-token* (::jobs/attempt-token outer-cfg)]
      (reschedule-after-submitting inner-cfg inner))
    (t/is (= ["start"] (get-kinds outer)))
    (t/is (= ["start" "retry"] (get-kinds inner)))))

(t/deftest business-rollback-discards-children-before-rescheduling
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))
        before   (get-job-columns id)
        rollback (ex-info "Roll back the write" {})]
    (t/is (identical? rollback
                      (raised #(db/tx-run! cfg
                                           (fn [tx-cfg]
                                             (submit-dependent-job tx-cfg)
                                             (throw rollback))))))
    (t/is (= before (get-job-columns id)))
    (t/is (nil? (claim cfg {:queue :maintenance})))
    (t/is (= ["start"] (get-kinds id)))))

(t/deftest stale-token-cannot-reschedule-a-new-attempt
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))]
    (jobs/retry-job cfg id 1 (ct/in-past "1m") test-error :backoff)
    (claim-attempt cfg id)
    (let [before (get-job-columns id)]
      (t/is (zero? (reschedule-after-submitting cfg id)))
      (t/is (= before (get-job-columns id)))
      (t/is (some? (claim cfg {:queue :maintenance})))
      (t/is (= ["start" "retry" "start"] (get-kinds id))))))

(t/deftest rescheduling-rechecks-the-lease-after-waiting-for-the-job-lock
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))
        held     (promise)
        waiting  (promise)
        lock-job @#'jobs/get-locked-attempt
        pass     (future
                   (when (deref held 10000 false)
                     (with-redefs [jobs/get-locked-attempt
                                   (fn [tx job-id]
                                     (deliver waiting (:pid (db/exec-one! tx ["SELECT pg_backend_pid() AS pid"])))
                                     (lock-job tx job-id))]
                       (reschedule-after-submitting cfg id))))]
    (try
      (db/tx-run! cfg
                  (fn [tx-cfg]
                    (let [{:keys [pid]} (db/exec-one! tx-cfg ["SELECT pg_backend_pid() AS pid"])]
                      (db/exec-one! tx-cfg ["SELECT id FROM job WHERE id = ? FOR UPDATE" id])
                      (deliver held true)
                      (let [waiting-pid (deref waiting 10000 nil)]
                        (t/is (and waiting-pid
                                   (th/wait-for
                                    #(:blocked (db/exec-one! tx-cfg
                                                             ["SELECT ? = ANY(pg_blocking_pids(?)) AS blocked"
                                                              pid waiting-pid]))))))
                      ;; Move the deadline to the time the contender is already blocked,
                      ;; so a clock sampled before taking the lock would see a live lease.
                      (db/exec-one! tx-cfg ["UPDATE job SET lease_until = clock_timestamp() WHERE id = ?" id]))))
      (t/is (= 0 (deref pass 10000 ::timeout)))
      (t/is (= "running" (:status (get-job-columns id))))
      (t/is (some? (claim cfg {:queue :maintenance})))
      (t/is (= ["start"] (get-kinds id)))
      (jobs/reconcile-expired cfg (cf/get :tenant))
      (t/is (= "retry" (:status (get-job-columns id))))
      (t/is (= {:attempt 1 :reason "lease-recovery"} (:payload (last (get-events id)))))
      (finally
        (deliver held false)
        (future-cancel pass)))))

(t/deftest cancellation-before-rescheduling-keeps-the-children
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))]
    (t/is (= 1 (jobs/cancel cfg id)))
    (t/is (zero? (reschedule-after-submitting cfg id)))
    (t/is (some? (claim cfg {:queue :maintenance})))
    (t/is (= ["start" "end"] (get-kinds id)))
    (t/is (= ["cancelled"] (get-outcomes id)))))

(t/deftest cancellation-after-rescheduling-keeps-the-committed-children
  (let [[cfg id] (mk-running (replayable (make-cfg (get-job-defs))))]
    (reschedule-after-submitting cfg id)
    (t/is (= 1 (jobs/cancel cfg id)))
    (t/is (some? (claim cfg {:queue :maintenance})))
    (t/is (= ["start" "retry" "end"] (get-kinds id)))
    (t/is (= ["cancelled"] (get-outcomes id)))))

(t/deftest rescheduling-requires-explicit-replay-permission
  (let [[cfg id] (mk-running (make-cfg (get-job-defs)))]
    (t/is (= 1 (reschedule-after-submitting cfg id)))
    (t/is (= "failed" (:status (get-job-columns id))))
    (t/is (= :job-not-replay-safe (:code (jobs/decode-job-error (:error (get-job-columns id))))))
    (t/is (some? (claim cfg {:queue :maintenance})))
    (t/is (= ["start" "end"] (get-kinds id)))))

(t/deftest a-detached-user-job-cancels-instead-of-rescheduling
  (let [profile-id (:id (th/db-insert! :profile {:email "detached@example.test" :password "test"}))
        cfg        (assoc (make-cfg (get-job-defs)) ::mbus/msgbus (fake-msgbus (atom [])))
        [cfg id]   (mk-running (replayable cfg) {::jobs/profile-id profile-id})]
    (th/db-force-delete :profile {:id profile-id})
    (t/is (= 1 (reschedule-after-submitting cfg id)))
    (t/is (= "cancelled" (:status (get-job-columns id))))
    (t/is (some? (claim cfg {:queue :maintenance})))
    (t/is (= ["start" "end"] (get-kinds id)))))

(t/deftest progress-refuses-a-job-that-has-not-been-claimed
  (let [cfg    (make-cfg (get-job-defs))
        job-id (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})]
    (t/is (zero? (report-progress cfg job-id
                                  :attempt-token (uuid/random)
                                  :progress {:stage :work})))
    (t/is (= "new" (:status (jobs/get-job cfg job-id))))
    (t/is (empty? (get-events job-id)))))

(t/deftest progress-refuses-a-job-between-attempts
  (let [[cfg job-id] (mk-running (replayable (make-cfg (get-job-defs))))]
    (t/is (= 1 (jobs/retry-job cfg job-id 1 (ct/in-future "1h") test-error :backoff)))
    (t/is (zero? (report-progress cfg job-id :progress {:stage :work})))
    (t/is (= "retry" (:status (jobs/get-job cfg job-id))))
    (t/is (= ["start" "retry"] (get-kinds job-id)))))

(t/deftest reconciliation-requeues-a-replay-safe-attempt-without-spending-a-retry
  (let [[cfg job-id] (mk-running (replayable (make-cfg (get-job-defs))))
        before       (jobs/get-job cfg job-id)]
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id job-id})
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (let [row (get-job-columns job-id)]
      (t/is (= "retry" (:status row)))
      (t/is (= 1 (:attempt-no row)))
      (t/is (= (:retry-num before) (:retry-num row)))
      (t/is (ct/is-after? (:scheduled-at row) (:modified-at row)))
      (t/is (nil? (:attempt-token row)))
      (t/is (nil? (:lease-until row)))
      (t/is (= {:kind "retry" :payload {:attempt 1 :reason "lease-recovery"}}
               (last (get-events job-id)))))
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (t/is (= ["start" "retry"] (get-kinds job-id)))))

(t/deftest reconciliation-aborts-an-expired-attempt-that-cannot-be-replayed
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id job-id})
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (let [row (get-job-columns job-id)]
      (t/is (= "aborted" (:status row)))
      (t/is (= :attempt-result-unknown (:code (jobs/decode-job-error (:error row)))))
      (t/is (nil? (:attempt-token row)))
      (t/is (nil? (:lease-until row))))
    (t/is (= ["aborted"] (get-outcomes job-id)))))

(t/deftest revoked-token-cannot-write-to-a-reclaimed-job
  (let [[cfg job-id] (mk-running (replayable (make-cfg (get-job-defs))))]
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id job-id})
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (th/db-update! :job {:scheduled-at (ct/in-past "1m")} {:id job-id})
    (let [next-cfg (claim-attempt cfg job-id)
          before   (get-job-columns job-id)
          events   (get-events job-id)]
      (t/is (= 2 (:attempt-no before)))
      (t/is (not= (::jobs/attempt-token cfg) (::jobs/attempt-token next-cfg)))
      (t/is (zero? (report-progress cfg job-id :progress {:stage :work})))
      (t/is (= 0 (jobs/retry-job cfg job-id 1 (ct/now) test-error :backoff)))
      (t/is (zero? (jobs/reschedule-job cfg job-id (jobs/reschedule (ct/duration "30s") :waiting-children))))
      (t/is (= 0 (jobs/complete cfg :job-id job-id :result {:value 1})))
      (t/is (= 0 (jobs/fail cfg job-id test-error)))
      (t/is (= before (get-job-columns job-id)))
      (t/is (= events (get-events job-id)))
      (t/is (= 1 (jobs/complete next-cfg :job-id job-id :result {:value 2}))))))

(t/deftest an-expired-token-cannot-renew-a-lease-before-reconciliation
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id job-id})
    (let [before (get-job-columns job-id)]
      (t/is (zero? (report-progress cfg job-id)))
      (t/is (= 0 (jobs/complete cfg :job-id job-id)))
      (t/is (= before (get-job-columns job-id)))
      (t/is (= ["start"] (get-kinds job-id))))))

(t/deftest reconciliation-aborts-a-postgres-row-left-in-scheduled-state
  (let [cfg    (make-cfg (get-job-defs))
        job-id (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})]
    (th/db-update! :job {:status "scheduled"} {:id job-id})
    (t/is (nil? (claim cfg)))
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (let [row (jobs/get-job cfg job-id)]
      (t/is (= "aborted" (:status row)))
      (t/is (= :unowned-job-state (:code (jobs/decode-job-error (:error row)))))
      (t/is (zero? (:attempt-no row))))
    (t/is (= ["end"] (get-kinds job-id)))
    (t/is (= ["aborted"] (get-outcomes job-id)))))

(t/deftest incompatible-attempts-are-neither-claimed-nor-reconciled
  (let [cfg      (replayable (make-cfg (get-job-defs)))
        submit   #(jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})
        no-token (submit)
        no-lease (submit)
        no-start (submit)
        residual (submit)
        ids      [no-token no-lease no-start residual]
        past     (ct/in-past "1h")]
    (th/db-update! :job {:status "running" :lease-until past :attempt-no 1} {:id no-token})
    (th/db-update! :job {:status "running" :attempt-token (uuid/next) :attempt-no 1} {:id no-lease})
    (th/db-update! :job {:status "retry" :scheduled-at past} {:id no-start})
    (th/db-update! :job {:status "retry" :scheduled-at past :attempt-no 1 :lease-until past} {:id residual})
    (let [before (mapv get-job-columns ids)]
      (t/is (nil? (claim cfg)))
      (t/is (empty? (:rows (#'jobs/get-reconcile-page cfg (cf/get :tenant) :lease nil))))
      (t/is (empty? (:rows (#'jobs/get-reconcile-page cfg (cf/get :tenant) :handoff nil))))
      (jobs/reconcile-expired cfg (cf/get :tenant))
      (t/is (nil? (claim cfg)))
      (t/is (= before (mapv get-job-columns ids)))
      (t/is (every? empty? (map get-events ids))))))

(t/deftest reconciliation-rechecks-both-attempt-fields-under-lock
  (let [cfg       (replayable (make-cfg (get-job-defs)))
        [_ first] (mk-running cfg)
        [_ other] (mk-running cfg)
        expired   (ct/in-past "1m")
        read-page @#'jobs/get-reconcile-page]
    (th/db-update! :job {:lease-until expired} {:id first})
    (th/db-update! :job {:lease-until expired} {:id other})
    (with-redefs [jobs/get-reconcile-page
                  (fn [cfg tenant kind cursor]
                    (let [page (read-page cfg tenant kind cursor)]
                      (when (= :lease kind)
                        (t/is (= #{first other} (set (map :id (:rows page)))))
                        (th/db-update! :job {:attempt-token nil} {:id first})
                        (th/db-update! :job {:lease-until nil} {:id other}))
                      page))]
      (jobs/reconcile-expired cfg (cf/get :tenant)))
    (t/is (= ["start"] (get-kinds first) (get-kinds other)))
    (t/is (= "running" (:status (get-job-columns first)) (:status (get-job-columns other))))))

(t/deftest stale-lease-page-cannot-settle-a-new-attempt
  (let [[cfg id]  (mk-running (replayable (make-cfg (get-job-defs))))
        tenant    (cf/get :tenant)
        candidate @#'jobs/reconcile-candidate
        claimed   (atom nil)]
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id id})
    (with-redefs [jobs/reconcile-candidate
                  (fn [cfg tenant job-id]
                    (with-redefs [jobs/reconcile-candidate candidate]
                      (jobs/reconcile-expired cfg tenant))
                    (th/db-update! :job {:scheduled-at (ct/in-past "1m")} {:id id})
                    (claim-attempt cfg id)
                    (reset! claimed (get-job-columns id))
                    (candidate cfg tenant job-id))]
      (jobs/reconcile-expired cfg tenant))
    (t/is (= 2 (:attempt-no @claimed)))
    (t/is (= @claimed (get-job-columns id)))
    (t/is (= ["start" "retry" "start"] (get-kinds id)))))

(t/deftest terminal-transition-between-searches-is-repaired-once
  (let [hooks     (atom [])
        cfg       (assoc-in (make-cfg (get-job-defs)) [::jobs/defs :echo ::jobs/on-terminal]
                            (fn [_ job] (swap! hooks conj job)))
        [_ id]    (mk-running cfg)
        read-page @#'jobs/get-reconcile-page
        candidate @#'jobs/reconcile-candidate
        seen      (atom [])
        processed (atom [])]
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id id})
    (with-open [writer (db/open th/*pool*)]
      (with-redefs [jobs/get-reconcile-page
                    (fn [cfg tenant kind cursor]
                      (let [page (read-page cfg tenant kind cursor)]
                        (swap! seen conj [kind (mapv :id (:rows page))])
                        (when (= kind :lease)
                          (db/tx-run! {::db/conn writer}
                                      (fn [tx]
                                        (db/exec-one! tx ["UPDATE job SET status = 'completed', result = ?,
                                                           modified_at = clock_timestamp() WHERE id = ?"
                                                          (db/json {:value 42}) id])
                                        (db/insert! tx :job-event {:job-id id :kind "end"
                                                                   :payload (db/json {:outcome "completed"})}))))
                        page))
                    jobs/reconcile-candidate
                    (fn [cfg tenant job-id]
                      (swap! processed conj job-id)
                      (candidate cfg tenant job-id))]
        (jobs/reconcile-expired cfg (cf/get :tenant))))
    (t/is (= [[:lease [id]] [:handoff [id]]] @seen))
    (t/is (= [id] @processed))
    (t/is (empty? @hooks))
    (let [row (get-job-columns id)]
      (t/is (= "completed" (:status row)))
      (t/is (= {:value 42} (db/decode-json-pgobject (:result row))))
      (t/is (nil? (:attempt-token row)))
      (t/is (nil? (:lease-until row))))
    (t/is (= ["completed"] (get-outcomes id)))))

(defn- submit-expired-attempt
  [cfg expired]
  (let [[_ id] (mk-running cfg)]
    (th/db-update! :job {:lease-until expired} {:id id})
    id))

(defn- get-expired-page-fixture
  [cfg]
  (let [expired (ct/in-past "3m")]
    (dotimes [_ 65]
      (submit-expired-attempt cfg expired))
    (mapv :id (th/db-exec! ["SELECT id FROM job WHERE tenant = ? AND lease_until = ?
                              ORDER BY lease_until, id" (cf/get :tenant) expired]))))

(defn- submit-handoff
  [cfg]
  (let [id (jobs/submit cfg {::jobs/name :echo ::jobs/params (make-params)})]
    (th/db-update! :job {:status "scheduled"} {:id id})
    id))

(defn- aborted-once?
  [id]
  (and (= "aborted" (:status (get-job-columns id)))
       (= ["aborted"] (get-outcomes id))))

(t/deftest reconciliation-advances-past-a-page-of-locked-jobs
  (let [cfg      (make-cfg (get-job-defs))
        tenant   (cf/get :tenant)
        ids      (get-expired-page-fixture cfg)
        blocked  (pop ids)
        next-job (peek ids)
        handoff  (submit-handoff cfg)
        foreign  (submit-expired-attempt cfg (ct/in-past "4m"))]
    (th/db-update! :job {:tenant (str tenant "-other")} {:id foreign})
    (let [late (db/tx-run! cfg
                           (fn [{:keys [::db/conn]}]
                             (db/exec! conn ["SELECT id FROM job WHERE id = ANY(?) FOR UPDATE"
                                             (db/create-array conn "uuid" blocked)])
                             (let [cursor (jobs/reconcile-expired cfg tenant)
                                   late   (submit-expired-attempt cfg (ct/in-past "1m"))]
                               (t/is (aborted-once? handoff))
                               (t/is (= ["start"] (get-kinds next-job)))
                               (t/is (empty? (jobs/reconcile-expired cfg tenant cursor)))
                               (t/is (aborted-once? next-job))
                               (t/is (= ["start"] (get-kinds late)))
                               (t/is (every? #(= ["start"] (get-kinds %)) blocked))
                               late)))]
      (let [cursor (jobs/reconcile-expired cfg tenant)]
        (jobs/reconcile-expired cfg tenant cursor))
      (t/is (every? aborted-once? blocked))
      (t/is (aborted-once? late))
      (t/is (= ["start"] (get-kinds foreign))))))

(t/deftest handoff-advances-past-a-page-of-locked-jobs
  (let [cfg    (make-cfg (get-job-defs))
        tenant (cf/get :tenant)]
    (dotimes [_ 65] (submit-handoff cfg))
    (let [ids     (mapv :id (th/db-exec! ["SELECT id FROM job WHERE tenant = ? AND status = 'scheduled'
                                           ORDER BY id" tenant]))
          blocked (pop ids)]
      (db/tx-run! cfg
                  (fn [{:keys [::db/conn]}]
                    (db/exec! conn ["SELECT id FROM job WHERE id = ANY(?) FOR UPDATE"
                                    (db/create-array conn "uuid" blocked)])
                    (let [cursor (jobs/reconcile-expired cfg tenant)]
                      (t/is (empty? (get-events (peek ids))))
                      (jobs/reconcile-expired cfg tenant cursor)
                      (t/is (aborted-once? (peek ids)))
                      (t/is (every? #(empty? (get-events %)) blocked)))))
      (jobs/reconcile-expired cfg tenant)
      (t/is (every? aborted-once? ids)))))

(t/deftest reconciliation-advances-past-a-page-of-rolled-back-transitions
  (let [cfg    (make-cfg (get-job-defs))
        tenant (cf/get :tenant)
        ids    (get-expired-page-fixture cfg)
        reject (set (pop ids))
        insert @#'jobs/insert-event]
    (with-redefs [jobs/insert-event
                  (fn [tx id kind payload]
                    (when (and (= kind "end") (contains? reject id))
                      (throw (ex-info "end event failed" {})))
                    (insert tx id kind payload))]
      (let [cursor (jobs/reconcile-expired cfg tenant)]
        (t/is (= ["start"] (get-kinds (peek ids))))
        (jobs/reconcile-expired cfg tenant cursor)
        (t/is (aborted-once? (peek ids)))
        (t/is (every? #(and (= "running" (:status (get-job-columns %)))
                            (= ["start"] (get-kinds %))) reject))))
    (jobs/reconcile-expired cfg tenant)
    (t/is (every? aborted-once? ids))))

(t/deftest complete-records-an-end-event
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (t/is (= 1 (jobs/complete cfg :job-id job-id :result {:value 1})))
    (t/is (= ["start" "end"] (get-kinds job-id)))
    (t/is (= ["completed"] (get-outcomes job-id)))
    (t/testing "a terminal job gets no second end event"
      (t/is (= 0 (jobs/complete cfg :job-id job-id :result {:value 2})))
      (t/is (= ["completed"] (get-outcomes job-id))))))

(t/deftest fail-records-an-end-event-and-a-structured-error
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (t/is (= 1 (jobs/fail cfg job-id test-error)))
    (t/is (= ["failed"] (get-outcomes job-id)))
    (t/testing "the error decodes back to the map we passed"
      (t/is (= test-error (jobs/decode-job-error (:error (jobs/get-job cfg job-id))))))
    (t/testing "the event carries no error, only the outcome"
      (t/is (= {:outcome "failed"} (:payload (last (get-events job-id))))))
    (t/testing "a terminal job gets no second end event"
      (t/is (= 0 (jobs/fail cfg job-id test-error)))
      (t/is (= ["failed"] (get-outcomes job-id))))))

(t/deftest cancel-records-an-end-event
  (let [cfg    (make-cfg (get-job-defs))
        job-id (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params (make-params)})]
    (t/is (= 1 (jobs/cancel cfg job-id)))
    (t/is (= ["cancelled"] (get-outcomes job-id)))
    (t/testing "a terminal job gets no second end event"
      (t/is (= 0 (jobs/cancel cfg job-id)))
      (t/is (= ["cancelled"] (get-outcomes job-id))))))

(t/deftest get-job-decodes-the-result-with-the-schema-of-the-def
  "A result with a declared schema comes back typed. Without it, the plain
  JSON of the column keywordizes every key and leaves every uuid as text;
  without the substrate compiling the decoder from that schema, the key of
  the uuid map comes back as a keyword and this test fails."
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)) {::jobs/name :typed})
        file-id      (uuid/next)
        lib-id       (uuid/next)]

    (t/is (= 1 (jobs/complete cfg :job-id job-id
                              :result {:file-ids   [lib-id]
                                       :resolution {file-id {:id file-id}}})))

    (let [result (:result (jobs/get-job cfg job-id))]
      (t/testing "the uuid keyed map keeps the type of its key and values"
        (t/is (= [file-id] (keys (:resolution result))))
        (t/is (uuid? (:id (get (:resolution result) file-id)))))

      (t/testing "the vector of uuids keeps the type of its elements"
        (t/is (= [lib-id] (:file-ids result)))))))

(t/deftest get-job-leaves-a-result-without-a-schema-untouched
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))
        file-id      (uuid/next)]

    (t/is (= 1 (jobs/complete cfg :job-id job-id
                              :result {:resolution {file-id {:id file-id}}})))

    (t/testing "the raw JSON shape survives: keywordized keys, uuid as text"
      (let [result (:result (jobs/get-job cfg job-id))
            key    (keyword (str file-id))]
        (t/is (= [key] (keys (:resolution result))))
        (t/is (= (str file-id) (get-in result [:resolution key :id])))))))

(t/deftest get-job-reads-a-row-whose-job-def-is-gone
  (let [[_ job-id] (mk-running (make-cfg (get-job-defs)))
        ;; a registry that no longer knows the kind of the row (a retired
        ;; job-def): reading its result must not raise
        row        (jobs/get-job (make-cfg {}) job-id)]
    (t/is (some? row))
    (t/is (= "echo" (:name row)))))

(t/deftest complete-refuses-a-result-that-does-not-conform
  "The schema a job-def declares is checked before the result is stored: the
  row keeps no result and the job is not completed."
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)) {::jobs/name :typed})]

    (t/is (thrown-with-msg? Exception #"invalid result of a job"
                            (jobs/complete cfg :job-id job-id
                                           :result {:resolution "not-a-map"})))

    (t/testing "the row was not completed and holds no result"
      (let [row (jobs/get-job cfg job-id)]
        (t/is (= "running" (:status row)))
        (t/is (nil? (:result row)))))

    (t/testing "a job that is no longer completable is skipped without checking"
      (th/db-update! :job {:status "aborted"} {:id job-id})
      (t/is (zero? (jobs/complete cfg :job-id job-id
                                  :result {:resolution "not-a-map"}))))))

(t/deftest a-stored-result-that-does-not-conform-is-read-decode-only
  "A row written by another version may hold a result the schema of today no
  longer accepts: reading it decodes and never raises."
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)) {::jobs/name :typed})]

    (th/db-update! :job
                   {:status "completed"
                    :result (db/json {:resolution "not-a-map"})}
                   {:id job-id})

    (let [row (jobs/get-job cfg job-id)]
      (t/is (= "completed" (:status row)))
      (t/is (= {:resolution "not-a-map"} (:result row))))))

(t/deftest decode-result-accepts-a-pgobject
  (let [job-def (jobs/get-job-def (get (make-cfg (get-job-defs)) ::jobs/defs) :typed)
        file-id (uuid/next)]

    (t/testing "a raw column value is decoded with the schema of the def"
      (let [decoded (jobs/decode-result job-def
                                        (db/json {:file-ids   [file-id]
                                                  :resolution {file-id {:id file-id}}}))]
        (t/is (= [file-id] (:file-ids decoded)))
        (t/is (= [file-id] (keys (:resolution decoded))))))

    (t/testing "no result answers nil"
      (t/is (nil? (jobs/decode-result job-def nil))))))

(t/deftest aborted-job-is-terminal-for-all-writers
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))
        queue        (:queue (jobs/get-job cfg job-id))]
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id job-id})
    (jobs/reconcile-expired cfg (cf/get :tenant))
    (t/is (nil? (claim cfg {:queue queue})))
    (t/is (zero? (jobs/retry-job cfg job-id 1 (ct/now) test-error :backoff)))
    (t/is (zero? (jobs/complete cfg :job-id job-id :result {:v 1})))
    (t/is (zero? (jobs/fail cfg job-id test-error)))
    (t/is (zero? (jobs/cancel cfg job-id)))
    (t/is (= "aborted" (:status (jobs/get-job cfg job-id))))
    (t/is (= ["start" "end"] (get-kinds job-id)))
    (t/is (= ["aborted"] (get-outcomes job-id)))))

(defn- with-failing-event
  "Run `f` with the event insert forced to fail, the way a database that
  rejects the row would. Everything the transition writes must go back
  with the transaction that carried it."
  [f]
  (with-redefs [jobs/insert-event (fn [& _]
                                    (throw (ex-info "event insert failed" {})))]
    (f)))

(t/deftest a-failing-event-write-rolls-back-every-writer
  (let [cfg (make-cfg (get-job-defs))
        unchanged
        (fn [job-id before]
          (t/is (= before (get-job-columns job-id))
                "no column the transition touches survived")
          (t/is (not-any? #(= "end" %) (get-kinds job-id))
                "and no event of the failed transition was left behind"))]

    (t/testing "claim"
      (let [job-id (jobs/submit cfg {::jobs/name   :echo
                                     ::jobs/params (make-params)})
            before (get-job-columns job-id)]
        (with-failing-event #(t/is (thrown-with-msg? Exception #"event insert failed" (claim cfg))))
        (unchanged job-id before)
        (t/is (= [] (get-kinds job-id)))
        (t/is (= job-id (:id (claim cfg))))))

    (t/testing "retry-job"
      (let [[cfg job-id] (mk-running (replayable cfg))
            before       (get-job-columns job-id)]
        (with-failing-event
          #(t/is (thrown? Exception
                          (jobs/retry-job cfg job-id 1 (ct/in-past {:minutes 1})
                                          test-error :backoff))))
        (unchanged job-id before)
        (t/is (= ["start"] (get-kinds job-id)))))

    (t/testing "progress failure propagates and rolls back lease renewal"
      (let [[cfg job-id] (mk-running cfg)
            before       (get-job-columns job-id)]
        (with-failing-event
          #(t/is (thrown-with-msg? Exception #"event insert failed"
                                   (report-progress cfg job-id :progress {:stage :work}))))
        (unchanged job-id before)
        (t/is (= ["start"] (get-kinds job-id)))))

    (t/testing "complete"
      (let [[cfg job-id] (mk-running cfg)
            before       (get-job-columns job-id)]
        (with-failing-event
          #(t/is (thrown? Exception
                          (jobs/complete cfg :job-id job-id :result {:v 1}))))
        (unchanged job-id before)
        (t/is (= ["start"] (get-kinds job-id)))))

    (t/testing "fail"
      (let [[cfg job-id] (mk-running cfg)
            before       (get-job-columns job-id)]
        (with-failing-event #(t/is (thrown? Exception (jobs/fail cfg job-id test-error))))
        (unchanged job-id before)
        (t/is (= ["start"] (get-kinds job-id)))))

    (t/testing "cancel"
      (let [job-id (jobs/submit cfg {::jobs/name   :echo
                                     ::jobs/params (make-params)})
            before (get-job-columns job-id)]
        (with-failing-event #(t/is (thrown? Exception (jobs/cancel cfg job-id))))
        (unchanged job-id before)
        (t/is (= [] (get-kinds job-id)))))

    (t/testing "a resource a failed completion associated is undone with it"
      (let [[cfg job-id] (mk-running cfg)
            resource-id  (uuid/next)]
        (th/db-insert! :storage-object {:id resource-id :backend "test"})
        (with-failing-event
          #(t/is (thrown? Exception
                          (jobs/complete cfg :job-id job-id :result {:v 1}
                                         :resource-id resource-id))))
        (let [row (jobs/get-job cfg job-id)]
          (t/is (nil? (:resource-id row)))
          (t/is (= "running" (:status row))))))))

(t/deftest insert-event-requires-a-transaction
  ;; The event insert is only valid inside the transaction that owns the
  ;; job row: outside one the assert fires instead of writing. Like every
  ;; assert-based guard, this only holds with the backend asserts flag.
  (t/is (true? *assert*)
        "run the suite with PENPOT_FLAGS=\"enable-backend-asserts\"")
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (t/testing "a pool cfg with no transaction raises"
      (t/is (thrown? AssertionError
                     (@#'jobs/insert-event cfg job-id "progress" {:stage :half}))))
    (t/testing "a bare connection with no transaction raises too"
      (db/run! cfg (fn [conn-cfg]
                     (t/is (thrown? AssertionError
                                    (@#'jobs/insert-event conn-cfg job-id "progress"
                                                          {:stage :half}))))))))

(t/deftest complete-associates-a-resource-id-once
  (let [cfg         (make-cfg (get-job-defs))
        resource-id (uuid/next)]
    (th/db-insert! :storage-object {:id resource-id :backend "test"})

    (t/testing "a job without resource gets one at completion"
      (let [[cfg job-id] (mk-running cfg)]
        (t/is (= 1 (jobs/complete cfg :job-id job-id
                                  :result {:v 1}
                                  :resource-id resource-id)))
        (t/is (= resource-id (:resource-id (jobs/get-job cfg job-id))))))

    (t/testing "completing without a resource leaves the column untouched"
      (let [[cfg job-id] (mk-running cfg)]
        (t/is (= 1 (jobs/complete cfg :job-id job-id :result {:v 1})))
        (t/is (nil? (:resource-id (jobs/get-job cfg job-id))))))

    (t/testing "a job that already has a resource refuses a second one"
      (let [[cfg job-id] (mk-running cfg)]
        ;; a job that already carries a resource, as submit left it
        (th/db-update! :job {:resource-id resource-id} {:id job-id})
        (t/is (thrown-with-msg? Exception #"already has a resource"
                                (jobs/complete cfg
                                               :job-id job-id
                                               :result {:v 1}
                                               :resource-id (uuid/next))))
        (t/testing "and the job is still running"
          (t/is (= "running" (:status (jobs/get-job cfg job-id)))))))

    (t/testing "a resource that is not a uuid is rejected before any write"
      (let [[cfg job-id] (mk-running cfg)]
        (t/is (thrown-with-msg? Exception #"must be a uuid"
                                (jobs/complete cfg
                                               :job-id job-id
                                               :result {:v 1}
                                               :resource-id "nope")))
        (t/is (= "running" (:status (jobs/get-job cfg job-id))))))))

(t/deftest job-error-schema-is-shared-and-validated
  (t/testing "type and code are keywords so they decode back from JSON"
    (t/is (= {:type :internal :code :orphan :hint "gone"}
             (jobs/check-job-error {:type :internal :code :orphan :hint "gone"}))))

  (t/testing "a missing key is rejected"
    (t/is (thrown? Exception (jobs/check-job-error {:type :internal :code :orphan})))
    (t/is (thrown? Exception (jobs/check-job-error {:type :internal
                                                    :code    "orphan"
                                                    :hint    "gone"}))))

  (t/testing "extra details are allowed"
    (t/is (= {:type :internal :code :orphan :hint "gone" :attempt 3}
             (jobs/check-job-error {:type    :internal
                                    :code    :orphan
                                    :hint    "gone"
                                    :attempt 3}))))

  (t/testing "fail validates before writing"
    (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
      (t/is (thrown? Exception (jobs/fail cfg job-id {:code :orphan})))
      (t/is (= "running" (:status (jobs/get-job cfg job-id))))
      (t/is (= ["start"] (get-kinds job-id)))))

  (t/testing "historical orphan errors still decode"
    (let [historical-error {:type :internal :code :orphan :hint "job expired"}]
      (t/is (= historical-error (jobs/decode-job-error (db/json historical-error)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; CONTENTION
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; The safety of the writers rests on two things: a conditional UPDATE
;; that only the first caller can win, and a row lock the loser waits
;; on. Both are only meaningful when two callers arrive at once, so the
;; tests below put real threads in front of them.

(t/deftest the-first-terminal-transition-wins
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (t/testing "a completion and a failure of the same job, at the same time"
      (let [[completed failed] (race #(jobs/complete cfg :job-id job-id :result {:v 1})
                                     #(jobs/fail cfg job-id test-error))]
        (t/is (= #{0 1} (set [completed failed]))
              "one transition is applied and the other affects no row"))

      (t/testing "and the durable history agrees with the row that won"
        (let [kinds    (get-kinds job-id)
              outcomes (get-outcomes job-id)
              row      (jobs/get-job cfg job-id)]
          (t/is (= ["start" "end"] kinds)
                "exactly one end event, written by whoever won")
          (t/is (= 1 (count outcomes)))
          (t/is (= (first outcomes) (:status row))
                "the stored outcome is the status of the row"))))))

(t/deftest the-first-claim-wins
  (let [cfg    (make-cfg (get-job-defs))
        job-id (jobs/submit cfg {::jobs/name   :echo
                                 ::jobs/params (make-params)})]
    (t/testing "two workers ask for the same queue at the same time"
      (let [[a b] (race #(claim cfg) #(claim cfg))]
        (t/is (= [job-id] (into [] (keep :id) [a b])))
        (t/is (= "running" (:status (jobs/get-job cfg job-id))))
        (t/is (= ["start"] (get-kinds job-id))
              "a job is started once however many workers ask for it")))))

(t/deftest a-report-never-lands-on-a-terminal-job
  (let [[cfg job-id] (mk-running (make-cfg (get-job-defs)))]
    (t/testing "a progress report and a completion of the same job, at once"
      (let [report              #(report-progress cfg job-id :progress {:stage :work})
            [outcome completed] (race report #(jobs/complete cfg :job-id job-id :result {:v 1}))]
        (t/is (contains? #{0 2} outcome))
        (t/is (= 1 completed) "the completion always wins, it owns the row")
        (t/testing "the report either lost the race or was stored before the end"
          (let [kinds (get-kinds job-id)]
            (t/is (= "start" (first kinds)))
            (t/is (= "end" (last kinds))
                  "the end is always the last event, so no report came after it")
            (t/is (<= 2 (count kinds) 3)
                  "at most the one report that made it in before the end"))))
      (t/testing "a job that ended is not resurrected by a late report"
        (let [before (get-kinds job-id)]
          (t/is (zero? (report-progress cfg job-id :progress {:stage :work})))
          (t/is (= before (get-kinds job-id)) "the late report stored nothing"))))))

(t/deftest progress-event-reaches-the-cfg-of-its-own-callback
  "The event helper needs the msgbus and the metrics from the cfg, and it
  must find them on the map that `db/tx-run!` hands to the callback: the
  writers pass the whole cfg, not a rebuilt one. A cfg missing either
  dependency cannot produce a published event, so the publication is
  what proves the cfg arrived intact."
  (let [cfg              (make-cfg (get-job-defs))
        profile-id       (:id (th/create-profile* 1))
        messages         (atom [])
        [job-cfg job-id] (mk-running (assoc cfg ::mbus/msgbus (fake-msgbus messages))
                                     {::jobs/profile-id profile-id})]
    (reset! messages [])
    (t/is (pos? (report-progress job-cfg job-id :progress {:stage :work})))
    (t/testing "the event was stored"
      (t/is (= [{:stage :work}] (get-progresss job-id))))
    (t/testing "and the msgbus on that cfg was reachable from the callback"
      (t/is (= 1 (count @messages)))
      (t/is (= "progress" (:kind (:message (first @messages))))))))
