;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.exporter-session-http-test
  (:require
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.http :as http]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.nitrate :as nitrate]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [yetti.response :as yres])
  (:import
   java.io.ByteArrayOutputStream))

(t/use-fixtures :once (t/compose-fixtures
                       (partial th/init-config [:enable-telemetry :enable-admin-console])
                       th/init-system))
(t/use-fixtures :each th/database-reset)

(defn- create-context
  []
  (binding [cf/flags (disj cf/flags :admin-console)]
    (let [index     (uuid/next)
          owner     (th/create-profile* (str index "-owner"))
          requester (th/create-profile* (str index "-requester"))
          team      (th/create-team* index {:profile-id (:id owner)})
          project   (th/create-project* index {:profile-id (:id owner) :team-id (:id team)})
          file      (th/create-file* index {:profile-id (:id owner) :project-id (:id project)})
          manager   (::session/manager th/*system*)
          job-id    (uuid/next)
          expires   (ct/plus (ct/now) (ct/duration {:hours 1}))
          service   (session/create-exporter-session manager job-id (:id requester) expires)]
      {:file file
       :requester requester
       :manager manager
       :job-id job-id
       :session service
       :token (session/generate-token th/*system* service)})))

(defn- request
  [method params options]
  (let [handler (#'http/router-handler (::http/router th/*system*))]
    (handler (th/make-dummy-request
              (merge {:path (str "/api/main/methods/" method)
                      :method :post
                      :headers {"content-type" "application/transit+json"
                                "accept" "application/transit+json"
                                "x-client" "penpot"}
                      :body-bytes (transit/encode-str params)
                      :query ""}
                     options)))))

(defn- get-body
  [response]
  (let [output (ByteArrayOutputStream.)]
    (yres/write-body-to-stream (::yres/body response) response output)
    (transit/decode-str (.toString output "UTF-8"))))

(defn- page-params
  [file]
  {:file-id (:id file) :features cfeat/supported-features})

(t/deftest cookie-session-reads-page-and-attributes-audit
  (let [{:keys [file requester job-id token]} (create-context)
        events   (atom [])
        response (with-redefs [audit/submit (fn [_ event] (swap! events conj event))]
                   (request "get-page" (page-params file)
                            {:cookies {(cf/get :auth-token-cookie-name) token}}))
        event    (first @events)]
    (t/is (= 200 (::yres/status response)))
    (t/is (map? (:objects (get-body response))))
    (t/is (= 1 (count @events)))
    (t/is (= "get-page" (:name event)))
    (t/is (= (:id requester) (:profile-id event)))
    (t/is (= "exporter" (get-in event [:context :initiator])))
    (t/is (= job-id (get-in event [:context :job-id])))))

(t/deftest bearer-session-reads-page
  (let [{:keys [file token]} (create-context)
        response (request "get-page" (page-params file)
                          {:headers {"content-type" "application/transit+json"
                                     "accept" "application/transit+json"
                                     "x-client" "penpot"
                                     "authorization" (str "Bearer " token)}})]
    (t/is (= 200 (::yres/status response)))
    (t/is (map? (:objects (get-body response))))))

(t/deftest exporter-session-cannot-call-other-rpc
  (let [{:keys [token]} (create-context)
        response (request "get-profile" {}
                          {:cookies {(cf/get :auth-token-cookie-name) token}})]
    (t/is (= 403 (::yres/status response)))
    (t/is (= :service-access-denied (:code (get-body response))))))

(t/deftest deleted-session-cannot-read-page
  (let [{:keys [file manager session token]} (create-context)]
    (session/delete-session manager (:id session))
    (let [response (request "get-page" (page-params file)
                            {:cookies {(cf/get :auth-token-cookie-name) token}})]
      (t/is (= 401 (::yres/status response)))
      (t/is (= :authentication-required (:code (get-body response)))))))

(t/deftest exporter-does-not-authorize-requester-sso-cache
  (let [{:keys [file requester manager token]} (create-context)
        organization-id (uuid/next)
        user-session    (session/create-session manager {:profile-id (:id requester)})
        user-token      (session/generate-token th/*system* user-session)
        calls           (atom [])
        sso             {:active true
                         :issuer "https://idp.example.com"
                         :organization-id organization-id}
        call-nitrate    (fn [_ method params]
                          (swap! calls conj [method params])
                          (when (= method :get-organization-sso-by-team) sso))
        cookie          #(hash-map :cookies {(cf/get :auth-token-cookie-name) %})]
    (with-redefs [nitrate/call call-nitrate]
      (let [service-response (request "get-page" (page-params file) (cookie token))
            user-response    (request "get-page" (page-params file) (cookie user-token))]
        (t/is (= 200 (::yres/status service-response)))
        (t/is (= 401 (::yres/status user-response)))
        (t/is (= :nitrate-sso-required (:code (get-body user-response))))
        (t/is (= organization-id (:organization-id (get-body user-response))))
        (t/is (= 1 (count @calls)))
        (t/is (= :get-organization-sso-by-team (ffirst @calls)))))))
