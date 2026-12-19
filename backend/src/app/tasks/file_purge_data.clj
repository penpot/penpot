;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.file-purge-data
  (:require
   [app.db :as db]
   [app.tasks.purge-storage :as storage]))

(defn delete-descendants
  "Delete the owned rows and touch the released storage in the caller's
   transaction. The caller must hold the file locks and authorize deletion.
   A single file uses equality so prepared queries can prune partitions."
  [{:keys [::db/conn] :as cfg} file-id-or-array]
  ;; Branches own history and can also reference it as their origin. Defer
  ;; only the ownership FK so branches can go before history and payloads.
  (db/exec-one! conn ["SET CONSTRAINTS file_change_branch_fkey DEFERRED"])
  (let [predicate   (if (uuid? file-id-or-array) " WHERE file_id = ?" " WHERE file_id = ANY(?::uuid[])")
        remove-rows (fn [execute table returning]
                      (execute conn [(str "DELETE FROM " table predicate returning) file-id-or-array]))
        _           (remove-rows db/exec-one! "file_branch" nil)
        ;; Match the metadata → payload lock order of snapshot promotion and GC.
        ;; Remove base revisions and their snapshots in the same statement.
        _           (remove-rows db/exec-one! "file_change" nil)
        _           (db/exec-one! conn ["SET CONSTRAINTS file_change_branch_fkey IMMEDIATE"])
        data-rows   (remove-rows db/exec! "file_data" " RETURNING storage_object_id")
        media-rows  (remove-rows db/exec! "file_media_object" " RETURNING media_id, thumbnail_id")
        thumb-rows  (remove-rows db/exec! "file_thumbnail" " RETURNING media_id")
        tagged-rows (remove-rows db/exec! "file_tagged_object_thumbnail" " RETURNING media_id")
        refs        (comp (mapcat (juxt :media-id :thumbnail-id :storage-object-id)) (remove nil?))
        rows        (concat data-rows media-rows thumb-rows tagged-rows)
        ids         (into #{} refs rows)]
    (storage/touch-released cfg (vec ids))))
