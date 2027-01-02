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
   [app.common.transit :as transit]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-migrations :as fmigr]
   [app.features.file-snapshots :as fsnap]
   [app.http :as http]
   [app.loggers.audit :as audit]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.management :as management]
   [app.setup.templates :as tmpl]
   [app.storage :as sto]
   [app.util.json :as json]
   [backend-tests.helpers :as th]
   [backend-tests.storage-test :refer [configure-storage-backend]]
   [buddy.core.bytes :as b]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private update-file! th/update-file!)
(t/deftest move-files-rejects-a-deleted-source-file
  (let [profile (th/create-profile* 1)
        source  (:default-project-id profile)
        dest    (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id source})]
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id file)})
    (let [out (th/command! {::th/type :move-files
                            ::rpc/profile-id (:id profile)
                            :project-id (:id dest)
                            :ids #{(:id file)}})]
      (t/is (th/ex-of-type? (:error out) :not-found))
      (t/is (empty? (th/db-query :file {:project-id (:id dest)}))))))

(t/deftest move-files-rejects-a-deleted-destination-project
  (let [profile (th/create-profile* 1)
        source  (:default-project-id profile)
        dest    (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id source})]
    (th/db-update! :project {:deleted-at (ct/now)} {:id (:id dest)})
    (let [out (th/command! {::th/type :move-files
                            ::rpc/profile-id (:id profile)
                            :project-id (:id dest)
                            :ids #{(:id file)}})]
      (t/is (th/ex-of-type? (:error out) :not-found))
      (t/is (= source (:project-id (th/db-get :file {:id (:id file)})))))))

(t/deftest move-project-serializes-with-destination-team-deletion
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        dest    (th/create-team* 1 {:profile-id (:id profile)})
        check   cfeat/check-teams-compatibility!
        out     (with-redefs [cfeat/check-teams-compatibility!
                              (fn [& args]
                                (apply check args)
                                (try
                                  (db/tx-run! th/*system*
                                              (fn [cfg]
                                                (db/exec-one! cfg ["SET LOCAL lock_timeout = '250ms'"])
                                                (db/update! cfg :team {:deleted-at (ct/now)} {:id (:id dest)})))
                                  (catch java.sql.SQLException cause
                                    (when-not (= "55P03" (.getSQLState cause))
                                      (throw cause)))))]
                  (th/command! {::th/type :move-project
                                ::rpc/profile-id (:id profile)
                                :project-id (:id project)
                                :team-id (:id dest)}))]
    (t/is (nil? (:error out)))
    (t/is (some? (th/db-get :team {:id (:id dest)})))
    (t/is (= (:id dest) (:team-id (th/db-get :project {:id (:id project)}))))))

(t/deftest duplicate-file-serializes-with-project-deletion
  (let [profile (th/create-profile* 1)
        project (:default-project-id profile)
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id project})
        get-file bfc/get-file
        out     (with-redefs [bfc/get-file (fn [& args]
                                             (let [file (apply get-file args)]
                                               (try
                                                 (db/tx-run! th/*system*
                                                             (fn [cfg]
                                                               (db/exec-one! cfg ["SET LOCAL lock_timeout = '250ms'"])
                                                               (db/update! cfg :project {:deleted-at (ct/now)} {:id project})))
                                                 (catch java.sql.SQLException cause
                                                   (when-not (= "55P03" (.getSQLState cause))
                                                     (throw cause))))
                                               file))]
                  (th/command! {::th/type :duplicate-file
                                ::rpc/profile-id (:id profile)
                                :file-id (:id file)
                                :name "late copy"}))]
    (t/is (nil? (:error out)))
    (t/is (some? (th/db-get :project {:id project})))
    (t/is (= 1 (count (th/db-query :file {:project-id project :name "late copy"}))))))

(t/deftest duplicate-file-serializes-library-unpublish
  (let [profile (th/create-profile* 1)
        project (:default-project-id profile)
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id project})
        library (th/create-file* 2 {:profile-id (:id profile) :project-id project
                                    :is-shared true})
        sync    bfc/upsert-file-library-sync!
        blocked (atom false)]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (let [out (with-redefs [bfc/upsert-file-library-sync!
                            (fn [conn params]
                              (try
                                (db/tx-run! th/*system*
                                            (fn [cfg]
                                              (db/exec-one! cfg ["SET LOCAL lock_timeout = '250ms'"])
                                              (db/update! cfg :file {:is-shared false} {:id (:id library)})))
                                (catch java.sql.SQLException cause
                                  (if (= "55P03" (.getSQLState cause))
                                    (reset! blocked true)
                                    (throw cause))))
                              (sync conn params))]
                (th/command! {::th/type :duplicate-file
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)}))
          id  (get-in out [:result :id])]
      (t/is (nil? (:error out)))
      (t/is @blocked)
      (t/is (some? (th/db-get :file-library-rel {:file-id id :library-file-id (:id library)})))
      (t/is (some? (th/db-get :file-library-sync {:file-id id :library-file-id (:id library)}))))))

(t/deftest duplicate-file-skips-private-library-target
  (let [profile (th/create-profile* 1)
        project (:default-project-id profile)
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id project})
        library (th/create-file* 2 {:profile-id (:id profile) :project-id project
                                    :is-shared false})]
    (th/db-insert! :file-library-rel {:file-id (:id file) :library-file-id (:id library)})
    (let [out (th/command! {::th/type :duplicate-file
                            ::rpc/profile-id (:id profile)
                            :file-id (:id file)})
          id  (get-in out [:result :id])]
      (t/is (nil? (:error out)))
      (t/is (empty? (th/db-query :file-library-rel {:file-id id})))
      (t/is (empty? (th/db-query :file-library-sync {:file-id id}))))))

(t/deftest duplicate-project-links-a-library-copied-after-its-consumer
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)
                                    :name "Consumer"})
        library (th/create-file* 2 {:profile-id (:id profile) :project-id (:id project)
                                    :is-shared true :name "Library"})]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (let [out   (with-redefs [bfc/get-project-files (fn [_ _] [(:id file) (:id library)])]
                  (th/command! {::th/type :duplicate-project
                                ::rpc/profile-id (:id profile)
                                :project-id (:id project)}))
          files (th/db-query :file {:project-id (get-in out [:result :id])})
          by-name (into {} (map (juxt :name identity)) files)
          source-id (:id (get by-name "Consumer"))
          target-id (:id (get by-name "Library"))]
      (t/is (nil? (:error out)))
      (t/is (some? (th/db-get :file-library-rel {:file-id source-id :library-file-id target-id})))
      (t/is (some? (th/db-get :file-library-sync {:file-id source-id :library-file-id target-id}))))))

(t/deftest duplicate-file-rejects-a-deleted-project
  (let [profile (th/create-profile* 1)
        project (:default-project-id profile)
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id project})]
    (th/db-update! :project {:deleted-at (ct/now)} {:id project})
    (let [out (th/command! {::th/type :duplicate-file
                            ::rpc/profile-id (:id profile)
                            :file-id (:id file)})]
      (t/is (th/ex-of-type? (:error out) :not-found))
      (t/is (= [(:id file)] (mapv :id (th/db-query :file {:project-id project})))))))

(t/deftest duplicate-team-copies-only-files-from-live-source-projects
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        trashed (th/create-project* 2 {:profile-id (:id profile) :team-id (:id team)})
        live    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        deleted (th/create-file* 2 {:profile-id (:id profile) :project-id (:id project)})]
    (th/create-file* 3 {:profile-id (:id profile) :project-id (:id trashed)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id deleted)})
    (th/db-update! :project {:deleted-at (ct/now)} {:id (:id trashed)})
    (let [copy (db/tx-run! th/*system*
                           (fn [cfg]
                             (db/exec-one! cfg ["SET CONSTRAINTS ALL DEFERRED"])
                             (management/duplicate-team (assoc cfg ::bfc/timestamp (ct/now))
                                                        :team-id (:id team)
                                                        :name "copied team")))]
      (t/is (not= (:id team) (:id copy)))
      (t/is (= [(:name live)]
               (mapv :name (th/db-exec! ["SELECT f.name FROM file AS f
                                           JOIN project AS p ON p.id = f.project_id
                                          WHERE p.team_id = ?" (:id copy)])))))))

(defn- assert-initial-base
  [file-id]
  (let [branch (th/db-get :file-branch {:file-id file-id :id uuid/zero})
        snap   (th/db-get :file-change {:file-id file-id :kind 1 :revn 0})
        base   (th/db-get :file-change {:file-id file-id :kind 2 :revn 0})]
    (t/is (= [0 0] ((juxt :replay-base-revn :replay-base-vern) branch)))
    (t/is (uuid? (:id snap)))
    (t/is (= (:id snap) (:base-source-change-id base)))
    (t/is (= 0 (:vern base)))
    snap))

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
  (let [storage  (-> (:app.storage/storage th/*system*)
                     (configure-storage-backend))

        sobject  (sto/put-object! storage {::sto/content (sto/content "content")
                                           :content-type "text/plain"})
        profile  (th/create-profile* 1 {:is-active true})
        project  (th/create-project* 1 {:team-id (:default-team-id profile)
                                        :profile-id (:id profile)})
        file1    (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:id project)})
        file2    (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:id project)
                                     :is-shared true})
        page-id  (first (get-in file1 [:data :pages]))
        shape-id (uuid/next)

        _        (th/link-file-to-library* {:file-id (:id file1)
                                            :library-id (:id file2)})

        mobj     (th/create-file-media-object* {:file-id (:id file1)
                                                :is-local false
                                                :media-id (:id sobject)})
        image    (select-keys mobj [:id :width :height :mtype])]
    (update-file!
     :file-id (:id file1)
     :profile-id (:id profile)
     :revn 0
     :changes
     [{:type :add-media
       :object mobj}
      (assoc-in (th/add-rect-change page-id shape-id)
                [:obj :fills] [{:fill-image image :fill-opacity 1}])])

    (th/db-update! :file {:vern 17} {:id (:id file1)})

    (let [data {::th/type :duplicate-file
                ::rpc/profile-id (:id profile)
                :file-id (:id file1)
                :name "file 1 (copy)"}
          out  (th/command! data)]

      ;; (th/print-result! out)

      ;; Check that result is correct
      (t/is (nil? (:error out)))
      (let [result  (:result out)
            file-id (:id result)]
        ;; Check that the returned result is a file but has different id
        ;; and different name.
        (t/is (= "file 1 (copy)" (:name result)))
        (t/is (not= (:id file1) (:id result)))

        ;; Check that the new file has a correct file library relation
        (let [[item :as rows] (th/db-query :file-library-rel {:file-id (:id result)})]
          (t/is (= 1 (count rows)))
          (t/is (= (:id file2) (:library-file-id item))))

        ;; Check that the new file has a correct file media objects
        (let [rows       (th/db-query :file-media-object {:file-id file-id})
              item       (first rows)
              snapshot   (assert-initial-base file-id)
              live       (bfc/get-file th/*system* file-id :migrate? false :realize? true)
              saved      (->> (fsnap/get-snapshot th/*system* file-id (:id snapshot))
                              (#(assoc % :id file-id))
                              (fdata/realize th/*system*))
              migrations (:migrations (db/run! th/*system* fmigr/resolve-applied-migrations live))
              image-id   (get-in live [:data :pages-index page-id :objects shape-id
                                       :fills 0 :fill-image :id])]
          (t/is (= 1 (count rows)))

          ;; Check that both items have different ids
          (t/is (not= (:id item) (:id mobj)))
          (t/is (= (:id item) image-id))

          ;; check that both file-media-objects points to the same storage object.
          (t/is (= (:media-id item) (:media-id mobj)))
          (t/is (= (:media-id item) (:id sobject)))

          ;; The response carries the file metadata only
          (t/is (not (contains? result :data)))
          (t/is (= [0 0] ((juxt :revn :vern) result) ((juxt :revn :vern) live)))

          (t/testing "the base captures the duplicated document and its restore context"
            (t/is (= file-id (get-in live [:data :id])))
            (t/is (= (:data live) (:data saved)))
            (t/is (= (:version live) (:version saved)))
            (t/is (= (:features live) (:features saved)))
            (t/is (seq migrations))
            (t/is (= (vec migrations) (vec (:migrations saved))))))

        ;; Check the total number of files
        (let [rows (th/db-query :file {:project-id (:id project)})]
          (t/is (= 3 (count rows))))))))

(t/deftest duplicate-file-does-not-touch-the-source-storage-object
  (let [profile (th/create-profile* 1 {:is-active true})
        project (th/create-project* 1 {:team-id (:default-team-id profile)
                                       :profile-id (:id profile)})
        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)})]

    (th/store-file-data-in-storage (:id file1) (:id file1))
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
            (t/is (= (:name fa) (:name fb)))
            (assert-initial-base (:id fb))))))))

(t/deftest copied-team-files-have-their-own-base
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        copied  (db/tx-run! (assoc th/*system* ::bfc/timestamp (ct/now))
                            management/duplicate-team
                            :team-id (:id team) :profile-id (:id profile))
        copied-files (db/run! th/*system* bfc/get-team-files-ids (:id copied))]
    (t/is (= 1 (count copied-files)))
    (t/is (not= (:id file) (first copied-files)))
    (assert-initial-base (first copied-files))))

(t/deftest duplicate-default-team-emits-create-event
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile (th/create-profile* 1 {:is-active true})
            _       (th/reset-mock! audit-mock)
            team    (db/tx-run! (assoc th/*system* ::bfc/timestamp (ct/now))
                                management/duplicate-team
                                :team-id (:default-team-id profile)
                                :profile-id (:id profile))
            events  (->> (:call-args-list @audit-mock)
                         (map second)
                         (filter #(= "create-team" (:name %))))
            event   (first events)]
        (t/is (= 1 (count events)))
        (t/is (= (:id profile) (:profile-id event)))
        (t/is (= (:id team) (get-in event [:props :id]) (get-in event [:props :team-id])))
        (t/is (true? (get-in event [:props :is-default])))))))

(t/deftest duplicate-team-emits-each-cloned-project
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile  (th/create-profile* 1 {:is-active true})
            source   (th/create-team* 1 {:profile-id (:id profile)})
            _        (th/create-project* 1 {:profile-id (:id profile) :team-id (:id source)})
            _        (th/reset-mock! audit-mock)
            copy     (db/tx-run! (assoc th/*system* ::bfc/timestamp (ct/now))
                                 management/duplicate-team
                                 :team-id (:id source) :profile-id (:id profile))
            projects (th/db-query :project {:team-id (:id copy)})
            events   (->> (:call-args-list @audit-mock)
                          (map second)
                          (filter #(= "create-project" (:name %))))]
        (t/is (= 2 (count projects) (count events)))
        (t/is (= (set (map :id projects)) (set (map #(get-in % [:props :id]) events))))
        (t/is (every? #(= (:id profile) (:profile-id %)) events))
        (t/is (every? #(= (:id copy) (get-in % [:props :team-id])) events))
        (t/is (= #{true false} (set (map #(get-in % [:props :is-default]) events))))))))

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

(t/deftest move-files-audit-uses-destination-team
  (let [profile (th/create-profile* 901 {:is-active true})
        team    (th/create-team* 901 {:profile-id (:id profile)})
        source  (th/create-project* 901 {:profile-id (:id profile)
                                         :team-id (:default-team-id profile)})
        dest    (th/create-project* 902 {:profile-id (:id profile) :team-id (:id team)})
        source-webhook (th/create-webhook* {:team-id (:default-team-id profile)})
        dest-webhook (th/create-webhook* {:team-id (:id team)})
        file    (th/create-file* 901 {:profile-id (:id profile) :project-id (:id source)})
        params  {::th/type :move-files
                 ::rpc/profile-id (:id profile)
                 :project-id (:id dest)
                 :team-id (:default-team-id profile)
                 :ids #{(:id file)}}
        result  (th/command-raw! params)
        mdata   (first (get-in th/*system* [:app.rpc/methods :move-files]))
        event   (audit/prepare-rpc-event (assoc th/*system* ::rpc/module "main")
                                         mdata (with-meta params {:app.http/request (th/make-dummy-request)}) result)
        props   (:props event)]
    (t/is (= "move-files" (:name event)))
    (t/is (= (:id team) (:team-id props) (:dest-team-id props)))
    (t/is (= (:default-team-id profile) (:source-team-id props)))
    (th/run-task! :process-webhook-event {:event-blob (transit/encode-str event)})
    (let [jobs (th/db-query :job {:name "run-webhook"})
          params (map #(db/decode-json-pgobject (:params %)) jobs)]
      (t/is (= 1 (count jobs)))
      (t/is (= (str (:id dest-webhook)) (get-in (first params) [:config :id])))
      (t/is (not= (str (:id source-webhook)) (get-in (first params) [:config :id])))
      (t/is (= (:id team) (get-in (transit/decode-str (:event (first params))) [:props :team-id])))
      (with-mocks [http-mock {:target 'app.http.client/req :return {:status 200}}]
        (th/run-task! :run-webhook {:event (:event (first params))
                                    :config (select-keys dest-webhook [:id :uri :mtype])})
        (let [payload (-> @http-mock :call-args second :body json/decode)]
          (t/is (= 1 (:call-count @http-mock)))
          (t/is (= (str (:id team)) (get-in payload [:props :teamId])))
          (t/is (= (str (:id team)) (get-in payload [:props :destTeamId])))
          (t/is (= (str (:default-team-id profile)) (get-in payload [:props :sourceTeamId]))))))))

(t/deftest duplicate-project-audit-uses-result-team
  (let [profile (th/create-profile* 902 {:is-active true})
        team    (th/create-team* 903 {:profile-id (:id profile)})
        project (th/create-project* 903 {:profile-id (:id profile) :team-id (:id team)})
        webhook (th/create-webhook* {:team-id (:id team)})
        params  {::th/type :duplicate-project
                 ::rpc/profile-id (:id profile)
                 :project-id (:id project)
                 :team-id (:default-team-id profile)}
        result  (th/command-raw! params)
        mdata   (first (get-in th/*system* [:app.rpc/methods :duplicate-project]))
        event   (audit/prepare-rpc-event (assoc th/*system* ::rpc/module "main")
                                         mdata (with-meta params {:app.http/request (th/make-dummy-request)}) result)]
    (t/is (= "duplicate-project" (:name event)))
    (t/is (= (:id team) (get-in event [:props :team-id])))
    (th/run-task! :process-webhook-event {:event-blob (transit/encode-str event)})
    (let [jobs (th/db-query :job {:name "run-webhook"})
          job-params (db/decode-json-pgobject (:params (first jobs)))]
      (t/is (= 1 (count jobs)))
      (t/is (= (str (:id webhook)) (get-in job-params [:config :id])))
      (t/is (= (:id team) (get-in (transit/decode-str (:event job-params)) [:props :team-id]))))))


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
  (binding [cf/flags (conj cf/flags :binfile-v1)]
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

        (let [events (th/consume-sse result)
              files  (th/db-query :file {:project-id (:default-project-id prof)})]
          (t/is (= 5 (count events)))
          (t/is (= :end (first (last events))))
          (t/is (seq files))
          (run! #(assert-initial-base (:id %)) files))))))

(t/deftest clone-template-rejects-v1-template-by-default
  (let [prof   (th/create-profile* 1 {:is-active true})
        out    (th/command! {::th/type :clone-template
                             ::rpc/profile-id (:id prof)
                             :project-id (:default-project-id prof)
                             :template-id "test"})
        events (th/consume-sse (:result out))]
    (t/is (= :error (first (last events))))
    (t/is (= :binfile-v1-disabled (:code (second (last events)))))))

(defn- request-v3-template
  [profile-id project-id]
  (with-redefs [tmpl/get-template-stream
                (fn [_ _] (io/input-stream
                           (io/resource "backend_tests/test_files/svg-attrs-camel-case.penpot")))]
    (let [out (th/command! {::th/type :clone-template
                            ::rpc/profile-id profile-id
                            :project-id project-id
                            :template-id "test"})]
      (t/is (nil? (:error out)))
      (:result out))))

(t/deftest clone-template-accepts-v3-template-by-default
  (let [prof       (th/create-profile* 1 {:is-active true})
        project-id (:default-project-id prof)
        before     (ct/minus (ct/now) (ct/duration "1h"))]
    (th/db-update! :project {:modified-at before} {:id project-id})
    (let [events (th/consume-sse (request-v3-template (:id prof) project-id))
          files  (th/db-query :file {:project-id project-id})]
      (t/is (= :end (first (last events))))
      (t/is (< (inst-ms before) (inst-ms (:modified-at (th/db-get :project {:id project-id})))))
      (t/is (seq files))
      (run! #(assert-initial-base (:id %)) files))))

(t/deftest clone-template-rejects-a-project-moved-before-streaming
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 2 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        stream  (request-v3-template (:id profile) (:id project))]
    (th/command-raw! {::th/type :move-project ::rpc/profile-id (:id profile)
                      :project-id (:id project) :team-id (:id team)})
    (let [[event data] (peek (th/consume-sse stream))]
      (t/is (= :error event))
      (t/is (= :import-team-changed (:code data)))
      (t/is (empty? (th/db-query :file {:project-id (:id project)}))))))

(t/deftest clone-template-rechecks-edit-permission-before-streaming
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 2 {:profile-id (:id owner)})
        role   {:team-id (:id team) :profile-id (:id editor)}]
    (th/create-team-role* (assoc role :role :editor))
    (let [stream (request-v3-template (:id editor) (:default-project-id team))]
      (th/db-update! :team-profile-rel {:can-edit false} role)
      (let [[event data] (peek (th/consume-sse stream))]
        (t/is (= :error event))
        (t/is (= :not-found (:type data)))
        (t/is (empty? (th/db-query :file {:project-id (:default-project-id team)})))))))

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
    (th/with-audit-config (conj cf/flags :nexus :binfile-v1)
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

(t/deftest clone-template-rpc-audit-uses-checked-project-team
  (th/with-audit-config (conj cf/flags :nexus :binfile-v1)
    (let [profile (th/create-profile* 904 {:is-active true})
          team    (th/create-team* 904 {:profile-id (:id profile)})
          project (th/create-project* 904 {:profile-id (:id profile) :team-id (:id team)})
          webhook (th/create-webhook* {:team-id (:id team)})
          params  {::th/type :clone-template ::rpc/profile-id (:id profile)
                   :project-id (:id project) :team-id (:default-team-id profile)
                   :template-id "test"}
          result  (th/command-raw! params)
          mdata   (first (get-in th/*system* [:app.rpc/methods :clone-template]))
          event   (audit/prepare-rpc-event (assoc th/*system* ::rpc/module "main")
                                           mdata (with-meta params {:app.http/request (th/make-dummy-request)}) result)]
      (t/is (= "clone-template" (:name event)))
      (t/is (= (:id team) (get-in event [:props :team-id])))
      (th/run-task! :process-webhook-event {:event-blob (transit/encode-str event)})
      (let [jobs (th/db-query :job {:name "run-webhook"})
            job-params (db/decode-json-pgobject (:params (first jobs)))]
        (t/is (= 1 (count jobs)))
        (t/is (= (str (:id webhook)) (get-in job-params [:config :id])))
        (t/is (= (:id team) (get-in (transit/decode-str (:event job-params)) [:props :team-id]))))
      (th/consume-sse result))))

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
            _       (th/reset-mock! audit-mock)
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
