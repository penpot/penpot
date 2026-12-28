;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.job-detached-completion-test
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.storage :as js]
   [app.loggers.audit :as audit]
   [app.msgbus :as mbus]
   [app.storage :as storage]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-profile []
  (:id (th/db-insert! :profile {:id (uuid/next)
                                :email (str (uuid/next) "@example.test")
                                :password "test"})))

(defn- create-job
  ([profile-id]
   (create-job profile-id {}))
  ([profile-id options]
   (:id (th/db-insert! :job (merge {:id (uuid/next)
                                    :name "detached-test"
                                    :tenant (cf/get :tenant)
                                    :queue "postgres/default"
                                    :delivery-mode "postgres"
                                    :params (db/json {:legacy true})
                                    :profile-id profile-id}
                                   options)))))

(defn- claim
  [cfg id]
  (let [row (th/claim-job cfg id)]
    (t/is (= id (:id row)))
    (assoc cfg ::jobs/attempt-token (:attempt-token row))))

(defn- create-resource []
  (:id (th/db-insert! :storage-object {:id (uuid/next) :backend "test"})))

(defn- cfg [hook]
  (assoc th/*system*
         ::mbus/msgbus (reify mbus/IMsgBus
                         (-sub [_ _ _] nil)
                         (-pub [_ _ _] nil)
                         (-purge [_ _] nil))
         ::jobs/defs {:detached-test {::jobs/decoder identity
                                      ::jobs/on-terminal hook}}))

(defn- events [id]
  (mapv :kind (th/db-exec! ["SELECT kind FROM job_event WHERE job_id = ? ORDER BY id" id])))

(defn- delete-profile [id]
  (th/db-force-delete :profile {:id id}))

(t/deftest detached-active-job-cannot-complete
  (let [profile  (create-profile)
        id       (create-job profile)
        resource (create-resource)
        hooks    (atom [])
        config   (claim (cfg (fn [_ job] (swap! hooks conj job))) id)]
    (delete-profile profile)
    (t/is (= 0 (jobs/complete config :job-id id :result {:ok true}
                              :resource-id resource
                              :resource-validator (fn [& _]
                                                    (throw (AssertionError. "detached job cannot adopt a resource"))))))
    (let [job (jobs/get-job config id)]
      (t/is (= "cancelled" (:status job)))
      (t/is (nil? (:result job)))
      (t/is (nil? (:resource-id job))))
    (t/is (= ["cancelled"] (mapv :status @hooks)))
    (t/is (= 0 (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= 1 (count @hooks)))
    (t/is (= ["start" "end"] (events id)))))

(t/deftest detached-queued-job-cannot-publish-after-claim
  (let [profile (create-profile)
        id      (create-job profile)
        config  (cfg (fn [_ _]))]
    (delete-profile profile)
    (t/is (= 0 (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= "new" (:status (jobs/get-job config id))))
    (t/is (= 0 (jobs/complete (claim config id) :job-id id :result {:ok true})))
    (t/is (= "cancelled" (:status (jobs/get-job config id))))
    (t/is (= ["start" "end"] (events id)))))

(t/deftest wrong-token-cannot-cancel-a-detached-job-through-completion
  (let [profile (create-profile)
        id      (create-job profile)
        config  (claim (cfg (fn [_ _])) id)]
    (delete-profile profile)
    (t/is (= 0 (jobs/complete config :job-id id :attempt-token (uuid/random) :result {:ok true})))
    (t/is (= "running" (:status (jobs/get-job config id))))
    (t/is (= ["start"] (events id)))))

(t/deftest expired-token-cannot-cancel-a-detached-job-through-completion
  (let [profile (create-profile)
        id      (create-job profile)
        config  (claim (cfg (fn [_ _])) id)]
    (delete-profile profile)
    (th/db-exec! ["UPDATE job SET lease_until = clock_timestamp() - interval '1 second' WHERE id = ?" id])
    (t/is (= 0 (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= "running" (:status (jobs/get-job config id))))
    (t/is (= ["start"] (events id)))))

(defn- create-import
  [profile]
  (let [resource (js/put-resource th/*system* profile
                                  {:content (storage/content (.getBytes "package" "UTF-8"))
                                   :filename "package"
                                   :mtype "application/zip"})
        id       (create-job profile {:name "import-binfile"
                                      :resource-id (:resource-id resource)
                                      :params (db/json {:project-id (uuid/next)
                                                        :team-id (uuid/next)
                                                        :name "package"
                                                        :version 3})})]
    [id (:resource-id resource)]))

(t/deftest detached-import-completion-releases-input
  (let [profile          (create-profile)
        [id resource-id] (create-import profile)
        config           (claim th/*system* id)
        emitted          (atom [])]
    (delete-profile profile)
    (with-redefs [audit/submit (fn [_ event] (swap! emitted conj event))]
      (t/is (= 0 (jobs/complete config :job-id id :result {:invalid true})))
      (t/is (= 0 (jobs/complete config :job-id id :result {:invalid true}))))
    (t/is (= 1 (count @emitted)))
    (t/is (= "cancelled" (get-in @emitted [0 :props :status])))
    (t/is (= uuid/zero (:profile-id (first @emitted))))
    (t/is (nil? (:resource-id (jobs/get-job config id))))
    (t/is (nil? (storage/get-object (storage/resolve config) resource-id)))
    (t/is (= ["start" "end"] (events id)))))

(t/deftest detached-cancellation-hook-failure-rolls-back
  (let [profile (create-profile)
        id      (create-job profile)
        config  (claim (cfg (fn [tx _]
                              (db/exec-one! tx ["UPDATE job SET label = 'changed' WHERE id = ?" id])
                              (throw (ex-info "hook failed" {}))))
                       id)]
    (delete-profile profile)
    (t/is (thrown? Exception (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= "running" (:status (jobs/get-job config id))))
    (t/is (not= "changed" (:label (jobs/get-job config id))))
    (t/is (= ["start"] (events id)))))

(t/deftest detached-import-hook-failure-restores-input
  (let [profile          (create-profile)
        [id resource-id] (create-import profile)
        config           (claim th/*system* id)]
    (delete-profile profile)
    (with-redefs [audit/submit (fn [_ _] (throw (ex-info "audit failed" {})))]
      (t/is (thrown? Exception (jobs/complete config :job-id id :result nil))))
    (t/is (= "running" (:status (jobs/get-job config id))))
    (t/is (= resource-id (:resource-id (jobs/get-job config id))))
    (t/is (some? (storage/get-object (storage/resolve config) resource-id)))
    (t/is (= ["start"] (events id)))))

(t/deftest terminal-input-cleanup-does-not-release-an-active-import-resource
  (let [profile          (create-profile)
        [id resource-id] (create-import profile)
        config           (claim th/*system* id)]
    (delete-profile profile)
    (db/tx-run! config js/release-terminal-input {:id id :resource-id resource-id})
    (t/is (= resource-id (:resource-id (jobs/get-job config id))))
    (t/is (some? (storage/get-object (storage/resolve config) resource-id)))))

(t/deftest detached-completion-does-not-lock-other-profiles
  (let [profile (create-profile)
        other   (create-profile)
        id      (create-job profile)
        config  (claim (cfg (fn [_ _])) id)]
    (delete-profile profile)
    (db/tx-run! config
                (fn [tx]
                  (db/exec-one! tx ["SELECT id FROM profile WHERE id = ? FOR UPDATE" other])
                  (let [completion (future (jobs/complete config :job-id id :result nil))]
                    (t/is (= 0 (deref completion 10000 :timeout))))))
    (t/is (= "cancelled" (:status (jobs/get-job config id))))))

(t/deftest concurrent-cancellation-wins-over-detached-completion
  (let [profile    (create-profile)
        id         (create-job profile)
        entered    (promise)
        release    (promise)
        hooks      (atom [])
        config     (claim (cfg (fn [_ job]
                                 (swap! hooks conj (:status job))
                                 (deliver entered true)
                                 @release))
                          id)]
    (delete-profile profile)
    (let [cancelled (future (jobs/cancel config id))]
      (try
        (t/is (= true (deref entered 10000 :timeout)))
        (let [completion (future (jobs/complete config :job-id id :result {:ok true}))]
          (deliver release true)
          (t/is (= 1 (deref cancelled 10000 :timeout)))
          (t/is (= 0 (deref completion 10000 :timeout))))
        (t/is (= ["cancelled"] @hooks))
        (t/is (= ["start" "end"] (events id)))
        (finally
          (deliver release true)
          (deref cancelled 10000 :timeout))))))

(t/deftest completed-before-detach-stays-completed
  (let [profile  (create-profile)
        id       (create-job profile)
        resource (create-resource)
        hooks    (atom [])
        config   (claim (cfg (fn [_ job] (swap! hooks conj job))) id)]
    (t/is (= 1 (jobs/complete config :job-id id :result {:ok true} :resource-id resource)))
    (delete-profile profile)
    (t/is (= 0 (jobs/complete config :job-id id :result {:other true})))
    (t/is (= {:ok true} (:result (jobs/get-job config id))))
    (t/is (= resource (:resource-id (jobs/get-job config id))))
    (t/is (= 1 (count @hooks)))
    (t/is (= ["start" "end"] (events id)))))

(t/deftest internal-job-still-completes
  (let [id     (create-job nil)
        config (claim (cfg (fn [_ _])) id)]
    (t/is (= 1 (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= {:ok true} (:result (jobs/get-job config id))))))

(t/deftest detached-job-can-still-fail-and-run-its-terminal-hook
  (let [profile (create-profile)
        id      (create-job profile)
        hooks   (atom [])
        config  (claim (cfg (fn [_ job] (swap! hooks conj (:status job)))) id)]
    (delete-profile profile)
    (t/is (= 1 (jobs/fail config id {:type :internal :code :failed :hint "failed"})))
    (t/is (= ["failed"] @hooks))
    (t/is (= ["start" "end"] (events id)))))

(t/deftest live-owner-hook-failure-rolls-back-completion
  (let [profile (create-profile)
        id      (create-job profile)
        config  (claim (cfg (fn [_ _] (throw (ex-info "hook failed" {})))) id)]
    (t/is (thrown? Exception (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= "running" (:status (jobs/get-job config id))))
    (t/is (nil? (:result (jobs/get-job config id))))
    (t/is (= ["start"] (events id)))))

(t/deftest detached-complete-with-write-rolls-back
  (let [profile (create-profile)
        id      (create-job profile)
        config  (claim (cfg (fn [_ _])) id)]
    (delete-profile profile)
    (let [error (try
                  (db/tx-run! config
                              (fn [tx]
                                (db/exec-one! tx ["UPDATE job SET label = 'changed' WHERE id = ?" id])
                                (jobs/complete-with-write tx id {:ok true})))
                  nil
                  (catch Exception cause cause))]
      (t/is (= :interrupt (:type (ex-data error)))))
    (t/is (not= "changed" (:label (jobs/get-job config id))))
    (t/is (= "running" (:status (jobs/get-job config id))))
    (t/is (= ["start"] (events id)))))

(t/deftest detach-wins-before-concurrent-completion
  (let [profile (create-profile)
        id      (create-job profile)
        config  (claim (cfg (fn [_ _])) id)
        locked  (promise)
        release (promise)
        deleter (future
                  (db/tx-run! config
                              (fn [{:keys [::db/conn]}]
                                (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                                (db/delete! conn :profile {:id profile})
                                (deliver locked true)
                                @release)))]
    (try
      (t/is (= true (deref locked 10000 :timeout)))
      (let [completion (future (jobs/complete config :job-id id :result {:ok true}))]
        (deliver release true)
        (t/is (= 0 (deref completion 10000 :timeout))))
      (t/is (nil? (:result (jobs/get-job config id))))
      (finally
        (deliver release true)
        (deref deleter 10000 :timeout)))))

(t/deftest completion-wins-before-concurrent-detach
  (let [profile (create-profile)
        id      (create-job profile)
        locked  (promise)
        release (promise)
        config  (claim (cfg (fn [_ _] (deliver locked true) @release)) id)
        completion (future (jobs/complete config :job-id id :result {:ok true}))]
    (try
      (t/is (= true (deref locked 10000 :timeout)))
      (let [deleter (future (delete-profile profile))]
        (deliver release true)
        (t/is (= 1 (deref completion 10000 :timeout)))
        (deref deleter 10000 :timeout))
      (t/is (= {:ok true} (:result (jobs/get-job config id))))
      (t/is (nil? (:profile-id (jobs/get-job config id))))
      (finally
        (deliver release true)
        (deref completion 10000 :timeout)))))
