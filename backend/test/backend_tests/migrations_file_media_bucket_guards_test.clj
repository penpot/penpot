;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.migrations-file-media-bucket-guards-test
  "Covers 0164-add-file-media-bucket-guards: the cross-bucket reference
  triggers and the storage object bucket immutability guard."
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.migrations :as migrations]
   [app.rpc.commands.files-thumbnails :as fth]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :as t])
  (:import
   java.sql.SQLException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset))

(def ^:private migration-name "0164-add-file-media-bucket-guards")
(def ^:private resource-path "app/migrations/sql/0164-add-file-media-bucket-guards.sql")

(def ^:private trigger-names
  ["file_media_object__check_bucket__tgr"
   "file_tagged_object_thumbnail__check_bucket__tgr"
   "storage_object__guard_bucket__tgr"])

(def ^:private function-names
  ["check_file_media_object_bucket"
   "check_file_tagged_object_thumbnail_bucket"
   "guard_storage_object_bucket"])

(defn- sql-state-of
  [f]
  (try
    (f)
    nil
    (catch Throwable cause
      (loop [cause cause]
        (cond
          (nil? cause) nil
          (instance? SQLException cause) (.getSQLState ^SQLException cause)
          :else (recur (ex-cause cause)))))))

(defn- error-text
  [ex]
  (->> (iterate ex-cause ex)
       (take-while some?)
       (map (fn [e] (or (ex-message e) (str e))))
       (str/join " | ")))

(defn- create-file
  []
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})]
    (th/create-file* 1 {:profile-id (:id profile)
                        :project-id (:id project)})))

(defn- create-storage-object
  ([bucket] (create-storage-object bucket {}))
  ([bucket {:keys [metadata]}]
   (let [id       (uuid/next)
         metadata (or metadata
                      (str "{\"bucket\":\"" bucket "\",\"content-type\":\"text/plain\"}"))]
     (th/db-exec! ["INSERT INTO storage_object
                          (id, backend, metadata, bucket, hash, status)
                    VALUES (?, 'fs', ?::jsonb, ?, NULL, 'valid')"
                   id metadata bucket])
     id)))

(defn- insert-media
  ([file-id media-id] (insert-media file-id media-id nil))
  ([file-id media-id thumbnail-id]
   (db/insert! th/*pool* :file-media-object
               {:id (uuid/next)
                :file-id file-id
                :is-local true
                :name "sample"
                :media-id media-id
                :thumbnail-id thumbnail-id
                :width 100
                :height 100
                :mtype "image/png"})))

(defn- insert-thumbnail
  [file-id object-id media-id]
  (db/insert! th/*pool* :file-tagged-object-thumbnail
              {:file-id file-id
               :tag "frame"
               :object-id object-id
               :media-id media-id}))

(defn- enabled-triggers
  []
  (->> (db/exec! th/*pool* ["SELECT c.relname AS table_name,
                                    t.tgname AS trigger_name,
                                    t.tgenabled AS enabled
                               FROM pg_trigger t
                               JOIN pg_class c ON c.oid = t.tgrelid
                               JOIN pg_namespace n ON n.oid = c.relnamespace
                              WHERE n.nspname = current_schema()
                                AND t.tgname IN (?, ?, ?)
                              ORDER BY t.tgname"
                            (nth trigger-names 0)
                            (nth trigger-names 1)
                            (nth trigger-names 2)])
       (map (fn [{:keys [trigger-name enabled]}]
              [trigger-name (str enabled)]))
       (into {})))

(defn- installed-functions
  []
  (->> (db/exec! th/*pool* ["SELECT p.proname AS name
                               FROM pg_proc p
                               JOIN pg_namespace n ON n.oid = p.pronamespace
                              WHERE n.nspname = current_schema()
                                AND p.proname IN (?, ?, ?)
                              ORDER BY p.proname"
                            (nth function-names 0)
                            (nth function-names 1)
                            (nth function-names 2)])
       (map :name)))

(t/deftest registered-after-storage-columns-step
  (let [names (mapv :name migrations/migrations)]
    (t/is (= migration-name
             (->> names
                  (drop-while #(not= % "0163-add-storage-object-bucket-hash"))
                  (rest)
                  (first)))
          "0164 comes right after 0163")
    (t/is (some? (io/resource resource-path)))))

(t/deftest fixture-startup-applied-migration
  (t/is (some? (db/exec-one! th/*pool* ["SELECT step
                                          FROM migrations
                                         WHERE module = 'main'
                                           AND step = ?"
                                        migration-name]))))

(t/deftest installs-functions-and-enabled-triggers
  (t/is (= (into {} (map (fn [name] [name "O"]) trigger-names))
           (enabled-triggers)))
  (t/is (= (sort function-names)
           (installed-functions))))

(t/deftest file-media-object-requires-file-media-object-bucket
  (let [file            (create-file)
        media-id        (create-storage-object "file-media-object")
        thumbnail-id    (create-storage-object "file-object-thumbnail")
        conflicting-col (create-storage-object
                         "file-object-thumbnail"
                         {:metadata "{\"bucket\":\"file-media-object\",\"content-type\":\"text/plain\"}"})
        conflicting-json (create-storage-object
                          "file-media-object"
                          {:metadata "{\"bucket\":\"tempfile\",\"content-type\":\"text/plain\"}"})]
    (t/testing "valid insert"
      (t/is (some? (insert-media (:id file) media-id conflicting-json))))
    (t/testing "media_id from another bucket is rejected even if the mirror says otherwise"
      (t/is (= "23514" (sql-state-of #(insert-media (:id file) conflicting-col))))
      (t/is (= 1 (:count (th/db-exec-one! ["SELECT count(*) AS count FROM file_media_object"])))))
    (t/testing "thumbnail_id from another bucket is rejected"
      (t/is (= "23514" (sql-state-of #(insert-media (:id file) media-id thumbnail-id))))
      (t/is (= 1 (:count (th/db-exec-one! ["SELECT count(*) AS count FROM file_media_object"])))))
    (t/testing "updating a pointer to another bucket is rejected"
      (let [row (insert-media (:id file) media-id)]
        (t/is (= "23514" (sql-state-of
                          #(th/db-update! :file-media-object
                                          {:thumbnail-id thumbnail-id}
                                          {:id (:id row)}))))
        (t/is (nil? (:thumbnail-id (th/db-get :file-media-object {:id (:id row)}))))))))

(t/deftest file-media-object-thumbnail-acceptance-and-return-to-null
  (let [file         (create-file)
        media-id     (create-storage-object "file-media-object")
        thumbnail-id (create-storage-object "file-media-object")
        row          (insert-media (:id file) media-id)]
    (t/is (nil? (:thumbnail-id row)))
    (t/is (some? (th/db-update! :file-media-object
                                {:thumbnail-id thumbnail-id}
                                {:id (:id row)})))
    (t/is (= thumbnail-id (:thumbnail-id (th/db-get :file-media-object {:id (:id row)}))))
    (t/is (some? (th/db-update! :file-media-object
                                {:thumbnail-id nil}
                                {:id (:id row)})))
    (t/is (nil? (:thumbnail-id (th/db-get :file-media-object {:id (:id row)}))))))

(t/deftest file-media-object-rejects-missing-destination-under-deferred-fk
  (let [file     (create-file)
        missing  (uuid/next)
        ex-data  (try
                   (db/tx-run! th/*system*
                               (fn [{:keys [::db/conn]}]
                                 (db/exec! conn ["SET CONSTRAINTS ALL DEFERRED"])
                                 (db/insert! conn :file-media-object
                                             {:id (uuid/next)
                                              :file-id (:id file)
                                              :is-local true
                                              :name "sample"
                                              :media-id missing
                                              :width 100
                                              :height 100
                                              :mtype "image/png"})))
                   nil
                   (catch Throwable cause
                     {:state (sql-state-of (fn [] (throw cause)))
                      :message (error-text cause)}))]
    (t/is (= "23503" (:state ex-data)))
    (t/is (str/includes? (:message ex-data) "missing storage object"))
    (t/is (= 0 (:count (th/db-exec-one! ["SELECT count(*) AS count FROM file_media_object"]))))))

(t/deftest file-media-object-rejects-missing-thumbnail-under-deferred-fk
  (let [file     (create-file)
        media-id (create-storage-object "file-media-object")
        missing  (uuid/next)
        ex-data  (try
                   (db/tx-run! th/*system*
                               (fn [{:keys [::db/conn]}]
                                 (db/exec! conn ["SET CONSTRAINTS ALL DEFERRED"])
                                 (db/insert! conn :file-media-object
                                             {:id (uuid/next)
                                              :file-id (:id file)
                                              :is-local true
                                              :name "sample"
                                              :media-id media-id
                                              :thumbnail-id missing
                                              :width 100
                                              :height 100
                                              :mtype "image/png"})))
                   nil
                   (catch Throwable cause
                     {:state (sql-state-of (fn [] (throw cause)))
                      :message (error-text cause)}))]
    (t/is (= "23503" (:state ex-data)))
    (t/is (str/includes? (:message ex-data) "thumbnail_id references a missing storage object"))
    (t/is (= 0 (:count (th/db-exec-one! ["SELECT count(*) AS count FROM file_media_object"]))))))

(t/deftest file-tagged-object-thumbnail-rejects-missing-destination-under-deferred-fk
  (let [file     (create-file)
        missing  (uuid/next)
        ex-data  (try
                   (db/tx-run! th/*system*
                               (fn [{:keys [::db/conn]}]
                                 (db/exec! conn ["SET CONSTRAINTS ALL DEFERRED"])
                                 (db/insert! conn :file-tagged-object-thumbnail
                                             {:file-id (:id file)
                                              :tag "frame"
                                              :object-id "page/frame/tag"
                                              :media-id missing})))
                   nil
                   (catch Throwable cause
                     {:state (sql-state-of (fn [] (throw cause)))
                      :message (error-text cause)}))]
    (t/is (= "23503" (:state ex-data)))
    (t/is (str/includes? (:message ex-data) "file_tagged_object_thumbnail media_id references a missing storage object"))
    (t/is (= 0 (:count (th/db-exec-one! ["SELECT count(*) AS count FROM file_tagged_object_thumbnail"]))))))

(t/deftest file-tagged-object-thumbnail-requires-file-object-thumbnail-bucket
  (let [file       (create-file)
        object-id  "page/frame/tag"
        valid-id   (create-storage-object "file-object-thumbnail")
        wrong-id   (create-storage-object "file-media-object")
        conflict-col (create-storage-object
                      "file-media-object"
                      {:metadata "{\"bucket\":\"file-object-thumbnail\",\"content-type\":\"text/plain\"}"})]
    (t/is (some? (insert-thumbnail (:id file) object-id valid-id)))
    (t/testing "media_id from another bucket is rejected even if the mirror says otherwise"
      (t/is (= "23514" (sql-state-of #(insert-thumbnail (:id file) "other/obj/tag" conflict-col))))
      (t/is (= 1 (:count (th/db-exec-one! ["SELECT count(*) AS count FROM file_tagged_object_thumbnail"])))))
    (t/testing "update to another bucket is rejected"
      (t/is (= "23514" (sql-state-of
                        #(th/db-update! :file-tagged-object-thumbnail
                                        {:media-id wrong-id}
                                        {:file-id (:id file)
                                         :object-id object-id
                                         :tag "frame"}))))
      (t/is (= valid-id (:media-id (th/db-get :file-tagged-object-thumbnail
                                              {:file-id (:id file)
                                               :object-id object-id
                                               :tag "frame"})))))))

(t/deftest file-tagged-object-thumbnail-on-conflict-update-is-checked
  (let [file      (create-file)
        object-id "page/frame/tag"
        valid-id  (create-storage-object "file-object-thumbnail")
        valid-id2 (create-storage-object "file-object-thumbnail")
        wrong-id  (create-storage-object "file-media-object")
        now       (ct/now)]
    (db/exec-one! th/*pool* [fth/sql:create-file-object-thumbnail
                             (:id file) object-id "frame" valid-id
                             now valid-id nil])
    (t/testing "a valid conflict update replaces the object"
      (let [row (db/exec-one! th/*pool* [fth/sql:create-file-object-thumbnail
                                         (:id file) object-id "frame" valid-id2
                                         now valid-id2 nil])]
        (t/is (= valid-id2 (:media-id row)))))
    (t/testing "a conflict update to another bucket is rejected"
      (t/is (= "23514" (sql-state-of
                        #(db/exec-one! th/*pool* [fth/sql:create-file-object-thumbnail
                                                  (:id file) object-id "frame" valid-id2
                                                  now wrong-id nil]))))
      (t/is (= valid-id2 (:media-id (th/db-get :file-tagged-object-thumbnail
                                               {:file-id (:id file)
                                                :object-id object-id
                                                :tag "frame"})))))))

(t/deftest storage-object-bucket-is-immutable
  (let [file         (create-file)
        unreferenced (create-storage-object "file-media-object")
        id           (create-storage-object "file-media-object")
        media        (insert-media (:id file) id)]
    (t/testing "changing the bucket without references is rejected"
      (t/is (= "23514" (sql-state-of
                        #(th/db-update! :storage-object {:bucket "tempfile"} {:id unreferenced}))))
      (t/is (= "file-media-object" (:bucket (th/db-get :storage-object {:id unreferenced})))))
    (t/testing "changing the bucket with references is rejected"
      (t/is (some? media))
      (t/is (= "23514" (sql-state-of
                        #(th/db-update! :storage-object {:bucket "profile"} {:id id}))))
      (t/is (= "file-media-object" (:bucket (th/db-get :storage-object {:id id})))))
    (t/testing "writing the same bucket is allowed"
      (t/is (some? (th/db-update! :storage-object {:bucket "file-media-object"} {:id id}))))
    (t/testing "recoding the metadata mirror does not change the bucket"
      (t/is (some? (th/db-update! :storage-object
                                  {:metadata (db/tjson {:bucket "tempfile"
                                                        :content-type "text/plain"})}
                                  {:id id})))
      (t/is (= "file-media-object" (:bucket (th/db-get :storage-object {:id id})))))
    (t/testing "status and date changes are allowed"
      (t/is (some? (th/db-update! :storage-object {:deleted-at (ct/now)} {:id id})))
      (t/is (= "file-media-object"
               (:bucket (th/db-get :storage-object
                                   {:id id}
                                   {::db/remove-deleted false})))))))

(t/deftest legacy-reference-helper-bypasses-only-the-needed-barrier
  (let [file        (create-file)
        media-id    (create-storage-object "file-media-object")
        thumbnail-id (create-storage-object "file-object-thumbnail")
        row         (insert-media (:id file) media-id)]
    (t/is (= "23514" (sql-state-of
                      #(th/db-update! :file-media-object
                                      {:thumbnail-id thumbnail-id}
                                      {:id (:id row)}))))
    (th/with-legacy-media-reference
      :file-media-object
      (fn [cfg]
        (db/update! cfg :file-media-object
                    {:thumbnail-id thumbnail-id}
                    {:id (:id row)})))
    (t/is (= thumbnail-id (:thumbnail-id (th/db-get :file-media-object {:id (:id row)}))))
    (t/is (= "O" (get (enabled-triggers) "file_media_object__check_bucket__tgr")))
    (t/testing "the restored barrier rejects further writes"
      (t/is (= "23514" (sql-state-of
                        #(th/db-update! :file-media-object
                                        {:media-id thumbnail-id}
                                        {:id (:id row)})))))
    (t/testing "a deleted_at change alone does not revalidate the historical reference"
      (t/is (some? (th/db-update! :file-media-object
                                  {:deleted-at (ct/now)}
                                  {:id (:id row)})))
      (t/is (= thumbnail-id
               (:thumbnail-id (th/db-get :file-media-object
                                         {:id (:id row)}
                                         {::db/remove-deleted false})))))))

(t/deftest legacy-reference-helper-rolls-back-on-error
  (let [file        (create-file)
        media-id    (create-storage-object "file-media-object")
        thumbnail-id (create-storage-object "file-object-thumbnail")
        row         (insert-media (:id file) media-id)]
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                            (th/with-legacy-media-reference
                              :file-media-object
                              (fn [cfg]
                                (db/update! cfg :file-media-object
                                            {:thumbnail-id thumbnail-id}
                                            {:id (:id row)})
                                (throw (ex-info "boom" {}))))))
    (t/is (nil? (:thumbnail-id (th/db-get :file-media-object {:id (:id row)}))))
    (t/is (= "O" (get (enabled-triggers) "file_media_object__check_bucket__tgr")))
    (t/is (= "23514" (sql-state-of
                      #(th/db-update! :file-media-object
                                      {:thumbnail-id thumbnail-id}
                                      {:id (:id row)}))))))
