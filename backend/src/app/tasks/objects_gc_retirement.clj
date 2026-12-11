;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.objects-gc-retirement
  "Retire objects-gc before any new worker can claim it. All old producers
   and in-flight executions must have stopped across the shared database
   before this component starts."
  (:require
   [app.common.schema :as sm]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.metrics :as mtx]
   [app.msgbus :as mbus]
   [app.worker :as-alias wrk]
   [integrant.core :as ig]))

(def ^:private retired-job-name "objects-gc")

(def ^:private sql:get-active-scans
  "SELECT id FROM job
    WHERE name = ? AND tenant = ?
      AND (status IN ('new', 'retry') OR status = 'scheduled' OR status = 'running')
    ORDER BY id
    LIMIT 100")

(defn- remove-cron-entry
  [pool]
  ;; The entry is global, and the history FK does not cascade on delete.
  (db/tx-run! pool
              (fn [{:keys [::db/conn]}]
                (db/delete! conn :scheduled-task-history {:task-id retired-job-name})
                (db/delete! conn :scheduled-task {:id retired-job-name}))))

(defn- cancel-scans
  [{:keys [::db/pool ::wrk/tenant] :as cfg}]
  ;; Cancellation rechecks the status and commits its own event. If startup
  ;; stops mid-batch, the next startup finds only the rows that are still active.
  (loop []
    (when-let [rows (seq (db/exec! pool [sql:get-active-scans retired-job-name tenant]))]
      (doseq [{:keys [id]} rows]
        (jobs/cancel cfg id))
      (recur))))

(def ^:private schema:params
  [:map
   [::wrk/tenant ::sm/text]
   ::db/pool
   ::jobs/defs
   ::mtx/metrics
   ::mbus/msgbus])

(defmethod ig/assert-key ::retirement
  [_ cfg]
  (assert (sm/check schema:params cfg)))

(defmethod ig/init-key ::retirement
  [_ {:keys [::db/pool] :as cfg}]
  (when-not (db/read-only? pool)
    (remove-cron-entry pool)
    (cancel-scans cfg)))
