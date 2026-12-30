;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-storage-object-columns-test
  "Covers 0163-add-storage-object-bucket-hash: the compatibility columns,
  trigger, bounded backfill and deduplication index. The scratch schema
  reproduces the old shape, so the SQL is exercised whatever the ambient
  test database already has."
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.migrations :as migrations]
   [app.storage.schema :as stsch]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :as t])
  (:import
   org.postgresql.util.PGobject))

(t/use-fixtures :once th/state-init)

(def ^:private migration-name "0163-add-storage-object-bucket-hash")
(def ^:private resource-path "app/migrations/sql/0163-add-storage-object-bucket-hash.sql")
(def ^:private runbook-hint "operations/2.22.0-unified.md")

(def ^:private old-schema
  "CREATE TABLE storage_object (
     id uuid PRIMARY KEY,
     created_at timestamptz NOT NULL DEFAULT now(),
     deleted_at timestamptz NULL DEFAULT NULL,
     size bigint NOT NULL DEFAULT 0,
     backend text NOT NULL,
     metadata jsonb NULL DEFAULT NULL,
     touched_at timestamptz NULL DEFAULT NULL,
     status text NOT NULL DEFAULT 'valid' CHECK (status IN ('valid', 'pending')),
     deletion_attempts bigint NOT NULL DEFAULT 0);
   CREATE INDEX storage_object__hash_backend_bucket__idx
       ON storage_object ((metadata->>'~:hash'), (metadata->>'~:bucket'), backend)
    WHERE deleted_at IS NULL;
   CREATE INDEX storage_object__hash_backend_bucket_json__idx
       ON storage_object ((metadata->>'hash'), (metadata->>'bucket'), backend)
    WHERE deleted_at IS NULL AND status = 'valid';")

(def ^:private transit-media
  "{\"~:hash\":\"blake2b:aaa\",\"~:bucket\":\"file-media-object\",\"~:content-type\":\"image/png\"}")

(def ^:private transit-reference
  "{\"~:hash\":\"blake2b:bbb\",\"~:reference\":\"~:team-font-variant\",\"~:content-type\":\"font/woff2\"}")

(def ^:private json-file-data
  "{\"bucket\":\"file-data\",\"content-type\":\"application/octet-stream\",\"file-id\":\"86907e95-1cb8-8122-8008-4eb7ba07d89d\",\"id\":\"83df2f92-6bd4-4e6d-9c9a-3f6d2b1a4c55\",\"hash\":\"blake2b:ccc\"}")

(def ^:private transit-conflict
  "{\"~:bucket\":\"tempfile\",\"~:reference\":\"~:file-media-object\",\"~:content-type\":\"application/zip\"}")

(def ^:private transit-empty-bucket
  "{\"~:bucket\":\"\",\"~:reference\":\"~:team-font-variant\",\"~:content-type\":\"font/woff2\"}")

(def ^:private transit-no-bucket
  "{\"~:content-type\":\"image/svg+xml\"}")

(def ^:private json-no-hash
  "{\"bucket\":\"tempfile\",\"content-type\":\"application/zip\"}")

(defn- with-schema
  ([f] (with-schema old-schema f))
  ([schema-sql f]
   (let [schema (str "test_storage_object_columns_" (subs (str (uuid/next)) 0 8))]
     (with-open [conn (db/open th/*pool*)]
       (try
         (db/exec! conn [(str "CREATE SCHEMA " schema)])
         (db/exec! conn [(str "SET search_path TO " schema)])
         (db/exec! conn [schema-sql])
         (f conn)
         (finally
           (db/exec! conn ["RESET search_path"])
           (db/exec! conn [(str "DROP SCHEMA IF EXISTS " schema " CASCADE")])))))))

(defn- partially-migrated-schema
  []
  (str old-schema
       "; ALTER TABLE storage_object
           ADD COLUMN bucket text,
           ADD COLUMN hash text;"))

(defn- run-sql
  [conn]
  (db/exec! conn [(slurp (io/resource resource-path))]))

(defn- pgobject
  [^String value]
  (doto (PGobject.)
    (.setType "jsonb")
    (.setValue value)))

(defn- insert-object
  [conn id metadata]
  (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata)
                   VALUES (?, 'fs', ?::jsonb)"
                  id metadata]))

(defn- get-object
  [conn id]
  (db/exec-one! conn ["SELECT bucket, hash, metadata::text AS metadata,
                              status, size, backend, created_at,
                              deleted_at, touched_at, deletion_attempts,
                              xmin::text AS xmin
                         FROM storage_object
                        WHERE id = ?"
                      id]))

(defn- get-legacy-object
  [conn id]
  (db/exec-one! conn ["SELECT metadata::text AS metadata,
                              status, size, backend, created_at,
                              deleted_at, touched_at, deletion_attempts
                         FROM storage_object
                        WHERE id = ?"
                      id]))

(defn- get-columns
  [conn]
  (db/exec! conn ["SELECT column_name, data_type, is_nullable
                     FROM information_schema.columns
                    WHERE table_schema = current_schema()
                      AND table_name = 'storage_object'
                      AND column_name IN ('bucket', 'hash')
                    ORDER BY column_name"]))

(defn- get-index
  [conn name]
  (db/exec-one! conn ["SELECT c.relname AS name,
                              i.indisvalid AS valid,
                              i.indisready AS ready,
                              i.indislive AS live,
                              i.indisunique AS unique_index,
                              i.indnkeyatts AS key_count,
                              pg_get_indexdef(i.indexrelid, 1, true) AS key1,
                              pg_get_indexdef(i.indexrelid, 2, true) AS key2,
                              pg_get_indexdef(i.indexrelid, 3, true) AS key3,
                              pg_get_expr(i.indpred, i.indrelid) AS predicate
                         FROM pg_index i
                         JOIN pg_class c ON c.oid = i.indexrelid
                         JOIN pg_class t ON t.oid = i.indrelid
                        WHERE t.relnamespace = current_schema()::regnamespace
                          AND t.relname = 'storage_object'
                          AND c.relname = ?"
                      name]))

(defn- get-indexdef
  [conn name]
  (:indexdef
   (db/exec-one! conn ["SELECT pg_get_indexdef(oid) AS indexdef
                          FROM pg_class
                         WHERE relnamespace = current_schema()::regnamespace
                           AND relname = ?"
                       name])))

(defn- error-text
  [ex]
  (->> (iterate ex-cause ex)
       (take-while some?)
       (map (fn [e] (or (ex-message e) (str e))))
       (str/join " | ")))

(def ^:private valid-documents
  [[transit-media "file-media-object" "blake2b:aaa"]
   [transit-reference "team-font-variant" "blake2b:bbb"]
   [json-file-data "file-data" "blake2b:ccc"]
   [transit-conflict "tempfile" nil]
   [transit-empty-bucket "team-font-variant" nil]
   [transit-no-bucket "file-media-object" nil]
   [json-no-hash "tempfile" nil]])

(t/deftest extraction-matches-decode-metadata
  (with-schema
    (fn [conn]
      (run-sql conn)
      (doseq [[raw expected-bucket expected-hash] valid-documents]
        (let [decoded   (stsch/decode-metadata (pgobject raw))
              extracted (db/exec-one! conn ["SELECT bucket, hash
                                               FROM storage_object_bucket_hash(?::jsonb)"
                                            raw])]
          (t/is (= expected-bucket (:bucket decoded)))
          (t/is (= expected-hash (:hash decoded)))
          (t/is (= (:bucket decoded) (:bucket extracted)))
          (t/is (= (:hash decoded) (:hash extracted))))))))

(t/deftest extraction-ignores-numeric-hash
  (with-schema
    (fn [conn]
      (run-sql conn)
      (let [plain   (db/exec-one! conn ["SELECT bucket, hash
                                           FROM storage_object_bucket_hash(?::jsonb)"
                                        "{\"bucket\":\"tempfile\",\"hash\":123,\"content-type\":\"text/plain\"}"])
            transit (db/exec-one! conn ["SELECT bucket, hash
                                           FROM storage_object_bucket_hash(?::jsonb)"
                                        "{\"~:bucket\":\"tempfile\",\"~:hash\":123,\"~:content-type\":\"text/plain\"}"])]
        (t/is (= "tempfile" (:bucket plain)))
        (t/is (nil? (:hash plain)))
        (t/is (= "tempfile" (:bucket transit)))
        (t/is (nil? (:hash transit)))))))

(t/deftest extraction-ignores-boolean-hash
  (with-schema
    (fn [conn]
      (run-sql conn)
      (let [plain   (db/exec-one! conn ["SELECT bucket, hash
                                           FROM storage_object_bucket_hash(?::jsonb)"
                                        "{\"bucket\":\"tempfile\",\"hash\":true,\"content-type\":\"text/plain\"}"])
            transit (db/exec-one! conn ["SELECT bucket, hash
                                           FROM storage_object_bucket_hash(?::jsonb)"
                                        "{\"~:bucket\":\"tempfile\",\"~:hash\":false,\"~:content-type\":\"text/plain\"}"])]
        (t/is (= "tempfile" (:bucket plain)))
        (t/is (nil? (:hash plain)))
        (t/is (= "tempfile" (:bucket transit)))
        (t/is (nil? (:hash transit)))))))

(t/deftest extraction-ignores-object-hash
  (with-schema
    (fn [conn]
      (run-sql conn)
      (let [plain   (db/exec-one! conn ["SELECT bucket, hash
                                           FROM storage_object_bucket_hash(?::jsonb)"
                                        "{\"bucket\":\"tempfile\",\"hash\":{\"algo\":\"blake2b\"},\"content-type\":\"text/plain\"}"])
            transit (db/exec-one! conn ["SELECT bucket, hash
                                           FROM storage_object_bucket_hash(?::jsonb)"
                                        "{\"~:bucket\":\"tempfile\",\"~:hash\":[\"blake2b\"],\"~:content-type\":\"text/plain\"}"])]
        (t/is (= "tempfile" (:bucket plain)))
        (t/is (nil? (:hash plain)))
        (t/is (= "tempfile" (:bucket transit)))
        (t/is (nil? (:hash transit)))))))

(t/deftest extraction-recovers-textual-hash-beside-non-textual-variant
  (with-schema
    (fn [conn]
      (run-sql conn)
      (let [plain-first   (db/exec-one! conn ["SELECT hash
                                                 FROM storage_object_bucket_hash(?::jsonb)"
                                              "{\"hash\":123,\"~:hash\":\"blake2b:ok\"}"])
            transit-first (db/exec-one! conn ["SELECT hash
                                                 FROM storage_object_bucket_hash(?::jsonb)"
                                              "{\"hash\":\"blake2b:ok2\",\"~:hash\":{\"algo\":\"blake2b\"}}"])]
        (t/is (= "blake2b:ok" (:hash plain-first)))
        (t/is (= "blake2b:ok2" (:hash transit-first)))))))

(t/deftest trigger-leaves-non-string-hash-null-on-legacy-insert
  (with-schema
    (fn [conn]
      (run-sql conn)
      (let [id     (uuid/next)
            raw    "{\"~:bucket\":\"tempfile\",\"~:hash\":123,\"~:content-type\":\"image/png\"}"
            object (db/exec-one! conn ["INSERT INTO storage_object (id, backend, metadata)
                                        VALUES (?, 'fs', ?::jsonb)
                                        RETURNING bucket, hash, metadata::text AS metadata"
                                       id raw])]
        (t/is (= "tempfile" (:bucket object)))
        (t/is (nil? (:hash object)))
        (t/is (= 1 (:count (db/exec-one! conn ["SELECT count(*) AS count
                                                  FROM storage_object
                                                 WHERE id = ? AND metadata = ?::jsonb"
                                               id raw]))))))))

(t/deftest backfill-leaves-non-string-hash-null
  (with-schema
    (fn [conn]
      (let [id   (uuid/next)
            raw  "{\"bucket\":\"file-data\",\"hash\":{\"algo\":\"blake2b\"},\"content-type\":\"application/octet-stream\",\"file-id\":\"86907e95-1cb8-8122-8008-4eb7ba07d89d\",\"id\":\"83df2f92-6bd4-4e6d-9c9a-3f6d2b1a4c55\"}"]
        (insert-object conn id raw)
        (let [before (:metadata (get-legacy-object conn id))]
          (run-sql conn)
          (let [object (get-object conn id)]
            (t/is (= "file-data" (:bucket object)))
            (t/is (nil? (:hash object)))
            (t/is (= before (:metadata object)))))))))

(t/deftest migrates-legacy-rows-and-preserves-data
  (with-schema
    (fn [conn]
      (let [ids    (into {} (map (fn [k] [k (uuid/next)])
                                 [:transit-media :transit-reference :json-file-data
                                  :conflict :empty-bucket :no-bucket :no-hash
                                  :null-metadata :array-metadata]))
            rows   {:transit-media     transit-media
                    :transit-reference transit-reference
                    :json-file-data    json-file-data
                    :conflict          transit-conflict
                    :empty-bucket      transit-empty-bucket
                    :no-bucket         transit-no-bucket
                    :no-hash           json-no-hash
                    :null-metadata     nil
                    :array-metadata    "[]"}
            expected {:transit-media     ["file-media-object" "blake2b:aaa"]
                      :transit-reference ["team-font-variant" "blake2b:bbb"]
                      :json-file-data    ["file-data" "blake2b:ccc"]
                      :conflict          ["tempfile" nil]
                      :empty-bucket      ["team-font-variant" nil]
                      :no-bucket         ["file-media-object" nil]
                      :no-hash           ["tempfile" nil]
                      :null-metadata     ["file-media-object" nil]
                      :array-metadata    ["file-media-object" nil]}]
        (doseq [[k mdata] rows]
          (insert-object conn (ids k) mdata))
        (db/exec! conn ["UPDATE storage_object
                            SET deleted_at = now(), touched_at = now(),
                                status = 'pending', size = 42,
                                deletion_attempts = 2
                          WHERE id = ?"
                        (ids :no-hash)])
        (let [before      (into {} (map (fn [k] [k (get-legacy-object conn (ids k))]) (keys ids)))
              old-indexes (into {} (map (fn [name] [name (get-indexdef conn name)])
                                        ["storage_object__hash_backend_bucket__idx"
                                         "storage_object__hash_backend_bucket_json__idx"]))]
          (run-sql conn)
          (t/is (= [{:column-name "bucket" :data-type "text" :is-nullable "NO"}
                    {:column-name "hash" :data-type "text" :is-nullable "YES"}]
                   (get-columns conn)))
          (doseq [[k mdata] rows]
            (let [object (get-object conn (ids k))
                  row    [(:bucket object) (:hash object)]]
              (t/is (= (expected k) row) (str "bucket/hash for " k))
              (let [after (get-legacy-object conn (ids k))
                    prior (before k)]
                (t/is (= (:metadata prior) (:metadata after)))
                (t/is (= (:status prior) (:status after)))
                (t/is (= (:size prior) (:size after)))
                (t/is (= (:backend prior) (:backend after)))
                (t/is (= (:created-at prior) (:created-at after)))
                (t/is (= (:deleted-at prior) (:deleted-at after)))
                (t/is (= (:touched-at prior) (:touched-at after)))
                (t/is (= (:deletion-attempts prior) (:deletion-attempts after))))))
          (t/is (= {:name "storage_object__hash_bucket_backend__idx"
                    :valid true :ready true :live true
                    :unique-index false :key-count 3
                    :key1 "hash" :key2 "bucket" :key3 "backend"
                    :predicate "((deleted_at IS NULL) AND (status = 'valid'::text))"}
                   (get-index conn "storage_object__hash_bucket_backend__idx")))
          (doseq [name ["storage_object__hash_backend_bucket__idx"
                        "storage_object__hash_backend_bucket_json__idx"]]
            (let [idx (get-index conn name)]
              (t/is (some? idx) (str "old index kept: " name))
              (t/is (:valid idx))
              (t/is (:ready idx))
              (t/is (false? (:unique-index idx)))
              (t/is (= (old-indexes name) (get-indexdef conn name))
                    (str "old index definition unchanged: " name))))
          (let [snapshot (into {} (map (fn [k] [k (get-object conn (ids k))]) (keys ids)))]
            (run-sql conn)
            (t/is (= snapshot
                     (into {} (map (fn [k] [k (get-object conn (ids k))]) (keys ids)))))))))))

(t/deftest backfill-only-fills-missing-values
  (with-schema
    (partially-migrated-schema)
    (fn [conn]
      (let [id-hash-pending (uuid/next)
            id-no-hash     (uuid/next)
            id-complete    (uuid/next)]
        (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata, bucket, hash)
                         VALUES (?, 'fs', ?::jsonb, 'file-media-object', NULL)"
                        id-hash-pending transit-media])
        (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata, bucket, hash)
                         VALUES (?, 'fs', ?::jsonb, 'tempfile', NULL)"
                        id-no-hash json-no-hash])
        (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata, bucket, hash)
                         VALUES (?, 'fs', ?::jsonb, 'profile', 'blake2b:explicit')"
                        id-complete transit-conflict])
        (let [prior-no-hash  (:xmin (get-object conn id-no-hash))
              prior-complete (:xmin (get-object conn id-complete))]
          (run-sql conn)
          (t/is (= "blake2b:aaa" (:hash (get-object conn id-hash-pending))))
          (t/is (= "file-media-object" (:bucket (get-object conn id-hash-pending))))
          (t/is (nil? (:hash (get-object conn id-no-hash))))
          (t/is (= "tempfile" (:bucket (get-object conn id-no-hash))))
          (t/is (= prior-no-hash (:xmin (get-object conn id-no-hash))))
          (t/is (= "profile" (:bucket (get-object conn id-complete))))
          (t/is (= "blake2b:explicit" (:hash (get-object conn id-complete))))
          (t/is (= prior-complete (:xmin (get-object conn id-complete))))
          (let [after-first (into {} (map (fn [id] [id (:xmin (get-object conn id))])
                                          [id-hash-pending id-no-hash id-complete]))]
            (run-sql conn)
            (t/is (= after-first
                     (into {} (map (fn [id] [id (:xmin (get-object conn id))])
                                   [id-hash-pending id-no-hash id-complete]))))))))))

(t/deftest trigger-fills-null-columns-on-legacy-insert
  (with-schema
    (fn [conn]
      (run-sql conn)
      (let [id-both   (uuid/next)
            id-null   (uuid/next)
            id-array  (uuid/next)
            id-hash   (uuid/next)]
        (insert-object conn id-both transit-media)
        (insert-object conn id-null nil)
        (insert-object conn id-array "[]")
        (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata)
                         VALUES (?, 'fs', ?::jsonb)"
                        id-hash "{\"~:hash\":\"blake2b:ddd\",\"~:content-type\":\"image/png\"}"])
        (t/is (= ["file-media-object" "blake2b:aaa"]
                 ((juxt :bucket :hash) (get-object conn id-both))))
        (t/is (= ["file-media-object" nil]
                 ((juxt :bucket :hash) (get-object conn id-null))))
        (t/is (= "[]" (:metadata (get-object conn id-array))))
        (t/is (= ["file-media-object" nil]
                 ((juxt :bucket :hash) (get-object conn id-array))))
        (t/is (= ["file-media-object" "blake2b:ddd"]
                 ((juxt :bucket :hash) (get-object conn id-hash))))))))

(t/deftest trigger-preserves-explicit-columns
  (with-schema
    (fn [conn]
      (run-sql conn)
      (let [id-both   (uuid/next)
            id-bucket (uuid/next)
            id-hash   (uuid/next)]
        (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata, bucket, hash)
                         VALUES (?, 'fs', ?::jsonb, 'tempfile', 'blake2b:explicit')"
                        id-both transit-media])
        (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata, bucket)
                         VALUES (?, 'fs', ?::jsonb, 'profile')"
                        id-bucket transit-media])
        (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata, hash)
                         VALUES (?, 'fs', ?::jsonb, 'blake2b:explicit')"
                        id-hash transit-media])
        (t/is (= ["tempfile" "blake2b:explicit"]
                 ((juxt :bucket :hash) (get-object conn id-both))))
        (t/is (= ["profile" "blake2b:aaa"]
                 ((juxt :bucket :hash) (get-object conn id-bucket))))
        (t/is (= ["file-media-object" "blake2b:explicit"]
                 ((juxt :bucket :hash) (get-object conn id-hash))))))))

(t/deftest trigger-fills-missing-hash-on-metadata-update
  (with-schema
    (fn [conn]
      (run-sql conn)
      (let [id (uuid/next)]
        (insert-object conn id json-no-hash)
        (t/is (= ["tempfile" nil] ((juxt :bucket :hash) (get-object conn id))))
        (db/exec! conn ["UPDATE storage_object
                            SET metadata = ?::jsonb
                          WHERE id = ?"
                        "{\"~:bucket\":\"file-media-object\",\"~:hash\":\"blake2b:eee\",\"~:content-type\":\"image/png\"}"
                        id])
        (t/is (= ["tempfile" "blake2b:eee"]
                 ((juxt :bucket :hash) (get-object conn id))))
        (let [raw "{\"~:bucket\":\"file-media-object\",\"~:hash\":\"blake2b:eee\",\"~:content-type\":\"image/png\"}"]
          (t/is (= 1 (:count (db/exec-one! conn ["SELECT count(*) AS count
                                                    FROM storage_object
                                                   WHERE id = ? AND metadata = ?::jsonb"
                                                 id raw])))))
        (db/exec! conn ["UPDATE storage_object
                            SET metadata = ?::jsonb
                          WHERE id = ?"
                        transit-media id])
        (t/is (= ["tempfile" "blake2b:eee"]
                 ((juxt :bucket :hash) (get-object conn id))))))))

(t/deftest rejects-table-over-limit-and-rolls-back
  (with-schema
    (fn [conn]
      (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata)
                       SELECT gen_random_uuid(), 'fs', NULL
                         FROM generate_series(1, 10001)"])
      (mg/setup! conn)
      (let [ex (try
                 (mg/migrate! conn {:name "test"
                                    :steps [{:name migration-name
                                             :fn (mg/resource resource-path)}]})
                 nil
                 (catch Exception cause cause))]
        (t/is (some? ex))
        (t/is (str/includes? (error-text ex) runbook-hint))
        (t/is (empty? (db/exec! conn ["SELECT * FROM migrations
                                         WHERE module = 'test' AND step = ?"
                                      migration-name])))
        (t/is (empty? (get-columns conn)))))))

(t/deftest rejects-partially-migrated-table-over-limit
  (with-schema
    (partially-migrated-schema)
    (fn [conn]
      (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata, bucket)
                       SELECT gen_random_uuid(), 'fs', NULL, 'file-media-object'
                         FROM generate_series(1, 10001)"])
      (mg/setup! conn)
      (let [ex (try
                 (mg/migrate! conn {:name "test"
                                    :steps [{:name migration-name
                                             :fn (mg/resource resource-path)}]})
                 nil
                 (catch Exception cause cause))]
        (t/is (some? ex))
        (t/is (str/includes? (error-text ex) runbook-hint))
        (t/is (empty? (db/exec! conn ["SELECT * FROM migrations
                                         WHERE module = 'test' AND step = ?"
                                      migration-name])))
        (t/is (= "YES"
                 (:is-nullable (db/exec-one! conn ["SELECT is_nullable
                                                      FROM information_schema.columns
                                                     WHERE table_schema = current_schema()
                                                       AND table_name = 'storage_object'
                                                       AND column_name = 'bucket'"]))))))))

(t/deftest accepts-table-at-limit
  (with-schema
    (fn [conn]
      (db/exec! conn ["INSERT INTO storage_object (id, backend, metadata)
                       SELECT gen_random_uuid(), 'fs', NULL
                         FROM generate_series(1, 10000)"])
      (mg/setup! conn)
      (mg/migrate! conn {:name "test"
                         :steps [{:name migration-name
                                  :fn (mg/resource resource-path)}]})
      (t/is (= {:count 10000 :missing 0}
               (db/exec-one! conn ["SELECT count(*) AS count,
                                           count(*) FILTER (WHERE bucket IS NULL) AS missing
                                      FROM storage_object"])))
      (t/is (some? (db/exec-one! conn ["SELECT step FROM migrations
                                          WHERE module = 'test' AND step = ?"
                                       migration-name]))))))

(t/deftest registered-after-previous-migration
  (let [names (mapv :name migrations/migrations)]
    (t/is (= migration-name
             (->> names
                  (drop-while #(not= % "0160-ensure-file-change-kind-and-revision-uniqueness"))
                  (rest)
                  (first)))
          "0163 comes right after the last previous step, without reordering the vector")
    (t/is (some? (io/resource resource-path)))))

(t/deftest fixture-startup-applied-migration
  (t/is (some? (db/exec-one! th/*pool* ["SELECT step
                                           FROM migrations
                                          WHERE module = 'main'
                                            AND step = ?"
                                        migration-name]))))
