;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.end-idle-branches
  "A maintenance task that ends the branches an apply took whole into
  their source and that nobody touched since. Such a branch holds
  nothing its source lacks, but kept, it holds on to images the source
  may stop using. It ends through `files-branch/end-branch`, as the
  `end-file-branch` command ends it, so its threads and its child
  branches move to the source and its file goes after the team's
  deletion delay. A branch with an open task is left alone: ending it
  would move the task to the source without anyone asking."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.logical-deletion :as ldel]
   [app.jobs :as jobs]
   [app.msgbus :as mbus]
   [app.rpc.commands.files-branch :as fbranch]
   [app.rpc.commands.files-task :as ftask]
   [app.rpc.commands.teams :as teams]
   [app.storage :as sto]
   [integrant.core :as ig]))

;; The open branches that an apply took whole into their source: at least
;; one apply recorded, an empty op log, and no open task. Whether the
;; team's deletion delay passed since anybody touched one is decided per
;; team, and whether it still holds nothing its source lacks is decided by
;; the end, inside its own transaction.
(def ^:private sql:get-candidates
  "SELECT fb.id,
          fb.source_file_id,
          fb.branch_file_id,
          p.team_id,
          greatest(bf.modified_at, fb.updated_at) AS touched_at
     FROM file_branch AS fb
     JOIN file AS bf ON (bf.id = fb.branch_file_id)
     JOIN project AS p ON (p.id = bf.project_id)
    WHERE fb.status = 'open'
      AND fb.deleted_at IS NULL
      AND bf.deleted_at IS NULL
      AND EXISTS (SELECT 1
                    FROM file_branch_merge AS m
                   WHERE m.file_branch_id = fb.id
                     AND m.kind = 'apply')
      AND NOT EXISTS (SELECT 1
                        FROM file_branch_change AS c
                       WHERE c.file_id = fb.branch_file_id
                         AND c.deleted_at IS NULL)
      AND NOT EXISTS (SELECT 1
                        FROM file_task AS t
                       WHERE t.file_id = fb.branch_file_id
                         AND t.deleted_at IS NULL
                         AND NOT (t.status = ANY(?)))
    ORDER BY touched_at ASC")

(def ^:private sql:get-team-owner
  "SELECT profile_id
     FROM team_profile_rel
    WHERE team_id = ?
      AND is_owner IS TRUE
    LIMIT 1")

(defn- get-candidates
  [{:keys [::db/conn]}]
  (let [closed (db/create-array conn "text" (vec ftask/closed-statuses))]
    (db/exec! conn [sql:get-candidates closed])))

(defn- team-owner-and-delay
  "The owner of the team `team-id` and the team's deletion delay, which
  the owner's subscription decides. The end reads the team as its owner;
  its records name nobody."
  [cfg team-id]
  (when-let [owner-id (:profile-id (db/exec-one! cfg [sql:get-team-owner team-id]))]
    [owner-id (ldel/get-deletion-delay (teams/get-team cfg :profile-id owner-id :team-id team-id))]))

(defn- end-candidate
  "End the candidate `branch` when nobody touched it for its team's
  deletion delay. Returns true when it ended. A failure is logged and
  leaves the branch as it was, because its transaction rolled back."
  [cfg delays {:keys [id team-id touched-at] :as branch}]
  (when-not (contains? @delays team-id)
    (vswap! delays assoc team-id (team-owner-and-delay cfg team-id)))
  (let [[owner-id delay] (get @delays team-id)]
    (when (and (some? owner-id)
               (ct/is-before? touched-at (ct/in-past delay)))
      (try
        (let [{:keys [status]} (fbranch/end-branch cfg branch {:profile-id owner-id
                                                               :actor-id nil
                                                               :idle-only true})]
          (l/inf :hint "idle branch" :branch-id (str id) :outcome (name status))
          (= :merged status))
        (catch Throwable cause
          (l/err :hint "unable to end idle branch" :branch-id (str id) :cause cause)
          false)))))

(defn execute-end-idle-branches
  "Plain job handler: end every idle branch an apply took whole into its
  source, each in its own transaction. Returns the number it ended."
  [cfg _params]
  (let [candidates (db/run! cfg get-candidates)
        delays     (volatile! {})]
    {:processed (count (filter #(end-candidate cfg delays %) candidates))}))

(def ^:private schema:end-idle-branches-params
  [:map])

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage params)) "expected valid storage to be provided")
  (assert (some? (::mbus/msgbus params)) "expected a msgbus instance"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name      :end-idle-branches
   ::jobs/schema    schema:end-idle-branches-params
   ::jobs/handler
   (fn [_context params]
     (execute-end-idle-branches cfg params))
   ::jobs/decoder   (sm/decoder schema:end-idle-branches-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:end-idle-branches-params)})
