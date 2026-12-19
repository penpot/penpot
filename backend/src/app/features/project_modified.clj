;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.project-modified
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]))

(defn advance
  "Advance a project's timestamp without moving it backwards."
  [conn project-id modified-at]
  (db/exec-one! conn ["UPDATE project SET modified_at = GREATEST(modified_at, ?)
                        WHERE id = ?" modified-at project-id]))

(defn register
  "Coalesce a save's timestamp in the save transaction, without a project FK."
  [{:keys [::db/conn]} project-id modified-at]
  (db/exec-one! conn ["INSERT INTO project_modified_pending (project_id, modified_at, token)
                       VALUES (?, ?, ?)
                       ON CONFLICT (project_id) DO UPDATE
                         SET modified_at = GREATEST(project_modified_pending.modified_at, EXCLUDED.modified_at),
                             token = EXCLUDED.token"
                      project-id modified-at (uuid/next)]))
