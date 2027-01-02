;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-file
  "Permanently delete one file for the file scheduler or a project purge.

  The file need not have its own deletion date. For example, an expired
  project can authorize deletion of a file that still belongs to it. Lock
  the current path and recheck the deletion source before removing anything.
  If the file moved out of scope or the source is no longer due, report
  `{:deleted false}`. A protected account reference raises a conflict.

  Lock the team's library links, remove branches and history before their
  payloads, then remove media, thumbnails, library sync records and the file.
  Mark released storage objects for a later reference check rather than
  deleting their bytes here. The deletion, touches and any audit event
  commit together before the runner records the outcome."
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.logical-deletion :as ldel]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [integrant.core :as ig]))

(def ^:private schema:params purge/schema:file-params)

(def ^:private sql:delete-branches
  "Release branch origins before history removal. The caller must defer
  the reverse history-to-branch constraint first."
  "DELETE FROM file_branch WHERE file_id = ?")

(def ^:private sql:delete-changes
  "Remove base revisions and their source snapshots together so the
  immediate self-reference constraint still holds."
  "DELETE FROM file_change WHERE file_id = ?")

(def ^:private sql:delete-data
  "Once history no longer requires paired payloads, collect external
  references from the deleted rows for storage GC."
  "DELETE FROM file_data WHERE file_id = ? RETURNING storage_object_id")

(def ^:private sql:delete-media
  "Release both original and preview objects even when the media itself
  has no expiry mark."
  "DELETE FROM file_media_object WHERE file_id = ? RETURNING media_id, thumbnail_id")

(def ^:private sql:delete-thumbnails
  "Final file removal covers all revisions, not just expired previews.
  Return their storage references before the file disappears."
  "DELETE FROM file_thumbnail WHERE file_id = ? RETURNING media_id")

(def ^:private sql:delete-tagged-thumbnails
  "Release every tag for the file, including legacy rows that share an
  object ID but point to different media."
  "DELETE FROM file_tagged_object_thumbnail WHERE file_id = ? RETURNING media_id")

(defn- delete-file-data
  "Remove all data owned by the locked file, including history and assets
  whose own deadlines have not passed. Collect references from the deleted
  rows so each object gets one touch even when several tables refer to it."
  [{:keys [::db/conn] :as cfg} file-id]
  ;; Branches own history and can also reference it as their origin. Defer
  ;; only the ownership FK so branches can go before history and payloads.
  (db/defer-constraints conn [:file-change-branch-fkey])
  (db/exec-one! conn [sql:delete-branches file-id])
  ;; Match the metadata → payload lock order of snapshot promotion and GC.
  ;; Remove base revisions and their snapshots in the same statement.
  (db/exec-one! conn [sql:delete-changes file-id])
  (db/check-constraints conn [:file-change-branch-fkey])
  (let [data-rows   (db/exec! conn [sql:delete-data file-id])
        media-rows  (db/exec! conn [sql:delete-media file-id])
        thumb-rows  (db/exec! conn [sql:delete-thumbnails file-id])
        tagged-rows (db/exec! conn [sql:delete-tagged-thumbnails file-id])
        refs        (comp (mapcat (juxt :media-id :thumbnail-id :storage-object-id)) (remove nil?))
        rows        (concat data-rows media-rows thumb-rows tagged-rows)
        ids         (into #{} refs rows)]
    (sto/touch-released cfg (vec ids))))

(defn- delete-file
  "Remove an authorized file while the caller holds the team's library
  graph lock. A file can both consume and publish libraries, so remove
  sync records in both directions. Attribute the delete to the original
  source even when the file itself had no deletion mark."
  [{:keys [::db/conn] :as cfg} file-id deletion-source]
  (db/disable-deletion-protection conn)
  (delete-file-data cfg file-id)
  ;; Sync is not covered by the file_library_rel foreign keys.
  (db/delete! conn :file-library-sync {:file-id file-id})
  (db/delete! conn :file-library-sync {:library-file-id file-id})
  (db/delete! conn :file {:id file-id})
  (audit/submit-hard-delete-event cfg "purge-file" :file-ids [file-id] deletion-source))

(defn- execute
  "Treat an obsolete source or path as a no-op, but signal a conflict for
  a protected account reference. Outside profile purges, the source type
  determines which profile guards apply: a team purge checks team scope
  even though the target is a file."
  [{:keys [::db/conn] :as cfg}
   {{source-type :type source-id :id :as deletion-source} :deletion-source :keys [file-id] :as params}]
  (if-let [{:keys [team-id project-id] :as path}
           (purge/get-locked-authorization conn :file params)]
    (let [blocked (if (= source-type :profile)
                    (or
                     (not (purge/default-project-authorized? conn source-id team-id project-id
                                                             (purge/get-profile-defaults conn source-id)))
                     (do
                       ;; The team lock prevents path changes. Lock each project
                       ;; before checking defaults so a new FK cannot attach.
                       (purge/lock-team-projects conn team-id)
                       (purge/other-team-default? conn source-id team-id)))
                    (ldel/purge-blocked-by-profile? conn source-type path))]
      (when blocked
        (ex/raise :type :conflict
                  :code :file-purge-blocked
                  :hint "file deletion is waiting for its account or a lock"))
      (lifecycle/lock-team-library-links conn team-id)
      (delete-file cfg file-id deletion-source)
      {:deleted true})
    {:deleted false}))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-file
   ::jobs/replay-safe true
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map
                         [:deleted :boolean]]
   ::jobs/handler (purge/wrap-handler cfg execute)})
