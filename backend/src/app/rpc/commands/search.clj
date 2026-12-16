;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.search
  (:require
   [app.common.data.macros :as dm]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.teams :as teams]
   [app.rpc.doc :as-alias doc]
   [app.util.services :as sv]))

;; Only the projects the profile can edit. A read-only owner team row
;; denies it even when a project row grants it (see
;; `app.common.types.team/derive-role-flags`).
(def ^:private sql:search-files
  "with projects as (
     select p.*
       from project as p
      inner join team_profile_rel as tpr on (tpr.team_id = p.team_id)
      where tpr.profile_id = ?
        and p.team_id = ?
        and (p.deleted_at is null)
        and (tpr.is_admin = true or
             tpr.is_owner = true or
             tpr.can_edit = true)
        and not (tpr.is_owner is true and
                 tpr.is_admin is false and
                 tpr.can_edit is false)
      union
     select p.*
       from project as p
      inner join project_profile_rel as ppr on (ppr.project_id = p.id)
      where ppr.profile_id = ?
        and p.team_id = ?
        and (p.deleted_at is null)
        and exists (select 1
                      from team_profile_rel as tpr
                     where tpr.team_id = p.team_id
                       and tpr.profile_id = ppr.profile_id
                       and not (tpr.is_owner is true and
                                tpr.is_admin is false and
                                tpr.can_edit is false))
        and (ppr.is_admin = true or
             ppr.is_owner = true or
             ppr.can_edit = true)
   )
   select distinct
          f.id,
          f.revn,
          f.project_id,
          f.created_at,
          f.modified_at,
          f.name,
          f.is_shared,
          ft.media_id
     from file as f
     left join file_thumbnail as ft on (ft.file_id = f.id and ft.revn = f.revn)
    inner join projects as pr on (f.project_id = pr.id)
    where f.name ilike ('%' || ? || '%')
      and (f.deleted_at is null)
      and (f.is_branch is false)
    order by f.created_at asc")

(defn search-files
  [conn profile-id team-id search-term]
  (->> (db/exec! conn [sql:search-files
                       profile-id team-id
                       profile-id team-id
                       search-term])
       (mapv (fn [row]
               (if-let [media-id (:media-id row)]
                 (-> row
                     (dissoc :media-id)
                     (assoc :thumbnail-id media-id))
                 (dissoc row :media-id))))))

(def ^:private schema:search-files
  [:map {:title "search-files"}
   [:team-id ::sm/uuid]
   [:search-term {:optional true} [:string {:max 250}]]])

(sv/defmethod ::search-files
  {::doc/added "1.17"
   ::doc/module :files
   ::sm/params schema:search-files}
  [{:keys [::db/pool]} {:keys [::rpc/profile-id team-id search-term]}]
  (dm/with-open [conn (db/open pool)]
    (teams/check-read-permissions! conn profile-id team-id)
    (some->> search-term (search-files conn profile-id team-id))))
