;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.auth
  (:require
   [app.auth :as auth]
   [app.auth.login-lockout :as login-lockout]
   [app.auth.oidc :as oidc]
   [app.auth.passwords :as passwords]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.email :as eml]
   [app.email.blacklist :as email.blacklist]
   [app.email.whitelist :as email.whitelist]
   [app.http :as-alias http]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.media :as media]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.profile :as profile]
   [app.rpc.commands.teams :as teams]
   [app.rpc.commands.teams-invitations :as teams-invitations]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.setup :as-alias setup]
   [app.storage :as sto]
   [app.tokens :as tokens]
   [app.util.services :as sv]
   [cuerdas.core :as str]))

(def schema:password
  [::sm/word-string {:max 500}])

(def schema:token
  [::sm/word-string {:max 6000}])

(def ^:private penpot-backend
  "Auth backend identifier for the password flow."
  "penpot")

(defn- elapsed-verify-threshold?
  [profile]
  (let [elapsed (ct/diff (:modified-at profile) (ct/now))
        verify-threshold (cf/get :email-verify-threshold)]
    (pos? (compare elapsed verify-threshold))))

;; ---- COMMAND: login with password

(defn login-with-password
  [cfg {:keys [email password] :as params}]

  (when-not (or (contains? cf/flags :login)
                (contains? cf/flags :login-with-password))
    (ex/raise :type :restriction
              :code :login-disabled
              :hint "login is disabled"))

  (letfn [(check-password [cfg profile password]
            (if (= (:password profile) "!")
              (ex/raise :type :validation
                        :code :account-without-password
                        :hint "the current account does not have password")
              (let [result (auth/verify-password password (:password profile))]
                (when (:update result)
                  (l/trc :hint "updating profile password"
                         :id (str (:id profile))
                         :email (:email profile))
                  (profile/update-profile-password! cfg (assoc profile :password password)))
                (:valid result))))

          (validate-profile [cfg profile]
            (when-not profile
              (ex/raise :type :validation
                        :code :wrong-credentials))
            (when-not (:is-active profile)
              (ex/raise :type :validation
                        :code :wrong-credentials))
            (when (:is-blocked profile)
              (ex/raise :type :restriction
                        :code :profile-blocked
                        :hint "profile is marked as blocked"))
            (let [result (login-lockout/locked? cfg (:id profile))]
              (when (:locked? result)
                (ex/raise :type :rate-limit
                          :code :account-locked
                          :hint "account locked due to too many failed login attempts"
                          :ttl (:ttl result))))
            (when-not (check-password cfg profile password)
              (let [result (login-lockout/record-failed-attempt! cfg (:id profile))]
                (if (and result (:locked? result))
                  (ex/raise :type :rate-limit
                            :code :account-locked
                            :hint "account locked due to too many failed login attempts"
                            :ttl (:ttl result))
                  (ex/raise :type :validation
                            :code :wrong-credentials))))
            profile)

          (login [{:keys [::db/conn] :as cfg}]
            (let [profile    (->> (profile/clean-email email)
                                  (profile/get-profile-by-email conn)
                                  (validate-profile cfg)
                                  (profile/strip-private-attrs))

                  invitation (when-let [token (:invitation-token params)]
                               (tokens/verify cfg {:token token :iss :team-invitation}))

                  ;; If invitation member-id does not matches the profile-id, we just proceed to ignore the
                  ;; invitation because invitations matches exactly; and user can't login with other email and
                  ;; accept invitation with other email
                  response   (if (and (some? invitation) (= (:id profile) (:member-id invitation)))
                               {:invitation-token (:invitation-token params)}
                               (assoc profile :is-admin (let [admins (cf/get :admins)]
                                                          (contains? admins (:email profile)))))]
              (login-lockout/clear-attempts! cfg (:id profile))
              (-> response
                  (rph/with-transform (session/create-fn cfg profile))
                  (rph/with-meta {::audit/props (audit/profile->props profile)
                                  ::audit/profile-id (:id profile)}))))]

    (db/tx-run! cfg login)))

(def schema:login-with-password
  [:map {:title "login-with-password"}
   [:email ::sm/email]
   [:password schema:password]
   [:invitation-token {:optional true} schema:token]])

(sv/defmethod ::login-with-password
  "Performs authentication using penpot password."
  {::rpc/auth false
   ::doc/added "1.15"
   ::climit/id :auth/global
   ::sm/params schema:login-with-password}
  [cfg params]
  (login-with-password cfg params))

;; ---- COMMAND: Logout

(def ^:private schema:logout
  [:map {:title "logoug"}
   [:profile-id {:optional true} ::sm/uuid]])

(sv/defmethod ::logout
  "Clears the authentication cookie and logout the current session."
  {::rpc/auth false
   ::doc/changes [["2.1" "Now requires profile-id passed in the body"]]
   ::doc/added "1.0"
   ::sm/params schema:logout}
  [cfg params]
  (if (= (:profile-id params)
         (::rpc/profile-id params))
    (let [{:keys [claims]}
          (rph/get-auth-data params)

          provider
          (some->> (get claims :sso-provider-id)
                   (oidc/get-provider cfg))

          response
          (if (and provider (:logout-uri provider))
            (let [params {"logout_hint" (get claims :sso-session-id)
                          "client_id" (get provider :client-id)
                          "post_logout_redirect_uri" (str (cf/get :public-uri))}
                  uri    (-> (u/uri (:logout-uri provider))
                             (assoc :query (u/map->query-string params)))]
              {:redirect-uri uri})
            {})]

      (rph/with-transform response (session/delete-fn cfg)))
    {}))

;; ---- COMMAND: Recover Profile

(defn recover-profile
  [{:keys [::db/conn] :as cfg} {:keys [token password]}]
  (letfn [(validate-token [token]
            (let [tdata (tokens/verify cfg {:token token :iss :password-recovery})]
              (:profile-id tdata)))

          (update-password [conn profile-id]
            (let [profile (db/update! conn :profile
                                      {:password (auth/derive-password password) :is-active true}
                                      {:id profile-id :deleted-at nil}
                                      {::db/return-keys [:id :email :fullname]})]
              (when-not (:id profile)
                (ex/raise :type :not-found :code :object-not-found :hint "not found"))
              profile))]

    (passwords/validate-password password)

    (let [profile (some->> (validate-token token)
                           (update-password conn))]
      (when profile
        ;; Recovery must revoke every existing session: a previously
        ;; captured cookie otherwise keeps working after the password
        ;; change (GHSA-3j2p-qr45-q365). Runs inside the same transaction
        ;; as the password update (::db/transaction true).
        (session/invalidate-all cfg (:id profile))
        (login-lockout/clear-attempts! cfg (:id profile))
        (eml/send-template cfg {::eml/reuse-conn true
                                ::eml/template "password-changed"
                                :public-uri (cf/get :public-uri)
                                :to (:email profile)
                                :name (:fullname profile)})))

    nil))

(def schema:recover-profile
  [:map {:title "recover-profile"}
   [:token schema:token]
   [:password schema:password]])

(sv/defmethod ::recover-profile
  {::rpc/auth false
   ::doc/added "1.15"
   ::sm/params schema:recover-profile
   ::climit/id :auth/global
   ::db/transaction true}
  [cfg params]
  (recover-profile cfg params))

;; ---- COMMAND: Prepare Register

(defn- check-registration-flags
  "The `:backend` is the one embedded in the verified
  `:prepared-register` token: the password flow backend, one of the
  `oidc/oidc-provider-types` backends for SSO flows, or any other
  value, which is rejected loudly."
  [backend invitation]
  (cond
    (= backend penpot-backend)
    (do
      (when-not (contains? cf/flags :login-with-password)
        (ex/raise :type :restriction
                  :code :registration-disabled
                  :hint "registration disabled"))

      (when-not (or (contains? cf/flags :registration)
                    (some? invitation))
        (ex/raise :type :restriction
                  :code :registration-disabled
                  :hint "registration disabled")))

    (contains? oidc/oidc-provider-types backend)
    ;; SSO backends share the OIDC callback gate
    ;; (`oidc/sso-registration-allowed?`): registration is allowed with
    ;; `:registration` or `:oidc-registration`, without requiring
    ;; password login. An invitation token is a substitute for the
    ;; flags, as in the password flow.
    (when-not (or (oidc/sso-registration-allowed?)
                  (some? invitation))
      (ex/raise :type :restriction
                :code :registration-disabled
                :hint "registration disabled"))

    :else
    (ex/raise :type :validation
              :code :invalid-token
              :hint "unsupported registration backend")))

(defn- check-registration-invitation
  "Verifies that the invitation is still active. No-op unless a live
  invitation is required: a backend whose registration flags do not
  allow public registration, with an invitation at hand."
  [cfg backend invitation lock-invitation?]
  (let [flag-allows? (if (= backend penpot-backend)
                       (contains? cf/flags :registration)
                       (oidc/sso-registration-allowed?))]
    (when (and (some? invitation)
               (not flag-allows?))
      (let [opts (when lock-invitation? {::db/for-update true})]
        (when (nil? (teams-invitations/active-invitation cfg invitation opts))
          (ex/raise :type :validation
                    :code :invalid-token
                    :hint "no active invitation associated with the token"))))))

(defn- check-registration
  "Shared registration gate (register-profile and prepare-register):
  validates the flags, the invitation email and the team invitation
  row in order."
  [cfg backend invitation email lock-invitation?]
  (check-registration-flags backend invitation)
  (when (and (some? invitation)
             (not= (profile/clean-email (:member-email invitation))
                   (profile/clean-email email)))
    (ex/raise :type :restriction
              :code :email-does-not-match-invitation
              :hint "email should match the invitation"))
  (check-registration-invitation cfg backend invitation lock-invitation?))

(defn- validate-register-attempt!
  [cfg params]
  (let [invitation? (contains? params :invitation-token)
        invitation (when invitation?
                     (tokens/verify cfg
                                    {:token (:invitation-token params)
                                     :iss :team-invitation}))]

    (check-registration cfg penpot-backend invitation (:email params) false))

  (when (and (email.blacklist/enabled? cfg)
             (email.blacklist/contains? cfg (:email params)))
    (ex/raise :type :restriction
              :code :email-domain-is-not-allowed
              :hint "email domain in blacklist"))

  (when (and (email.whitelist/enabled? cfg)
             (not (email.whitelist/contains? cfg (:email params))))
    (ex/raise :type :restriction
              :code :email-domain-is-not-allowed
              :hint "email domain not in whitelist"))

  ;; Perform a basic validation of email & password
  (when (= (str/lower (:email params))
           (str/lower (:password params)))
    (ex/raise :type :validation
              :code :email-as-password
              :hint "you can't use your email as password"))

  ;; Validate password strength against common password dictionary
  (passwords/validate-password (:password params))

  (when (eml/has-bounce-reports? cfg (:email params))
    (ex/raise :type :restriction
              :code :email-has-permanent-bounces
              :email (:email params)
              :hint "email has bounce reports"))

  (when (eml/has-complaint-reports? cfg (:email params))
    (ex/raise :type :restriction
              :code :email-has-complaints
              :email (:email params)
              :hint "email has complaint reports")))

(defn prepare-register
  [{:keys [::db/pool] :as cfg} {:keys [fullname email] :as params}]

  (validate-register-attempt! cfg params)

  (let [email   (profile/clean-email email)
        profile (profile/get-profile-by-email pool email)
        fullname (d/normalize-string fullname)]

    ;; SECURITY: refuse to issue a prepared-register token when an active
    ;; profile already exists for this email.
    ;;
    ;; Active accounts must use the standard login flow; existing-but-
    ;; not-yet-active profiles fall through to the duplicate-detection branch in
    ;; `register-profile`, which never creates a session.
    (when (and (some? profile)
               (true? (:is-active profile)))
      (ex/raise :type :validation
                :code :email-already-exists
                :hint "email already exists"))

    (let [props  (-> (audit/extract-utm-params params)
                     (cond-> (:accept-newsletter-updates params)
                       (assoc :newsletter-updates true)))
          ;; SECURITY: do NOT embed `:profile-id` of an existing
          ;; profile into the prepared-register JWE. Doing so would
          ;; let an anonymous caller, in possession of a valid
          ;; team-invitation JWE, ask `register-profile` to load that
          ;; profile by id and mint a session for it without password
          ;; verification. `register-profile` independently re-detects
          ;; duplicates by email and handles them in the
          ;; "repeated-registry" branch.
          params {:email email
                  :fullname fullname
                  :password (:password params)
                  :invitation-token (:invitation-token params)
                  :backend penpot-backend
                  :iss :prepared-register
                  :exp (ct/in-future {:days 7})
                  :props props}
          params (d/without-nils params)
          token  (tokens/generate cfg params)]

      (-> {:token token}
          (with-meta {::audit/profile-id uuid/zero})))))

(def schema:prepare-register-profile
  [:map {:title "prepare-register-profile"}
   [:fullname ::sm/text]
   [:email ::sm/email]
   [:password schema:password]
   [:accept-newsletter-updates {:optional true} :boolean]
   [:invitation-token {:optional true} schema:token]])

(sv/defmethod ::prepare-register-profile
  {::rpc/auth false
   ::doc/added "1.15"
   ::sm/params schema:prepare-register-profile}
  [cfg params]
  (prepare-register cfg params))

;; ---- COMMAND: Register Profile

(defn import-profile-picture
  [cfg uri]
  (try
    (let [storage (sto/resolve cfg)
          input   (media/download-image cfg uri)]
      (if (= "image/svg+xml" (:mtype input))
        ;; The avatar is always rendered as an image, so an SVG would only
        ;; add the risk of storing live markup: it is not allowed here.
        (do
          (l/wrn :hint "ignoring svg profile picture" :uri uri)
          nil)

        (let [input   (media/run cfg {:cmd :info :input input})
              hash    (sto/calculate-hash (:path input))
              content (-> (sto/content (:path input) (:size input))
                          (sto/wrap-with-hash hash))
              sobject (sto/put-object! storage {::sto/content content
                                                ::sto/deduplicate? true
                                                :bucket "profile"
                                                :content-type (:mtype input)})]
          (:id sobject))))
    (catch Throwable cause
      (l/wrn :hint "unable to import profile picture"
             :uri uri
             :cause cause)
      nil)))

(def ^:private default-renderer-new-profiles
  "Renderer stored on new profiles. Profiles without one fall back to SVG."
  :wasm)

(defn create-profile
  "Create the profile entry on the database with limited set of input
  attrs (all the other attrs are filled with default values)."
  [{:keys [::db/conn] :as cfg} {:keys [email] :as params}]
  (let [id        (or (:id params) (uuid/next))
        props     (-> (:props params)
                      (update :renderer d/nilv default-renderer-new-profiles)
                      (merge {:viewed-tutorial? false
                              :viewed-walkthrough? false
                              :nudge {:big 10 :small 1}
                              :release-notes-viewed (:main cf/version)}))

        password  (or (:password params) "!")

        locale    (:locale params)
        locale    (when (and (string? locale) (not (str/blank? locale)))
                    locale)

        backend   (:backend params penpot-backend)
        is-demo   (:is-demo params false)
        is-muted  (:is-muted params false)
        is-active (:is-active params false)
        theme     (:theme params nil)
        email     (str/lower email)
        fullname  (d/normalize-string (:fullname params))
        locale    (d/normalize-string locale)
        theme     (some-> theme d/normalize-string not-empty)

        photo-id  (some->> (or (:oidc/picture props)
                               (:google/picture props)
                               (:github/picture props)
                               (:gitlab/picture props))
                           (import-profile-picture cfg))

        params    {:id id
                   :fullname fullname
                   :email email
                   :auth-backend backend
                   :lang locale
                   :password password
                   :deleted-at (:deleted-at params)
                   :props (db/tjson props)
                   :theme theme
                   :photo-id photo-id
                   :is-active is-active
                   :is-muted is-muted
                   :is-demo is-demo}]

    (try
      (-> (db/insert! conn :profile params)
          (profile/decode-row))
      (catch org.postgresql.util.PSQLException cause
        (if (db/duplicate-key-error? cause)
          (ex/raise :type :validation
                    :code :email-already-exists
                    :hint "email already exists"
                    :cause cause)
          (throw cause))))))

(defn create-profile-rels
  ([cfg profile]
   (create-profile-rels cfg profile {}))
  ([{:keys [::db/conn] :as cfg} {:keys [id] :as profile}
    {:keys [actor-id]}]
   (assert (db/connection-map? cfg)
           "expected cfg with valid connection")
   (let [features (cfeat/get-enabled-features cf/flags)
         team     (teams/create-team cfg
                                     {:profile-id id
                                      :name "Default"
                                      :features features
                                      :is-default true}
                                     {:actor-id (or actor-id id)
                                      :emit-team-event true})]
     (-> (db/update! conn :profile
                     {:default-team-id (:id team)
                      :default-project-id  (:default-project-id team)}
                     {:id id}
                     {::db/return-keys true})
         (profile/decode-row)))))

(defn send-email-verification!
  ([cfg profile] (send-email-verification! cfg profile nil))
  ([cfg profile invitation-token]
   (let [vclaims (cond-> {:iss :verify-email
                          :exp (ct/in-future "72h")
                          :profile-id (:id profile)
                          :email (:email profile)}
                   ;; If the user registered through a team-invitation flow but
                   ;; their profile is not yet active, we carry the invitation
                   ;; token inside the verify-email JWE so the team-invitation
                   ;; flow can resume after the user clicks the email link.
                   (some? invitation-token)
                   (assoc :invitation-token invitation-token))
         vtoken  (tokens/generate cfg vclaims)
         ;; NOTE: this token is mainly used for possible complains
         ;; identification on the sns webhook
         ptoken  (tokens/generate cfg
                                  {:iss :profile-identity
                                   :profile-id (:id profile)
                                   :exp (ct/in-future {:days 30})})]
     (eml/send-template cfg {::eml/reuse-conn true
                             ::eml/template "register"
                             :public-uri (cf/get :public-uri)
                             :to (:email profile)
                             :name (:fullname profile)
                             :token vtoken
                             :extra-data ptoken}))))

(def ^:private schema:prepared-register-claims
  [:map {:title "PreparedRegisterClaims"}
   [:backend ::sm/text]
   [:email ::sm/email]])

(def ^:private valid-prepared-register-claims?
  (sm/lazy-validator schema:prepared-register-claims))

(defn- strip-sso-props
  "Remove props written by SSO providers from a profile props map."
  [props]
  (into {}
        (remove (fn [[k _]]
                  (and (keyword? k)
                       (contains? oidc/oidc-provider-types (namespace k)))))
        props))

(defn- same-registrant?
  "True when a repeated registration brings the credentials the existing
  profile already holds: the same password, or the same subject of the
  same SSO provider."
  [profile backend claims]
  (cond
    (= backend penpot-backend)
    (let [password (:password profile)]
      (and (= penpot-backend (:auth-backend profile))
           (string? password)
           (not= password "!")
           (string? (:password claims))
           (true? (:valid (auth/verify-password (:password claims) password)))))

    (contains? oidc/oidc-provider-types backend)
    (let [subject-key  (keyword backend (if (= "github" backend) "id" "sub"))
          provider-key (keyword backend "provider-id")
          stored-sub   (get-in profile [:props subject-key])
          claims-sub   (get-in claims [:props subject-key])
          stored-pid   (get-in profile [:props provider-key])
          claims-pid   (get-in claims [:props provider-key])]
      (and (= backend (:auth-backend profile))
           (some? stored-sub)
           (some? claims-sub)
           (some? stored-pid)
           (some? claims-pid)
           (= (str stored-sub) (str claims-sub))
           (= (str stored-pid) (str claims-pid))))

    :else
    false))

(defn register-profile
  [{:keys [::db/conn] :as cfg} {:keys [token] :as params}]
  (let [claims     (tokens/verify cfg {:token token :iss :prepared-register})
        _          (when-not (valid-prepared-register-claims? claims)
                     (ex/raise :type :validation
                               :code :invalid-token
                               :hint "prepared-register token contains unexpected data"))
        backend    (:backend claims)
        invitation (when-let [token (:invitation-token claims)]
                     (tokens/verify cfg {:token token :iss :team-invitation}))
        _          (check-registration cfg backend invitation (:email claims) true)
        params     (cond-> claims
                     (:accept-newsletter-updates params)
                     (update :props assoc :newsletter-updates true))

        profile    (or (profile/get-profile-by-email conn (:email claims))
                       (let [is-active (or (boolean (:is-active claims))
                                           (boolean (:email-verified claims))
                                           (not (contains? cf/flags :email-verification)))
                             params    (-> params
                                           (assoc :is-active is-active)
                                           (update :password auth/derive-password))
                             profile   (->> (create-profile cfg params)
                                            (create-profile-rels cfg))]
                         (vary-meta profile assoc :created true)))

        created?   (-> profile meta :created true?)

        props      (cond-> (audit/profile->props profile)
                     :always  (assoc :from-invitation (some? invitation))
                     created? (assoc :renderer-default (-> profile :props :renderer)))]

    (cond
      ;; When profile is blocked, we just ignore it and return plain data
      (:is-blocked profile)
      (do
        (l/wrn :hint "register attempt for already blocked profile"
               :profile-id (str  (:id profile))
               :profile-email (:email profile))
        (rph/with-meta {:id (:id profile)
                        :email (:email profile)}
          {::audit/replace-props props
           ::audit/context {:action "ignore-because-blocked"}
           ::audit/profile-id (:id profile)
           ::audit/name "register-profile-retry"}))

      ;; A profile was just created in this call. Invitation handling is a
      ;; sub-case of "newly created profile": we never honor invitations for
      ;; pre-existing profiles via this anonymous RPC. The split below mirrors
      ;; the non-invitation branches but threads the invitation through the
      ;; appropriate path:
      ;;
      ;;   - active     + matching invitation → mint session and
      ;;     return :invitation-token. The frontend redirects to
      ;;     :auth-verify-token, which immediately accepts the
      ;;     invitation.
      ;;   - active     + no/mismatched invitation → mint session.
      ;;     New profile, no further action.
      ;;   - not-active + matching invitation → send the
      ;;     verify-email mail with the invitation token EMBEDDED
      ;;     into the verify-email JWE. No session yet. When the
      ;;     user clicks the link, verify-token activates the
      ;;     profile, mints a session, and propagates the
      ;;     invitation token to the frontend so it can complete
      ;;     the team-invitation flow.
      ;;   - not-active + no/mismatched invitation → standard
      ;;     "check your email" verification flow.
      created?
      (let [accept-invitation? (and (some? invitation)
                                    (= (:email profile)
                                       (:member-email invitation)))
            props             (assoc props :activation
                                     (if (:is-active profile)
                                       "immediate"
                                       "email-verification"))]
        (cond
          (and (:is-active profile) accept-invitation?)
          (let [invitation (assoc invitation :member-id (:id profile))
                token      (tokens/generate cfg invitation)]
            (-> {:id (:id profile)
                 :email (:email profile)
                 :invitation-token token}
                (rph/with-transform (session/create-fn cfg profile claims))
                (rph/with-meta {::audit/replace-props props
                                ::audit/profile-id (:id profile)})))

          (:is-active profile)
          (-> (profile/strip-private-attrs profile)
              (rph/with-transform (session/create-fn cfg profile claims))
              (rph/with-meta
                {::audit/replace-props props
                 ::audit/profile-id (:id profile)}))

          :else
          (do
            (when-not (eml/has-reports? conn (:email profile))
              (send-email-verification! cfg profile
                                        (when accept-invitation?
                                          (:invitation-token params))))

            (-> {:id (:id profile)
                 :email (:email profile)}
                (rph/with-meta
                  {::audit/replace-props props
                   ::audit/profile-id (:id profile)})))))

      ;; When email verification is disabled and an inactive profile already
      ;; exists, reject the registration — the email is already taken.
      (not (contains? cf/flags :email-verification))
      (ex/raise :type :validation
                :code :email-already-exists)

      :else
      (let [elapsed?           (elapsed-verify-threshold? profile)
            reports?           (eml/has-reports? conn (:email profile))
            action             (if reports?
                                 "ignore-because-complaints"
                                 (if elapsed?
                                   "resend-email-verification"
                                   "ignore"))
            now                (ct/now)
            resend?            (= action "resend-email-verification")
            clear-credentials? (and (or resend? (= action "ignore"))
                                    (not (:is-active profile))
                                    (not (same-registrant? profile backend claims)))
            [profile cleared?] (if clear-credentials?
                                 (let [cleared-props (strip-sso-props (:props profile))
                                       params        (cond-> {:password "!"
                                                              :auth-backend penpot-backend
                                                              :props (db/tjson cleared-props)}
                                                       resend?
                                                       (assoc :modified-at now))
                                       result        (db/update! conn :profile
                                                                 params
                                                                 {:id (:id profile)
                                                                  :is-active false})]
                                   (if (pos? (db/get-update-count result))
                                     [(cond-> (assoc profile
                                                     :password "!"
                                                     :auth-backend penpot-backend
                                                     :props cleared-props)
                                        resend?
                                        (assoc :modified-at now))
                                      true]
                                     [profile false]))
                                 [profile false])]

        (l/wrn :hint "repeated registry detected"
               :profile-id (str (:id profile))
               :profile-email (:email profile)
               :context-action action)

        (when resend?
          (when-not cleared?
            (db/update! conn :profile
                        {:modified-at now}
                        {:id (:id profile)}))
          (send-email-verification! cfg profile))

        (rph/with-meta {:email (:email profile)
                        :id (:id profile)}
          {::audit/replace-props (audit/profile->props profile)
           ::audit/context {:action action}
           ::audit/profile-id (:id profile)
           ::audit/name "register-profile-retry"})))))

(def schema:register-profile
  [:map {:title "register-profile"}
   [:token schema:token]
   [:accept-newsletter-updates {:optional true} :boolean]])

(sv/defmethod ::register-profile
  {::rpc/auth false
   ::doc/added "1.15"
   ::sm/params schema:register-profile
   ::climit/id :auth/global}
  [cfg params]
  (db/tx-run! cfg register-profile params))

;; ---- COMMAND: Request Profile Recovery

(defn- request-profile-recovery
  [{:keys [::db/conn] :as cfg} {:keys [email] :as params}]
  (letfn [(create-recovery-token [{:keys [id] :as profile}]
            (let [token (tokens/generate cfg
                                         {:iss :password-recovery
                                          :exp (ct/in-future "15m")
                                          :profile-id id})]
              (assoc profile :token token)))

          (send-email-notification [profile]
            (let [ptoken (tokens/generate cfg
                                          {:iss :profile-identity
                                           :profile-id (:id profile)
                                           :exp (ct/in-future {:days 30})})]
              (eml/send-template cfg {::eml/reuse-conn true
                                      ::eml/template "password-recovery"
                                      :public-uri (cf/get :public-uri)
                                      :to (:email profile)
                                      :token (:token profile)
                                      :name (:fullname profile)
                                      :extra-data ptoken})
              nil))]

    (let [profile (->> (profile/clean-email email)
                       (profile/get-profile-by-email conn))]

      (cond
        (not profile)
        (l/wrn :hint "attempt of profile recovery: no profile found"
               :profile-email email)

        (not (eml/allow-send-emails? conn profile))
        (l/wrn :hint "attempt of profile recovery: profile is muted"
               :profile-id (str (:id profile))
               :profile-email (:email profile))

        (eml/has-bounce-reports? conn (:email profile))
        (l/wrn :hint "attempt of profile recovery: email has bounces"
               :profile-id (str (:id profile))
               :profile-email (:email profile))

        (eml/has-complaint-reports? conn (:email profile))
        (l/wrn :hint "attempt of profile recovery: email has complaints"
               :profile-id (str (:id profile))
               :profile-email (:email profile))

        (not (elapsed-verify-threshold? profile))
        (l/wrn :hint "attempt of profile recovery: retry attempt threshold not elapsed"
               :profile-id (str (:id profile))
               :profile-email (:email profile))

        :else
        (do
          (db/update! conn :profile
                      {:modified-at (ct/now)}
                      {:id (:id profile)})
          (->> profile
               (create-recovery-token)
               (send-email-notification)))))))

(def schema:request-profile-recovery
  [:map {:title "request-profile-recovery"}
   [:email ::sm/email]])

(sv/defmethod ::request-profile-recovery
  {::rpc/auth false
   ::doc/added "1.15"
   ::sm/params schema:request-profile-recovery}
  [cfg params]
  (db/tx-run! cfg request-profile-recovery params))

;; --- COMMAND: get-sso-config

(defn- extract-domain
  "Extract the domain part from email"
  [email]
  (let [at (str/last-index-of email "@")]
    (when (and (>= at 0)
               (< at (dec (count email))))
      (-> (subs email (inc at))
          (str/trim)
          (str/lower)))))

(def ^:private schema:get-sso-provider
  [:map {:title "get-sso-config"}
   [:email ::sm/email]])

(def ^:private schema:get-sso-provider-result
  [:map {:title "SSOProvider"}
   [:id ::sm/uuid]])

(sv/defmethod ::get-sso-provider
  {::rpc/auth false
   ::doc/added "2.12"
   ::sm/params schema:get-sso-provider
   ::sm/result schema:get-sso-provider-result}
  [cfg {:keys [email]}]
  (when-let [domain (extract-domain email)]
    (when-let [config (db/get* cfg :sso-provider {:domain domain})]
      (select-keys config [:id]))))
