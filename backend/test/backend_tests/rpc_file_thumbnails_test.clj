;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-file-thumbnails-test
  (:require
   [app.common.pprint :as pp]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.media.svg :as svg]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.auth :as cauth]
   [app.setup.clock :as clock]
   [app.storage :as sto]
   [app.tokens :as tokens]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private evil-svg
  "An SVG that smuggles an event handler inside an attribute value."
  "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"64\" height=\"64\" id=\"x' onload='alert(1)\"><rect width=\"10\" height=\"10\"/></svg>")

(defn- stored-svg-attrs
  "Return the attributes of the SVG stored in the storage object `id`."
  [storage id]
  (let [sobject (sto/get-object storage id)
        content (slurp (sto/get-object-data storage sobject))]
    (:attrs (svg/parse-svg content))))

(defn- thumbnail-upload
  [profile file extra]
  (merge {::rpc/profile-id (:id profile)
          :file-id (:id file)
          :media {:filename "sample2.jpg"
                  :size 7923
                  :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                  :mtype "image/jpeg"}}
         extra))

(defn- await-thumbnail-step
  [result]
  (let [value (deref result 10000 ::timeout)]
    (when (= ::timeout value)
      (throw (ex-info "Timed out waiting for thumbnail upload" {})))
    value))

(defn- upload-across-deletion
  [params deletion]
  (let [uploaded (promise)
        proceed  (promise)
        put      sto/put-object!]
    (with-redefs [sto/put-object! (fn [storage options]
                                    (let [object (put storage options)]
                                      (deliver uploaded (:id object))
                                      (await-thumbnail-step proceed)
                                      object))]
      (let [request (future (th/multipart-command! params))]
        (try
          (let [media-id (await-thumbnail-step uploaded)]
            ;; Deletion must be able to commit before the upload is allowed
            ;; to return. This also checks that no parent lock spans storage I/O.
            (db/tx-run! th/*system*
                        (fn [cfg]
                          (db/exec-one! cfg ["SET LOCAL lock_timeout = '3s'"])
                          (deletion cfg)))
            (deliver proceed true)
            [(await-thumbnail-step request) media-id])
          (finally
            (deliver proceed true)
            (await-thumbnail-step request)))))))

(t/deftest file-thumbnail-cannot-be-inserted-after-file-deletion
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        key      {:file-id (:id file) :revn (:revn file)}
        params   (thumbnail-upload profile file {::th/type :create-file-thumbnail
                                                 :revn (:revn file)})
        [out id] (upload-across-deletion params
                                         #(db/update! % :file {:deleted-at (ct/now)} {:id (:id file)}))]
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (empty? (th/db-query :file-thumbnail key)))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id id}))))))

(t/deftest object-thumbnail-cannot-be-reactivated-after-project-deletion
  (let [profile  (th/create-profile* 1)
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:default-team-id profile)})
        file     (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        params   (thumbnail-upload profile file {::th/type :create-file-object-thumbnail
                                                 :object-id (thc/fmt-object-id (:id file) (uuid/next) (uuid/next) "frame")})
        key      (select-keys params [:file-id :object-id])
        initial  (th/multipart-command! params)]
    (t/is (nil? (:error initial)))
    (let [media-id   (:media-id (first (th/db-query :file-tagged-object-thumbnail key)))
          deleted-at (ct/now)
          [out _]    (upload-across-deletion
                      (assoc params :media {:filename "sample.jpg"
                                            :size 312043
                                            :path (th/tempfile "backend_tests/test_files/sample.jpg")
                                            :mtype "image/jpeg"})
                      (fn [cfg]
                        (db/update! cfg :project {:deleted-at deleted-at} {:id (:id project)})
                        (db/update! cfg :file-tagged-object-thumbnail {:deleted-at deleted-at} key)))
          row        (first (th/db-query :file-tagged-object-thumbnail key))]
      (t/is (th/ex-of-type? (:error out) :not-found))
      (t/is (= media-id (:media-id row)))
      (t/is (some? (:deleted-at row))))))

(t/deftest object-thumbnail-cannot-be-inserted-after-team-deletion
  (let [profile  (th/create-profile* 1)
        team-id  (:default-team-id profile)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        params   (thumbnail-upload profile file {::th/type :create-file-object-thumbnail
                                                 :object-id (thc/fmt-object-id (:id file) (uuid/next) (uuid/next) "frame")})
        [out id] (upload-across-deletion params
                                         #(db/update! % :team {:deleted-at (ct/now)} {:id team-id}))]
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (empty? (th/db-query :file-tagged-object-thumbnail (select-keys params [:file-id :object-id]))))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id id}))))))

(t/deftest thumbnail-attachment-defers-to-a-concurrent-parent-write
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        params  (thumbnail-upload profile file {::th/type :create-file-thumbnail
                                                :revn (:revn file)})]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :file {:deleted-at (ct/now)} {:id (:id file)})
                  (let [request (future (th/multipart-command! params))]
                    (try
                      (t/is (instance? java.sql.SQLTransientException
                                       (:error (await-thumbnail-step request))))
                      (finally
                        (future-cancel request))))))
    (t/is (empty? (th/db-query :file-thumbnail {:file-id (:id file)})))))

(t/deftest file-deletion-preserves-thumbnails-that-were-attached-first
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        params  (thumbnail-upload profile file {::th/type :create-file-thumbnail
                                                :revn (:revn file)})
        out     (th/multipart-command! params)]
    (t/is (nil? (:error out)))
    (t/is (th/success? (th/command! {::th/type :delete-file
                                     ::rpc/profile-id (:id profile)
                                     :id (:id file)})))
    (let [row (first (th/db-query :file-thumbnail {:file-id (:id file)}))]
      (t/is (= (get-in out [:result :id]) (:media-id row)))
      (t/is (nil? (:deleted-at row))))))

(t/deftest upsert-file-object-thumbnail
  (let [storage (::sto/storage th/*system*)
        profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        shid    (uuid/random)
        page-id (first (get-in file [:data :pages]))

        ;; Update file inserting a new frame object
        _       (th/update-file!
                 :file-id (:id file)
                 :profile-id (:id profile)
                 :revn 0
                 :vern 0
                 :changes
                 [{:type :add-obj
                   :page-id page-id
                   :id shid
                   :parent-id uuid/zero
                   :frame-id uuid/zero
                   :obj (cts/setup-shape
                         {:id shid
                          :name "Artboard"
                          :frame-id uuid/zero
                          :parent-id uuid/zero
                          :type :frame})}])

        data1   {::th/type :create-file-object-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :object-id (thc/fmt-object-id (:id file) page-id (uuid/next) "frame")
                 :media {:filename "sample.jpg"
                         :size 312043
                         :path (th/tempfile "backend_tests/test_files/sample.jpg")
                         :mtype "image/jpeg"}}

        data2   {::th/type :create-file-object-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :object-id (thc/fmt-object-id (:id file) page-id shid "frame")
                 :media {:filename "sample.jpg"
                         :size 7923
                         :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                         :mtype "image/jpeg"}}]

    (let [out (th/multipart-command! data1)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    (let [out (th/multipart-command! data2)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    ;; run the task again
    (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                (th/run-task! :storage-gc-touched {}))]
      (t/is (= 2 (:freeze res))))

    (let [[row1 row2 :as rows] (th/db-query :file-tagged-object-thumbnail
                                            {:file-id (:id file)}
                                            {:order-by [[:created-at :asc]]})]

      (t/is (= 2 (count rows)))
      (t/is (= (:file-id data1) (:file-id row1)))
      (t/is (= (:object-id data1) (:object-id row1)))
      (t/is (uuid? (:media-id row1)))
      (t/is (= (:file-id data2) (:file-id row2)))
      (t/is (= (:object-id data2) (:object-id row2)))
      (t/is (uuid? (:media-id row2)))

      (let [sobject (sto/get-object storage (:media-id row1))
            mobject (meta sobject)]
        (t/is (= "blake2b:4fdb63b8f3ffc81256ea79f13e53f366723b188554b5afed91b20897c14a1a8e" (:hash mobject)))
        (t/is (= "file-object-thumbnail" (:bucket mobject)))
        (t/is (= "image/jpeg" (:content-type mobject)))
        (t/is (= 312043 (:size sobject))))

      (let [sobject (sto/get-object storage (:media-id row2))
            mobject (meta sobject)]
        (t/is (= "blake2b:05870e3f8ee885841ee3799924d80805179ab57e6fde84a605d1068fd3138de9" (:hash mobject)))
        (t/is (= "file-object-thumbnail" (:bucket mobject)))
        (t/is (= "image/jpeg" (:content-type mobject)))
        (t/is (= 7923 (:size sobject))))

      (t/testing "file GC keeps both thumbnails, including the one without a frame"
        (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))
        (let [rows (th/db-query :file-tagged-object-thumbnail {:file-id (:id file)
                                                               :deleted-at nil})]
          (t/is (= #{(:object-id data1) (:object-id data2)}
                   (into #{} (map :object-id) rows)))))

      (let [out (th/command! {::th/type :delete-file-object-thumbnail
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :object-id (:object-id data1)})]
        (t/is (th/success? out)))

      ;; Only the explicitly deleted thumbnail row is purged.
      (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))

      ;; check if row2 related thumbnail row still exists
      (let [[row :as rows] (th/db-query :file-tagged-object-thumbnail
                                        {:file-id (:id file)}
                                        {:order-by [[:created-at :asc]]})]
        (t/is (= 1 (count rows)))
        (t/is (= (:file-id data2) (:file-id row)))
        (t/is (= (:object-id data2) (:object-id row)))
        (t/is (= (:media-id row2) (:media-id row))))

      ;; Check if storage objects still exists after file-gc
      (t/is (some? (sto/get-object storage (:media-id row1))))
      (t/is (some? (sto/get-object storage (:media-id row2))))

      ;; run the task again
      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                  (th/run-task! :storage-gc-touched {}))]
        (t/is (= 1 (:delete res)))
        (t/is (= 0 (:freeze res))))

      ;; check that storage object is still exists but is marked as deleted
      (let [row (th/db-get :storage-object {:id (:media-id row1)} {::db/remove-deleted false})]
        (t/is (some? (:deleted-at row))))

      ;; Run the storage gc deleted task, it should permanently delete
      ;; all storage objects related to the deleted thumbnails
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8}))]
        (let [res (th/run-task! :storage-gc-deleted {})]
          (t/is (= 1 (:deleted res)))))

      (t/is (nil? (sto/get-object storage (:media-id row1))))
      (t/is (some? (sto/get-object storage (:media-id row2))))

      ;; check that storage object is still exists but is marked as deleted.
      (let [row (th/db-get :storage-object {:id (:media-id row1)} {::db/remove-deleted false})]
        (t/is (nil? row))))))

(t/deftest create-file-thumbnail
  (let [storage (::sto/storage th/*system*)
        profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false
                                    :revn 3})

        data1   {::th/type :create-file-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :revn 2
                 :media {:filename "sample.jpg"
                         :size 7923
                         :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                         :mtype "image/jpeg"}}

        data2   {::th/type :create-file-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :revn 3
                 :media {:filename "sample.jpg"
                         :size 312043
                         :path (th/tempfile "backend_tests/test_files/sample.jpg")
                         :mtype "image/jpeg"}}]

    (let [out (th/multipart-command! data1)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (contains? (:result out) :uri)))

    (let [out (th/multipart-command! data2)]
      (t/is (nil? (:error out)))
      (t/is (contains? (:result out) :uri)))

    (let [[row1 row2 :as rows] (th/db-query :file-thumbnail
                                            {:file-id (:id file)}
                                            {:order-by [[:revn :asc]]})]
      (t/is (= 2 (count rows)))

      (t/is (= (:file-id data1) (:file-id row1)))
      (t/is (= (:revn data1) (:revn row1)))
      (t/is (uuid? (:media-id row1)))
      (t/is (= (:file-id data2) (:file-id row2)))
      (t/is (= (:revn data2) (:revn row2)))
      (t/is (uuid? (:media-id row2)))

      (let [sobject (sto/get-object storage (:media-id row1))
            mobject (meta sobject)]
        (t/is (= "blake2b:05870e3f8ee885841ee3799924d80805179ab57e6fde84a605d1068fd3138de9" (:hash mobject)))
        (t/is (= "file-thumbnail" (:bucket mobject)))
        (t/is (= "image/jpeg" (:content-type mobject)))
        (t/is (= 7923 (:size sobject))))

      (let [sobject (sto/get-object storage (:media-id row2))
            mobject (meta sobject)]
        (t/is (= "blake2b:4fdb63b8f3ffc81256ea79f13e53f366723b188554b5afed91b20897c14a1a8e" (:hash mobject)))
        (t/is (= "file-thumbnail" (:bucket mobject)))
        (t/is (= "image/jpeg" (:content-type mobject)))
        (t/is (= 312043 (:size sobject))))

      (t/testing "file GC preserves older thumbnail revisions"
        (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))
        (let [rows (th/db-query :file-thumbnail {:file-id (:id file) :deleted-at nil})]
          (t/is (= #{2 3} (into #{} (map :revn) rows)))))

      (t/testing "file purge removes retained thumbnails"
        (let [out (th/command! {::th/type :delete-file
                                ::rpc/profile-id (:id profile)
                                :id (:id file)})]
          (t/is (th/success? out)))
        (th/run-pending-jobs)

        (t/is (= {:processed 0} (th/run-task! :purge-file-assets)))
        (let [rows (th/db-query :file-thumbnail {:file-id (:id file)})]
          (t/is (= #{2 3} (into #{} (map :revn) rows)))
          (t/is (every? (comp nil? :deleted-at) rows)))

        (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id file)})
        (t/is (= {:admitted 1} (th/run-task! :purge-file-scheduler {})))
        (let [row (first (th/db-query :job {:status "new" :queue "maintenance" :name "purge-file"}))]
          (t/is (= "completed" (:status (th/execute-job th/*system* row)))))
        (t/is (empty? (th/db-query :file-thumbnail {:file-id (:id file)})))
        (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))

        (let [result (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 9}))]
                       (th/run-task! :storage-gc-touched {}))]
          (t/is (= 2 (:delete result))))
        (t/is (nil? (sto/get-object storage (:media-id row1))))
        (t/is (nil? (sto/get-object storage (:media-id row2))))

        (let [result (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 17}))]
                       (th/run-task! :storage-gc-deleted {}))]
          (t/is (= 2 (:deleted result))))
        (t/is (nil? (th/db-get :storage-object {:id (:media-id row1)}
                               {::db/remove-deleted false})))
        (t/is (nil? (th/db-get :storage-object {:id (:media-id row2)}
                               {::db/remove-deleted false})))))))

(t/deftest create-file-object-thumbnail-sanitizes-svg
  (let [storage (::sto/storage th/*system*)
        profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})]
    (th/with-temp-file [path evil-svg]
      (let [data {::th/type :create-file-object-thumbnail
                  ::rpc/profile-id (:id profile)
                  :file-id (:id file)
                  :object-id (thc/fmt-object-id (:id file) (uuid/next) (uuid/next) "frame")
                  :media {:filename "evil.svg"
                          :size (fs/size path)
                          :path path
                          :mtype "image/svg+xml"}}]

        (let [out (th/multipart-command! data)]
          (t/is (nil? (:error out))))

        (let [[row] (th/db-query :file-tagged-object-thumbnail
                                 {:file-id (:id file)}
                                 {:order-by [[:created-at :asc]]})]
          (t/is (some? row))

          (let [attrs (stored-svg-attrs storage (:media-id row))]
            (t/is (not (contains? attrs :onload)))
            (t/is (= "x' onload='alert(1)" (get attrs :id)))))))))

(t/deftest create-file-thumbnail-sanitizes-svg
  (let [storage (::sto/storage th/*system*)
        profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false
                                    :revn 1})]
    (th/with-temp-file [path evil-svg]
      (let [data {::th/type :create-file-thumbnail
                  ::rpc/profile-id (:id profile)
                  :file-id (:id file)
                  :revn 1
                  :media {:filename "evil.svg"
                          :size (fs/size path)
                          :path path
                          :mtype "image/svg+xml"}}]

        (let [out (th/multipart-command! data)]
          (t/is (nil? (:error out))))

        (let [[row] (th/db-query :file-thumbnail
                                 {:file-id (:id file)}
                                 {:order-by [[:revn :asc]]})]
          (t/is (some? row))

          (let [attrs (stored-svg-attrs storage (:media-id row))]
            (t/is (not (contains? attrs :onload)))
            (t/is (= "x' onload='alert(1)" (get attrs :id)))))))))

(t/deftest create-file-thumbnail-requires-edit-permissions
  (let [owner  (th/create-profile* 1)
        viewer (th/create-profile* 2)
        file   (th/create-file* 1 {:profile-id (:id owner)
                                   :project-id (:default-project-id owner)
                                   :is-shared false
                                   :revn 1})
        _      (th/create-file-role* {:file-id (:id file)
                                      :profile-id (:id viewer)
                                      :role :viewer})
        data   {::th/type :create-file-thumbnail
                ::rpc/profile-id (:id viewer)
                :file-id (:id file)
                :revn 1
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}
        out    (th/multipart-command! data)
        error  (:error out)]

    (t/is (nil? (:result out)))
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))
    (t/is (= 0 (count (th/db-query :file-thumbnail {:file-id (:id file)}))))))

(t/deftest error-on-direct-storage-obj-deletion
  (let [storage (::sto/storage th/*system*)
        profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false
                                    :revn 3
                                    :vern 0})

        data1   {::th/type :create-file-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :revn 2
                 :media {:filename "sample.jpg"
                         :size 7923
                         :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                         :mtype "image/jpeg"}}]

    (let [out (th/multipart-command! data1)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (contains? (:result out) :uri)))

    (let [[row1 :as rows] (th/db-query :file-thumbnail {:file-id (:id file)})]
      (t/is (= 1 (count rows)))

      (t/is (thrown? org.postgresql.util.PSQLException
                     (th/db-delete! :storage-object {:id (:media-id row1)}))))))

(t/deftest get-file-object-thumbnail
  (let [storage (::sto/storage th/*system*)
        profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        data   {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :object-id (thc/fmt-object-id (:id file) (uuid/next) (uuid/next) "frame")
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}]

    (let [out (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    (let [[row :as rows] (th/db-query :file-tagged-object-thumbnail
                                      {:file-id (:id file)}
                                      {:order-by [[:created-at :asc]]})]
      (t/is (= 1 (count rows)))

      (t/is (= (:file-id data) (:file-id row)))
      (t/is (= (:object-id data) (:object-id row)))
      (t/is (uuid? (:media-id row))))

    (let [params {::th/type :get-file-object-thumbnails
                  ::rpc/profile-id (:id profile)
                  :file-id (:id file)}
          out    (th/multipart-command! params)]

      ;; (th/print-result! out)

      (let [result (:result out)]
        (t/is (contains? result (:object-id data)))))))

(t/deftest create-file-object-thumbnail
  (th/db-delete! :task {:name "object-update"})
  (let [storage (::sto/storage th/*system*)
        profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        data    {::th/type :create-file-object-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :object-id (thc/fmt-object-id (:id file) (uuid/next) (uuid/next) "frame")
                 :media {:filename "sample.jpg"
                         :mtype "image/jpeg"}}]

    (let [data (update data :media
                       (fn [media]
                         (-> media
                             (assoc :path (th/tempfile "backend_tests/test_files/sample2.jpg"))
                             (assoc :size 7923))))
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    (let [data (update data :media
                       (fn [media]
                         (-> media
                             (assoc :path (th/tempfile "backend_tests/test_files/sample.jpg"))
                             (assoc :size 312043))))
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))))

;; --- delete-file-object-thumbnails (batch)

(t/deftest delete-file-object-thumbnails-basic
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (first (get-in file [:data :pages]))
        oid1    (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")
        oid2    (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")
        oid3    (thc/fmt-object-id (:id file) page-id (uuid/random) "component")]

    ;; Create three thumbnails
    (doseq [[oid tag] [[oid1 "frame"] [oid2 "frame"] [oid3 "component"]]]
      (let [data   {::th/type :create-file-object-thumbnail
                    ::rpc/profile-id (:id profile)
                    :file-id (:id file)
                    :object-id oid
                    :tag tag
                    :media {:filename "sample.jpg"
                            :size 7923
                            :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                            :mtype "image/jpeg"}}
            out    (th/multipart-command! data)]
        (t/is (nil? (:error out)))
        (t/is (map? (:result out)))))

    ;; Verify all three exist and are not soft-deleted
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {::db/remove-deleted false
                             :order-by [[:created-at :asc]]})]
      (t/is (= 3 (count rows)))
      (doseq [row rows]
        (t/is (nil? (:deleted-at row)))))

    ;; Batch delete all three
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids [oid1 oid2 oid3]}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; Verify all three are now soft-deleted
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {::db/remove-deleted false
                             :order-by [[:created-at :asc]]})]
      (t/is (= 3 (count rows)))
      (doseq [row rows]
        (t/is (some? (:deleted-at row)))))))

(t/deftest delete-file-object-thumbnails-empty
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        data    {::th/type :delete-file-object-thumbnails
                 ::rpc/profile-id (:id profile)
                 :object-ids []}
        out     (th/multipart-command! data)]
    (t/is (nil? (:error out)))
    (t/is (nil? (:result out)))))

(t/deftest delete-file-object-thumbnails-non-existent
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (first (get-in file [:data :pages]))
        oid1    (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")
        oid2    (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")]

    ;; Batch delete non-existent object-ids (no thumbnails were created)
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids [oid1 oid2]}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))))

(t/deftest delete-file-object-thumbnails-mixed-exists
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (first (get-in file [:data :pages]))
        oid1    (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")
        oid2    (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")
        oid3    (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")]

    ;; Create only one thumbnail
    (let [data {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :object-id oid1
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    ;; Batch delete mix of existing and non-existing
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids [oid1 oid2 oid3]}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; Verify oid1 is soft-deleted, others don't exist
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {::db/remove-deleted false})]
      (t/is (= 1 (count rows)))
      (t/is (= oid1 (:object-id (first rows))))
      (t/is (some? (:deleted-at (first rows)))))))

(t/deftest delete-file-object-thumbnails-already-deleted
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (first (get-in file [:data :pages]))
        oid     (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")]

    ;; Create a thumbnail
    (let [data {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :object-id oid
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    ;; First batch delete
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids [oid]}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; Second batch delete (idempotent — no rows match deleted_at IS NULL)
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids [oid]}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; Verify still 1 row, still soft-deleted, not duplicated
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {::db/remove-deleted false})]
      (t/is (= 1 (count rows)))
      (t/is (= oid (:object-id (first rows))))
      (t/is (some? (:deleted-at (first rows)))))))

(t/deftest delete-file-object-thumbnails-unauthorized
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        file     (th/create-file* 1 {:profile-id (:id profile1)
                                     :project-id (:default-project-id profile1)
                                     :is-shared false})
        page-id  (first (get-in file [:data :pages]))
        oid      (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")]

    ;; profile1 creates a thumbnail on their file
    (let [data {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile1)
                :file-id (:id file)
                :object-id oid
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    ;; profile2 tries to batch delete thumbnails from profile1's file
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile2)
                :object-ids [oid]}
          out  (th/multipart-command! data)]
      (t/is (some? (:error out)))
      (t/is (th/ex-info? (:error out)))
      (t/is (= :not-found (th/ex-type (:error out)))))

    ;; Verify the thumbnail is NOT deleted
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {::db/remove-deleted false})]
      (t/is (= 1 (count rows)))
      (t/is (nil? (:deleted-at (first rows)))))))

(t/deftest delete-file-object-thumbnails-cross-file
  (let [profile  (th/create-profile* 1)
        file1    (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        file2    (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        page1-id (first (get-in file1 [:data :pages]))
        page2-id (first (get-in file2 [:data :pages]))
        oid1     (thc/fmt-object-id (:id file1) page1-id (uuid/random) "frame")
        oid2     (thc/fmt-object-id (:id file2) page2-id (uuid/random) "frame")]

    ;; Create thumbnails on both files
    (doseq [[oid fid] [[oid1 (:id file1)] [oid2 (:id file2)]]]
      (let [data {::th/type :create-file-object-thumbnail
                  ::rpc/profile-id (:id profile)
                  :file-id fid
                  :object-id oid
                  :media {:filename "sample.jpg"
                          :size 7923
                          :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                          :mtype "image/jpeg"}}
            out  (th/multipart-command! data)]
        (t/is (nil? (:error out)))
        (t/is (map? (:result out)))))

    ;; Batch delete from both files in one call
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids [oid1 oid2]}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; Verify both are soft-deleted
    (let [rows1 (th/db-query :file-tagged-object-thumbnail
                             {:file-id (:id file1)}
                             {::db/remove-deleted false})
          rows2 (th/db-query :file-tagged-object-thumbnail
                             {:file-id (:id file2)}
                             {::db/remove-deleted false})]
      (t/is (= 1 (count rows1)))
      (t/is (some? (:deleted-at (first rows1))))
      (t/is (= 1 (count rows2)))
      (t/is (some? (:deleted-at (first rows2)))))))

(t/deftest delete-file-object-thumbnails-cross-file-unauthorized
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        file1    (th/create-file* 1 {:profile-id (:id profile1)
                                     :project-id (:default-project-id profile1)
                                     :is-shared false})
        file2    (th/create-file* 2 {:profile-id (:id profile2)
                                     :project-id (:default-project-id profile2)
                                     :is-shared false})
        page1-id (first (get-in file1 [:data :pages]))
        page2-id (first (get-in file2 [:data :pages]))
        oid1     (thc/fmt-object-id (:id file1) page1-id (uuid/random) "frame")
        oid2     (thc/fmt-object-id (:id file2) page2-id (uuid/random) "frame")]

    ;; Create thumbnails on both files (by their respective owners)
    (let [data {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile1)
                :file-id (:id file1)
                :object-id oid1
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    (let [data {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile2)
                :file-id (:id file2)
                :object-id oid2
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    ;; profile1 tries to batch delete thumbnails from both files
    ;; (profile1 does NOT have access to file2)
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile1)
                :object-ids [oid1 oid2]}
          out  (th/multipart-command! data)]
      (t/is (some? (:error out)))
      (t/is (th/ex-info? (:error out)))
      (t/is (= :not-found (th/ex-type (:error out)))))

    ;; Verify NEITHER thumbnail was deleted (all-or-nothing)
    (let [rows1 (th/db-query :file-tagged-object-thumbnail
                             {:file-id (:id file1)}
                             {::db/remove-deleted false})
          rows2 (th/db-query :file-tagged-object-thumbnail
                             {:file-id (:id file2)}
                             {::db/remove-deleted false})]
      (t/is (= 1 (count rows1)))
      (t/is (nil? (:deleted-at (first rows1))))
      (t/is (= 1 (count rows2)))
      (t/is (nil? (:deleted-at (first rows2)))))))

(t/deftest delete-file-object-thumbnails-media-touch
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (first (get-in file [:data :pages]))
        oid1    (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")
        oid2    (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")]

    ;; Create two thumbnails
    (let [data {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :object-id oid1
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    (let [data {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :object-id oid2
                :media {:filename "sample.jpg"
                        :size 312043
                        :path (th/tempfile "backend_tests/test_files/sample.jpg")
                        :mtype "image/jpeg"}}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    ;; Get media-ids for both thumbnails
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {:order-by [[:created-at :asc]]})
          mid1 (:media-id (first rows))
          mid2 (:media-id (second rows))]

      ;; Verify storage objects exist (they are created with touched-at already set)
      (t/is (some? (th/db-get :storage-object {:id mid1})))
      (t/is (some? (th/db-get :storage-object {:id mid2})))

      ;; Batch delete both thumbnails
      (let [data {::th/type :delete-file-object-thumbnails
                  ::rpc/profile-id (:id profile)
                  :object-ids [oid1 oid2]}
            out  (th/multipart-command! data)]
        (t/is (nil? (:error out)))
        (t/is (nil? (:result out))))

      ;; After soft-delete, storage objects should STILL exist
      ;; (they are only garbage-collected later by storage-gc-touched task)
      (t/is (some? (th/db-get :storage-object {:id mid1})))
      (t/is (some? (th/db-get :storage-object {:id mid2}))))))

(t/deftest delete-file-object-thumbnails-max-batch
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (first (get-in file [:data :pages]))
        cnt     200
        oids    (vec (repeatedly cnt
                                 #(thc/fmt-object-id (:id file) page-id
                                                     (uuid/random) "frame")))]

    ;; Create 200 thumbnails
    (doseq [oid oids]
      (let [data {::th/type :create-file-object-thumbnail
                  ::rpc/profile-id (:id profile)
                  :file-id (:id file)
                  :object-id oid
                  :media {:filename "sample.jpg"
                          :size 7923
                          :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                          :mtype "image/jpeg"}}
            out  (th/multipart-command! data)]
        (t/is (nil? (:error out)))
        (t/is (map? (:result out)))))

    ;; Verify all 200 exist
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {::db/remove-deleted false})]
      (t/is (= cnt (count rows))))

    ;; Batch delete all 200 in one call
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids oids}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; Verify all 200 are now soft-deleted
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {::db/remove-deleted false})]
      (t/is (= cnt (count rows)))
      (doseq [row rows]
        (t/is (some? (:deleted-at row)))))))

(t/deftest delete-file-object-thumbnails-single
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (first (get-in file [:data :pages]))
        oid     (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")]

    ;; Create a single thumbnail
    (let [data {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :object-id oid
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    ;; Batch delete just one
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids [oid]}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; Verify it's soft-deleted
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {::db/remove-deleted false})]
      (t/is (= 1 (count rows)))
      (t/is (some? (:deleted-at (first rows)))))))

(t/deftest delete-file-object-thumbnails-same-object-twice-in-batch
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (first (get-in file [:data :pages]))
        oid     (thc/fmt-object-id (:id file) page-id (uuid/random) "frame")]

    ;; Create one thumbnail
    (let [data {::th/type :create-file-object-thumbnail
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :object-id oid
                :media {:filename "sample.jpg"
                        :size 7923
                        :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                        :mtype "image/jpeg"}}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (map? (:result out))))

    ;; Batch delete with the same object-id listed twice
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids [oid oid]}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; Verify it's soft-deleted (only one row)
    (let [rows (th/db-query :file-tagged-object-thumbnail
                            {:file-id (:id file)}
                            {::db/remove-deleted false})]
      (t/is (= 1 (count rows)))
      (t/is (some? (:deleted-at (first rows)))))))

(t/deftest delete-file-object-thumbnails-keeps-other-files-intact
  (let [profile  (th/create-profile* 1)
        file1    (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        file2    (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        page1-id (first (get-in file1 [:data :pages]))
        page2-id (first (get-in file2 [:data :pages]))
        oid1     (thc/fmt-object-id (:id file1) page1-id (uuid/random) "frame")
        oid2     (thc/fmt-object-id (:id file2) page2-id (uuid/random) "frame")]

    ;; Create thumbnails on both files
    (doseq [[oid fid] [[oid1 (:id file1)] [oid2 (:id file2)]]]
      (let [data {::th/type :create-file-object-thumbnail
                  ::rpc/profile-id (:id profile)
                  :file-id fid
                  :object-id oid
                  :media {:filename "sample.jpg"
                          :size 7923
                          :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                          :mtype "image/jpeg"}}
            out  (th/multipart-command! data)]
        (t/is (nil? (:error out)))
        (t/is (map? (:result out)))))

    ;; Delete only thumbnail from file1
    (let [data {::th/type :delete-file-object-thumbnails
                ::rpc/profile-id (:id profile)
                :object-ids [oid1]}
          out  (th/multipart-command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; Verify file1's thumbnail is deleted, file2's is not
    (let [rows1 (th/db-query :file-tagged-object-thumbnail
                             {:file-id (:id file1)}
                             {::db/remove-deleted false})
          rows2 (th/db-query :file-tagged-object-thumbnail
                             {:file-id (:id file2)}
                             {::db/remove-deleted false})]
      (t/is (= 1 (count rows1)))
      (t/is (some? (:deleted-at (first rows1))))
      (t/is (= 1 (count rows2)))
      (t/is (nil? (:deleted-at (first rows2)))))))

(t/deftest rejects-forged-path-on-create-file-thumbnail
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        data    {::th/type :create-file-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :revn 1
                 :media {:filename "x.png"
                         :size 1
                         :path (fs/path "/etc/passwd")
                         :mtype "image/png"}}
        out     (th/command! data)
        error   (:error out)]
    (t/is (nil? (:result out)))
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :validation))
    (t/is (th/ex-of-code? error :params-validation))
    (t/is (= 0 (count (th/db-query :file-thumbnail {:file-id (:id file)}))))))

(t/deftest create-file-object-thumbnail-refuses-an-id-the-export-cannot-read
  ;; The export reads the object id as `file/page/frame/tag` and skips a row it
  ;; cannot parse, so the row would be a thumbnail the package never carries.
  ;; The creation is the last place that can refuse it.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        base    {::th/type :create-file-object-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id file-id
                 :media {:filename "sample.jpg"
                         :size 7923
                         :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                         :mtype "image/jpeg"}}]

    (doseq [[label params]
            [["a short id"
              {:object-id "test-key"}]
             ["the id of another file"
              {:object-id (thc/fmt-object-id (uuid/next) (uuid/next) (uuid/next) "frame")}]
             ["a segment that is not a uuid"
              {:object-id (str file-id "/not-a-uuid/" (uuid/next) "/frame")}]
             ["a blank tag"
              {:tag " "
               :object-id (thc/fmt-object-id file-id (uuid/next) (uuid/next) " ")}]
             ["a trailing separator"
              {:object-id (str (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame") "/")}]]]
      (let [out (th/multipart-command! (merge base params))]
        (t/is (some? (:error out)) label)
        (t/is (th/ex-of-code? (:error out) :params-validation) label)))

    (t/is (= 0 (count (th/db-query :file-tagged-object-thumbnail
                                   {:file-id file-id})))
          "no row is stored for a refused id")))

(t/deftest rejects-forged-path-on-create-file-object-thumbnail
  ;; The object id passes the schema, so the command reaches the upload-path
  ;; guard: the test fails if that guard disappears. The code alone would not
  ;; prove it, because the schema rejects an id with the same code and hint, so
  ;; the hint is the part that names the guard.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        data    {::th/type :create-file-object-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :object-id (thc/fmt-object-id (:id file) (uuid/next)
                                               (uuid/next) "frame")
                 :media {:filename "x.png"
                         :size 1
                         :path (fs/path "/etc/passwd")
                         :mtype "image/png"}}
        out     (th/multipart-command! data)
        error   (:error out)]
    (t/is (nil? (:result out)))
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :validation))
    (t/is (th/ex-of-code? error :params-validation))
    (t/is (= "invalid upload path" (:hint (ex-data error)))
          "the refusal comes from the upload-path guard")
    (t/is (= 0 (count (th/db-query :file-tagged-object-thumbnail {:file-id (:id file)}))))))

(t/deftest create-file-object-thumbnail-refuses-a-tag-the-key-cannot-carry
  ;; The tag is one segment of the thumbnail key in an exported package
  ;; (`tag/page-id/frame-id`), so it cannot carry the separator and must match
  ;; the last segment of the object id, which is the one the export reads.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        base    {::th/type :create-file-object-thumbnail
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :media {:filename "sample.jpg"
                         :size 7923
                         :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                         :mtype "image/jpeg"}}]

    (t/testing "a tag with the key separator is refused"
      (let [out (th/multipart-command!
                 (assoc base
                        :tag "bad/tag"
                        :object-id (thc/fmt-object-id (:id file) (uuid/next)
                                                      (uuid/next) "bad/tag")))]
        (t/is (some? (:error out)))))

    (t/testing "a tag with a control character is refused"
      (let [out (th/multipart-command!
                 (assoc base
                        :tag (str "bad" (char 9) "tag")
                        :object-id (thc/fmt-object-id (:id file) (uuid/next)
                                                      (uuid/next) (str "bad" (char 9) "tag"))))]
        (t/is (some? (:error out)))))

    (t/testing "an object id whose last segment is not the tag is refused"
      (let [out (th/multipart-command!
                 (assoc base
                        :tag "component"
                        :object-id (thc/fmt-object-id (:id file) (uuid/next)
                                                      (uuid/next) "frame")))]
        (t/is (some? (:error out)))))

    (t/testing "a well formed pair is accepted"
      (let [out (th/multipart-command!
                 (assoc base
                        :tag "frame"
                        :object-id (thc/fmt-object-id (:id file) (uuid/next)
                                                      (uuid/next) "frame")))]
        (t/is (nil? (:error out)))
        (t/is (map? (:result out)))))))
