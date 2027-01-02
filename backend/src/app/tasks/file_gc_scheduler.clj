;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.file-gc-scheduler
  "Keep the legacy `:file-gc-scheduler` job paused. Cron does not submit
  it, and its registered handler lets queued runs finish without scanning
  files or creating more jobs.

  A direct call to `execute` still runs the old scan.
  Use `:min-age` or the configured file clean delay to select unmarked
  files last modified before the cutoff with `has_media_trimmed` false.
  Skip locked files and submit a delayed `:file-gc` job with each file ID
  and revision in the scan transaction. The count measures submissions,
  not repairs: the registered `:file-gc` handler is also paused."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [integrant.core :as ig]))

(def ^:private
  sql:get-candidates
  "SELECT f.id,
          f.revn,
          f.modified_at
     FROM file AS f
    WHERE f.has_media_trimmed IS false
      AND f.modified_at < ?
      AND f.deleted_at IS NULL
    ORDER BY f.modified_at DESC
      FOR UPDATE OF f
     SKIP LOCKED")

(defn- schedule-files
  "Submit work for idle files still awaiting cleanup. Skip locked files
  rather than waiting on an edit and record the observed revision so the
  repair can reject work made stale by a later edit. Count submissions,
  not files the worker eventually processes."
  [{:keys [::db/conn] :as cfg} threshold]
  (let [total (reduce (fn [total {:keys [id modified-at revn]}]
                        (let [params {:file-id id :revn revn}]
                          (l/trc :hint "schedule"
                                 :file-id (str id)
                                 :revn revn
                                 :modified-at (ct/format-inst modified-at))
                          (jobs/submit cfg
                                       {::jobs/name :file-gc
                                        ::jobs/queue :maintenance
                                        ::jobs/params params
                                        ::jobs/priority 10
                                        ::jobs/delay 10000})
                          (jobs/heartbeat cfg)
                          (inc total)))
                      0
                      (db/plan conn [sql:get-candidates threshold] {:fetch-size 10}))]
    {:processed total}))

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool"))

(defmethod ig/expand-key ::job-def
  [k v]
  {k (assoc v ::min-age (cf/get-file-clean-delay))})

(def schema:file-gc-scheduler-params
  "min-age: int millis or text over the job pipeline, duration object
  in-process (repl runs)."
  [:map
   [:min-age {:optional true} [:or :int :string ::ct/duration]]])

(defmethod ig/init-key ::job-def
  [_ _]
  {::jobs/name      :file-gc-scheduler
   ::jobs/schema    schema:file-gc-scheduler-params
   ;; An already queued scheduler must not enqueue more file-gc jobs.
   ::jobs/handler   (constantly nil)
   ::jobs/decoder   (sm/decoder schema:file-gc-scheduler-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:file-gc-scheduler-params)})

(defn execute
  "Run discovery directly without enabling the registered scheduler.
  `:min-age` overrides the configured idle period for this pass only.
  Selection and submission share a transaction so a rollback-only run
  can report the count without leaving queued work."
  [cfg params]
  (let [threshold (-> (ct/duration (or (:min-age params) (::min-age cfg)))
                      (ct/in-past))]
    (-> cfg
        (assoc ::db/rollback (:rollback? params))
        (db/tx-run! schedule-files threshold))))
