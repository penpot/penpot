;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-queue
  (:require
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.library-purge :as libraries]
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.tasks.legacy-purge :as legacy-purge]
   [app.tasks.purge-discovery :as discovery]
   [app.tasks.purge-reason :as reason]))

(def ^:private capacity 32)

(def ^:private sql:get-occupied
  "SELECT count(*) AS total FROM (
     SELECT 1 FROM job WHERE tenant = ? AND queue = 'purge'
       AND status IN ('new', 'scheduled', 'running', 'retry')
     LIMIT ?
   ) AS live")

(defn get-free-slots
  "Hold the tenant's admission lock in the caller's transaction. Return
   nil if another transaction owns it, or zero if the queue is full."
  [conn tenant]
  ;; Use the two-key space, separate from file advisory locks.
  (when (:locked (db/exec-one! conn ["SELECT pg_try_advisory_xact_lock(736812, ?) AS locked"
                                     (int (hash tenant))]))
    (- capacity (:total (db/exec-one! conn [sql:get-occupied tenant capacity])))))

(defn- schedule-continuation
  [cfg object delay]
  (let [job (keyword (str (name object) "-purge-scheduler"))]
    (jobs/submit cfg {::jobs/name job
                      ::jobs/params {}
                      ::jobs/queue :cron
                      ::jobs/label (name job)
                      ::jobs/dedupe true
                      ::jobs/delay (ct/duration delay)})))

(defn withdraw-discovery
  "Remove a disabled scheduler's fairness turn without discarding its cursor."
  [cfg object]
  (db/exec-one! cfg ["UPDATE purge_discovery_cursor SET waiting_at = NULL, heartbeat_at = NULL
                       WHERE object_type = ?" (name object)])
  {:admitted 0})

(defn run-discovery
  "Serialize bounded admission turns. Waiting schedulers retain their place;
   a full page that admits work moves behind other waiters. Expired
   heartbeats cannot block a restarted or failed scheduler indefinitely.
   Discovery-only pages and pages without admissions do not continue
   automatically. This scheduler does not requeue a parent that later waits
   for its children."
  [cfg object admit]
  (db/tx-run! cfg
              (fn [{:keys [::db/conn] :as cfg}]
                (db/exec-one! conn ["SET LOCAL lock_timeout = '3s'"])
                (db/exec-one! conn ["SET LOCAL statement_timeout = '30s'"])
                (let [type (name object)]
                  (db/exec-one! conn ["INSERT INTO purge_discovery_cursor (object_type, waiting_at, heartbeat_at)
                                       VALUES (?, clock_timestamp(), clock_timestamp())
                                       ON CONFLICT (object_type) DO UPDATE
                                         SET waiting_at = COALESCE(purge_discovery_cursor.waiting_at, clock_timestamp()),
                                             heartbeat_at = clock_timestamp()" type])
                  (let [free   (get-free-slots conn (cf/get :tenant))
                        oldest (when (some? free)
                                 (:object-type (db/exec-one! conn ["SELECT object_type FROM purge_discovery_cursor
                                                                     WHERE waiting_at IS NOT NULL
                                                                       AND heartbeat_at > clock_timestamp() - interval '5 minutes'
                                                                     ORDER BY waiting_at, object_type LIMIT 1"])))]
                    (if (or (nil? free) (zero? free) (not= type oldest))
                      (do (schedule-continuation cfg object "30s")
                          {:admitted 0})
                      (let [_ (discovery/scan conn object)
                            {:keys [admitted more delay]} (admit cfg (min 4 free))]
                        (db/exec-one! conn ["UPDATE purge_discovery_cursor
                                             SET waiting_at = CASE WHEN ? THEN clock_timestamp() ELSE NULL END,
                                                 heartbeat_at = CASE WHEN ? THEN clock_timestamp() ELSE NULL END
                                             WHERE object_type = ?" more more type])
                        (when more
                          (schedule-continuation cfg object (or delay "1s")))
                        {:admitted admitted})))))))

(defn- active-font-job?
  [conn id]
  (:active (db/exec-one! conn ["SELECT EXISTS (
                                  SELECT 1 FROM job WHERE tenant = ? AND queue = 'purge'
                                    AND name = 'purge-team-font-variant'
                                    AND params->>'font-variant-id' = ?
                                    AND status IN ('new', 'scheduled', 'running', 'retry')
                                ) AS active"
                               (cf/get :tenant) (str id)])))

(defn submit-hierarchy
  "Submit one parent or font job. The caller holds the admission lock."
  [cfg object id params]
  (when-not (and (= object :team-font-variant)
                 (active-font-job? (::db/conn cfg) id))
    (jobs/submit cfg {::jobs/name (case object
                                    :team :purge-team
                                    :project :purge-project
                                    :profile :purge-profile
                                    :team-font-variant :purge-team-font-variant)
                      ::jobs/queue :purge
                      ::jobs/label (str (name object) ":" id)
                      ::jobs/skip-if-active true
                      ::jobs/max-retries 1
                      ::jobs/params params})))

(defn- get-root-page-sql
  [object team-precedence]
  (let [[table job children] (case object
                               :project ["project" "purge-project" "'purge-file'"]
                               :team ["team" "purge-team" "'purge-project', 'purge-team-font-variant', 'purge-file'"]
                               :profile ["profile" "purge-profile" nil])
        id-key               (str table "-id")
        handed-off           (when (and (= object :team) (profile-purge/jobs-enabled?))
                               " OR (d.root_type = 'profile' AND EXISTS (
                                      SELECT 1 FROM profile_purge_target AS h WHERE h.team_id = p.id
                                        AND h.generation = d.generation AND h.profile_id = d.root_id))")]
    (str "WITH candidates AS (
            SELECT d.object_id FROM " table " AS p
               JOIN object_deletion_order AS d ON (d.object_type = '" table "' AND d.object_id = p.id)
              WHERE p.deleted_at <= ?"
         " AND NOT EXISTS (SELECT 1 FROM root_only_deletion_marker AS m
                            WHERE m.object_type = '" table "' AND m.object_id = p.id)"
         (when (not= object :profile) " AND d.propagated_at IS NOT NULL")
         " AND ((d.root_type = '" table "' AND d.root_id = p.id)" handed-off ")
               AND (d.purge_checked_at IS NULL OR d.purge_checked_at <= ?)"
         (when (and team-precedence (= object :project))
           " AND NOT EXISTS (
                SELECT 1 FROM team AS t JOIN object_deletion_order AS ancestor
                  ON (ancestor.object_type = 'team' AND ancestor.object_id = t.id)
                 WHERE t.id = p.team_id AND t.deleted_at <= ?
                   AND ancestor.root_type = 'team' AND ancestor.root_id = t.id
              )")
         "     AND NOT EXISTS (
                 SELECT 1 FROM job AS j
                  WHERE j.tenant = ? AND j.queue = 'purge'
                    AND j.status IN ('new', 'scheduled', 'running', 'retry')
                    AND ((j.name = '" job "' AND j.label = concat('" table ":', p.id))"
         (when children
           (str " OR (j.name IN (" children ") AND j.params->>'" id-key "' = p.id::text
                                               AND j.params->>'generation' = d.generation::text)"))
         "))
             ORDER BY d.purge_checked_at NULLS FIRST, p.deleted_at, p.id
             LIMIT ? FOR UPDATE OF d SKIP LOCKED
          )
          UPDATE object_deletion_order AS d SET purge_checked_at = ?
            FROM candidates AS c WHERE d.object_type = '" table "' AND d.object_id = c.object_id
          RETURNING d.object_id AS " table "_id, d.generation")))

(defn admit-hierarchy
  "Rotate due independent parent orders, excluding a branch with active
   work in the same generation. No retained terminal row is needed."
  [{:keys [::db/conn] :as cfg} object team-precedence limit]
  (let [tenant (cf/get :tenant)
        now  (ct/now)
        wait (if (= object :profile) "5m" "1m")
        sql  (get-root-page-sql object team-precedence)
        args (cond-> [sql now (ct/minus now (ct/duration wait))]
               (and team-precedence (= object :project)) (conj now)
               :always (conj tenant limit now))
        page (db/exec! conn args)
        key  (case object :team :team-id :project :project-id :profile :profile-id)
        ids  (keep #(submit-hierarchy cfg object (get % key) %) page)
        admitted (count ids)]
    {:admitted admitted :more (and (pos? admitted) (= limit (count page)))}))

(defn- get-discovery-turn
  [conn key]
  (:turn (db/exec-one! conn ["INSERT INTO purge_discovery_cursor (object_type, heartbeat_at)
                               VALUES (?, clock_timestamp())
                               ON CONFLICT (object_type) DO UPDATE SET heartbeat_at =
                                 CASE WHEN purge_discovery_cursor.heartbeat_at IS NULL
                                      THEN clock_timestamp() ELSE NULL END
                               RETURNING heartbeat_at IS NOT NULL AS turn" key])))

(defn- admit-root-hierarchy-page
  [{:keys [::db/conn] :as cfg} object fresh cutoff limit]
  (if (zero? limit)
    {:admitted 0 :visited 0 :more false}
    (let [table  (name object)
          id-key (str table "-id")
          job    (str "purge-" table)
          sql    (str "SELECT p.id FROM " table " AS p
                       JOIN root_only_deletion_marker AS m ON m.object_type = ? AND m.object_id = p.id
                       LEFT JOIN LATERAL (
                         SELECT max(j.created_at) AS checked_at FROM job AS j
                          WHERE j.tenant = ? AND j.queue = 'purge' AND j.name = ?
                            AND j.label = concat(?, ':', p.id)
                       ) AS history ON true
                       WHERE p.deleted_at <= CURRENT_TIMESTAMP
                         AND ((? AND history.checked_at IS NULL)
                              OR (NOT ? AND history.checked_at <= ?))
                         AND NOT EXISTS (SELECT 1 FROM job AS active
                                          WHERE active.tenant = ? AND active.queue = 'purge'
                                            AND active.name = ? AND active.params->>? = p.id::text
                                            AND active.status IN ('new', 'scheduled', 'running', 'retry'))
                       ORDER BY history.checked_at NULLS FIRST, p.deleted_at, p.id
                       LIMIT ? FOR UPDATE OF p SKIP LOCKED")
          page   (db/exec! conn [sql table (cf/get :tenant) job table fresh fresh cutoff
                                 (cf/get :tenant) job id-key limit])
          key    (keyword id-key)
          admitted (reduce (fn [total {:keys [id]}]
                             (if (submit-hierarchy cfg object id
                                                   {key id :reason {:version 1 :root {:type object :id id}}})
                               (inc total)
                               total))
                           0 page)]
      {:admitted admitted :visited (count page)
       :more (and (pos? admitted) (= limit (count page)))})))

(defn- admit-root-hierarchy
  [{:keys [::db/conn] :as cfg} object limit]
  (if (zero? limit)
    {:admitted 0 :more false}
    (let [cycle (str (name object) "-root-retry-cycle")
          cutoff (:after-at (db/exec-one! conn ["INSERT INTO purge_discovery_cursor (object_type, after_at, after_id)
                                                  VALUES (?, ?, '00000000-0000-0000-0000-000000000000')
                                                  ON CONFLICT (object_type) DO UPDATE
                                                    SET after_at = COALESCE(purge_discovery_cursor.after_at, EXCLUDED.after_at),
                                                        after_id = COALESCE(purge_discovery_cursor.after_id, EXCLUDED.after_id)
                                                  RETURNING after_at"
                                                cycle (ct/minus (ct/now) (ct/duration "1m"))]))
          turn (get-discovery-turn conn (str (name object) "-root-fresh-turn"))
          fresh-n (if (= limit 1) (if turn 1 0) (- limit (quot limit 2)))
          retry-n (- limit fresh-n)
          fresh (admit-root-hierarchy-page cfg object true cutoff fresh-n)
          retry (admit-root-hierarchy-page cfg object false cutoff retry-n)
          remaining (- limit (:visited fresh) (:visited retry))
          extra-fresh (cond
                        (< (:visited fresh) fresh-n) false
                        (< (:visited retry) retry-n) true
                        :else (= fresh-n 0))
          extra (when (pos? remaining)
                  (admit-root-hierarchy-page cfg object extra-fresh cutoff remaining))
          retry-end (or (and (pos? retry-n) (< (:visited retry) retry-n))
                        (and extra (not extra-fresh) (< (:visited extra) remaining)))
          fresh-more (or (:more fresh) (and extra-fresh (:more extra)))
          retry-more (and (not retry-end) (or (:more retry) (and (not extra-fresh) (:more extra))))]
      (when retry-end
        (db/exec-one! conn ["UPDATE purge_discovery_cursor SET after_at = NULL, after_id = NULL
                             WHERE object_type = ?" cycle]))
      {:admitted (+ (:admitted fresh) (:admitted retry) (or (:admitted extra) 0))
       :more (or fresh-more retry-more)
       :delay (when-not fresh-more "30s")})))

(defn admit-hierarchy-and-roots
  "Share a discovery turn between generation-backed and root-only work."
  [{:keys [::db/conn] :as cfg} object team-precedence limit]
  (if-not (case object
            :project (libraries/project-jobs-enabled?)
            :team (libraries/team-jobs-enabled?)
            :profile (profile-purge/jobs-enabled?))
    (admit-root-hierarchy cfg object limit)
    (let [turn (get-discovery-turn conn (str (name object) "-root-turn"))
          root-n (if (= limit 1) (if turn 1 0) (quot limit 2))
          legacy (when (pos? (- limit root-n))
                   (admit-hierarchy cfg object team-precedence (- limit root-n)))
          root (admit-root-hierarchy cfg object root-n)
          extra (when (and (= limit 1) (zero? (+ (or (:admitted legacy) 0) (:admitted root))))
                  (if turn (admit-hierarchy cfg object team-precedence 1)
                      (admit-root-hierarchy cfg object 1)))]
      {:admitted (+ (or (:admitted legacy) 0) (:admitted root) (or (:admitted extra) 0))
       :more (or (:more legacy) (:more root) (:more extra))
       :delay (when-not (:more legacy) (or (:delay root) (:delay extra)))})))

(defn admit-with-collector
  "Reserve a turn for work previously owned by the legacy collector,
   reusing any unused capacity for the scheduler's other candidates."
  [{:keys [::db/conn] :as cfg} object limit regular submit]
  (let [turn      (or (> limit 1) (get-discovery-turn conn (str (name object) "-collector-turn")))
        collector (when turn (legacy-purge/admit-page cfg object 1 submit))
        remaining (- limit (or (:admitted collector) 0))
        other     (if (pos? remaining) (regular remaining) {:admitted 0 :more false})
        collector (if (and (not turn) (zero? (:admitted other)))
                    (legacy-purge/admit-page cfg object 1 submit)
                    collector)
        extra     (when (and turn (:more collector) (pos? (:admitted collector))
                             (> remaining (:admitted other)))
                    (legacy-purge/admit-page cfg object (- remaining (:admitted other)) submit))
        more      (if extra (:more extra) (:more collector))]
    {:admitted (+ (:admitted other) (or (:admitted collector) 0) (or (:admitted extra) 0))
     :more (or (:more other) more)
     :delay (if (:more other) (:delay other) (if extra (:delay extra) (:delay collector)))}))

(defn admit-hierarchy-with-collector
  [cfg object team-precedence limit]
  (let [id-key (case object :project :project-id :team :team-id :profile :profile-id)]
    (admit-with-collector cfg object limit
                          #(admit-hierarchy-and-roots cfg object team-precedence %)
                          #(submit-hierarchy cfg object % {id-key % :legacy true}))))

(defn- get-child-page
  [conn child parent-id generation after limit]
  (let [[table parent] (case child
                         :file ["file" "project_id"]
                         :project ["project" "team_id"]
                         :team-font-variant ["team_font_variant" "team_id"])
        file?          (= child :file)
        pending        "EXISTS (SELECT 1 FROM job AS j
                                 WHERE j.tenant = ? AND j.queue = 'purge' AND j.name = 'purge-file'
                                   AND j.label = concat('file:', f.id, ':', ?::uuid)
                                   AND j.status IN ('new', 'scheduled', 'running', 'retry')) AS pending"
        sql            (str "SELECT f.id" (when file? (str ", " pending)) " FROM " table " AS f WHERE f." parent " = ?"
                            (when after " AND f.id > ?") " ORDER BY f.id LIMIT ?")]
    (db/exec! conn (cond-> [sql]
                     file? (conj (cf/get :tenant) generation)
                     :always (conj parent-id)
                     after (conj after)
                     :always (conj limit)))))

(defn schedule-children
  "Rotate discovery under the parent row lock. The cursor never proves a
   child is gone, and works even if the parent has no own deletion order."
  [conn parent parent-id child generation limit submit]
  (let [cursor [(name parent) parent-id (name child) generation]
        after  (:after-id (db/exec-one! conn (into ["SELECT after_id FROM purge_scan_cursor
                                                     WHERE parent_type = ? AND parent_id = ? AND child_type = ? AND generation = ?"]
                                                   cursor)))
        page   (get-child-page conn child parent-id generation after limit)
        page   (if (and after (empty? page))
                 (get-child-page conn child parent-id generation nil limit)
                 page)]
    (doseq [{:keys [id pending]} page :when (not pending)]
      (submit id))
    (when-let [last-id (:id (peek page))]
      (db/exec-one! conn (into ["INSERT INTO purge_scan_cursor (parent_type, parent_id, child_type, generation, after_id)
                                  VALUES (?, ?, ?, ?, ?)
                                  ON CONFLICT (parent_type, parent_id, child_type)
                                  DO UPDATE SET generation = EXCLUDED.generation, after_id = EXCLUDED.after_id"]
                               (conj cursor last-id))))))

(defn with-purge-transaction
  "A terminal job transition rolls back the business write and any new jobs."
  [cfg execute]
  (fn [{job-id :id} params]
    (db/tx-run! cfg
                (fn [cfg]
                  (db/exec-one! cfg ["SET LOCAL lock_timeout = '3s'"])
                  (db/exec-one! cfg ["SET LOCAL statement_timeout = '30s'"])
                  (jobs/complete-with-write cfg job-id (execute cfg params))))))

(defn- active-file-job?
  [cfg file-id]
  (:active (db/exec-one! cfg ["SELECT EXISTS (
                                 SELECT 1 FROM job
                                  WHERE tenant = ? AND queue = 'purge'
                                    AND name = 'purge-file' AND params->>'file-id' = ?
                                    AND status IN ('new', 'scheduled', 'running', 'retry')
                               ) AS active"
                              (cf/get :tenant) (str file-id)])))

(defn submit-file
  "Submit one file generation in the caller's transaction."
  [{:keys [::db/conn] :as cfg} {:keys [file-id generation] :as params}]
  (when (and (pos? (or (get-free-slots conn (cf/get :tenant)) 0))
             (not (active-file-job? cfg file-id)))
    (jobs/submit cfg
                 {::jobs/name :purge-file
                  ::jobs/queue :purge
                  ::jobs/label (str "file:" file-id ":" generation)
                  ::jobs/max-retries 1
                  ::jobs/params params
                  ::jobs/dedupe true})))

(defn submit-root-file
  "Submit a root-only file recheck while holding the admission lock."
  [cfg file-id]
  (when-not (active-file-job? cfg file-id)
    (jobs/submit cfg {::jobs/name :purge-file
                      ::jobs/queue :purge
                      ::jobs/label (str "file-root:" file-id)
                      ::jobs/skip-if-active true
                      ::jobs/max-retries 1
                      ::jobs/params {:file-id file-id
                                     :reason {:version 1 :root {:type :file :id file-id}}}})))

(defn submit-legacy-file
  "Submit a former collector candidate under the shared admission lock."
  [cfg file-id]
  (when-not (active-file-job? cfg file-id)
    (jobs/submit cfg {::jobs/name :purge-file
                      ::jobs/queue :purge
                      ::jobs/label (str "file-legacy:" file-id)
                      ::jobs/skip-if-active true
                      ::jobs/max-retries 1
                      ::jobs/params {:file-id file-id :legacy true}})))

(defn- get-reason-child-page
  [conn parent parent-id child after limit]
  (let [source (case [parent child]
                 [:project :file] "file AS c WHERE c.project_id = ?"
                 [:team :project] "project AS c WHERE c.team_id = ?"
                 [:team :team-font-variant] "team_font_variant AS c WHERE c.team_id = ?"
                 [:profile :team] "team AS c JOIN team_profile_rel AS r ON r.team_id = c.id
                                    WHERE r.profile_id = ? AND r.is_owner
                                      AND NOT EXISTS (SELECT 1 FROM team_profile_rel AS other
                                                       WHERE other.team_id = c.id AND other.profile_id <> r.profile_id)")
        sql    (str "SELECT c.id FROM " source
                    (when after " AND c.id > ?") " ORDER BY c.id LIMIT ?")]
    (db/exec! conn (cond-> [sql parent-id] after (conj after) :always (conj limit)))))

(defn- get-reason-child-params
  [child parent-params child-id]
  (case child
    :file (assoc (select-keys parent-params [:project-id :team-id :reason]) :file-id child-id)
    :project (assoc (select-keys parent-params [:team-id :reason]) :project-id child-id)
    :team-font-variant (assoc (select-keys parent-params [:team-id :reason]) :font-variant-id child-id)
    :team {:team-id child-id :reason (:reason parent-params)}))

(defn- get-child-job
  [child]
  (case child
    :file [:purge-file "file-id"]
    :project [:purge-project "project-id"]
    :team [:purge-team "team-id"]
    :team-font-variant [:purge-team-font-variant "font-variant-id"]))

(defn- submit-reason-child
  [{:keys [::db/conn] :as cfg} child child-id params]
  (let [[job id-key] (get-child-job child)
        active       (:active (db/exec-one! conn ["SELECT EXISTS (
                                                    SELECT 1 FROM job
                                                     WHERE tenant = ? AND queue = 'purge'
                                                       AND name = ? AND params->>? = ?
                                                       AND status IN ('new', 'scheduled', 'running', 'retry')
                                                   ) AS active"
                                                  (cf/get :tenant) (name job) id-key (str child-id)]))]
    (when-not active
      (jobs/submit cfg {::jobs/name job
                        ::jobs/queue :purge
                        ::jobs/label (if (= child :file)
                                       (str "file-reason:" child-id)
                                       (str (name child) ":" child-id))
                        ::jobs/skip-if-active true
                        ::jobs/max-retries 1
                        ::jobs/params params}))))

(defn schedule-reason-children
  "Under the caller's parent lock, scan and admit a bounded child page.
   Params are the exact parent payload. The current path and authority must be
   revalidated by each job. The cursor and active-job checks are hints, never
   proof that no child exists. The caller's transaction owns all writes."
  [{:keys [::db/conn] :as cfg} parent child params limit]
  (let [parent-id (case parent
                    :project (:project-id params)
                    :team (:team-id params)
                    :profile (:profile-id params))
        {:keys [version root]} (:reason params)
        root-type (:type root)
        root-id (:id root)
        allowed #{[:project :file] [:team :project] [:team :team-font-variant] [:profile :team]}]
    (when-not (and (contains? allowed [parent child])
                   (reason/compatible? parent params)
                   (int? limit) (<= 1 limit 8))
      (throw (ex-info "Invalid reason child discovery request" {:parent parent :child child})))
    (let [free (get-free-slots conn (cf/get :tenant))
          size (min limit (or free 0))]
      (if (zero? size)
        {:scanned 0 :admitted 0}
        (let [key   [(name parent) parent-id (name child) version (name root-type) root-id]
              after (:after-id (db/exec-one! conn (into ["SELECT after_id FROM reason_purge_scan_cursor
                                                          WHERE parent_type = ? AND parent_id = ? AND child_type = ?
                                                            AND reason_version = ? AND root_type = ? AND root_id = ?"]
                                                        key)))
              page  (get-reason-child-page conn parent parent-id child after size)
              page  (if (and after (empty? page))
                      (get-reason-child-page conn parent parent-id child nil size)
                      page)
              admitted (reduce (fn [total {:keys [id]}]
                                 (if (submit-reason-child cfg child id (get-reason-child-params child params id))
                                   (inc total)
                                   total))
                               0 page)]
          (when-let [last-id (:id (peek page))]
            (db/exec-one! conn (into ["INSERT INTO reason_purge_scan_cursor
                                       (parent_type, parent_id, child_type, reason_version, root_type, root_id, after_id)
                                      VALUES (?, ?, ?, ?, ?, ?, ?)
                                      ON CONFLICT (parent_type, parent_id, child_type, reason_version, root_type, root_id)
                                      DO UPDATE SET after_id = EXCLUDED.after_id"]
                                     (conj key last-id))))
          {:scanned (count page) :admitted admitted})))))

(defn forget-reason-cursors
  "Retire all reason cursor hints after the locked parent is physically deleted."
  [{:keys [::db/conn]} parent parent-id]
  (db/exec-one! conn ["DELETE FROM reason_purge_scan_cursor WHERE parent_type = ? AND parent_id = ?"
                      (name parent) parent-id]))
