;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns snapshot-schema-compat
  "Run from the repository root:

   ./scripts/run-isolated run --version 16 -- clojure -M:dev -m snapshot-schema-compat

   The pinned target commit must be available in the local Git object store.
   Exercises the RPC wrappers, not HTTP, in two fresh Integrant systems in one
   JVM. The systems omit cron and workers. Only the migration SQL from the
   pinned target runs; no target application code runs. This is not a test of
   the rolling DDL, production grants, or rollback after target traffic."
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.migrations :as migrations]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files-update :as files-update]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.java.shell :as shell]
   [next.jdbc :as jdbc])
  (:import
   java.io.PushbackReader
   java.io.StringReader
   java.sql.DriverManager))

(def ^:private target-ref "805f58df2cbc417cc14d8097070a7e350fe0949d")
(def ^:private pending-steps
  ["0160-add-team-invitation-org-role"
   "0160-ensure-file-change-kind-and-revision-uniqueness"])

(defn- expect
  [message expected actual]
  (when-not (= expected actual)
    (throw (ex-info message {:expected expected :actual actual}))))

(defn- get-ref-file
  [ref path]
  (let [{:keys [exit out err]} (shell/sh "git" "show" (str ref ":backend/src/" path))]
    (when-not (zero? exit)
      (throw (ex-info "Cannot read migration source from Git" {:ref ref :path path :error err})))
    out))

(defn- get-registry
  [ref]
  (with-open [reader (PushbackReader. (StringReader. (get-ref-file ref "app/migrations.clj")))]
    (binding [*read-eval* false]
      (read reader) ; ns
      (let [[op name entries] (read reader)]
        (expect "Unexpected migration registry form" ['def 'migrations] [op name])
        entries))))

(defn- get-target-migrations
  []
  (let [source   (get-registry "HEAD")
        target   (get-registry target-ref)
        existing (mapv :name migrations/migrations)
        pending  (subvec target (count source))]
    (expect "Compatibility registry differs from HEAD" (mapv :name source) existing)
    (expect "Target registry does not extend the compatibility registry"
            source (subvec target 0 (count source)))
    (expect "Unexpected target migration order" pending-steps (mapv :name pending))
    (mapv (fn [{:keys [name] [loader path] :fn}]
            (expect "Pending migration is not a SQL resource" 'mg/resource loader)
            (let [sql (get-ref-file target-ref path)]
              {:name name :fn (fn [conn] (jdbc/execute! conn [sql]))}))
          pending)))

(defn- get-instance-name
  []
  (let [dir (th/get-isolated-test-tmp-dir)]
    (when-not dir
      (throw (ex-info "Start this driver with scripts/run-isolated run --version 16" {})))
    (th/validate-test-tmp-dir dir)
    (or (second (re-matches #"/tmp/penpot/(isolated-[0-9a-f]{32})-[a-z0-9_]{8}" dir))
        (throw (ex-info "Not a run-isolated temporary directory" {})))))

(defn- get-db-identity
  [conn instance]
  (let [{:keys [major database-name role-name data-dir] :as row}
        (db/exec-one! conn ["SELECT current_setting('server_version_num')::int / 10000 AS major,
                                    current_database() AS database_name, current_user AS role_name,
                                    current_setting('data_directory') AS data_dir,
                                    oid AS database_oid
                               FROM pg_database WHERE datname = current_database()"])]
    (expect "Expected PostgreSQL 16" 16 major)
    (expect "Expected the disposable database and backend role" ["penpot_test" "penpot"]
            [database-name role-name])
    (expect "Database does not belong to this isolated run" true
            (boolean (re-matches #"/tmp/penpot-test-postgres-\d+/instances/[^/]+/data" data-dir)))
    (expect "Database instance differs from the run-isolated instance" instance
            (-> data-dir java.io.File. .getParentFile .getName))
    row))

(defn- open-isolated-db
  [instance]
  (let [{:keys [database-uri database-username database-password]} th/config
        database-uri (str database-uri)]
    (expect "Expected the manager's loopback database URI" true
            (boolean (re-matches #"postgresql://127\.0\.0\.1:\d+/penpot_test" database-uri)))
    (expect "Main and test database settings diverged" true
            (and (= database-uri (System/getenv "PENPOT_DATABASE_URI"))
                 (= database-username (System/getenv "PENPOT_DATABASE_USERNAME"))
                 (= database-password (System/getenv "PENPOT_DATABASE_PASSWORD"))))
    (let [conn (DriverManager/getConnection (str "jdbc:" database-uri)
                                            ^String database-username
                                            ^String database-password)]
      (try
        (get-db-identity conn instance)
        conn
        (catch Throwable cause
          (.close conn)
          (throw cause))))))

(defn- get-registry-rows
  [conn]
  (db/exec! conn ["SELECT step, created_at FROM public.migrations
                    WHERE module = 'main' ORDER BY step"]))

(defn- check-slots
  [conn final-schema]
  (expect "Duplicate effective history slots" []
          (db/exec! conn ["SELECT file_id, revn,
                                  COALESCE(kind, CASE WHEN label IS NOT NULL OR data IS NOT NULL
                                                       THEN 1 ELSE 2 END) AS effective_kind
                             FROM public.file_change
                            GROUP BY file_id, revn, effective_kind HAVING count(*) > 1 LIMIT 10"]))
  (when final-schema
    (expect "Duplicate final history slots" []
            (db/exec! conn ["SELECT file_id, branch_id, kind, revn FROM public.file_change
                              GROUP BY file_id, branch_id, kind, revn HAVING count(*) > 1 LIMIT 10"]))))

(defn- check-coverage
  [conn]
  (expect "Files without an exact default branch" []
          (db/exec! conn ["SELECT f.id FROM public.file f
                        LEFT JOIN public.file_branch b ON b.file_id = f.id AND b.id = ?
                            WHERE b.id IS NULL OR b.name IS DISTINCT FROM 'main'
                               OR b.created_at IS DISTINCT FROM f.created_at
                               OR b.base_snapshot_id IS NOT NULL LIMIT 10" uuid/zero]))
  (expect "Untyped history or history outside an existing main branch" []
          (db/exec! conn ["SELECT h.id FROM public.file_change h
                        LEFT JOIN public.file_branch b ON b.file_id = h.file_id AND b.id = h.branch_id
                            WHERE b.id IS NULL OR h.kind IS NULL OR h.branch_id IS DISTINCT FROM ?
                            LIMIT 10" uuid/zero])))

(defn- check-columns
  [conn]
  (let [rows (db/exec! conn ["SELECT t.relid::text AS relation, a.attname AS column_name,
                                     a.attnotnull AS not_null,
                                     pg_get_expr(d.adbin, d.adrelid) AS default_value
                                FROM pg_partition_tree('public.file_change') t
                                JOIN pg_attribute a ON a.attrelid = t.relid
                                LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
                               WHERE a.attname IN ('branch_id', 'kind') AND NOT a.attisdropped"])]
    (expect "History column coverage (parent and all leaves)" 17 (count (group-by :relation rows)))
    (doseq [[relation columns] (group-by :relation rows)]
      (expect (str "History column definitions on " relation)
              {["branch_id" true (str "'" uuid/zero "'::uuid")] 1
               ["kind" true nil] 1}
              (frequencies (map (juxt :column-name :not-null :default-value) columns))))))

(defn- check-constraints
  [conn]
  (let [rows (db/exec! conn ["SELECT conname AS name, convalidated AS validated,
                                     pg_get_constraintdef(oid) AS definition
                                FROM pg_constraint
                               WHERE (conrelid = 'public.file_change'::regclass
                                      AND conname = 'file_change_branch_fkey')
                                  OR (conrelid = 'public.file_branch'::regclass
                                      AND conname IN ('file_branch_file_fkey',
                                                      'file_branch_base_snapshot_fkey'))"])]
    (expect "Validated branch foreign keys and definitions"
            #{["file_change_branch_fkey" true
               "FOREIGN KEY (file_id, branch_id) REFERENCES file_branch(file_id, id) DEFERRABLE"]
              ["file_branch_file_fkey" true
               "FOREIGN KEY (file_id) REFERENCES file(id) ON DELETE CASCADE DEFERRABLE"]
              ["file_branch_base_snapshot_fkey" true
               "FOREIGN KEY (file_id, base_snapshot_id) REFERENCES file_change(file_id, id) DEFERRABLE"]}
            (into #{} (map (juxt :name :validated :definition)) rows)))
  (expect "Enabled default branch trigger for regular row inserts"
          [{:enabled true :definition-matches true}]
          (db/exec! conn ["SELECT tgenabled IN ('O','A') AS enabled,
                                  tgtype = 5 AND tgqual IS NULL
                                      AND tgfoid = 'public.insert_default_file_branch()'::regprocedure
                                      AS definition_matches
                             FROM pg_trigger WHERE tgrelid = 'public.file'::regclass
                              AND tgname = 'file__insert_default_branch__tgr'"])))

(defn- check-partitions
  [conn relation]
  (expect (str "Partition key of " relation) "HASH (file_id)"
          (:partkey (db/exec-one! conn ["SELECT pg_get_partkeydef(?::regclass) AS partkey" relation])))
  (expect (str "Exact hash partition bounds of " relation)
          (frequencies (map #(str "FOR VALUES WITH (modulus 16, remainder " % ")") (range 16)))
          (frequencies
           (map :bound (db/exec! conn ["SELECT pg_get_expr(c.relpartbound, c.oid) AS bound
                                         FROM pg_partition_tree(?::regclass) t
                                         JOIN pg_class c ON c.oid = t.relid
                                        WHERE t.isleaf" relation])))))

(defn- check-indexes
  [conn]
  (let [rows (db/exec! conn ["SELECT h.relid::text AS relation,
                                     (i.indisready AND i.indisvalid AND i.indisunique AND i.indislive
                                      AND i.indpred IS NULL AND i.indexprs IS NULL AND i.indnatts = 4
                                      AND i.indnkeyatts = 4
                                      AND ARRAY(SELECT pg_get_indexdef(i.indexrelid, k, false)
                                                  FROM generate_series(1, 4) k)
                                          = ARRAY['file_id','branch_id','kind','revn']) AS correct
                                FROM pg_partition_tree('public.file_change') h
                                LEFT JOIN (pg_partition_tree(
                                   'public.file_change__file_id__branch_id__kind__revn__idx') t
                                     JOIN pg_index i ON i.indexrelid = t.relid)
                                  ON i.indrelid = h.relid"])]
    (expect "History uniqueness index tree" 17 (count rows))
    (expect "Missing or incorrect attached indexes" [] (into [] (remove :correct) rows)))
  (expect "Obsolete unique three-column history index (including unattached leaves)" []
          (db/exec! conn ["SELECT i.indexrelid::regclass::text AS index_name
                             FROM pg_partition_tree('public.file_change') h
                             JOIN pg_index i ON i.indrelid = h.relid
                            WHERE i.indisunique AND i.indnkeyatts = 3
                              AND ARRAY(SELECT a.attname::text
                                          FROM unnest(i.indkey) WITH ORDINALITY AS k(attnum, pos)
                                          JOIN pg_attribute a ON a.attrelid = i.indrelid
                                                             AND a.attnum = k.attnum
                                         WHERE k.pos <= 3 ORDER BY a.attname)
                                  = ARRAY['file_id','kind','revn']"])))

(defn- check-catalog
  [conn]
  (check-slots conn true)
  (check-coverage conn)
  (check-columns conn)
  (check-constraints conn)
  (check-partitions conn "public.file_branch")
  (check-partitions conn "public.file_change")
  (check-indexes conn)
  (println "Catalog and coverage pass: 16 aligned partitions, 17 unique indexes, three validated FKs, main trigger"))

(defn- command
  [method profile-id params]
  (let [{:keys [error result]} (th/command! (assoc params ::th/type method ::rpc/profile-id profile-id))]
    (when error
      (throw (ex-info "Compatibility RPC failed" {:method method} error)))
    result))

(defn- create-file
  [{:keys [id default-project-id]} name]
  (let [file (command :create-file id {:name name :project-id default-project-id
                                       :features cfeat/supported-features})]
    (expect "create-file returns a file ID" true (uuid? (:id file)))
    file))

(defn- get-file
  [file-id]
  (bfc/get-file th/*system* file-id :realize? true))

(defn- get-shape
  [file page-id shape-id]
  (get-in file [:data :pages-index page-id :objects shape-id]))

(defn- set-attr
  [page-id shape-id attr val]
  {:type :mod-obj :id shape-id :page-id page-id
   :operations [{:type :set :attr attr :val val}]})

(defn- update-file
  [profile-id file changes & {:keys [skip-validate session-id]
                              :or {session-id (uuid/next)}}]
  (command :update-file profile-id
           {:id (:id file) :revn (:revn file) :vern (:vern file)
            :session-id session-id :features cfeat/supported-features
            :changes changes :skip-validate (boolean skip-validate)})
  (get-file (:id file)))

(defn- save-version
  [profile-id file-id label]
  (let [snapshot (command :create-file-snapshot profile-id {:file-id file-id :label label})]
    (expect "Save version returns a snapshot ID" true (uuid? (:id snapshot)))
    (:id snapshot)))

(defn- get-history
  [file-id]
  (db/exec! th/*pool* ["SELECT id, kind, revn, label, profile_id, session_id
                          FROM public.file_change WHERE file_id = ? ORDER BY revn, kind" file-id]))

(defn- get-snapshot-storage
  [file-id snapshot-id]
  (db/exec! th/*pool* ["SELECT md5(to_jsonb(c)::text) AS history,
                              md5(to_jsonb(d)::text) AS payload
                         FROM public.file_change c
                         JOIN public.file_data d USING (file_id, id)
                        WHERE c.file_id = ? AND c.id = ? AND d.type = 'snapshot'"
                       file-id snapshot-id]))

(defn- check-occupied-slot
  [file-id revn snapshot-id profile-id label storage]
  (expect "Only the original user snapshot occupies the slot"
          [{:id snapshot-id :label label :profile-id profile-id}]
          (into [] (comp (filter #(and (= 1 (:kind %)) (= revn (:revn %))))
                         (map #(select-keys % [:id :label :profile-id])))
                (get-history file-id)))
  (expect "The occupied slot's metadata and payload are unchanged"
          storage (get-snapshot-storage file-id snapshot-id)))

(defn- check-save-and-restore
  [profile phase]
  (let [profile-id (:id profile)
        {:keys [id data]} (create-file profile (str phase " save and restore"))
        page-id    (first (:pages data))
        shape-id   (uuid/next)
        initial    (update-file profile-id (get-file id) [(th/add-rect-change page-id shape-id)])
        revn       (:revn initial)
        snapshot   (save-version profile-id id "Original")
        storage    (get-snapshot-storage id snapshot)]
    (expect "Initial save advances revision" 1 revn)
    (expect "Automatic snapshots are active on an unoccupied slot"
            ["internal/snapshot/0"]
            (into [] (comp (filter #(and (= 1 (:kind %)) (zero? (:revn %)))) (map :label))
                  (get-history id)))
    (expect "Save version created one metadata/payload pair" 1 (count storage))
    (expect "Save version without another edit reuses the same ID"
            snapshot (save-version profile-id id "Original"))
    (let [edited (update-file profile-id initial [(set-attr page-id shape-id :name "Edited")])]
      (expect "Automatic save with an occupied slot advances revision" (inc revn) (:revn edited))
      (expect "Automatic save persists the edit" "Edited" (:name (get-shape edited page-id shape-id)))
      (check-occupied-slot id revn snapshot profile-id "Original" storage)
      (let [head-id (save-version profile-id id "Occupied head")
            head    (get-snapshot-storage id head-id)
            history (get-history id)]
        (expect "Head snapshot has a payload" 1 (count head))
        (command :restore-file-snapshot profile-id {:file-id id :id snapshot})
        (let [restored (get-file id)]
          (expect "Restore advances revision" (inc (:revn edited)) (:revn restored))
          (expect "Restore applies the earlier content" "rect" (:name (get-shape restored page-id shape-id))))
        (expect "Restore creates no history row" history (get-history id))
        (check-occupied-slot id (:revn edited) head-id profile-id "Occupied head" head)))
    (println phase "save/restore:" id "reused snapshot" snapshot)
    {:file-id id :id snapshot :page-id page-id :shape-id shape-id}))

(defn- check-repair
  [profile phase]
  (with-redefs [cf/flags (-> cf/flags (conj :file-validation) (disj :auto-file-snapshot))]
    (let [profile-id (:id profile)
          {:keys [id data]} (create-file profile (str phase " repair"))
          page-id    (first (:pages data))
          shape-a    (uuid/next)
          shape-b    (uuid/next)
          initial    (update-file profile-id (get-file id) [(th/add-rect-change page-id shape-a)
                                                            (th/add-rect-change page-id shape-b)])
          bad-frame  (uuid/next)
          broken     (update-file profile-id initial [(set-attr page-id shape-a :frame-id bad-frame)]
                                  :skip-validate true)
          revn       (:revn broken)
          snapshot   (save-version profile-id id "Before repair")
          storage    (get-snapshot-storage id snapshot)
          session    (uuid/next)
          repaired   (update-file profile-id broken [(set-attr page-id shape-b :name "Repaired save")]
                                  :session-id session)]
      (expect "Repair fixture was damaged before the edit" bad-frame
              (:frame-id (get-shape broken page-id shape-a)))
      (expect "Repair fixture snapshot has a payload" 1 (count storage))
      (expect "Repair fixes the missing frame" uuid/zero (:frame-id (get-shape repaired page-id shape-a)))
      (expect "Repair also applies the edit" "Repaired save" (:name (get-shape repaired page-id shape-b)))
      (expect "Repair and edit advance two revisions" (+ revn 2) (:revn repaired))
      (expect "Repair and edit have separate revision slots"
              [[(inc revn) files-update/repair-session-id] [(+ revn 2) session]]
              (into [] (comp (filter #(and (= 2 (:kind %)) (> (:revn %) revn)))
                             (map (juxt :revn :session-id)))
                    (get-history id)))
      (check-occupied-slot id revn snapshot profile-id "Before repair" storage)
      (println phase "repair slots:" id (inc revn) (+ revn 2) "preserved snapshot" snapshot))))

(defn- check-paused-history
  [profile phase]
  (let [profile-id (:id profile)
        {:keys [id data]} (create-file profile (str phase " paused history"))
        page-id    (first (:pages data))
        shape-id   (uuid/next)
        snapshot   (save-version profile-id id "Before the pause")
        history    (get-history id)
        storage    (get-snapshot-storage id snapshot)
        session-id (uuid/next)]
    (with-redefs [cf/flags (conj cf/flags :pause-file-history :auto-file-snapshot)]
      (let [saved (update-file profile-id (get-file id) [(th/add-rect-change page-id shape-id)])
            out   (command :update-file profile-id
                           {:id id :revn (:revn saved) :vern (:vern saved)
                            :session-id session-id :features cfeat/supported-features
                            :changes [(set-attr page-id shape-id :name "During the pause")]})]
        (expect "Paused save returns normally without a recorded delta"
                {:revn (:revn saved) :lagged []} out)
        (expect "Paused save still changes the main file" "During the pause"
                (:name (get-shape (get-file id) page-id shape-id))))
      (let [out (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id profile-id
                              :file-id id :label "During the pause"})]
        (expect "Explicit snapshot creation is paused" :file-history-paused
                (-> out :error ex-data :code)))
      (expect "Paused saves create no history rows" history (get-history id))
      (command :restore-file-snapshot profile-id {:file-id id :id snapshot})
      (expect "Restore still applies the existing version" nil
              (get-shape (get-file id) page-id shape-id))
      (expect "Paused restore creates no history rows" history (get-history id))
      (expect "The existing snapshot is unchanged" storage (get-snapshot-storage id snapshot)))
    (println phase "paused history: saves and restores succeeded without inserting history" id)))

(defn- seed-legacy-history
  [profile]
  (let [file-id (:id (create-file profile "Legacy classification"))]
    (db/exec! th/*pool* ["INSERT INTO public.file_change (file_id, revn, kind, label, data)
                          VALUES (?, 0, NULL, 'Legacy label', NULL),
                                 (?, 1, NULL, NULL, decode('01', 'hex')),
                                 (?, 2, NULL, NULL, NULL),
                                 (?, 3, 2, 'Explicit revision takes precedence', NULL)"
                         file-id file-id file-id file-id])
    (expect "Legacy input includes each classification case"
            [[0 nil] [1 nil] [2 nil] [3 2]]
            (mapv (juxt :revn :kind) (get-history file-id)))
    file-id))

(defn- get-persisted-rows
  [conn]
  ;; Compare the full data and metadata, except for the two columns the
  ;; migration intentionally changes. Check those separately via coverage and
  ;; the per-row effective kind, including rows with an explicit old kind.
  {:files   (db/exec! conn ["SELECT id, md5(to_jsonb(f)::text) AS digest FROM public.file f ORDER BY id"])
   :payload (db/exec! conn ["SELECT file_id, id, md5(to_jsonb(d)::text) AS digest
                               FROM public.file_data d ORDER BY file_id, id"])
   :history (db/exec! conn ["SELECT file_id, id, md5((to_jsonb(h) - 'branch_id' - 'kind')::text) AS digest,
                                   COALESCE(kind, CASE WHEN label IS NOT NULL OR data IS NOT NULL
                                                        THEN 1 ELSE 2 END) AS effective_kind
                              FROM public.file_change h ORDER BY file_id, id"])})

(defn- run-rehearsal
  []
  (let [instance (get-instance-name)
        steps    (get-target-migrations)]
    (with-open [conn (open-isolated-db instance)]
      (expect "Rehearsal requires an empty managed database" true
              (:empty (db/exec-one! conn ["SELECT to_regclass('public.migrations') IS NULL
                                                  AND to_regclass('public.file') IS NULL AS empty"])))
      (let [identity (get-db-identity conn instance)]
        (println "Target migration registry:" target-ref pending-steps)
        (println "Starting the compatibility system on the staging schema")
        (let [{:keys [registry snapshot legacy profile]}
              (th/init-system
               (fn []
                 (expect "The first backend uses the managed database"
                         identity (get-db-identity th/*pool* instance))
                 (let [rows    (get-registry-rows th/*pool*)
                       profile (th/create-profile* 1 {:is-active true})]
                   (expect "Only staging migrations are registered before cutover"
                           (into #{} (map :name) migrations/migrations) (into #{} (map :step) rows))
                   (check-repair profile "before")
                   (check-paused-history profile "before")
                   (let [snapshot (check-save-and-restore profile "before")
                         legacy   (seed-legacy-history profile)]
                     (check-slots th/*pool* false)
                     {:registry rows :snapshot snapshot :legacy legacy :profile profile}))))
              ;; init-system has halted the backend, including its write pool.
              data (get-persisted-rows conn)]
          (println "Applying the pending target steps with the transactional migration runner")
          (mg/migrate! conn {:name "main" :steps steps})
          (let [rows (get-registry-rows conn)]
            (expect "The migration runner registered exactly the target steps"
                    (into (into #{} (map :step) registry) pending-steps)
                    (into #{} (map :step) rows))
            (expect "The pre-existing registry rows were not rewritten"
                    registry (into [] (remove #(some #{(:step %)} pending-steps)) rows))
            (check-catalog conn)
            (expect "Persisted staging data survived the target migration" data (get-persisted-rows conn))
            (println "Restarting the compatibility system on the retained target schema")
            (th/init-system
             (fn []
               (expect "The restarted backend uses the same managed database"
                       identity (get-db-identity th/*pool* instance))
               (expect "Restart did not change the migration registry" rows (get-registry-rows th/*pool*))
               (expect "Restart did not reset or modify persisted staging data"
                       data (get-persisted-rows th/*pool*))
               (let [{:keys [file-id id page-id shape-id]} snapshot
                     preview (command :get-file-snapshot (:id profile)
                                      {:file-id file-id :id id :features cfeat/supported-features})]
                 (expect "Pre-DDL snapshot is still readable by the same ID" "rect"
                         (:name (get-shape preview page-id shape-id)))
                 (expect "Backfill classifies legacy history and preserves explicit kind"
                         [[0 1] [1 1] [2 2] [3 2]]
                         (mapv (juxt :revn :kind) (get-history legacy)))
                 (check-save-and-restore profile "after")
                 (check-repair profile "after")
                 (check-paused-history profile "after")
                 (check-coverage th/*pool*)
                 (check-slots th/*pool* true)
                 (println "Retained snapshot, file creation trigger and new history on main verified:" id))))))))))

(defn -main
  [& _]
  (with-redefs [th/config (assoc th/config :auto-file-snapshot-every 1 :file-data-backend "db")]
    (th/init-config
     [:disable-file-catch-up]
     (fn []
       (expect "file-catch-up must remain disabled" false (contains? cf/flags :file-catch-up))
       (run-rehearsal))))
  (println "Snapshot schema compatibility rehearsal passed (RPC wrapper, no HTTP)"))
