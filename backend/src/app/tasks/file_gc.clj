;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.file-gc
  "Legacy file maintenance, paused until the separate GC jobs are integrated."
  (:require
   [app.binfile.cleaner :as bfl]
   [app.binfile.common :as bfc]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.fdata :as feat.fdata]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.file-snapshots :as fsnap]
   [app.features.library-purge :as libraries]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [integrant.core :as ig])
  (:import
   java.sql.SQLTransientException))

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

(def ^:private sql:get-live-parent-path
  "SELECT p.id AS project_id, t.id AS team_id
     FROM project AS p
     JOIN team AS t ON t.id = p.team_id
    WHERE p.id = ? AND p.deleted_at IS NULL AND t.deleted_at IS NULL")

(defn get-file
  [cfg {:keys [file-id revn]}]
  ;; NOTE: deliberately NOT realized: `process-file!` binds the fragment
  ;; loader and works on PointerMaps directly, so unchanged pages keep
  ;; their fragment ids (see `reattach-unchanged`). Realizing here would
  ;; force every page to be re-persisted under a new id on every pass.
  (let [conn (::db/conn cfg)
        row  (db/exec-one! conn ["SELECT id, project_id, revn FROM file
                                   WHERE id = ? AND deleted_at IS NULL
                                   FOR UPDATE SKIP LOCKED" file-id])]
    (when (and row (or (nil? revn) (= revn (:revn row))))
      (let [query [sql:get-live-parent-path (:project-id row)]
            path  (lifecycle/lock-rows db/exec-one! conn
                                       [(str sql:get-live-parent-path " FOR SHARE OF p NOWAIT FOR UPDATE OF t NOWAIT")
                                        (:project-id row)])]
        (when path
          (when-not (= path (db/exec-one! conn query))
            (throw (SQLTransientException. "Resource hierarchy changed while locking")))
          (deletion-model/lock-team-visibility conn (:team-id path))
          (when-not (deletion-model/profile-root-hidden-team? conn (:team-id path))
            (libraries/lock-team-graph conn (:team-id path))
            (bfc/get-file cfg file-id
                          :realize? false
                          :skip-locked? true
                          :lock-for-update? true)))))))

;; FIXME: we should skip files that does not match the revn on the
;; props and add proper schema for this task props

(defn- process-file!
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

(defn execute-file-gc
  "Run the legacy background repair and fragment cleanup for one file."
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
                                        ::jobs/queue :cron
                                        ::jobs/params {:file-id (:file-id params)}
                                        ::jobs/priority 10
                                        ::jobs/delay 1000}))
                        processed?))))
    (catch Throwable cause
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
