;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-file-change-kind-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.migrations :as migrations]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)

(def ^:private sql:previous-schema
  "CREATE TABLE file (
     id uuid PRIMARY KEY,
     deleted_at timestamptz,
     deletion_state text
   );

   CREATE TABLE file_change (
     file_id uuid NOT NULL REFERENCES file(id) DEFERRABLE,
     id uuid NOT NULL DEFAULT gen_random_uuid(),
     revn bigint NOT NULL,
     created_at timestamptz NOT NULL,
     updated_at timestamptz,
     deleted_at timestamptz,
     kind smallint CHECK (kind IN (1, 2)),
     label text,
     created_by text NOT NULL DEFAULT 'system',
     data bytea,
     changes bytea,
     PRIMARY KEY (file_id, id)
   ) PARTITION BY HASH (file_id);")

;; The fixture and migration both run off the normal search path, then roll back.
(defn- with-previous-schema
  [f]
  (let [schema (str "test_0163_" (subs (str (uuid/next)) 0 8))]
    (db/transact! th/*pool*
                  (fn [conn]
                    (db/exec! conn [(str "CREATE SCHEMA " schema)])
                    (db/exec! conn [(str "SET LOCAL search_path TO " schema)])
                    (db/exec! conn [sql:previous-schema])
                    (doseq [i (range 16)]
                      (db/exec! conn [(format "CREATE TABLE file_change_%02d PARTITION OF file_change
                                                FOR VALUES WITH (MODULUS 16, REMAINDER %d)" i i)]))
                    (db/exec! conn ["CREATE INDEX file_change__user_snapshots__idx
                                       ON file_change (file_id)
                                    WHERE label IS NOT NULL AND created_by = 'user' AND deleted_at IS NULL"])
                    (f conn))
                  {:rollback-only true})))

(defn- get-history
  [conn]
  (db/exec! conn ["SELECT id, file_id, revn, kind, label, created_by, created_at, updated_at, deleted_at,
                          encode(data, 'hex') AS data, encode(changes, 'hex') AS changes
                     FROM file_change
                    ORDER BY revn"]))

(defn- get-migration
  [name]
  (some #(when (= name (:name %)) %)
        migrations/migrations))

(t/deftest history-upgrade-backfills-before-switching-the-quota-index
  (let [require-kind (:fn (get-migration "0160-ensure-file-change-kind-and-revision-uniqueness"))
        switch-index (:fn (get-migration "0163-require-file-change-kind"))]
    (when (t/is (and require-kind switch-index) "both steps are registered by the backend")
      (with-previous-schema
        (fn [conn]
          (let [file-id    (uuid/next)
                trashed-id (uuid/next)
                deleted-at (ct/in-past "30m")
                base       {:file-id file-id
                            :created-at (ct/in-past "2h")
                            :updated-at (ct/in-past "1h")}]
            (db/insert! conn :file {:id file-id})
            (db/insert! conn :file {:id trashed-id
                                    :deleted-at deleted-at
                                    :deletion-state "trashed"})
            (db/insert! conn :file-change (assoc base
                                                 :revn 1
                                                 :deleted-at deleted-at
                                                 :label "Legacy snapshot"
                                                 :created-by "user"
                                                 :data (byte-array [1 2 3])))
            (db/insert! conn :file-change (assoc base
                                                 :revn 2
                                                 :file-id trashed-id
                                                 :changes (byte-array [4 5 6])))
            (let [before (get-history conn)]
              (t/is (= [nil nil] (mapv :kind before)))
              (require-kind conn)
              (let [after (get-history conn)]
                (t/is (= [1 2] (mapv :kind after)))
                (t/is (= (mapv #(dissoc % :kind) before)
                         (mapv #(dissoc % :kind) after)))))

            (db/insert! conn :file-change (assoc base :revn 3 :kind 2 :label "Named revision"))
            (db/insert! conn :file-change (assoc base :revn 4 :kind 1 :created-by "user"))
            (let [before (get-history conn)]
              (switch-index conn)
              (t/is (= before (get-history conn)) "the index migration does not reclassify history")
              (t/is (re-find #"kind = 1"
                             (:predicate (db/exec-one! conn ["SELECT pg_get_expr(indpred, indrelid) AS predicate
                                                                FROM pg_index
                                                               WHERE indexrelid = 'file_change__user_snapshots__idx'::regclass"])))))))))))

(t/deftest an-existing-marker-skips-only-the-marked-migration
  (let [step      (get-migration "0163-require-file-change-kind")
        follow-up {:name "0164-test-next-step"
                   :fn (fn [conn]
                         (db/exec! conn ["CREATE TABLE next_migration_ran (id integer)"]))}]
    (when (t/is (some? step) "0163 is registered by the backend")
      (with-previous-schema
        (fn [conn]
          (let [file-id (uuid/next)]
            (db/insert! conn :file {:id file-id})
            (db/insert! conn :file-change {:file-id file-id
                                           :revn 1
                                           :created-at (ct/now)})
            (mg/setup! conn)
            (db/insert! conn :migrations {:module "main" :step (:name step)})

            (mg/migrate! conn {:name "main" :steps [step follow-up]})

            (t/is (= [nil] (mapv :kind (get-history conn)))
                  "the registry check does not change the rows")
            (t/is (re-find #"label IS NOT NULL"
                           (:predicate (db/exec-one! conn ["SELECT pg_get_expr(indpred, indrelid) AS predicate
                                                              FROM pg_index
                                                             WHERE indexrelid = 'file_change__user_snapshots__idx'::regclass"])))
                  "the marked index migration did not run")
            (t/is (true? (:created (db/exec-one! conn ["SELECT to_regclass('next_migration_ran') IS NOT NULL AS created"])))
                  "the next step executed")
            (t/is (= [(:name step) (:name follow-up)]
                     (mapv :step (db/exec! conn ["SELECT step FROM migrations
                                                   WHERE module = 'main'
                                                   ORDER BY step"]))))))))))
