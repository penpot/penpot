;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.http-admin-rpc-test
  (:require
   [app.common.json :as json]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http :as http]
   [app.http.client :as client]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.main :as main]
   [app.metrics :as mtx]
   [app.storage :as sto]
   [app.tokens :as tokens]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [integrant.core :as ig]
   [yetti.adapter :as yt]
   [yetti.response :as yres])
  (:import
   io.prometheus.client.CollectorRegistry
   io.undertow.Undertow$ListenerInfo
   java.net.InetSocketAddress
   java.util.concurrent.Executors))

(def ^:dynamic *operator* nil)
(def ^:dynamic *member* nil)
(def ^:dynamic *base-uri* nil)

(def ^:private submit-audit audit/submit)

(defn- make-handler
  [flags]
  ;; Rebuild the routing components after inserting the profiles, so the
  ;; superuser registry resolves their emails just as it does at boot.
  (th/with-audit-config flags
    (let [keys   [:app.auth/superusers :app.rpc/admin-methods
                  :app.rpc/routes :app.http/router]
          config (select-keys main/system-config keys)
          config (update-vals config
                              (fn [params]
                                (update-vals params
                                             (fn [value]
                                               (if (and (ig/ref? value)
                                                        (not (contains? config (ig/ref-key value))))
                                                 (get th/*system* (ig/ref-key value))
                                                 value)))))
          system (ig/init (ig/expand config))]
      (#'http/router-handler (:app.http/router system)))))

(defn- with-router
  [flags run]
  ;; The query parser reads Undertow's exchange, not a dummy request.
  (let [handler (make-handler flags)]
    (with-open [executor (Executors/newVirtualThreadPerTaskExecutor)]
      (let [server (yt/start! (yt/server (bound-fn [request] (handler request))
                                         {:http/host "127.0.0.1"
                                          :http/port 0
                                          :xnio/io-threads 1
                                          :xnio/dispatch executor}))]
        (try
          (let [listener (first (.getListenerInfo server))
                address  (.getAddress ^Undertow$ListenerInfo listener)]
            (binding [*base-uri* (str "http://127.0.0.1:" (.getPort ^InetSocketAddress address))]
              (run)))
          (finally
            (yt/stop! server)))))))

(defn- with-admin-router
  [run]
  (let [operator (th/create-profile* 1 {:is-active true})
        member   (th/create-profile* 2 {:is-active true})]
    (binding [cf/config (assoc cf/config
                               :superusers #{(str/upper-case (:email operator))}
                               :admins #{(:email member)}
                               :host "devenv")
              *operator* operator
              *member* member]
      (with-router cf/flags run))))

(t/use-fixtures :once (t/compose-fixtures
                       (partial th/init-config [:enable-access-tokens
                                                :enable-client-header-check-middleware])
                       th/init-system))
(t/use-fixtures :each th/database-reset with-admin-router)

(defn- session-auth
  [profile]
  (let [session (session/create-session (:app.http.session/manager th/*system*)
                                        {:profile-id (:id profile)})
        token   (:token (#'session/assign-token th/*system* session))]
    {"cookie" (str (cf/get :auth-token-cookie-name) "=" token)}))

(defn- token-auth
  [token]
  {"authorization" (str "Token " token)})

(defn- request
  [path auth & {:keys [method headers query params]}]
  (let [headers (into {}
                      (remove (comp nil? val))
                      (merge {"accept" "application/json" "x-client" "admin-api-test"}
                             auth headers))
        request (cond-> {:uri (str *base-uri* path (when query (str "?" query)))
                         :method (or method :get)
                         :headers headers}
                  (some? params) (-> (assoc-in [:headers "content-type"] "application/json")
                                     (assoc :body (json/encode params :key-fn json/write-camel-key))))
        reply   (client/send! (:app.http.client/client th/*system*) request)]
    {::yres/status (:status reply)
     ::yres/headers (:headers reply)
     ::yres/body (:body reply)}))

(defn- admin
  [method-name auth & {:as opts}]
  (request (str "/api/admin/methods/" method-name) auth opts))

(defn- get-body
  [response]
  (t/is (= "application/json" (get-in response [::yres/headers "content-type"])))
  (json/decode (::yres/body response) :key-fn json/read-kebab-key))

(defn- get-team
  [auth id]
  (admin "get-team" auth :query (str "id=" id)))

(defn- create-token
  [auth & {:as params}]
  (admin "create-admin-token" auth :method :post
         :params (merge {:name "Team reader" :perms ["admin:get-team"]} params)))

(defn- issue-token
  [auth & {:as params}]
  (let [response (create-token auth params)]
    (t/is (= 200 (::yres/status response)))
    (get-body response)))

(t/deftest admin-token-lifecycle
  (let [operator (session-auth *operator*)
        catalog  (admin "get-admin-permissions" operator)
        issued   (issue-token operator)
        listed   (admin "get-admin-tokens" operator)
        team-id  (:default-team-id *member*)
        team     (th/db-get :team {:id team-id})
        token    (token-auth (:token issued))]
    (t/is (= 200 (::yres/status catalog)))
    (t/is (= ["admin:get-team"] (get-body catalog)))

    (t/is (= (str (:id *operator*)) (:profile-id issued)))
    (t/is (not (str/blank? (:token issued))))
    (t/is (= "urn:penpot:admin-token" (:iss (tokens/decode th/*system* (:token issued)))))
    (t/is (= 200 (::yres/status listed)))
    (let [[entry :as entries] (get-body listed)]
      (t/is (= 1 (count entries)))
      (t/is (= (select-keys issued [:id :name :profile-id :perms])
               (select-keys entry [:id :name :profile-id :perms])))
      (t/is (not (contains? entry :token))))

    (let [response (get-team token team-id)]
      (t/is (= 200 (::yres/status response)))
      (t/is (= {:id (str team-id)
                :name (:name team)
                :created-at (str (:created-at team))
                :modified-at (str (:modified-at team))}
               (get-body response))))

    (t/is (= 204 (::yres/status (admin "revoke-admin-token" operator
                                       :method :post :params {:id (:id issued)}))))
    (t/is (= [] (get-body (admin "get-admin-tokens" operator))))
    (let [response (get-team token team-id)]
      (t/is (= 401 (::yres/status response)))
      (t/is (= "authentication" (:type (get-body response)))))))

(t/deftest admin-team-lookup-requires-live-team
  (let [operator (session-auth *operator*)
        team-id  (:default-team-id *member*)]
    (t/is (= 200 (::yres/status (get-team operator team-id))))
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (t/testing "a team marked for deletion"
      (let [response (get-team operator team-id)]
        (t/is (= 404 (::yres/status response)))
        (t/is (= "team-not-found" (:code (get-body response))))))
    (t/testing "an unknown team"
      (let [response (get-team operator (uuid/next))]
        (t/is (= 404 (::yres/status response)))
        (t/is (= "team-not-found" (:code (get-body response))))))))

(t/deftest legacy-admin-setting-does-not-authorize-admin-rpc
  (let [member   (session-auth *member*)
        response (get-team member "invalid-id")]
    (t/is (= 200 (::yres/status (request "/api/main/methods/get-teams" member))))
    (t/is (= 401 (::yres/status (get-team nil (:default-team-id *member*)))))
    (t/is (= 403 (::yres/status response)))
    (t/is (= "authorization" (:type (get-body response))))))

(t/deftest token-owned-by-superuser-cannot-manage-admin-tokens
  (let [operator (session-auth *operator*)
        issued   (issue-token operator)
        token    (token-auth (:token issued))]
    (t/is (= 403 (::yres/status (admin "get-admin-permissions" token))))
    (t/is (= 403 (::yres/status (admin "get-admin-tokens" token))))
    (t/is (= 403 (::yres/status (create-token token :name ""))))
    (t/is (= 403 (::yres/status (admin "revoke-admin-token" token
                                       :method :post :params {:id (:id issued)}))))
    (t/is (= 200 (::yres/status (get-team token (:default-team-id *member*)))))))

(t/deftest token-owned-by-superuser-still-needs-the-method-scope
  (let [operator (session-auth *operator*)
        issued   (issue-token operator)
        token    (token-auth (:token issued))]
    (t/is (= 400 (::yres/status (get-team token "invalid-id"))))
    (th/db-exec-one! ["UPDATE access_token SET perms = '{}' WHERE id = ?"
                      (uuid/parse (:id issued))])
    (let [response (get-team token "invalid-id")]
      (t/is (= 403 (::yres/status response)))
      (t/is (= "authorization" (:type (get-body response)))))))

(t/deftest admin-token-does-not-authenticate-on-product-or-asset-routes
  (let [operator (session-auth *operator*)
        token    (token-auth (:token (issue-token operator)))
        asset    (sto/put-object! (assoc (:app.storage/storage th/*system*) ::sto/backend :fs)
                                  {::sto/content (sto/content "Private content")
                                   :bucket "tempfile"
                                   :content-type "text/plain"
                                   :profile-id (:id *operator*)})
        path     (str "/assets/by-id/" (:id asset))]
    (t/is (= 200 (::yres/status (get-team token (:default-team-id *member*)))))
    (t/is (= 401 (::yres/status (request "/api/main/methods/get-teams" token))))
    (t/is (= 401 (::yres/status (request "/api/rpc/command/get-teams" token))))
    (t/is (= 204 (::yres/status (request path operator))))
    (t/is (= 401 (::yres/status (request path token))))))

(t/deftest personal-and-mcp-tokens-do-not-authorize-admin-rpc
  (let [operator (session-auth *operator*)
        create   (fn [params]
                   (request "/api/main/methods/create-access-token" operator
                            :method :post :params (assoc params :name "Product token")))
        personal (token-auth (:token (get-body (create {}))))
        mcp      (token-auth (:token (get-body (create {:type "mcp"}))))
        team-id  (:default-team-id *member*)]
    (t/is (= 200 (::yres/status (request "/api/main/methods/get-teams" personal))))
    (t/is (= 403 (::yres/status (request "/api/main/methods/get-teams" mcp))))
    (t/is (= 403 (::yres/status (get-team personal team-id))))
    (t/is (= 401 (::yres/status (get-team mcp team-id))))))

(t/deftest admin-token-needs-a-live-owner-on-each-request
  (let [owner-id (:id *member*)
        token    (-> (issue-token (session-auth *operator*) :profile-id owner-id)
                     :token
                     token-auth)
        team-id  (:default-team-id *operator*)]
    (t/is (= 200 (::yres/status (get-team token team-id))))
    (t/testing "a blocked owner"
      (th/db-update! :profile {:is-blocked true} {:id owner-id})
      (t/is (= 401 (::yres/status (get-team token team-id))))
      (th/db-update! :profile {:is-blocked false} {:id owner-id})
      (t/is (= 200 (::yres/status (get-team token team-id)))))
    (t/testing "an inactive owner"
      (th/db-update! :profile {:is-active false} {:id owner-id})
      (t/is (= 401 (::yres/status (get-team token team-id))))
      (th/db-update! :profile {:is-active true} {:id owner-id})
      (t/is (= 200 (::yres/status (get-team token team-id)))))
    (t/testing "an owner marked for deletion"
      (th/db-update! :profile {:deleted-at (ct/in-future "24h")} {:id owner-id})
      (t/is (= 401 (::yres/status (get-team token team-id)))))))

(t/deftest admin-token-authentication-requires-access-token-flag
  (let [operator (session-auth *operator*)
        token    (token-auth (:token (issue-token operator)))
        team-id  (:default-team-id *member*)]
    (t/is (= 200 (::yres/status (get-team token team-id))))
    (with-router (-> cf/flags (disj :access-tokens) (conj :mcp))
      (fn []
        (t/is (= 200 (::yres/status (get-team operator team-id))))
        (t/is (= 401 (::yres/status (get-team token team-id))))))))

(t/deftest admin-rpc-keeps-the-client-header-check
  (let [operator (session-auth *operator*)
        query    (str "id=" (:default-team-id *member*))]
    (t/is (= 200 (::yres/status (admin "get-team" operator :query query))))
    (t/is (= 403 (::yres/status (admin "get-team" operator :query query
                                       :headers {"x-client" nil}))))))

(t/deftest admin-rpc-does-not-expose-unregistered-commands-or-writes-over-get
  (let [operator (session-auth *operator*)]
    (t/is (= 404 (::yres/status (admin "get-teams" operator))))
    (t/is (= 405 (::yres/status (admin "create-admin-token" operator))))
    (t/is (= 405 (::yres/status (admin "revoke-admin-token" operator :method :head))))))

(t/deftest admin-token-permissions-must-come-from-the-grantable-catalog
  (let [operator (session-auth *operator*)]
    (t/is (= 400 (::yres/status (create-token operator :perms ["admin:get-admin-tokens"]))))
    (t/is (= 400 (::yres/status (create-token operator :perms ["superuser"]))))
    (t/is (= [] (get-body (admin "get-admin-tokens" operator))))))

(t/deftest admin-token-cannot-be-issued-to-a-blocked-owner
  (let [operator (session-auth *operator*)
        owner-id (:id *member*)]
    (th/db-update! :profile {:is-blocked true} {:id owner-id})
    (t/is (= 403 (::yres/status (create-token operator :profile-id owner-id))))
    (t/is (= [] (get-body (admin "get-admin-tokens" operator))))))

(t/deftest admin-rpc-audit-distinguishes-issuer-from-token-owner
  (th/with-audit-config (conj cf/flags :nexus) [audit/submit submit-audit]
    (with-router cf/flags
      (fn []
        (let [operator (session-auth *operator*)
              issued   (issue-token operator :profile-id (:id *member*))
              token    (token-auth (:token issued))]
          (t/is (= 200 (::yres/status (get-team token (:default-team-id *operator*)))))
          (let [events                      (mapv #(-> %
                                                       (update :props db/decode-transit-pgobject)
                                                       (update :context db/decode-transit-pgobject))
                                                  (th/db-exec! ["SELECT * FROM audit_log WHERE source = 'backend'"]))
                [created :as issued-events] (filter #(= "admin-create-admin-token" (:name %)) events)
                [delegated :as read-events] (filter #(= "admin-get-team" (:name %)) events)]
            (t/is (= 1 (count issued-events)))
            (t/is (= 1 (count read-events)))
            (t/is (= (:id *operator*) (:profile-id created)))
            (t/is (= {:access-token-id (uuid/parse (:id issued))
                      :owner-id (:id *member*)
                      :perms ["admin:get-team"]}
                     (:props created)))
            (t/is (= (:id *member*) (:profile-id delegated)))
            (t/is (= {:access-token-id (:id issued) :access-token-type "admin"}
                     (select-keys (:context delegated) [:access-token-id :access-token-type])))
            (t/is (not (str/includes? (pr-str events) (:token issued))))))))))

(t/deftest admin-rpc-records-method-timing
  (let [metrics   (:app.metrics/metrics th/*system*)
        registry  ^CollectorRegistry (mtx/get-registry metrics)
        get-count #(or (.getSampleValue registry "penpot_rpc_admin_timing_count"
                                        (into-array String ["name"])
                                        (into-array String ["get-team"]))
                       0.0)
        before    (get-count)]
    (t/is (= 200 (::yres/status (get-team (session-auth *operator*) (:default-team-id *member*)))))
    (t/is (= (inc before) (get-count)))))
