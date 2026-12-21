;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.http-client-test
  (:require
   [app.http.client :as http]
   [clojure.test :as t]
   [java-http-clj.core :as jhttp]
   [mockery.core :refer [with-mocks]]))

(t/deftest send-injects-default-timeout-when-absent
  (with-mocks [mock {:target 'java-http-clj.core/send
                     :return {:status 200 :body ""}}]
    (let [client (jhttp/build-client {})]
      (http/send! client {:method :get :uri "https://example.com/"})
      (let [[req _opts] (:call-args @mock)]
        (t/is (= http/default-request-timeout (:timeout req)))))))

(t/deftest send-preserves-caller-supplied-timeout
  (with-mocks [mock {:target 'java-http-clj.core/send
                     :return {:status 200 :body ""}}]
    (let [client (jhttp/build-client {})]
      (http/send! client {:method :get
                          :uri "https://example.com/"
                          :timeout 5000})
      (let [[req _opts] (:call-args @mock)]
        (t/is (= 5000 (:timeout req)))))))

(t/deftest relative-redirect-preserves-encoded-path-and-query
  (let [requests (atom [])
        client   (jhttp/build-client {})]
    (with-redefs [http/send! (fn [_ request _]
                               (swap! requests conj (:uri request))
                               (if (= 1 (count @requests))
                                 {:status 302 :headers {"location" "../image%2Ffile.png?q=a%2Fb"}}
                                 {:status 200 :body "image"}))]
      (let [response (http/req-with-redirects client {:method :get
                                                      :uri "https://8.8.8.8/base/start"})]
        (t/is (= 200 (:status response)))
        (t/is (= "image" (:body response)))
        (t/is (= ["https://8.8.8.8/base/start"
                  "https://8.8.8.8/image%2Ffile.png?q=a%2Fb"]
                 @requests))))))

(t/deftest redirect-to-loopback-is-blocked-before-request
  (let [requests (atom [])
        client   (jhttp/build-client {})]
    (with-redefs [http/send! (fn [_ request _]
                               (swap! requests conj (:uri request))
                               {:status 302 :headers {"location" "http://127.0.0.1/image"}})]
      (let [error (try
                    (http/req-with-redirects client {:method :get
                                                     :uri "https://8.8.8.8/image"})
                    nil
                    (catch clojure.lang.ExceptionInfo e
                      e))]
        (t/is (= :validation (:type (ex-data error))))
        (t/is (= :ssrf-blocked-target (:code (ex-data error))))
        (t/is (= ["https://8.8.8.8/image"] @requests))))))
