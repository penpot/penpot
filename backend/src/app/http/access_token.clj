;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.http.access-token
  (:require
   [app.common.logging :as l]
   [app.config :as cf]
   [app.db :as db]
   [app.http :as-alias http]
   [app.main :as-alias main]
   [app.setup :as-alias setup]
   [app.tokens :as tokens]))

(def mcp-token-issuer "urn:penpot:mcp-token")
(def admin-token-issuer "urn:penpot:admin-token")

(def ^:private valid-issuers
  #{"access-token" mcp-token-issuer admin-token-issuer})

(defn issuer-for-type
  [type]
  (case type
    "mcp"   mcp-token-issuer
    "admin" admin-token-issuer
    "access-token"))

(defn decode-token
  [cfg token]
  (try
    (let [claims (tokens/verify cfg {:token token})]
      (when (contains? valid-issuers (:iss claims))
        claims))
    ;; The cause is not logged because its data carries the token
    (catch Throwable _
      (l/trc :hint "exception on decoding token"))))

(def sql:get-token-data
  "SELECT perms, profile_id, expires_at, type
     FROM access_token AS t
    WHERE t.id = ?
      AND (t.expires_at IS NULL OR t.expires_at > now())
      AND (t.type IS DISTINCT FROM 'admin'
           OR EXISTS (SELECT 1 FROM profile AS p
                       WHERE p.id = t.profile_id
                         AND p.is_active
                         AND NOT p.is_blocked
                         AND p.deleted_at IS NULL))")

(defn- get-token-data
  [pool claims]
  (when-not (db/read-only? pool)
    (when-let [token-id (get claims :tid)]
      (when-let [token (db/exec-one! pool [sql:get-token-data token-id])]
        (when (and (= (:uid claims) (:profile-id token))
                   (= (:iss claims) (issuer-for-type (:type token))))
          (update token :perms db/decode-pgarray #{}))))))

(defn- wrap-authz
  "Authenticate requests carrying an access token. Personal tokens need the
  `access-tokens` flag. MCP tokens require route opt-in and either
  `mcp` or `access-tokens`. Admin tokens require their own route opt-in
  and `access-tokens`."
  [handler {:keys [::db/pool ::allow-mcp ::allow-admin]}]
  (let [personal-enabled? (contains? cf/flags :access-tokens)
        mcp-enabled?      (and allow-mcp
                               (or personal-enabled?
                                   (contains? cf/flags :mcp)))]
    (fn [request]
      (let [{:keys [type claims]} (get request ::http/auth-data)]
        (if-let [{:keys [perms profile-id expires-at type]}
                 (when (and (= :token type)
                            (cond
                              (= admin-token-issuer (:iss claims)) (and allow-admin personal-enabled?)
                              (= mcp-token-issuer (:iss claims))   mcp-enabled?
                              (= "access-token" (:iss claims))    personal-enabled?
                              :else                               false))
                   (get-token-data pool claims))]
          (handler (cond-> (assoc request
                                  ::perms perms
                                  ::profile-id profile-id
                                  ::id (:tid claims))
                     (some? expires-at) (assoc ::expires-at expires-at)
                     (some? type) (assoc ::type type)))
          (handler request))))))

(def authz
  {:name ::authz
   :compile (fn [& _]
              (when (or (contains? cf/flags :access-tokens)
                        (contains? cf/flags :mcp))
                wrap-authz))})
