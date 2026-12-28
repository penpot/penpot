;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.worker-cron-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.library-purge :as libraries]
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.util.cron :as ucron]
   [app.worker.cron :as cron]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [integrant.core :as ig]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-job
  [cfg job-id]
  (db/get* cfg :job {:id job-id}))

(defn- count-jobs
  [cfg & {:keys [name tenant queue label]}]
  (let [conditions (concat
                    (when name ["name = ?"])
                    (when tenant ["tenant = ?"])
                    (when queue ["queue = ?"])
                    (when label ["label = ?"]))
        sql (str "SELECT count(*) AS n FROM job"
                 (when (seq conditions)
                   (str " WHERE " (str/join " AND " conditions))))
        params (concat
                (when name [name])
                (when tenant [tenant])
                (when queue [queue])
                (when label [label]))]
    (-> (db/exec-one! cfg (into [sql] params))
        :n)))

(defn- make-cfg
  []
  (-> th/*system*
      (assoc ::jobs/defs (get th/*system* :app.jobs/defs))
      (assoc ::db/pool (get th/*system* ::db/pool))))

(defn- get-cron-entries
  []
  [{:id :session-gc-no-props
    :job :session-gc
    :cron "0 0 * * *"}
   {:id :jobs-gc-with-props
    :job :jobs-gc
    :cron "0 0 * * *"
    :props {:min-age 3600000}}])

(t/deftest purge-schedulers-use-hourly-dedupe
  (with-redefs [libraries/file-jobs-enabled? (constantly true)
                libraries/project-jobs-enabled? (constantly true)
                libraries/team-jobs-enabled? (constantly true)
                profile-purge/jobs-enabled? (constantly true)]
    (let [entries (main/worker-cron-entries)
          names   #{:purge-file-scheduler :purge-project-scheduler
                    :purge-team-scheduler :purge-profile-scheduler}
          purge   (filter #(names (:job %)) entries)]
      (t/is (= names (set (map :job purge))))
      (t/is (= 4 (count purge)))
      (t/is (every? #(= "0 0 * * * ?" (str (:cron %))) purge))
      (t/is (every? ::jobs/dedupe purge))
      (t/is (not-any? ::jobs/dedupe (remove #(names (:job %)) entries)))
      (t/is (= "0 20 0 * * ?"
               (str (:cron (first (filter #(= :purge-team-font-variant-scheduler (:job %)) entries))))))
      (t/is (not-any? #{:file-purge-scheduler :project-purge-scheduler :team-purge-scheduler
                        :profile-purge-scheduler :font-variant-purge-scheduler :purge-continuation}
                      (map :job entries))))))

(t/deftest cron-startup-leaves-retired-purge-schedules-and-history-inert
  (let [retired #{"file-purge-scheduler" "project-purge-scheduler" "team-purge-scheduler"
                  "profile-purge-scheduler" "font-variant-purge-scheduler" "purge-continuation"}
        planned (atom #{})]
    (db/tx-run! (assoc (make-cfg) ::db/rollback true)
                (fn [cfg]
                  (doseq [id retired]
                    (db/insert! cfg :scheduled-task {:id id :cron-expr "0 * * * * ?"})
                    (db/insert! cfg :scheduled-task-history {:task-id id}))
                  (with-redefs-fn {#'cron/schedule-cron-task (fn [_ {:keys [id]}] (swap! planned conj id))}
                    (fn []
                      (with-open [^java.lang.AutoCloseable _
                                  (ig/init-key :app.worker/cron
                                               (assoc cfg :app.worker/entries (main/worker-cron-entries)))]
                        (t/is (every? @planned ["purge-file-scheduler" "purge-project-scheduler" "purge-team-scheduler"
                                                "purge-profile-scheduler" "purge-team-font-variant-scheduler"]))
                        (t/is (not-any? @planned retired))
                        (t/is (every? #(db/get* cfg :scheduled-task {:id %}) retired))
                        (t/is (every? #(db/get* cfg :scheduled-task-history {:task-id %}) retired)))))))))

(defn- assert-dedupe-allows-state
  [status]
  (let [cfg      (make-cfg)
        entry    (assoc (first (get-cron-entries)) ::jobs/dedupe true)
        first-id (cron/submit-cron-job cfg entry)]
    (t/is (some? first-id))
    (t/is (nil? (cron/submit-cron-job cfg entry)))
    (th/db-update! :job {:status status} {:id first-id})
    (t/is (some? (cron/submit-cron-job cfg entry)))
    (t/is (nil? (cron/submit-cron-job cfg entry)))))

(t/deftest dedupe-allows-overlap-with-scheduled
  (assert-dedupe-allows-state "scheduled"))

(t/deftest dedupe-allows-overlap-with-running
  (assert-dedupe-allows-state "running"))

(t/deftest dedupe-allows-overlap-with-retry
  (assert-dedupe-allows-state "retry"))

(t/deftest dedupe-does-not-exclude-existing-exclusive-job
  (let [cfg       (make-cfg)
        entry     (first (get-cron-entries))
        old-id    (cron/submit-cron-job cfg entry)
        new-id    (cron/submit-cron-job cfg (assoc entry ::jobs/dedupe true))]
    (t/is (some? old-id))
    (t/is (some? new-id))
    (t/is (not= old-id new-id))))

(defn- assert-default-excludes-state
  [status]
  (let [cfg   (make-cfg)
        entry (first (get-cron-entries))
        id    (cron/submit-cron-job cfg entry)]
    (t/is (some? id))
    (th/db-update! :job {:status status} {:id id})
    (t/is (nil? (cron/submit-cron-job cfg entry)))))

(t/deftest default-excludes-scheduled
  (assert-default-excludes-state "scheduled"))

(t/deftest default-excludes-running
  (assert-default-excludes-state "running"))

(t/deftest default-excludes-retry
  (assert-default-excludes-state "retry"))

(t/deftest cron-component-init-registers-and-schedules-entries
  (let [defs    (get th/*system* :app.jobs/defs)
        entries [{:id   :test-cron-init
                  :job :session-gc
                  :cron (ucron/cron "0 0 0 * * ?")
                  ::jobs/dedupe true}]
        inst    (ig/init-key :app.worker/cron
                             {:app.worker/entries entries
                              ::jobs/defs         defs
                              ::db/pool           th/*pool*})]
    (try
      (t/testing "init schedules futures"
        (t/is (pos? (count @inst))))
      (t/testing "scheduled_task row was upserted"
        (t/is (some? (th/db-get :scheduled-task {:id "test-cron-init"}))))
      (finally
        (ig/halt-key! :app.worker/cron inst)))))

(t/deftest cron-submits-job-with-empty-params-when-entry-has-no-props
  (let [cfg     (make-cfg)
        entries (get-cron-entries)
        entry   (first entries)]

    ;; Submit a cron job for an entry without :props
    (let [job-id (cron/submit-cron-job cfg entry)]
      ;; Job should be created
      (t/is (some? job-id))

      ;; Job should exist in DB
      (let [row (get-job cfg job-id)]
        (t/is (some? row))
        (t/is (= "session-gc" (:name row)))
        (t/is (= "postgres/cron" (:queue row)))
        (t/is (= (cf/get :tenant) (:tenant row)))
        (t/is (= "session-gc-no-props" (:label row)))
        (t/is (nil? (:profile-id row)))

        ;; Props should be empty map after decoding
        (let [props (db/decode-json-pgobject (:params row))]
          (t/is (= {} props)))))))

(t/deftest cron-submits-job-with-props-when-entry-declares-them
  (let [cfg     (make-cfg)
        entries (get-cron-entries)
        entry   (second entries)]

    ;; Submit a cron job for an entry with :props
    (let [job-id (cron/submit-cron-job cfg entry)]
      ;; Job should be created
      (t/is (some? job-id))

      ;; Job should exist in DB with the props
      (let [row (get-job cfg job-id)]
        (t/is (some? row))
        (t/is (= "jobs-gc" (:name row)))
        (t/is (= "jobs-gc-with-props" (:label row)))
        ;; Props should be decoded to the original map
        (let [props (db/decode-json-pgobject (:params row))]
          (t/is (= {:min-age 3600000} props)))))))

(t/deftest cron-tick-submits-only-when-no-active-instance
  (let [cfg   (make-cfg)
        ;; the entry keeps the canonical keyword task; only the id is a
        ;; string, as normalized by the cron component init. The cron
        ;; expression must be parsed: the tick reschedules itself in
        ;; `finally`
        entry {:id   "session-gc-no-overlap"
               :job :session-gc
               :cron (ucron/cron "0 0 0 * * ?")}]

    ;; the tick claims this row; without it the tick silently skips
    (th/db-insert! :scheduled-task {:id        "session-gc-no-overlap"
                                    :cron-expr "0 0 * * *"})

    ;; execute-cron-task runs on a plain thread; join waits for the tick
    (let [tick! (fn [] (.join ^Thread (#'cron/execute-cron-task cfg entry)))]
      ;; first tick submits exactly one job
      (tick!)
      (t/is (= 1 (count-jobs cfg :name "session-gc"
                             :label "session-gc-no-overlap")))

      ;; second tick with the first still active submits nothing
      (tick!)
      (t/is (= 1 (count-jobs cfg :name "session-gc"
                             :label "session-gc-no-overlap")))

      ;; once the first reaches terminal, the next tick submits again
      (th/db-update! :job {:status "completed"} {:label "session-gc-no-overlap"})
      (tick!)
      (t/is (= 2 (count-jobs cfg :name "session-gc"
                             :label "session-gc-no-overlap"))))))

(t/deftest storage-gc-pending-keeps-the-legacy-daily-schedule
  (let [cfg     (make-cfg)
        names   #{:storage-gc-pending :storage-pending-gc}
        entries (filterv #(or (names (:job %)) (names (:id %))) (main/worker-cron-entries))
        [entry] entries
        id      "storage-pending-gc"]
    (t/is (= 1 (count entries)))
    (t/is (= :storage-pending-gc (:id entry)))
    (t/is (= "0 0 0 * * ?" (str (:cron entry))))
    (th/db-insert! :scheduled-task {:id id :cron-expr "0 0 0 * * ?"})
    (th/db-insert! :scheduled-task-history {:task-id id})
    (try
      (with-redefs-fn {#'cron/schedule-cron-task (fn [_ _])}
        (fn []
          ;; Cron init normally normalizes the scheduler ID to a string.
          (when (:id entry)
            (.join ^Thread (#'cron/execute-cron-task cfg (update entry :id name))))))
      (t/is (= 1 (count-jobs cfg :name "storage-gc-pending" :label id)))
      (t/is (zero? (count-jobs cfg :name "storage-pending-gc")))
      (t/is (some? (th/db-get :scheduled-task-history {:task-id id})))
      (finally
        (th/db-delete! :scheduled-task-history {:task-id id})))))

(t/deftest cron-job-created-on-cron-queue-with-null-profile-id
  (let [cfg     (make-cfg)
        entries (get-cron-entries)
        entry   (first entries)]

    (let [job-id (cron/submit-cron-job cfg entry)
          row    (get-job cfg job-id)]

      ;; the queue column is bare; the tenant lives in its own column
      (t/is (= "postgres/cron" (:queue row)))
      (t/is (= (cf/get :tenant) (:tenant row)))

      ;; Verify profile_id is NULL (system job)
      (t/is (nil? (:profile-id row)))

      ;; Verify label is the entry id as string (without colon)
      (t/is (= "session-gc-no-props" (:label row))))))

(t/deftest cron-tick-is-not-blocked-by-another-tenants-active-job
  (let [cfg   (make-cfg)
        entry {:id   "session-gc-shared-db"
               :job :session-gc
               :cron (ucron/cron "0 0 0 * * ?")}]

    (th/db-insert! :scheduled-task {:id        "session-gc-shared-db"
                                    :cron-expr "0 0 * * *"})
    ;; An active job with the same name and label, owned by another
    ;; instance that shares this database. It runs in another tenant's
    ;; queue, so it is none of this instance's business.
    (th/db-insert! :job {:id           (uuid/next)
                         :name         "session-gc"
                         :tenant       "other-tenant"
                         :queue        "cron"
                         :label        "session-gc-shared-db"
                         :status       "running"
                         :params       (db/json {})
                         :scheduled-at (ct/now)
                         :created-at   (ct/now)
                         :modified-at  (ct/now)})

    (.join ^Thread (#'cron/execute-cron-task cfg entry))

    (t/testing "this tenant still submits its own job"
      (t/is (= 1 (count-jobs cfg :name "session-gc"
                             :tenant (cf/get :tenant)
                             :label "session-gc-shared-db"))))
    (t/testing "and the other tenant's row is untouched"
      (t/is (= "running" (:status (th/db-get :job {:name "session-gc"
                                                   :tenant "other-tenant"})))))))

(t/deftest cron-tick-is-not-blocked-by-active-job-on-another-queue
  (let [cfg   (make-cfg)
        entry {:id   "session-gc-other-queue"
               :job :session-gc
               :cron (ucron/cron "0 0 0 * * ?")}]

    (th/db-insert! :scheduled-task {:id        "session-gc-other-queue"
                                    :cron-expr "0 0 * * *"})
    ;; A live job with the same name, label and tenant, but sitting on
    ;; another queue. The cron no-overlap check is qualified by queue,
    ;; so it is none of this tick's business.
    (th/db-insert! :job {:id           (uuid/next)
                         :name         "session-gc"
                         :tenant       (cf/get :tenant)
                         :queue        "default"
                         :label        "session-gc-other-queue"
                         :status       "running"
                         :params       (db/json {})
                         :scheduled-at (ct/now)
                         :created-at   (ct/now)
                         :modified-at  (ct/now)})

    (.join ^Thread (#'cron/execute-cron-task cfg entry))

    (t/testing "the tick still submits its own job on the cron queue"
      (t/is (= 1 (count-jobs cfg :name "session-gc"
                             :queue "postgres/cron"
                             :label "session-gc-other-queue"))))
    (t/testing "and the row on the other queue is untouched"
      (t/is (= "running" (:status (th/db-get :job {:name  "session-gc"
                                                   :queue "default"
                                                   :label "session-gc-other-queue"})))))))

(t/deftest cron-submit-skips-when-active-instance-on-cron-queue
  (let [cfg   (make-cfg)
        entry (first (get-cron-entries))]

    (let [job-id (cron/submit-cron-job cfg entry)]
      (t/is (some? job-id))

      (t/testing "a second submit while the first is live returns nil"
        (t/is (nil? (cron/submit-cron-job cfg entry))))

      (t/testing "no second row was inserted"
        (t/is (= 1 (count-jobs cfg :name "session-gc"
                               :queue "postgres/cron"
                               :label "session-gc-no-props")))))))
