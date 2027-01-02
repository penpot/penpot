;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.jobs-storage-test
  "The storage helpers of the unified jobs substrate: the objects a job
  owns through `job.resource_id`."
  (:require
   [app.db :as db]
   [app.jobs.storage :as js]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [cuerdas.core :as str]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(defn- get-storage
  []
  (assoc (:app.storage/storage th/*system*) ::sto/backend :fs))

(defn- make-cfg
  []
  (assoc th/*system* ::sto/storage (get-storage)))

(defn- get-object-row
  "The `storage_object` row, deleted rows included."
  [id]
  (th/db-get :storage-object {:id id} {::db/remove-deleted false}))

(defn- put-artifact
  [cfg profile-id content]
  (js/put-resource cfg profile-id {:content (sto/content content)
                                   :filename "artifact.penpot"
                                   :mtype "application/zip"}))

(t/deftest put-resource-stores-the-artifact-for-its-owner
  (let [cfg        (make-cfg)
        profile-id (:id (th/create-profile* 1))
        result     (put-artifact cfg profile-id "penpot-bytes")
        object     (sto/get-object (get-storage) (:resource-id result))
        row        (get-object-row (:resource-id result))]

    (t/testing "the object lives in the job-resource bucket"
      (t/is (= sto/job-resource-bucket (:bucket (meta object)))))

    (t/testing "the owner and the content type travel in the metadata"
      (t/is (= profile-id (:profile-id (meta object))))
      (t/is (= "application/zip" (:content-type (meta object)))))

    (t/testing "the object is readable: retention comes from the job row"
      (t/is (nil? (:deleted-at row))))

    (t/testing "it is touched right away so a crash leaves it reclaimable"
      (t/is (some? (:touched-at row))))

    (t/testing "the descriptor identifies the artifact"
      (t/is (uuid? (:resource-id result)))
      (t/is (= 12 (:size result)))
      (t/is (= "artifact.penpot" (:filename result)))
      (t/is (= "application/zip" (:mtype result)))
      (t/is (str/includes? (str (:resource-uri result))
                           (str (:resource-id result)))))))

(t/deftest put-resource-uses-the-base-passed-by-the-caller
  (let [cfg        (make-cfg)
        profile-id (:id (th/create-profile* 1))]
    (t/testing "the download uri is built on the alternate base"
      (let [result (js/put-resource cfg profile-id
                                    {:content    (sto/content "x")
                                     :filename   "x.penpot"
                                     :mtype      "application/zip"
                                     :public-uri "https://alt.example.com"})]
        (t/is (str/starts-with? (:resource-uri result)
                                "https://alt.example.com/"))))
    (t/testing "without a base the canonical public uri is used"
      (let [result (put-artifact cfg profile-id "y")]
        (t/is (str/starts-with? (:resource-uri result) "http://"))))))

(t/deftest put-resource-requires-an-owner
  (let [cfg (make-cfg)]
    (t/testing "an artifact without an owner is a caller bug"
      (t/is (thrown? Throwable
                     (js/put-resource cfg nil {:content (sto/content "x")
                                               :filename "x.penpot"
                                               :mtype "application/zip"}))))))
