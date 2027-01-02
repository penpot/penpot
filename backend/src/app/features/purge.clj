;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.purge
  "Define the closed parameter maps shared by purge producers and workers.
  The target and expected path IDs sit at the top level. The nested
  `:deletion-source` names the object whose deadline triggered the work
  with just its `:type` and `:id`.

  For example, a file due in its own right needs only its file ID and a
  matching file source. A team purge passes the team and project IDs down
  to the file job and keeps the original team source. These checks reject
  inconsistent paths without reading the database. `get-locked-authorization`
  checks whether that path and deadline still permit deletion.

  It locks the target and its current ancestors without waiting,
  rereads joined paths and checks the IDs supplied by the producer.
  The source must be due now, but a descendant need not have its own
  deletion mark. A restore followed by another deletion on the same path
  counts as the current deletion, not a separate order.

  For a profile source, lock the profile and team memberships too. The
  profile must still be the only owner, regardless of other members or
  team deadlines. Return nil for an ineligible target;
  lock conflicts and changes during locking raise transient errors.
  The worker keeps the READ COMMITTED transaction open for its remaining
  profile checks and writes.

  `unlink-default-project` and `unlink-default-team` protect other
  profiles' defaults before the final delete. Only the sole member and
  owner can clear their default project in their default team. The
  default team comes last, once its projects and the profile's default
  project reference are gone."
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.jobs :as jobs]
   [app.rpc.notifications :as ntf])
  (:import
   java.sql.Connection
   java.sql.SQLTransientException))

;; Schemas and path validation

(def schema:deletion-source
  [:map {:closed true}
   [:type [:enum :profile :team :project :file :font-variant]]
   [:id ::sm/uuid]])

(def ^:private valid-source? (sm/validator schema:deletion-source))

(defn valid-deletion-path?
  "Check a decoded deletion source against a target type and its payload path.
  This checks payload consistency only, not database membership or authority."
  [target {:keys [profile-id team-id project-id file-id font-variant-id deletion-source]}]
  (let [{source-type :type source-id :id} deletion-source]
    (and (valid-source? deletion-source)
         (case target
           :profile (and (= source-type :profile) (= source-id profile-id))
           :team (case source-type
                   :profile true
                   :team (= source-id team-id)
                   false)
           :project (case source-type
                      :profile (some? team-id)
                      :team (= source-id team-id)
                      :project (and (= source-id project-id) (nil? team-id))
                      false)
           :file (case source-type
                   :profile (and (some? team-id) (some? project-id))
                   :team (and (= source-id team-id) (some? project-id))
                   :project (and (= source-id project-id) (nil? team-id))
                   :file (and (= source-id file-id) (nil? project-id) (nil? team-id))
                   false)
           :font-variant (case source-type
                           :profile true
                           :team (= source-id team-id)
                           :font-variant (= source-id font-variant-id)
                           false)
           false))))

(defn- params-schema
  "Combine the target's allowed fields with the source-specific path
  rules. An optional ancestor ID can be required for one source and
  forbidden for another, which a field type alone cannot express."
  [target fields]
  [:and
   (into [:map {:closed true}] (conj fields [:deletion-source schema:deletion-source]))
   [:fn (fn [params] (valid-deletion-path? target params))]])

(def schema:profile-params
  (params-schema :profile [[:profile-id ::sm/uuid]]))

(def schema:team-params
  (params-schema :team [[:team-id ::sm/uuid]]))

(def schema:project-params
  (params-schema :project [[:project-id ::sm/uuid]
                           [:team-id {:optional true} ::sm/uuid]]))

(def schema:file-params
  (params-schema :file [[:file-id ::sm/uuid]
                        [:project-id {:optional true} ::sm/uuid]
                        [:team-id {:optional true} ::sm/uuid]]))

(def schema:font-variant-params
  (params-schema :font-variant [[:team-id ::sm/uuid]
                                [:font-variant-id ::sm/uuid]]))

;; Authorization

(def ^:private sql:lock-profile
  "Keep the source deadline stable through deletion. Retry a busy profile
  instead of treating it as missing."
  "SELECT id AS profile_id, deleted_at <= now() AS profile_due
     FROM profile WHERE id = ? FOR UPDATE NOWAIT")

(def ^:private sql:lock-team
  "Serialize the deadline check with restore and prevent new memberships
  while deciding whether the team can disappear."
  "SELECT id AS team_id, deleted_at <= now() AS team_due
     FROM team WHERE id = ? FOR UPDATE NOWAIT")

(def ^:private sql:get-project-path
  "Compare the current team and both deadlines after locking to detect a
  project move during the join."
  "SELECT p.id AS project_id, p.team_id,
          p.deleted_at <= now() AS project_due, t.deleted_at <= now() AS team_due
     FROM project p JOIN team t ON t.id = p.team_id
    WHERE p.id = ?")

(def ^:private sql:lock-project-path
  "Exclude project moves and team restores through deletion. Do not wait
  on a competing lock order."
  (str sql:get-project-path " FOR UPDATE OF p, t NOWAIT"))

(def ^:private sql:get-file-path
  "Recheck both parent IDs and all deadlines in one fresh snapshot. A
  move at either level can invalidate the original path."
  "SELECT f.id AS file_id, f.project_id, p.team_id, f.deleted_at <= now() AS file_due,
          p.deleted_at <= now() AS project_due, t.deleted_at <= now() AS team_due
     FROM file f
     JOIN project p ON p.id = f.project_id
     JOIN team t ON t.id = p.team_id
    WHERE f.id = ?")

(def ^:private sql:lock-file-path
  "Keep the file and both ancestors stable through cleanup. Retry
  contention rather than skipping a required ancestor."
  (str sql:get-file-path " FOR UPDATE OF f, p, t NOWAIT"))

(def ^:private sql:get-font-variant-path
  "Distinguish independent expiry from team expiry and verify the team
  association again after locking."
  "SELECT f.id AS font_variant_id, f.team_id,
          f.deleted_at <= now() AS font_variant_due, t.deleted_at <= now() AS team_due
     FROM team_font_variant f JOIN team t ON t.id = f.team_id
    WHERE f.id = ?")

(def ^:private sql:lock-font-variant-path
  "Exclude variant changes and team restore together. A busy team must
  defer the decision, not hide the variant."
  (str sql:get-font-variant-path " FOR UPDATE OF f, t NOWAIT"))

(defn- get-locked-joined-path
  "A join can observe a move while acquiring the locks. Compare a fresh
  read and retry rather than authorize a mixture of old and new rows."
  [conn id lock-sql read-sql]
  (when-let [path (lifecycle/lock-rows db/exec-one! conn [lock-sql id])]
    (when-not (= path (db/exec-one! conn [read-sql id]))
      (throw (SQLTransientException. "Purge path changed while locking")))
    path))

(defn- get-locked-profile
  [conn profile-id]
  (lifecycle/lock-rows db/exec-one! conn [sql:lock-profile profile-id]))

(defn- get-locked-path
  "A lookup by primary key locks the only row it reads. Only joined paths
  need a fresh snapshot after locking."
  [conn target {:keys [profile-id team-id project-id file-id font-variant-id]}]
  (case target
    :profile (get-locked-profile conn profile-id)
    :team (lifecycle/lock-rows db/exec-one! conn [sql:lock-team team-id])
    :project (get-locked-joined-path conn project-id sql:lock-project-path sql:get-project-path)
    :file (get-locked-joined-path conn file-id sql:lock-file-path sql:get-file-path)
    :font-variant (get-locked-joined-path conn font-variant-id sql:lock-font-variant-path sql:get-font-variant-path)))

(def ^:private sql:lock-team-members
  "Freeze existing roles while the team lock blocks new memberships. A
  busy member must trigger a retry, not a false sole-owner decision."
  "SELECT profile_id, is_owner FROM team_profile_rel
    WHERE team_id = ? ORDER BY profile_id FOR SHARE NOWAIT")

(defn- profile-team-authorized?
  "Only a change of ownership can invalidate the profile's team claim."
  [conn {:keys [team-id]} profile-id]
  ;; The exclusive team lock also conflicts with the FK key-share lock needed
  ;; to insert a new membership. Lock existing memberships before checking them.
  (let [members (lifecycle/lock-rows db/exec! conn
                                     [sql:lock-team-members team-id])
        owners  (into [] (comp (filter :is-owner) (map :profile-id)) members)]
    (= [profile-id] owners)))

(def ^:private sql:get-transaction-isolation
  "Authorization needs a fresh snapshot after locking joined rows. Reject
  transactions that would reuse an earlier snapshot."
  "SHOW transaction_isolation")

(defn get-locked-authorization
  "Return the current locked path, or nil when ineligible.
   The caller owns a READ COMMITTED transaction and must keep it open through
   its write. Other isolation levels and autocommit raise a structured error.
   A source identifies an object, not a particular deletion. A restore followed
   by another deletion on the same path can therefore qualify again."
  [^Connection conn target {{source-type :type source-id :id} :deletion-source :as params}]
  (when (or (.getAutoCommit conn)
            (not= "read committed" (:transaction-isolation
                                    (db/exec-one! conn [sql:get-transaction-isolation]))))
    (ex/raise :type :internal
              :code :purge-authorization-invalid-transaction
              :hint "purge authorization requires a READ COMMITTED transaction"))
  (when (valid-deletion-path? target params)
    (when-let [path (get-locked-path conn target params)]
      (let [profile (when (and (= source-type :profile) (not= target :profile))
                      (get-locked-profile conn source-id))
            due     (case source-type
                      :profile (if (= target :profile) (:profile-due path) (:profile-due profile))
                      :team (:team-due path)
                      :project (:project-due path)
                      :file (:file-due path)
                      :font-variant (:font-variant-due path))]
        (when (and due
                   (or (nil? (:team-id params)) (= (:team-id params) (:team-id path)))
                   (or (nil? (:project-id params)) (= (:project-id params) (:project-id path)))
                   (or (not= source-type :profile)
                       (= target :profile)
                       (profile-team-authorized? conn path source-id)))
          path)))))

(def ^:private sql:get-profile-defaults
  "Read both references under the source lock. A default project must
  belong to the same default team before unlinking."
  "SELECT default_team_id, default_project_id FROM profile WHERE id = ?")

(def ^:private sql:lock-project-members
  "Require a complete and stable membership list to prove exclusive
  ownership. A skipped row could conceal another participant."
  "SELECT profile_id, is_owner FROM project_profile_rel
     WHERE project_id = ? ORDER BY profile_id FOR SHARE NOWAIT")

(def ^:private sql:team-has-projects
  "Even a marked or busy project prevents unlinking the default team. Job
  admissions alone cannot prove the team is empty."
  "SELECT EXISTS (SELECT 1 FROM project WHERE team_id = ?) AS present")

(def ^:private sql:other-project-default
  "Exclude only the source account. Another profile still protects this
  project even when that profile is marked for deletion."
  "SELECT EXISTS (SELECT 1 FROM profile WHERE id <> ? AND default_project_id = ?) AS referenced")

(def ^:private sql:other-team-default
  "Protect other accounts through either a direct team reference or a
  default project anywhere in the team."
  "SELECT EXISTS (SELECT 1 FROM profile WHERE id <> ? AND default_team_id = ?
     UNION ALL SELECT 1 FROM profile r JOIN project p ON p.id = r.default_project_id
     WHERE r.id <> ? AND p.team_id = ?) AS referenced")

(def ^:private sql:clear-default-project
  "Release only the verified project reference in the final delete
  transaction. The team remains protected until its own purge."
  "UPDATE profile SET default_project_id = NULL WHERE id = ?")

(def ^:private sql:clear-default-team
  "Release the verified team reference only after project cleanup. A
  failed team delete must roll this change back."
  "UPDATE profile SET default_team_id = NULL WHERE id = ?")

(def ^:private sql:lock-team-projects
  "Block new default-project foreign keys while the team lock keeps the
  project set stable. Fail on contention instead of waiting under that lock."
  "SELECT id FROM project WHERE team_id = ? ORDER BY id FOR UPDATE NOWAIT")

(defn lock-team-projects
  [conn team-id]
  (lifecycle/lock-rows db/exec! conn [sql:lock-team-projects team-id]))

(defn other-team-default?
  "Check direct and project defaults without taking additional locks."
  [conn profile-id team-id]
  (:referenced (db/exec-one! conn [sql:other-team-default profile-id team-id profile-id team-id])))

(defn get-profile-defaults
  "Read the source profile's defaults after locking it during authorization."
  [conn profile-id]
  (db/exec-one! conn [sql:get-profile-defaults profile-id]))

(defn default-project-authorized?
  "A default pointer alone does not prove exclusive ownership. Require the
  default team and sole owner membership before removing a default project
  or any of its files. Keep membership locks through the delete."
  [conn profile-id team-id project-id {:keys [default-project-id default-team-id]}]
  (or (not= default-project-id project-id)
      (let [members (lifecycle/lock-rows db/exec! conn [sql:lock-project-members project-id])]
        (and (= default-team-id team-id)
             (= 1 (count members))
             (= profile-id (:profile-id (first members)))
             (:is-owner (first members))))))

(defn- get-locked-profile-defaults
  "Read defaults only after the supplied profile matches the source and
  the purge still qualifies under the target, profile and membership locks."
  [conn target {{source-type :type source-id :id} :deletion-source :keys [profile-id] :as params}]
  (when (and (= :profile source-type)
             (= profile-id source-id)
             (get-locked-authorization conn target params))
    (get-profile-defaults conn profile-id)))

(defn unlink-default-project
  "Allow a final project delete only if no other profile defaults to it.
  To unlink its own default, the profile must be the project's sole member
  and owner and the project must belong to its default team. Return true
  even for an allowed nondefault project, nil if blocked. Keep the same
  READ COMMITTED transaction open through DELETE."
  [conn {:keys [profile-id team-id project-id] :as params}]
  (when-let [defaults (get-locked-profile-defaults conn :project params)]
    (let [valid     (default-project-authorized? conn profile-id team-id project-id defaults)
          other-ref (:referenced (db/exec-one! conn [sql:other-project-default profile-id project-id]))]
      (when (and valid (not other-ref))
        (when (= project-id (:default-project-id defaults))
          (db/exec-one! conn [sql:clear-default-project profile-id]))
        true))))

(defn unlink-default-team
  "Allow a final team delete only after its projects are gone and no other
  profile defaults to the team or its projects. Unlink the profile's own
  default team only after its default project reference is gone. Return
  true even for an allowed nondefault team, nil if blocked. Keep the same
  READ COMMITTED transaction open through DELETE."
  [conn {:keys [profile-id team-id] :as params}]
  (when-let [{:keys [default-project-id default-team-id]} (get-locked-profile-defaults conn :team params)]
    (let [default?  (= default-team-id team-id)
          valid     (and (or (not default?) (nil? default-project-id))
                         (not (:present (db/exec-one! conn [sql:team-has-projects team-id]))))
          other-ref (other-team-default? conn profile-id team-id)]
      (when (and valid (not other-ref))
        (when default?
          (db/exec-one! conn [sql:clear-default-team profile-id]))
        true))))

;; Scheduling

(defn submit-job
  "Return the new job ID or nil if another purge already covers the target.
  Key exclusivity by object type and ID, not by source: a parent and a
  scheduler must not start competing deletes or replace each other's path."
  [cfg object id params]
  (jobs/submit cfg {::jobs/name (case object
                                  :file :purge-file
                                  :team :purge-team
                                  :project :purge-project
                                  :profile :purge-profile
                                  :team-font-variant :purge-team-font)
                    ::jobs/queue :maintenance
                    ::jobs/label (str (name object) ":" id)
                    ::jobs/skip-if-active true
                    ::jobs/max-retries 1
                    ::jobs/params params}))

(def ^:private transaction-options
  {::db/lock-timeout (ct/duration "3s")
   ::db/statement-timeout (ct/duration "30s")})

(defn- submit-candidates
  "Count successful admissions, not rows read. `submit` must extract what
  it needs before the cursor advances and return nil for a skipped job."
  [cfg query submit]
  ;; Even a long run of already queued targets counts as scan progress.
  (reduce (fn [total row]
            (jobs/heartbeat cfg)
            (if (submit row)
              (inc total)
              total))
          0
          (db/plan cfg query)))

(def ^:private sql:get-cutoff
  "Sample database time once per pass so later batches do not admit
  objects that expired mid-scan."
  "SELECT clock_timestamp() AS cutoff")

(defn schedule-candidates
  "Give `get-query` one database cutoff for the whole pass. Stream and
  submit in one transaction, then check the scheduler attempt if supplied.
  Taking the job lock only at the end lets the controller renew the lease
  during a long scan without allowing a stale attempt to commit admissions."
  [cfg job-id get-query submit]
  (db/tx-run! (merge cfg transaction-options)
              (fn [cfg]
                (let [cutoff   (:cutoff (db/exec-one! cfg [sql:get-cutoff]))
                      admitted (submit-candidates cfg (get-query cutoff) #(submit cfg %))]
                  (when job-id
                    (jobs/protect-attempt cfg job-id))
                  {:admitted admitted}))))

(def ^:private sql:get-expired-files
  "Discover independent file roots even when their parents remain
  restorable. Workers recheck the path under lock."
  "SELECT id FROM file WHERE deleted_at <= ? ORDER BY id")

(def ^:private sql:get-expired-projects
  "A project can expire before its team. Leave child discovery to the
  worker that locks the project."
  "SELECT id FROM project WHERE deleted_at <= ? ORDER BY id")

(def ^:private sql:get-expired-teams
  "Stream due teams without locking them or filtering on previous job
  outcomes. A worker checks profile guards."
  "SELECT id FROM team WHERE deleted_at <= ? ORDER BY id")

(def ^:private sql:get-expired-profiles
  "Rediscover marked accounts even after terminal attempts. Ownership
  checks belong to the locked worker, not the scan."
  "SELECT id FROM profile WHERE deleted_at <= ? ORDER BY id")

(defn schedule-expired-objects
  "Find objects whose own deadline has passed, irrespective of past job
  outcomes. Use the same ID for target and source so a worker can recheck
  that deadline without relying on an ancestor or a previous deletion."
  [cfg job-id object]
  (let [[sql id-key] (case object
                       :file [sql:get-expired-files :file-id]
                       :project [sql:get-expired-projects :project-id]
                       :team [sql:get-expired-teams :team-id]
                       :profile [sql:get-expired-profiles :profile-id])]
    (schedule-candidates cfg job-id #(vector sql %)
                         (fn [cfg {:keys [id]}]
                           (submit-job cfg object id
                                       {id-key id :deletion-source {:type object :id id}})))))

(defn- get-child-purge-params
  "Carry only the path fields accepted by the child's closed schema.
  Keep the deletion source: the immediate parent may have no mark of its own."
  [child parent-params child-id]
  (case child
    :file (assoc (select-keys parent-params [:project-id :team-id :deletion-source]) :file-id child-id)
    :project (assoc (select-keys parent-params [:team-id :deletion-source]) :project-id child-id)
    :team-font-variant (assoc (select-keys parent-params [:team-id :deletion-source]) :font-variant-id child-id)
    :team {:team-id child-id :deletion-source (:deletion-source parent-params)}))

(def ^:private sql:get-project-files
  "The authorized project covers all current files, including unmarked
  files and those with later deadlines."
  "SELECT c.id AS id FROM file AS c WHERE c.project_id = ? ORDER BY c.id")

(def ^:private sql:get-team-projects
  "Include default projects during discovery. Only the locked child
  worker can decide whether a reference may be cleared."
  "SELECT c.id AS id FROM project AS c WHERE c.team_id = ? ORDER BY c.id")

(def ^:private sql:get-team-fonts
  "Team authorization covers variants independently of their own expiry.
  Do not wait for project cleanup to admit them."
  "SELECT c.id AS id FROM team_font_variant AS c WHERE c.team_id = ? ORDER BY c.id")

(def ^:private sql:get-profile-teams
  "Only newly admitted active shared teams need subscription rechecks."
  "SELECT c.team_id AS id,
          t.deleted_at IS NULL AND EXISTS (
            SELECT 1 FROM team_profile_rel AS member
             WHERE member.team_id = c.team_id AND member.profile_id <> c.profile_id
          ) AS notify
     FROM team_profile_rel AS c JOIN team t ON t.id = c.team_id
    WHERE c.profile_id = ? AND c.is_owner
      AND NOT EXISTS (SELECT 1 FROM team_profile_rel AS other
                       WHERE other.team_id = c.team_id
                         AND other.profile_id <> c.profile_id
                         AND other.is_owner)
    ORDER BY c.team_id")

(defn schedule-children
  "Submit children under the caller's parent lock. Only profile-to-team
  discovery needs an ownership filter: an expired parent
  otherwise covers every child still on its path. Check child presence
  separately, since zero admissions can mean all jobs are already active."
  [cfg parent child params]
  (let [[sql parent-id] (case [parent child]
                          [:project :file] [sql:get-project-files (:project-id params)]
                          [:team :project] [sql:get-team-projects (:team-id params)]
                          [:team :team-font-variant] [sql:get-team-fonts (:team-id params)]
                          [:profile :team] [sql:get-profile-teams (:profile-id params)])]
    (when-not (valid-deletion-path? parent params)
      (throw (ex-info "Invalid child discovery request" {:parent parent :child child})))
    (let [team-ids (volatile! [])
          submit   (fn [{:keys [id] :as row}]
                     (let [shared (and (= child :team) (:notify row))
                           job-id (submit-job cfg child id (get-child-purge-params child params id))]
                       (when (and job-id shared)
                         (vswap! team-ids conj id))
                       job-id))
          admitted (submit-candidates cfg [sql parent-id] submit)]
      (ntf/notify-teams-access-changed cfg @team-ids)
      {:admitted admitted})))

;; Transaction management

(def ^:private child-wait (ct/duration "30s"))

(defn wrap-handler
  "Commit domain changes before returning control to the runner. A lost
  lease can prevent publication, not undo a deletion or child admissions."
  [cfg execute]
  (fn [_context params]
    (let [result (db/tx-run! (merge cfg transaction-options) execute params)]
      (if (= :waiting-children result)
        (jobs/reschedule child-wait :waiting-children)
        result))))
