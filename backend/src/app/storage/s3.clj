;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.storage.s3
  "S3 Storage backend implementation."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.metrics :as mtx]
   [app.storage :as-alias sto]
   [app.storage.impl :as impl]
   [app.storage.s3.metrics :as s3m]
   [app.storage.tmp :as tmp]
   [app.worker :as-alias wrk]
   [clojure.java.io :as io]
   [datoteka.fs :as fs]
   [integrant.core :as ig]
   [promesa.core :as p]
   [promesa.exec :as px])
  (:import
   java.io.FilterInputStream
   java.io.InputStream
   java.net.URI
   java.nio.file.Path
   java.time.Duration
   java.util.Collection
   java.util.concurrent.atomic.AtomicLong
   java.util.Optional
   org.reactivestreams.Subscriber
   software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
   software.amazon.awssdk.core.async.AsyncRequestBody
   software.amazon.awssdk.core.async.AsyncResponseTransformer
   software.amazon.awssdk.core.async.BlockingInputStreamAsyncRequestBody
   software.amazon.awssdk.core.client.config.ClientAsyncConfiguration
   software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
   software.amazon.awssdk.core.ResponseBytes
   software.amazon.awssdk.core.ResponseInputStream
   software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient
   software.amazon.awssdk.http.nio.netty.SdkEventLoopGroup
   software.amazon.awssdk.metrics.MetricPublisher
   software.amazon.awssdk.regions.Region
   software.amazon.awssdk.services.s3.model.Delete
   software.amazon.awssdk.services.s3.model.DeleteObjectRequest
   software.amazon.awssdk.services.s3.model.DeleteObjectsRequest
   software.amazon.awssdk.services.s3.model.DeleteObjectsResponse
   software.amazon.awssdk.services.s3.model.GetObjectRequest
   software.amazon.awssdk.services.s3.model.GetObjectResponse
   software.amazon.awssdk.services.s3.model.HeadObjectRequest
   software.amazon.awssdk.services.s3.model.HeadObjectResponse
   software.amazon.awssdk.services.s3.model.NoSuchKeyException
   software.amazon.awssdk.services.s3.model.ObjectIdentifier
   software.amazon.awssdk.services.s3.model.PutObjectRequest
   software.amazon.awssdk.services.s3.model.S3Error
   software.amazon.awssdk.services.s3.model.S3Exception
   software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
   software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest
   software.amazon.awssdk.services.s3.presigner.S3Presigner
   software.amazon.awssdk.services.s3.S3AsyncClient
   software.amazon.awssdk.services.s3.S3AsyncClientBuilder
   software.amazon.awssdk.services.s3.S3Configuration))

(def ^:private max-retries
  "A maximum number of retries on internal operations"
  3)

(def ^:private max-concurrency
  "Maximum concurrent request to S3 service"
  128)

(def ^:private max-pending-connection-acquires
  20000)

(def default-timeout
  (ct/duration {:seconds 30}))

(declare put-object)
(declare get-object-bytes)
(declare get-object-data)
(declare get-object-url)
(declare del-object)
(declare del-object-in-bulk)
(declare head-object)
(declare probe-object)
(declare build-s3-client)
(declare build-s3-presigner)

;; (set! *warn-on-reflection* true)
;; (set! *unchecked-math* :warn-on-boxed)

;; --- BACKEND INIT

(def ^:private schema:config
  [:map {:title "s3-backend-config"}
   ::wrk/netty-io-executor
   [::region {:optional true} :keyword]
   [::bucket {:optional true} ::sm/text]
   [::prefix {:optional true} ::sm/text]
   [::endpoint {:optional true} ::sm/uri]
   [::mtx/metrics ::mtx/metrics]])

(defmethod ig/expand-key ::backend
  [k v]
  {k (merge {::region :eu-central-1} (d/without-nils v))})

(defmethod ig/assert-key ::backend
  [_ params]
  (assert (sm/check schema:config params)))

(defmethod ig/init-key ::backend
  [_ params]
  (when (and (contains? params ::region)
             (contains? params ::bucket))
    (let [client    (build-s3-client params)
          presigner (build-s3-presigner params)]
      (assoc params
             ::sto/type :s3
             ::counter (AtomicLong. 0)
             ::client @client
             ::presigner presigner
             ::close-fn #(.close ^java.lang.AutoCloseable client)))))

(defmethod ig/resolve-key ::backend
  [_ params]
  (dissoc params ::close-fn))

(defmethod ig/halt-key! ::backend
  [_ {:keys [::close-fn]}]
  (when (fn? close-fn)
    (close-fn)))

(def ^:private schema:backend
  [:map {:title "s3-backend"}
   ;; [::region :keyword]
   ;; [::bucket ::sm/text]
   [::client [:fn #(instance? S3AsyncClient %)]]
   [::presigner [:fn #(instance? S3Presigner %)]]
   [::prefix {:optional true} ::sm/text]
   #_[::sto/type [:= :s3]]])

(sm/register! ::backend schema:backend)

(def ^:private valid-backend?
  (sm/validator schema:backend))

;; --- API IMPL

(defmethod impl/put-object :s3
  [backend object content]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (p/await! (put-object backend object content)))

(defmethod impl/get-object-data :s3
  [backend object]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (loop [result (get-object-data backend object)
         retryn 0]

    (let [result (p/await result)]
      (if (ex/exception? result)
        (cond
          (ex/instance? NoSuchKeyException result)
          (ex/raise :type :not-found
                    :code :object-not-found
                    :hint "s3 object not found"
                    :object-id (:id object)
                    :object-path (impl/id->path (:id object))
                    :cause result)

          (and (ex/instance? java.nio.file.FileAlreadyExistsException result)
               (< retryn max-retries))
          (recur (get-object-data backend object)
                 (inc retryn))

          :else
          (throw result))

        result))))

(defmethod impl/get-object-bytes :s3
  [backend object]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (try
    (p/await! (get-object-bytes backend object))
    (catch Exception cause
      (if (ex/instance? NoSuchKeyException cause)
        (ex/raise :type :internal
                  :code ::impl/object-bytes-not-found
                  :hint "storage object bytes are missing"
                  :cause cause)
        (throw cause)))))

(defmethod impl/get-object-bytes-bounded :s3
  [{:keys [::client ::bucket ::prefix] :as backend} {:keys [id size]}]
  (assert (valid-backend? backend) "expected a valid backend instance")
  ;; Request no more than the registered size. Content-Range must attest
  ;; that those bytes are the whole object, not a prefix of a larger one.
  ;; Do not buffer the SDK response or drain a failed body.
  (let [request (.. (GetObjectRequest/builder)
                    (bucket bucket)
                    (key (str prefix (impl/id->path id)))
                    (range (str "bytes=0-" (dec size)))
                    (build))
        future  (.getObject ^S3AsyncClient client ^GetObjectRequest request
                            ^AsyncResponseTransformer (AsyncResponseTransformer/toBlockingInputStream))
        input   (try
                  (.get future)
                  (catch InterruptedException cause
                    (.cancel future true)
                    (throw cause)))]
    (try
      (let [^GetObjectResponse response (.response ^ResponseInputStream input)]
        (when (and (= size (.contentLength response))
                   (= (str "bytes 0-" (dec size) "/" size) (.contentRange response)))
          (let [data (.readNBytes ^ResponseInputStream input (int size))]
            (when (= (alength data) size)
              data))))
      (finally
        (.abort ^ResponseInputStream input)))))

(defmethod impl/get-object-url :s3
  [backend object options]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (get-object-url backend object options))

(defmethod impl/del-object :s3
  [backend object]
  (p/await! (del-object backend object)))

(defmethod impl/exists-object? :s3
  [backend object]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (loop [result (p/await (head-object backend object))
         retryn 0]
    (if (ex/exception? result)
      (cond
        ;; A missing key is a definitive answer, no need to retry.
        (ex/instance? NoSuchKeyException result)
        false

        ;; Any other error is considered transient and retried.
        (< retryn max-retries)
        (do
          (Thread/sleep (* 100 (inc retryn)))
          (recur (p/await (head-object backend object)) (inc retryn)))

        :else
        (throw result))
      true)))

(defmethod impl/readable-object? :s3
  [backend object]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (let [result (p/await (probe-object backend object))]
    (cond
      (ex/instance? NoSuchKeyException result)
      false

      ;; A range on an empty object returns 416. Confirm it with HEAD rather
      ;; than interpreting an arbitrary range error as proof of existence.
      (= 416 (some-> ^S3Exception (ex/instance? S3Exception result) .statusCode))
      (let [head (p/await (head-object backend object))]
        (if (instance? HeadObjectResponse head)
          true
          (if (ex/exception? head)
            (throw (or (ex/instance? S3Exception head) head))
            (throw (ex-info "indeterminate S3 head response" {})))))

      (ex/exception? result)
      (throw (or (ex/instance? S3Exception result) result))

      (instance? ResponseInputStream result)
      (do (.abort ^ResponseInputStream result) true)

      :else
      (throw (ex-info "indeterminate S3 probe response" {})))))

(defmethod impl/del-objects-in-bulk :s3
  [backend ids]
  (assert (valid-backend? backend) "expected a valid backend instance")
  (impl/check-interrupted)
  (let [key->id (into {} (map (fn [id]
                                [(str (::prefix backend) (impl/id->path id)) id]))
                      ids)
        result  (try
                  (p/await! (del-object-in-bulk backend ids))
                  (catch Exception cause
                    (impl/check-interrupted cause)
                    (l/err :hint "error on s3 bulk deletion"
                           :ids ids
                           :cause cause)
                    ::network-error))]
    (impl/check-interrupted)
    (cond
      (= ::network-error result) (set ids)
      (map? result)              (let [failed (into #{} (map #(get key->id (:key %))) (:errors result))]
                                   ;; An error for an unknown key does not confirm the requested deletes.
                                   (if (contains? failed nil) (set ids) failed))
      :else                      #{})))

;; --- HELPERS

(defn- lookup-region
  ^Region
  [region]
  (Region/of (name region)))

(defn- build-s3-client
  [{:keys [::region ::endpoint ::wrk/netty-io-executor ::mtx/metrics]}]

  ;; TODO: per-bucket S3 routing will introduce more physical targets;
  ;; until then the target label is always :default. Do not add more
  ;; target ids here until that plan lands.
  (let [creds-provider (DefaultCredentialsProvider/create)
        publisher      (s3m/wrap-publisher metrics :default)
        aconfig  (-> (ClientAsyncConfiguration/builder)
                     (.build))

        oconfig  (let [builder (ClientOverrideConfiguration/builder)]
                   (.addMetricPublisher ^software.amazon.awssdk.core.client.config.ClientOverrideConfiguration$Builder builder
                                        ^MetricPublisher publisher)
                   (.build ^software.amazon.awssdk.core.client.config.ClientOverrideConfiguration$Builder builder))

        sconfig  (-> (S3Configuration/builder)
                     (cond-> (some? endpoint) (.pathStyleAccessEnabled true))
                     (.build))

        hclient  (-> (NettyNioAsyncHttpClient/builder)
                     (.eventLoopGroup (SdkEventLoopGroup/create netty-io-executor))
                     (.connectionAcquisitionTimeout default-timeout)
                     (.connectionTimeout default-timeout)
                     (.readTimeout default-timeout)
                     (.writeTimeout default-timeout)
                     (.maxConcurrency (int max-concurrency))
                     (.maxPendingConnectionAcquires (int max-pending-connection-acquires))
                     (.build))

        client   (let [builder (S3AsyncClient/builder)
                       builder (.serviceConfiguration ^S3AsyncClientBuilder builder ^S3Configuration sconfig)
                       builder (.asyncConfiguration ^S3AsyncClientBuilder builder ^ClientAsyncConfiguration aconfig)
                       builder (.overrideConfiguration ^S3AsyncClientBuilder builder ^ClientOverrideConfiguration oconfig)
                       builder (.httpClient ^S3AsyncClientBuilder builder ^NettyNioAsyncHttpClient hclient)
                       builder (.region ^S3AsyncClientBuilder builder (lookup-region region))
                       builder (.credentialsProvider ^S3AsyncClientBuilder builder creds-provider)
                       builder (cond-> ^S3AsyncClientBuilder builder
                                 (some? endpoint)
                                 (.endpointOverride (URI. (str endpoint))))]
                   (.build ^S3AsyncClientBuilder builder))]

    (reify
      clojure.lang.IDeref
      (deref [_] client)

      java.lang.AutoCloseable
      (close [_]
        (.close ^NettyNioAsyncHttpClient hclient)
        (.close ^S3AsyncClient client)))))

(defn- build-s3-presigner
  [{:keys [::region ::endpoint]}]
  (let [creds-provider (DefaultCredentialsProvider/create)
        config (-> (S3Configuration/builder)
                   (cond-> (some? endpoint) (.pathStyleAccessEnabled true))
                   (.build))]

    (-> (S3Presigner/builder)
        (cond-> (some? endpoint) (.endpointOverride (URI. (str endpoint))))
        (.region (lookup-region region))
        (.serviceConfiguration ^S3Configuration config)
        (.credentialsProvider creds-provider)
        (.build))))

(defn- write-input-stream
  [delegate input]
  (try
    (.writeInputStream ^BlockingInputStreamAsyncRequestBody delegate
                       ^InputStream input)
    (catch Throwable cause
      (l/error :hint "encountered error while writing input stream to service"
               :cause cause))
    (finally
      (.close ^InputStream input))))

(defn- make-request-body
  [counter content]
  (let [size (impl/get-size content)]
    (reify
      AsyncRequestBody
      (contentLength [_]
        (Optional/of (long size)))

      (^void subscribe [_ ^Subscriber subscriber]
        (let [delegate (AsyncRequestBody/forBlockingInputStream (long size))
              input    (io/input-stream content)]

          (px/thread-call (partial write-input-stream delegate input)
                          {:name (str "penpot/storage/" (.getAndIncrement ^AtomicLong counter))})

          (.subscribe ^BlockingInputStreamAsyncRequestBody delegate
                      ^Subscriber subscriber))))))

(defn- put-object
  [{:keys [::client ::bucket ::prefix ::counter]} {:keys [id] :as object} content]
  (let [path    (dm/str prefix (impl/id->path id))
        mdata   (meta object)
        mtype   (:content-type mdata "application/octet-stream")
        rbody   (make-request-body counter content)
        request (.. (PutObjectRequest/builder)
                    (bucket bucket)
                    (contentType mtype)
                    (key path)
                    (build))]
    (->> (.putObject ^S3AsyncClient client
                     ^PutObjectRequest request
                     ^AsyncRequestBody rbody)
         (p/fmap (constantly object)))))

;; FIXME: research how to avoid reflection on close method
(defn- path->stream
  [path]
  (proxy [FilterInputStream] [(io/input-stream path)]
    (close []
      (ex/ignoring (fs/delete path))
      (proxy-super close))))

(defn- get-object-data
  [{:keys [::client ::bucket ::prefix]} {:keys [id size]}]
  (let [gor (.. (GetObjectRequest/builder)
                (bucket bucket)
                (key (str prefix (impl/id->path id)))
                (build))]

    ;; If the file size is greater than 2MiB then stream the content
    ;; to the filesystem and then read with buffered inputstream; if
    ;; not, read the contento into memory using bytearrays.
    (if (> ^long size (* 1024 1024 2))
      (let [path (tmp/temp-path :prefix "penpot.storage.s3." :min-age "6h")
            rxf  (AsyncResponseTransformer/toFile ^Path path)]
        (->> (.getObject ^S3AsyncClient client
                         ^GetObjectRequest gor
                         ^AsyncResponseTransformer rxf)
             (p/fmap (constantly path))
             (p/fmap path->stream)))

      (let [rxf (AsyncResponseTransformer/toBytes)]
        (->> (.getObject ^S3AsyncClient client
                         ^GetObjectRequest gor
                         ^AsyncResponseTransformer rxf)
             (p/fmap #(.asInputStream ^ResponseBytes %)))))))

(defn- head-object
  [{:keys [::client ::bucket ::prefix]} {:keys [id]}]
  (let [hor (.. (HeadObjectRequest/builder)
                (bucket bucket)
                (key (str prefix (impl/id->path id)))
                (build))]
    (.headObject ^S3AsyncClient client ^HeadObjectRequest hor)))

(defn- probe-object
  [{:keys [::client ::bucket ::prefix]} {:keys [id]}]
  (let [request (.. (GetObjectRequest/builder)
                    (bucket bucket)
                    (key (str prefix (impl/id->path id)))
                    (range "bytes=0-0")
                    (build))]
    (.getObject ^S3AsyncClient client ^GetObjectRequest request
                ^AsyncResponseTransformer (AsyncResponseTransformer/toBlockingInputStream))))

(defn- get-object-bytes
  [{:keys [::client ::bucket ::prefix]} {:keys [id]}]
  (let [gor (.. (GetObjectRequest/builder)
                (bucket bucket)
                (key (str prefix (impl/id->path id)))
                (build))
        rxf (AsyncResponseTransformer/toBytes)]
    (->> (.getObject ^S3AsyncClient client
                     ^GetObjectRequest gor
                     ^AsyncResponseTransformer rxf)
         (p/fmap #(.asByteArray ^ResponseBytes %)))))

(def default-max-age
  (ct/duration {:minutes 10}))

(defn- get-object-url
  [{:keys [::presigner ::bucket ::prefix]} {:keys [id]}
   {:keys [max-age content-disposition] :or {max-age default-max-age}}]
  (assert (ct/duration? max-age) "expected valid duration instance")

  ;; The content-disposition option is signed into the presigned url, so the
  ;; object store sets that header on the response the client fetches after
  ;; following the redirect. It is only set when asked for, so urls for
  ;; objects served inline stay byte identical to before.
  (let [gorb (.. (GetObjectRequest/builder)
                 (bucket bucket)
                 (key (dm/str prefix (impl/id->path id))))
        gorb (cond-> gorb
               (some? content-disposition)
               (.responseContentDisposition ^String content-disposition))
        gor  (.build gorb)
        gopr (.. (GetObjectPresignRequest/builder)
                 (signatureDuration ^Duration max-age)
                 (getObjectRequest ^GetObjectRequest gor)
                 (build))
        pgor (.presignGetObject ^S3Presigner presigner ^GetObjectPresignRequest gopr)]
    (u/uri (str (.url ^PresignedGetObjectRequest pgor)))))

(defn- del-object
  [{:keys [::bucket ::client ::prefix]} {:keys [id] :as obj}]
  (let [dor (.. (DeleteObjectRequest/builder)
                (bucket bucket)
                (key (dm/str prefix (impl/id->path id)))
                (build))]
    (->> (.deleteObject ^S3AsyncClient client ^DeleteObjectRequest dor)
         (p/fmap (constantly nil)))))

(defn- del-object-in-bulk
  [{:keys [::bucket ::client ::prefix]} ids]
  (let [oids (mapv (fn [id]
                     (.. (ObjectIdentifier/builder)
                         (key (str prefix (impl/id->path id)))
                         (build)))
                   ids)
        delc (.. (Delete/builder)
                 (objects ^Collection oids)
                 (build))
        dor  (.. (DeleteObjectsRequest/builder)
                 (bucket bucket)
                 (delete ^Delete delc)
                 (build))]
    (->> (.deleteObjects ^S3AsyncClient client ^DeleteObjectsRequest dor)
         (p/fmap (fn [^DeleteObjectsResponse dres]
                   (when (.hasErrors dres)
                     {:errors (mapv (fn [^S3Error e]
                                      {:key (.key e) :msg (.message e)})
                                    (.errors dres))}))))))
