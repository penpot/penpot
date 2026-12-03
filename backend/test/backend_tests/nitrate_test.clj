;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.nitrate-test
  (:require
   [app.common.logging :as log]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.http.client :as http]
   [app.nitrate :as nitrate]
   [clojure.string :as str]
   [clojure.test :as t]
   [integrant.core :as ig]))

(def ^:private generate-nitrate-uri
  (ns-resolve 'app.nitrate 'generate-nitrate-uri))

(t/deftest generate-nitrate-uri-test
  (binding [cf/config (assoc cf/config
                             :admin-console-uri
                             "http://ac.example/admin-console")]
    (doseq [[label segments expected]
            [["single segment"
              ["api/connectivity"]
              "http://ac.example/admin-console/api/connectivity"]
             ["resource identifier as the final segment"
              ["api/teams/" "team-id"]
              "http://ac.example/admin-console/api/teams/team-id"]
             ["nested team membership path"
              ["api/teams/" "team-id/" "users/" "profile-id"]
              "http://ac.example/admin-console/api/teams/team-id/users/profile-id"]
             ["nested organization membership path"
              ["api/organizations/" "organization-id/" "members/" "profile-id"]
              "http://ac.example/admin-console/api/organizations/organization-id/members/profile-id"]
             ["organization action path"
              ["api/organizations/" "organization-id/" "add-team"]
              "http://ac.example/admin-console/api/organizations/organization-id/add-team"]
             ["user action path"
              ["api/users/" "profile-id/" "cleanup-after-deletion"]
              "http://ac.example/admin-console/api/users/profile-id/cleanup-after-deletion"]
             ["team action path"
              ["api/teams/" "team-id/" "sso"]
              "http://ac.example/admin-console/api/teams/team-id/sso"]]]
      (t/testing label
        (t/is (= expected (apply generate-nitrate-uri segments)))))))

(def ^:private org-id #uuid "e168c764-a389-44e4-b4f0-7fbd6ef341fb")
(def ^:private team-id #uuid "bb54c0e6-e4c3-46f3-a103-d79343523962")

(defn- export-check
  [response expiry]
  (binding [cf/flags (conj cf/flags :admin-console)
            cf/config (assoc cf/config :admin-console-uri "http://nitrate.example")]
    (let [cfg {::nitrate/client (ig/init-key ::nitrate/client {})}
          request {:app.http.session/session {:props {:sso {org-id expiry}}}}]
      (with-redefs [http/req (fn [& _]
                               (if (instance? Exception response)
                                 (throw response)
                                 response))]
        (nitrate/export-sso-session-authorized? cfg team-id request)))))

(defn- sso-body
  [active]
  (str "{\"organizationId\":\"" org-id "\",\"active\":" active
       ",\"issuer\":\"https://idp.example\"}"))

(t/deftest export-sso-absent
  (t/is (:authorized (export-check {:status 404} nil))))

(t/deftest export-sso-inactive
  (t/is (:authorized (export-check {:status 200 :body (sso-body "false")} nil))))

(t/deftest export-sso-accepts-trailing-json-whitespace
  (t/is (:authorized (export-check {:status 200 :body (str (sso-body "false") " \t\r\n")} nil))))

(t/deftest export-sso-active-checks-original-session
  (let [response {:status 200 :body (sso-body "true")}]
    (t/is (not (:authorized (export-check response nil))))
    (t/is (not (:authorized (export-check response (ct/minus (ct/now) (ct/duration {:hours 1}))))))
    (t/is (:authorized (export-check response (ct/plus (ct/now) (ct/duration {:hours 1})))))))

(t/deftest export-sso-active-requires-issuer
  (let [body (str "{\"organizationId\":\"" org-id "\",\"active\":true,\"issuer\":\"\"}")]
    (t/is (not (:authorized (export-check {:status 200 :body body}
                                          (ct/plus (ct/now) (ct/duration {:hours 1}))))))))

(t/deftest export-sso-does-not-return-client-secret
  (let [body (str "{\"organizationId\":\"" org-id
                  "\",\"active\":false,\"clientSecret\":\"secret-value\"}")
        result (export-check {:status 200 :body body} nil)]
    (t/is (:authorized result))
    (t/is (not (str/includes? (str result) "secret-value")))))

(defmacro ^:private rejects-export-response
  [test-name response]
  `(t/deftest ~test-name
     (let [error# (try
                    (export-check ~response nil)
                    nil
                    (catch Exception e# e#))]
       (t/is (= :nitrate-unavailable (:type (ex-data error#))))
       (t/is (not (str/includes? (str error# (ex-data error#)) "secret-value"))))))

(rejects-export-response export-sso-rejects-201 {:status 201})
(rejects-export-response export-sso-rejects-202 {:status 202})
(rejects-export-response export-sso-rejects-204 {:status 204})
(rejects-export-response export-sso-rejects-302 {:status 302})
(rejects-export-response export-sso-rejects-400 {:status 400 :body "secret-value"})
(rejects-export-response export-sso-rejects-401 {:status 401 :body "secret-value"})
(rejects-export-response export-sso-rejects-403 {:status 403 :body "secret-value"})
(rejects-export-response export-sso-rejects-500 {:status 500 :body "secret-value"})
(rejects-export-response export-sso-rejects-network-error (ex-info "secret-value" {}))
(rejects-export-response export-sso-rejects-invalid-json {:status 200 :body "secret-value"})
(rejects-export-response export-sso-rejects-trailing-garbage
                         {:status 200 :body (str (sso-body "false") " secret-value")})
(rejects-export-response export-sso-rejects-second-json-value
                         {:status 200 :body (str (sso-body "false") " {\"clientSecret\":\"secret-value\"}")})
(rejects-export-response export-sso-rejects-missing-active {:status 200 :body (str "{\"organizationId\":\"" org-id "\"}")})
(rejects-export-response export-sso-rejects-null-active {:status 200 :body (sso-body "null")})
(rejects-export-response export-sso-rejects-string-active {:status 200 :body (sso-body "\"false\"")})
(rejects-export-response export-sso-rejects-number-active {:status 200 :body (sso-body "0")})
(rejects-export-response export-sso-rejects-invalid-uuid {:status 200 :body "{\"active\":false,\"organizationId\":\"secret-value\"}"})
(rejects-export-response export-sso-rejects-invalid-schema {:status 200 :body (str "{\"active\":false,\"organizationId\":\"" org-id "\",\"issuer\":123}")})

(t/deftest export-sso-disabled-does-not-call-nitrate
  (binding [cf/flags (disj cf/flags :admin-console)]
    (with-redefs [http/req (fn [& _] (throw (Exception. "unexpected request")))]
      (t/is (:authorized (nitrate/export-sso-session-authorized? {} team-id {}))))))

(defn- capture-export-logs
  [response]
  (let [records (atom [])
        error   (with-redefs [log/enabled? (constantly true)
                              log/emit-log (fn [props cause context logger level sync]
                                             (swap! records conj [@props cause context logger level sync]))]
                  ;; Confirm that the capture sees an enabled log at the same boundary.
                  (log/error :hint "capture probe")
                  (try
                    (export-check response nil)
                    nil
                    (catch Exception e e)))]
    {:records @records :error error}))

(defmacro ^:private rejects-secret-without-logging
  [test-name response]
  `(t/deftest ~test-name
     (let [result# (capture-export-logs ~response)
           error# (:error result#)
           text# (pr-str [(:records result#) error# (ex-data error#)])]
       (t/is (seq (:records result#)))
       (t/is (= :nitrate-unavailable (:type (ex-data error#))))
       (t/is (not (str/includes? text# "secret-value"))))))

(rejects-secret-without-logging export-sso-redacts-invalid-json-logs
                                {:status 200 :body "{\"clientSecret\":\"secret-value\","})
(rejects-secret-without-logging export-sso-redacts-extra-json-logs
                                {:status 200 :body (str (sso-body "false") " {\"clientSecret\":\"secret-value\"}")})
(rejects-secret-without-logging export-sso-redacts-invalid-schema-logs
                                {:status 200 :body (str "{\"organizationId\":\"" org-id
                                                        "\",\"active\":true,\"issuer\":123,\"clientSecret\":\"secret-value\"}")})
(rejects-secret-without-logging export-sso-redacts-error-response-logs
                                {:status 401 :body "{\"clientSecret\":\"secret-value\"}"})
(rejects-secret-without-logging export-sso-redacts-transport-error-logs
                                (ex-info "secret-value" {:token "secret-value"}))
