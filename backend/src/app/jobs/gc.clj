;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.jobs.gc
  "A maintenance cron task for the unified `job` table:

  - expiration: deletes terminal jobs with `expires_at` in the past.
  - retention: deletes internal terminal rows (is_user_job is false, status in
    completed/failed/cancelled/aborted) older than the `:jobs-retention` delay.
    The dormant legacy `task` table is cleaned by the parallel legacy
    version until the next release, which is what allows PRE and HOURLY to
    run side by side on the same database and the deploy to roll back.
    User-facing terminal rows (including those whose profile was deleted) are
    NOT swept by retention: they are governed by `expires_at` (or stay
    as ledger history).
  - legacy abandonment: closes inactive Valkey deliveries after their
    legacy timeout, without replay. A later pass purges their history.

  Older GC binaries use profile_id instead of is_user_job and can delete
  orphaned user jobs early. Replace them before allowing profile deletion
  to detach jobs; rollback to those binaries is unsafe after detachment.

  Rows carrying a `resource_id` touch their storage object (touched_at
  set in the same transaction, mirroring `sto/touch-object!`) so
  `storage-gc-touched` reclaims it: deleting the job row does not touch
  the `storage_object` (ON DELETE SET NULL only fires when the object
  row is deleted, not the job row), and gc-touched only analyzes objects
  already marked with `touched_at` — without the explicit touch the
  object would be orphaned.

  Each batch deletes and touches in its own transaction: a crash
  leaves the remaining batches for the next tick, and an object can
  never lose its referencing row without being marked for reclaim.

  `job` carries a deletion-protection trigger, so each batch disables
  it first (`SET LOCAL rules.deletion_protection TO off`): the GC is
  the intended deleter, and the guard only exists so a stray
  `DELETE FROM job` cannot drop a row without touching its object."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.metrics :as metrics]
   [integrant.core :as ig]))

(def ^:private sql:touch-objects
  "UPDATE storage_object
      SET touched_at = ?
    WHERE id = ANY(?::uuid[])")

(def ^:private gc-batch-size 1000)

(def ^:private sql:expired-job
  "expires_at < now()
     AND status IN ('completed', 'failed', 'cancelled', 'aborted')")

(def ^:private sql:delete-expired-jobs
  ;; Recheck on the target row: a claim can change its status after the
  ;; subquery selects it and before the DELETE locks it.
  (str "DELETE FROM job
         WHERE id IN (SELECT id FROM job WHERE " sql:expired-job " LIMIT ?)
           AND " sql:expired-job "
       RETURNING resource_id"))

(def ^:private sql:delete-retained-jobs
  "DELETE FROM job
     WHERE id IN (SELECT id
                    FROM job
                   WHERE status IN ('completed', 'failed', 'cancelled', 'aborted')
                     AND NOT is_user_job
                     AND modified_at < now() - ?::interval
                   LIMIT ?)
   RETURNING resource_id")

(defn- touch-resources
  [conn resource-ids]
  (if (seq resource-ids)
    (-> (db/exec-one! conn [sql:touch-objects (ct/now)
                            (db/create-array conn "uuid" resource-ids)])
        (db/get-update-count))
    0))

(defn- delete-jobs
  [cfg kind sql & params]
  (loop [deleted 0
         touched 0]
    (let [[rows touched-now]
          (db/tx-run! cfg
                      (fn [{:keys [::db/conn] :as tx-cfg}]
                        (when jobs/*job-id*
                          (jobs/protect-attempt tx-cfg jobs/*job-id*))
                        (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                        (let [rows         (db/exec! conn (conj (into [sql] params)
                                                                gc-batch-size))
                              resource-ids (into [] (keep :resource-id) rows)
                              touched      (touch-resources conn resource-ids)]
                          (db/after-commit
                           #(do
                              (metrics/record-gc-rows
                               cfg kind :deleted (count rows))
                              (metrics/record-gc-rows
                               cfg kind :touched touched)))
                          [rows touched])))
          deleted' (+ deleted (count rows))
          touched' (+ touched touched-now)]
      (if (< (count rows) gc-batch-size)
        [deleted' touched']
        (do (jobs/heartbeat cfg)
            (recur deleted' touched'))))))

(defn- close-abandoned-legacy
  [cfg tenant]
  (let [batch-size 64
        at         (:at (db/exec-one! cfg ["SELECT clock_timestamp() AS at"]))]
    (loop [after-id nil]
      (let [page (jobs/get-abandoned-legacy-page cfg tenant at after-id batch-size)]
        (doseq [{:keys [id]} page]
          (db/tx-run! cfg
                      (fn [tx-cfg]
                        (when jobs/*job-id*
                          (jobs/protect-attempt tx-cfg jobs/*job-id*))
                        (jobs/abort-abandoned-legacy tx-cfg tenant id))))
        (when (= batch-size (count page))
          (jobs/heartbeat cfg)
          (recur (:id (peek page))))))))

(declare execute-jobs-gc)

(def schema:jobs-gc-params
  "min-age: duration object, integer millis or duration string
  in-process; integer millis or duration string over the job pipeline
  (a duration object does not survive JSON encoding). The handler
  always normalizes with ct/duration."
  [:map
   [:min-age {:optional true} [:or :int :string ::ct/duration]]])

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name      :jobs-gc
   ::jobs/schema    schema:jobs-gc-params
   ::jobs/handler   (fn [_context params]
                      (execute-jobs-gc cfg params))
   ::jobs/decoder   (sm/decoder schema:jobs-gc-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:jobs-gc-params)})

(defn execute-jobs-gc
  "Plain job handler: delete expired rows (expires_at) and retained
  internal terminal rows, marking the storage resources of the deleted
  rows as touched.

  Deletes run in bounded batches of 1000 rows, each batch in its own
  transaction, with a heartbeat between batches so long sweeps neither
  spike the WAL nor outrun the job lease."
  [cfg params]
  (let [min-age
        (ct/duration (or (:min-age params)
                         (cf/get-jobs-retention)))

        expired-tpoint
        (ct/tpoint)

        [deleted-expired touched-expired]
        (delete-jobs cfg :expired sql:delete-expired-jobs)

        expired-ms
        (inst-ms (expired-tpoint))

        retained-tpoint
        (ct/tpoint)

        [deleted-retained touched-retained]
        (delete-jobs cfg :retained sql:delete-retained-jobs
                     (db/interval min-age))

        retained-ms
        (inst-ms (retained-tpoint))]

    (close-abandoned-legacy cfg (cf/get :tenant))
    (metrics/record-gc-duration cfg :expired expired-ms)
    (metrics/record-gc-duration cfg :retained retained-ms)
    (l/dbg :hint "finished"
           :deleted-expired deleted-expired
           :touched-expired touched-expired
           :deleted-retained deleted-retained
           :touched-retained touched-retained)
    {:deleted-expired    deleted-expired
     :touched-expired    touched-expired
     :deleted-retained   deleted-retained
     :touched-retained   touched-retained}))

