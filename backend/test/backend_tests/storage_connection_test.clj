;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.storage-connection-test
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v1 :as v1]
   [app.binfile.v3 :as v3]
   [app.common.thumbnails :as thc]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.http.assets :as assets]
   [app.http.session :as session]
   [app.metrics :as mtx]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.io :as io]
   [integrant.core :as ig]
   [yetti.response :as-alias yres]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(defn- get-single-connection-pool
  []
  (ig/init-key ::db/pool
               {::db/uri (:database-uri th/config)
                ::db/username (:database-username th/config)
                ::db/password (:database-password th/config)
                ::db/name :storage-connection-test
                ::db/max-size 1
                ::db/connection-timeout 500
                ::mtx/metrics (::mtx/metrics th/*system*)}))

(defn- get-fixture
  []
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        storage (::sto/storage th/*system*)
        object  (sto/put-object! storage {::sto/content (sto/content "thumbnail content")
                                          :bucket "file-object-thumbnail"
                                          :content-type "image/png"})
        media   (th/create-file-media-object* {:file-id (:id file)
                                               :media-id (:id object)})]
    {:profile profile :file file :storage storage :object object :media media}))

(t/deftest file-media-handler-serves-with-one-connection
  (let [{:keys [profile storage media]} (get-fixture)]
    (with-open [pool (get-single-connection-pool)]
      (let [storage  (assoc storage ::db/pool pool ::sto/backend :fs)
            cfg      {::sto/storage storage
                      ::mtx/metrics (::mtx/metrics th/*system*)
                      ::assets/path "/assets"}
            request  {::session/profile-id (:id profile)
                      :path-params {:id (str (:id media))}}
            response (assets/file-objects-handler cfg request)]
        (t/is (= 204 (::yres/status response)))
        (t/is (= "no-store" (get-in response [::yres/headers "cache-control"])))
        (t/is (= 204 (::yres/status (assets/file-thumbnails-handler cfg request))))))))

(t/deftest v1-export-with-thumbnail-and-one-connection
  (let [{:keys [profile file storage object]} (get-fixture)
        output (tmp/tempfile :suffix ".penpot")
        tag "medium"]
    (db/insert! th/*system* :file-tagged-object-thumbnail
                {:file-id (:id file)
                 :tag tag
                 :object-id (thc/fmt-object-id {:file-id (:id file)
                                                :page-id (uuid/next)
                                                :frame-id (uuid/next)
                                                :tag tag})
                 :media-id (:id object)})
    (with-open [pool (get-single-connection-pool)]
      (v1/export-files! (assoc th/*system*
                               ::db/pool pool
                               ::sto/storage (assoc storage ::db/pool pool)
                               ::bfc/file-ids #{(:id file)})
                        (io/output-stream output)))
    (let [result (v1/import-files! (assoc th/*system*
                                          ::bfc/profile-id (:id profile)
                                          ::bfc/project-id (:default-project-id profile)
                                          ::bfc/input output))
          imported (first (:file-ids result))
          thumbs (db/query th/*system* :file-tagged-object-thumbnail {:file-id imported})]
      (t/is (= 1 (count thumbs)))
      (t/is (= "thumbnail content"
               (String. ^bytes (sto/get-object-bytes storage
                                                     (sto/get-object storage (:media-id (first thumbs))))
                        "UTF-8"))))))

(t/deftest v3-export-with-thumbnail-and-one-connection
  (let [{:keys [profile file storage object]} (get-fixture)
        output (tmp/tempfile :suffix ".penpot")
        tag    "medium"]
    (db/insert! th/*system* :file-tagged-object-thumbnail
                {:file-id (:id file)
                 :tag tag
                 :object-id (thc/fmt-object-id {:file-id (:id file)
                                                :page-id (uuid/next)
                                                :frame-id (uuid/next)
                                                :tag tag})
                 :media-id (:id object)})
    (with-open [pool (get-single-connection-pool)]
      (v3/export-files! (assoc th/*system*
                               ::db/pool pool
                               ::sto/storage (assoc storage ::db/pool pool)
                               ::bfc/file-ids #{(:id file)}
                               ::bfc/export-type :include-libraries
                               ::bfc/output (io/output-stream output))))
    (let [result   (v3/import-files! (assoc th/*system*
                                            ::bfc/profile-id (:id profile)
                                            ::bfc/team-id (:default-team-id profile)
                                            ::bfc/project-id (:default-project-id profile)
                                            ::bfc/input output))
          imported (first (:file-ids result))
          thumbs   (db/query th/*system* :file-tagged-object-thumbnail {:file-id imported})]
      (t/is (= 1 (count thumbs)))
      (t/is (= "thumbnail content"
               (String. ^bytes (sto/get-object-bytes storage
                                                     (sto/get-object storage (:media-id (first thumbs))))
                        "UTF-8"))))))
