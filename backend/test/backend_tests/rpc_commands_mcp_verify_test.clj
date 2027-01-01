;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-commands-mcp-verify-test
  (:require
   [app.common.json :as json]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.http :as http]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.access-token :as access-token]
   [app.tokens :as tokens]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [yetti.response :as-alias yres]))

(t/use-fixtures :once (t/compose-fixtures
                       (partial th/init-config [:enable-access-tokens
                                                :enable-client-header-check-middleware])
                       th/init-system))
(t/use-fixtures :each th/database-reset)

(defn- create-identity
  []
  (let [profile (th/create-profile* (uuid/next) {:is-active true})
        token   (db/tx-run! th/*system* access-token/create-access-token
                            (:id profile) "MCP" nil "mcp")]
    {:profile profile :token token}))

(defn- request
  ([token] (request token {}))
  ([token options]
   ((#'http/router-handler (::http/router th/*system*))
    (th/make-dummy-request
     (merge {:path "/api/main/methods/verify-mcp-token"
             :method :post
             :headers (cond-> {"content-type" "application/json"
                               "accept" "application/json"
                               "x-client" "penpot-mcp"}
                        token (assoc "authorization" (str "Token " token)))
             :body-bytes (json/encode {})}
            options)))))

(t/deftest returns-the-profile-owning-the-token
  (let [{:keys [token profile]} (create-identity)
        out (th/command! {::th/type :verify-mcp-token
                          ::rpc/profile-id (:id profile)
                          ::rpc/auth-type :token
                          ::rpc/token-type "mcp"})]
    (t/is (= 200 (::yres/status (request (:token token)))))
    (t/is (nil? (:error out)))
    (t/is (= {:id (:id profile)} (:result out)))))

(t/deftest rejects-missing-and-forged-credentials
  (let [{:keys [profile token]} (create-identity)]
    (t/is (= 401 (::yres/status (request nil))))
    (t/is (= 401 (::yres/status (request "invalid"))))
    (t/is (= 401 (::yres/status
                  (request (tokens/generate th/*system* {:iss "urn:penpot:mcp-token"
                                                         :uid (uuid/next) :tid (:id token)})))))
    (t/is (= 401 (::yres/status
                  (request (tokens/generate th/*system* {:iss "urn:penpot:mcp-token"
                                                         :uid (:id profile) :tid (uuid/next)})))))))

(t/deftest rejects-expired-revoked-and-replaced-tokens
  (let [{:keys [token profile]} (create-identity)]
    (db/update! th/*system* :access-token
                {:expires-at (ct/minus (ct/now) (ct/duration "1h"))} {:id (:id token)})
    (t/is (= 401 (::yres/status (request (:token token)))))
    (db/update! th/*system* :access-token {:expires-at nil} {:id (:id token)})
    (t/is (= 200 (::yres/status (request (:token token)))))
    ;; regenerating the MCP key revokes the previous one
    (db/tx-run! th/*system* access-token/create-access-token (:id profile) "Replacement" nil "mcp")
    (t/is (= 401 (::yres/status (request (:token token)))))
    (db/delete! th/*system* :access-token {:id (:id token)})
    (t/is (= 401 (::yres/status (request (:token token)))))))

(t/deftest rejects-personal-access-tokens
  (let [profile (th/create-profile* (uuid/next) {:is-active true})
        token   (db/tx-run! th/*system* access-token/create-access-token
                            (:id profile) "Personal" nil "personal")]
    (t/is (= 403 (::yres/status (request (:token token)))))))

(t/deftest rejects-unavailable-profiles
  (let [{:keys [token profile]} (create-identity)]
    (db/update! th/*system* :profile {:is-blocked true} {:id (:id profile)})
    (t/is (= 403 (::yres/status (request (:token token))))))
  (let [{:keys [token profile]} (create-identity)]
    (db/update! th/*system* :profile {:is-active false} {:id (:id profile)})
    (t/is (= 403 (::yres/status (request (:token token))))))
  (let [{:keys [token profile]} (create-identity)]
    (db/update! th/*system* :profile {:deleted-at (ct/minus (ct/now) (ct/duration "1h"))}
                {:id (:id profile)})
    (t/is (= 404 (::yres/status (request (:token token)))))))

(t/deftest is-post-only
  (let [{:keys [token]} (create-identity)]
    (t/is (= 405 (::yres/status (request (:token token) {:method :get}))))))
