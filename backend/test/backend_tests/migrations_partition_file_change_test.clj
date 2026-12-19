;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-partition-file-change-test
  "Covers the data copy and rollback compatibility of 0158 and the later
  migration that makes kind mandatory and revision slots unique."

  (:require
   [app.common.files.defaults :as cfd]
   [app.common.files.migrations :as fmg]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.file-snapshots :as fsnap]
   [app.migrations :as migrations]
   [app.util.blob :as blob]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private sql:old-schema
  "CREATE TABLE file (
     id uuid PRIMARY KEY,
     revn bigint NOT NULL DEFAULT 0,
     vern int NOT NULL DEFAULT 0,
     created_at timestamptz NOT NULL DEFAULT now(),
     modified_at timestamptz NOT NULL DEFAULT clock_timestamp(),
     deleted_at timestamptz);
   CREATE TABLE profile (id uuid PRIMARY KEY);

   CREATE TABLE file_change (
     file_id       uuid NOT NULL,
     id            uuid NOT NULL DEFAULT gen_random_uuid(),
     created_at    timestamptz NOT NULL DEFAULT now(),
     session_id    uuid,
     revn          bigint NOT NULL DEFAULT 0,
     data          bytea,
     changes       bytea,
     profile_id    uuid,
     features      text[],
     label         text,
     version       integer,
     created_by    text NOT NULL DEFAULT 'system',
     updated_at    timestamptz DEFAULT now(),
     deleted_at    timestamptz,
     migrations    text[],
     locked_by     uuid,
     data_ref_id   uuid,
     data_backend  text,
     CONSTRAINT file_change_pkey PRIMARY KEY (id),
     CONSTRAINT file_change_file_id_fkey FOREIGN KEY (file_id)
       REFERENCES file(id) DEFERRABLE,
     CONSTRAINT file_change_locked_by_fkey FOREIGN KEY (locked_by)
       REFERENCES profile(id) ON DELETE SET NULL DEFERRABLE,
     CONSTRAINT file_change_profile_id_fkey FOREIGN KEY (profile_id)
       REFERENCES profile(id) ON DELETE SET NULL DEFERRABLE);

   CREATE INDEX file_change__data_ref_id__idx
     ON file_change (data_ref_id);
   CREATE INDEX file_change__deleted_at__idx
     ON file_change (deleted_at) WHERE deleted_at IS NOT NULL;
   CREATE INDEX file_change__file_id__revn__idx
     ON file_change (file_id, revn);
   CREATE INDEX file_change__locked_by__idx
     ON file_change (locked_by) WHERE locked_by IS NOT NULL;
   CREATE INDEX file_change__profile_id__idx
     ON file_change (profile_id) WHERE profile_id IS NOT NULL;
   CREATE INDEX file_change__system_snapshots__idx
     ON file_change (file_id, created_at)
    WHERE created_by = 'system' AND deleted_at IS NULL;
   CREATE INDEX file_change__user_snapshots__idx
     ON file_change (file_id)
    WHERE label IS NOT NULL AND created_by = 'user' AND deleted_at IS NULL;")

(defn- run-migration!
  [conn]
  (let [sql (slurp (io/resource "app/migrations/sql/0158-partition-file-change.sql"))]
    (db/exec! conn [sql])))

(t/deftest large-table-guard-points-to-the-unified-runbook
  (let [sql (slurp (io/resource "app/migrations/sql/0158-partition-file-change.sql"))]
    (t/is (str/includes? sql "OR (SELECT reltuples FROM pg_class WHERE oid = 'file_change'::regclass) > 2000000"))
    (t/is (str/includes? sql "pg_total_relation_size('file_change'::regclass) > 10::bigint * 1024 * 1024 * 1024"))
    (t/is (str/includes? sql "follow operations/2.20.0-unified.md"))))

(t/deftest copies-the-rows-into-the-partitioned-table
  ;; The migration runs in its own schema, with the shape of the table before
  ;; it: the run below is the only place where its INSERT..SELECT runs with
  ;; rows, so a swapped column or a wrong `kind` fails here and not on a real
  ;; instance.
  (let [schema     (str "test_0158_" (subs (str (uuid/next)) 0 8))
        fid        (uuid/next)
        snap-id    (uuid/next)
        rev-id     (uuid/next)
        created-at (ct/in-past "2h")
        updated-at (ct/in-past "1h")
        deleted-at (ct/in-past "30m")
        snap-data  (blob/encode {:snapshot 1})
        rev-changes (blob/encode [{:type :add-obj :id (uuid/next)}])]

    (db/tx-run! th/*pool*
                (fn [{:keys [::db/conn]}]
                  ;; the schema is dropped before the commit, and a failure
                  ;; rolls the whole transaction back: nothing is left behind
                  (db/exec! conn [(str "CREATE SCHEMA " schema)])
                  (db/exec! conn [(str "SET LOCAL search_path TO " schema)])
                  (db/exec! conn [sql:old-schema])

                  (db/insert! conn :file {:id fid})

                  (db/insert! conn :file-change
                              {:id           snap-id
                               :file-id      fid
                               :revn         1
                               :data         snap-data
                               :label        "v1"
                               :version      1
                               :created-by   "user"
                               :created-at   created-at
                               :updated-at   updated-at
                               :deleted-at   deleted-at
                               ;; a row that still carries the dead columns
                               :data-ref-id  (uuid/next)
                               :data-backend "legacy-db"})

                  (db/insert! conn :file-change
                              {:id         rev-id
                               :file-id    fid
                               :revn       2
                               :changes    rev-changes
                               :created-at created-at
                               :updated-at updated-at})

                  (run-migration! conn)

                  (let [rows     (db/exec! conn ["SELECT id, revn, kind, label, data, changes,
                                                         created_at, updated_at, deleted_at, created_by
                                                    FROM file_change
                                                   ORDER BY revn"])
                        snapshot (first rows)
                        revision (second rows)
                        legacy   (db/exec! conn ["SELECT id, revn, data, changes
                                                    FROM file_change_legacy
                                                   ORDER BY revn"])]

                    (t/testing "both rows are in the partitioned table"
                      (t/is (= 2 (count rows)))
                      (t/is (= [1 2] (mapv :revn rows))))

                    (t/testing "the labelled row is a snapshot with its payload"
                      (t/is (= 1 (:kind snapshot)))
                      (t/is (= "v1" (:label snapshot)))
                      (t/is (= "user" (:created-by snapshot)))
                      (t/is (= (seq snap-data) (seq ^bytes (:data snapshot))))
                      (t/is (nil? (:changes snapshot)))
                      (t/is (= (inst-ms created-at) (inst-ms (:created-at snapshot))))
                      (t/is (= (inst-ms updated-at) (inst-ms (:updated-at snapshot))))
                      (t/is (= (inst-ms deleted-at) (inst-ms (:deleted-at snapshot)))))

                    (t/testing "the unlabelled row is a revision with its changes"
                      (t/is (= 2 (:kind revision)))
                      (t/is (nil? (:label revision)))
                      (t/is (= (seq rev-changes) (seq ^bytes (:changes revision))))
                      (t/is (nil? (:data revision)))
                      (t/is (= (inst-ms created-at) (inst-ms (:created-at revision)))))

                    (t/testing "the legacy table keeps the rows for the rollback"
                      (t/is (= 2 (count legacy)))
                      (t/is (= [snap-id rev-id] (mapv :id legacy)))
                      (t/is (= (seq snap-data)
                               (seq ^bytes (:data (first legacy)))))
                      (t/is (= (seq rev-changes)
                               (seq ^bytes (:changes (second legacy)))))))

                  (t/testing "the legacy table no longer points at file"
                    ;; Its foreign key on `file_id` is `NO ACTION`: while the table has
                    ;; rows, the objects GC cannot delete the files they point to. The
                    ;; migration drops that one and keeps the two `ON DELETE SET NULL` ones.
                    (t/is (= ["file_change_locked_by_fkey_legacy"
                              "file_change_profile_id_fkey_legacy"]
                             (->> (db/exec! conn ["SELECT con.conname AS name
                                                       FROM pg_constraint con
                                                      WHERE con.conrelid = 'file_change_legacy'::regclass
                                                        AND con.contype = 'f'
                                                      ORDER BY con.conname"])
                                  (mapv :name)))))

                  (t/testing "the dead columns are not carried over"
                    ;; The old row carried `data_ref_id` and `data_backend`;
                    ;; the new table has no such columns.
                    (t/is (= []
                             (->> (db/exec! conn ["SELECT attname AS name
                                                     FROM pg_attribute
                                                    WHERE attrelid = 'file_change'::regclass
                                                      AND attnum > 0 AND NOT attisdropped
                                                      AND attname IN ('data_ref_id', 'data_backend')"])
                                  (mapv :name)))))

                  (t/testing "kind stays nullable so a rollback keeps writing"
                    ;; The previous version inserts without `kind`: the column
                    ;; must accept NULL, like the runbook's staging column.
                    (t/is (false? (:notnull (db/exec-one! conn ["SELECT attnotnull AS notnull
                                                                   FROM pg_attribute
                                                                  WHERE attrelid = 'file_change'::regclass
                                                                    AND attname = 'kind'"]))))
                    (let [rb-id (uuid/next)]
                      (db/insert! conn :file-change {:id rb-id :file-id fid :revn 99})
                      (t/is (nil? (:kind (db/exec-one! conn ["SELECT kind
                                                               FROM file_change
                                                              WHERE file_id = ? AND id = ?"
                                                             fid rb-id]))))))

                  (db/exec! conn [(str "DROP SCHEMA " schema " CASCADE")])))))

(t/deftest drops-the-legacy-table-when-it-is-empty
  ;; On a new instance there is nothing to keep: the migration leaves no
  ;; legacy table behind. The relation is asserted on its own, so a missing
  ;; table can never pass for a clean one.
  (let [schema (str "test_0158_empty_" (subs (str (uuid/next)) 0 8))]
    (db/tx-run! th/*pool*
                (fn [{:keys [::db/conn]}]
                  (db/exec! conn [(str "CREATE SCHEMA " schema)])
                  (db/exec! conn [(str "SET LOCAL search_path TO " schema)])
                  (db/exec! conn [sql:old-schema])

                  (run-migration! conn)

                  (t/is (-> (db/exec-one! conn ["SELECT to_regclass('file_change_legacy') IS NULL AS empty"])
                            :empty)
                        "the empty legacy table is dropped")

                  (db/exec! conn [(str "DROP SCHEMA " schema " CASCADE")])))))

;; --- Migration 0160

(def ^:private uniqueness-step "0160-ensure-file-change-kind-and-revision-uniqueness")

(defn- run-0160-branch-block
  [conn block]
  (let [sql     (slurp (io/resource (str "app/migrations/sql/" uniqueness-step ".sql")))
        pattern (re-pattern (str "(?s)-- BEGIN BRANCH " block "\n(.*?)-- END BRANCH " block))
        body    (second (re-find pattern sql))]
    (assert (some? body) (str "Missing branch " block " block in 0160"))
    (db/exec! conn [body])))

(defn- run-0160-preparation
  [conn]
  (run-0160-branch-block conn "PREPARATION"))

(defn- with-schema
  [schema f]
  (with-open [conn (db/open th/*pool*)]
    (db/exec! conn [(str "SET search_path TO " schema)])
    (try
      (f conn)
      (finally
        (db/exec! conn ["RESET search_path"])))))

(defn- migrate
  [conn step-names]
  (mg/migrate! conn {:name "main"
                     :steps (filterv #(contains? step-names (:name %)) migrations/migrations)}))

(defn- with-pre-0160-schema
  [f]
  (let [schema (str "test_0160_" (subs (str (uuid/next)) 0 8))]
    (db/exec! th/*pool* [(str "CREATE SCHEMA " schema)])
    (try
      (with-schema schema
        (fn [conn]
          (db/exec! conn [sql:old-schema])
          (mg/setup! conn)
          (migrate conn #{"0141-add-file-data-table.sql"
                          "0158-partition-file-change"})
          ;; Keep this connection checked out while the migrator uses another
          ;; one. Setup and inspection see only committed state.
          (f conn schema)))
      (finally
        (db/exec! th/*pool* [(str "DROP SCHEMA " schema " CASCADE")])))))

(defn- seed-change
  [conn file-id params]
  (let [id      (uuid/next)
        payload (blob/encode {:file-change-id id})
        instant (ct/inst "2025-01-01T12:34:56Z")
        expires (ct/in-past "2h")
        row     (merge {:id id :file-id file-id :revn 1
                        :created-at instant :updated-at instant
                        :deleted-at expires
                        :changes payload}
                       params)]
    (db/insert! conn :file-change row)
    (db/insert! conn :file-data {:id id :file-id file-id
                                 :type (if (some? (:label row)) "snapshot" "revision")
                                 :backend "db" :data payload
                                 :deleted-at expires})
    id))

(defn- get-0160-state
  [conn]
  {:rows (db/exec! conn ["SELECT id, kind, (to_jsonb(c) - 'kind' - 'branch_id')::text AS data
                           FROM file_change AS c WHERE revn = 1 ORDER BY id"])
   :row-count (:total (db/exec-one! conn ["SELECT count(*) AS total FROM file_change"]))
   :payloads (db/exec! conn ["SELECT to_jsonb(d)::text AS data FROM file_data AS d ORDER BY id"])
   :kind-columns (db/exec! conn ["SELECT t.relid::text AS relation, a.attnotnull, a.atthasdef,
                                         pg_get_constraintdef(c.oid) AS check_definition, c.convalidated
                                    FROM pg_partition_tree('file_change') AS t
                                    JOIN pg_attribute AS a ON a.attrelid = t.relid AND a.attname = 'kind'
                               LEFT JOIN pg_constraint AS c ON c.conrelid = t.relid
                                     AND c.conname = 'file_change_kind_check'
                                ORDER BY t.relid::text"])
   :index (:name (db/exec-one! conn ["SELECT to_regclass('file_change__file_id__branch_id__kind__revn__idx')::text AS name"]))
   :branch-table (:name (db/exec-one! conn ["SELECT to_regclass('file_branch')::text AS name"]))
   :branch-triggers (db/exec! conn ["SELECT tgname AS name
                                      FROM pg_trigger
                                     WHERE tgrelid = 'file'::regclass AND NOT tgisinternal
                                     ORDER BY tgname"])
   :registry (db/exec! conn ["SELECT module, step FROM migrations ORDER BY module, step"])})

(defn- seed-equivalent-snapshot
  [conn {:keys [id revn version data migrations features]} profile-id kind]
  (let [snapshot-id (uuid/next)]
    (db/insert! conn :file-change
                {:id snapshot-id :file-id id :revn revn :kind kind
                 :label "Manual version" :created-by "user" :profile-id profile-id
                 :version version :features (db/create-array conn "text" features)
                 :migrations (db/create-array conn "text" migrations)})
    (db/insert! conn :file-data
                {:id snapshot-id :file-id id :type "snapshot"
                 :backend "db" :data (blob/encode data)})
    snapshot-id))

(defn- check-pre-0160-snapshot-writer
  [kinds check-result]
  (with-pre-0160-schema
    (fn [conn schema]
      ;; The writer reads the storage pointer even for a DB payload.
      (db/exec! conn ["CREATE TABLE storage_object (id uuid PRIMARY KEY)"])
      (migrate conn #{"0159-add-file-data-storage-object-id"})
      (let [file-id    (uuid/next)
            profile-id (uuid/next)
            file       {:id file-id :revn 1 :vern 0 :version cfd/version
                        :data (ctf/make-file-data file-id)
                        :features #{"components/v2"}
                        :migrations fmg/available-migrations}
            _          (db/insert! conn :file {:id file-id})
            _          (db/insert! conn :profile {:id profile-id})
            ids        (mapv #(seed-equivalent-snapshot conn file profile-id %) kinds)
            _          (run-0160-preparation conn)
            before     (get-0160-state conn)]
        (t/is (seq (:kind-columns before)))
        (t/is (every? (comp false? :attnotnull) (:kind-columns before)))
        (t/is (nil? (:index before)))
        (t/is (= (zipmap ids kinds) (into {} (map (juxt :id :kind)) (:rows before))))
        (t/is (= (count ids) (:row-count before) (count (:payloads before))))
        (let [out (th/try-on!
                   (db/tx-run! conn
                               (fn [cfg]
                                 (t/is (= {:schema schema :path schema}
                                          (db/exec-one! cfg ["SELECT current_schema() AS schema,
                                                                     current_setting('search_path') AS path"])))
                                 (t/is (= file-id
                                          (:id (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE"
                                                                  file-id]))))
                                 (fsnap/create cfg file {:created-by "user"
                                                         :profile-id profile-id
                                                         :label "Try to save the same state"}))))]
          (check-result ids out))
        (t/is (= before (get-0160-state conn)))))))

(t/deftest the-snapshot-writer-reuses-a-manual-version-with-null-kind
  (check-pre-0160-snapshot-writer
   [nil]
   (fn [[snapshot-id] out]
     (t/is (th/success? out))
     (t/is (= {:id snapshot-id :snapshot-result :existing :label "Manual version"}
              (select-keys (:result out) [:id :snapshot-result :label]))))))

(t/deftest the-snapshot-writer-refuses-ambiguous-or-inconsistent-legacy-slots
  (doseq [[description kinds] [["two equivalent manual snapshots" [1 1]]
                               ["an equivalent labelled row with revision kind" [2]]]]
    (t/testing description
      (check-pre-0160-snapshot-writer
       kinds
       (fn [_ out]
         (t/is (= :snapshot-version-conflict (th/ex-code (:error out))))
         (t/is (nil? (:result out))))))))

(defn- run-0160
  [schema]
  (with-schema schema #(migrate % #{uniqueness-step})))

(defn- rejected-sqlstate
  [f]
  (try
    (f)
    nil
    (catch java.sql.SQLException cause
      (.getSQLState cause))))

(defn- assert-0160-rejected
  [conn schema sqlstate]
  (let [before (get-0160-state conn)
        actual (rejected-sqlstate #(run-0160 schema))]
    (t/is (= sqlstate actual))
    (t/is (= before (get-0160-state conn)))))

(t/deftest makes-kinds-mandatory-without-changing-other-history-data
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id (uuid/next)
            other   (uuid/next)]
        (db/insert! conn :file {:id file-id})
        (db/insert! conn :file {:id other})
        (let [snapshot (seed-change conn file-id {:label "Version"})
              revision (seed-change conn file-id {})
              explicit (seed-change conn other {:kind 2})
              before   (get-0160-state conn)]
          (t/is (= {snapshot nil revision nil explicit 2}
                   (into {} (map (juxt :id :kind)) (:rows before))))
          (run-0160 schema)
          (let [after (get-0160-state conn)]
            (t/is (= {snapshot 1 revision 2 explicit 2}
                     (into {} (map (juxt :id :kind)) (:rows after))))
            (t/is (= (mapv #(dissoc % :kind) (:rows before))
                     (mapv #(dissoc % :kind) (:rows after))))
            (t/is (= (:row-count before) (:row-count after)))
            (t/is (= (:payloads before) (:payloads after)))
            (t/is (= 17 (count (:kind-columns after))))
            (t/is (every? :attnotnull (:kind-columns after)))
            (t/is (= "file_change__file_id__branch_id__kind__revn__idx" (:index after)))
            (t/is (every? #(= uuid/zero (:branch-id %))
                          (db/exec! conn ["SELECT branch_id FROM file_change"])))
            (t/is (= (conj (:registry before) {:module "main" :step uniqueness-step})
                     (:registry after)))))))))

(t/deftest creates-default-branches-for-trashed-and-history-free-files
  (with-pre-0160-schema
    (fn [conn schema]
      (let [created  (ct/inst "2025-01-01T12:34:56Z")
            modified (ct/inst "2025-02-01T01:02:03Z")
            active   (uuid/next)
            trashed  (uuid/next)
            new-id   (uuid/next)]
        (db/insert! conn :file {:id active :revn 42 :vern 17 :created-at created :modified-at modified})
        (db/insert! conn :file {:id trashed :revn 9 :vern 3 :created-at created
                                :modified-at modified :deleted-at modified})
        (run-0160 schema)
        (db/insert! conn :file {:id new-id :revn 5 :vern 2 :created-at created :modified-at modified})
        (let [rows (db/exec! conn ["SELECT * FROM file_branch"])]
          (t/is (= #{active trashed new-id} (set (map :file-id rows))))
          (t/is (= {active [42 17] trashed [9 3] new-id [5 2]}
                   (into {} (map (fn [{:keys [file-id revn vern]}] [file-id [revn vern]])) rows)))
          (t/is (every? #(and (= uuid/zero (:id %))
                              (= "main" (:name %))
                              (= created (:created-at %))
                              (= modified (:modified-at %))
                              (every? nil? ((juxt :parent-change-id :created-by :deleted-at :description) %)))
                        rows)))))))

(defn- get-main-branch
  [conn file-id]
  (db/exec-one! conn ["SELECT *, ctid::text AS tuple_id FROM file_branch WHERE file_id = ? AND id = ?"
                      file-id uuid/zero]))

(defn- get-database-clock
  [conn]
  (:now (db/exec-one! conn ["SELECT clock_timestamp() AS now"])))

(t/deftest main-tracks-real-head-changes-without-rewriting-its-metadata
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id   (uuid/next)
            sibling   {:file-id file-id :id (uuid/next)}
            main      {:file-id file-id :id uuid/zero}
            old-clock (ct/inst "2000-01-01T00:00:00Z")]
        (db/insert! conn :file {:id file-id :revn 30 :vern 20 :modified-at old-clock})
        (run-0160 schema)
        (db/insert! conn :file-branch (assoc sibling :name "Draft" :revn 27 :vern 19))
        (db/update! conn :file-branch {:description "A saved description"} main)
        (let [initial       (get-main-branch conn file-id)
              draft         (db/get conn :file-branch sibling)
              before        (get-database-clock conn)]
          (db/update! conn :file {:revn 31 :modified-at old-clock} {:id file-id})
          (let [changed (get-main-branch conn file-id)
                after   (get-database-clock conn)]
            (t/is (= [31 20] ((juxt :revn :vern) changed)))
            (t/is (<= (compare before (:modified-at changed)) 0))
            (t/is (<= (compare (:modified-at changed) after) 0))
            (t/is (= (select-keys initial [:name :created-at :description])
                     (select-keys changed [:name :created-at :description]))))
          (db/update! conn :file {:vern 2} {:id file-id})
          (let [versioned (get-main-branch conn file-id)]
            (t/is (= [31 2] ((juxt :revn :vern) versioned)))
            (db/update! conn :file {:revn 31 :vern 2} {:id file-id})
            (t/is (= versioned (get-main-branch conn file-id)) "An unchanged pair does not write a tuple")
            (db/update! conn :file {:deleted-at (get-database-clock conn)} {:id file-id})
            (t/is (= versioned (get-main-branch conn file-id)) "Trashing a file does not change the branch")
            (db/tx-run! {::db/conn conn ::db/rollback true}
                        (fn [{:keys [::db/conn]}]
                          (db/update! conn :file {:revn 32 :vern 0} {:id file-id})
                          (let [source (db/exec-one! conn ["SELECT revn, vern FROM file WHERE id = ?" file-id])]
                            (t/is (= {:revn 32 :vern 0} source))
                            (t/is (= source (select-keys (get-main-branch conn file-id) [:revn :vern]))))))
            (t/is (= {:revn 31 :vern 2}
                     (db/exec-one! conn ["SELECT revn, vern FROM file WHERE id = ?" file-id])))
            (t/is (= versioned (get-main-branch conn file-id))))
          (t/is (= draft (db/get conn :file-branch sibling))))))))

(defn- await-prefill
  [operation]
  (let [result (deref operation 15000 ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "Timed out waiting for the main branch prefill" {})))
    result))

(t/deftest a-stale-prefill-cannot-overwrite-a-head-created-by-a-writer
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id   (uuid/next)
            old-clock (ct/inst "2000-01-01T00:00:00Z")]
        (db/insert! conn :file {:id file-id :revn 9 :vern 4 :modified-at old-clock})
        (run-0160-preparation conn)
        (let [start       (promise)
              prefill-pid (promise)
              prefill     (future
                            (when (await-prefill start)
                              (with-schema schema
                                (fn [conn]
                                  (db/tx-run! conn
                                              (fn [{:keys [::db/conn]}]
                                                (db/exec! conn ["SET TRANSACTION ISOLATION LEVEL READ COMMITTED"])
                                                (db/exec! conn ["SET LOCAL statement_timeout TO '15s'"])
                                                (deliver prefill-pid (:pid (db/exec-one! conn ["SELECT pg_backend_pid() AS pid"])))
                                                (run-0160-branch-block conn "PREFILL")))))))
              written     (try
                            (db/tx-run! conn
                                        (fn [{:keys [::db/conn]}]
                                          (let [before (get-database-clock conn)]
                                            (db/update! conn :file {:revn 10 :vern 2} {:id file-id})
                                            (let [main  (get-main-branch conn file-id)
                                                  after (get-database-clock conn)]
                                              (t/is (= [10 2] ((juxt :revn :vern) main)))
                                              (t/is (<= (compare before (:modified-at main)) 0))
                                              (t/is (<= (compare (:modified-at main) after) 0))
                                              (t/is (every? nil? ((juxt :parent-change-id :created-by :deleted-at :description) main)))
                                              (deliver start true)
                                              (let [pid (await-prefill prefill-pid)]
                                                (t/is (th/wait-for
                                                       #(:blocked (db/exec-one!
                                                                   conn ["SELECT pg_backend_pid() = ANY(pg_blocking_pids(?)) AS blocked"
                                                                         pid])))))
                                              main))))
                            (finally
                              (deliver start false)
                              (await-prefill prefill)))]
          (t/is (= written (get-main-branch conn file-id))))))))

(t/deftest prepares-the-branch-column-without-rewriting-history
  (with-pre-0160-schema
    (fn [conn _schema]
      (let [file-id (uuid/next)]
        (db/insert! conn :file {:id file-id})
        (seed-change conn file-id {:kind 2})
        (let [nodes (fn [] (db/exec! conn ["SELECT pg_relation_filenode(relid) AS filenode
                                             FROM pg_partition_tree('file_change')
                                            WHERE isleaf ORDER BY relid"]))]
          (let [before (nodes)]
            (run-0160-preparation conn)
            (t/is (= before (nodes)))
            (t/is (= {:branch-id uuid/zero}
                     (db/exec-one! conn ["SELECT branch_id FROM file_change"])))))))))

(t/deftest branch-origins-protect-history-but-allow-whole-file-deletion
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id   (uuid/next)
            other-id  (uuid/next)
            snap-id   (uuid/next)
            branch-id (uuid/next)]
        (db/insert! conn :file {:id file-id})
        (db/insert! conn :file {:id other-id})
        (db/insert! conn :file-change {:file-id file-id :id snap-id :kind 1
                                       :data (blob/encode {:pages []})})
        (let [rev-id (seed-change conn file-id {:kind 2})]
          (run-0160 schema)
          (t/is (= "23503" (rejected-sqlstate
                            #(db/insert! conn :file-branch
                                         {:file-id other-id :id branch-id :name "Other"
                                          :revn 0 :vern 0 :parent-change-id snap-id}))))
          (db/insert! conn :file-branch {:file-id file-id :id branch-id :name "From snapshot"
                                         :revn 0 :vern 0 :parent-change-id snap-id})
          (db/insert! conn :file-branch {:file-id file-id :id (uuid/next) :name "From revision"
                                         :revn 0 :vern 0 :parent-change-id rev-id}))
        (t/is (= "23503" (rejected-sqlstate #(db/delete! conn :file-change {:file-id file-id :id snap-id}))))
        (db/tx-run! conn
                    (fn [{:keys [::db/conn]}]
                      (db/exec! conn ["SET CONSTRAINTS file_branch_parent_change_fkey DEFERRED"])
                      (db/delete! conn :file-change {:file-id file-id})
                      (db/delete! conn :file-data {:file-id file-id})
                      (db/delete! conn :file {:id file-id})))
        (t/is (empty? (db/query conn :file-branch {:file-id file-id})))
        (t/is (empty? (db/query conn :file-change {:file-id file-id})))))))

(t/deftest deleting-a-creator-clears-the-reference-without-changing-the-branch
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id    (uuid/next)
            profile-id (uuid/next)
            branch     {:id (uuid/next) :file-id file-id}]
        (db/insert! conn :file {:id file-id})
        (db/insert! conn :profile {:id profile-id})
        (run-0160 schema)
        (db/insert! conn :file-branch (assoc branch :name "Draft" :revn 27 :vern 19 :created-by profile-id))
        (let [before (db/get conn :file-branch branch)]
          (t/is (= profile-id (:created-by before)))
          (db/delete! conn :profile {:id profile-id})
          (t/is (= (dissoc before :created-by) (db/get conn :file-branch branch))))))))

(t/deftest duplicate-revisions-and-snapshots-roll-back-the-backfill-and-registry
  (doseq [[kind label] [[2 nil] [1 "Version"]]]
    (t/testing (if label "duplicate snapshots" "duplicate revisions")
      (with-pre-0160-schema
        (fn [conn schema]
          (let [file-id (uuid/next)]
            (db/insert! conn :file {:id file-id})
            (seed-change conn file-id {:kind kind :label label})
            (seed-change conn file-id {:label label})
            (assert-0160-rejected conn schema "23505")))))))

(t/deftest inline-data-classifies-only-rows-without-a-kind
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id (uuid/next)
            data    (blob/encode {:legacy true})]
        (db/insert! conn :file {:id file-id})
        (db/insert! conn :file-change {:file-id file-id :revn 1 :data data})
        (seed-change conn file-id {:revn 1 :kind 2})
        (seed-change conn file-id {:revn 2 :kind 2 :data data})
        (run-0160 schema)
        (let [rows (db/exec! conn ["SELECT revn, kind, label IS NULL AS unlabelled FROM file_change WHERE file_id = ?
                                   ORDER BY revn, kind" file-id])]
          (t/is (= [{:revn 1 :kind 1 :unlabelled true}
                    {:revn 1 :kind 2 :unlabelled true}
                    {:revn 2 :kind 2 :unlabelled true}]
                   rows)))))))

(t/deftest stopped-instance-upgrade-has-no-file-change-size-limit
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id (uuid/next)]
        (db/insert! conn :file {:id file-id})
        (let [revision (seed-change conn file-id {})]
          ;; Keep over 64 MiB of uncompressed TOAST data in one partition.
          (db/exec! conn ["ALTER TABLE file_change ALTER COLUMN data SET STORAGE EXTERNAL"])
          (db/exec! conn ["INSERT INTO file_change (file_id, revn, kind, data)
                           SELECT ?, revn, 1, decode(repeat('ff', 1024 * 1024), 'hex')
                             FROM generate_series(2, 66) AS revn" file-id])
          (run-0160 schema)
          (t/is (= 2 (:kind (db/get conn :file-change
                                    {:file-id file-id :id revision}
                                    {::db/remove-deleted false})))))))))

(t/deftest migration-backfills-snapshots-and-retires-only-unpaired-revisions
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id      (uuid/next)
            snapshot-id  (uuid/next)
            legacy-id    (uuid/next)
            snapshot     (blob/encode {:pages []})
            redo         (blob/encode [{:type :del-page :id (uuid/next)}])
            created-at   (ct/inst "2025-01-01T12:34:56Z")
            modified-at  (ct/inst "2025-01-01T12:35:00Z")
            deleted-at   (ct/inst "2025-01-01T13:34:56Z")
            common       {:file-id file-id :created-at created-at
                          :updated-at modified-at :deleted-at deleted-at}
            get-payload  (fn [id]
                           (db/get conn :file-data {:file-id file-id :id id}
                                   {::db/remove-deleted false}))]
        (db/insert! conn :file {:id file-id})
        (db/insert! conn :file-change (assoc common :id snapshot-id :kind 1 :data snapshot))
        (db/insert! conn :file-change (assoc common :id legacy-id :changes redo))
        (let [revision-id (seed-change conn file-id {:kind 2})
              before      (get-payload revision-id)]
          (run-0160 schema)
          (let [snap (get-payload snapshot-id)]
            (t/is (= "snapshot" (:type snap)))
            (t/is (= (vec snapshot) (vec (:data snap))))
            (t/is (= {:created-at created-at :modified-at modified-at
                      :deleted-at deleted-at :backend "db"}
                     (select-keys snap [:created-at :modified-at :deleted-at :backend]))))
          (t/is (= (update before :data vec)
                   (update (get-payload revision-id) :data vec)))
          (t/is (= [{:id snapshot-id :kind 1} {:id revision-id :kind 2}]
                   (db/exec! conn ["SELECT id, kind FROM file_change WHERE file_id = ? ORDER BY kind" file-id])))
          (t/is (= [{:id snapshot-id :type "snapshot"} {:id revision-id :type "revision"}]
                   (db/exec! conn ["SELECT id, type FROM file_data WHERE file_id = ? ORDER BY type DESC" file-id]))))))))

(t/deftest missing-snapshot-without-source-bytes-rolls-back-migration-and-retirement
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id (uuid/next)]
        (db/insert! conn :file {:id file-id})
        (seed-change conn file-id {:kind 2 :revn 2})
        (db/insert! conn :file-change {:file-id file-id :kind 2 :revn 1
                                       :changes (blob/encode [])})
        (db/insert! conn :file-change {:file-id file-id :kind 1 :revn 4})
        (assert-0160-rejected conn schema "23503")))))

(t/deftest a-matching-key-with-the-wrong-payload-type-rolls-back-migration
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id (uuid/next)
            id      (uuid/next)
            bytes   (blob/encode {:pages []})]
        (db/insert! conn :file {:id file-id})
        (db/insert! conn :file-change {:file-id file-id :id id :label "Snapshot" :revn 1})
        (db/insert! conn :file-data {:file-id file-id :id id :type "fragment"
                                     :backend "db" :data bytes})
        (assert-0160-rejected conn schema "23514")))))

(t/deftest a-revision-paired-with-the-wrong-type-is-not-retired
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id (uuid/next)
            id      (uuid/next)
            bytes   (blob/encode [])]
        (db/insert! conn :file {:id file-id})
        (db/insert! conn :file-change {:file-id file-id :id id :kind 2 :changes bytes})
        (db/insert! conn :file-data {:file-id file-id :id id :type "fragment"
                                     :backend "db" :data bytes})
        (assert-0160-rejected conn schema "23514")))))
