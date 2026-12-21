;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-management-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.pprint :as pp]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http :as http]
   [app.loggers.audit :as audit]
   [app.nitrate :as nitrate]
   [app.rpc :as rpc]
   [app.rpc.commands.management :as management]
   [app.rpc.commands.projects :as projects]
   [app.rpc.notifications :as notifications]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [backend-tests.storage-test :refer [configure-storage-backend]]
   [buddy.core.bytes :as b]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [mockery.core :refer [with-mocks]])
  (:import
   java.util.concurrent.CountDownLatch
   java.util.concurrent.TimeUnit))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- update-file!
  [& {:keys [profile-id file-id changes revn] :or {revn 0}}]
  (let [params {::th/type :update-file
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/random)
                :revn revn
                :vern 0
                :features cfeat/supported-features
                :changes changes}
        out    (th/command! params)]
    ;; (th/print-result! out)
    (t/is (nil? (:error out)))
    (:result out)))

(t/deftest upload-tempfile-returns-fresh-object-for-same-content
  (let [profile (th/create-profile* 1 {:is-active true})
        path    (th/tempfile "backend_tests/test_files/sample.png")
        params  {::th/type :upload-tempfile
                 ::rpc/profile-id (:id profile)
                 :content {:filename "export.png"
                           :path path
                           :mtype "image/png"
                           :size (fs/size path)}}
        config  (assoc cf/config :public-uri "https://example.com/penpot")
        out1    (binding [cf/config config]
                  (th/multipart-management-command! params))
        out2    (binding [cf/config config]
                  (th/multipart-management-command! params))]
    (t/is (nil? (:error out1)))
    (t/is (nil? (:error out2)))
    (t/is (str/starts-with? (str (get-in out1 [:result :uri]))
                            "https://example.com/penpot/assets/by-id/"))
    (t/is (not= (get-in out1 [:result :id])
                (get-in out2 [:result :id])))))

(t/deftest upload-tempfile-rejects-html-content-type
  ;; N2-13: upload-tempfile must reject non-allowed content types
  (let [profile (th/create-profile* 1 {:is-active true})
        path    (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "test-upload-tempfile-")
        _       (io/write* path "<script>alert(1)</script>")
        params  {::th/type :upload-tempfile
                 ::rpc/profile-id (:id profile)
                 :content {:filename "evil.html"
                           :path path
                           :mtype "text/html"
                           :size 27}}
        out     (th/multipart-management-command! params)]
    (t/is (some? (:error out)))
    (t/is (= :validation (th/ex-type (:error out))))
    (t/is (= :media-type-not-allowed (th/ex-code (:error out))))))

(t/deftest upload-tempfile-rejects-a-key-it-does-not-declare
  (let [out (th/management-command! {::th/type :upload-tempfile
                                     ::rpc/auth-key-id :nexus})]
    (t/is (some? (:error out)))
    (t/is (= :authorization (th/ex-type (:error out))))
    (t/is (= :shared-key-not-allowed (th/ex-code (:error out))))))

(t/deftest upload-tempfile-accepts-both-declared-keys
  (let [profile (th/create-profile* 1 {:is-active true})]
    (doseq [key-id [:exporter :media-processor]]
      (let [path (th/tempfile "backend_tests/test_files/sample.png")
            out  (th/multipart-management-command!
                  {::th/type :upload-tempfile
                   ::rpc/auth-key-id key-id
                   ::rpc/profile-id (:id profile)
                   :content {:filename "export.png"
                             :path path
                             :mtype "image/png"
                             :size (fs/size path)}})]
        (t/is (nil? (:error out)) (name key-id))))))

(t/deftest duplicate-file
  (let [storage (-> (:app.storage/storage th/*system*)
                    (configure-storage-backend))

        sobject (sto/put-object! storage {::sto/content (sto/content "content")
                                          :content-type "text/plain"})
        profile (th/create-profile* 1 {:is-active true})
        project (th/create-project* 1 {:team-id (:default-team-id profile)
                                       :profile-id (:id profile)})
        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project)
                                    :is-shared true})

        libl    (th/link-file-to-library* {:file-id (:id file1)
                                           :library-id (:id file2)})

        mobj    (th/create-file-media-object* {:file-id (:id file1)
                                               :is-local false
                                               :media-id (:id sobject)})]
    (update-file!
     :file-id (:id file1)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-media
       :object mobj}])

    (let [data {::th/type :duplicate-file
                ::rpc/profile-id (:id profile)
                :file-id (:id file1)
                :name "file 1 (copy)"}
          out  (th/command! data)]

      ;; (th/print-result! out)

      ;; Check that result is correct
      (t/is (nil? (:error out)))
      (let [result (:result out)]
        ;; Check that the returned result is a file but has different id
        ;; and different name.
        (t/is (= "file 1 (copy)" (:name result)))
        (t/is (not= (:id file1) (:id result)))

        ;; Check that the new file has a correct file library relation
        (let [[item :as rows] (th/db-query :file-library-rel {:file-id (:id result)})]
          (t/is (= 1 (count rows)))
          (t/is (= (:id file2) (:library-file-id item))))

        ;; Check that the new file has a correct file media objects
        (let [[item :as rows] (th/db-query :file-media-object {:file-id (:id result)})]
          (t/is (= 1 (count rows)))

          ;; Check that both items have different ids
          (t/is (not= (:id item) (:id mobj)))

          ;; check that both file-media-objects points to the same storage object.
          (t/is (= (:media-id item) (:media-id mobj)))
          (t/is (= (:media-id item) (:id sobject)))

          ;; The response carries the file metadata only
          (t/is (not (contains? result :data))))

        ;; Check the total number of files
        (let [rows (th/db-query :file {:project-id (:id project)})]
          (t/is (= 3 (count rows))))))))

(t/deftest duplicate-file-does-not-touch-the-source-storage-object
  (let [profile (th/create-profile* 1 {:is-active true})
        project (th/create-project* 1 {:team-id (:default-team-id profile)
                                       :profile-id (:id profile)})
        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)})]

    (th/run-task! :offload-file-data {:file-id (:id file1)})
    (th/run-task! :storage-gc-touched {:skip-delay true})

    (let [sobject (:storage-object-id (th/db-get :file-data {:file-id (:id file1)
                                                             :id (:id file1)}))]
      (t/is (uuid? sobject))
      (t/is (nil? (:touched-at (th/db-get :storage-object {:id sobject}
                                          {::db/remove-deleted false}))))

      (let [out (th/command! {::th/type :duplicate-file
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file1)})]
        (t/is (nil? (:error out)))
        (t/is (not (contains? (:result out) :storage-object-id)))

        (t/testing "duplication does not write to the source object"
          (t/is (nil? (:touched-at (th/db-get :storage-object {:id sobject}
                                              {::db/remove-deleted false})))))

        (let [file-id (:id (:result out))
              row     (th/db-get :file-data {:file-id file-id :id file-id})]
          (t/testing "the new file does not inherit the source pointer"
            (t/is (= "db" (:backend row)))
            (t/is (nil? (:storage-object-id row)))
            (t/is (bytes? (:data row)))))))))

(t/deftest duplicate-file-with-deleted-relations
  (let [storage (-> (:app.storage/storage th/*system*)
                    (configure-storage-backend))
        sobject (sto/put-object! storage {::sto/content (sto/content "content")
                                          :content-type "text/plain"})
        profile (th/create-profile* 1 {:is-active true})

        project (th/create-project* 1 {:team-id (:default-team-id profile)
                                       :profile-id (:id profile)})

        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project)
                                    :is-shared true})

        libl    (th/link-file-to-library* {:file-id (:id file1)
                                           :library-id (:id file2)})

        mobj    (th/create-file-media-object* {:file-id (:id file1)
                                               :is-local false
                                               :media-id (:id sobject)})]

    (th/mark-file-deleted* {:id (:id file2)})
    (sto/del-object! storage (:id sobject))

    (let [data {::th/type :duplicate-file
                ::rpc/profile-id (:id profile)
                :file-id (:id file1)
                :name "file 1 (copy)"}
          out  (th/command! data)]

      ;; (th/print-result! out)

      ;; Check that result is correct
      (t/is (nil? (:error out)))
      (let [result (:result out)]

        ;; Check that the returned result is a file but has different id
        ;; and different name.
        (t/is (= "file 1 (copy)" (:name result)))
        (t/is (not= (:id file1) (:id result)))

        ;; Check that there are no relation to a deleted library
        (let [[item :as rows] (th/db-query :file-library-rel {:file-id (:id result)})]
          (t/is (= 0 (count rows))))

        ;; Check that the new file has no media objects
        (let [[item :as rows] (th/db-query :file-media-object {:file-id (:id result)})]
          (t/is (= 0 (count rows))))

        ;; Check the total number of files
        (let [rows (th/db-query :file {:project-id (:id project)})]
          (t/is (= 3 (count rows))))))))

(t/deftest duplicate-project
  (let [storage (-> (:app.storage/storage th/*system*)
                    (configure-storage-backend))

        sobject (sto/put-object! storage {::sto/content (sto/content "content")
                                          :content-type "text/plain"})

        profile (th/create-profile* 1 {:is-active true})
        project (th/create-project* 1 {:team-id (:default-team-id profile)
                                       :profile-id (:id profile)})
        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project)
                                    :is-shared true})

        libl    (th/link-file-to-library* {:file-id (:id file1)
                                           :library-id (:id file2)})
        mobj    (th/create-file-media-object* {:file-id (:id file1)
                                               :is-local false
                                               :media-id (:id sobject)})]

    (update-file!
     :file-id (:id file1)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-media
       :object mobj}])

    (let [data {::th/type :duplicate-project
                ::rpc/profile-id (:id profile)
                :project-id (:id project)
                :name "project 1 (copy)"}
          out  (th/command! data)]

      ;; Check that result is correct
      (t/is (nil? (:error out)))

      (let [result (:result out)]
        ;; Check that they are the same project but different id and name
        (t/is (= "project 1 (copy)" (:name result)))
        (t/is (not= (:id project) (:id result)))

        ;; Check the total number of projects (previously is 2, now is 3)
        (let [rows (th/db-query :project {:team-id (:default-team-id profile)})]
          (t/is (= 3 (count rows))))

        ;; Check that the new project has the same files
        (let [p1-files (th/db-query :file
                                    {:project-id (:id project)}
                                    {:order-by [:name]})
              p2-files (th/db-query :file
                                    {:project-id (:id result)}
                                    {:order-by [:name]})]
          (t/is (= (count p1-files)
                   (count p2-files)))

          ;; check that the both files are equivalent
          (doseq [[fa fb] (map vector p1-files p2-files)]
            (t/is (not= (:id fa) (:id fb)))
            (t/is (= (:name fa) (:name fb)))))))))

(t/deftest duplicate-project-with-deleted-files
  (let [storage (-> (:app.storage/storage th/*system*)
                    (configure-storage-backend))
        sobject (sto/put-object! storage {::sto/content (sto/content "content")
                                          :content-type "text/plain"})
        profile (th/create-profile* 1 {:is-active true})
        project (th/create-project* 1 {:team-id (:default-team-id profile)
                                       :profile-id (:id profile)})
        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project)
                                    :is-shared true})

        libl    (th/link-file-to-library* {:file-id (:id file1)
                                           :library-id (:id file2)})
        mobj    (th/create-file-media-object* {:file-id (:id file1)
                                               :is-local false
                                               :media-id (:id sobject)})]

    (th/mark-file-deleted* {:id (:id file1)})

    (let [data {::th/type :duplicate-project
                ::rpc/profile-id (:id profile)
                :project-id (:id project)
                :name "project 1 (copy)"}
          out  (th/command! data)]

      ;; Check that result is correct
      (t/is (nil? (:error out)))

      (let [result (:result out)]
        ;; Check that they are the same project but different id and name
        (t/is (= "project 1 (copy)" (:name result)))
        (t/is (not= (:id project) (:id result)))

        ;; Check the total number of projects (previously is 2, now is 3)
        (let [rows (th/db-query :project {:team-id (:default-team-id profile)})]
          (t/is (= 3 (count rows))))

        ;; Check that the new project has only the second file
        (let [p1-files (th/db-query :file
                                    {:project-id (:id project)}
                                    {:order-by [:name]})
              p2-files (th/db-query :file
                                    {:project-id (:id result)}
                                    {:order-by [:name]})]
          (t/is (= (count (rest p1-files))
                   (count p2-files)))

          ;; check that the both files are equivalent
          (doseq [[fa fb] (map vector (rest p1-files) p2-files)]
            (t/is (not= (:id fa) (:id fb)))
            (t/is (= (:name fa) (:name fb)))))))))

(t/deftest move-file-on-same-team
  (let [profile  (th/create-profile* 1 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id profile)})

        project1 (th/create-project* 1 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})

        project2 (th/create-project* 2 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})

        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project1)})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project1)
                                    :is-shared true})]

    (th/link-file-to-library* {:file-id (:id file1)
                               :library-id (:id file2)})

    ;; Try to move to same project
    (let [data  {::th/type :move-files
                 ::rpc/profile-id (:id profile)
                 :project-id (:id project1)
                 :ids #{(:id file1)}}

          out   (th/command! data)
          error (:error out)]
      (t/is (th/ex-info? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :cant-move-to-same-project)))

    ;; initially project1 should have 2 files
    (let [rows (th/db-query :file {:project-id (:id project1)})]
      (t/is (= 2 (count rows))))

    ;; initially project2 should be empty
    (let [rows (th/db-query :file {:project-id (:id project2)})]
      (t/is (= 0 (count rows))))

    ;; move a file1 to project2 (in the same team)
    (let [data {::th/type :move-files
                ::rpc/profile-id (:id profile)
                :project-id (:id project2)
                :ids #{(:id file1)}}

          out  (th/command! data)]

      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))

      ;; project1 now should contain 1 file
      (let [rows (th/db-query :file {:project-id (:id project1)})]
        (t/is (= 1 (count rows))))

      ;; project2 now should contain 1 file
      (let [rows (th/db-query :file {:project-id (:id project2)})]
        (t/is (= 1 (count rows))))

      ;; file1 should be still linked to file2
      (let [[item :as rows] (th/db-query :file-library-rel {:file-id (:id file1)})]
        (t/is (= 1 (count rows)))
        (t/is (= (:file-id item) (:id file1)))
        (t/is (= (:library-file-id item) (:id file2))))

      ;; should be no libraries on file2
      (let [rows (th/db-query :file-library-rel {:file-id (:id file2)})]
        (t/is (= 0 (count rows)))))))


;; TODO: move a library to other team
(t/deftest move-file-to-other-team
  (let [profile  (th/create-profile* 1 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id profile)})

        project1 (th/create-project* 1 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})

        project2 (th/create-project* 2 {:team-id (:id team)
                                        :profile-id (:id profile)})

        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project1)})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project1)
                                    :is-shared true})
        file3   (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:id project1)
                                    :is-shared true})]

    (th/link-file-to-library* {:file-id (:id file1)
                               :library-id (:id file2)})

    (th/link-file-to-library* {:file-id (:id file2)
                               :library-id (:id file3)})

    ;; --- initial data checks

    ;; the project1 should have 3 files
    (let [rows (th/db-query :file {:project-id (:id project1)})]
      (t/is (= 3 (count rows))))

    ;; should be no files on project2
    (let [rows (th/db-query :file {:project-id (:id project2)})]
      (t/is (= 0 (count rows))))

    ;; the file1 should be linked to file2
    (let [[item :as rows] (th/db-query :file-library-rel {:file-id (:id file1)})]
      (t/is (= 1 (count rows)))
      (t/is (= (:file-id item) (:id file1)))
      (t/is (= (:library-file-id item) (:id file2))))

    ;; the file2 should be linked to file3
    (let [[item :as rows] (th/db-query :file-library-rel {:file-id (:id file2)})]
      (t/is (= 1 (count rows)))
      (t/is (= (:file-id item) (:id file2)))
      (t/is (= (:library-file-id item) (:id file3))))

    ;; should be no libraries on file3
    (let [rows (th/db-query :file-library-rel {:file-id (:id file3)})]
      (t/is (= 0 (count rows))))

    ;; move to other project in other team
    (let [data {::th/type :move-files
                ::rpc/profile-id (:id profile)
                :project-id (:id project2)
                :ids #{(:id file1)}}
          out  (th/command! data)]

      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))

      ;; project1 now should have 2 file
      (let [[item1 item2 :as rows] (th/db-query :file {:project-id (:id project1)}
                                                {:order-by [:created-at]})]
        ;; (clojure.pprint/pprint rows)
        (t/is (= 2 (count rows)))
        (t/is (= (:id item1) (:id file2))))

      ;; project2 now should have 1 file
      (let [[item :as rows] (th/db-query :file {:project-id (:id project2)})]
        (t/is (= 1 (count rows)))
        (t/is (= (:id item) (:id file1))))

      ;; the moved file1 should not have any link to libraries
      (let [rows (th/db-query :file-library-rel {:file-id (:id file1)})]
        (t/is (zero? (count rows))))

      ;; the file2 should still be linked to file3
      (let [[item :as rows] (th/db-query :file-library-rel {:file-id (:id file2)})]
        (t/is (= 1 (count rows)))
        (t/is (= (:file-id item) (:id file2)))
        (t/is (= (:library-file-id item) (:id file3)))))))


(t/deftest move-files-rejects-a-batch-with-a-missing-file
  (let [profile  (th/create-profile* 1 {:is-active true})
        project1 (th/create-project* 1 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})
        project2 (th/create-project* 2 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:id project1)})
        out      (th/command! {::th/type :move-files
                               ::rpc/profile-id (:id profile)
                               :project-id (:id project2)
                               :ids #{(:id file) (uuid/random)}})]
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (= (:id project1) (:project-id (th/db-get :file {:id (:id file)}))))))

(t/deftest direct-move-files-rejects-a-batch-with-a-missing-file
  (let [profile  (th/create-profile* 1 {:is-active true})
        source   (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target   (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        library  (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source) :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id source)})
        events   (atom [])
        notices  (atom [])]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
    (let [project-ids [(:id source) (:id target)]
          timestamps  (mapv #(-> (th/db-get :project {:id %}) :modified-at) project-ids)
          relations   (th/db-query :file-library-rel {:file-id (:id consumer)})
          error       (with-redefs [audit/submit (fn [_ event] (swap! events conj event))
                                    notifications/notify-team-permissions-changed
                                    (fn [_ team-id] (db/after-commit #(swap! notices conj team-id)))]
                        (try
                          (db/tx-run! th/*system* management/move-files
                                      {:profile-id (:id profile) :project-id (:id target)
                                       :ids #{(:id library) (uuid/random)}})
                          nil
                          (catch clojure.lang.ExceptionInfo cause cause)))]
      (t/is (th/ex-of-type? error :not-found))
      (t/is (= (:id source) (:project-id (th/db-get :file {:id (:id library)}))))
      (t/is (= timestamps (mapv #(-> (th/db-get :project {:id %}) :modified-at) project-ids)))
      (t/is (= 1 (count relations)))
      (t/is (= relations (th/db-query :file-library-rel {:file-id (:id consumer)})))
      (t/is (empty? @notices))
      (t/is (empty? @events)))))

(t/deftest direct-move-files-requires-project-permissions
  (let [owner    (th/create-profile* 1 {:is-active true})
        stranger (th/create-profile* 2 {:is-active true})
        source   (th/create-project* 1 {:team-id (:default-team-id owner) :profile-id (:id owner)})
        target   (th/create-project* 2 {:team-id (:default-team-id stranger) :profile-id (:id stranger)})
        file     (th/create-file* 1 {:profile-id (:id owner) :project-id (:id source)})]
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (db/tx-run! th/*system* management/move-files
                               {:profile-id (:id stranger) :project-id (:id target)
                                :ids #{(:id file)}})))
    (t/is (= (:id source) (:project-id (th/db-get :file {:id (:id file)}))))))

(t/deftest direct-move-files-rejects-a-project-already-marked-for-deletion
  (let [profile (th/create-profile* 1 {:is-active true})
        source  (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target  (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source)})]
    (th/db-update! :project {:deleted-at (ct/inst "2099-01-01T00:00:00Z")} {:id (:id target)})
    (let [error (try
                  (db/tx-run! th/*system* management/move-files
                              {:profile-id (:id profile) :project-id (:id target) :ids #{(:id file)}})
                  nil
                  (catch clojure.lang.ExceptionInfo cause cause))]
      (t/is (th/ex-of-type? error :not-found))
      (t/is (= (:id source) (:project-id (th/db-get :file {:id (:id file)})))))))

(defn- move-files-rejects-marked-file
  [direct deleted-at]
  (let [profile (th/create-profile* 1 {:is-active true})
        source (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        library (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source) :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id source)})
        events (atom [])
        notices (atom [])
        policies (atom [])]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
    (th/db-update! :file {:deleted-at deleted-at} {:id (:id library)})
    (let [ids #{(:id library) (:id consumer)}
          timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at)
                           [(:id source) (:id target)])
          relations (th/db-query :file-library-rel {:file-id (:id consumer)})]
      (th/with-audit-config (conj cf/flags :nexus :admin-console)
        (with-redefs [audit/submit (fn [_ event] (swap! events conj event))
                      notifications/notify-team-permissions-changed
                      (fn [_ team-id] (db/after-commit #(swap! notices conj team-id)))
                      nitrate/get-sso-policy
                      (fn [& _] (swap! policies conj true) {:active false :organization-id (uuid/random)})]
          (let [methods (#'rpc/resolve-methods th/*system*)]
            (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
              (if direct
                (let [error (try
                              (db/tx-run! th/*system* management/move-files
                                          {:profile-id (:id profile) :project-id (:id target) :ids ids})
                              nil
                              (catch clojure.lang.ExceptionInfo cause cause))]
                  (t/is (th/ex-of-type? error :not-found)))
                (let [out (th/command! {::th/type :move-files ::rpc/profile-id (:id profile)
                                        :project-id (:id target) :ids ids})]
                  (t/is (th/ex-of-type? (:error out) :not-found))))))))
      (t/is (empty? @policies))
      (t/is (= [(:id source) (:id source)]
               (mapv #(-> (th/db-exec-one! ["SELECT project_id FROM file WHERE id = ?" %]) :project-id)
                     [(:id library) (:id consumer)])))
      (t/is (= timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at)
                                [(:id source) (:id target)])))
      (t/is (= 1 (count relations)))
      (t/is (= relations (th/db-query :file-library-rel {:file-id (:id consumer)})))
      (t/is (empty? @notices))
      (t/is (not-any? #(= "move-files" (:name %)) @events)))))

(t/deftest rpc-rejects-future-deleted-file-before-sso
  (move-files-rejects-marked-file false (ct/inst "2099-01-01T00:00:00Z")))

(t/deftest rpc-rejects-past-deleted-file-before-sso
  (move-files-rejects-marked-file false (ct/inst "2020-01-01T00:00:00Z")))

(t/deftest direct-move-files-rejects-a-deleted-file-in-a-batch
  (move-files-rejects-marked-file true (ct/inst "2099-01-01T00:00:00Z")))

(t/deftest move-files-lock-statements-are-bounded-and-ordered
  (let [profile (th/create-profile* 1 {:is-active true})
        source  (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target  (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        files   (mapv #(th/create-file* % {:profile-id (:id profile) :project-id (:id source)}) (range 1 21))
        locks   (atom [])
        exec    db/exec!
        exec-one db/exec-one!
        record  (fn [sql]
                  (when (re-find #"(?i)for no key update" (first sql))
                    (swap! locks conj (first sql))))]
    (with-redefs [db/exec! (fn [conn sql & [opts]]
                             (record sql)
                             (exec conn sql opts))
                  db/exec-one! (fn [conn sql & [opts]]
                                 (record sql)
                                 (exec-one conn sql opts))]
      (db/tx-run! th/*system* management/move-files
                  {:profile-id (:id profile) :project-id (:id target) :ids (set (map :id files))}))
    (t/is (= 2 (count @locks)))
    (t/is (re-find #"(?i)from project.*order by id.*for no key update" (first @locks)))
    (t/is (re-find #"(?i)from file.*order by id.*for no key update" (second @locks)))
    (t/is (every? #(= (:id target) (:project-id (th/db-get :file {:id (:id %)}))) files))))

(defn- start-move-worker
  [f]
  (let [done (CountDownLatch. 1)
        task (future
               (try
                 (f)
                 (catch Throwable cause cause)
                 (finally (.countDown done))))]
    {:task task :done done}))

(defn- finish-move-workers
  [release workers]
  (deliver release true)
  (doseq [{:keys [task done]} workers]
    (when-not (.await ^CountDownLatch done 15 TimeUnit/SECONDS)
      (t/is false "worker did not terminate within the first deadline")
      (future-cancel task)
      (t/is (.await ^CountDownLatch done 10 TimeUnit/SECONDS) "cancelled worker did not terminate"))))

(defn- run-direct-move
  [f]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/exec-one! cfg ["SET LOCAL statement_timeout = '5s'"])
                (f cfg))))

(defn- move-files-while-ownership-changes
  [change]
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})
        source  (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target  (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        other   (th/create-project* 3 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source) :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id source)})
        captured (promise)
        release (promise)
        first-read (atom true)
        events (atom [])
        notices (atom [])
        checks (atom [])
        get-state @#'management/get-move-files-state
        check-teams cfeat/check-teams-compatibility!]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id file)})
    (with-redefs-fn
      {#'management/get-move-files-state
       (fn [& args]
         (let [state (apply get-state args)]
           (when (compare-and-set! first-read true false)
             (deliver captured true)
             (when (= ::timeout (deref release 10000 ::timeout))
               (throw (ex-info "test barrier timed out" {}))))
           state))
       #'audit/submit (fn [_ event] (swap! events conj event))
       #'notifications/notify-team-permissions-changed
       (fn [_ id] (db/after-commit #(swap! notices conj id)))
       #'cfeat/check-teams-compatibility!
       (fn [a b] (swap! checks conj [(:id a) (:id b)]) (check-teams a b))}
      (fn []
        (let [worker (start-move-worker
                      #(run-direct-move
                        (fn [cfg]
                          (management/move-files cfg
                                                 {:profile-id (:id profile) :project-id (:id target)
                                                  :ids #{(:id file)}})
                          :success)))]
          (try
            (t/is (= true (deref captured 10000 ::timeout)))
            (case change
              :file (th/db-update! :file {:project-id (:id other)} {:id (:id file)})
              :source (th/db-update! :project {:team-id (:id team)} {:id (:id source)})
              :destination (th/db-update! :project {:team-id (:id team)} {:id (:id target)})
              :source-deleted (th/db-update! :project {:deleted-at (ct/inst "2099-01-01T00:00:00Z")} {:id (:id source)})
              :destination-deleted (th/db-update! :project {:deleted-at (ct/inst "2020-01-01T00:00:00Z")} {:id (:id target)}))
            (let [timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at)
                                   [(:id source) (:id target)])
                  relations (th/db-query :file-library-rel {:file-id (:id consumer)})]
              (t/is (= 1 (count relations)))
              (deliver release true)
              (let [result (deref (:task worker) 10000 ::timeout)]
                (t/is (instance? clojure.lang.ExceptionInfo result))
                (t/is (= :not-found (:type (ex-data result)))))
              (t/is (= (if (= change :file) (:id other) (:id source))
                       (:project-id (th/db-get :file {:id (:id file)}))))
              (t/is (= timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at)
                                        [(:id source) (:id target)])))
              (t/is (= relations (th/db-query :file-library-rel {:file-id (:id consumer)})))
              (t/is (empty? @checks))
              (t/is (empty? @notices))
              (t/is (empty? @events)))
            (finally
              (finish-move-workers release [worker]))))))))

(t/deftest move-files-rejects-file-ownership-changed-during-lock-acquisition
  (move-files-while-ownership-changes :file))

(t/deftest move-files-rejects-source-team-changed-during-lock-acquisition
  (move-files-while-ownership-changes :source))

(t/deftest move-files-rejects-destination-team-changed-during-lock-acquisition
  (move-files-while-ownership-changes :destination))

(t/deftest move-files-rejects-source-deleted-during-lock-acquisition
  (move-files-while-ownership-changes :source-deleted))

(t/deftest move-files-rejects-destination-deleted-during-lock-acquisition
  (move-files-while-ownership-changes :destination-deleted))

(defn- move-files-while-project-deletion-holds-lock
  [delete-source]
  (let [profile (th/create-profile* 1 {:is-active true})
        source (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        library (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source) :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id source)})
        locked (promise)
        attempting (promise)
        move-pid (promise)
        release (promise)
        exec db/exec!
        notices (atom [])
        events (atom [])]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
    (with-redefs [db/exec! (fn [conn sql & [opts]]
                             (when (re-find #"(?i)from project.*order by id.*for no key update" (first sql))
                               (deliver attempting true))
                             (exec conn sql opts))
                  notifications/notify-team-permissions-changed
                  (fn [_ id] (db/after-commit #(swap! notices conj id)))
                  audit/submit (fn [_ event] (swap! events conj event))]
      (let [deletion (start-move-worker
                      #(run-direct-move
                        (fn [cfg]
                          (db/update! cfg :project {:deleted-at (ct/inst "2099-01-01T00:00:00Z")}
                                      {:id (:id (if delete-source source target))})
                          (deliver locked true)
                          (when (= ::timeout (deref release 10000 ::timeout))
                            (throw (ex-info "test barrier timed out" {})))
                          :deleted)))
            move (atom nil)]
        (try
          (t/is (= true (deref locked 10000 ::timeout)))
          (reset! move (start-move-worker
                        #(run-direct-move
                          (fn [cfg]
                            (deliver move-pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
                            (management/move-files cfg {:profile-id (:id profile) :project-id (:id target)
                                                        :ids #{(:id library)}})))))
          (t/is (= true (deref attempting 10000 ::timeout)))
          (let [pid (deref move-pid 10000 ::timeout)
                deadline (+ (System/nanoTime) (* 5 1000000000))]
            (t/is (loop []
                    (cond
                      (= ::timeout pid) false
                      (:blocked (th/db-exec-one! ["SELECT cardinality(pg_blocking_pids(?)) > 0 AS blocked" pid])) true
                      (< (System/nanoTime) deadline) (recur)
                      :else false))))
          (let [timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at) [(:id source) (:id target)])
                relations (th/db-query :file-library-rel {:file-id (:id consumer)})]
            (deliver release true)
            (t/is (= :deleted (deref (:task deletion) 10000 ::timeout)))
            (t/is (th/ex-of-type? (deref (:task @move) 10000 ::timeout) :not-found))
            (t/is (= (:id source) (:project-id (th/db-get :file {:id (:id library)}))))
            (t/is (= timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at) [(:id source) (:id target)])))
            (t/is (= relations (th/db-query :file-library-rel {:file-id (:id consumer)})))
            (t/is (empty? @events))
            (t/is (empty? @notices)))
          (finally
            (finish-move-workers release (cond-> [deletion] @move (conj @move)))))))))

(t/deftest move-files-rejects-source-deletion-after-waiting-for-project-lock
  (move-files-while-project-deletion-holds-lock true))

(t/deftest move-files-rejects-destination-deletion-after-waiting-for-project-lock
  (move-files-while-project-deletion-holds-lock false))

(t/deftest move-files-rejects-file-deletion-after-waiting-for-file-lock
  (let [profile (th/create-profile* 1 {:is-active true})
        source (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        library (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source) :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id source)})
        locked (promise)
        attempting (promise)
        move-pid (promise)
        release (promise)
        exec db/exec!
        notices (atom [])
        events (atom [])]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
    (with-redefs [db/exec! (fn [conn sql & [opts]]
                             (when (re-find #"(?i)from file.*order by id.*for no key update" (first sql))
                               (deliver attempting true))
                             (exec conn sql opts))
                  notifications/notify-team-permissions-changed
                  (fn [_ id] (db/after-commit #(swap! notices conj id)))
                  audit/submit (fn [_ event] (swap! events conj event))]
      (let [deletion (start-move-worker
                      #(run-direct-move
                        (fn [cfg]
                          (db/update! cfg :file {:deleted-at (ct/inst "2020-01-01T00:00:00Z")}
                                      {:id (:id library)})
                          (deliver locked true)
                          (when (= ::timeout (deref release 10000 ::timeout))
                            (throw (ex-info "test barrier timed out" {})))
                          :deleted)))
            move (atom nil)]
        (try
          (t/is (= true (deref locked 10000 ::timeout)))
          (reset! move (start-move-worker
                        #(run-direct-move
                          (fn [cfg]
                            (deliver move-pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
                            (management/move-files cfg {:profile-id (:id profile) :project-id (:id target)
                                                        :ids #{(:id library) (:id consumer)}})))))
          (t/is (= true (deref attempting 10000 ::timeout)))
          (let [pid (deref move-pid 10000 ::timeout)
                deadline (+ (System/nanoTime) (* 5 1000000000))]
            (t/is (loop []
                    (cond
                      (= ::timeout pid) false
                      (:blocked (th/db-exec-one! ["SELECT cardinality(pg_blocking_pids(?)) > 0 AS blocked" pid])) true
                      (< (System/nanoTime) deadline) (recur)
                      :else false))))
          (let [timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at)
                                 [(:id source) (:id target)])
                relations (th/db-query :file-library-rel {:file-id (:id consumer)})]
            (deliver release true)
            (t/is (= :deleted (deref (:task deletion) 10000 ::timeout)))
            (t/is (th/ex-of-type? (deref (:task @move) 10000 ::timeout) :not-found))
            (t/is (= [(:id source) (:id source)]
                     (mapv #(-> (th/db-exec-one! ["SELECT project_id FROM file WHERE id = ?" %]) :project-id)
                           [(:id library) (:id consumer)])))
            (t/is (= timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at)
                                      [(:id source) (:id target)])))
            (t/is (= 1 (count relations)))
            (t/is (= relations (th/db-query :file-library-rel {:file-id (:id consumer)})))
            (t/is (empty? @events))
            (t/is (empty? @notices)))
          (finally
            (finish-move-workers release (cond-> [deletion] @move (conj @move)))))))))

(t/deftest inverse-file-moves-lock-projects-in-the-same-order
  (let [profile (th/create-profile* 1 {:is-active true})
        low     (parse-uuid "00000000-0000-0000-0000-000000000001")
        high    (parse-uuid "ffffffff-ffff-ffff-ffff-ffffffffffff")
        p1      (th/create-project* 1 {:id low :team-id (:default-team-id profile) :profile-id (:id profile)})
        p2      (th/create-project* 2 {:id high :team-id (:default-team-id profile) :profile-id (:id profile)})
        f1      (th/create-file* 1 {:profile-id (:id profile) :project-id (:id p1)})
        f2      (th/create-file* 2 {:profile-id (:id profile) :project-id (:id p2)})
        captured (atom #{})
        ready    (promise)
        release  (promise)
        get-state @#'management/get-move-files-state
        run-move (fn [file target]
                   (start-move-worker
                    #(run-direct-move
                      (fn [cfg]
                        (management/move-files cfg {:profile-id (:id profile) :project-id (:id target)
                                                    :ids #{(:id file)}})
                        :success))))]
    (t/is (pos? (compare low high)))
    (with-redefs-fn
      {#'management/get-move-files-state
       (fn [conn ids project-id]
         (let [state (get-state conn ids project-id)
               id    (first ids)]
           (when-not (contains? @captured id)
             (when (= 2 (count (swap! captured conj id)))
               (deliver ready true))
             (when (= ::timeout (deref release 10000 ::timeout))
               (throw (ex-info "test barrier timed out" {}))))
           state))}
      (fn []
        (let [a (run-move f1 p2)
              b (atom nil)]
          (try
            (reset! b (run-move f2 p1))
            (t/is (= true (deref ready 10000 ::timeout)))
            (deliver release true)
            (t/is (= :success (deref (:task a) 10000 ::timeout)))
            (t/is (= :success (deref (:task @b) 10000 ::timeout)))
            (finally (finish-move-workers release (cond-> [a] @b (conj @b))))))))
    (t/is (= (:id p2) (:project-id (th/db-get :file {:id (:id f1)}))))
    (t/is (= (:id p1) (:project-id (th/db-get :file {:id (:id f2)}))))))

(t/deftest overlapping-file-moves-do-not-mutate-an-unvalidated-source
  (let [profile (th/create-profile* 1 {:is-active true})
        source  (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        p1      (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        p2      (th/create-project* 3 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source) :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id source)})
        old (ct/inst "2020-01-01T00:00:00Z")
        calls   (atom 0)
        ready   (promise)
        release (promise)
        events  (atom [])
        notices (atom [])
        checks  (atom [])
        get-state @#'management/get-move-files-state
        check-teams cfeat/check-teams-compatibility!
        run-move (fn [target]
                   (start-move-worker
                    #(th/command! {::th/type :move-files
                                   ::rpc/profile-id (:id profile)
                                   :project-id (:id target)
                                   :ids #{(:id file)}})))]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id file)})
    (doseq [project [source p1 p2]]
      (th/db-update! :project {:modified-at old} {:id (:id project)}))
    (th/with-audit-config (conj (disj cf/flags :admin-console) :nexus)
      (with-redefs-fn
        {#'management/get-move-files-state
         (fn [conn & args]
           (db/exec-one! conn ["SET LOCAL statement_timeout = '5s'"])
           (let [state (apply get-state conn args)
                 n (swap! calls inc)]
             (when (<= n 2)
               (when (= n 2) (deliver ready true))
               (when (= ::timeout (deref release 10000 ::timeout))
                 (throw (ex-info "test barrier timed out" {}))))
             state))
         #'audit/submit (fn [_ event] (swap! events conj event))
         #'notifications/notify-team-permissions-changed
         (fn [_ id] (db/after-commit #(swap! notices conj id)))
         #'cfeat/check-teams-compatibility!
         (fn [a b] (swap! checks conj [(:id a) (:id b)]) (check-teams a b))}
        (fn []
          (let [methods (#'rpc/resolve-methods th/*system*)]
            (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
              (let [a (run-move p1)
                    b (atom nil)]
                (try
                  (reset! b (run-move p2))
                  (t/is (= true (deref ready 10000 ::timeout)))
                  (deliver release true)
                  (let [results [(deref (:task a) 10000 ::timeout) (deref (:task @b) 10000 ::timeout)]]
                    (t/is (= 1 (count (filter #(and (map? %) (th/success? %)) results))))
                    (t/is (= 1 (count (filter #(= :not-found (th/ex-type (:error %))) results)))))
                  (finally (finish-move-workers release (cond-> [a] @b (conj @b)))))))))))
    (let [winner (:project-id (th/db-get :file {:id (:id file)}))
          loser  (if (= winner (:id p1)) (:id p2) (:id p1))
          team-id (:default-team-id profile)
          moves (filter #(= "move-files" (:name %)) @events)]
      (t/is (contains? #{(:id p1) (:id p2)} winner))
      (t/is (= 1 (count (th/db-query :file-library-rel {:file-id (:id consumer)}))))
      (t/is (ct/is-after? (:modified-at (th/db-get :project {:id (:id source)})) old))
      (t/is (ct/is-after? (:modified-at (th/db-get :project {:id winner})) old))
      (t/is (= old (:modified-at (th/db-get :project {:id loser}))))
      (t/is (= [[team-id team-id]] @checks))
      (t/is (= [team-id] @notices))
      (t/is (= 1 (count moves)))
      (t/is (= [team-id team-id]
               [(get-in (first moves) [:props :source-team-id])
                (get-in (first moves) [:props :dest-team-id])])))))

(t/deftest project-move-and-file-move-serialize-and-detect-team-change
  (let [profile  (th/create-profile* 1 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id profile)})
        source   (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target   (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        file     (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source) :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id source)})
        old      (ct/inst "2020-01-01T00:00:00Z")
        locked   (promise)
        captured (promise)
        release  (promise)
        first-lock (atom true)
        events (atom [])
        notices (atom [])
        checks (atom [])
        check-teams cfeat/check-teams-compatibility!
        get-project projects/get-project-for-update
        get-state @#'management/get-move-files-state]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id file)})
    (th/db-update! :project {:modified-at old} {:id (:id source)})
    (th/db-update! :project {:modified-at old} {:id (:id target)})
    (th/with-audit-config (conj (disj cf/flags :admin-console) :nexus)
      (with-redefs-fn
        {#'projects/get-project-for-update
         (fn [cfg id]
           (let [result (get-project cfg id)]
             (when (compare-and-set! first-lock true false)
               (deliver locked true)
               (when (= ::timeout (deref release 10000 ::timeout))
                 (throw (ex-info "test barrier timed out" {}))))
             result))
         #'management/get-move-files-state
         (fn [conn & args]
           (db/exec-one! conn ["SET LOCAL statement_timeout = '5s'"])
           (let [state (apply get-state conn args)]
             (deliver captured true)
             state))
         #'audit/submit (fn [_ event] (swap! events conj event))
         #'notifications/notify-team-permissions-changed
         (fn [_ id] (db/after-commit #(swap! notices conj id)))
         #'cfeat/check-teams-compatibility!
         (fn [a b] (swap! checks conj [(:id a) (:id b)]) (check-teams a b))}
        (fn []
          (let [methods (#'rpc/resolve-methods th/*system*)]
            (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
              (let [project-worker (start-move-worker
                                    #(run-direct-move
                                      (fn [cfg]
                                        (let [result (management/move-project cfg
                                                                              {:profile-id (:id profile) :project-id (:id source)
                                                                               :team-id (:id team)})]
                                          {:props (::audit/props (meta result))}))))
                    file-worker (atom nil)]
                (try
                  (t/is (= true (deref locked 10000 ::timeout)))
                  (reset! file-worker
                          (start-move-worker
                           #(th/command! {::th/type :move-files
                                          ::rpc/profile-id (:id profile)
                                          :project-id (:id target)
                                          :ids #{(:id file)}})))
                  (t/is (= true (deref captured 10000 ::timeout)))
                  (deliver release true)
                  (let [result (deref (:task project-worker) 10000 ::timeout)]
                    (t/is (= {:source-team-id (:default-team-id profile)
                              :dest-team-id (:id team)} (:props result))))
                  (let [result (deref (:task @file-worker) 10000 ::timeout)]
                    (t/is (th/ex-of-type? (:error result) :not-found)))
                  (finally
                    (finish-move-workers release (cond-> [project-worker] @file-worker (conj @file-worker)))))))))))
    (t/is (= (:id source) (:project-id (th/db-get :file {:id (:id file)}))))
    (t/is (= (:id team) (:team-id (th/db-get :project {:id (:id source)}))))
    (t/is (= old (:modified-at (th/db-get :project {:id (:id source)}))))
    (t/is (= old (:modified-at (th/db-get :project {:id (:id target)}))))
    (t/is (= 1 (count (th/db-query :file-library-rel {:file-id (:id consumer)}))))
    (t/is (= [[(:default-team-id profile) (:id team)]] @checks))
    (t/is (= [(:default-team-id profile)] @notices))
    (t/is (empty? @events))))

(defn- rpc-rejects-ownership-change-after-preparation
  [change]
  (let [profile  (th/create-profile* 1 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id profile)})
        source   (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target   (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        other    (th/create-project* 3 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        library  (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source) :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id source)})
        ready    (promise)
        release  (promise)
        events   (atom [])
        notices  (atom [])
        checks   (atom [])
        policies (atom [])
        lock-state @#'management/lock-move-files-state
        check-teams cfeat/check-teams-compatibility!]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
    (th/with-audit-config (conj cf/flags :nexus :admin-console)
      (with-redefs-fn
        {#'nitrate/get-sso-policy
         (fn [cfg organization-id team-id profile-id]
           (swap! policies conj [organization-id team-id profile-id (::db/conn cfg)])
           {:active false :organization-id (uuid/random)})
         #'management/lock-move-files-state
         (fn [conn ids project-id]
           (db/exec-one! conn ["SET LOCAL statement_timeout = '5s'"])
           (deliver ready true)
           (when (= ::timeout (deref release 10000 ::timeout))
             (throw (ex-info "test barrier timed out" {})))
           (lock-state conn ids project-id))
         #'audit/submit (fn [_ event] (swap! events conj event))
         #'notifications/notify-team-permissions-changed
         (fn [_ team-id] (db/after-commit #(swap! notices conj team-id)))
         #'cfeat/check-teams-compatibility!
         (fn [a b] (swap! checks conj [(:id a) (:id b)]) (check-teams a b))}
        (fn []
          (let [methods (#'rpc/resolve-methods th/*system*)]
            (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
              (let [worker (start-move-worker
                            #(th/command! {::th/type :move-files
                                           ::rpc/profile-id (:id profile)
                                           :project-id (:id target)
                                           :ids (cond-> #{(:id library)}
                                                  (= change :file-deleted) (conj (:id consumer)))}))]
                (try
                  (t/is (= true (deref ready 10000 ::timeout)))
                  (t/is (= [[nil (:default-team-id profile) (:id profile) nil]] @policies))
                  (case change
                    :file (th/db-update! :file {:project-id (:id other)} {:id (:id library)})
                    :source (th/db-update! :project {:team-id (:id team)} {:id (:id source)})
                    :destination (th/db-update! :project {:team-id (:id team)} {:id (:id target)})
                    :file-deleted (th/db-update! :file {:deleted-at (ct/inst "2099-01-01T00:00:00Z")} {:id (:id library)})
                    :source-deleted (th/db-update! :project {:deleted-at (ct/inst "2099-01-01T00:00:00Z")} {:id (:id source)})
                    :destination-deleted (th/db-update! :project {:deleted-at (ct/inst "2020-01-01T00:00:00Z")} {:id (:id target)})
                    :compatibility (th/db-exec! ["UPDATE team SET features = ARRAY['ephimeral/migration']::text[] WHERE id = ?"
                                                 (:default-team-id profile)]))
                  (let [timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at)
                                         [(:id source) (:id target)])
                        relations (th/db-query :file-library-rel {:file-id (:id consumer)})]
                    (t/is (= 1 (count relations)))
                    (deliver release true)
                    (let [out (deref (:task worker) 10000 ::timeout)]
                      (if (= change :compatibility)
                        (do
                          (t/is (th/ex-of-type? (:error out) :restriction))
                          (t/is (th/ex-of-code? (:error out) :migration-in-progress)))
                        (t/is (th/ex-of-type? (:error out) :not-found))))
                    (t/is (= timestamps (mapv #(-> (th/db-exec-one! ["SELECT modified_at FROM project WHERE id = ?" %]) :modified-at)
                                              [(:id source) (:id target)])))
                    (t/is (= relations (th/db-query :file-library-rel {:file-id (:id consumer)})))
                    (t/is (= (if (= change :file) (:id other) (:id source))
                             (:project-id (th/db-exec-one! ["SELECT project_id FROM file WHERE id = ?" (:id library)]))))
                    (t/is (= (:id source) (:project-id (th/db-get :file {:id (:id consumer)}))))
                    (if (= change :compatibility)
                      (t/is (= [[(:default-team-id profile) (:default-team-id profile)]] @checks))
                      (t/is (empty? @checks)))
                    (t/is (empty? @notices))
                    (t/is (not-any? #(= "move-files" (:name %)) @events)))
                  (finally (finish-move-workers release [worker])))))))))))

(t/deftest rpc-rejects-file-moved-after-preparation-without-side-effects
  (rpc-rejects-ownership-change-after-preparation :file))

(t/deftest rpc-rejects-source-team-moved-after-preparation-without-side-effects
  (rpc-rejects-ownership-change-after-preparation :source))

(t/deftest rpc-rejects-destination-team-moved-after-preparation-without-side-effects
  (rpc-rejects-ownership-change-after-preparation :destination))

(t/deftest rpc-rejects-source-deleted-after-preparation-without-side-effects
  (rpc-rejects-ownership-change-after-preparation :source-deleted))

(t/deftest rpc-rejects-destination-deleted-after-preparation-without-side-effects
  (rpc-rejects-ownership-change-after-preparation :destination-deleted))

(t/deftest rpc-rejects-file-deleted-after-preparation-without-side-effects
  (rpc-rejects-ownership-change-after-preparation :file-deleted))

(t/deftest rpc-checks-current-team-compatibility-without-side-effects
  (rpc-rejects-ownership-change-after-preparation :compatibility))

(t/deftest rpc-missing-file-produces-no-move-side-effects
  (let [profile  (th/create-profile* 1 {:is-active true})
        source   (th/create-project* 1 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        target   (th/create-project* 2 {:team-id (:default-team-id profile) :profile-id (:id profile)})
        library  (th/create-file* 1 {:profile-id (:id profile) :project-id (:id source) :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id source)})
        events   (atom [])
        notices  (atom [])]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
    (let [timestamps (mapv #(-> (th/db-get :project {:id %}) :modified-at)
                           [(:id source) (:id target)])
          relations (th/db-query :file-library-rel {:file-id (:id consumer)})]
      (t/is (= 1 (count relations)))
      (th/with-audit-config (conj (disj cf/flags :admin-console) :nexus)
        (with-redefs [audit/submit (fn [_ event] (swap! events conj event))
                      notifications/notify-team-permissions-changed
                      (fn [_ team-id] (db/after-commit #(swap! notices conj team-id)))]
          (let [methods (#'rpc/resolve-methods th/*system*)]
            (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
              (let [out (th/command! {::th/type :move-files
                                      ::rpc/profile-id (:id profile)
                                      :project-id (:id target)
                                      :ids #{(:id library) (uuid/random)}})]
                (t/is (th/ex-of-type? (:error out) :not-found)))))))
      (t/is (= (:id source) (:project-id (th/db-get :file {:id (:id library)}))))
      (t/is (= timestamps (mapv #(-> (th/db-get :project {:id %}) :modified-at)
                                [(:id source) (:id target)])))
      (t/is (= relations (th/db-query :file-library-rel {:file-id (:id consumer)})))
      (t/is (empty? @notices))
      (t/is (not-any? #(= "move-files" (:name %)) @events)))))

(t/deftest inverse-rpc-moves-preserve-side-effects-and-compatibility
  (let [profile (th/create-profile* 1 {:is-active true})
        team-a  (:default-team-id profile)
        team-b  (:id (th/create-team* 1 {:profile-id (:id profile)}))
        p1      (th/create-project* 1 {:team-id team-a :profile-id (:id profile)})
        p2      (th/create-project* 2 {:team-id team-b :profile-id (:id profile)})
        f1      (th/create-file* 1 {:profile-id (:id profile) :project-id (:id p1) :is-shared true})
        f2      (th/create-file* 2 {:profile-id (:id profile) :project-id (:id p2) :is-shared true})
        c1      (th/create-file* 3 {:profile-id (:id profile) :project-id (:id p1)})
        c2      (th/create-file* 4 {:profile-id (:id profile) :project-id (:id p2)})
        old     (ct/inst "2020-01-01T00:00:00Z")
        ready   (promise)
        release (promise)
        captured (atom #{})
        events  (atom [])
        notices (atom [])
        checks  (atom [])
        get-state @#'management/get-move-files-state
        check-teams cfeat/check-teams-compatibility!]
    (th/link-file-to-library* {:file-id (:id c1) :library-id (:id f1)})
    (th/link-file-to-library* {:file-id (:id c2) :library-id (:id f2)})
    (th/db-update! :project {:modified-at old} {:id (:id p1)})
    (th/db-update! :project {:modified-at old} {:id (:id p2)})
    (th/with-audit-config (conj (disj cf/flags :admin-console) :nexus)
      (with-redefs-fn
        {#'management/get-move-files-state
         (fn [conn ids project-id]
           (db/exec-one! conn ["SET LOCAL statement_timeout = '5s'"])
           (let [state (get-state conn ids project-id)
                 id (first ids)]
             (when-not (contains? @captured id)
               (when (= 2 (count (swap! captured conj id)))
                 (deliver ready true))
               (when (= ::timeout (deref release 10000 ::timeout))
                 (throw (ex-info "test barrier timed out" {}))))
             state))
         #'audit/submit (fn [_ event] (swap! events conj event))
         #'notifications/notify-team-permissions-changed
         (fn [_ team-id] (db/after-commit #(swap! notices conj team-id)))
         #'cfeat/check-teams-compatibility!
         (fn [a b] (swap! checks conj [(:id a) (:id b)]) (check-teams a b))}
        (fn []
          (let [methods (#'rpc/resolve-methods th/*system*)]
            (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
              (let [run-move (fn [file project]
                               (start-move-worker
                                #(th/command! {::th/type :move-files
                                               ::rpc/profile-id (:id profile)
                                               :project-id (:id project)
                                               :ids #{(:id file)}})))
                    a (run-move f1 p2)
                    b (atom nil)]
                (try
                  (reset! b (run-move f2 p1))
                  (t/is (= true (deref ready 10000 ::timeout)))
                  (deliver release true)
                  (let [out-a (deref (:task a) 10000 ::timeout)
                        out-b (deref (:task @b) 10000 ::timeout)]
                    (t/is (and (map? out-a) (th/success? out-a)))
                    (t/is (and (map? out-b) (th/success? out-b))))
                  (finally (finish-move-workers release (cond-> [a] @b (conj @b)))))))))))
    (t/is (= (:id p2) (:project-id (th/db-get :file {:id (:id f1)}))))
    (t/is (= (:id p1) (:project-id (th/db-get :file {:id (:id f2)}))))
    (t/is (empty? (th/db-query :file-library-rel {:file-id (:id c1)})))
    (t/is (empty? (th/db-query :file-library-rel {:file-id (:id c2)})))
    (t/is (ct/is-after? (:modified-at (th/db-get :project {:id (:id p1)})) old))
    (t/is (ct/is-after? (:modified-at (th/db-get :project {:id (:id p2)})) old))
    (t/is (= 2 (count @checks)))
    (t/is (= #{[team-a team-b] [team-b team-a]} (set @checks)))
    (t/is (= {team-a 1 team-b 1} (frequencies @notices)))
    (let [moves (filter #(= "move-files" (:name %)) @events)]
      (t/is (= 2 (count moves)))
      (t/is (= #{[team-a team-b] [team-b team-a]}
               (into #{} (map (fn [event]
                                [(get-in event [:props :source-team-id])
                                 (get-in event [:props :dest-team-id])])) moves))))))

(t/deftest move-files-from-multiple-teams-is-rejected
  ;; A single move carries one origin team in its props: mixed origins
  ;; are refused before anything moves, and the move event is not
  ;; submitted. The fixtures are created with the flag off so their own
  ;; membership events do not pollute the mock.
  (let [profile  (th/create-profile* 1 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id profile)})
        project1 (th/create-project* 1 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})
        project2 (th/create-project* 2 {:team-id (:id team)
                                        :profile-id (:id profile)})
        file1    (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:id project1)})
        file3    (th/create-file* 3 {:profile-id (:id profile)
                                     :project-id (:id project2)})]
    (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
      (th/with-audit-config (conj cf/flags :nexus)
        (let [out   (th/command! {::th/type :move-files
                                  ::rpc/profile-id (:id profile)
                                  :project-id (:id project2)
                                  :ids #{(:id file1) (:id file3)}})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :validation))
          (t/is (th/ex-of-code? error :cant-move-from-multiple-teams))))
      (t/is (not-any? #(= "move-files" (:name %))
                      (map second (:call-args-list @audit-mock)))))
    (t/is (= 1 (count (th/db-query :file {:project-id (:id project1)}))))
    (t/is (= 1 (count (th/db-query :file {:project-id (:id project2)}))))))


(t/deftest move-files-carries-both-teams-in-the-event
  ;; The event carries the origin and destination team, so a consumer can
  ;; key on them without joining production tables.
  (let [profile  (th/create-profile* 1 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id profile)})
        project1 (th/create-project* 1 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})
        project2 (th/create-project* 2 {:team-id (:id team)
                                        :profile-id (:id profile)})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:id project1)})
        raw      (th/command-raw! {::th/type :move-files
                                   ::rpc/profile-id (:id profile)
                                   :project-id (:id project2)
                                   :ids #{(:id file)}})
        props    (get-in (meta raw) [:app.loggers.audit/props])]
    (t/is (= (:default-team-id profile) (:source-team-id props)))
    (t/is (= (:id team) (:dest-team-id props)))))


(t/deftest move-project-carries-both-teams-in-the-event
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 2 {:profile-id (:id profile)})
        project (th/create-project* 1 {:team-id (:default-team-id profile)
                                       :profile-id (:id profile)})
        raw     (th/command-raw! {::th/type :move-project
                                  ::rpc/profile-id (:id profile)
                                  :project-id (:id project)
                                  :team-id (:id team)})
        props   (get-in (meta raw) [:app.loggers.audit/props])]
    (t/is (= (:default-team-id profile) (:source-team-id props)))
    (t/is (= (:id team) (:dest-team-id props)))))


(t/deftest move-library-to-other-team
  (let [profile  (th/create-profile* 1 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id profile)})

        project1 (th/create-project* 1 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})

        project2 (th/create-project* 2 {:team-id (:id team)
                                        :profile-id (:id profile)})

        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project1)})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project1)
                                    :is-shared true})]

    (th/link-file-to-library* {:file-id (:id file1)
                               :library-id (:id file2)})

    ;; --- initial data checks

    ;; the project1 should have 2 files
    (let [rows (th/db-query :file {:project-id (:id project1)})]
      (t/is (= 2 (count rows))))

    ;; should be no files on project2
    (let [rows (th/db-query :file {:project-id (:id project2)})]
      (t/is (= 0 (count rows))))

    ;; the file1 should be linked to file2
    (let [[item :as rows] (th/db-query :file-library-rel {:file-id (:id file1)})]
      (t/is (= 1 (count rows)))
      (t/is (= (:file-id item) (:id file1)))
      (t/is (= (:library-file-id item) (:id file2))))

    ;; should be no libraries on file2
    (let [rows (th/db-query :file-library-rel {:file-id (:id file2)})]
      (t/is (= 0 (count rows))))

    ;; move the library to other project
    (let [data {::th/type :move-files
                ::rpc/profile-id (:id profile)
                :project-id (:id project2)
                :ids #{(:id file2)}}
          out  (th/command! data)]

      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))

      ;; project1 now should have 1 file
      (let [[item :as rows] (th/db-query :file {:project-id (:id project1)}
                                         {:order-by [:created-at]})]
        (t/is (= 1 (count rows)))
        (t/is (= (:id item) (:id file1))))

      ;; project2 now should have 1 file
      (let [[item :as rows] (th/db-query :file {:project-id (:id project2)})]
        (t/is (= 1 (count rows)))
        (t/is (= (:id item) (:id file2))))

      ;; the file1 should not have any link to libraries
      (let [rows (th/db-query :file-library-rel {:file-id (:id file1)})]
        (t/is (zero? (count rows))))

      ;; the file2 should not have any link to libraries
      (let [rows (th/db-query :file-library-rel {:file-id (:id file2)})]
        (t/is (zero? (count rows)))))))

(t/deftest move-project-locks-before-validating
  (let [profile (th/create-profile* 1 {:is-active true})
        project-id (:default-project-id profile)
        locked  (promise)
        release (promise)
        holder  (future
                  (db/tx-run! th/*system*
                              (fn [{:keys [::db/conn]}]
                                (db/exec-one! conn ["SELECT id FROM project WHERE id = ? FOR NO KEY UPDATE"
                                                    project-id])
                                (deliver locked true)
                                (deref release 10000 ::timeout))))]
    (try
      (t/is (= true (deref locked 10000 ::timeout)))
      (let [error (try
                    (db/tx-run! th/*system*
                                (fn [{:keys [::db/conn] :as cfg}]
                                  (db/exec-one! conn ["SET LOCAL lock_timeout = '100ms'"])
                                  (management/move-project
                                   cfg {:profile-id (:id profile)
                                        :project-id project-id
                                        :team-id (:default-team-id profile)})))
                    nil
                    (catch java.sql.SQLException cause cause))]
        (t/is (= "55P03" (some-> error .getSQLState))))
      (finally
        (deliver release true)
        (t/is (not= ::timeout (deref holder 10000 ::timeout)))))))

(t/deftest move-project
  (let [profile  (th/create-profile* 1 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id profile)})

        project1 (th/create-project* 1 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})

        project2 (th/create-project* 2 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})

        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project1)})

        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project1)
                                    :is-shared true})

        file3   (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:id project2)
                                    :is-shared true})]

    (th/link-file-to-library* {:file-id (:id file1)
                               :library-id (:id file2)})

    (th/link-file-to-library* {:file-id (:id file1)
                               :library-id (:id file3)})

    ;; --- initial data checks

    ;; the project1 should have 2 files
    (let [rows (th/db-query :file {:project-id (:id project1)})]
      (t/is (= 2 (count rows))))

    ;; the project2 should have 1 file
    (let [rows (th/db-query :file {:project-id (:id project2)})]
      (t/is (= 1 (count rows))))

    ;; the file1 should be linked to file2 and file3
    (let [[item1 item2 :as rows] (th/db-query :file-library-rel
                                              {:file-id (:id file1)}
                                              {:order-by [:created-at]})]
      (t/is (= 2 (count rows)))
      (t/is (= (:file-id item1) (:id file1)))
      (t/is (= (:library-file-id item1) (:id file2)))
      (t/is (= (:file-id item2) (:id file1)))
      (t/is (= (:library-file-id item2) (:id file3))))

    ;; the file2 should not be linked to any file
    (let [[rows] (th/db-query :file-library-rel {:file-id (:id file2)})]
      (t/is (= 0 (count rows))))

    ;; the file3 should not be linked to any file
    (let [[rows] (th/db-query :file-library-rel {:file-id (:id file3)})]
      (t/is (= 0 (count rows))))

    ;; move project1 to other team
    (let [data {::th/type :move-project
                ::rpc/profile-id (:id profile)
                :project-id (:id project1)
                :team-id (:id team)}
          out  (th/command! data)]

      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))

      ;; project1 now should still have 2 files
      (let [[item1 item2 :as rows] (th/db-query :file
                                                {:project-id (:id project1)}
                                                {:order-by [:created-at]})]
        ;; (clojure.pprint/pprint rows)
        (t/is (= 2 (count rows)))
        (t/is (= (:id item1) (:id file1)))
        (t/is (= (:id item2) (:id file2))))

      ;; project2 now should still have 1 file
      (let [[item :as rows] (th/db-query :file {:project-id (:id project2)})]
        ;; (pp/pprint rows)
        (t/is (= 1 (count rows)))
        (t/is (= (:id item) (:id file3))))

      ;; the file1 should be linked to file2 but not file3
      (let [[item1 :as rows] (th/db-query :file-library-rel
                                          {:file-id (:id file1)}
                                          {:order-by [:created-at]})]

        (t/is (= 1 (count rows)))
        (t/is (= (:file-id item1) (:id file1)))
        (t/is (= (:library-file-id item1) (:id file2)))))))

(t/deftest clone-template
  (let [prof    (th/create-profile* 1 {:is-active true})
        data    {::th/type :clone-template
                 ::rpc/profile-id (:id prof)
                 :project-id (:default-project-id prof)
                 :template-id "test"}

        out     (th/command! data)]
    ;; (th/print-result! out)

    (t/is (nil? (:error out)))
    (let [result (:result out)]
      (t/is (fn? result))

      (let [events (th/consume-sse result)]
        (t/is (= 5 (count events)))
        (t/is (= :end (first (last events))))))))

(t/deftest get-list-of-buitin-templates
  (let [prof (th/create-profile* 1 {:is-active true})
        data {::th/type :get-builtin-templates
              ::rpc/profile-id (:id prof)}
        out  (th/command! data)]
    ;; (th/print-result! out)
    (t/is (nil? (:error out)))
    (let [result (:result out)]
      (t/is (vector? result))
      (t/is (= 1 (count result)))
      (t/is (= "test" (:id (first result)))))))

(t/deftest clone-template-audit-events-carry-team-id
  ;; The per-file `create-file` events are built by hand, so they do not pass
  ;; through the generic resolver: the command must copy the team id itself.
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [prof    (th/create-profile* 1 {:is-active true})
            team    (th/create-team* 1 {:profile-id (:id prof)})
            project (th/create-project* 1 {:profile-id (:id prof)
                                           :team-id (:id team)})
            out     (th/command! {::th/type :clone-template
                                  ::rpc/profile-id (:id prof)
                                  :project-id (:id project)
                                  :template-id "test"})]
        (t/is (th/success? out))
        (th/consume-sse (:result out))
        (let [events (->> (:call-args-list @audit-mock)
                          (map second)
                          (filter #(= "create-file" (:name %))))]
          (t/is (seq events))
          (t/is (every? #(= (:id team) (get-in % [:props :team-id])) events)))))))

(t/deftest duplicate-project-audit-events-carry-entity-ids
  ;; The duplicated project and files are created by internal calls, so the
  ;; command emits one create event per entity for a local projection.
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile (th/create-profile* 1 {:is-active true})
            team    (th/create-team* 52 {:profile-id (:id profile)})
            project (th/create-project* 52 {:profile-id (:id profile)
                                            :team-id (:id team)})
            _file   (th/create-file* 52 {:profile-id (:id profile)
                                         :project-id (:id project)})
            out     (th/command! {::th/type :duplicate-project
                                  ::rpc/profile-id (:id profile)
                                  :project-id (:id project)
                                  :name "copy"})
            events  (->> (:call-args-list @audit-mock)
                         (map second)
                         (filter #(contains? #{"create-project" "create-file"} (:name %))))]
        (t/is (th/success? out))
        (t/is (some #(and (= "create-project" (:name %))
                          (= (get-in out [:result :id]) (get-in % [:props :id]))
                          (= (:id team) (get-in % [:props :team-id]))
                          (= "copy" (get-in % [:props :name])))
                    events))
        (t/is (some #(and (= "create-file" (:name %))
                          (string? (get-in % [:props :name]))
                          (int? (get-in % [:props :revn]))
                          (ct/inst? (get-in % [:props :modified-at])))
                    events))
        (t/is (every? #(= (:id team) (get-in % [:props :team-id])) events))))))

(t/deftest upload-tempfile-rejects-forged-content
  ;; Same transit-forgery vector through the management API: without a
  ;; multipart request the wrapper must reject it at params validation.
  (let [profile (th/create-profile* 1 {:is-active true})
        params  {::th/type :upload-tempfile
                 ::rpc/profile-id (:id profile)
                 :content {:filename "evil.png"
                           :path (fs/path "/etc/passwd")
                           :mtype "image/png"
                           :size 123}}
        out     (th/management-command! params)]
    (t/is (th/ex-of-code? (:error out) :params-validation))))
