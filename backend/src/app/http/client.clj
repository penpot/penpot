;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.http.client
  "Http client abstraction layer.

   All outbound requests made through `req` and `req-with-redirects`
   are validated against the SSRF blocklist by default. Pass
   `:skip-ssrf-check? true` in the options map only when the target
   is a well-known, operator-configured endpoint that cannot be
   influenced by user input (e.g. internal telemetry, error webhooks).

   Normal requests use an Apache HttpClient 5 connection manager with a
   validating DNS resolver, so the resolved addresses checked by the SSRF
   policy are the same ones used by the connection. Requests marked with
   `:skip-ssrf-check? true` use a separate direct client."
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.util.ssrf :as ssrf]
   [cuerdas.core :as str]
   [integrant.core :as ig])
  (:import
   java.io.Closeable
   java.io.FilterInputStream
   java.io.InputStream
   java.net.http.HttpConnectTimeoutException
   java.net.http.HttpTimeoutException
   java.net.ProxySelector
   java.net.SocketTimeoutException
   java.net.URI
   java.nio.charset.Charset
   java.nio.charset.StandardCharsets
   java.time.Duration
   org.apache.hc.client5.http.classic.methods.HttpUriRequestBase
   org.apache.hc.client5.http.config.ConnectionConfig
   org.apache.hc.client5.http.config.RequestConfig
   org.apache.hc.client5.http.ConnectTimeoutException
   org.apache.hc.client5.http.DnsResolver
   org.apache.hc.client5.http.HttpRoute
   org.apache.hc.client5.http.impl.classic.CloseableHttpClient
   org.apache.hc.client5.http.impl.classic.CloseableHttpResponse
   org.apache.hc.client5.http.impl.classic.HttpClients
   org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
   org.apache.hc.client5.http.impl.routing.SystemDefaultRoutePlanner
   org.apache.hc.client5.http.protocol.HttpClientContext
   org.apache.hc.client5.http.routing.HttpRoutePlanner
   org.apache.hc.core5.http.ConnectionRequestTimeoutException
   org.apache.hc.core5.http.ContentType
   org.apache.hc.core5.http.Header
   org.apache.hc.core5.http.io.entity.ByteArrayEntity
   org.apache.hc.core5.http.io.entity.InputStreamEntity
   org.apache.hc.core5.io.CloseMode
   org.apache.hc.core5.util.Timeout))

(def default-max-redirects 5)
(def default-connect-timeout 30000)
(def default-request-timeout 30000)

(defrecord Client [validating direct]
  Closeable
  (close [_]
    (when validating
      (.close ^Closeable validating))
    (when direct
      (.close ^Closeable direct))))

(defn client?
  [o]
  (instance? Client o))

(sm/register!
 {:type ::client
  :pred client?})

(defn- validating-dns-resolver
  []
  (reify DnsResolver
    (resolve [_ hostname]
      (ssrf/resolve-allowed-addresses hostname))

    (resolveCanonicalHostname [_ hostname]
      hostname)))

(defn- reject-proxy-route-planner
  [^ProxySelector proxy-selector]
  (let [delegate (SystemDefaultRoutePlanner. proxy-selector)]
    (reify HttpRoutePlanner
      (determineRoute [_ host context]
        (let [route (.determineRoute ^SystemDefaultRoutePlanner delegate host context)]
          (when (.getProxyHost ^HttpRoute route)
            (ex/raise :type :validation
                      :code :ssrf-blocked-target
                      :hint "proxy routes are not allowed for SSRF-checked requests"))
          route)))))

(defn- build-http-client
  [dns-resolver]
  (let [connection-manager
        (-> (PoolingHttpClientConnectionManagerBuilder/create)
            (.useSystemProperties)
            (.setMaxConnTotal 200)
            (.setMaxConnPerRoute 100)
            (.setDefaultConnectionConfig
             (-> (ConnectionConfig/custom)
                 (.setConnectTimeout (Timeout/ofMilliseconds default-connect-timeout))
                 (.build)))
            (cond-> dns-resolver
              (.setDnsResolver ^DnsResolver dns-resolver))
            (.build))]

    (-> (HttpClients/custom)
        (.useSystemProperties)
        (.setConnectionManager connection-manager)
        (cond-> dns-resolver
          (.setRoutePlanner (reject-proxy-route-planner (ProxySelector/getDefault))))
        (.disableRedirectHandling)
        (.disableCookieManagement)
        (.disableContentCompression)
        (.disableAutomaticRetries)
        (.setDefaultRequestConfig
         (-> (RequestConfig/custom)
             (.setRedirectsEnabled false)
             (.setContentCompressionEnabled false)
             (.setProtocolUpgradeEnabled false)
             (.setResponseTimeout (Timeout/ofMilliseconds default-request-timeout))
             (.setConnectionRequestTimeout (Timeout/ofMilliseconds default-request-timeout))
             (.setConnectTimeout (Timeout/ofMilliseconds default-connect-timeout))
             (.build)))
        (.build))))

(defmethod ig/init-key ::client
  [_ _]
  (->Client (build-http-client (validating-dns-resolver))
            (build-http-client nil)))

(defmethod ig/halt-key! ::client
  [_ client]
  (when client
    (.close ^Closeable client)))

(defn- build-request
  [request]
  (let [{:keys [method uri headers body timeout]} request
        timeout-ms (cond
                     (nil? timeout) default-request-timeout
                     (instance? Duration timeout) (.toMillis ^Duration timeout)
                     (integer? timeout) (long timeout)
                     :else (throw (IllegalArgumentException.
                                   (str "invalid timeout: " timeout))))
        connect-ms (min default-connect-timeout timeout-ms)
        request    (HttpUriRequestBase. (str/upper (name (or method :get)))
                                        (URI/create (str uri)))
        config     (-> (RequestConfig/custom)
                       (.setRedirectsEnabled false)
                       (.setContentCompressionEnabled false)
                       (.setProtocolUpgradeEnabled false)
                       (.setResponseTimeout (Timeout/ofMilliseconds timeout-ms))
                       (.setConnectionRequestTimeout (Timeout/ofMilliseconds timeout-ms))
                       (.setConnectTimeout (Timeout/ofMilliseconds connect-ms))
                       (.build))]
    (.setConfig request config)
    (doseq [[header value] headers]
      (let [header (if (keyword? header) (name header) (str header))]
        (if (sequential? value)
          (doseq [item value]
            (.addHeader request header (str item)))
          (.addHeader request header (str value)))))
    (when (some? body)
      (let [^ContentType content-type nil
            entity (cond
                     (string? body)
                     (ByteArrayEntity. (.getBytes ^String body StandardCharsets/UTF_8)
                                       content-type)
                     (bytes? body)
                     (ByteArrayEntity. ^bytes body content-type)
                     (instance? InputStream body)
                     (InputStreamEntity. ^InputStream body -1 content-type)
                     :else
                     (throw (IllegalArgumentException.
                             "unsupported request body")))]
        (.setEntity request entity)))
    request))

(defn- translate-exception
  [cause]
  (letfn [(find-cause [pred]
            (loop [current cause]
              (when current
                (cond
                  (pred current) current
                  (identical? current (ex-cause current)) nil
                  :else (recur (ex-cause current))))))]
    (if-let [ssrf-error (find-cause
                         (fn [current]
                           (and (instance? clojure.lang.IExceptionInfo current)
                                (= :validation (:type (ex-data current)))
                                (= :ssrf-blocked-target (:code (ex-data current))))))]
      ssrf-error
      (if-let [timeout (find-cause #(instance? ConnectTimeoutException %))]
        (doto (HttpConnectTimeoutException. (.getMessage ^Throwable timeout))
          (.initCause timeout))
        (if-let [timeout (find-cause #(or (instance? ConnectionRequestTimeoutException %)
                                          (instance? SocketTimeoutException %)))]
          (doto (HttpTimeoutException. (.getMessage ^Throwable timeout))
            (.initCause timeout))
          cause)))))

(defn send!
  ([client req] (send! client req {}))
  ([client req {:keys [response-type skip-ssrf-check?]
                :or {response-type :string}}]
   (assert (client? client) "expected valid http client")
   (let [http-client   (if skip-ssrf-check? (:direct client) (:validating client))
         request       (build-request req)
         context       (HttpClientContext/create)
         response-type (or response-type :string)]
     (try
       (let [^CloseableHttpResponse response
             (.execute ^CloseableHttpClient http-client
                       ^HttpUriRequestBase request
                       ^HttpClientContext context)
             status  (.getCode response)
             headers (into {}
                           (map (fn [[k hs]]
                                  (let [values (mapv #(.getValue ^Header %) hs)]
                                    [k (if (= 1 (count values))
                                         (first values)
                                         values)])))
                           (group-by #(str/lower (.getName ^Header %))
                                     (seq (.getHeaders response))))]
         (if (= response-type :input-stream)
           (let [entity (.getEntity response)]
             (if entity
               (let [stream (try
                              (.getContent entity)
                              (catch Throwable cause
                                (.close response CloseMode/IMMEDIATE)
                                (throw (translate-exception cause))))
                     eof? (atom false)
                     closed? (atom false)]
                 {:status status
                  :headers headers
                  :body (proxy [FilterInputStream] [stream]
                          (read
                            ([]
                             (let [value (.read ^InputStream stream)]
                               (when (neg? value)
                                 (reset! eof? true))
                               value))
                            ([^bytes buffer]
                             (let [value (.read ^InputStream stream buffer)]
                               (when (neg? value)
                                 (reset! eof? true))
                               value))
                            ([^bytes buffer offset length]
                             (let [value (.read ^InputStream stream buffer (int offset) (int length))]
                               (when (neg? value)
                                 (reset! eof? true))
                               value)))
                          (close []
                            (when (compare-and-set! closed? false true)
                              (if @eof?
                                (try
                                  (.close ^InputStream stream)
                                  (finally
                                    (.close response)))
                                (.close response CloseMode/IMMEDIATE)))))
                  :version :http1.1})
               (do
                 (.close response)
                 {:status status
                  :headers headers
                  :body (InputStream/nullInputStream)
                  :version :http1.1})))
           (let [entity (.getEntity response)
                 stream (when entity
                          (try
                            (.getContent entity)
                            (catch Throwable cause
                              (.close response CloseMode/IMMEDIATE)
                              (throw (translate-exception cause)))))
                 completed? (atom false)]
             (try
               (let [body (case response-type
                            :string
                            (if stream
                              (let [content-type (get headers "content-type")
                                    charset (or (when (string? content-type)
                                                  (try
                                                    (.getCharset (ContentType/parse ^String content-type))
                                                    (catch Exception _ nil)))
                                                StandardCharsets/UTF_8)]
                                (String. ^bytes (.readAllBytes ^InputStream stream)
                                         ^Charset charset))
                              "")

                            :byte-array
                            (if stream
                              (.readAllBytes ^InputStream stream)
                              (byte-array 0))

                            (throw (IllegalArgumentException.
                                    (str "unsupported response type: " response-type))))]
                 (reset! completed? true)
                 {:status status
                  :headers headers
                  :body body
                  :version :http1.1})
               (finally
                 (if @completed?
                   (try
                     (when stream
                       (.close ^InputStream stream))
                     (finally
                       (.close response)))
                   (.close response CloseMode/IMMEDIATE)))))))
       (catch Throwable cause
         (throw (translate-exception cause)))))))

(defn- resolve-client
  [params]
  (cond
    (client? params)
    params

    (map? params)
    (resolve-client (::client params))

    :else
    (throw (UnsupportedOperationException. "invalid arguments"))))

(defn req
  "Issue a single HTTP request.  SSRF validation is applied to the
   target URI by default; pass `:skip-ssrf-check? true` in `options`
   to bypass it for known-safe, operator-configured endpoints."
  ([cfg-or-client request]
   (req cfg-or-client request {}))
  ([cfg-or-client request {:keys [skip-ssrf-check?] :as options}]
   (let [request (if skip-ssrf-check?
                   (update request :uri str)
                   (update request :uri ssrf/validate-uri))
         client  (resolve-client cfg-or-client)]
     (send! client request options))))

(defn- resolve-location
  "Resolve a Location header value against the original request URI.
   Handles:
     - Absolute URLs (http:// or https://) — returned as-is.
     - Protocol-relative URLs (//host/path) — inherit the scheme from base-uri.
     - Path-absolute and relative URLs — resolved against base-uri via URI.resolve."
  [^String base-uri ^String location]
  (cond
    (or (str/starts-with? location "http://")
        (str/starts-with? location "https://"))
    location

    (str/starts-with? location "//")
    (let [scheme (.getScheme (URI. base-uri))]
      (str scheme ":" location))

    :else
    (str (.resolve (URI. base-uri) (URI. location)))))

(defn- redirect-request
  "Build the next request for a 3xx redirect.
   Per RFC 7231 §6.4:
     - 303 always issues GET (body dropped).
     - 301/302 with non-GET/HEAD methods: downgrade to GET (body dropped).
     - 307/308 preserve the original method and body.
   The Location URI has already been resolved by the caller."
  [orig-request ^String next-uri status]
  (let [method (:method orig-request)]
    (if (or (= status 303)
            (and (contains? #{301 302} status)
                 (not (contains? #{:get :head} method))))
      ;; Downgrade to GET, drop body and content-type
      (-> orig-request
          (assoc :uri next-uri :method :get)
          (dissoc :body)
          (update :headers dissoc "content-type" "content-length"))
      ;; Preserve method/body (307, 308, or GET/HEAD 301/302)
      (assoc orig-request :uri next-uri))))

(defn req-with-redirects
  "Like `req`, but follows up to `max-redirects` HTTP 3xx redirects.
   SSRF validation is applied before every hop (initial request and
   each redirect target) unless `:skip-ssrf-check? true` is passed.
   Redirect semantics follow RFC 7231 §6.4: 301/302 POST is downgraded
   to GET; 303 always uses GET; 307/308 preserve the original method."
  ([cfg-or-client request]
   (req-with-redirects cfg-or-client request {}))
  ([cfg-or-client request {:keys [max-redirects skip-ssrf-check?]
                           :or   {max-redirects default-max-redirects}
                           :as opts}]
   (let [send-opts  (dissoc opts :max-redirects)
         uri-coerce (if skip-ssrf-check? str ssrf/validate-uri)]
     (letfn [(close-body [resp]
               (when-let [body (:body resp)]
                 (when (instance? Closeable body)
                   (.close ^Closeable body))))]
       (loop [current-req (update request :uri uri-coerce)
              hops        0]
         (let [client (resolve-client cfg-or-client)
               resp   (send! client current-req send-opts)
               status (:status resp)]
           (if (and (<= 300 status 399)
                    (< hops max-redirects))
             (if-let [location (get-in resp [:headers "location"])]
               (let [next-req (try
                                (-> current-req
                                    (redirect-request
                                     (resolve-location (str (:uri current-req)) location)
                                     status)
                                    (update :uri uri-coerce))
                                (catch Throwable cause
                                  (close-body resp)
                                  (throw cause)))]
                 (close-body resp)
                 (recur next-req (inc hops)))
               ;; No Location header on a 3xx — return the response as-is
               resp)
             resp)))))))
