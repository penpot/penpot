;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.file-gc
  "A maintenance task that is responsible of: purge unused file media,
  clean unused object thumbnails and remove old file thumbnails.  The
  file is eligible to be garbage collected after some period of
  inactivity (the default threshold is 72h)."
  (:require
   [app.binfile.cleaner :as bfl]
   [app.binfile.common :as bfc]
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as cfv]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.components-list :as ctkl]
   [app.common.types.file :as ctf]
   [app.common.types.shape-tree :as ctt]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as feat.fdata]
   [app.features.file-snapshots :as fsnap]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [integrant.core :as ig]))

(declare get-file)

(def ^:private sql:mark-file-media-object-deleted
  "UPDATE file_media_object
      SET deleted_at = ?
    WHERE file_id = ? AND id != ALL(?::uuid[])
   RETURNING id")

(def xf:collect-used-media
  (comp
   (map :data)
   (mapcat cfh/collect-used-media)))

(defn- collect-snapshot-liveness
  "Single snapshot scan collecting both fragment pointer ids and media
  ids referenced by unpurged snapshots. Runs once per file-gc pass and
  feeds clean-file-media! and clean-fragments!, so snapshot blobs are
  read and decoded only once instead of once per cleaner."
  [cfg file-id]
  (let [xf (comp (filter :data)
                 (map (fn [{:keys [data]}]
                        {:pointers (feat.fdata/get-used-pointer-ids data)
                         :media    (cfh/collect-used-media data)})))
        rf (completing (fn [acc {:keys [pointers media]}]
                         (-> acc
                             (update :pointers into pointers)
                             (update :media into media))))]
    (fsnap/reduce-snapshots cfg file-id xf rf {:pointers #{} :media #{}})))

(defn- clean-file-media!
  "Performs the garbage collection of file media objects."
  [{:keys [::db/conn ::timestamp] :as cfg} snap-media {:keys [id] :as file}]
  (let [used-media
        (into snap-media xf:collect-used-media [file])

        used-media
        (db/create-array conn "uuid" used-media)

        unused-media
        (->> (db/exec! conn [sql:mark-file-media-object-deleted timestamp id used-media])
             (into #{} (map :id)))]

    (jobs/heartbeat cfg)
    (doseq [media-id unused-media]
      (l/trc :obj "media-object"
             :file-id (str id)
             :id (str media-id)))

    ;; A trimmed file is a destructive action that no RPC reports: emit
    ;; it so the audit trail records it. The team id travels in props so
    ;; a consumer never joins production tables.
    (when (and (seq unused-media) cf/audit-persist?)
      (let [team-id (first (audit/get-team-ids cfg {:file-ids [id]}))]
        (audit/submit cfg {:name "file-gc"
                           :type "action"
                           :props (cond-> {:file-id id}
                                    (some? team-id) (assoc :team-id team-id))
                           :context {:triggered-by "cron-task"}})))

    file))

(def ^:private sql:mark-file-object-thumbnails-deleted
  "UPDATE file_tagged_object_thumbnail
      SET deleted_at = ?
    WHERE file_id = ? AND object_id != ALL(?::text[])
   RETURNING object_id")

(defn- clean-file-object-thumbnails!
  [{:keys [::db/conn ::timestamp] :as cfg} {:keys [data] :as file}]
  (let [file-id (:id file)
        using   (->> (vals (:pages-index data))
                     (into #{} (comp
                                (mapcat (fn [{:keys [id objects]}]
                                          (->> (ctt/get-frames objects)
                                               (map #(assoc % :page-id id)))))
                                (mapcat (fn [{:keys [id page-id]}]
                                          (list
                                           (thc/fmt-object-id file-id page-id id "frame")
                                           (thc/fmt-object-id file-id page-id id "component")))))))

        ids    (into-array String using)
        unused (->> (db/exec! conn [sql:mark-file-object-thumbnails-deleted timestamp file-id ids])
                    (into #{} (map :object-id)))]

    (jobs/heartbeat cfg)
    (doseq [object-id unused]
      (l/trc :obj "object-thumbnail"
             :file-id (str file-id)
             :id object-id))

    file))

(def ^:private sql:mark-file-thumbnails-deleted
  "UPDATE file_thumbnail
      SET deleted_at = ?
    WHERE file_id = ? AND revn < ?
   RETURNING revn")

(defn- clean-file-thumbnails!
  [{:keys [::db/conn ::timestamp] :as cfg} {:keys [id revn] :as file}]
  (let [unused (->> (db/exec! conn [sql:mark-file-thumbnails-deleted timestamp id revn])
                    (into #{} (map :revn)))]

    (jobs/heartbeat cfg)
    (doseq [revn unused]
      (l/trc :obj "thumbnail"
             :file-id (str id)
             :revn revn))

    file))

(def ^:private sql:get-files-for-library
  "SELECT f.id
     FROM file AS f
     LEFT JOIN file_library_rel AS fl ON (fl.file_id = f.id)
    WHERE fl.library_file_id = ?
      AND f.deleted_at IS null
    ORDER BY f.modified_at ASC")

(defn- get-used-components
  "Given a file and a set of components marked for deletion, return a
  filtered set of component ids that are still un use"
  [components library-id {:keys [data]}]
  (filter #(ctf/used-in? data library-id % :component) components))

(defn- clean-deleted-components!
  "Performs the garbage collection of unreferenced deleted components."
  [{:keys [::db/conn] :as cfg} {:keys [data] :as file}]
  (let [file-id (:id file)

        deleted-components
        (ctkl/deleted-components-seq data)

        file-xform
        (mapcat (partial get-used-components deleted-components file-id))

        library-xform
        (comp
         (map :id)
         (map #(bfc/get-file cfg % :realize? true :read-only? true))
         file-xform)

        used-remote
        (->> (db/plan conn [sql:get-files-for-library file-id] {:fetch-size 1})
             (transduce library-xform conj #{}))

        used-local
        (into #{} file-xform [file])

        unused
        (transduce bfc/xf-map-id disj
                   (into #{} bfc/xf-map-id deleted-components)
                   (concat used-remote used-local))

        file
        (update file :data
                (fn [data]
                  (reduce (fn [data id]
                            (l/trc :obj "component"
                                   :file-id (str file-id)
                                   :id (str id))
                            (ctkl/delete-component data id))
                          data
                          unused)))]

    file))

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

(defn- clean-media!
  [cfg {:keys [media]} file]
  (let [file (->> file
                  (clean-deleted-components! cfg)
                  (clean-file-media! cfg media)
                  (clean-file-thumbnails! cfg)
                  (clean-file-object-thumbnails! cfg))]
    (cfv/validate-file-schema! file)
    file))

(defn get-file
  [cfg {:keys [file-id revn]}]
  ;; NOTE: deliberately NOT realized: `process-file!` binds the fragment
  ;; loader and works on PointerMaps directly, so unchanged pages keep
  ;; their fragment ids (see `reattach-unchanged`). Realizing here would
  ;; force every page to be re-persisted under a new id on every pass.
  (let [file (bfc/get-file cfg file-id
                           :realize? false
                           :skip-locked? true
                           :lock-for-update? true)]

    ;; We should ensure that the scheduled file and the procesing file
    ;; has not changed since schedule, for this reason we check the
    ;; revn from props with the revn from retrieved file from database
    (when (or (nil? revn) (= revn (:revn file)))
      file)))

;; FIXME: we should skip files that does not match the revn on the
;; props and add proper schema for this task props

(defn- process-file!
  [cfg {:keys [file-id] :as props}]
  (if-let [file (get-file cfg props)]
    (if (:is-branch file)
      (do
        ;; A branch file's data payload is derived from the branch base
        ;; and the operation log; cleaning it would persist a
        ;; `file_data` row no read path consults.
        (l/wrn :hint "skip branch file cleaning"
               :file-id (str file-id))
        false)
      ;; Every fragment load goes through `with-pointers`. Each pointer
      ;; instance loads its content once (`loaded?`), and the replacement
      ;; instances `clean-file` creates already carry their content, so the
      ;; live file reads each fragment once with no separate cache. The
      ;; snapshot scan is not the same: each row decodes its own pointer
      ;; instances, so a fragment shared by N snapshots is read N times.
      ;; That repeated read is assumed on purpose; this pass is monolithic
      ;; and will be split into smaller collectors before optimizing it.
      (feat.fdata/with-pointers cfg
        (let [liveness (collect-snapshot-liveness cfg file-id)
              original (feat.fdata/original-pointers (:data file))
              file (bfl/clean-file file)
              ;; With retention on, kept revision rows can name media and
              ;; components that neither the head nor the snapshots name,
              ;; and the media cleaners do not read those rows.
              file (if (contains? cf/flags :file-change-retention)
                     file
                     (clean-media! cfg liveness file))
              file (->> file
                        (feat.fdata/reattach-unchanged original)
                        (clean-fragments! cfg (:pointers liveness)))
              file (assoc file :has-media-trimmed true)]
          (bfc/update-file! cfg file)
          true)))

    (do
      (l/dbg :hint "skip cleaning, criteria does not match" :file-id (str file-id))
      false)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HANDLER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn execute-file-gc
  "Plain job handler: clean the media/thumbnails/fdata of one file."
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
  [_ cfg]
  {::jobs/name      :file-gc
   ::jobs/schema    schema:file-gc-params
   ::jobs/handler
   (fn [_context params]
     (execute-file-gc cfg params))
   ::jobs/decoder   (sm/decoder schema:file-gc-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:file-gc-params)})
