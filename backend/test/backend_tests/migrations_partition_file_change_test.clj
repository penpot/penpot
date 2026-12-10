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
  "CREATE TABLE file (id uuid PRIMARY KEY);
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
  {:rows (db/exec! conn ["SELECT id, kind, (to_jsonb(c) - 'kind')::text AS data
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
   :index (:name (db/exec-one! conn ["SELECT to_regclass('file_change__file_id__kind__revn__idx')::text AS name"]))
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
                                 (fsnap/create! cfg file {:created-by "user"
                                                          :profile-id profile-id
                                                          :label "Try to save the same state"
                                                          :reuse-existing true}))))]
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

(defn- assert-0160-rejected
  [conn schema sqlstate]
  (let [before (get-0160-state conn)
        actual (try
                 (run-0160 schema)
                 nil
                 (catch java.sql.SQLException cause
                   (.getSQLState cause)))]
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
            (t/is (= "file_change__file_id__kind__revn__idx" (:index after)))
            (t/is (= (conj (:registry before) {:module "main" :step uniqueness-step})
                     (:registry after)))))))))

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

(t/deftest inconsistent-kind-rolls-back-without-changing-history-or-the-registry
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id (uuid/next)]
        (db/insert! conn :file {:id file-id})
        (seed-change conn file-id {})
        (seed-change conn file-id {:kind 2 :label "Wrong kind"})
        (assert-0160-rejected conn schema "23514")))))

(t/deftest oversized-history-is-rejected-before-checking-or-changing-its-rows
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id (uuid/next)]
        (db/insert! conn :file {:id file-id})
        (seed-change conn file-id {})
        (seed-change conn file-id {:kind 2 :label "Wrong kind"})
        ;; EXTERNAL prevents compression: just over 64 MiB of TOAST data
        ;; trips the aggregate size guard with only a few rows in one leaf.
        (db/exec! conn ["ALTER TABLE file_change ALTER COLUMN data SET STORAGE EXTERNAL"])
        (db/exec! conn ["INSERT INTO file_change (file_id, revn, kind, data)
                         SELECT ?, revn, 2, decode(repeat('ff', 1024 * 1024), 'hex')
                           FROM generate_series(2, 66) AS revn" file-id])
        (assert-0160-rejected conn schema "54000")))))

(t/deftest oversized-history-is-rejected-before-taking-the-table-lock
  ;; The size guard runs before the exclusive lock. A leaf held by another
  ;; session makes the old order fail with 55P03 at the lock; with the guard
  ;; first the table is measured, found too large and rejected with 54000.
  (with-pre-0160-schema
    (fn [conn schema]
      (let [file-id (uuid/next)]
        (db/insert! conn :file {:id file-id})
        (seed-change conn file-id {})
        ;; EXTERNAL prevents compression: just over 64 MiB of TOAST data
        ;; trips the aggregate size guard with only a few rows in one leaf.
        (db/exec! conn ["ALTER TABLE file_change ALTER COLUMN data SET STORAGE EXTERNAL"])
        (db/exec! conn ["INSERT INTO file_change (file_id, revn, kind, data)
                         SELECT ?, revn, 2, decode(repeat('ff', 1024 * 1024), 'hex')
                           FROM generate_series(2, 66) AS revn" file-id])
        (db/transact! conn
                      (fn [conn]
                        (db/exec! conn ["LOCK TABLE file_change_00 IN ACCESS SHARE MODE"])
                        (assert-0160-rejected conn schema "54000")))))))

(t/deftest a-busy-leaf-aborts-the-migration-and-registration
  (with-pre-0160-schema
    (fn [conn schema]
      (db/transact! conn
                    (fn [conn]
                      (db/exec! conn ["LOCK TABLE file_change_00 IN ACCESS SHARE MODE"])
                      (assert-0160-rejected conn schema "55P03"))))))
