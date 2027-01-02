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
   [app.jobs :as jobs]
   [app.main :as main]
   [app.util.cron :as ucron]
   [app.worker.cron :as cron]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [integrant.core :as ig])
  (:import
   java.time.Duration
   java.time.LocalDate
   org.apache.logging.log4j.core.util.CronExpression))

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

(t/deftest cron-cannot-enable-replay-or-replace-an-exclusive-policy
  (let [cfg   (make-cfg)
        entry {:id :session-gc :job :session-gc :replay-safe true}
        id    (cron/submit-cron-job cfg entry)]
    (t/is (false? (:replay-safe (get-job cfg id))))
    (t/is (nil? (cron/submit-cron-job (assoc-in cfg [::jobs/defs :session-gc ::jobs/replay-safe] true) entry)))
    (t/is (false? (:replay-safe (get-job cfg id))))))

(defn- get-cron-entries
  []
  [{:id :session-gc-no-props
    :job :session-gc
    :cron "0 0 * * *"}
   {:id :jobs-gc-with-props
    :job :jobs-gc
    :cron "0 0 * * *"
    :props {:min-age 3600000}}])

(defn- get-sweep-times
  [entries job expression first-minute]
  (let [matches (filter #(or (= job (:job %)) (= job (:id %))) entries)
        entry   (first matches)
        cron    (:cron entry)
        zone    (.toZoneId (.getTimeZone ^CronExpression cron))
        date    (LocalDate/of 2025 1 15)
        start   (.toInstant (.atStartOfDay date zone))
        times   (take 9 (ucron/get-next cron (.minusSeconds start 1)))]
    (t/is (= 1 (count matches)))
    (t/is (= job (:job entry) (or (:id entry) (:job entry))))
    (t/is (= expression (str cron)))
    (t/is (= (.plusSeconds start 86400) (.toInstant (.atStartOfDay (.plusDays date 1) zone))))
    (t/is (= (map #(.plusSeconds start (* 60 (+ first-minute (* 180 %)))) (range 9))
             times)
          (name job))
    times))

(t/deftest purge-sweeps-are-staggered-across-midnight
  (let [entries  (main/worker-cron-entries)
        files    (get-sweep-times entries :purge-file-scheduler "0 25 */3 * * ?" 25)
        projects (get-sweep-times entries :purge-project-scheduler "0 0 1/3 * * ?" 60)
        teams    (get-sweep-times entries :purge-team-scheduler "0 35 1/3 * * ?" 95)
        profiles (get-sweep-times entries :purge-profile-scheduler "0 10 2/3 * * ?" 130)
        fonts    (get-sweep-times entries :purge-team-font-scheduler "0 45 2/3 * * ?" 165)
        day      (sort (mapcat #(take 8 %) [files projects teams profiles fonts]))
        gaps     (map #(Duration/between %1 %2) day (concat (rest day) [(last files)]))]
    (t/is (= 40 (count day)))
    (t/is (= (map #(Duration/ofMinutes %) (take 40 (cycle [35 35 35 35 40]))) gaps))))

(defn- get-cron-entry
  [job]
  (let [entry (first (filter #(= job (:job %)) (main/worker-cron-entries)))]
    (assoc entry :id (name (or (:id entry) (:job entry))))))

(defn- check-exclusive-sweep
  [job]
  (let [cfg   (make-cfg)
        entry (get-cron-entry job)
        scope {:tenant (cf/get :tenant) :queue :maintenance}]
    ;; Keep the first connection checked out after its insert commits so
    ;; another backend must use a different connection for the next tick.
    (with-open [conn (db/open cfg)]
      (let [id      (cron/submit-cron-job (assoc cfg ::db/conn conn) entry)
            row     (get-job cfg id)
            attempt (jobs/claim cfg scope)
            token   (:attempt-token attempt)]
        (t/is (uuid? id))
        (t/is (= [true false (:id entry)] ((juxt :exclusive :dedupe :label) row)))
        (t/is (= id (:id attempt)))
        (t/is (uuid? token))
        (t/is (nil? (cron/submit-cron-job cfg entry)))
        (t/is (= [[id "running" token]]
                 (mapv (juxt :id :status :attempt-token)
                       (th/db-query :job {:name (name job)}))))
        (t/is (= 1 (jobs/complete cfg :job-id id :attempt-token token :result {:admitted 0})))
        (let [next-id (cron/submit-cron-job cfg entry)]
          (t/is (uuid? next-id))
          (t/is (not= id next-id)))))))

(t/deftest file-sweep-excludes-another-running-sweep
  (check-exclusive-sweep :purge-file-scheduler))

(t/deftest project-sweep-excludes-another-running-sweep
  (check-exclusive-sweep :purge-project-scheduler))

(t/deftest team-sweep-excludes-another-running-sweep
  (check-exclusive-sweep :purge-team-scheduler))

(t/deftest profile-sweep-excludes-another-running-sweep
  (check-exclusive-sweep :purge-profile-scheduler))

(t/deftest team-font-sweep-excludes-another-running-sweep
  (check-exclusive-sweep :purge-team-font-scheduler))

(t/deftest cron-entry-cannot-switch-to-dedupe
  (let [cfg   (make-cfg)
        entry (get-cron-entry :session-gc)
        id    (cron/submit-cron-job cfg entry)]
    (t/is (uuid? id))
    (t/is (nil? (cron/submit-cron-job cfg (assoc entry ::jobs/dedupe true))))
    (t/is (uuid? (cron/submit-cron-job cfg (assoc entry :id "another-session-gc"))))))

(defn- check-pending-sweep
  [status]
  (let [cfg   (make-cfg)
        entry (get-cron-entry :purge-file-scheduler)
        id    (cron/submit-cron-job cfg entry)]
    (t/is (uuid? id))
    (th/db-update! :job {:status status} {:id id})
    (t/is (nil? (cron/submit-cron-job cfg entry)))
    (t/is (= [[id status]] (mapv (juxt :id :status) (th/db-query :job {:name "purge-file-scheduler"}))))))

(t/deftest cron-excludes-scheduled
  (check-pending-sweep "scheduled"))

(t/deftest cron-excludes-new
  (check-pending-sweep "new"))

(t/deftest cron-excludes-retry
  (check-pending-sweep "retry"))

(t/deftest cron-component-init-registers-and-schedules-entries
  (let [defs    (get th/*system* :app.jobs/defs)
        entries [{:id   :test-cron-init
                  :job :session-gc
                  :cron (ucron/cron "0 0 0 * * ?")}]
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
        (t/is (= "maintenance" (:queue row)))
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

(t/deftest cron-cannot-redirect-an-exclusive-job
  (let [cfg   (make-cfg)
        entry (get-cron-entry :storage-gc-pending)
        id    (cron/submit-cron-job cfg (assoc entry :queue :application))]
    (t/is (uuid? id))
    (t/is (= ["maintenance" "storage-pending-gc"]
             ((juxt :queue :label) (get-job cfg id))))
    (t/is (nil? (cron/submit-cron-job cfg entry)))))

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

(t/deftest cron-job-created-on-maintenance-queue-with-null-profile-id
  (let [cfg     (make-cfg)
        entries (get-cron-entries)
        entry   (first entries)]

    (let [job-id (cron/submit-cron-job cfg entry)
          row    (get-job cfg job-id)]

      ;; the queue column is bare; the tenant lives in its own column
      (t/is (= "maintenance" (:queue row)))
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
                         :queue        "maintenance"
                         :label        "session-gc-shared-db"
                         :delivery-mode "postgres"
                         :exclusive    true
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
                         :queue        "application"
                         :label        "session-gc-other-queue"
                         :delivery-mode "postgres"
                         :exclusive    true
                         :status       "running"
                         :params       (db/json {})
                         :scheduled-at (ct/now)
                         :created-at   (ct/now)
                         :modified-at  (ct/now)})

    (.join ^Thread (#'cron/execute-cron-task cfg entry))

    (t/testing "the tick still submits its own job on the maintenance queue"
      (t/is (= 1 (count-jobs cfg :name "session-gc"
                             :queue "maintenance"
                             :label "session-gc-other-queue"))))
    (t/testing "and the row on the other queue is untouched"
      (t/is (= "running" (:status (th/db-get :job {:name  "session-gc"
                                                   :queue "application"
                                                   :label "session-gc-other-queue"})))))))

(t/deftest cron-submit-skips-when-active-instance-on-maintenance-queue
  (let [cfg   (make-cfg)
        entry (first (get-cron-entries))]

    (let [job-id (cron/submit-cron-job cfg entry)]
      (t/is (some? job-id))

      (t/testing "a second submit while the first is live returns nil"
        (t/is (nil? (cron/submit-cron-job cfg entry))))

      (t/testing "no second row was inserted"
        (t/is (= 1 (count-jobs cfg :name "session-gc"
                               :queue "maintenance"
                               :label "session-gc-no-props")))))))
