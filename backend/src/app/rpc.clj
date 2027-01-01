;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc
  (:require
   [app.auth :as-alias auth]
   [app.auth.ldap :as-alias ldap]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.spec :as us]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.jfr :as-alias jfr]
   [app.http :as-alias http]
   [app.http.access-token :as actoken]
   [app.http.client :as-alias http.client]
   [app.http.middleware :as mw]
   [app.http.security :as sec]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.main :as-alias main]
   [app.metrics :as mtx]
   [app.msgbus :as-alias mbus]
   [app.nitrate :as nitrate]
   [app.redis :as rds]
   [app.rpc.admin.perms :as admin.perms]
   [app.rpc.climit :as climit]
   [app.rpc.commands.teams :as teams]
   [app.rpc.cond :as cond]
   [app.rpc.doc :as doc]
   [app.rpc.helpers :as rph]
   [app.rpc.retry :as retry]
   [app.rpc.rlimit :as rlimit]
   [app.setup :as-alias setup]
   [app.storage :as-alias sto]
   [app.util.cache :as cache]
   [app.util.inet :as inet]
   [app.util.services :as sv]
   [clojure.set :as set]
   [clojure.spec.alpha :as s]
   [cuerdas.core :as str]
   [integrant.core :as ig]
   [yetti.request :as yreq]
   [yetti.response :as yres]))

(s/def ::profile-id ::us/uuid)

(defn- default-handler
  [_]
  (ex/raise :type :not-found))

(defn- handle-response-transformation
  [response request mdata]
  (reduce (fn [response transform-fn]
            (transform-fn request response))
          response
          (::response-transform-fns mdata)))

(defn- handle-before-comple-hook
  [response mdata]
  (doseq [hook-fn (::before-complete-fns mdata)]
    (ex/ignoring (hook-fn)))
  response)

(defn- handle-response
  [request result]
  (let [mdata    (meta result)
        response (if (fn? result)
                   (result request)
                   (let [result  (rph/unwrap result)
                         status  (or (::http/status mdata)
                                     (if (nil? result)
                                       204
                                       200))

                         headers (::http/headers mdata {})
                         headers (cond-> headers
                                   (and (yres/stream-body? result)
                                        (not (contains? headers "content-type")))
                                   (assoc "content-type" "application/octet-stream"))]

                     {::yres/status  status
                      ::yres/headers headers
                      ::yres/body    result}))]

    (-> response
        (handle-response-transformation request mdata)
        (handle-before-comple-hook mdata))))

(defn make-rpc-handler
  "Ring handler that dispatches cmd requests and convert between
  internal async flow into ring async flow."
  [methods]
  (let [methods (update-vals methods peek)]
    (fn [{:keys [path-params method] :as request}]
      (let [handler-name (:method-name path-params)
            etag         (yreq/get-header request "if-none-match")
            session-id   (yreq/get-header request "x-session-id")

            key-id       (get request ::http/auth-key-id)
            session-pid  (::session/profile-id request)
            token-pid    (::actoken/profile-id request)
            profile-id   (or session-pid
                             token-pid
                             (if key-id uuid/zero nil))

            ip-addr      (inet/parse-request request)

            data         (-> {}
                             (assoc ::handler-name handler-name)
                             (assoc ::ip-addr ip-addr)
                             (assoc ::request-at (ct/now))
                             (assoc ::request-id (uuid/next))
                             (assoc ::session-id (some-> session-id uuid/parse*))
                             (assoc ::cond/key etag)
                             (cond-> (uuid? profile-id)
                               (assoc ::profile-id profile-id))
                             (cond-> (uuid? session-pid)
                               (assoc ::auth-type :session))
                             (cond-> (and (not (uuid? session-pid))
                                          (uuid? token-pid))
                               (-> (assoc ::auth-type :token)
                                   (assoc ::token-perms (set (::actoken/perms request #{})))
                                   (assoc ::token-type (::actoken/type request))))
                             (cond-> key-id
                               (assoc ::auth-key-id key-id))
                             ;; Server-side only: request bodies cannot forge
                             ;; it (qualified keys are stripped before the
                             ;; merge). Upload maps are only trusted when they
                             ;; arrive over multipart.
                             (assoc ::is-multipart
                                    (str/starts-with?
                                     (str (yreq/get-header request "content-type"))
                                     "multipart/")))

            data         (with-meta data
                           {::http/request request})

            handler-fn   (get methods (keyword handler-name) default-handler)]

        (when (and (or (= method :get)
                       (= method :head))
                   (not (str/starts-with? handler-name "get-")))
          (ex/raise :type :restriction
                    :code :method-not-allowed
                    :hint "method not allowed for this request"))

        ;; FIXME: why we have this cond enabled here, we need to move it outside this handler
        (binding [cond/*enabled* true]
          (let [response (handler-fn data)]
            (handle-response request response)))))))

(defn- wrap-metrics
  "Wrap service method with metrics measurement."
  [{:keys [::mtx/metrics ::metrics-id]} f mdata]
  (let [labels (into-array String [(::sv/name mdata)])]
    (fn [cfg params]
      (let [tp (ct/tpoint)]
        (try
          (f cfg params)
          (finally
            (mtx/run! metrics
                      :id metrics-id
                      :val (inst-ms (tp))
                      :labels labels)))))))

(defn- wrap-authentication
  [_ f mdata]
  (let [required-auth?      (::auth mdata true)
        required-auth-type  (::auth-type mdata)
        required-token-type (::token-type mdata)
        required-perms      (into #{} (::perms mdata))]
    (fn [cfg params]
      (let [profile-id  (::profile-id params)
            auth-type   (::auth-type params)
            token-type  (::token-type params)
            token-perms (set (::token-perms params #{}))]
        (cond
          (and required-auth? (not (uuid? profile-id)))
          (ex/raise :type :authentication
                    :code :authentication-required
                    :hint "authentication required for this endpoint")

          (or (and (= required-auth-type :token)
                   (not= auth-type :token))
              (and required-token-type
                   (or (not= auth-type :token)
                       (not= required-token-type token-type)))
              (and (= token-type "mcp")
                   (not= required-token-type "mcp")))
          (ex/raise :type :authorization
                    :code :token-auth-required
                    :hint "access token authentication required for this endpoint")

          (and (seq required-perms)
               (not= auth-type :token))
          (ex/raise :type :authorization
                    :code :token-auth-required
                    :hint "access token authentication required for this endpoint")

          (and (seq required-perms)
               (not (set/subset? required-perms token-perms)))
          (ex/raise :type :authorization
                    :code :missing-perms
                    :hint "missing required permissions"
                    :required required-perms)

          :else
          (f cfg params))))))

;; Only the methods that declare `::db/transaction true` get a transaction;
;; every wrapper applied after this point in `wrap` runs outside it. That is
;; the case of `wrap-audit`: the event is written after the command commits,
;; so a failure there cannot roll the action back and the client gets an
;; error over committed work. Making the transaction the default for every
;; command, so the audit event can move inside it, is project P8 in TODO.md
;; and is out of scope here.
(defn- wrap-db-transaction
  [_ f mdata]
  (if (::db/transaction mdata)
    (fn [cfg params]
      (db/tx-run! cfg f params))
    f))

(defn- wrap-audit
  [_ f mdata]
  (if (or cf/webhooks-enabled?
          cf/audit-persist?
          cf/telemetry-enabled?)
    (if-not (::audit/skip mdata)
      (fn [cfg params]
        (let [result (f cfg params)]
          (->> (audit/prepare-rpc-event cfg mdata params result)
               (audit/submit cfg))
          result))
      f)
    f))

(defn- change-type
  "Returns the keyword naming the change type when the failing parameter is
  nested under `:changes` in an explainer path, or nil otherwise."
  [path]
  (when-let [idx (first (keep-indexed #(when (= :changes %2) %1) path))]
    (->> (drop (inc idx) path)
         (drop-while #(not (keyword? %)))
         first)))

(defn- validation-hint
  "Builds the stable hint of a `:params-validation` error. Reports group by
  this hint, so it names the method and the failing parameter or change type
  and never carries a value."
  [mdata explain]
  (let [method (some-> (::sv/name mdata) name)
        tag    (if (::schema-only-validation-error mdata)
                 (let [{:keys [path type]} (first (:errors explain))
                       ;; The extra key is the only instance key in a Malli schema path.
                       path (if (= type :malli.core/extra-key) (pop path) path)]
                   (some->> path (filter keyword?) last name))
                 (let [path (or (some-> explain :errors first :in)
                                (some-> explain first :in))]
                   (or (some-> (change-type path) name)
                       (some->> path (filter keyword?) first name))))]
    (cond
      (nil? method) "invalid request parameters"
      (nil? tag)    (str "invalid params for " method)
      :else         (str "invalid params for " method " (" tag ")"))))

(defn- wrap-params-validation
  [_ f mdata]
  (if-let [schema (::sm/params mdata)]
    (let [validate (sm/validator schema)
          explain  (sm/explainer schema)
          decode   (sm/decoder schema sm/json-transformer)
          encode   (sm/encoder schema sm/json-transformer)]
      (fn [cfg params]
        (let [request-params (-> params meta ::http/request :params decode)]
          (if (validate request-params)
            (let [merged (merge params (d/without-qualified request-params))]
              ;; Upload temp files are created server-side by the multipart
              ;; parser, so an upload map smuggled in a transit/JSON body can
              ;; point :path at any internal server file. Methods declare
              ;; their upload keys with ::multipart-only-params and they are
              ;; only accepted when ::is-multipart arrived server-side with
              ;; the request (request bodies cannot forge qualified keys).
              (when (some #(and (contains? merged %)
                                (not (::is-multipart merged)))
                          (::multipart-only-params mdata))
                (ex/raise :type :validation
                          :code :params-validation
                          :hint "upload requires multipart"))
              (let [result (f cfg merged)]
                (if (instance? clojure.lang.IObj result)
                  (vary-meta result assoc :encode/json encode)
                  result)))
            (let [explain (explain request-params)]
              (ex/raise :type :validation
                        :code :params-validation
                        :hint (validation-hint mdata explain)
                        ::ex/data (when-not (::schema-only-validation-error mdata)
                                    {::sm/explain explain})))))))
    f))


(defonce ^:private organization-sso-auth-cache
  (cache/create :expire "15m" :max-size 1024))

(defn invalidate-organization-sso-cache-by-organization!
  "Invalidates all organization-SSO authorization cache entries for the given organization-id."
  [organization-id]
  (cache/invalidate-if organization-sso-auth-cache #(= (:organization-id %) organization-id)))

(defonce ^:private organization-sso-exception-access-cache
  (cache/create :expire "15m" :max-size 1024))

(defn invalidate-organization-sso-cache-for-profile
  "Invalidates the organization-SSO authorization cache entries of one profile
  in one organization, so its next request is checked against Nitrate again.
  Used when the profile leaves the organization's SSO exceptions list, or the
  organization itself."
  [organization-id profile-id]
  (cache/invalidate organization-sso-exception-access-cache [profile-id organization-id])
  (cache/invalidate-if organization-sso-auth-cache
                       #(and (= (:organization-id %) organization-id)
                             (= (:profile-id %) profile-id))))

(defn- submit-sso-exception-access-event
  "Records that a profile on the organization's SSO exceptions list reached the
  organization's teams and files without SSO. It is recorded once per profile
  and organization every 15 minutes rather than on every request. A failure
  to record is logged, does not block the request, and is retried on the
  next request."
  [cfg request profile-id organization-id team-id]
  (cache/get organization-sso-exception-access-cache [profile-id organization-id]
             (fn [_]
               (try
                 (audit/submit cfg {:type "action"
                                    :name "organization-sso-exception-access"
                                    :profile-id profile-id
                                    :ip-addr (inet/parse-request request)
                                    :props (d/without-nils
                                            {:organization-id organization-id
                                             :team-id team-id})
                                    :context (audit/prepare-context-from-request request)})
                 true
                 (catch Throwable cause
                   (l/error :hint "unable to record organization SSO exception access"
                            :organization-id (str organization-id)
                            :cause cause)
                   nil)))))

(defn- wrap-nitrate-sso
  "Enforce Nitrate organization SSO authentication for RPC handlers.

   Resolves the organization/team context from request params:
   1. Explicit :organization-id param identifies the organization directly
   2. The team comes from the first available of: explicit :team-id, explicit
      :project-id -> lookup project.team_id, explicit :file-id -> lookup file's
      team via join, or the :id param dispatched by ::rpc/id-type metadata
      (:team, :project, or :file)

   Once the context is resolved, checks if the user is authorized within that organization's
   SSO session using nitrate/sso-session-authorized?, against the organization when it is
   known and against the team otherwise. The team is resolved either way, so the raised
   error can carry it. Authorized results are cached by [profile-id cache-ref] for 15
   minutes to avoid repeated lookups.

   Only activates when:
   - Nitrate flag is enabled
   - Endpoint requires authentication (::auth true by default)
   - Endpoint is not marked with ::nitrate/organization-sso false

   Raises :nitrate-sso-required error if user is not authorized in the organization.
   The error carries the resolved :organization-id and :team-id so the client can
   restart the SSO flow (via :check-nitrate-sso) instead of reporting a plain
   permission failure."
  [_ f mdata]
  (if (and (contains? cf/flags :admin-console)
           (::auth mdata true) ;; only for endpoints that needs auth
           (::nitrate/sso mdata true))
    (fn [cfg params]
      ;; Resolve team/project/file from explicit keys or from :id via metadata
      (let [profile-id      (::profile-id params)
            organization-id (uuid/coerce (:organization-id params))
            id-type         (::id-type mdata)
            id              (uuid/coerce (:id params))
            team-id         (or (uuid/coerce (:team-id params))
                                (when (= id-type :team) id))
            project-id      (or (uuid/coerce (:project-id params))
                                (when (= id-type :project) id))
            file-id         (or (uuid/coerce (:file-id params))
                                (when (= id-type :file) id))]
        (if (and profile-id
                 (or organization-id team-id project-id file-id))
          (let [cache-ref  (or organization-id team-id project-id file-id)

                cache-key  [profile-id cache-ref]
                cached     (cache/get organization-sso-auth-cache cache-key)
                result     (if (some? cached)
                             cached
                             ;; The team is resolved even when the organization is
                             ;; already known: the client needs it to restart the
                             ;; SSO flow without sending non-members through the
                             ;; organization's identity provider.
                             (let [team-id                  (or team-id
                                                                (when project-id
                                                                  (:team-id (db/get-by-id cfg :project project-id {:columns [:id :team-id]})))
                                                                (when file-id
                                                                  (:id (teams/get-team-for-file cfg file-id))))
                                   request                  (-> (meta params) (get ::http/request))
                                   {:keys [authorized sso exception]}
                                   (if organization-id
                                     (nitrate/sso-session-authorized? cfg organization-id nil profile-id request)
                                     (nitrate/sso-session-authorized? cfg nil team-id profile-id request))
                                   entry                    {:authorized      authorized
                                                             :organization-id (or (:organization-id sso) organization-id)
                                                             :team-id         team-id
                                                             :profile-id      profile-id}]
                               (when exception
                                 (submit-sso-exception-access-event cfg request profile-id
                                                                    (:organization-id entry) team-id))
                               (when authorized
                                 (cache/get organization-sso-auth-cache cache-key (constantly entry)))
                               entry))]
            (if (:authorized result)
              (f cfg params)
              (ex/raise :type :authentication
                        :code :nitrate-sso-required
                        :organization-id (:organization-id result)
                        :team-id (:team-id result)
                        :hint "organization SSO authentication required")))
          (f cfg params))))
    f))

(defn- wrap-admin-authentication
  [_ f mdata]
  (let [session-only? (::admin.perms/session-only mdata)
        required      (admin.perms/method-perm mdata)]
    (fn [cfg {:keys [::profile-id ::auth-type ::token-type ::token-perms] :as params}]
      (cond
        (not (uuid? profile-id))
        (ex/raise :type :authentication
                  :code :authentication-required
                  :hint "authentication required for this endpoint")

        (and (= auth-type :session)
             (contains? (::auth/superusers cfg) profile-id))
        (f cfg params)

        (and (not session-only?)
             (= auth-type :token)
             (= token-type "admin"))
        (if (contains? (set token-perms) required)
          (f cfg params)
          (ex/raise :type :authorization
                    :code :missing-perms
                    :hint "missing required permissions"
                    :required #{required}))

        :else
        (ex/raise :type :authorization
                  :code :superuser-required
                  :hint "superuser session required for this endpoint")))))

(defn- wrap
  [cfg f mdata]
  (as-> f $
    (wrap-db-transaction cfg $ mdata)
    (cond/wrap cfg $ mdata)
    (retry/wrap-retry cfg $ mdata)
    (climit/wrap cfg $ mdata)
    (wrap-metrics cfg $ mdata)
    (rlimit/wrap cfg $ mdata)
    (wrap-audit cfg $ mdata)
    (wrap-nitrate-sso cfg $ mdata)
    (wrap-params-validation cfg $ mdata)
    (if (= (::module cfg) "admin")
      (wrap-admin-authentication cfg $ mdata)
      (wrap-authentication cfg $ mdata))))

(defn- wrap-shared-key-authorization
  "Authorizes a shared-key caller against the method's `::allowed-shared-keys`.

  A management method declares the shared-key ids allowed to call it with
  `::allowed-shared-keys`. When the metadata is absent any configured shared key is
  accepted, preserving the previous behavior. When it is present and empty no
  key is accepted."
  [_ f mdata]
  (if (contains? mdata ::allowed-shared-keys)
    (let [allowed-keys (::allowed-shared-keys mdata)]
      (fn [cfg params]
        (if (contains? allowed-keys (::auth-key-id params))
          (f cfg params)
          (do
            (l/wrn :hint "shared key is not allowed for this method"
                   :handler-name (::handler-name params)
                   :key-id (::auth-key-id params))
            (ex/raise :type :authorization
                      :code :shared-key-not-allowed
                      :hint "shared key is not allowed for this method")))))
    f))

(defn- wrap-management
  [cfg f mdata]
  (as-> f $
    (wrap-db-transaction cfg $ mdata)
    (retry/wrap-retry cfg $ mdata)
    (climit/wrap cfg $ mdata)
    (wrap-metrics cfg $ mdata)
    (wrap-audit cfg $ mdata)
    (wrap-nitrate-sso cfg $ mdata)
    (wrap-params-validation cfg $ mdata)
    (wrap-authentication cfg $ mdata)
    ;; Outermost on purpose: a denied key never opens a transaction,
    ;; validates params or runs the method body.
    (wrap-shared-key-authorization cfg $ mdata)))

(defn- process-method
  [cfg wrap-fn [f mdata]]
  (l/trc :hint "add method" :module (::module cfg) :type (::type cfg) :name (::sv/name mdata))
  (let [f (wrap-fn cfg f mdata)
        k (keyword (::sv/name mdata))]
    [k [mdata (partial f cfg)]]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; API METHODS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- resolve-methods
  [cfg]
  (let [cfg (assoc cfg ::module "main" ::type "command" ::metrics-id :rpc-main-timing)]
    (->> (sv/scan-ns
          'app.rpc.commands.access-token
          'app.rpc.commands.audit
          'app.rpc.commands.auth
          'app.rpc.commands.feedback
          'app.rpc.commands.fonts
          'app.rpc.commands.binfile
          'app.rpc.commands.comments
          'app.rpc.commands.demo
          'app.rpc.commands.error-reports
          'app.rpc.commands.files
          'app.rpc.commands.files-create
          'app.rpc.commands.files-share
          'app.rpc.commands.files-update
          'app.rpc.commands.files-snapshot
          'app.rpc.commands.files-thumbnails
          'app.rpc.commands.jobs
          'app.rpc.commands.ldap
          'app.rpc.commands.management
          'app.rpc.commands.media
          'app.rpc.commands.nitrate
          'app.rpc.commands.plugins
          'app.rpc.commands.profile
          'app.rpc.commands.projects
          'app.rpc.commands.search
          'app.rpc.commands.teams
          'app.rpc.commands.teams-invitations
          'app.rpc.commands.verify-token
          'app.rpc.commands.viewer
          'app.rpc.commands.webhooks)
         (map (partial process-method cfg wrap))
         (into {}))))

(def ^:private schema:methods-params
  [:map {:title "methods-params"}
   ::session/manager
   ::http.client/client
   ::db/pool
   ::rds/pool
   ::mbus/msgbus
   ::sto/storage
   ::mtx/metrics
   [::ldap/provider [:maybe ::ldap/provider]]
   [::climit [:maybe ::climit]]
   [::rlimit [:maybe ::rlimit]]
   ::setup/props])

(defmethod ig/assert-key ::methods
  [_ params]
  (assert (sm/check schema:methods-params params)))

(defmethod ig/init-key ::methods
  [_ cfg]
  (let [cfg (d/without-nils cfg)]
    (resolve-methods cfg)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; MANAGEMENT METHODS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- resolve-management-methods
  [cfg]
  (let [cfg  (assoc cfg ::module "management" ::type "command" ::metrics-id :rpc-management-timing)
        mods (cond->> (list 'app.rpc.management.exporter
                            'app.rpc.management.jobs
                            'app.rpc.management.files)
               (contains? cf/flags :admin-console)
               (cons 'app.rpc.management.nitrate))]

    (->> (apply sv/scan-ns mods)
         (map (partial process-method cfg wrap-management))
         (into {}))))

(def ^:private schema:management-methods-params
  [:map {:title "management-methods-params"}
   ::session/manager
   ::http.client/client
   ::db/pool
   ::rds/pool
   ::mbus/msgbus
   ::sto/storage
   ::mtx/metrics
   ::setup/props])

(defmethod ig/assert-key ::management-methods
  [_ params]
  (assert (sm/check schema:management-methods-params params)))

(defmethod ig/init-key ::management-methods
  [_ cfg]
  (let [cfg (d/without-nils cfg)]
    (resolve-management-methods cfg)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; ADMIN METHODS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defmethod ig/assert-key ::admin-methods
  [_ params]
  (assert (sm/check [:map
                     [::auth/superusers [:set ::sm/uuid]]
                     ::db/pool
                     ::mtx/metrics
                     ::setup/props]
                    params)))

(defmethod ig/init-key ::admin-methods
  [_ cfg]
  (let [mods    (cond-> ['app.rpc.admin.team 'app.rpc.admin.tokens]
                  (some? (::jfr/service cfg)) (conj 'app.rpc.admin.jfr))
        methods (apply sv/scan-ns mods)
        cfg     (assoc cfg
                       ::module "admin"
                       ::type "command"
                       ::metrics-id :rpc-admin-timing
                       ::admin.perms/grantable (admin.perms/grantable-perms (map second methods)))]
    (into {} (map (partial process-method cfg wrap)) methods)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; ROUTES
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- redirect
  [href]
  (fn [_]
    {::yres/status 308
     ::yres/headers {"location" (str href)}}))

(def ^:private schema:methods
  [:map-of :keyword [:tuple :map ::sm/fn]])

(sm/register! ::methods schema:methods)

(def ^:private valid-methods?
  (sm/validator schema:methods))

(defmethod ig/assert-key ::routes
  [_ params]
  (assert (map? (::setup/shared-keys params)))
  (assert (db/pool? (::db/pool params)) "expect valid database pool")
  (assert (session/manager? (::session/manager params)) "expect valid session manager")
  (assert (valid-methods? (::methods params)) "expect valid methods map")
  (assert (valid-methods? (::management-methods params)) "expect valid methods map")
  (assert (valid-methods? (::admin-methods params)) "expect valid methods map"))

(defmethod ig/init-key ::routes
  [_ {:keys [::methods ::management-methods ::admin-methods ::setup/shared-keys] :as cfg}]
  ["/api"
   ["/management"
    ["/methods/:method-name"
     {:middleware [[mw/shared-key-auth shared-keys]
                   [session/authz cfg]]
      :handler (make-rpc-handler management-methods)}]

    (doc/routes :methods management-methods
                :label "management"
                :base-uri (cf/get-public-uri "api/management")
                :description "MANAGEMENT API")]

   ["/main"
    ["/methods/:method-name"
     {:middleware [[mw/cors]
                   [sec/client-header-check]
                   [session/authz cfg]
                   [actoken/authz (assoc cfg ::actoken/allow-mcp true)]]
      :handler (make-rpc-handler methods)}]

    (doc/routes :methods methods
                :label "main"
                :base-uri (cf/get-public-uri "api/main")
                :description "MAIN API")]

   ["/admin"
    ["/methods/:method-name"
     {:middleware [[sec/client-header-check]
                   [session/authz cfg]
                   [actoken/authz (assoc cfg ::actoken/allow-admin true)]]
      :handler (make-rpc-handler admin-methods)}]]

   ;; BACKWARD COMPATIBILITY
   ["/_doc" {:handler (redirect (cf/get-public-uri "api/main/doc"))}]
   ["/doc" {:handler (redirect (cf/get-public-uri "api/main/doc"))}]
   ["/openapi" {:handler (redirect (cf/get-public-uri "api/main/doc/openapi"))}]
   ["/openapi.join" {:handler (redirect (cf/get-public-uri "api/main/doc/openapi.json"))}]

   ["/rpc/command/:method-name"
    {:middleware [[mw/cors]
                  [sec/client-header-check]
                  [session/authz cfg]
                  [actoken/authz (assoc cfg ::actoken/allow-mcp true)]]
     :handler (make-rpc-handler methods)}]])
