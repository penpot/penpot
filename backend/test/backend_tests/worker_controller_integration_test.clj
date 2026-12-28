;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You may obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.worker-controller-integration-test
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.metrics :as-alias mtx]
   [app.msgbus :as-alias mbus]
   [app.worker :as wrk]
   [app.worker.controller :as controller]
   [app.worker.runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [integrant.core :as ig]))

(defn- with-isolated-state
  [f]
  ;; jobs-gc deletes across tenants. Check the run-isolated fixture before
  ;; starting the system, not just before calling the handler.
  (if-let [path (th/get-isolated-test-tmp-dir)]
    (do
      (th/validate-test-tmp-dir path)
      (when-not (and (re-matches #"test-[0-9a-f]{32}" (:tenant th/config))
                     (re-matches #"postgresql://127\.0\.0\.1:[0-9]+/penpot_test"
                                 (str (:database-uri th/config))))
        (throw (ex-info "Expected private services from scripts/run-isolated" {})))
      (th/state-init f))
    (t/with-test-out
      (println "The worker controller integration tests require scripts/run-isolated."))))

(t/use-fixtures :once with-isolated-state)
(t/use-fixtures :each th/database-reset)

(def ^:private wait-ms 15000)

(defn- await-value
  [signal name]
  (let [result (deref signal wait-ms ::timeout)]
    (when (= result ::timeout)
      (throw (ex-info "Timed out waiting for the worker" {:signal name})))
    result))

(defn- on-terminal
  [signal]
  (fn [_ job]
    (db/after-commit #(deliver signal (select-keys job [:id :status :result])))))

(defn- definition
  [name handler settled]
  (let [schema [:map {:closed true}]]
    {::jobs/name name
     ::jobs/handler handler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/on-terminal (on-terminal settled)}))

(defn- get-config
  []
  (assoc (select-keys th/*system* [::db/pool ::mtx/metrics ::mbus/msgbus ::jobs/defs ::wrk/executor])
         ::wrk/tenant (cf/get :tenant)
         ::wrk/queues {:cron 1}))

(defn- with-runners
  [cfg competing f]
  (let [config (cond-> {[::primary ::wrk/runners] (assoc cfg ::runner-id :primary)}
                 competing (assoc [::competing ::wrk/runners] (assoc cfg ::runner-id :competing)))
        system (try
                 (ig/init config)
                 (catch clojure.lang.ExceptionInfo cause
                   (when-let [partial-system (:system (ex-data cause))]
                     (ig/halt! partial-system))
                   (throw cause)))]
    (try
      (f)
      (finally
        (ig/halt! system)))))

(defn- get-event-kinds
  [cfg id]
  (mapv :kind (db/exec! cfg ["SELECT kind FROM job_event WHERE job_id = ? ORDER BY id" id])))

(t/deftest jobs-gc-and-progress-reporting-share-the-cron-slot
  (let [gc-settled     (promise)
        legacy-settled (promise)
        gc-heartbeat   (promise)
        published      (promise)
        finish        (promise)
        heartbeat      jobs/heartbeat
        supervise      jobs/check-and-update-attempt
        base           (get-config)
        legacy-handler (fn [_ _]
                         (let [writes (jobs/heartbeat base :progress {:stage :work})]
                           (jobs/heartbeat base)
                           (await-value finish :release-progress-handler)
                           {:after-gc (realized? gc-settled) :writes writes}))
        cfg            (-> base
                           (assoc-in [::jobs/defs :jobs-gc ::jobs/on-terminal] (on-terminal gc-settled))
                           (assoc-in [::jobs/defs :legacy-heartbeat]
                                     (definition :legacy-heartbeat legacy-handler legacy-settled)))]
    ;; A full batch makes the real handler heartbeat between transactions.
    (db/exec-one! cfg ["INSERT INTO job (name, tenant, queue, status, expires_at)
                        SELECT 'pilot-expired', ?, 'cron', 'completed', now() - interval '1 day'
                          FROM generate_series(1, 1000)"
                       (::wrk/tenant cfg)])
    (let [gc-id     (jobs/submit cfg {::jobs/name :jobs-gc
                                      ::jobs/params {}
                                      ::jobs/queue :cron
                                      ::jobs/priority 200
                                      ::jobs/replay-safe true})
          legacy-id (jobs/submit cfg {::jobs/name :legacy-heartbeat ::jobs/queue :cron ::jobs/params {}})]
      (with-redefs [jobs/heartbeat
                    (fn [cfg & args]
                      (let [writes (apply heartbeat cfg args)]
                        (when (= gc-id jobs/*job-id*)
                          (deliver gc-heartbeat writes))
                        writes))
                    jobs/check-and-update-attempt
                    (fn [cfg job options]
                      (let [result (supervise cfg job options)]
                        (when (and (= legacy-id (:id job)) (= :progress result))
                          (deliver published true))
                        result))]
        (with-runners cfg false
          (fn []
            (try
              (t/is (= {:id gc-id :status "completed"
                        :result {:deleted-expired 1000 :touched-expired 0
                                 :deleted-retained 0 :touched-retained 0}}
                       (await-value gc-settled :gc-settled)))
              (t/is (= 0 (await-value gc-heartbeat :gc-heartbeat))
                    "The jobs-gc heartbeat is a local signal, not a durable write")
              (t/is (= 0 (:count (db/exec-one! cfg ["SELECT count(*) FROM job WHERE name = 'pilot-expired'"]))))
              (await-value published :observer-progress)
              (t/is (= ["start" "progress"] (get-event-kinds cfg legacy-id)))
              (deliver finish true)
              (t/is (= {:id legacy-id :status "completed" :result {:after-gc true :writes 0}}
                       (await-value legacy-settled :legacy-settled))
                    "The next handler uses the same slot without writing its heartbeat")
              (t/is (= ["start" "progress" "end"] (get-event-kinds cfg legacy-id)))
              (finally
                (deliver finish true)))))))))

(t/deftest competing-controllers-claim-one-postgres-row-once
  (let [settled      (promise)
        release      (promise)
        arrivals     {:primary (promise) :competing (promise)}
        claims       {:primary (promise) :competing (promise)}
        invocations  (atom [])
        claim        jobs/claim
        handler      (fn [{:keys [id]} _]
                       (swap! invocations conj id)
                       {:done true})
        cfg          (assoc-in (get-config) [::jobs/defs :claim-probe]
                               (definition :claim-probe handler settled))
        id           (jobs/submit cfg {::jobs/name :claim-probe ::jobs/queue :cron ::jobs/params {}})]
    (with-redefs [jobs/claim
                  (fn [cfg scope]
                    (let [mode (::runner-id cfg)]
                      (deliver (get arrivals mode) true)
                      (await-value release :claim-gate)
                      (let [job (claim cfg scope)]
                        (deliver (get claims mode) (:id job))
                        job)))]
      (with-runners cfg true
        (fn []
          (try
            (await-value (:primary arrivals) :primary-ready)
            (await-value (:competing arrivals) :competing-ready)
            (deliver release true)
            (t/is (= {id 1, nil 1}
                     (frequencies [(await-value (:primary claims) :primary-claim)
                                   (await-value (:competing claims) :competing-claim)])))
            (t/is (= {:id id :status "completed" :result {:done true}}
                     (await-value settled :settled)))
            (t/is (= [id] @invocations))
            (t/is (= 1 (:attempt-no (jobs/get-job cfg id))))
            (t/is (= ["start" "end"] (get-event-kinds cfg id)))
            (finally
              (deliver release true))))))))

(t/deftest purge-parent-yields-a-shared-slot-for-its-child
  (let [base         (get-config)
        occupied     (promise)
        active       (atom 0)
        blockers     (promise)
        held         (promise)
        observed     (promise)
        parent-exit  (promise)
        interrupted  (promise)
        child-done   (promise)
        parent-path  [::jobs/defs :purge-project ::jobs/handler]
        child-path   [::jobs/defs :purge-file ::jobs/handler]
        run-parent   (get-in base parent-path)
        run-child    (get-in base child-path)
        handle-event @#'controller/handle-event
        profile      (th/create-profile* 1)
        project-id   (:id (th/create-project* 1 {:profile-id (:id profile)
                                                 :team-id (:default-team-id profile)}))
        file-id      (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        blocker      (fn [_ _]
                       (when (= 3 (swap! active inc))
                         (deliver occupied true))
                       (await-value blockers :release-maintenance)
                       {})
        cfg          (-> base
                         (assoc-in [::wrk/queues :cron] 4)
                         (assoc-in [::jobs/defs :maintenance-blocker]
                                   (definition :maintenance-blocker blocker (promise)))
                         (assoc-in parent-path (fn [ctx params]
                                                 (let [result (run-parent ctx params)]
                                                   (deliver held (:id ctx))
                                                   (try
                                                     (await-value parent-exit :parent-exit)
                                                     (catch InterruptedException cause
                                                       (deliver interrupted true)
                                                       (throw cause)))
                                                   result)))
                         (assoc-in child-path (fn [ctx params]
                                                ;; The purge handler commits its own result.
                                                (let [result (run-child ctx params)]
                                                  (deliver child-done (:id ctx))
                                                  result))))]
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project-id})
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler {})))
    (dotimes [_ 3]
      (jobs/submit cfg {::jobs/name :maintenance-blocker ::jobs/queue :cron
                        ::jobs/priority 200 ::jobs/params {}}))
    (with-redefs-fn
      {#'controller/handle-event
       (fn [monitor state {:keys [type attempt] :as event}]
         (let [next-state (handle-event monitor state event)]
           (when (= :attempt-finished type)
             (deliver observed (first attempt)))
           next-state))}
      (fn []
        (with-runners
          cfg false
          (fn []
            (try
              (await-value occupied :occupied)
              (let [parent-id (await-value held :parent-yielded)
                    parent    (th/db-get :job {:id parent-id})
                    child     (th/db-get :job {:queue "postgres/cron" :name "purge-file"
                                               :label (str "file:" file-id)})]
                (t/is (= parent-id (await-value observed :parent-observed)))
                (t/is (= "retry" (:status parent)))
                (t/is (= 0 (:retry-num parent)))
                (t/is (nil? (:attempt-token parent)))
                (t/is (nil? (:lease-until parent)))
                (t/is (= "new" (:status (th/db-get :job {:id (:id child)}))))
                (deliver parent-exit true)
                (t/is (= (:id child) (await-value child-done :child-done)))
                (t/is (= {:status "completed" :result {:deleted true}}
                         (select-keys (jobs/get-job cfg (:id child)) [:status :result])))
                (t/is (not (realized? interrupted)))
                (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false}))))
              (finally
                (deliver parent-exit true)
                (deliver blockers true)))))))))
