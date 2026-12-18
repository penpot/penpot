;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.storage-s3-probe-integration-test
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.uuid :as uuid]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [app.storage.impl :as impl]
   [app.storage.s3 :as s3]
   [app.storage.tmp :as tmp]
   [app.tasks.export-binfile :as export]
   [app.worker.dispatcher :as dispatcher]
   [backend-tests.binfile-test :as bt]
   [backend-tests.helpers :as th]
   [backend-tests.tasks.binfile-jobs-integration-test :as job-test]
   [clojure.test :as t])
  (:import
   com.sun.net.httpserver.HttpHandler
   com.sun.net.httpserver.HttpServer
   java.net.InetSocketAddress
   java.net.URI
   software.amazon.awssdk.auth.credentials.AwsBasicCredentials
   software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
   software.amazon.awssdk.regions.Region
   software.amazon.awssdk.services.s3.model.NoSuchBucketException
   software.amazon.awssdk.services.s3.model.S3Exception
   software.amazon.awssdk.services.s3.presigner.S3Presigner
   software.amazon.awssdk.services.s3.S3AsyncClient
   software.amazon.awssdk.services.s3.S3AsyncClientBuilder
   software.amazon.awssdk.services.s3.S3Configuration))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- with-s3
  [respond f]
  (let [requests (atom [])
        server   (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (let [request {:method (.getRequestMethod exchange)
                                       :path (str (.getRequestURI exchange))
                                       :range (.getFirst (.getRequestHeaders exchange) "Range")}
                              _       (swap! requests conj request)
                              {:keys [status body content-range]} (respond request)
                              body    (if (bytes? body) body (.getBytes ^String (or body "") "UTF-8"))]
                          (.add (.getResponseHeaders exchange) "Content-Type" "application/xml")
                          (when content-range
                            (.add (.getResponseHeaders exchange) "Content-Range" content-range))
                          (if (= "HEAD" (:method request))
                            (.sendResponseHeaders exchange status -1)
                            (do (.sendResponseHeaders exchange status (long (count body)))
                                (with-open [out (.getResponseBody exchange)]
                                  (.write out body))))
                          (.close exchange)))))
    (.start server)
    (try
      (let [endpoint (URI/create (str "http://127.0.0.1:" (.getPort (.getAddress server))))
            creds    (StaticCredentialsProvider/create (AwsBasicCredentials/create "test" "test"))
            config   (-> (S3Configuration/builder) (.pathStyleAccessEnabled true) (.build))]
        (with-open [client (-> (S3AsyncClient/builder)
                               (.endpointOverride endpoint)
                               (.credentialsProvider creds)
                               (.region Region/US_EAST_1)
                               ((fn [^S3AsyncClientBuilder builder]
                                  (.serviceConfiguration builder ^S3Configuration config)))
                               (.build))
                    presigner (-> (S3Presigner/builder)
                                  (.endpointOverride endpoint)
                                  (.credentialsProvider creds)
                                  (.region Region/US_EAST_1)
                                  (.serviceConfiguration ^S3Configuration config)
                                  (.build))]
          (f {::sto/type :s3 ::s3/client client ::s3/presigner presigner
              ::s3/bucket "test-bucket"} requests)))
      (finally (.stop server 0)))))

(defn- error-response
  [status code]
  {:status status :body (if code (str "<Error><Code>" code "</Code><Message>test</Message></Error>") "")})

(defn- assert-probe-fails
  [response status]
  (with-s3 (constantly response)
    (fn [backend requests]
      (let [error (try (impl/readable-object? backend {:id (uuid/random)})
                       nil
                       (catch S3Exception e e))]
        (t/is (= status (some-> error .statusCode)))
        (t/is (seq @requests))
        (t/is (every? #(and (= "GET" (:method %)) (= "bytes=0-0" (:range %))) @requests))))))

(t/deftest missing-key-is-confirmed-by-sdk
  (with-s3 (constantly (error-response 404 "NoSuchKey"))
    (fn [backend requests]
      (t/is (false? (impl/readable-object? backend {:id (uuid/random)})))
      (t/is (= ["bytes=0-0"] (mapv :range @requests))))))

(t/deftest ambiguous-404-propagates
  (assert-probe-fails (error-response 404 nil) 404))

(t/deftest missing-bucket-propagates
  (with-s3 (constantly (error-response 404 "NoSuchBucket"))
    (fn [backend requests]
      (t/is (thrown? NoSuchBucketException (impl/readable-object? backend {:id (uuid/random)})))
      (t/is (= ["bytes=0-0"] (mapv :range @requests))))))

(t/deftest present-object-answers-range-request
  (with-s3 (constantly {:status 206 :body "x"})
    (fn [backend requests]
      (t/is (true? (impl/readable-object? backend {:id (uuid/random)})))
      (t/is (= ["bytes=0-0"] (mapv :range @requests))))))

(t/deftest bounded-object-download-requests-at-most-the-registered-bytes
  (with-s3 (constantly {:status 206 :body "data" :content-range "bytes 0-3/4"})
    (fn [backend requests]
      (let [bytes (impl/get-object-bytes-bounded backend {:id (uuid/next) :size 4})]
        (t/is (= [100 97 116 97] (vec bytes)))
        (t/is (= ["bytes=0-3"] (mapv :range @requests)))))))

(t/deftest bounded-object-download-rejects-a-prefix-of-a-larger-object
  (with-s3 (constantly {:status 206 :body "data" :content-range "bytes 0-3/8192"})
    (fn [backend requests]
      (t/is (nil? (impl/get-object-bytes-bounded backend {:id (uuid/next) :size 4})))
      (t/is (= ["bytes=0-3"] (mapv :range @requests))))))

(t/deftest bounded-object-download-rejects-a-server-that-ignores-range
  (with-s3 (constantly {:status 200 :body (.repeat "x" (* 1024 1024))})
    (fn [backend requests]
      (t/is (nil? (impl/get-object-bytes-bounded backend {:id (uuid/next) :size 4})))
      (t/is (= ["bytes=0-3"] (mapv :range @requests))))))

(t/deftest service-unavailable-propagates
  (assert-probe-fails (error-response 503 "ServiceUnavailable") 503))

(t/deftest empty-object-is-confirmed-by-head
  (with-s3 #(if (= "HEAD" (:method %)) {:status 200} (error-response 416 "InvalidRange"))
    (fn [backend requests]
      (t/is (true? (impl/readable-object? backend {:id (uuid/random)})))
      (t/is (= ["GET" "HEAD"] (mapv :method @requests)))
      (t/is (= "bytes=0-0" (:range (first @requests)))))))

(t/deftest failed-head-does-not-confirm-empty-object
  (with-s3 #(if (= "HEAD" (:method %)) (error-response 404 nil) (error-response 416 "InvalidRange"))
    (fn [backend requests]
      (t/is (thrown? S3Exception (impl/readable-object? backend {:id (uuid/random)})))
      (t/is (= ["GET" "HEAD"] (mapv :method @requests)))
      (t/is (= "bytes=0-0" (:range (first @requests)))))))

(defn- with-export
  [twin-response f]
  (let [profile (th/create-profile* 1)
        {:keys [file row storage]} (#'bt/prepare-file-with-media-object profile)
        source  (#'bt/put-image-object storage "file-object-thumbnail"
                                       "backend_tests/test_files/sample2.jpg")
        twin    (#'bt/put-image-object storage "file-media-object"
                                       "backend_tests/test_files/sample2.jpg")
        bytes   (sto/get-object-bytes storage source)
        path    (str "/test-bucket/" (impl/id->path (:id source)))]
    (th/db-update! :storage-object {:backend "s3"} {:id (:id source)})
    (th/db-update! :storage-object {:backend "s3"} {:id (:id twin)})
    (th/db-update! :file-media-object {:thumbnail-id (:id source)} {:id (:id row)})
    (with-s3 #(if (= path (:path %)) {:status 200 :body bytes} twin-response)
      (fn [backend requests]
        (let [cfg (-> th/*system*
                      (assoc-in [:app.storage/storage ::sto/backends :s3] backend)
                      (assoc ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :detach-libraries
                             ::profile-id (:id profile)))]
          (f cfg source twin bytes requests))))))

(t/deftest missing-twin-exports-source-bytes
  (with-export (error-response 404 "NoSuchKey")
    (fn [cfg source twin bytes requests]
      (let [output  (tmp/tempfile :suffix ".zip")
            _       (v3/export-files! (assoc cfg ::bfc/output output))
            entries (#'bt/read-zip-entries output)
            media   (->> entries
                         (keep (fn [[name data]]
                                 (when (#'bt/media-entry? name)
                                   (#'bt/read-json-entry data))))
                         first)
            alias   (:thumbnail-id media)
            result  (get entries (str "objects/" alias ".jpg"))
            probe   (first @requests)]
        (t/is (not= alias (str (:id source))))
        (t/is (not= alias (str (:id twin))))
        (t/is (= (seq bytes) (seq result)))
        (t/is (= (str "/test-bucket/" (impl/id->path (:id twin))) (:path probe)))
        (t/is (= "bytes=0-0" (:range probe)))))))

(defn- assert-export-fails
  [response status]
  (with-export response
    (fn [cfg _ twin _ requests]
      (let [error (try (v3/export-files! (assoc cfg ::bfc/output (tmp/tempfile :suffix ".zip")))
                       nil
                       (catch S3Exception e e))]
        (t/is (= status (some-> error .statusCode)))
        (t/is (seq @requests))
        (t/is (every? #(and (= (str "/test-bucket/" (impl/id->path (:id twin))) (:path %))
                            (= "GET" (:method %))
                            (= "bytes=0-0" (:range %)))
                      @requests))))))

(t/deftest ambiguous-404-fails-export
  (assert-export-fails (error-response 404 nil) 404))

(t/deftest missing-bucket-fails-export
  (assert-export-fails (error-response 404 "NoSuchBucket") 404))

(t/deftest service-unavailable-fails-export
  (assert-export-fails (error-response 503 "ServiceUnavailable") 503))

(t/deftest s3-failure-makes-export-job-fail-without-resource
  (with-export (error-response 503 "ServiceUnavailable")
    (fn [cfg _ twin _ requests]
      (let [profile    {:id (::profile-id cfg)}
            out        (#'job-test/create-export-binfile-job profile (::bfc/file-ids cfg))
            job-id     (get-in out [:result :id])
            count-before (count (th/db-exec! ["SELECT id FROM storage_object"]))
            runner     (#'job-test/runner-cfg "binfile")
            handler    (fn [context params] (export/execute-export cfg context params))
            runner     (assoc-in runner [::jobs/defs :export-binfile ::jobs/handler] handler)]
        (t/is (th/success? out))
        (dispatcher/run-batch (#'job-test/dispatcher-cfg))
        (#'job-test/run-one runner)
        (let [row (#'job-test/job-row job-id)]
          (t/is (= "failed" (:status row)))
          (t/is (nil? (:resource-id row)))
          (t/is (nil? (:result row)))
          (t/is (= count-before (count (th/db-exec! ["SELECT id FROM storage_object"])))))
        (t/is (seq @requests))
        (t/is (every? #(and (= (str "/test-bucket/" (impl/id->path (:id twin))) (:path %))
                            (= "GET" (:method %))
                            (= "bytes=0-0" (:range %)))
                      @requests))))))
