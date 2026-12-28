;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.profile-purge-data
  (:require
   [app.db :as db]
   [app.tasks.purge-storage :as storage]))

(defn- get-released-chunk-ids
  [conn ids]
  (when (seq ids)
    (mapv :object-id
          (db/exec! conn ["DELETE FROM upload_session_chunk WHERE session_id = ANY(?) RETURNING object_id"
                          (db/create-array conn "uuid" ids)]))))

(defn purge-upload-session
  "Reclaim one locked upload session whose own deadline has passed."
  [{:keys [::db/conn] :as cfg} id]
  (storage/touch-released cfg (get-released-chunk-ids conn [id]))
  (db/get-update-count (db/delete! conn :upload-session {:id id})))

(defn delete-profile
  "Reclaim a locked account and its sessions after verifying the handoff."
  [{:keys [::db/conn] :as cfg} {:keys [id photo-id]}]
  (let [sessions (mapv :id (db/exec! conn ["SELECT id FROM upload_session WHERE profile_id = ?
                                            ORDER BY id FOR UPDATE NOWAIT" id]))
        released (into [] (get-released-chunk-ids conn sessions))]
    (storage/touch-released cfg (cond-> released photo-id (conj photo-id)))
    (when (seq sessions)
      (db/exec-one! conn ["DELETE FROM upload_session WHERE id = ANY(?)" (db/create-array conn "uuid" sessions)]))
    (db/delete! conn :profile {:id id})
    (inc (count sessions))))
