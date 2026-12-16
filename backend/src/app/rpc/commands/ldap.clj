;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.ldap
  (:require
   [app.auth.ldap :as ldap]
   [app.auth.login-lockout :as login-lockout]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.types.profile :as ctp]
   [app.db :as db]
   [app.http.session :as session]
   [app.loggers.audit :as-alias audit]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.auth :as auth]
   [app.rpc.commands.profile :as profile]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.setup :as-alias setup]
   [app.tokens :as tokens]
   [app.util.services :as sv]))

;; --- COMMAND: login-with-ldap

(declare login-or-register)

(def schema:login-with-ldap
  [:map {:title "login-with-ldap"}
   [:email ::sm/email]
   [:password auth/schema:password]
   [:invitation-token {:optional true} auth/schema:token]])

(sv/defmethod ::login-with-ldap
  "Performs the authentication using LDAP backend. Only works if LDAP
  is properly configured and enabled with `login-with-ldap` flag."
  {::rpc/auth false
   ::doc/added "1.15"
   ::doc/module :auth
   ::sm/params schema:login-with-ldap}
  [{:keys [::ldap/provider ::db/pool] :as cfg} params]
  (when-not provider
    (ex/raise :type :restriction
              :code :ldap-not-initialized
              :hint "ldap auth provider is not initialized"))

  (let [email    (profile/clean-email (:email params))
        account  (profile/get-profile-by-email pool email)]

    ;; The profile resolved from the typed email is used only for lockout
    ;; checks. It MUST NOT be used to bind the session: the session is
    ;; always bound to the identity verified by the LDAP directory.
    (when account
      (let [result (login-lockout/locked? cfg (:id account))]
        (when (:locked? result)
          (ex/raise :type :rate-limit
                    :code :account-locked
                    :hint "account locked due to too many failed login attempts"
                    :ttl (:ttl result)))))

    (let [info (ldap/authenticate provider params)]
      (when-not info
        (let [result (when account
                       (login-lockout/record-failed-attempt! cfg (:id account)))]
          (if (and result (:locked? result))
            (ex/raise :type :rate-limit
                      :code :account-locked
                      :hint "account locked due to too many failed login attempts"
                      :ttl (:ttl result))
            (ex/raise :type :validation
                      :code :wrong-credentials))))

      (let [profile (login-or-register cfg info)]

        (when (:is-blocked profile)
          (ex/raise :type :restriction
                    :code :profile-blocked))

        (login-lockout/clear-attempts! cfg (:id profile))

        (if-let [token (:invitation-token params)]
          ;; If invitation token comes in params, this is because the
          ;; user comes from team-invitation process; in this case,
          ;; regenerate token and send back to the user a new invitation
          ;; token (and mark current session as logged).
          (let [claims (tokens/verify cfg {:token token :iss :team-invitation})
                claims (assoc claims
                              :member-id  (:id profile)
                              :member-email (:email profile))
                token  (tokens/generate cfg claims)]
            (-> (profile/strip-private-attrs profile)
                (assoc :invitation-token token)
                (rph/with-transform (session/create-fn cfg profile))
                (rph/with-meta {::audit/props (:props profile)
                                ::audit/profile-id (:id profile)})))

          (-> (profile/strip-private-attrs profile)
              (rph/with-transform (session/create-fn cfg profile))
              (rph/with-meta {::audit/props (:props profile)
                              ::audit/profile-id (:id profile)})))))))

(defn- login-or-register
  [cfg info]
  (when (ctp/dingtalk-placeholder-email? (:email info))
    (ex/raise :type :restriction :code :email-domain-is-not-allowed))
  (db/tx-run! cfg
              (fn [{:keys [::db/conn] :as cfg}]
                (or (some->> (:email info)
                             (profile/clean-email)
                             (profile/get-profile-by-email conn))
                    (->> (assoc info :is-active true :is-demo false)
                         (auth/create-profile cfg)
                         (auth/create-profile-rels cfg)
                         (profile/strip-private-attrs))))))
