;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.file-gc
  "Keep `:file-gc` registered but paused. Queued jobs accept a file ID
  and revision and finish without work. Only a direct call to
  `execute` runs the legacy repair described below.

  Lock the unmarked file if available, check the requested revision and
  lock its live project and team. Check owner visibility before loading
  the file with its fragment pointers intact.
  Clean the file, reuse unchanged pointers and mark fragments only if
  neither the cleaned file nor any remaining snapshot uses them.

  Save the file with `:has-media-trimmed` set and, when tiered storage is
  enabled, submit `:offload-file-data` in the same transaction. The active
  asset and history collectors do not depend on this repair pass."
  (:require
   [app.binfile.cleaner :as bfl]
   [app.binfile.common :as bfc]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as feat.fdata]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.file-snapshots :as fsnap]
   [app.features.logical-deletion :as ldel]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [integrant.core :as ig]))

(declare get-file)

(def ^:private sql:mark-deleted-data-fragments
  "UPDATE file_data
      SET deleted_at = ?
    WHERE file_id = ?
      AND id != ALL(?::uuid[])
      AND type = 'fragment'
      AND deleted_at IS NULL
   RETURNING id")

(def ^:private xf:collect-pointers
  (comp (map :data)
        (mapcat feat.fdata/get-used-pointer-ids)))

(defn- clean-fragments!
  "Mark fragment rows referenced neither by the current main file data
  nor by any unpurged snapshot. The file arrives unrealized (see
  `get-file`), so `main-used` holds its stored fragment ids; combined
  with `reattach-unchanged`, unchanged pages keep their ids and are
  never marked. Runs inside the caller transaction, which already
  holds FOR UPDATE on the file row."
  [{:keys [::db/conn ::timestamp] :as cfg} snap-pointers {:keys [id] :as file}]
  (let [main-used (into #{} xf:collect-pointers [file])
        used      (into main-used snap-pointers)
        unused (->> (db/exec! conn [sql:mark-deleted-data-fragments timestamp id
                                    (db/create-array conn "uuid" used)])
                    (into #{} bfc/xf-map-id))]

    (jobs/heartbeat cfg)
    (doseq [id unused]
      (l/trc :obj "fragment"
             :file-id (str id)
             :id (str id)))

    file))

(def ^:private sql:lock-live-file
  "Skip busy or trashed files and check the locked revision before
  loading a potentially large repair candidate."
  "SELECT id, project_id, revn FROM file
    WHERE id = ? AND deleted_at IS NULL
    FOR UPDATE SKIP LOCKED")

(def ^:private sql:lock-live-project
  "Freeze the team ID before locking the team. Do not wait for a move
  while holding the file lock."
  "SELECT team_id FROM project
    WHERE id = ? AND deleted_at IS NULL
    FOR SHARE NOWAIT")

(defn get-file
  "Skip busy files, stale revisions and invisible paths. Ancestor lock
  conflicts are retryable. The exclusive team lock also excludes library
  graph writers while migrations load dependencies."
  [cfg {:keys [file-id revn]}]
  ;; NOTE: deliberately NOT realized: `process-file!` binds the fragment
  ;; loader and works on PointerMaps directly, so unchanged pages keep
  ;; their fragment ids (see `reattach-unchanged`). Realizing here would
  ;; force every page to be re-persisted under a new id on every pass.
  (let [conn (::db/conn cfg)
        row  (db/exec-one! conn [sql:lock-live-file file-id])]
    (when (and row (or (nil? revn) (= revn (:revn row))))
      (when-let [{:keys [team-id]} (lifecycle/lock-rows db/exec-one! conn
                                                        [sql:lock-live-project (:project-id row)])]
        (when (and (ldel/lock-team-for-visibility-check conn team-id)
                   (not (ldel/team-hidden-by-owner-deletion? conn team-id)))
          (bfc/get-file cfg file-id
                        :realize? false
                        :skip-locked? true
                        :lock-for-update? true))))))

(defn- process-file!
  "Repair a locked file without invalidating snapshots. Collect their
  pointers before marking fragments, including those of expired snapshots
  still present in history. Return true only after writing the cleaned
  file, so a skipped candidate cannot trigger offload."
  [cfg {:keys [file-id] :as props}]
  (if-let [file (get-file cfg props)]
    ;; Every fragment load goes through `with-pointers`. Each pointer
    ;; instance loads its content once (`loaded?`), and the replacement
    ;; instances `clean-file` creates already carry their content, so
    ;; the pass reads each fragment once without a separate cache.
    (feat.fdata/with-pointers cfg file-id
      (let [snap-pointers (fsnap/reduce-snapshots cfg file-id
                                                  (comp (filter :data) xf:collect-pointers)
                                                  (completing conj) #{})
            original      (feat.fdata/original-pointers (:data file))
            file          (->> (bfl/clean-file file)
                               (feat.fdata/reattach-unchanged original)
                               (clean-fragments! cfg snap-pointers))
            file          (assoc file :has-media-trimmed true)]
        (bfc/update-file! cfg file)
        true))

    (do
      (l/dbg :hint "skip cleaning, criteria does not match" :file-id (str file-id))
      false)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HANDLER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn execute
  "Run the legacy repair directly, outside the paused job handler.
  Schedule tiered offload in the repair transaction so a rollback cannot
  leave a job for an unsaved repair. Return false for a skipped file,
  log ordinary failures and propagate interruptions."
  [cfg params]
  (try
    (-> cfg
        (assoc ::db/rollback (:rollback? params))
        (db/tx-run! (fn [{:keys [::db/conn] :as cfg}]
                      (let [cfg        (-> cfg
                                           (update ::sto/storage sto/configure conn)
                                           (assoc ::timestamp (ct/now)))
                            processed? (process-file! cfg params)]

                        (when (and processed? (contains? cf/flags :tiered-file-data-storage))
                          ;; Pass only the file id: the offload job ignores
                          ;; any other file-gc param, and forwarding the whole
                          ;; map would silently couple the two jobs.
                          (jobs/submit cfg
                                       {::jobs/name :offload-file-data
                                        ::jobs/queue :maintenance
                                        ::jobs/params {:file-id (:file-id params)}
                                        ::jobs/priority 10
                                        ::jobs/delay 1000}))
                        processed?))))
    (catch Throwable cause
      (ex/rethrow-interruption cause)
      (l/err :hint "error on cleaning file"
             :file-id (str (:file-id params))
             :cause cause))))

(def schema:file-gc-params
  [:map
   [:file-id ::sm/uuid]
   [:revn ::sm/int]])

(defmethod ig/init-key ::job-def
  [_ _]
  {::jobs/name      :file-gc
   ::jobs/schema    schema:file-gc-params
   ;; Keep the job name registered so queued jobs can finish without work.
   ::jobs/handler   (constantly nil)
   ::jobs/decoder   (sm/decoder schema:file-gc-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:file-gc-params)})
