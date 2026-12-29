;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.browser-test
  (:require
   ["node:http" :as http]
   ["playwright" :as pw]
   [app.browser :as browser]
   [app.common.uri :as uri]
   [cljs.test :as t :include-macros true]
   [promesa.core :as p]))

(def ^:private origins
  #{"http://internal:8080" "https://penpot.example.com"})

(t/deftest allowed-request-url-accepts-configured-origins-and-data-urls
  (t/is (true? (browser/allowed-request-url? "http://internal:8080/render.html" origins)))
  (t/is (true? (browser/allowed-request-url? "http://internal:8080/assets/by-id/1" origins)))
  (t/is (true? (browser/allowed-request-url? "https://penpot.example.com/assets/by-id/1" origins)))
  (t/is (true? (browser/allowed-request-url? "data:image/png;base64,AA==" origins)))
  (t/is (true? (browser/allowed-request-url? "blob:http://internal:8080/id" origins))))

(t/deftest allowed-request-url-rejects-unsafe-destinations
  (t/is (false? (browser/allowed-request-url? "http://127.0.0.1:8080/secret" origins)))
  (t/is (false? (browser/allowed-request-url? "http://127.0.0.1:9999/secret" origins)))
  (t/is (false? (browser/allowed-request-url? "http://169.254.169.254/latest/meta-data" origins)))
  (t/is (false? (browser/allowed-request-url? "http://localhost:8080.evil.example/x" origins)))
  (t/is (false? (browser/allowed-request-url? "https://internal:8080/render.html" origins)))
  (t/is (false? (browser/allowed-request-url? "file:///tmp/x" origins)))
  (t/is (false? (browser/allowed-request-url? "javascript:alert(1)" origins)))
  (t/is (false? (browser/allowed-request-url? "not a url" origins)))
  (t/is (false? (browser/allowed-request-url? nil origins))))

(t/deftest normalize-origins-normalizes-uris
  (t/is (= #{"http://internal:8080" "https://penpot.example.com"}
           (browser/normalize-origins [(uri/uri "http://internal:8080/prefix")
                                       (uri/uri "https://penpot.example.com")])))
  (t/is (= #{"http://internal"}
           (browser/normalize-origins ["http://internal:80/path"])))
  (t/is (= #{} (browser/normalize-origins [nil "" "not a url" "ftp://example.com"]))))

(defn- fake-cdp-session
  ([events]
   (fake-cdp-session events (fn [_ _] (js/Promise.resolve nil))))
  ([events send]
   (let [handler (atom nil)]
     {:handler handler
      :session #js {:on (fn [event callback]
                          (when (= event "Fetch.requestPaused")
                            (reset! handler callback)))
                    :send (fn [method params]
                            (swap! events conj [method (js->clj params :keywordize-keys true)])
                            (send method params))}})))

(defn- fake-context
  [session]
  #js {:newCDPSession (fn [_page] (js/Promise.resolve session))})

(defn- paused-event
  [request-id url]
  #js {:requestId request-id
       :request #js {:url url}})

(defn- run-test
  [promise done]
  (-> promise
      (p/catch (fn [cause]
                 (t/is false (str cause))
                 nil))
      (p/then (fn [_] (done)))))

(t/deftest install-network-policy-enables-cdp-fetch-and-filters-requests
  (t/async done
    (let [events (atom [])
          {:keys [session handler]} (fake-cdp-session events)
          page #js {}]
      (run-test
       (p/let [returned (browser/install-network-policy
                         (fake-context session) page origins)]
         (t/is (identical? session returned))
         (t/is (= [["Fetch.enable"
                    {:patterns [{:urlPattern "*"
                                 :requestStage "Request"}]}]]
                  @events))
         (reset! events [])
         (@handler (paused-event "req-1" "http://internal:8080/render.html"))
         (t/is (= [["Fetch.continueRequest" {:requestId "req-1"}]]
                  @events))
         (reset! events [])
         (@handler (paused-event "req-2" "http://169.254.169.254/latest/meta-data"))
         (t/is (= [["Fetch.failRequest"
                    {:requestId "req-2"
                     :errorReason "BlockedByClient"}]]
                  @events))
         (reset! events [])
         (@handler #js {:requestId "req-3"})
         (t/is (= [["Fetch.failRequest"
                    {:requestId "req-3"
                     :errorReason "BlockedByClient"}]]
                  @events))
         (reset! events [])
         (@handler #js {})
         (t/is (empty? @events)))
       done))))

(t/deftest install-network-policy-fails-closed-on-continue-error
  (t/async done
    (let [events (atom [])
          {:keys [session handler]}
          (fake-cdp-session
           events
           (fn [method _]
             (if (= method "Fetch.continueRequest")
               (js/Promise.reject (js/Error. "continue failed"))
               (js/Promise.resolve nil))))]
      (run-test
       (p/let [_ (browser/install-network-policy (fake-context session) #js {} origins)]
         (reset! events [])
         (p/let [_ (@handler (paused-event "req-4" "http://internal:8080/render.html"))]
           (t/is (= [["Fetch.continueRequest" {:requestId "req-4"}]
                     ["Fetch.failRequest" {:requestId "req-4"
                                           :errorReason "BlockedByClient"}]]
                    @events))))
       done))))

(t/deftest exec-installs-network-policy-before-handle
  (t/async done
    (let [old-pool @browser/pool
          events   (atom [])
          handler  (atom nil)
          session  #js {:on (fn [event callback]
                              (swap! events conj [:on event])
                              (reset! handler callback))
                        :send (fn [method _]
                                (swap! events conj [:send method])
                                (js/Promise.resolve nil))}
          page     #js {:kind "page"}
          context  #js {:newPage (fn []
                                   (swap! events conj :new-page)
                                   (js/Promise.resolve page))
                        :newCDPSession (fn [p]
                                         (swap! events conj [:new-cdp-session (identical? p page)])
                                         (js/Promise.resolve session))
                        :close (fn []
                                 (swap! events conj :close-context)
                                 (js/Promise.resolve nil))}
          browser  #js {:__id 42
                        :newContext (fn [_config]
                                      (swap! events conj :new-context)
                                      (js/Promise.resolve context))}
          pool     #js {:acquire (fn [] (js/Promise.resolve browser))
                        :release (fn [_] (swap! events conj :release))
                        :destroy (fn [_] (swap! events conj :destroy))}]
      (reset! browser/pool pool)
      (-> (browser/exec! #js {}
                         (fn [p]
                           (swap! events conj [:handle (identical? p page)])
                           (p/resolved :ok)))
          (p/finally (fn [& _] (reset! browser/pool old-pool)))
          (p/then (fn [result]
                    (t/is (= :ok result))
                    (t/is (= [:new-context
                              :new-page
                              [:new-cdp-session true]
                              [:on "Fetch.requestPaused"]
                              [:send "Fetch.enable"]
                              [:handle true]
                              :close-context
                              :release]
                             @events))))
          (p/catch (fn [cause]
                     (t/is false (str cause))
                     nil))
          (p/then (fn [_] (done)))))))

(defn- start-http-server
  [handler]
  (js/Promise.
   (fn [resolve reject]
     (let [server (.createServer ^js http handler)]
       (.on server "error" reject)
       (.listen server 0 "127.0.0.1"
                (fn []
                  (let [address (.address server)
                        port    (.-port address)]
                    (resolve {:server server
                              :origin (str "http://127.0.0.1:" port)}))))))))

(defn- stop-http-server
  [{:keys [server]}]
  (when server
    (when-let [close-all (unchecked-get server "closeAllConnections")]
      (.call ^js close-all server))
    (.close ^js server)))

(defn- cleanup-browser
  [browser servers]
  (-> (if browser (.close browser) (js/Promise.resolve nil))
      (p/catch (fn [_] nil))
      (p/then (fn [_]
                (doseq [server servers]
                  (stop-http-server server))))))

(t/deftest network-policy-allows-redirects-between-allowed-origins
  (t/async done
    (let [resources (atom {:browser nil :servers []})]
      (-> (p/let [target (start-http-server
                          (fn [_ res]
                            (.writeHead ^js res 200 #js {"Content-Type" "text/plain"})
                            (.end ^js res "ok")))
                  redirect (start-http-server
                            (fn [_ res]
                              (.writeHead ^js res 302 #js {"Location" (str (:origin target) "/ok")})
                              (.end ^js res "")))
                  _ (swap! resources assoc :servers [target redirect])
                  browser (pw/chromium.launch)
                  _ (swap! resources assoc :browser browser)
                  context (.newContext ^js browser)
                  page (.newPage ^js context)
                  _ (browser/install-network-policy
                     context page #{(:origin redirect) (:origin target)})
                  response (.goto ^js page (str (:origin redirect) "/start"))
                  body (.text ^js response)]
            (t/is (= "ok" body)))
          (p/catch (fn [cause]
                     (t/is false (str cause))
                     nil))
          (p/finally (fn [& _]
                       (p/let [_ (cleanup-browser (:browser @resources)
                                                  (:servers @resources))]
                         (done))))))))

(t/deftest network-policy-blocks-redirects-to-disallowed-origins
  (t/async done
    (let [resources (atom {:browser nil :servers []})
          hits      (atom 0)]
      (-> (p/let [target (start-http-server
                          (fn [_ res]
                            (swap! hits inc)
                            (.writeHead ^js res 200)
                            (.end ^js res "secret")))
                  redirect (start-http-server
                            (fn [_ res]
                              (.writeHead ^js res 302 #js {"Location" (str (:origin target) "/secret")})
                              (.end ^js res "")))
                  _ (swap! resources assoc :servers [target redirect])
                  browser (pw/chromium.launch)
                  _ (swap! resources assoc :browser browser)
                  context (.newContext ^js browser)
                  page (.newPage ^js context)
                  _ (browser/install-network-policy
                     context page #{(:origin redirect)})
                  error (-> (.goto ^js page (str (:origin redirect) "/start"))
                            (p/then (constantly nil))
                            (p/catch (fn [cause] {:cause cause})))]
            (t/is (some? (:cause error)))
            (t/is (zero? @hits)))
          (p/catch (fn [cause]
                     (t/is false (str cause))
                     nil))
          (p/finally (fn [& _]
                       (p/let [_ (cleanup-browser (:browser @resources)
                                                  (:servers @resources))]
                         (done))))))))
