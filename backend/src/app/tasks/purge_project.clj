;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-project
  "Remove one project selected by `:purge-project-scheduler` or passed
  down by `:purge-team`. Lock the project and team, check the current
  path against the project, team or profile source and reject conflicting
  profile defaults. A stale source or path returns `:deleted false`.

  If any file remains, submit `:purge-file` for every file with the same
  source, regardless of individual deadlines. Reschedule this job rather
  than holding a worker slot. Each attempt checks for files independently
  of how many new jobs it could submit.

  Only an empty project can go. For a profile source, verify and clear a
  matching default first. Commit the delete and audit event together. The
  runner then records the result if the attempt still owns the job."
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.features.logical-deletion :as ldel]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [integrant.core :as ig]))

(def ^:private schema:params purge/schema:project-params)

(def ^:private sql:other-path-default
  "Protect other profiles that depend on either this project or its team
  before admitting file purges."
  "SELECT EXISTS (
     SELECT 1 FROM profile WHERE id <> ?
       AND (default_project_id = ? OR default_team_id = ?)
   ) AS referenced")

(def ^:private sql:project-has-files
  "Count locked files as remaining work even if no new child job can be
  admitted."
  "SELECT EXISTS (SELECT 1 FROM file WHERE project_id = ?) AS has_files")

(defn- execute
  "Advance a project purge by one attempt. Check for any remaining file,
  including ones another worker has locked, before deciding the project
  is empty. Keep the profile's default reference intact across waits and
  clear it only in the transaction that removes the project."
  [{:keys [::db/conn] :as cfg}
   {{source-type :type source-id :id :as deletion-source} :deletion-source :keys [project-id] :as params}]
  (let [path (purge/get-locked-authorization conn :project params)]
    (if-not path
      {:deleted false}
      (do
        (when (if (= source-type :profile)
                (:referenced (db/exec-one! conn [sql:other-path-default source-id project-id (:team-id path)]))
                (ldel/purge-blocked-by-profile? conn source-type path))
          (ex/raise :type :conflict :code :project-purge-blocked
                    :hint "project deletion is waiting for its account or a lock"))
        (if (:has-files (db/exec-one! conn [sql:project-has-files project-id]))
          (do
            (purge/schedule-children cfg :project :file params)
            :waiting-children)
          (do
            (when (and (= source-type :profile)
                       (not (purge/unlink-default-project conn (assoc params :profile-id source-id))))
              (ex/raise :type :conflict :code :project-purge-blocked
                        :hint "project deletion is waiting for its account or a lock"))
            (db/disable-deletion-protection conn)
            (db/delete! conn :project {:id project-id})
            (audit/submit-hard-delete-event cfg "purge-project" :project-ids [project-id] deletion-source)
            {:deleted true}))))))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-project
   ::jobs/replay-safe true
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean]]
   ::jobs/handler (purge/wrap-handler cfg execute)})
