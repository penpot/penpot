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
  (th/run-claimed-handler th/*system* job-id params))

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

(t/deftest export-handler-propagates-probe-io-errors-and-cleans-up
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        {:keys [object row]} (add-media file-id "file-object-thumbnail")
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        before  (count-storage-objects)]
    (with-redefs [bfc/get-export-file-media (fn [& _] [row])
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
    (with-redefs [bfc/get-export-file-media (fn [& _] [row])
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

(defn- assert-export-short-read-cleans-up
  [buffer-limit]
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        {:keys [row]} (add-media file-id "file-media-object")
        job-id (th/create-job* :export-binfile {:profile-id (:id profile)})
        before (count-storage-objects)]
    (with-redefs-fn {#'bfc/get-export-file-media (fn [& _] [row])
                     #'v3/max-buffered-binary-size buffer-limit
                     #'sto/get-object-data (fn [& _] (java.io.ByteArrayInputStream. (byte-array 1)))}
      #(t/is (thrown? java.io.EOFException
                      (run-export job-id {:file-ids #{file-id}
                                          :export-type :detach-libraries}))))
    (t/is (= before (count-storage-objects)))
    (t/is (nil? (:resource-id (jobs/get-job th/*system* job-id))))
    (t/is (empty? (temp-files)))))

(t/deftest export-handler-cleans-up-after-stored-binary-short-read
  (assert-export-short-read-cleans-up (* 30 1024 1024)))

(t/deftest export-handler-cleans-up-after-deflated-binary-short-read
  (assert-export-short-read-cleans-up 0))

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
      (jobs/complete (th/get-attempt-cfg th/*system* job-id)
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

(t/deftest a-rejected-export-checkpoint-rolls-back-writes-made-while-reading-a-file
  (let [profile  (th/create-profile* 1)
        file-id  (first (:file-ids (import-fixture! profile)))
        job-id   (th/create-job* :export-binfile {:profile-id (:id profile)})
        original (:name (th/db-get :file {:id file-id}))
        stopped  (volatile! false)
        get-file bfc/get-file]
    (with-redefs [bfc/get-file (fn [cfg id & options]
                                 (let [file (apply get-file cfg id options)]
                                   (when (and (= id file-id) (not @stopped))
                                     (db/update! cfg :file {:name "uncommitted migration"} {:id file-id})
                                     (t/is (= 1 (jobs/cancel th/*system* job-id)))
                                     ;; Deliver the local stop before the next checkpoint.
                                     (vreset! stopped true))
                                   file))]
      (t/is (thrown-with-msg? InterruptedException #"no longer active"
                              (th/run-claimed-handler th/*system* job-id
                                                      {:file-ids #{file-id} :export-type :detach-libraries}
                                                      (fn [_] (not @stopped))))))
    (t/is (= original (:name (th/db-get :file {:id file-id}))))
    (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))))
