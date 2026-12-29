;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.repo-test
  (:require
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.main.repo :as repo]
   [app.util.http :as http]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as a]
   [frontend-tests.helpers.http :as h]
   [frontend-tests.helpers.mock :as mock]))

(def ^:private file-id (uuid/custom 10 10))
(def ^:private fragment-id (uuid/custom 20 20))

(defn- ^:async read-command-response
  [command params make-response]
  (let [values   (atom [])
        failure  (atom nil)
        attempts (atom 0)]
    (await
     (mock/with-mocks*
       {http/fetch (mock/stub
                    (fn [_]
                      (let [attempt (swap! attempts inc)]
                        (->> (rx/of (make-response attempt))
                             (rx/observe-on :async)))))
        rx/timer   (mock/stub (fn [_] (rx/of 0)))}
       (await (a/observe (repo/cmd! command params)
                         :on-next #(swap! values conj %)
                         :on-error #(reset! failure %)))))
    {:values @values :failure @failure :attempts @attempts}))

(defn- ^:async assert-invalid-file-response
  [make-response diagnostic]
  (let [{:keys [values failure attempts]} (await (read-command-response :get-file {:id file-id} make-response))]
    (t/is (empty? values))
    (t/is (= 1 attempts))
    (t/is (= (merge {:type :internal
                     :code :invalid-get-file-response
                     :hint "invalid get-file response"
                     :command :get-file}
                    diagnostic)
             (ex-data failure)))
    (t/is (nil? (ex-cause failure)))
    (t/is (= "invalid get-file response" (ex-message failure)))))

(t/deftest ^:async get-file-rejects-empty-transit-response
  (await (assert-invalid-file-response
          (fn [_] (js/Response. "" #js {:headers #js {"content-type" "application/transit+json"}}))
          {:status 200 :content-type :transit :reason :empty-body :body-length 0})))

(t/deftest ^:async get-file-rejects-html-without-leaking-the-body-or-headers
  (let [body "<html>private response body</html>"]
    (await (assert-invalid-file-response
            (fn [_]
              (js/Response. body #js {:headers #js {"content-type" "text/html; charset=utf-8"
                                                    "x-secret" "private header"}}))
            {:status 200 :content-type :html :reason :invalid-envelope :body-length (count body)}))))

(t/deftest ^:async get-file-rejects-malformed-transit-without-leaking-the-parser-error
  (let [body "[private malformed transit"]
    (await (assert-invalid-file-response
            (fn [_] (js/Response. body #js {:headers #js {"content-type" "application/transit+json"}}))
            {:status 200 :content-type :transit :reason :decode-failed :body-length (count body)}))))

(t/deftest ^:async get-file-rejects-a-map-without-file-data
  (let [body (transit/encode-str {:id file-id} {:type :json-verbose})]
    (await (assert-invalid-file-response
            (fn [_] (h/make-transit-response {:id file-id}))
            {:status 200 :content-type :transit :reason :invalid-envelope :body-length (count body)}))))

(t/deftest ^:async get-file-rejects-non-map-file-data
  (let [file {:id file-id :data "not a map"}
        body (transit/encode-str file {:type :json-verbose})]
    (await (assert-invalid-file-response
            (fn [_] (h/make-transit-response file))
            {:status 200 :content-type :transit :reason :invalid-envelope :body-length (count body)}))))

(t/deftest ^:async get-file-rejects-a-different-file
  (let [file {:id (uuid/custom 30 30) :data {}}
        body (transit/encode-str file {:type :json-verbose})]
    (await (assert-invalid-file-response
            (fn [_] (h/make-transit-response file))
            {:status 200 :content-type :transit :reason :invalid-envelope :body-length (count body)}))))

(t/deftest ^:async get-file-rejects-a-no-content-response
  (await (assert-invalid-file-response
          (fn [_] (js/Response. nil #js {:status 204}))
          {:status 204 :content-type :missing :reason :empty-body :body-length 0})))

(t/deftest ^:async get-file-preserves-valid-data-with-pointers
  (let [body (str "{\"~:id\":\"~u" file-id "\",\"~:data\":{\"~:components\":"
                  "{\"~#penpot/pointer\":[\"~u" fragment-id "\",{}]}}}")
        {:keys [values failure]}
        (await (read-command-response
                :get-file
                {:id file-id}
                (fn [_] (js/Response. body #js {:headers #js {"content-type" "application/transit+json"}}))))
        [result] values
        pointer (get-in result [:data :components])]
    (t/is (nil? failure))
    (t/is (= file-id (:id result)))
    (t/is (transit/pointer? pointer))
    (when (transit/pointer? pointer)
      (t/is (= fragment-id @pointer)))))

(t/deftest ^:async get-raw-file-still-returns-transit-text
  (let [file {:id file-id :data {}}
        {:keys [values failure]} (await (read-command-response :get-raw-file {:id file-id} (fn [_] (h/make-transit-response file))))]
    (t/is (nil? failure))
    (t/is (= [(transit/encode-str file {:type :json-verbose})] values))))

(t/deftest ^:async get-file-preserves-structured-http-errors
  (let [error {:type :not-found :code :object-not-found}
        body  (transit/encode-str error)
        {:keys [values failure attempts]}
        (await (read-command-response :get-file {:id file-id}
                                      (fn [_]
                                        (js/Response. body #js {:status 404 :headers #js {"content-type" "application/transit+json"}}))))]
    (t/is (empty? values))
    (t/is (= 1 attempts))
    (t/is (= (assoc error :status 404 :hint "http error 404 object-not-found")
             (dissoc (ex-data failure) :uri)))))

(t/deftest ^:async get-file-retries-a-transient-body-read-failure
  (let [file {:id file-id :data {}}
        {:keys [values failure attempts]}
        (await (read-command-response
                :get-file
                {:id file-id}
                (fn [attempt]
                  (if (= attempt 1)
                    (let [stream (js/ReadableStream.
                                  #js {:start (fn [^js controller]
                                                (.error controller (js/TypeError. "network error")))})]
                      (js/Response. stream #js {:headers #js {"content-type" "application/transit+json"}}))
                    (h/make-transit-response file)))))]
    (t/is (nil? failure))
    (t/is (= [file] values))
    (t/is (= 2 attempts))))

(t/deftest ^:async command-can-declare-its-own-minimal-response-validator
  (let [options (assoc-in repo/default-options [:get-font-variants :response-validator]
                          (fn [_ value] (vector? value)))]
    (await
     (mock/with-mocks*
       {repo/default-options options}
       (let [{:keys [values failure attempts]}
             (await (read-command-response :get-font-variants {} (fn [_] (h/make-transit-response {}))))]
         (t/is (empty? values))
         (t/is (= 1 attempts))
         (t/is (= {:type :internal
                   :code :invalid-get-font-variants-response
                   :command :get-font-variants
                   :reason :invalid-envelope}
                  (select-keys (ex-data failure) [:type :code :command :reason]))))))))

(t/deftest ^:async a-response-validator-can-accept-no-content
  (let [options (assoc-in repo/default-options [:get-font-variants :response-validator]
                          (fn [_ value] (or (nil? value) (vector? value))))]
    (await
     (mock/with-mocks*
       {repo/default-options options}
       (let [{:keys [values failure]}
             (await (read-command-response :get-font-variants {} (fn [_] (js/Response. nil #js {:status 204}))))]
         (t/is (nil? failure))
         (t/is (= [nil] values)))))))

(t/deftest ^:async commands-without-a-validator-preserve-decoded-responses
  (let [variants [{:font-family "Inter"}]
        {:keys [values failure]}
        (await (read-command-response :get-font-variants {} (fn [_] (h/make-transit-response variants))))]
    (t/is (nil? failure))
    (t/is (= [variants] values))))

;; ---------------------------------------------------------------------------
;; retryable-error? tests (synchronous)
;; ---------------------------------------------------------------------------

(t/deftest retryable-error-network
  (t/testing "network error (js/fetch failure) is retryable"
    (let [err (ex-info "network" {:type :network})]
      (t/is (true? (repo/retryable-error? err))))))

(t/deftest retryable-error-bad-gateway
  (t/testing "502 bad-gateway is retryable"
    (let [err (ex-info "bad gateway" {:type :bad-gateway})]
      (t/is (true? (repo/retryable-error? err))))))

(t/deftest retryable-error-service-unavailable
  (t/testing "503 service-unavailable is retryable"
    (let [err (ex-info "service unavailable" {:type :service-unavailable})]
      (t/is (true? (repo/retryable-error? err))))))

(t/deftest retryable-error-gateway-error
  (t/testing "504 and the Cloudflare 52x family are retryable"
    (let [err (ex-info "http error" {:type :gateway-error})]
      (t/is (true? (repo/retryable-error? err))))))

(t/deftest retryable-error-offline
  (t/testing "offline (status 0) is retryable"
    (let [err (ex-info "offline" {:type :offline})]
      (t/is (true? (repo/retryable-error? err))))))

(t/deftest retryable-error-internal
  (t/testing "internal error (genuine bug) is NOT retryable"
    (let [err (ex-info "internal" {:type :internal :code :something})]
      (t/is (not (repo/retryable-error? err))))))

(t/deftest retryable-error-validation
  (t/testing "validation error is NOT retryable"
    (let [err (ex-info "validation" {:type :validation :code :request-body-too-large})]
      (t/is (not (repo/retryable-error? err))))))

(t/deftest retryable-error-authentication
  (t/testing "authentication error is NOT retryable"
    (let [err (ex-info "auth" {:type :authentication})]
      (t/is (not (repo/retryable-error? err))))))

(t/deftest retryable-error-authorization
  (t/testing "authorization/challenge error is NOT retryable"
    (let [err (ex-info "auth" {:type :authorization :code :challenge-required})]
      (t/is (not (repo/retryable-error? err))))))

(t/deftest retryable-error-no-ex-data
  (t/testing "plain error without ex-data is NOT retryable"
    (let [err (js/Error. "plain")]
      (t/is (not (repo/retryable-error? err))))))

;; ---------------------------------------------------------------------------
;; with-retry tests (async, using zero-delay config for speed)
;; ---------------------------------------------------------------------------

(def ^:private fast-config
  "Retry config with zero delay for fast tests."
  {:max-retries 3 :base-delay-ms 0})

(t/deftest with-retry-succeeds-immediately
  (t/testing "returns value when observable succeeds on first try"
    (t/async done
      (let [call-count (atom 0)
            obs-fn     (fn []
                         (swap! call-count inc)
                         (rx/of :ok))]
        (->> (repo/with-retry obs-fn fast-config)
             (rx/subs!
              (fn [val]
                (t/is (= :ok val))
                (t/is (= 1 @call-count))
                (done))
              (fn [err]
                (t/is false (str "unexpected error: " (ex-message err)))
                (done))))))))

(t/deftest with-retry-retries-on-retryable-error
  (t/testing "retries and eventually succeeds after transient failures"
    (t/async done
      (let [call-count (atom 0)
            obs-fn     (fn []
                         (let [n (swap! call-count inc)]
                           (if (< n 3)
                             ;; First two calls fail with retryable error
                             (rx/throw (ex-info "bad gateway" {:type :bad-gateway}))
                             ;; Third call succeeds
                             (rx/of :recovered))))]
        (->> (repo/with-retry obs-fn fast-config)
             (rx/subs!
              (fn [val]
                (t/is (= :recovered val))
                (t/is (= 3 @call-count))
                (done))
              (fn [err]
                (t/is false (str "unexpected error: " (ex-message err)))
                (done))))))))

(t/deftest with-retry-exhausts-retries
  (t/testing "propagates error after max retries exhausted"
    (t/async done
      (let [call-count (atom 0)
            obs-fn     (fn []
                         (swap! call-count inc)
                         (rx/throw (ex-info "offline" {:type :offline})))]
        (->> (repo/with-retry obs-fn fast-config)
             (rx/subs!
              (fn [_val]
                (t/is false "should not succeed")
                (done))
              (fn [err]
                ;; 1 initial + 3 retries = 4 total calls
                (t/is (= 4 @call-count))
                (t/is (= :offline (:type (ex-data err))))
                (done))))))))

(t/deftest with-retry-no-retry-on-non-retryable
  (t/testing "non-retryable errors propagate immediately without retry"
    (t/async done
      (let [call-count (atom 0)
            obs-fn     (fn []
                         (swap! call-count inc)
                         (rx/throw (ex-info "auth" {:type :authentication})))]
        (->> (repo/with-retry obs-fn fast-config)
             (rx/subs!
              (fn [_val]
                (t/is false "should not succeed")
                (done))
              (fn [err]
                (t/is (= 1 @call-count))
                (t/is (= :authentication (:type (ex-data err))))
                (done))))))))

(t/deftest with-retry-network-error-retried
  (t/testing "network error (js/fetch failure) is retried"
    (t/async done
      (let [call-count (atom 0)
            obs-fn     (fn []
                         (let [n (swap! call-count inc)]
                           (if (= n 1)
                             (rx/throw (ex-info "net" {:type :network}))
                             (rx/of :ok))))]
        (->> (repo/with-retry obs-fn fast-config)
             (rx/subs!
              (fn [val]
                (t/is (= :ok val))
                (t/is (= 2 @call-count))
                (done))
              (fn [err]
                (t/is false (str "unexpected error: " (ex-message err)))
                (done))))))))

(t/deftest with-retry-internal-not-retried
  (t/testing "internal error (genuine bug) is not retried"
    (t/async done
      (let [call-count (atom 0)
            obs-fn     (fn []
                         (swap! call-count inc)
                         (rx/throw (ex-info "bug" {:type :internal
                                                   :code :something})))]
        (->> (repo/with-retry obs-fn fast-config)
             (rx/subs!
              (fn [_val]
                (t/is false "should not succeed")
                (done))
              (fn [err]
                (t/is (= 1 @call-count))
                (t/is (= :internal (:type (ex-data err))))
                (done))))))))

(t/deftest with-retry-respects-max-retries-config
  (t/testing "respects custom max-retries setting"
    (t/async done
      (let [call-count (atom 0)
            config     {:max-retries 1 :base-delay-ms 0}
            obs-fn     (fn []
                         (swap! call-count inc)
                         (rx/throw (ex-info "offline" {:type :offline})))]
        (->> (repo/with-retry obs-fn config)
             (rx/subs!
              (fn [_val]
                (t/is false "should not succeed")
                (done))
              (fn [err]
                ;; 1 initial + 1 retry = 2 total
                (t/is (= 2 @call-count))
                (t/is (= :offline (:type (ex-data err))))
                (done))))))))

(t/deftest with-retry-mixed-errors
  (t/testing "retries retryable errors, then stops on non-retryable"
    (t/async done
      (let [call-count (atom 0)
            obs-fn     (fn []
                         (let [n (swap! call-count inc)]
                           (case n
                             1 (rx/throw (ex-info "gw" {:type :bad-gateway}))
                             2 (rx/throw (ex-info "auth" {:type :authentication}))
                             (rx/of :should-not-reach))))]
        (->> (repo/with-retry obs-fn fast-config)
             (rx/subs!
              (fn [_val]
                (t/is false "should not succeed")
                (done))
              (fn [err]
                (t/is (= 2 @call-count))
                (t/is (= :authentication (:type (ex-data err))))
                (done))))))))

;; ---------------------------------------------------------------------------
;; handle-response classification tests
;; ---------------------------------------------------------------------------

(defn- capture-error
  "Subscribes to `handle-response` for `response` and calls `k` with the
  `ex-data` of the raised error."
  [response k]
  (->> (repo/handle-response response)
       (rx/subs!
        (fn [_] (t/is false "expected an error response") (k nil))
        (fn [cause] (k (ex-data cause))))))

(def ^:private html-error-page
  "<html><head><title>Web Page Blocked</title></head><body>blocked</body></html>")

(t/deftest handle-response-gateway-statuses
  (t/testing "every edge status that never reached the backend is a gateway error"
    (t/async done
      (let [statuses [504 520 521 522 523 524]
            pending  (atom (count statuses))]
        (doseq [status statuses]
          (capture-error {:status status
                          :body html-error-page
                          :headers {"content-type" "text/html"}
                          :uri "https://design.penpot.app/api/main/methods/get-teams"}
                         (fn [data]
                           (t/is (= :gateway-error (:type data))
                                 (str "status " status " should be a gateway error"))
                           (t/is (= status (:status data))
                                 (str "status " status " should be carried through"))
                           (when (zero? (swap! pending dec))
                             (done)))))))))

(t/deftest handle-response-rate-limit
  (t/testing "a 429 with no interpretable body is a rate-limit error"
    (t/async done
      (capture-error {:status 429
                      :body ""
                      :headers {}
                      :uri "https://design.penpot.app/api/main/methods/get-teams"}
                     (fn [data]
                       (t/is (= :rate-limit (:type data)))
                       (t/is (= 429 (:status data)))
                       (done))))))

(t/deftest handle-response-intercepted-by-proxy
  (t/testing "an error page from a filtering proxy is not an internal error"
    (t/async done
      (capture-error {:status 403
                      :body html-error-page
                      :headers {"content-type" "text/html"
                                "server" "Zscaler/6.2"}
                      :uri "https://design.penpot.app/api/main/methods/update-file"}
                     (fn [data]
                       (t/is (= :unexpected-response (:type data)))
                       (t/is (= 403 (:status data)))
                       (done))))))

(t/deftest handle-response-keeps-body-excerpt
  (t/testing "a body too long to keep is cut short and marked as cut"
    (t/async done
      (capture-error {:status 403
                      :body (apply str (repeat 5000 "x"))
                      :headers {"content-type" "text/html"}
                      :uri "https://design.penpot.app/api/main/methods/update-file"}
                     (fn [data]
                       (t/is (= 503 (count (:data data))) "500 characters and an ellipsis")
                       (t/is (str/ends-with? (:data data) "..."))
                       (done))))))

(t/deftest handle-response-keeps-a-short-body-whole
  (t/testing "a body short enough to read is passed through untouched"
    (t/async done
      (capture-error {:status 403
                      :body html-error-page
                      :headers {"content-type" "text/html"}
                      :uri "https://design.penpot.app/api/main/methods/update-file"}
                     (fn [data]
                       (t/is (= html-error-page (:data data)))
                       (done))))))

(t/deftest handle-response-challenge-still-authorization
  (t/testing "a Cloudflare challenge keeps its own type and a groupable hint"
    (t/async done
      (capture-error {:status 403
                      :body html-error-page
                      :headers {"server" "cloudflare"
                                "cf-mitigated" "challenge"}
                      :uri "https://design.penpot.app/api/main/methods/get-teams"}
                     (fn [data]
                       (t/is (= :authorization (:type data)))
                       (t/is (= :challenge-required (:code data)))
                       (t/is (= "challenge required" (:hint data)))
                       (t/is (= 403 (:status data)))
                       (done))))))

(t/deftest handle-response-keeps-backend-403-behind-cloudflare
  (t/testing "a backend 403 behind Cloudflare keeps its own type, code and hint"
    (t/async done
      (capture-error {:status 403
                      :body {:type :authorization
                             :code :not-share-link-owner
                             :hint "You can only delete share-links you created"}
                      :headers {"server" "cloudflare"
                                "content-type" "application/transit+json"}
                      :uri "https://design.penpot.app/api/main/methods/delete-share-link"}
                     (fn [data]
                       (t/is (= :authorization (:type data)))
                       (t/is (= :not-share-link-owner (:code data)))
                       (t/is (= "You can only delete share-links you created" (:hint data)))
                       (t/is (= 403 (:status data)))
                       (done))))))

(t/deftest handle-response-server-header-only-challenge
  (t/testing "a Cloudflare challenge with only the server header is still a challenge"
    (t/async done
      (capture-error {:status 403
                      :body html-error-page
                      :headers {"server" "cloudflare"}
                      :uri "https://design.penpot.app/api/main/methods/get-teams"}
                     (fn [data]
                       (t/is (= :authorization (:type data)))
                       (t/is (= :challenge-required (:code data)))
                       (t/is (= "challenge required" (:hint data)))
                       (t/is (= 403 (:status data)))
                       (done))))))

(t/deftest handle-response-request-body-too-large
  (t/testing "a 413 carries a hint the reports can group by"
    (t/async done
      (capture-error {:status 413
                      :body ""
                      :headers {}
                      :uri "https://design.penpot.app/api/main/methods/update-file"}
                     (fn [data]
                       (t/is (= :validation (:type data)))
                       (t/is (= :request-body-too-large (:code data)))
                       (t/is (= "request body too large" (:hint data)))
                       (t/is (= 413 (:status data)))
                       (done))))))

(t/deftest handle-response-keeps-backend-error
  (t/testing "an error the backend itself reported is passed through untouched"
    (t/async done
      (capture-error {:status 400
                      :body {:type :validation :code :missing-param}
                      :headers {"content-type" "application/transit+json"}
                      :uri "https://design.penpot.app/api/main/methods/update-file"}
                     (fn [data]
                       (t/is (= :validation (:type data)))
                       (t/is (= :missing-param (:code data)))
                       (t/is (= 400 (:status data)))
                       (t/is (= "http error 400 update-file missing-param"
                                (:hint data)))
                       (done))))))

(t/deftest handle-response-keeps-backend-hint
  (t/testing "a hint sent by the backend wins over the generated fallback"
    (t/async done
      (capture-error {:status 400
                      :body {:type :validation
                             :code :params-validation
                             :hint "invalid params for update-file (set-flow)"}
                      :headers {"content-type" "application/transit+json"}
                      :uri "https://design.penpot.app/api/main/methods/update-file"}
                     (fn [data]
                       (t/is (= "invalid params for update-file (set-flow)"
                                (:hint data)))
                       (done))))))

(t/deftest handle-response-fallback-hint-omits-non-rpc-path-ids
  (t/testing "a non-RPC URI does not leak its last path segment into the hint"
    (t/async done
      (capture-error {:status 400
                      :body {:type :validation :code :params-validation}
                      :headers {"content-type" "application/transit+json"}
                      :uri "https://design.penpot.app/api/main/media/8f3c8e0e-0000-0000-0000-000000000000"}
                     (fn [data]
                       (t/is (= "http error 400 params-validation" (:hint data)))
                       (done))))))

(t/deftest handle-response-undecodable-non-error-is-internal
  (t/testing "a non-error response we cannot interpret is still an internal error"
    (t/async done
      (capture-error {:status 301
                      :body html-error-page
                      :headers {"content-type" "text/html"}
                      :uri "https://design.penpot.app/api/main/methods/get-teams"}
                     (fn [data]
                       (t/is (= :internal (:type data)))
                       (t/is (= :unable-to-process-repository-response (:code data)))
                       (done))))))
