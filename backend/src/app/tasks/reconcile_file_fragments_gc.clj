;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.reconcile-file-fragments-gc
  "Recover fragment checks independently of the lifecycle of individual jobs."
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.metrics :as mtx]
   [integrant.core :as ig]))

(def ^:private batch-size 100)
(def ^:private attempt-interval (ct/duration "5m"))

(defn enabled?
  []
  (and (contains? cf/flags :feature-fdata-pointer-map)
       (contains? cf/flags :file-fragments-gc-reconciliation)))

(defn get-generation
  [cfg file-id]
  (:generation (db/exec-one! cfg ["SELECT generation FROM file_fragment_gc_pending WHERE file_id = ?"
                                  file-id])))

(defn defer
  "Keep the same signal, but do not try again before the file's inactivity deadline."
  [cfg file-id generation deadline]
  (db/exec-one! cfg ["UPDATE file_fragment_gc_pending SET next_attempt_at = greatest(next_attempt_at, ?)
                      WHERE file_id = ? AND generation = ?"
                     deadline file-id generation]))

(defn confirm
  "Clear only the signal seen by a job whose complete pass committed."
  [cfg file-id generation]
  (db/delete! cfg :file-fragment-gc-pending {:file-id file-id :generation generation}))

(def ^:private sql:get-due
  "SELECT file_id FROM file_fragment_gc_pending
    WHERE next_attempt_at <= ?
    ORDER BY next_attempt_at, file_id
    LIMIT ? FOR UPDATE SKIP LOCKED")

(def ^:private sql:job-blocks-submit
  "SELECT EXISTS (
     SELECT 1 FROM job WHERE tenant = ? AND name = 'file-fragments-gc'
       AND queue = 'default' AND label = ?
       AND ((dedupe AND status = 'new')
            OR (exclusive AND status IN ('new', 'scheduled', 'running', 'retry')))
   ) AS blocked")

(defn- submit-attempt
  [cfg file-id]
  (let [label (str file-id)]
    ;; Leave save jobs in `new` untouched. Check for a live exclusive job
    ;; without locking it: its completion may be waiting for this pending
    ;; row. All exclusive submitters for the file hold this same pending lock.
    (when-not (:blocked (db/exec-one! cfg [sql:job-blocks-submit (cf/get :tenant) label]))
      (jobs/submit cfg {::jobs/name :file-fragments-gc
                        ::jobs/params {:file-id file-id}
                        ::jobs/label label
                        ::jobs/skip-if-active true}))))

(defn- schedule-attempt
  [cfg file-id now]
  ;; Advance even if another job is active. A terminal job does not clear
  ;; this row and the next tick can try again when due.
  (db/update! cfg :file-fragment-gc-pending {:next-attempt-at (ct/plus now attempt-interval)}
              {:file-id file-id} {::db/return-keys false})
  (submit-attempt cfg file-id))

(def ^:private sql:lock-file
  "SELECT deleted_at FROM file
    WHERE id = ? AND deletion_state IS DISTINCT FROM 'purging'
      FOR SHARE NOWAIT")

(defn- has-fragments?
  [cfg file-id in-trash?]
  ;; Use a fresh statement after locking the parent. Marked fragments of
  ;; a recoverable file can be live again after a restore.
  (:present (db/exec-one! cfg ["SELECT EXISTS (
                                 SELECT 1 FROM file_data
                                  WHERE file_id = ? AND type = 'fragment'
                                    AND (? OR deleted_at IS NULL)
                               ) AS present"
                               file-id in-trash?])))

(def ^:private sql:register
  "INSERT INTO file_fragment_gc_pending (file_id, next_attempt_at)
   VALUES (?, ?)
   ON CONFLICT (file_id) DO UPDATE SET generation = EXCLUDED.generation
   RETURNING next_attempt_at <= ? AS due")

(defn register
  "Record a signal in the caller's transaction, locking the file first.
  Fail on a busy file so a cursor chunk retries instead of deadlocking
  with bulk deletion or discarding the signal.
  With `:require-fragments`, skip files with no eligible fragments. With
  `:schedule`, try a due check immediately under the same pending lock.
  Repeated signals replace the generation without resetting the delay."
  [cfg file-id & {:keys [require-fragments schedule]}]
  (db/tx-run! cfg
              (fn [cfg]
                (when-let [file (db/exec-one! cfg [sql:lock-file file-id])]
                  (when (or (not require-fragments)
                            (has-fragments? cfg file-id (some? (:deleted-at file))))
                    (let [now         (ct/now)
                          {:keys [due]} (db/exec-one! cfg [sql:register file-id now now])]
                      (when (and schedule due)
                        (schedule-attempt cfg file-id now))))))))

(defn- reconcile-batch
  [cfg]
  (db/set-tx-isolation cfg :read-committed)
  (let [now  (ct/now)
        rows (db/exec! cfg [sql:get-due now batch-size])]
    (reduce (fn [scheduled {:keys [file-id]}]
              (if (schedule-attempt cfg file-id now)
                (inc scheduled)
                scheduled))
            0 rows)))

(def ^:private schema:params [:map {:closed true}])
(def ^:private schema:result
  [:map {:closed true} [:scheduled [:int {:min 0}]]])

(defmethod ig/assert-key ::job-def
  [_ cfg]
  (assert (db/pool? (::db/pool cfg)) "expected a valid database pool")
  (assert (mtx/metrics? (::mtx/metrics cfg)) "expected a valid metrics instance"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name          :reconcile-file-fragments-gc
   ::jobs/schema        schema:params
   ::jobs/handler       (fn [_ _]
                          {:scheduled (if (enabled?)
                                        (db/tx-run! cfg reconcile-batch)
                                        0)})
   ::jobs/decoder       (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:params)
   ::jobs/result-schema schema:result})
