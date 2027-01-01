;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.http-client-test
  (:require
   [app.config :as cf]
   [app.http.client :as http]
   [app.util.ssrf :as ssrf]
   [clojure.string :as str]
   [clojure.test :as t]
   [integrant.core :as ig])
  (:import
   com.sun.net.httpserver.HttpHandler
   com.sun.net.httpserver.HttpServer
   java.io.ByteArrayInputStream
   java.net.http.HttpConnectTimeoutException
   java.net.http.HttpTimeoutException
   java.net.InetAddress
   java.net.InetSocketAddress
   java.net.Proxy
   java.net.Proxy$Type
   java.net.ProxySelector
   java.net.SocketTimeoutException
   java.net.URI
   java.nio.charset.StandardCharsets
   java.time.Duration
   java.util.concurrent.Executors
   org.apache.hc.client5.http.classic.methods.HttpUriRequestBase
   org.apache.hc.client5.http.ConnectTimeoutException
   org.apache.hc.client5.http.DnsResolver
   org.apache.hc.core5.http.ConnectionRequestTimeoutException))

(defn- catch-error
  [thunk]
  (try
    (thunk)
    nil
    (catch Exception cause
      cause)))

(defn- mapped-ipv6-address
  "Build an IPv4-mapped IPv6 address (::ffff:a.b.c.d) like the ones returned by
   DNS AAAA resolution, without Java converting it to an Inet4Address."
  [a b c d]
  (let [bs (byte-array 16)]
    (aset-byte bs 10 (unchecked-byte 0xFF))
    (aset-byte bs 11 (unchecked-byte 0xFF))
    (aset-byte bs 12 (unchecked-byte a))
    (aset-byte bs 13 (unchecked-byte b))
    (aset-byte bs 14 (unchecked-byte c))
    (aset-byte bs 15 (unchecked-byte d))
    (java.net.Inet6Address/getByAddress nil bs -1)))

(defn- with-client
  [f]
  (let [client (ig/init-key ::http/client {})]
    (try
      (f client)
      (finally
        (ig/halt-key! ::http/client client)))))

(defn- with-allowed-hosts
  [hosts f]
  (let [original-get cf/get]
    (with-redefs [cf/get (fn [key & args]
                           (if (= key :ssrf-allowed-hosts)
                             hosts
                             (apply original-get key args)))]
      (f))))

(defn- with-server
  [handler f]
  (let [executor (Executors/newCachedThreadPool)
        server   (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.setExecutor server executor)
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (handler exchange))))
    (.start server)
    (try
      (f (str "http://127.0.0.1:" (.getPort (.getAddress server))))
      (finally
        (.stop server 0)
        (.shutdownNow executor)))))

(defn- fixed-proxy-selector
  [proxy-instance]
  (proxy [ProxySelector] []
    (select [_]
      (java.util.Collections/singletonList proxy-instance))
    (connectFailed [_ _ _]
      nil)))

(defn- with-proxy-selector
  [selector f]
  (let [original (ProxySelector/getDefault)]
    (try
      (ProxySelector/setDefault selector)
      (f)
      (finally
        (ProxySelector/setDefault original)))))

(defn- request-info
  [exchange]
  (let [headers (.getRequestHeaders exchange)]
    {:method (.getRequestMethod exchange)
     :uri (str (.getRequestURI exchange))
     :headers (reduce (fn [result ^java.util.Map$Entry entry]
                        (assoc result
                               (str/lower-case (.getKey entry))
                               (vec (.getValue entry))))
                      {}
                      (.entrySet headers))
     :remote-port (.getPort (.getRemoteAddress exchange))
     :body (String. (.readAllBytes (.getRequestBody exchange)) StandardCharsets/UTF_8)}))

(defn- respond
  [exchange {:keys [status headers body]}]
  (doseq [[name values] headers
          value (if (sequential? values) values [values])]
    (.add (.getResponseHeaders exchange) name value))
  (let [bytes  (cond
                 (nil? body) (byte-array 0)
                 (bytes? body) body
                 :else (.getBytes ^String body StandardCharsets/UTF_8))
        length (if (or (= "HEAD" (.getRequestMethod exchange))
                       (= 204 status))
                 -1
                 (alength bytes))]
    (.sendResponseHeaders exchange status length)
    (when-not (= -1 length)
      (with-open [output (.getResponseBody exchange)]
        (.write output bytes)))))

(defn- respond-partial
  [exchange {:keys [status headers partial total gate]}]
  (doseq [[name value] headers]
    (.add (.getResponseHeaders exchange) name value))
  (.sendResponseHeaders exchange status (long total))
  (let [output (.getResponseBody exchange)]
    (try
      (.write output (.getBytes ^String partial StandardCharsets/UTF_8))
      (.flush output)
      (deref gate 5000 nil)
      (catch java.io.IOException _ nil)
      (finally
        (try
          (.close output)
          (catch java.io.IOException _ nil))))))

(defn- capture-request
  [requests exchange]
  (swap! requests conj (request-info exchange)))

(t/deftest get-response-normalizes-headers-and-returns-body
  (let [requests (atom [])]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (respond exchange
                 {:status 200
                  :headers {"Content-Type" "text/plain; charset=UTF-8"
                            "X-Multi" ["one" "two"]}
                  :body "hola"}))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (with-client
              (fn [client]
                (let [response (http/req client
                                         {:method :get
                                          :uri (str base "/path")
                                          :headers {"X-Test" "yes"}})
                      request  (first @requests)]
                  (t/is (= 200 (:status response)))
                  (t/is (= :http1.1 (:version response)))
                  (t/is (= "hola" (:body response)))
                  (t/is (= "text/plain; charset=UTF-8"
                           (get-in response [:headers "content-type"])))
                  (t/is (= ["one" "two"]
                           (get-in response [:headers "x-multi"])))
                  (t/is (= "GET" (:method request)))
                  (t/is (= "yes" (first (get-in request [:headers "x-test"]))))
                  (t/is (not (contains? (:headers request) "accept-encoding")))
                  (t/is (not= "TLS/1.2" (first (get-in request [:headers "upgrade"]))))
                  (t/is (not (str/includes? (str (get-in request [:headers "connection"]))
                                            "Upgrade"))))))))))))

(t/deftest post-string-body-sends-content-type-once
  (let [requests (atom [])]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (respond exchange {:status 200 :headers {} :body ""}))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (with-client
              (fn [client]
                (let [response (http/req client
                                         {:method :post
                                          :uri (str base "/echo")
                                          :headers {"content-type" "application/json"
                                                    "x-test" "yes"}
                                          :body "{\"a\":1}"})
                      request  (first @requests)]
                  (t/is (= 200 (:status response)))
                  (t/is (= "POST" (:method request)))
                  (t/is (= "{\"a\":1}" (:body request)))
                  (t/is (= ["application/json"]
                           (get-in request [:headers "content-type"]))))))))))))

(t/deftest post-input-stream-body-is-streamed
  (let [requests (atom [])]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (respond exchange {:status 200 :headers {} :body ""}))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (with-client
              (fn [client]
                (let [body     "streamed-body"
                      response (http/req client
                                         {:method :post
                                          :uri (str base "/echo")
                                          :headers {"content-type" "text/plain"}
                                          :body (ByteArrayInputStream.
                                                 (.getBytes body StandardCharsets/UTF_8))})]
                  (t/is (= 200 (:status response)))
                  (t/is (= body (:body (first @requests)))))))))))))

(t/deftest head-request-does-not-read-a-body
  (with-server
    (fn [exchange]
      (respond exchange {:status 200 :headers {"X-Head" "yes"} :body nil}))
    (fn [base]
      (with-allowed-hosts
        #{"127.0.0.1"}
        (fn []
          (with-client
            (fn [client]
              (let [response (http/req client {:method :head :uri (str base "/head")})]
                (t/is (= 200 (:status response)))
                (t/is (= "" (:body response)))
                (t/is (= "yes" (get-in response [:headers "x-head"])))))))))))

(t/deftest input-stream-response-is-reusable-after-close
  (let [requests (atom [])]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (respond exchange {:status 200 :headers {} :body "streamed"}))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (with-client
              (fn [client]
                (dotimes [_ 2]
                  (let [response (http/req client
                                           {:method :get
                                            :uri (str base "/stream")}
                                           {:response-type :input-stream})]
                    (try
                      (t/is (= "streamed"
                               (with-open [body (:body response)]
                                 (String. (.readAllBytes body) StandardCharsets/UTF_8))))
                      (finally
                        (when (instance? java.io.Closeable (:body response))
                          (.close ^java.io.Closeable (:body response)))))))
                (t/is (= 2 (count @requests)))
                (t/is (= (:remote-port (first @requests))
                         (:remote-port (second @requests))))))))))))

(t/deftest closing-input-stream-before-eof-does-not-drain
  (let [gate      (promise)
        requests  (atom [])
        call-count (atom 0)]
    (with-server
      (fn [exchange]
        (let [call (swap! call-count inc)]
          (capture-request requests exchange)
          (if (= call 1)
            (respond-partial exchange {:status 200
                                       :headers {}
                                       :partial "head"
                                       :total 1024
                                       :gate gate})
            (respond exchange {:status 200 :headers {} :body "after"}))))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (with-client
              (fn [client]
                (let [response (http/req client
                                         {:method :get
                                          :uri (str base "/partial")}
                                         {:response-type :input-stream})
                      body (:body response)
                      prefix (byte-array 4)
                      read-count (.read ^java.io.InputStream body prefix)
                      close-future (future (.close ^java.io.Closeable body))]
                  (try
                    (t/is (= 4 read-count))
                    (t/is (= "head" (String. prefix StandardCharsets/UTF_8)))
                    (t/is (not= ::timeout (deref close-future 1000 ::timeout)))
                    (.close ^java.io.Closeable body)
                    (deliver gate true)
                    (let [second-response (http/req client
                                                    {:method :get
                                                     :uri (str base "/after")})]
                      (t/is (= 200 (:status second-response)))
                      (t/is (= 2 (count @requests)))
                      (t/is (not= (:remote-port (first @requests))
                                  (:remote-port (second @requests)))))
                    (finally
                      (deliver gate true)
                      (try
                        (deref close-future 2000 nil)
                        (catch Exception _ nil)))))))))))))

(t/deftest redirect-with-pending-body-does-not-drain
  (let [gate  (promise)
        paths (atom [])]
    (with-server
      (fn [exchange]
        (swap! paths conj (str (.getRequestURI exchange)))
        (if (= "/start" (str (.getRequestURI exchange)))
          (respond-partial exchange {:status 302
                                     :headers {"Location" "/final"}
                                     :partial "part"
                                     :total 1024
                                     :gate gate})
          (respond exchange {:status 200 :headers {} :body "final"})))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (with-client
              (fn [client]
                (let [result (future
                               (http/req-with-redirects
                                client
                                {:method :get
                                 :uri (str base "/start")}
                                {:response-type :input-stream
                                 :max-redirects 2}))
                      response (try
                                 (deref result 2000 ::timeout)
                                 (finally
                                   (deliver gate true)))]
                  (try
                    (t/is (not= ::timeout response))
                    (when (map? response)
                      (t/is (= 200 (:status response)))
                      (t/is (= "final"
                               (with-open [body (:body response)]
                                 (String. (.readAllBytes ^java.io.InputStream body)
                                          StandardCharsets/UTF_8)))))
                    (t/is (= ["/start" "/final"] @paths))
                    (finally
                      (deliver gate true)
                      (try
                        (deref result 2000 nil)
                        (catch Exception _ nil)))))))))))))

(t/deftest string-read-error-closes-without-draining
  (let [gate       (promise)
        requests   (atom [])
        call-count (atom 0)]
    (with-server
      (fn [exchange]
        (let [call (swap! call-count inc)]
          (capture-request requests exchange)
          (if (= call 1)
            (respond-partial exchange {:status 200
                                       :headers {"Content-Type" "text/plain; charset=UTF-8"}
                                       :partial "head"
                                       :total 1024
                                       :gate gate})
            (respond exchange {:status 200 :headers {} :body "next"}))))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (with-client
              (fn [client]
                (let [result (future
                               (catch-error
                                #(http/req client
                                           {:method :get
                                            :uri (str base "/partial")
                                            :timeout 100})))
                      error  (try
                               (deref result 2000 ::timeout)
                               (finally
                                 (deliver gate true)))]
                  (try
                    (t/is (instance? HttpTimeoutException error))
                    (let [response (http/req client
                                             {:method :get
                                              :uri (str base "/next")})]
                      (t/is (= 200 (:status response)))
                      (t/is (= "next" (:body response)))
                      (t/is (= 2 (count @requests)))
                      (t/is (not= (:remote-port (first @requests))
                                  (:remote-port (second @requests)))))
                    (finally
                      (deliver gate true)
                      (try
                        (deref result 2000 nil)
                        (catch Exception _ nil)))))))))))))

(t/deftest byte-array-read-error-closes-without-draining
  (let [gate       (promise)
        requests   (atom [])
        call-count (atom 0)]
    (with-server
      (fn [exchange]
        (let [call (swap! call-count inc)]
          (capture-request requests exchange)
          (if (= call 1)
            (respond-partial exchange {:status 200
                                       :headers {}
                                       :partial "head"
                                       :total 1024
                                       :gate gate})
            (respond exchange {:status 200 :headers {} :body "next"}))))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (with-client
              (fn [client]
                (let [result (future
                               (catch-error
                                #(http/req client
                                           {:method :get
                                            :uri (str base "/partial")
                                            :timeout 100}
                                           {:response-type :byte-array})))
                      error  (try
                               (deref result 2000 ::timeout)
                               (finally
                                 (deliver gate true)))]
                  (try
                    (t/is (instance? HttpTimeoutException error))
                    (let [response (http/req client
                                             {:method :get
                                              :uri (str base "/next")})]
                      (t/is (= 200 (:status response)))
                      (t/is (= "next" (:body response)))
                      (t/is (= 2 (count @requests)))
                      (t/is (not= (:remote-port (first @requests))
                                  (:remote-port (second @requests)))))
                    (finally
                      (deliver gate true)
                      (try
                        (deref result 2000 nil)
                        (catch Exception _ nil)))))))))))))

(t/deftest empty-responses-return-empty-values-per-response-type
  (with-server
    (fn [exchange]
      (respond exchange {:status 204 :headers {} :body nil}))
    (fn [base]
      (with-allowed-hosts
        #{"127.0.0.1"}
        (fn []
          (with-client
            (fn [client]
              (let [string-response (http/req client {:method :get :uri (str base "/empty")})
                    stream-response (http/req client {:method :get :uri (str base "/empty")}
                                              {:response-type :input-stream})
                    bytes-response  (http/req client {:method :get :uri (str base "/empty")}
                                              {:response-type :byte-array})]
                (t/is (= 204 (:status string-response)))
                (t/is (= "" (:body string-response)))
                (t/is (= -1 (.read ^java.io.InputStream (:body stream-response))))
                (.close ^java.io.Closeable (:body stream-response))
                (t/is (= 0 (alength ^bytes (:body bytes-response))))))))))))

(t/deftest build-request-applies-defaults-and-caller-timeout
  (let [default-request (#'http/build-request {:method :get :uri "http://example.com/"})
        default-config  (.getConfig ^HttpUriRequestBase default-request)
        short-request   (#'http/build-request {:method :get
                                               :uri "http://example.com/"
                                               :timeout (Duration/ofMillis 1000)})
        short-config    (.getConfig ^HttpUriRequestBase short-request)
        long-request    (#'http/build-request {:method :get
                                               :uri "http://example.com/"
                                               :timeout 60000})
        long-config     (.getConfig ^HttpUriRequestBase long-request)
        nil-request     (#'http/build-request {:method :get
                                               :uri "http://example.com/"
                                               :timeout nil})
        nil-config      (.getConfig ^HttpUriRequestBase nil-request)]
    (t/is (= 30000 (.toMilliseconds (.getResponseTimeout default-config))))
    (t/is (= 30000 (.toMilliseconds (.getConnectionRequestTimeout default-config))))
    (t/is (= 30000 (.toMilliseconds (.getConnectTimeout default-config))))
    (t/is (false? (.isRedirectsEnabled default-config)))
    (t/is (false? (.isContentCompressionEnabled default-config)))
    (t/is (false? (.isProtocolUpgradeEnabled default-config)))
    (t/is (= 1000 (.toMilliseconds (.getResponseTimeout short-config))))
    (t/is (= 1000 (.toMilliseconds (.getConnectionRequestTimeout short-config))))
    (t/is (= 1000 (.toMilliseconds (.getConnectTimeout short-config))))
    (t/is (= 60000 (.toMilliseconds (.getResponseTimeout long-config))))
    (t/is (= 30000 (.toMilliseconds (.getConnectTimeout long-config))))
    (t/is (= 30000 (.toMilliseconds (.getResponseTimeout nil-config))))))

(t/deftest translate-exception-maps-apache-timeouts
  (let [connect  (ConnectTimeoutException. "connect timed out")
        read     (SocketTimeoutException. "read timed out")
        pooled   (ConnectionRequestTimeoutException. "pool timed out")
        other    (java.io.IOException. "other")
        mapped-c (#'http/translate-exception connect)
        mapped-r (#'http/translate-exception read)
        mapped-p (#'http/translate-exception pooled)
        mapped-o (#'http/translate-exception other)]
    (t/is (instance? HttpConnectTimeoutException mapped-c))
    (t/is (identical? connect (ex-cause mapped-c)))
    (t/is (instance? HttpTimeoutException mapped-r))
    (t/is (identical? read (ex-cause mapped-r)))
    (t/is (instance? HttpTimeoutException mapped-p))
    (t/is (identical? pooled (ex-cause mapped-p)))
    (t/is (identical? other mapped-o))))

(t/deftest slow-server-response-maps-to-http-timeout-exception
  (let [gate (promise)]
    (with-server
      (fn [exchange]
        (deref gate 5000 nil)
        (respond exchange {:status 200 :headers {} :body ""}))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (with-client
              (fn [client]
                (try
                  (let [error (catch-error
                               #(http/req client
                                          {:method :get
                                           :uri (str base "/slow")
                                           :timeout 100}))]
                    (t/is (instance? HttpTimeoutException error)))
                  (finally
                    (deliver gate true)))))))))))

(t/deftest relative-redirect-preserves-encoded-path-and-query
  (with-client
    (fn [client]
      (let [requests (atom [])]
        (with-redefs [http/send! (fn [_ request _]
                                   (swap! requests conj (:uri request))
                                   (if (= 1 (count @requests))
                                     {:status 302 :headers {"location" "../image%2Ffile.png?q=a%2Fb"}}
                                     {:status 200 :body "image"}))]
          (let [response (http/req-with-redirects client
                                                  {:method :get
                                                   :uri "https://8.8.8.8/base/start"})]
            (t/is (= 200 (:status response)))
            (t/is (= "image" (:body response)))
            (t/is (= ["https://8.8.8.8/base/start"
                      "https://8.8.8.8/image%2Ffile.png?q=a%2Fb"]
                     @requests))))))))

(t/deftest redirect-to-loopback-is-blocked-before-request
  (with-client
    (fn [client]
      (let [requests (atom [])]
        (with-redefs [http/send! (fn [_ request _]
                                   (swap! requests conj (:uri request))
                                   {:status 302 :headers {"location" "http://127.0.0.1/image"}})]
          (let [error (catch-error
                       #(http/req-with-redirects client
                                                 {:method :get
                                                  :uri "https://8.8.8.8/image"}))]
            (t/is (= :validation (:type (ex-data error))))
            (t/is (= :ssrf-blocked-target (:code (ex-data error))))
            (t/is (= ["https://8.8.8.8/image"] @requests))))))))

(t/deftest redirect-with-skip-ssrf-check-uses-direct-client
  (let [paths (atom [])]
    (with-server
      (fn [exchange]
        (swap! paths conj (str (.getRequestURI exchange)))
        (if (= "/start" (str (.getRequestURI exchange)))
          (respond exchange {:status 302
                             :headers {"Location" "/final"}
                             :body ""})
          (respond exchange {:status 200 :headers {} :body "final"})))
      (fn [base]
        (with-client
          (fn [client]
            (let [response (http/req-with-redirects
                            client
                            {:method :get :uri (str base "/start")}
                            {:max-redirects 3 :skip-ssrf-check? true})]
              (t/is (= 200 (:status response)))
              (t/is (= "final" (:body response)))
              (t/is (= ["/start" "/final"] @paths)))))))))

(t/deftest redirect-to-rebinding-host-is-blocked-at-connection
  (let [requests (atom [])
        calls    (atom 0)
        original ssrf/resolve-host]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (let [port (.getPort (.getLocalAddress exchange))]
          (respond exchange {:status 302
                             :headers {"Location" (str "http://rebind.invalid:" port "/final")}
                             :body ""})))
      (fn [base]
        (with-allowed-hosts
          #{"127.0.0.1"}
          (fn []
            (let [port (.getPort (URI/create base))]
              (with-redefs [ssrf/resolve-host
                            (fn [hostname]
                              (if (= hostname "rebind.invalid")
                                (let [call (swap! calls inc)]
                                  (into-array InetAddress
                                              [(InetAddress/getByName
                                                (if (= call 1) "8.8.8.8" "127.0.0.1"))]))
                                (original hostname)))]
                (with-client
                  (fn [client]
                    (let [error (catch-error
                                 #(http/req-with-redirects
                                   client
                                   {:method :get
                                    :uri (str base "/start")}
                                   {:max-redirects 3}))]
                      (t/is (= :ssrf-blocked-target (:code (ex-data error))))
                      (t/is (= 2 @calls))
                      (t/is (= ["/start"] (mapv :uri @requests)))
                      (t/is (pos-int? port)))))))))))))

(t/deftest dns-rebinding-is-blocked-before-connect
  (let [requests (atom [])
        calls    (atom 0)
        original ssrf/resolve-host]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (respond exchange {:status 200 :headers {} :body "secret"}))
      (fn [base]
        (let [port (.getPort (URI/create base))]
          (with-redefs [ssrf/resolve-host
                        (fn [hostname]
                          (if (= hostname "rebind.invalid")
                            (let [call (swap! calls inc)]
                              (into-array InetAddress
                                          [(InetAddress/getByName
                                            (if (= call 1) "8.8.8.8" "127.0.0.1"))]))
                            (original hostname)))]
            (with-client
              (fn [client]
                (let [error (catch-error
                             #(http/req client
                                        {:method :get
                                         :uri (str "http://rebind.invalid:" port "/secret")}))]
                  (t/is (= :validation (:type (ex-data error))))
                  (t/is (= :ssrf-blocked-target (:code (ex-data error))))
                  (t/is (= 2 @calls))
                  (t/is (empty? @requests)))))))))))

(t/deftest skip-ssrf-check-uses-direct-client
  (let [requests (atom [])
        resolver-calls (atom 0)]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (respond exchange {:status 200 :headers {} :body "ok"}))
      (fn [base]
        (with-client
          (fn [client]
            (let [blocked (catch-error #(http/req client {:method :get :uri (str base "/direct")}))]
              (t/is (= :ssrf-blocked-target (:code (ex-data blocked)))))
            (with-redefs [ssrf/resolve-allowed-addresses
                          (fn [_]
                            (swap! resolver-calls inc)
                            (throw (ex-info "unexpected resolver call" {})))]
              (let [response (http/req client
                                       {:method :get :uri (str base "/direct")}
                                       {:skip-ssrf-check? true})]
                (t/is (= 200 (:status response)))
                (t/is (= "ok" (:body response)))
                (t/is (= 0 @resolver-calls))
                (t/is (= 1 (count @requests)))))))))))

(t/deftest validating-client-rejects-proxy-route-for-http
  (let [proxy (Proxy. Proxy$Type/HTTP (InetSocketAddress. "127.0.0.1" 8888))]
    (with-proxy-selector
      (fixed-proxy-selector proxy)
      (fn []
        (with-allowed-hosts
          #{"public.example"}
          (fn []
            (with-client
              (fn [client]
                (let [error (catch-error
                             #(http/req client
                                        {:method :get
                                         :uri "http://public.example/"
                                         :timeout 1000}))]
                  (t/is (= :validation (:type (ex-data error))))
                  (t/is (= :ssrf-blocked-target (:code (ex-data error))))
                  (t/is (= "proxy routes are not allowed for SSRF-checked requests"
                           (:hint (ex-data error)))))))))))))

(t/deftest validating-client-rejects-proxy-route-for-https
  (let [proxy (Proxy. Proxy$Type/HTTP (InetSocketAddress. "127.0.0.1" 8888))]
    (with-proxy-selector
      (fixed-proxy-selector proxy)
      (fn []
        (with-allowed-hosts
          #{"public.example"}
          (fn []
            (with-client
              (fn [client]
                (let [error (catch-error
                             #(http/req client
                                        {:method :get
                                         :uri "https://public.example/"
                                         :timeout 1000}))]
                  (t/is (= :validation (:type (ex-data error))))
                  (t/is (= :ssrf-blocked-target (:code (ex-data error))))
                  (t/is (= "proxy routes are not allowed for SSRF-checked requests"
                           (:hint (ex-data error)))))))))))))

(t/deftest validating-client-allows-no-proxy-route
  (with-server
    (fn [exchange]
      (respond exchange {:status 200 :headers {} :body "ok"}))
    (fn [base]
      (with-proxy-selector
        (fixed-proxy-selector Proxy/NO_PROXY)
        (fn []
          (with-allowed-hosts
            #{"127.0.0.1"}
            (fn []
              (with-client
                (fn [client]
                  (let [response (http/req client
                                           {:method :get
                                            :uri (str base "/no-proxy")})]
                    (t/is (= 200 (:status response)))
                    (t/is (= "ok" (:body response)))))))))))))

(t/deftest direct-client-keeps-system-proxy
  (let [requests (atom [])]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (respond exchange {:status 200 :headers {} :body "proxy-ok"}))
      (fn [base]
        (let [port  (.getPort (URI/create base))
              proxy (Proxy. Proxy$Type/HTTP (InetSocketAddress. "127.0.0.1" port))]
          (with-proxy-selector
            (fixed-proxy-selector proxy)
            (fn []
              (with-client
                (fn [client]
                  (let [response (http/req client
                                           {:method :get
                                            :uri "http://public.example/"}
                                           {:skip-ssrf-check? true})]
                    (t/is (= 200 (:status response)))
                    (t/is (= "proxy-ok" (:body response)))
                    (t/is (= 1 (count @requests)))))))))))))

(t/deftest direct-send-rejects-blocked-ip-literals
  (let [requests (atom [])]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (respond exchange {:status 200 :headers {} :body "hidden"}))
      (fn [base]
        (let [port (.getPort (URI/create base))]
          (with-client
            (fn [client]
              (let [v4-error (catch-error #(http/send! client {:method :get :uri (str base "/")}))
                    v6-error (catch-error #(http/send! client {:method :get :uri (str "http://[::1]:" port "/")}))]
                (t/is (= :ssrf-blocked-target (:code (ex-data v4-error))))
                (t/is (= :ssrf-blocked-target (:code (ex-data v6-error))))
                (t/is (empty? @requests))))))))))

(t/deftest validating-dns-resolver-rejects-mapped-ipv4-address
  (let [addresses (into-array InetAddress [(mapped-ipv6-address 10 99 91 5)])]
    (with-redefs [ssrf/resolve-host (constantly addresses)]
      (let [resolver (#'http/validating-dns-resolver)
            error    (catch-error #(.resolve ^DnsResolver resolver "mapped.example"))]
        (t/is (= :ssrf-blocked-target (:code (ex-data error))))))))

(t/deftest ipv4-mapped-dns-resolution-is-blocked-before-connect
  (let [requests  (atom [])
        addresses (into-array InetAddress [(mapped-ipv6-address 10 99 91 5)])]
    (with-server
      (fn [exchange]
        (capture-request requests exchange)
        (respond exchange {:status 200 :headers {} :body "secret"}))
      (fn [base]
        (let [port (.getPort (URI/create base))]
          (with-redefs [ssrf/resolve-host (constantly addresses)]
            (with-client
              (fn [client]
                (let [error (catch-error
                             #(http/send! client
                                          {:method :get
                                           :uri (str "http://mapped.invalid:" port "/secret")
                                           :timeout 100}))]
                  (t/is (= :validation (:type (ex-data error))))
                  (t/is (= :ssrf-blocked-target (:code (ex-data error))))
                  (t/is (empty? @requests)))))))))))

(t/deftest validating-dns-resolver-delegates-once-and-returns-array
  (let [addresses (into-array InetAddress [(InetAddress/getByName "93.184.216.34")])
        calls     (atom 0)]
    (with-redefs [ssrf/resolve-host
                  (fn [_]
                    (swap! calls inc)
                    addresses)]
      (let [resolver (#'http/validating-dns-resolver)]
        (t/is (identical? addresses (.resolve ^DnsResolver resolver "public.example")))
        (t/is (= 1 @calls))
        (t/is (= "public.example"
                 (.resolveCanonicalHostname ^DnsResolver resolver "public.example")))
        (t/is (= 1 @calls))))))

(t/deftest validating-dns-resolver-rejects-blocked-address
  (let [addresses (into-array InetAddress [(InetAddress/getByName "127.0.0.1")])]
    (with-redefs [ssrf/resolve-host (constantly addresses)]
      (let [resolver (#'http/validating-dns-resolver)
            error    (catch-error #(.resolve ^DnsResolver resolver "private.example"))]
        (t/is (= :ssrf-blocked-target (:code (ex-data error))))))))

(t/deftest validating-dns-resolver-rejects-unresolved-host
  (with-redefs [ssrf/resolve-host (constantly nil)]
    (let [resolver (#'http/validating-dns-resolver)
          error    (catch-error #(.resolve ^DnsResolver resolver "missing.example"))]
      (t/is (= :ssrf-blocked-target (:code (ex-data error)))))))
