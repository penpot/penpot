;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.job-detached-completion-test
  (:require
   [app.common.uuid :as uuid]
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

(defn- create-job [profile-id status]
  (:id (th/db-insert! :job {:id (uuid/next)
                            :name "detached-test"
                            :tenant "test"
                            :queue "default"
                            :params (db/json {:legacy true})
                            :profile-id profile-id
                            :status status})))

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
  (th/db-exec! ["SELECT kind FROM job_event WHERE job_id = ?" id]))

(defn- delete-profile [id]
  (th/db-force-delete :profile {:id id}))

(t/deftest detached-active-job-cannot-complete
  (let [profile (create-profile)
        id      (create-job profile "running")
        resource (create-resource)
        hooks   (atom [])
        config  (cfg (fn [_ job] (swap! hooks conj job)))]
    (delete-profile profile)
    (t/is (= 0 (jobs/complete config :job-id id :result {:ok true} :resource-id resource)))
    (let [job (jobs/get-job config id)]
      (t/is (= "cancelled" (:status job)))
      (t/is (nil? (:result job)))
      (t/is (nil? (:resource-id job))))
    (t/is (= ["cancelled"] (mapv :status @hooks)))
    (t/is (= 0 (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= 1 (count @hooks)))
    (t/is (= ["end"] (mapv :kind (events id))))))

(t/deftest detached-queued-job-cannot-publish-after-claim
  (let [profile (create-profile)
        id      (create-job profile "new")
        config  (cfg (fn [_ _]))]
    (delete-profile profile)
    (t/is (= 0 (jobs/complete config :job-id id :result {:ok true})))
    (let [scheduled-at (:scheduled-at (jobs/get-job config id))]
      (t/is (= 1 (jobs/claim config id scheduled-at))))
    (t/is (= 0 (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= "cancelled" (:status (jobs/get-job config id))))
    (t/is (= ["start" "end"] (mapv :kind (events id))))))

(t/deftest detached-import-completion-releases-input
  (let [profile  (create-profile)
        resource (js/put-resource th/*system* profile
                                  {:content (storage/content (.getBytes "package" "UTF-8"))
                                   :filename "package"
                                   :mtype "application/zip"})
        id       (th/create-job* :import-binfile {:profile-id profile
                                                  :resource-id (:resource-id resource)})
        emitted  (atom [])]
    (th/db-update! :job {:status "running"
                         :params (db/json {:project-id (uuid/next)
                                           :team-id (uuid/next)
                                           :name "package"
                                           :version 3})}
                   {:id id})
    (delete-profile profile)
    (with-redefs [audit/submit (fn [_ event] (swap! emitted conj event))]
      (t/is (= 0 (jobs/complete th/*system* :job-id id :result {:invalid true})))
      (t/is (= 0 (jobs/complete th/*system* :job-id id :result {:invalid true}))))
    (t/is (= 1 (count @emitted)))
    (t/is (= "cancelled" (get-in @emitted [0 :props :status])))
    (t/is (= uuid/zero (:profile-id (first @emitted))))
    (t/is (nil? (:resource-id (jobs/get-job th/*system* id))))
    (t/is (nil? (storage/get-object (storage/resolve th/*system*) (:resource-id resource))))
    (t/is (= ["end"] (mapv :kind (events id))))))

(t/deftest detached-cancellation-hook-failure-rolls-back
  (let [profile (create-profile)
        id      (create-job profile "running")
        config  (cfg (fn [tx _]
                       (db/exec-one! tx ["UPDATE job SET label = 'changed' WHERE id = ?" id])
                       (throw (ex-info "hook failed" {}))))]
    (delete-profile profile)
    (t/is (thrown? Exception (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= "running" (:status (jobs/get-job config id))))
    (t/is (not= "changed" (:label (jobs/get-job config id))))
    (t/is (empty? (events id)))))

(t/deftest detached-import-hook-failure-restores-input
  (let [profile  (create-profile)
        resource (js/put-resource th/*system* profile
                                  {:content (storage/content (.getBytes "package" "UTF-8"))
                                   :filename "package"
                                   :mtype "application/zip"})
        id       (th/create-job* :import-binfile {:profile-id profile
                                                  :resource-id (:resource-id resource)})]
    (th/db-update! :job {:status "running"
                         :params (db/json {:project-id (uuid/next)
                                           :team-id (uuid/next)
                                           :name "package"
                                           :version 3})}
                   {:id id})
    (delete-profile profile)
    (with-redefs [audit/submit (fn [_ _] (throw (ex-info "audit failed" {})))]
      (t/is (thrown? Exception (jobs/complete th/*system* :job-id id :result nil))))
    (t/is (= "running" (:status (jobs/get-job th/*system* id))))
    (t/is (= (:resource-id resource) (:resource-id (jobs/get-job th/*system* id))))
    (t/is (some? (storage/get-object (storage/resolve th/*system*) (:resource-id resource))))
    (t/is (empty? (events id)))))

(t/deftest detached-completion-does-not-lock-other-profiles
  (let [profile (create-profile)
        other   (create-profile)
        id      (create-job profile "running")
        config  (cfg (fn [_ _]))]
    (delete-profile profile)
    (db/tx-run! config
                (fn [tx]
                  (db/exec-one! tx ["SELECT id FROM profile WHERE id = ? FOR UPDATE" other])
                  (let [completion (future (jobs/complete config :job-id id :result nil))]
                    (t/is (= 0 (deref completion 10000 :timeout))))))
    (t/is (= "cancelled" (:status (jobs/get-job config id))))))

(t/deftest concurrent-cancellation-wins-over-detached-completion
  (let [profile    (create-profile)
        id         (create-job profile "running")
        entered    (promise)
        release    (promise)
        hooks      (atom [])
        config     (cfg (fn [_ job]
                          (swap! hooks conj (:status job))
                          (deliver entered true)
                          @release))]
    (delete-profile profile)
    (let [cancelled (future (jobs/cancel config id))]
      (try
        (t/is (= true (deref entered 10000 :timeout)))
        (let [completion (future (jobs/complete config :job-id id :result {:ok true}))]
          (deliver release true)
          (t/is (= 1 (deref cancelled 10000 :timeout)))
          (t/is (= 0 (deref completion 10000 :timeout))))
        (t/is (= ["cancelled"] @hooks))
        (t/is (= ["end"] (mapv :kind (events id))))
        (finally
          (deliver release true)
          (deref cancelled 10000 :timeout))))))

(t/deftest completed-before-detach-stays-completed
  (let [profile  (create-profile)
        id       (create-job profile "running")
        resource (create-resource)
        hooks    (atom [])
        config   (cfg (fn [_ job] (swap! hooks conj job)))]
    (t/is (= 1 (jobs/complete config :job-id id :result {:ok true} :resource-id resource)))
    (delete-profile profile)
    (t/is (= 0 (jobs/complete config :job-id id :result {:other true})))
    (t/is (= {:ok true} (:result (jobs/get-job config id))))
    (t/is (= resource (:resource-id (jobs/get-job config id))))
    (t/is (= 1 (count @hooks)))
    (t/is (= ["end"] (mapv :kind (events id))))))

(t/deftest internal-job-still-completes
  (let [id     (create-job nil "running")
        config (cfg (fn [_ _]))]
    (t/is (= 1 (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= {:ok true} (:result (jobs/get-job config id))))))

(t/deftest detached-job-can-still-fail-and-run-its-terminal-hook
  (let [profile (create-profile)
        id      (create-job profile "running")
        hooks   (atom [])
        config  (cfg (fn [_ job] (swap! hooks conj (:status job))))]
    (delete-profile profile)
    (t/is (= 1 (jobs/fail config id {:type :internal :code :failed :hint "failed"})))
    (t/is (= ["failed"] @hooks))
    (t/is (= ["end"] (mapv :kind (events id))))))

(t/deftest live-owner-hook-failure-rolls-back-completion
  (let [profile (create-profile)
        id      (create-job profile "running")
        config  (cfg (fn [_ _] (throw (ex-info "hook failed" {}))))]
    (t/is (thrown? Exception (jobs/complete config :job-id id :result {:ok true})))
    (t/is (= "running" (:status (jobs/get-job config id))))
    (t/is (nil? (:result (jobs/get-job config id))))
    (t/is (empty? (events id)))))

(t/deftest detached-complete-with-write-rolls-back
  (let [profile (create-profile)
        id      (create-job profile "running")
        config  (cfg (fn [_ _]))]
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
    (t/is (empty? (events id)))))

(t/deftest detach-wins-before-concurrent-completion
  (let [profile (create-profile)
        id      (create-job profile "running")
        config  (cfg (fn [_ _]))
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
        id      (create-job profile "running")
        locked  (promise)
        release (promise)
        config  (cfg (fn [_ _] (deliver locked true) @release))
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
