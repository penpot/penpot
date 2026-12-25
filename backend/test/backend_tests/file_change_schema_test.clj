;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-change-schema-test
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- query
  "Runs a query that returns a single value and returns it."
  [sql & params]
  (-> (db/exec! th/*pool* (into [sql] params))
      first
      (vals)
      first))

(defn- partition-names
  []
  (->> (db/exec! th/*pool* ["SELECT c.relname AS name
                               FROM pg_class c
                               JOIN pg_partition_tree('file_change') t ON t.relid = c.oid
                              WHERE t.isleaf
                              ORDER BY c.relname"])
       (mapv :name)))

(t/deftest file-change-is-partitioned-in-sixteen-named-partitions
  (t/is (= (mapv #(format "file_change_%02d" %) (range 16))
           (partition-names))))

(t/deftest file-change-primary-key-is-file-id-and-id
  (t/is (= "PRIMARY KEY (file_id, id)"
           (query "SELECT pg_get_constraintdef(oid) AS def
                     FROM pg_constraint
                    WHERE conrelid = 'file_change'::regclass AND contype = 'p'"))))

(t/deftest file-change-has-six-foreign-keys-and-two-checks
  (t/is (= 6 (query "SELECT count(*) AS total
                        FROM pg_constraint
                       WHERE conrelid = 'file_change'::regclass AND contype = 'f'
                         AND conparentid = 0 AND convalidated")))
  (t/is (= #{"file_change_kind_check" "file_change_base_source_check"}
           (into #{} (map :conname)
                 (th/db-exec! ["SELECT conname FROM pg_constraint
                                 WHERE conrelid = 'file_change'::regclass AND contype = 'c'"])))))

(t/deftest file-change-has-the-canonical-indexes
  (t/is (= ["file_change__active_user_snapshots__idx"
            "file_change__base_source__idx"
            "file_change__deleted_at__idx"
            "file_change__file_id__branch_id__kind__revn__idx"
            "file_change__file_id__revn__idx"
            "file_change__locked_by__idx"
            "file_change__profile_id__idx"
            "file_change_pkey"]
           (->> (db/exec! th/*pool* ["SELECT indexname AS name
                                       FROM pg_indexes
                                      WHERE tablename = 'file_change'
                                        AND schemaname = current_schema()
                                      ORDER BY indexname"])
                (mapv :name)))))

(t/deftest active-user-snapshot-index-covers-the-parent-and-every-leaf
  (t/is (= 17
           (query "SELECT count(*)
                     FROM pg_partition_tree('file_change__active_user_snapshots__idx') AS t
                     JOIN pg_index AS i ON i.indexrelid = t.relid
                    WHERE i.indisvalid AND i.indisready AND i.indislive
                      AND NOT i.indisunique AND i.indnkeyatts = 1
                      AND pg_get_indexdef(i.indexrelid, 1, true) = 'file_id'
                      AND pg_get_expr(i.indpred, i.indrelid) LIKE '%(kind = 1)%'
                      AND pg_get_expr(i.indpred, i.indrelid) LIKE '%(created_by = ''user''%'
                      AND pg_get_expr(i.indpred, i.indrelid) LIKE '%(deleted_at IS NULL)%'
                      AND pg_get_expr(i.indpred, i.indrelid) NOT LIKE '%label%'"))))

(t/deftest file-change-keeps-the-data-column-and-a-kind-column
  ;; The `data` column is kept: the `legacy-db` backend reads old payloads
  ;; from it (migration 0157 moved the existing blobs). The dead
  ;; `data_ref_id`/`data_backend` columns stay gone: no code read them since
  ;; the file storage refactor.
  (t/is (= []
           (->> (db/exec! th/*pool* ["SELECT attname AS name
                                     FROM pg_attribute
                                    WHERE attrelid = 'file_change'::regclass
                                      AND attnum > 0 AND NOT attisdropped
                                      AND attname IN ('data_ref_id', 'data_backend')"])
                (mapv :name))))
  (t/is (= ["bytea"]
           (->> (db/exec! th/*pool* ["SELECT pg_catalog.format_type(atttypid, atttypmod) AS type
                                     FROM pg_attribute
                                    WHERE attrelid = 'file_change'::regclass
                                      AND attname = 'data'"])
                (mapv :type)))))

(t/deftest file-change-requires-a-valid-kind-on-the-parent-and-every-leaf
  (t/is (= 17
           (query "SELECT count(*)
                     FROM pg_partition_tree('file_change') AS t
                     JOIN pg_attribute AS a ON a.attrelid = t.relid
                     JOIN pg_constraint AS c ON c.conrelid = t.relid
                    WHERE a.attname = 'kind'
                      AND a.atttypid = 'smallint'::regtype
                      AND a.attnotnull AND NOT a.atthasdef
                      AND c.conname = 'file_change_kind_check'
                      AND c.contype = 'c' AND c.convalidated"))))

(t/deftest unique-revision-index-covers-the-parent-and-every-leaf
  (t/is (= 17
           (query "SELECT count(*)
                     FROM pg_partition_tree('file_change__file_id__branch_id__kind__revn__idx') AS t
                     JOIN pg_index AS i ON i.indexrelid = t.relid
                     JOIN pg_class AS c ON c.oid = t.relid
                     JOIN pg_am AS am ON am.oid = c.relam
                    WHERE am.amname = 'btree'
                      AND i.indisunique AND i.indimmediate
                      AND i.indisvalid AND i.indisready AND i.indislive
                      AND i.indpred IS NULL AND i.indexprs IS NULL
                      AND i.indnatts = 4 AND i.indnkeyatts = 4
                      AND pg_get_indexdef(i.indexrelid, 1, true) = 'file_id'
                      AND pg_get_indexdef(i.indexrelid, 2, true) = 'branch_id'
                      AND pg_get_indexdef(i.indexrelid, 3, true) = 'kind'
                      AND pg_get_indexdef(i.indexrelid, 4, true) = 'revn'"))))

(t/deftest base-source-foreign-key-is-validated-and-initially-immediate-on-every-partition
  (t/is (= 17
           (query "SELECT count(*)
                     FROM pg_partition_tree('file_change') AS t
                     JOIN pg_constraint AS c ON c.conrelid = t.relid
                    WHERE c.contype = 'f' AND c.confrelid = 'file_change'::regclass
                       AND c.conname = 'file_change_base_source_fkey'
                      AND c.convalidated AND c.condeferrable AND NOT c.condeferred
                      AND c.confdeltype = 'a'
                      AND pg_get_constraintdef(c.oid) =
                           'FOREIGN KEY (file_id, base_source_change_id) REFERENCES file_change(file_id, id) DEFERRABLE'"))))

(t/deftest base-source-and-historical-vern-are-nullable-without-defaults-on-every-partition
  (t/is (= 34
           (query "SELECT count(*)
                      FROM pg_partition_tree('file_change') AS t
                      JOIN pg_attribute AS a ON a.attrelid = t.relid
                     WHERE NOT a.attnotnull AND NOT a.atthasdef
                       AND ((a.attname = 'base_source_change_id' AND a.atttypid = 'uuid'::regtype) OR
                            (a.attname = 'vern' AND a.atttypid = 'integer'::regtype))"))))

(t/deftest base-source-dependency-index-is-partial-on-every-partition
  (t/is (= 17
           (query "SELECT count(*)
                      FROM pg_partition_tree('file_change__base_source__idx') AS t
                     JOIN pg_index AS i ON i.indexrelid = t.relid
                     JOIN pg_class AS c ON c.oid = t.relid
                     JOIN pg_am AS am ON am.oid = c.relam
                    WHERE am.amname = 'btree' AND NOT i.indisunique
                      AND i.indisvalid AND i.indisready AND i.indislive
                      AND i.indexprs IS NULL
                      AND i.indnatts = 2 AND i.indnkeyatts = 2
                      AND pg_get_indexdef(i.indexrelid, 1, true) = 'file_id'
                       AND pg_get_indexdef(i.indexrelid, 2, true) = 'base_source_change_id'
                       AND pg_get_expr(i.indpred, i.indrelid) = '(base_source_change_id IS NOT NULL)'"))))

(t/deftest branch-catalog-matches-file-change-partition-bounds
  (letfn [(bounds [table]
            (db/exec! th/*pool* ["SELECT pg_get_expr(c.relpartbound, c.oid) AS bounds
                                   FROM pg_partition_tree(?::regclass) AS t
                                   JOIN pg_class AS c ON c.oid = t.relid
                                  WHERE t.isleaf ORDER BY c.relname"
                                 table]))]
    (t/is (= 16 (count (bounds "file_branch"))))
    (t/is (= (bounds "file_change") (bounds "file_branch")))
    (t/is (= "PRIMARY KEY (file_id, id)"
             (query "SELECT pg_get_constraintdef(oid)
                       FROM pg_constraint
                       WHERE conrelid = 'file_branch'::regclass AND contype = 'p'")))))

(t/deftest branch-catalog-keeps-the-column-order-on-the-parent-and-every-leaf
  (let [expected (str "file_id, id, revn, created_at, modified_at, deleted_at, vern, "
                      "branch_point_id, created_by, name, description, replay_base_revn, replay_base_vern")
        rows     (db/exec! th/*pool* ["SELECT string_agg(a.attname, ', ' ORDER BY a.attnum) AS columns
                                       FROM pg_partition_tree('file_branch') AS t
                                       JOIN pg_attribute AS a ON a.attrelid = t.relid
                                      WHERE a.attnum > 0 AND NOT a.attisdropped
                                      GROUP BY t.relid"])]
    (t/is (= 17 (count rows)))
    (t/is (= #{expected} (into #{} (map :columns) rows)))))

(t/deftest replay-base-pair-is-nullable-without-defaults-on-every-partition
  (t/is (= 34
           (query "SELECT count(*)
                     FROM pg_partition_tree('file_branch') AS t
                     JOIN pg_attribute AS a ON a.attrelid = t.relid
                    WHERE NOT a.attnotnull AND NOT a.atthasdef
                      AND ((a.attname = 'replay_base_revn' AND a.atttypid = 'bigint'::regtype) OR
                           (a.attname = 'replay_base_vern' AND a.atttypid = 'integer'::regtype))")))
  (t/is (= 17
           (query "SELECT count(*)
                     FROM pg_partition_tree('file_branch') AS t
                     JOIN pg_constraint AS c ON c.conrelid = t.relid
                    WHERE c.conname = 'file_branch_replay_base_check'
                      AND c.contype = 'c' AND c.convalidated
                      AND pg_get_expr(c.conbin, c.conrelid) =
                          '((replay_base_revn IS NULL) = (replay_base_vern IS NULL))'"))))

(defn- rejected-sqlstate
  [f]
  (try
    (f)
    nil
    (catch java.sql.SQLException cause
      (.getSQLState cause))))

(defn- insert-sqlstate
  [row]
  (rejected-sqlstate #(th/db-insert! :file-change row)))

(defn- create-history-file
  []
  (let [profile (th/create-profile* 1)]
    (:id (th/create-file* 1 {:profile-id (:id profile)
                             :project-id (:default-project-id profile)}))))

(t/deftest replay-base-revn-cannot-be-written-without-vern
  (let [key {:file-id (create-history-file) :id uuid/zero}]
    (t/is (= "23514" (rejected-sqlstate
                      #(th/db-update! :file-branch {:replay-base-revn 42 :replay-base-vern nil} key))))))

(t/deftest replay-base-vern-cannot-be-written-without-revn
  (let [key {:file-id (create-history-file) :id uuid/zero}]
    (t/is (= "23514" (rejected-sqlstate
                      #(th/db-update! :file-branch {:replay-base-revn nil :replay-base-vern 17} key))))))

(t/deftest inserts-require-an-explicit-and-known-kind
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (t/is (= "23502" (insert-sqlstate {:file-id (:id file)})))
    (t/is (= "23514" (insert-sqlstate {:file-id (:id file) :kind 3})))))

(t/deftest history-requires-a-payload-in-the-same-file-at-commit
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile) :project-id (:default-project-id profile)}
        file-id (:id (th/create-file* 1 opts))
        other   (:id (th/create-file* 2 opts))
        id      (uuid/next)]
    (th/db-insert! :file-data {:file-id other :id id :type "revision"
                               :backend "db" :data (blob/encode (th/revision-payload []))})
    (t/is (= "23503" (insert-sqlstate {:file-id file-id :id id :kind 2 :revn 42})))
    (t/is (nil? (th/db-get :file-change {:file-id file-id :id id})))))

(t/deftest history-can-be-written-before-its-payload-in-a-transaction
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        key     {:file-id file-id :id (uuid/next)}]
    (db/tx-run! th/*pool*
                (fn [{:keys [::db/conn]}]
                  (db/insert! conn :file-change (assoc key :kind 2 :revn 42))
                  (db/insert! conn :file-data (assoc key :type "revision"
                                                     :backend "db" :data (blob/encode (th/revision-payload []))))))
    (t/is (some? (th/db-get :file-change key)))
    (t/is (some? (th/db-get :file-data key)))
    (t/is (= "23503"
             (try
               (th/db-force-delete :file-data key)
               nil
               (catch java.sql.SQLException cause
                 (.getSQLState cause)))))
    (db/tx-run! th/*pool*
                (fn [{:keys [::db/conn]}]
                  (db/exec! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (db/delete! conn :file-data key)
                  (db/delete! conn :file-change key)))
    (t/is (nil? (th/db-get :file-change key)))
    (t/is (nil? (th/db-get :file-data key)))))

(defn- insert-snapshot
  [file-id]
  (th/insert-history {:file-id file-id :kind 1 :revn 41}))

(defn- insert-base-revision
  ([file-id source-id]
   (insert-base-revision file-id 42 source-id))
  ([file-id revn source-id]
   (th/insert-history {:file-id file-id :kind 2 :revn revn :base-source-change-id source-id}
                      {:type "revision"})))

(t/deftest a-revision-can-reference-a-snapshot-in-the-same-file
  (let [file-id  (create-history-file)
        snapshot (insert-snapshot file-id)
        revision (insert-base-revision file-id (:id snapshot))]
    (t/is (= (:id snapshot) (:base-source-change-id revision)))))

(t/deftest an-ordinary-revision-does-not-need-a-base-source
  (let [redo     (blob/encode [{:type :del-page :id (uuid/next)}])
        revision (th/insert-history {:file-id (create-history-file) :kind 2 :revn 42 :changes redo})]
    (t/is (nil? (:base-source-change-id revision)))
    (t/is (= (seq redo) (seq (:changes revision))))))

(t/deftest a-base-source-must-exist
  (let [file-id (create-history-file)]
    (t/is (= "23503" (rejected-sqlstate #(insert-base-revision file-id (uuid/next)))))))

(t/deftest a-base-source-must-belong-to-the-same-file
  (let [profile  (th/create-profile* 1)
        opts     {:profile-id (:id profile) :project-id (:default-project-id profile)}
        file-id  (:id (th/create-file* 1 opts))
        other    (:id (th/create-file* 2 opts))
        snapshot (insert-snapshot other)]
    (t/is (= "23503" (rejected-sqlstate #(insert-base-revision file-id (:id snapshot)))))))

(t/deftest a-base-revision-can-reference-an-ordinary-revision-in-the-same-file
  (let [file-id  (create-history-file)
        revision (th/insert-history {:file-id file-id :kind 2 :revn 41})
        base     (insert-base-revision file-id (:id revision))]
    (t/is (= (:id revision) (:base-source-change-id base)))))

(t/deftest a-snapshot-cannot-reference-a-base-source
  (let [file-id  (create-history-file)
        snapshot (insert-snapshot file-id)]
    (t/is (= "23514" (rejected-sqlstate
                      #(th/insert-history {:file-id file-id :kind 1 :revn 42
                                           :base-source-change-id (:id snapshot)}))))))

(t/deftest a-base-revision-cannot-reference-itself
  (let [file-id (create-history-file)
        id      (uuid/next)]
    (t/is (= "23514" (insert-sqlstate {:file-id file-id :id id :kind 2 :revn 42
                                       :base-source-change-id id})))))

(t/deftest a-base-revision-can-reference-another-base-revision
  (let [file-id  (create-history-file)
        snapshot (insert-snapshot file-id)
        first    (insert-base-revision file-id (:id snapshot))
        second   (insert-base-revision file-id 43 (:id first))]
    (t/is (= (:id first) (:base-source-change-id second)))))

(defn- create-referenced-snapshot
  []
  (let [file-id  (create-history-file)
        snapshot (insert-snapshot file-id)]
    (insert-base-revision file-id (:id snapshot))
    (select-keys snapshot [:file-id :id])))

(defn- rejected-delete
  [table key]
  (let [stage    (volatile! :statement)
        sqlstate (rejected-sqlstate
                  #(db/tx-run! th/*pool*
                               (fn [{:keys [::db/conn]}]
                                 (db/exec! conn ["SET LOCAL rules.deletion_protection TO off"])
                                 (db/delete! conn table key)
                                 (vreset! stage :commit))))]
    [@stage sqlstate]))

(t/deftest deleting-a-referenced-base-snapshot-fails-at-the-statement
  (let [key (create-referenced-snapshot)]
    (t/is (= [:statement "23503"] (rejected-delete :file-change key)))
    (t/is (some? (th/db-get :file-change key)))))

(t/deftest deleting-a-referenced-base-snapshot-payload-fails-at-commit
  (let [key (create-referenced-snapshot)]
    (t/is (= [:commit "23503"] (rejected-delete :file-data key)))
    (t/is (some? (th/db-get :file-data key)))))

(t/deftest a-referenced-base-snapshot-can-be-marked-for-deletion
  (let [key        (create-referenced-snapshot)
        deleted-at #inst "2025-01-01"]
    (db/tx-run! th/*pool*
                (fn [{:keys [::db/conn]}]
                  (db/update! conn :file-change {:deleted-at deleted-at} key)
                  (db/update! conn :file-data {:deleted-at deleted-at} key)))
    (t/is (= (inst-ms deleted-at)
             (inst-ms (query "SELECT deleted_at FROM file_change WHERE file_id = ? AND id = ?"
                             (:file-id key) (:id key)))))))

(t/deftest a-referenced-revision-can-only-be-purged-with-its-dependents
  (let [file-id    (create-history-file)
        source     (th/insert-history {:file-id file-id :kind 2 :revn 41})
        source-key (select-keys source [:file-id :id])
        base       (insert-base-revision file-id (:id source))
        base-key   (select-keys base [:file-id :id])
        deleted-at #inst "2025-01-01"]
    (t/is (= [:statement "23503"] (rejected-delete :file-change source-key)))
    (t/is (= [:commit "23503"] (rejected-delete :file-data source-key)))
    (th/db-update! :file-change {:deleted-at deleted-at} source-key)
    (t/is (= (inst-ms deleted-at)
             (inst-ms (query "SELECT deleted_at FROM file_change WHERE file_id = ? AND id = ?"
                             file-id (:id source)))))
    (db/tx-run! th/*pool*
                (fn [{:keys [::db/conn]}]
                  (db/exec! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (db/delete! conn :file-change base-key)
                  (db/delete! conn :file-change source-key)
                  (db/delete! conn :file-data base-key)
                  (db/delete! conn :file-data source-key)))
    (t/is (nil? (th/db-get :file-change source-key {::db/remove-deleted false})))
    (t/is (nil? (th/db-get :file-data source-key)))))

(t/deftest revision-numbers-are-unique-per-file-branch-and-kind-including-expired-rows
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile)
                 :project-id (:default-project-id profile)}
        file-id (:id (th/create-file* 1 opts))
        other   (:id (th/create-file* 2 opts))
        branch  (uuid/next)
        snap    {:file-id file-id :revn 42 :kind 1 :label "Snapshot"}
        rev     {:file-id file-id :revn 42 :kind 2}]
    (t/testing "a snapshot and a change can share a revision number"
      (th/insert-history (assoc snap :deleted-at #inst "2000-01-01"))
      (th/insert-history rev)
      (t/is (= 2 (query "SELECT count(*) FROM file_change WHERE file_id = ? AND revn = 42" file-id))))
    (t/testing "neither kind can use an occupied slot"
      (t/is (= "23505" (insert-sqlstate snap)))
      (t/is (= "23505" (insert-sqlstate rev))))
    (t/testing "another file can use the same revision number for both kinds"
      (th/insert-history (assoc snap :file-id other))
      (th/insert-history (assoc rev :file-id other))
      (t/is (= 2 (query "SELECT count(*) FROM file_change WHERE file_id = ? AND revn = 42" other))))
    (t/testing "another branch of the same file has its own slots"
      (th/db-insert! :file-branch {:file-id file-id :id branch :name "Test branch" :revn 42 :vern 0})
      (th/insert-history (assoc snap :branch-id branch))
      (th/insert-history (assoc rev :branch-id branch))
      (t/is (= "23505" (insert-sqlstate (assoc rev :branch-id branch))))
      (t/is (= 4 (query "SELECT count(*) FROM file_change WHERE file_id = ? AND revn = 42" file-id))))
    (t/testing "the default and explicit branch must belong to the file"
      (t/is (= uuid/zero
               (query "SELECT branch_id FROM file_change WHERE file_id = ? AND kind = 2 AND revn = 42" other)))
      (t/is (= "23503" (insert-sqlstate (assoc rev :file-id other :branch-id branch)))))))

(t/deftest rolling-back-file-creation-also-removes-the-default-branch
  (let [profile (th/create-profile* 1)
        source  (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (uuid/next)]
    (db/tx-run! {::db/pool th/*pool* ::db/rollback true}
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["CREATE TEMPORARY TABLE file_branch (id uuid)"])
                  (db/exec-one! conn ["INSERT INTO public.file (id, project_id, name)
                                       VALUES (?, ?, ?)"
                                      file-id (:project-id source) "Rolled back"])
                  (t/is (= uuid/zero
                           (:id (db/exec-one! conn ["SELECT id FROM public.file_branch WHERE file_id = ?" file-id]))))))
    (t/is (zero? (query "SELECT count(*) FROM file_branch WHERE file_id = ?" file-id)))))
