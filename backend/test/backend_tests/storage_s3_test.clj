;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.storage-s3-test
  (:require
   [app.common.exceptions :as ex]
   [app.common.uuid :as uuid]
   [app.storage :as-alias sto]
   [app.storage.impl :as impl]
   [app.storage.s3 :as s3]
   [clojure.test :as t])
  (:import
   java.util.concurrent.CompletableFuture
   software.amazon.awssdk.core.async.AsyncResponseTransformer
   software.amazon.awssdk.services.s3.model.GetObjectRequest
   software.amazon.awssdk.services.s3.model.NoSuchKeyException
   software.amazon.awssdk.services.s3.model.S3Exception
   software.amazon.awssdk.services.s3.presigner.S3Presigner
   software.amazon.awssdk.services.s3.S3AsyncClient))

(defn- failing-s3-backend
  [error]
  {::sto/type :s3
   ::s3/bucket "test-bucket"
   ::s3/client (reify S3AsyncClient
                 (^CompletableFuture getObject [_ ^GetObjectRequest _request ^AsyncResponseTransformer _transformer]
                   (CompletableFuture/failedFuture error)))
   ::s3/presigner (reify S3Presigner)})

(t/deftest get-object-bytes-translates-missing-key
  (let [id      (uuid/random)
        missing (-> (NoSuchKeyException/builder) (.statusCode 404) (.build))
        backend (failing-s3-backend missing)
        error   (try
                  (impl/get-object-bytes backend {:id id})
                  (catch Exception cause cause))]
    (t/is (= {:type :not-found :code :object-not-found
              :object-id id :object-path (impl/id->path id)}
             (select-keys (ex-data error) [:type :code :object-id :object-path])))
    (t/is (identical? missing (ex/instance? NoSuchKeyException error)))))

(t/deftest get-object-bytes-propagates-other-s3-failures
  (doseq [status [503 404]]
    (t/testing (str "HTTP " status " without NoSuchKey")
      (let [failure (-> (S3Exception/builder) (.statusCode status) (.build))
            backend (failing-s3-backend failure)
            error   (try
                      (impl/get-object-bytes backend {:id (uuid/random)})
                      (catch Exception cause cause))]
        (t/is (identical? failure (ex/instance? S3Exception error)))
        (t/is (nil? (ex-data error)))))))
