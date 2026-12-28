;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-maintenance-queues-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   java.sql.SQLException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset))

(def ^:private tenant "maintenance-migration-test")

(defn- insert-job
  [name queue options]
  (:id (th/db-insert! :job (merge {:tenant tenant :name name :queue queue
                                   :delivery-mode "postgres" :label ""}
                                  options))))

(defn- migrate
  []
  (db/tx-run! th/*system*
              (fn [cfg]
                ((mg/resource "app/migrations/sql/0178-consolidate-maintenance-job-queues.sql")
                 (::db/conn cfg)))))

(defn- rename-queues
  []
  (db/tx-run! th/*system*
              (fn [cfg]
                ((mg/resource "app/migrations/sql/0180-rename-postgres-job-queues.sql")
                 (::db/conn cfg)))))

(defn- get-queue
  [id]
  (:queue (th/db-get :job {:id id})))

(defn- get-job-and-history
  [id]
  {:job (:data (th/db-exec-one! ["SELECT (to_jsonb(job) - 'queue')::text AS data FROM job WHERE id = ?" id]))
   :events (th/db-exec! ["SELECT id, kind, created_at, payload::text FROM job_event WHERE job_id = ? ORDER BY id" id])})

(defn- claim
  [queue]
  (:id (jobs/claim th/*system* {:tenant tenant :queue queue})))

(t/deftest pending-maintenance-moves-without-changing-job-identity-or-eligibility
  (let [purge   (insert-job "purge-file" "postgres/purge"
                            {:status "retry" :attempt-no 1 :retry-num 1 :max-retries 2
                             :priority 250 :label "file:fixture" :exclusive true :replay-safe true
                             :params (db/json {:legacy true})
                             :scheduled-at (ct/in-past "1h") :start-before (ct/in-future "1h")})
        project (insert-job "project-modified" "postgres/project-modified"
                            {:exclusive true :label "project-modified" :scheduled-at (ct/in-future "1h")})
        demo    (insert-job "demo-purge" "postgres/default" {:scheduled-at (ct/in-past "1h")})
        file-gc (insert-job "file-gc" "postgres/default" {:scheduled-at (ct/in-future "1h")})
        offload (insert-job "offload-file-data" "postgres/default" {:scheduled-at (ct/in-future "1h")})
        ids     [purge project demo file-gc offload]]
    (th/db-insert! :job-event {:job-id purge :kind "start"})
    (th/db-insert! :job-event {:job-id purge :kind "retry"})
    (let [before (mapv get-job-and-history ids)]
      (migrate)
      (t/is (= before (mapv get-job-and-history ids)))
      (t/is (every? #(= "postgres/cron" (get-queue %)) ids))
      (rename-queues)
      (t/is (= before (mapv get-job-and-history ids)))
      (t/is (every? #(= "maintenance" (get-queue %)) ids))
      (t/is (nil? (claim :purge)))
      (t/is (nil? (claim :project-modified)))
      (t/is (nil? (claim :default)))
      (t/is (= purge (claim :cron)))
      (t/is (= demo (claim :cron)))
      (t/is (nil? (claim :cron)) "future jobs cannot be claimed yet"))))

(t/deftest terminal-valkey-and-unrelated-jobs-are-not-moved
  (let [terminal (insert-job "purge-file" "postgres/purge" {:status "completed"})
        valkey   (insert-job "purge-file" "legacy:purge" {:delivery-mode nil :status "scheduled"})
        default  (insert-job "sendmail" "postgres/default" {})
        webhook  (insert-job "run-webhook" "postgres/webhooks" {})
        binfile  (insert-job "export-binfile" "postgres/binfile" {})
        restore  (insert-job "restore-deleted-team-files" "postgres/restore" {})
        exporter (insert-job "export-assets" "postgres/exporter" {})
        cron     (insert-job "jobs-gc" "postgres/cron" {})
        ids      [terminal valkey default webhook binfile restore exporter cron]
        before   (mapv #(th/db-get :job {:id %}) ids)]
    (migrate)
    (t/is (= before (mapv #(th/db-get :job {:id %}) ids)))))

(t/deftest a-running-job-blocks-the-whole-migration
  (let [ready  (insert-job "project-modified" "postgres/project-modified" {})
        active (insert-job "purge-file" "postgres/purge" {:status "running" :attempt-no 1
                                                          :attempt-token (uuid/next)
                                                          :lease-until (ct/in-future "1h")})]
    (t/is (thrown-with-msg? SQLException #"unsettled maintenance job attempt" (migrate)))
    (t/is (= "postgres/project-modified" (get-queue ready)))
    (t/is (= "postgres/purge" (get-queue active)))))

(t/deftest an-unsettled-retry-blocks-the-whole-migration
  (let [ready (insert-job "project-modified" "postgres/project-modified" {})
        retry (insert-job "purge-file" "postgres/purge" {:status "retry" :attempt-no 1
                                                         :lease-until (ct/in-past "1h")})]
    (t/is (thrown-with-msg? SQLException #"unsettled maintenance job attempt" (migrate)))
    (t/is (= "postgres/project-modified" (get-queue ready)))
    (t/is (= "postgres/purge" (get-queue retry)))))

(defn- check-collision
  [options index]
  (let [ready (insert-job "project-modified" "postgres/project-modified" {})
        old   (insert-job "purge-file" "postgres/purge" options)
        new   (insert-job "purge-file" "postgres/cron" options)]
    (t/is (thrown-with-msg? SQLException index (migrate)))
    (t/is (= "postgres/project-modified" (get-queue ready)))
    (t/is (= "postgres/purge" (get-queue old)))
    (t/is (= "postgres/cron" (get-queue new)))))

(t/deftest conflicting-exclusive-jobs-block-the-whole-migration
  (check-collision {:exclusive true :label "file:fixture"} #"job__live_exclusive__uniq"))

(t/deftest conflicting-dedupe-jobs-block-the-whole-migration
  (check-collision {:dedupe true :label "file:fixture"} #"job__new_dedupe__uniq"))

(t/deftest postgres-queue-rename-preserves-job-and-claim-identity
  (let [application (insert-job "sendmail" "postgres/default" {})
        webhooks    (insert-job "run-webhook" "postgres/webhooks" {})
        binfile     (insert-job "import-binfile" "postgres/binfile" {})
        maintenance (insert-job "jobs-gc" "postgres/cron" {:status "retry" :attempt-no 1})
        restore     (insert-job "restore-deleted-team-files" "postgres/restore" {})
        renderer    (insert-job "export-assets" "postgres/exporter" {})
        other       (insert-job "sendmail" "postgres/other" {})
        terminal    (insert-job "preview-file-purge" "postgres/cron" {:status "completed"})
        valkey      (insert-job "jobs-gc" "cron" {:delivery-mode nil :status "scheduled"})
        ids         [application webhooks binfile maintenance restore renderer other terminal valkey]]
    (th/db-insert! :job-event {:job-id maintenance :kind "start"})
    (let [before (mapv get-job-and-history ids)]
      (rename-queues)
      (t/is (= before (mapv get-job-and-history ids)))
      (t/is (= ["application" "webhook-delivery" "binfile-processing" "maintenance"
                "restore" "render-exports" "other" "postgres/cron" "cron"]
               (mapv get-queue ids)))
      (t/is (= "cron" (:queue (jobs/get-job th/*system* terminal))))
      (t/is (= application (claim :default)))
      (t/is (= webhooks (claim :webhooks)))
      (t/is (= binfile (claim :binfile)))
      (t/is (= maintenance (claim :cron)))
      (t/is (= restore (claim :restore)))
      (t/is (= renderer (claim :exporter)))
      (t/is (= other (claim :other)))
      (t/is (nil? (claim :cron))))))

(t/deftest postgres-queue-rename-rejects-a-live-attempt
  (let [ready  (insert-job "jobs-gc" "postgres/cron" {})
        active (insert-job "export-assets" "postgres/exporter"
                           {:status "running" :attempt-no 1 :attempt-token (uuid/next)
                            :lease-until (ct/in-future "1h")})]
    (t/is (thrown-with-msg? SQLException #"postgres_queue_rename_requires_settled_attempts" (rename-queues)))
    (t/is (= "postgres/cron" (get-queue ready)))
    (t/is (= "postgres/exporter" (get-queue active)))))

(t/deftest postgres-queue-rename-rejects-an-exclusive-conflict
  (let [options {:exclusive true :label "cron"}
        old     (insert-job "jobs-gc" "postgres/cron" options)
        new     (insert-job "jobs-gc" "maintenance" options)]
    (t/is (thrown-with-msg? SQLException #"job__live_exclusive__uniq" (rename-queues)))
    (t/is (= "postgres/cron" (get-queue old)))
    (t/is (= "maintenance" (get-queue new)))))
