;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.file-purge-data
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as orders]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.library-purge :as libraries]
   [app.tasks.purge-storage :as storage])
  (:import
   (java.sql SQLTransientException)))

(def ^:private sql:file-path
  "SELECT f.deleted_at, f.project_id, p.team_id,
          p.deleted_at AS project_deleted_at, t.deleted_at AS team_deleted_at
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
     JOIN team AS t ON (t.id = p.team_id)
    WHERE f.id = ?")

(def ^:private sql:preview-path
  (str sql:file-path " AND p.deleted_at IS NULL AND t.deleted_at IS NULL"))

(def ^:private sql:lock-preview-file
  (str sql:preview-path " FOR NO KEY UPDATE OF f NOWAIT FOR SHARE OF p, t NOWAIT"))

(def ^:private sql:lock-purge-file
  (str sql:file-path " FOR UPDATE OF f NOWAIT FOR SHARE OF p, t NOWAIT"))

(defn get-locked-target
  "Revalidate the deadline and generation of the locked file or its
   authorizing ancestor. Preview only accepts independent file orders."
  [conn {:keys [file-id generation project-id team-id]} mode]
  (let [lock-sql (case mode :preview sql:lock-preview-file :purge sql:lock-purge-file)
        read-sql (case mode :preview sql:preview-path :purge sql:file-path)]
    (when-let [{:keys [deleted-at] :as path} (lifecycle/lock-rows db/exec-one! conn [lock-sql file-id])]
      (when-not (= path (db/exec-one! conn [read-sql file-id]))
        (throw (SQLTransientException. "File path changed while locking")))
      (let [team    (when (= mode :purge) (libraries/get-due-team-order conn path))
            project (when (and (= mode :purge) (nil? team)) (libraries/get-due-project-order conn path))]
        (cond
          team-id
          (when (and (= team-id (:team-id path))
                     (= project-id (:project-id path))
                     (= generation (:generation team))
                     (:propagated-at team))
            path)

          project-id
          (when (and (= project-id (:project-id path))
                     (= generation (:generation project))
                     (:propagated-at project))
            path)

          (and (nil? team) (nil? project) deleted-at (not (ct/is-after? deleted-at (ct/now))))
          (let [order (orders/get-deletion-order conn :file file-id)]
            (when (and (not (deletion-model/registered? conn :file file-id))
                       (libraries/independent-file-order? file-id order)
                       (= generation (:generation order))
                       (:propagated-at order))
              path)))))))

(defn delete-descendants
  "Delete the owned rows and touch the released storage in the caller's
   transaction. The caller must hold the file locks and authorize deletion.
   A single file uses equality so prepared queries can prune partitions."
  [{:keys [::db/conn] :as cfg} file-id-or-array]
  (let [predicate   (if (uuid? file-id-or-array) " WHERE file_id = ?" " WHERE file_id = ANY(?::uuid[])")
        remove-rows (fn [execute table returning]
                      (execute conn [(str "DELETE FROM " table predicate returning) file-id-or-array]))
        ;; Match the lock order of delete-object :snapshot.
        _           (remove-rows db/exec-one! "file_change" nil)
        data-rows   (remove-rows db/exec! "file_data" " RETURNING storage_object_id")
        media-rows  (remove-rows db/exec! "file_media_object" " RETURNING media_id, thumbnail_id")
        thumb-rows  (remove-rows db/exec! "file_thumbnail" " RETURNING media_id")
        tagged-rows (remove-rows db/exec! "file_tagged_object_thumbnail" " RETURNING media_id")
        refs        (comp (mapcat (juxt :media-id :thumbnail-id :storage-object-id)) (remove nil?))
        rows        (concat data-rows media-rows thumb-rows tagged-rows)
        ids         (into #{} refs rows)]
    (storage/touch-released cfg (vec ids))))
