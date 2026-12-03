;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.fdata-upsert-test
  "Covers the write contract of `fdata/upsert!` after the `legacy-db` backend
  became read-only."

  (:require
   [app.binfile.common :as bfc]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-snapshots :as fsnap]
   [app.storage :as sto]
   [app.storage.schema :as stsch]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- upsert-cause
  [params]
  (try
    (fdata/upsert! th/*system* params)
    nil
    (catch Exception cause
      cause)))

(t/deftest legacy-db-param-is-rejected
  ;; `legacy-db` is not a write backend anymore: the schema refuses it before
  ;; touching the database.
  (let [cause (upsert-cause {:id (uuid/next)
                             :file-id (uuid/next)
                             :type "snapshot"
                             :backend "legacy-db"
                             :storage-object-id nil
                             :data (byte-array [1 2 3])})]
    (t/is (some? cause))
    (t/is (= :assertion (:type (ex-data cause))))
    (t/is (= :data-validation (:code (ex-data cause))))))

(t/deftest upsert-reports-the-pointer-it-created
  ;; The write reports the object it created, so a caller that persists again
  ;; touches the current pointer instead of the replaced one.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        data    (byte-array [1 2 3])]

    (let [out (db/tx-run! th/*system*
                          (fn [cfg]
                            (fdata/upsert! cfg {:id                (:id file)
                                                :file-id           (:id file)
                                                :type              "main"
                                                :backend           "storage"
                                                :storage-object-id nil
                                                :data              data})))]
      (t/testing "a storage write reports the object it created"
        (t/is (true? (:written out)))
        (t/is (uuid? (:storage-object-id out)))
        (t/is (= (:storage-object-id out)
                 (:storage-object-id (th/db-get :file-data
                                                {:file-id (:id file)
                                                 :id (:id file)}))))))

    (let [previous (:storage-object-id (th/db-get :file-data
                                                  {:file-id (:id file)
                                                   :id (:id file)}))
          out      (db/tx-run! th/*system*
                               (fn [cfg]
                                 (fdata/upsert! cfg {:id                (:id file)
                                                     :file-id           (:id file)
                                                     :type              "main"
                                                     :backend           "db"
                                                     :storage-object-id previous
                                                     :data              data})))]
      (t/testing "a db write has no object to report"
        (t/is (true? (:written out)))
        (t/is (nil? (:storage-object-id out)))
        (t/is (nil? (:storage-object-id (th/db-get :file-data
                                                   {:file-id (:id file)
                                                    :id (:id file)}))))))))

(t/deftest upsert-rejects-a-stale-pointer
  ;; The write only replaces the row whose pointer the caller read. A stale
  ;; map must fail instead of touching the wrong object and leaking the blob.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        data    (byte-array [1 2 3])
        before  (th/db-get :file-data {:file-id (:id file) :id (:id file)})
        cause   (try
                  (db/tx-run! th/*system*
                              (fn [cfg]
                                (fdata/upsert! cfg {:id                (:id file)
                                                    :file-id           (:id file)
                                                    :type              "main"
                                                    :backend           "db"
                                                    :storage-object-id (uuid/next)
                                                    :data              data})))
                  nil
                  (catch clojure.lang.ExceptionInfo cause cause))]

    (t/is (= :stale-file-data-pointer (:code (ex-data cause))))

    (let [after (th/db-get :file-data {:file-id (:id file) :id (:id file)})]
      (t/testing "the row is untouched"
        (t/is (= (:backend before) (:backend after)))
        (t/is (= (:storage-object-id before) (:storage-object-id after)))
        (t/is (= (vec (:data before)) (vec (:data after))))))))

(t/deftest legacy-db-config-is-rejected-as-read-only
  ;; The configuration value is kept for reading old data, but a write with
  ;; it as the default backend fails with a clear message.
  (with-redefs [cf/config (assoc cf/config :file-data-backend "legacy-db")]
    (let [cause (upsert-cause {:id (uuid/next)
                               :file-id (uuid/next)
                               :type "snapshot"
                               :storage-object-id nil
                               :data (byte-array [1 2 3])})]
      (t/is (some? cause))
      (t/is (= :validation (:type (ex-data cause))))
      (t/is (= :legacy-backend-read-only (:code (ex-data cause)))))))

(t/deftest file-data-backend-defaults-to-db
  (t/is (= "db" (cf/get :file-data-backend))))

(t/deftest upsert-rejects-fragment-rows
  (let [cause (upsert-cause {:id (uuid/next)
                             :file-id (uuid/next)
                             :type "fragment"
                             :storage-object-id nil
                             :data (byte-array [1 2 3])})]
    (t/is (th/ex-of-code? cause :data-validation))))

(defn- create-fragment-collision-fixture
  []
  (let [profile  (th/create-profile* 1)
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile)
                                          :project-id (:default-project-id profile)}))
        file     (bfc/get-file th/*system* file-id :migrate? false)
        page-id  (first (get-in file [:data :pages]))
        id       (pmap/get-id (get-in file [:data :pages-index page-id]))
        content  (fdata/load-pointer th/*system* file-id id)
        snapshot (fsnap/create! th/*system* file {:profile-id (:id profile)})]
    {:file-id file-id :page-id page-id :id id :content content :snapshot-id (:id snapshot)}))

(defn- update-fragment-file
  [file-id mutate]
  (try
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)]
                    (bfc/update-file! cfg (mutate file)))))
    nil
    (catch clojure.lang.ExceptionInfo cause cause)))

(defn- get-main-bytes
  [file-id]
  (vec (:data (bfc/get-file th/*system* file-id :migrate? false :decode? false))))

(defn- get-file-data-row
  [file-id id]
  (th/db-get :file-data {:file-id file-id :id id}))

(defn- check-persisted-fragment-collision
  [{:keys [file-id page-id id content snapshot-id]} backend]
  (let [main-before     (get-main-bytes file-id)
        fragment-before (vec (:data (get-file-data-row file-id id)))
        snapshot-before (vec (:data (get-file-data-row file-id snapshot-id)))
        changed         (binding [pmap/*metadata* {:file-id file-id}]
                          (with-redefs [uuid/next (constantly id)]
                            (pmap/wrap (assoc content :name "Changed page"))))
        cause           (binding [cf/config (assoc cf/config :file-data-backend backend)]
                          (update-fragment-file file-id
                                                #(assoc-in % [:data :pages-index page-id] changed)))]
    (t/is (th/ex-of-code? cause :fragment-id-collision))
    (t/is (= "db" (:backend (get-file-data-row file-id id))))
    (t/is (= fragment-before (vec (:data (get-file-data-row file-id id)))))
    (t/is (= main-before (get-main-bytes file-id)))
    (t/is (= snapshot-before (vec (:data (get-file-data-row file-id snapshot-id)))))))

(t/deftest fragment-insert-cannot-overwrite-a-shared-db-fragment
  (check-persisted-fragment-collision (create-fragment-collision-fixture) "db"))

(t/deftest snapshot-upsert-cannot-overwrite-a-fragment
  (let [{:keys [file-id id]} (create-fragment-collision-fixture)
        before (vec (:data (get-file-data-row file-id id)))
        cause  (upsert-cause {:file-id file-id :id id :type "snapshot"
                              :storage-object-id nil :data (byte-array [1])})
        after  (get-file-data-row file-id id)]
    (t/is (th/ex-of-code? cause :stale-file-data-pointer))
    (t/is (= "fragment" (:type after)))
    (t/is (= before (vec (:data after))))))

(t/deftest rejected-fragment-insert-leaves-its-upload-for-gc
  (let [{:keys [file-id id] :as fixture} (create-fragment-collision-fixture)]
    (check-persisted-fragment-collision fixture "storage")
    (let [uploaded (->> (th/db-query :storage-object {:status "valid"})
                        (filterv (fn [{:keys [metadata]}]
                                   (let [metadata (stsch/decode-metadata metadata)]
                                     (and (= "file-data" (:bucket metadata))
                                          (= file-id (:file-id metadata))
                                          (= id (:id metadata)))))))
          object-id (:id (first uploaded))]
      (t/is (= 1 (count uploaded)))
      (when object-id
        (t/is (some? (:touched-at (first uploaded))))
        (t/is (nil? (:storage-object-id (get-file-data-row file-id id))))
        (th/run-task! :storage-gc-touched {:skip-delay true})
        (t/is (nil? (sto/get-object (::sto/storage th/*system*) object-id)))
        (t/is (some? (:deleted-at (th/db-get :storage-object {:id object-id}
                                             {::db/remove-deleted false}))))))))

(t/deftest fragment-writer-rejects-different-content-under-one-new-id
  (let [{:keys [file-id page-id content]} (create-fragment-collision-fixture)
        main-before (get-main-bytes file-id)
        pointer     (binding [pmap/*metadata* {:file-id file-id}]
                      (pmap/wrap content))
        id          (pmap/get-id pointer)
        cause       (update-fragment-file file-id
                                          #(-> %
                                               (assoc-in [:data :pages-index page-id] pointer)
                                               (assoc-in [:data :components] (assoc pointer :name "Different"))))]
    (t/is (th/ex-of-code? cause :fragment-id-collision))
    (t/is (nil? (get-file-data-row file-id id)))
    (t/is (= main-before (get-main-bytes file-id)))))

(t/deftest fragment-writer-rejects-a-new-fragment-with-the-id-of-a-clean-pointer
  (let [{:keys [file-id id]} (create-fragment-collision-fixture)
        pointer (binding [pmap/*metadata* {:file-id file-id}]
                  (with-redefs [uuid/next (constantly id)]
                    (pmap/wrap {})))
        before  (get-main-bytes file-id)
        cause   (update-fragment-file file-id #(assoc-in % [:data :components] pointer))]
    (t/is (th/ex-of-code? cause :fragment-id-collision))
    (t/is (= before (get-main-bytes file-id)))))

(t/deftest fragment-writer-inserts-identical-new-content-once
  (let [{:keys [file-id page-id content]} (create-fragment-collision-fixture)
        id      (uuid/next)
        [a b]   (binding [pmap/*metadata* {:file-id file-id}]
                  (with-redefs [uuid/next (constantly id)]
                    [(pmap/wrap content) (pmap/wrap content)]))]
    (t/is (nil? (update-fragment-file file-id #(-> %
                                                   (assoc-in [:data :pages-index page-id] a)
                                                   (assoc-in [:data :components] b)))))
    (let [data (:data (bfc/get-file th/*system* file-id :migrate? false))]
      (t/is (= id (pmap/get-id (get-in data [:pages-index page-id]))
               (pmap/get-id (:components data))))
      (t/is (= (:name content) (:name (fdata/load-pointer th/*system* file-id id)))))))

(defn- check-new-fragment-round-trip
  [backend]
  (let [{:keys [file-id]} (create-fragment-collision-fixture)
        data (get-in (bfc/get-file th/*system* file-id :migrate? false) [:data :pages-index])
        ids  (into #{} (map pmap/get-id) (vals data))]
    (binding [cf/config (assoc cf/config :file-data-backend backend)]
      (t/is (nil? (update-fragment-file file-id #(assoc-in % [:data :components] {})))))
    (let [pointer (get-in (bfc/get-file th/*system* file-id :migrate? false) [:data :components])
          id      (pmap/get-id pointer)
          row     (get-file-data-row file-id id)]
      (t/is (not (contains? ids id)))
      (t/is (= backend (:backend row)))
      (t/is (= (= backend "storage") (uuid? (:storage-object-id row))))
      (t/is (= {} (db/tx-run! th/*system* fdata/load-pointer file-id id))))))

(t/deftest new-fragment-round-trips-in-postgres
  (check-new-fragment-round-trip "db"))

(t/deftest new-fragment-round-trips-in-object-storage
  (check-new-fragment-round-trip "storage"))
