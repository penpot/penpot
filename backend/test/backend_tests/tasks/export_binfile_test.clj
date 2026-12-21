;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.tasks.export-binfile-test
  "The `:export-binfile` job: what it produces, who may ask for it and
  what it leaves behind when it fails."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.exceptions :as ex]
   [app.common.thumbnails :as thc]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [backend-tests.helpers :as th]
   [clojure.java.io :as jio]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.io :as io]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(def ^:private fixture
  "A real penpot export, the same fixture the binfile tests read."
  "backend_tests/test_files/svg-attrs-camel-case.penpot")

(defn- get-storage
  []
  (assoc (:app.storage/storage th/*system*) ::sto/backend :fs))

(defn- import-fixture!
  "A file in the default project of the profile, imported from the
  fixture through the core."
  [profile]
  (-> th/*system*
      (assoc ::bfc/project-id (:default-project-id profile))
      (assoc ::bfc/profile-id (:id profile))
      (assoc ::bfc/team-id (:default-team-id profile))
      (assoc ::bfc/input (-> fixture io/resource jio/file))
      (v3/import-files!)))

(defn- run-export
  "Run the export handler of a job, as the runner does."
  [job-id params]
  (jobs/invoke (-> th/*system*
                   (assoc ::jobs/name :export-binfile)
                   (assoc ::jobs/params params)
                   (assoc ::jobs/context
                          (jobs/make-context (jobs/get-job th/*system* job-id))))))

(defn- count-storage-objects
  []
  (count (th/db-exec! ["SELECT id FROM storage_object"])))

(defn- temp-files
  "The temporary files the export leaves in the tmp directory."
  []
  (seq (.list (jio/file tmp/default-tmp-dir))))

(defn- download
  "The artifact as a local file, as a client would fetch it."
  [resource-id]
  (let [object (sto/get-object (get-storage) resource-id)
        path   (tmp/tempfile* :suffix ".penpot")]
    (with-open [out (io/output-stream path)]
      (io/copy (sto/get-object-data (get-storage) object) out))
    path))

(defn- add-media
  [file-id bucket]
  (let [storage (get-storage)
        source  (jio/file (io/resource "backend_tests/test_files/sample.jpg"))
        content (sto/wrap-with-hash (sto/content source) (sto/calculate-hash source))
        object  (sto/put-object! storage {::sto/content content
                                          :content-type "image/jpeg"
                                          :bucket bucket})]
    {:object object
     :row (th/create-file-media-object* {:file-id file-id :is-local true :media-id (:id object)})}))

(defn- put-thumbnail-object
  "A storage object in the thumbnail bucket, to back a thumbnail row."
  []
  (let [storage (get-storage)
        source  (jio/file (io/resource "backend_tests/test_files/sample.jpg"))
        content (sto/wrap-with-hash (sto/content source) (sto/calculate-hash source))]
    (sto/put-object! storage {::sto/content content
                              :content-type "image/jpeg"
                              :bucket "file-object-thumbnail"})))

(defn- add-thumbnail
  "A thumbnail row of the file with the given object-id."
  [file-id object-id media-id]
  (db/insert! th/*system* :file-tagged-object-thumbnail
              {:file-id file-id
               :tag "frame"
               :object-id object-id
               :media-id media-id}))

(defn- export-to-file
  "Export the file with the core into a local package."
  [file-id]
  (let [path (tmp/tempfile* :suffix ".penpot")]
    (v3/export-files! (bfc/export-cfg th/*system*
                                      {:file-ids #{file-id}
                                       :export-type :detach-libraries
                                       :output (io/output-stream path)}))
    path))

(defn- thumbnail-entries
  "The names of the thumbnail entries of a package."
  [path]
  (with-open [zip (java.util.zip.ZipFile. (str path))]
    (->> (enumeration-seq (.entries zip))
         (map #(.getName ^java.util.zip.ZipEntry %))
         (filter #(str/includes? % "/thumbnails/"))
         (vec))))

(t/deftest export-skips-thumbnails-with-a-malformed-object-id
  (let [profile  (th/create-profile* 1)
        file-id  (first (:file-ids (import-fixture! profile)))
        page-id  (uuid/next)
        frame-id (uuid/next)
        media-id (:id (put-thumbnail-object))
        valid-id (thc/fmt-object-id file-id page-id frame-id "frame")
        entry    (str "files/" file-id "/thumbnails/frame/" page-id "/" frame-id ".json")
        before   (thumbnail-entries (export-to-file file-id))
        _        (add-thumbnail file-id valid-id media-id)
        _        (add-thumbnail file-id "test-key-1" media-id)
        path     (export-to-file file-id)]

    (t/testing "the package adds the valid thumbnail and none for the bad row"
      (t/is (= (conj (set before) entry)
               (set (thumbnail-entries path))))
      (t/is (= (inc (count before))
               (count (thumbnail-entries path)))))

    (t/testing "the import restores the valid thumbnail and no malformed one"
      (let [result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id (:default-team-id profile))
                       (assoc ::bfc/input path)
                       (v3/import-files!))
            new-id (first (:file-ids result))
            ids    (->> (db/query th/*system* :file-tagged-object-thumbnail {:file-id new-id})
                        (map :object-id)
                        (set))]
        (t/is (contains? ids (thc/fmt-object-id new-id page-id frame-id "frame")))
        (t/is (= (inc (count before)) (count ids)))))))

(defn- create-empty-file
  "A file with no thumbnails."
  [profile]
  (:id (th/create-file* 1 {:profile-id (:id profile)
                           :project-id (:default-project-id profile)})))

(t/deftest export-a-file-whose-only-thumbnail-is-malformed
  (let [profile  (th/create-profile* 1)
        file-id  (create-empty-file profile)
        media-id (:id (put-thumbnail-object))
        _        (add-thumbnail file-id "test-key-1" media-id)
        path     (export-to-file file-id)]
    (t/is (empty? (thumbnail-entries path)))))

(t/deftest export-a-file-without-thumbnails
  (let [profile (th/create-profile* 1)
        file-id (create-empty-file profile)
        path    (export-to-file file-id)]
    (t/is (empty? (thumbnail-entries path)))))

(t/deftest export-handler-propagates-probe-io-errors-and-cleans-up
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        {:keys [object row]} (add-media file-id "file-object-thumbnail")
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        before  (count-storage-objects)]
    (with-redefs [bfc/get-file-media (fn [& _] [row])
                  sto/get-object-by-hash (fn [& _] object)
                  sto/readable-object? (fn [& _] (throw (java.io.IOException. "probe failed")))]
      (t/is (thrown-with-msg? java.io.IOException #"probe failed"
                              (run-export job-id {:file-ids #{file-id}
                                                  :export-type :detach-libraries}))))
    (t/is (= before (count-storage-objects)))
    (t/is (nil? (:resource-id (jobs/get-job th/*system* job-id))))
    (t/is (empty? (temp-files)))))

(t/deftest export-handler-propagates-storage-read-io-errors-and-cleans-up
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        {:keys [row]} (add-media file-id "file-media-object")
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        before  (count-storage-objects)]
    (with-redefs [bfc/get-file-media (fn [& _] [row])
                  sto/get-object-data (fn [& _]
                                        (proxy [java.io.InputStream] []
                                          (read
                                            ([] (throw (java.io.IOException. "read failed")))
                                            ([_ _ _] (throw (java.io.IOException. "read failed"))))))]
      (t/is (thrown-with-msg? java.io.IOException #"read failed"
                              (run-export job-id {:file-ids #{file-id}
                                                  :export-type :detach-libraries}))))
    (t/is (= before (count-storage-objects)))
    (t/is (empty? (temp-files)))))

(t/deftest export-core-propagates-output-write-io-errors
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        output  (proxy [java.io.OutputStream] []
                  (write
                    ([_] (throw (java.io.IOException. "write failed")))
                    ([_ _ _] (throw (java.io.IOException. "write failed")))))]
    (t/is (thrown-with-msg? java.io.IOException #"write failed"
                            (v3/export-files! (bfc/export-cfg th/*system*
                                                              {:file-ids #{file-id}
                                                               :export-type :detach-libraries
                                                               :output output}))))))

(t/deftest export-core-propagates-output-close-io-errors
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        output  (proxy [java.io.ByteArrayOutputStream] []
                  (close [] (throw (java.io.IOException. "close failed"))))]
    (t/is (thrown-with-msg? java.io.IOException #"close failed"
                            (v3/export-files! (bfc/export-cfg th/*system*
                                                              {:file-ids #{file-id}
                                                               :export-type :detach-libraries
                                                               :output output}))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TESTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest the-export-handler-stores-the-artifact-of-its-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        result  (run-export job-id {:file-ids    #{file-id}
                                    :export-type :detach-libraries})
        object  (sto/get-object (get-storage) (:resource-id result))]

    (t/testing "the handler answers with the completion envelope"
      (t/is (uuid? (:resource-id result)))
      (t/is (= "export.penpot" (get-in result [:result :filename])))
      (t/is (= "application/zip" (get-in result [:result :mtype])))
      (t/is (pos? (get-in result [:result :size])))
      (t/is (str/includes? (get-in result [:result :resource-uri])
                           (str (:resource-id result)))))

    (t/testing "the artifact is a job resource owned by the profile of the job"
      (t/is (= sto/job-resource-bucket (:bucket (meta object))))
      (t/is (= (:id profile) (:profile-id (meta object)))))

    (t/testing "it is touched, so a crash before the completion leaves it reclaimable"
      (t/is (some? (:touched-at (th/db-get :storage-object
                                           {:id (:resource-id result)})))))

    (t/testing "the package is the one the core produces for those files"
      (let [manifest (v3/get-manifest th/*system* (download (:resource-id result)))]
        (t/is (= [file-id] (mapv :id (:files manifest))))))

    (t/testing "the completion of the job associates the artifact"
      (jobs/complete th/*system*
                     :job-id job-id
                     :result (:result result)
                     :resource-id (:resource-id result))
      (t/is (= (:resource-id result)
               (:resource-id (jobs/get-job th/*system* job-id)))))))

(t/deftest the-export-handler-revalidates-the-read-permission
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id other)})
        before  (count-storage-objects)]

    (t/testing "a job whose owner cannot read a file does not export it"
      (t/is (thrown? Throwable
                     (run-export job-id {:file-ids    #{file-id}
                                         :export-type :detach-libraries}))))

    (t/testing "and nothing was stored for it"
      (t/is (= before (count-storage-objects)))
      (t/is (nil? (:resource-id (jobs/get-job th/*system* job-id)))))

    (t/testing "the temporary file is not left behind either"
      (t/is (empty? (temp-files))))))

(t/deftest the-export-handler-leaves-nothing-when-the-storage-fails
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        before  (count-storage-objects)]

    (with-redefs [sto/put-object! (fn [& _]
                                    (ex/raise :type :internal
                                              :code :boom
                                              :hint "storage is down"))]
      (t/is (thrown? Throwable
                     (run-export job-id {:file-ids    #{file-id}
                                         :export-type :detach-libraries}))))

    (t/testing "the job never comes to own an artifact"
      (t/is (nil? (:resource-id (jobs/get-job th/*system* job-id)))))

    (t/testing "no artifact was stored"
      (t/is (= before (count-storage-objects))))

    (t/testing "and the temporary file of the export is gone"
      (t/is (empty? (temp-files))))))

(t/deftest the-export-handler-leaves-nothing-behind-when-the-job-is-cancelled
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        before  (count-storage-objects)]

    (th/db-update! :job {:status "cancelled"} {:id job-id})

    (t/is (thrown? Throwable
                   (run-export job-id {:file-ids    #{file-id}
                                       :export-type :detach-libraries})))

    (t/testing "no artifact was stored"
      (t/is (= before (count-storage-objects))))

    (t/testing "and the temporary file of the export was cleaned up"
      (t/is (empty? (temp-files))))))
