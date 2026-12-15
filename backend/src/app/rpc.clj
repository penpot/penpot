;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc
  (:require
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
   [app.rpc.climit :as climit]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.projects :as projects]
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
        path   (or (some-> explain :errors first :in)
                   (some-> explain first :in))
        tag    (or (some-> (change-type path) name)
                   (some->> path (filter keyword?) first name))]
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
                        ::sm/explain explain))))))
    f))


(defonce ^:private organization-sso-policy-cache
  (cache/create :expire "15m" :max-size 1024))

(defonce ^:private organization-sso-policy-lock
  ;; Held to store a policy read and to record an invalidation, so no
  ;; invalidation falls between the check of a read and its store.
  (Object.))

(defonce ^:private organization-sso-policy-reads
  ;; One atom per policy read in flight, holding the predicates of the
  ;; invalidations made while it runs.
  (atom #{}))

(def ^:private sso-policy-load-attempts
  "How many times a policy read is restarted because an invalidation that
  names its team, organization, or profile was made while it ran, before
  the request fails as temporary."
  3)

(defn- invalidate-organization-sso-policies
  "Drops the cached policies that satisfy `pred`, and records `pred` in
  every policy read in flight, so a read whose policy satisfies it reads
  the policy anew instead of storing it. `pred` answers :unowned for a
  policy it matches only as one of a team in no organization with SSO."
  [pred]
  (locking organization-sso-policy-lock
    (doseq [invalidations @organization-sso-policy-reads]
      (swap! invalidations conj pred))
    (cache/invalidate-if organization-sso-policy-cache pred)))

(defn invalidate-organization-sso-cache-by-organization!
  "Invalidates the organization-SSO policy cache entries of the given
  organization-id, and those of the teams that Nitrate reported in no
  organization with SSO: a team of the organization is one of them until
  the organization configures SSO for the first time."
  [organization-id]
  (invalidate-organization-sso-policies
   (fn [entry]
     (let [entry-organization-id (:organization-id entry)]
       (cond
         (= organization-id entry-organization-id) true
         (nil? entry-organization-id)              :unowned)))))

(defn invalidate-organization-sso-cache-by-team
  "Invalidates the organization-SSO policy cache entries of the given team, so
  the next request this backend instance handles is checked against the
  organization that owns the team now. Used when the team joins or leaves an
  organization. Files and projects need none: the gate looks up the team
  that owns them on each request. Other backend instances keep their
  entries until they expire."
  [team-id]
  (invalidate-organization-sso-policies #(= (:team-id %) team-id)))

(defonce ^:private organization-sso-exception-access-cache
  (cache/create :expire "15m" :max-size 1024))

(defn invalidate-organization-sso-cache-for-profile
  "Invalidates the organization-SSO policy cache entries of one profile in one
  organization, so its next request is checked against Nitrate again. Used
  when the profile leaves the organization's SSO exceptions list, or the
  organization itself."
  [organization-id profile-id]
  (cache/invalidate organization-sso-exception-access-cache [profile-id organization-id])
  (invalidate-organization-sso-policies #(and (= (:organization-id %) organization-id)
                                              (= (:profile-id %) profile-id))))

(defn- submit-sso-exception-access-event
  "Records that a profile on the organization's SSO exceptions list reached the
  organization's teams and files without SSO. It is recorded once per profile
  and organization every 15 minutes rather than on every request. A failure
  to record is logged, does not block the request, and is retried on the
  next request. `team-id` is a delay, forced only when the event is
  recorded."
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
                                             :team-id (force team-id)})
                                    :context (audit/prepare-context-from-request request)})
                 true
                 (catch Throwable cause
                   (l/error :hint "unable to record organization SSO exception access"
                            :organization-id (str organization-id)
                            :cause cause)
                   nil)))))

(def ^:private sso-ref-types
  #{:team :project :file})

(def ^:private sso-resource-params
  "The params that name a team, project, or file by themselves, with the
  type of each, in the order the SSO gate checks them."
  [[:team-id :team]
   [:project-id :project]
   [:file-id :file]])

(def ^:private constraint-schema-types
  "The types of the schemas that constrain the params of a method in an
  :and without declaring keys."
  #{:fn ::sm/contains-any})

(defn- get-schema-keys
  "Returns the top-level keys that the params schema `schema` declares.
  Raises for a schema of a type whose keys it cannot read, so a method
  never loses its direct SSO references without notice."
  [schema]
  (let [schema (sm/schema schema)]
    (case (sm/type schema)
      :map
      (into #{} (map first) (sm/entries schema))

      (:and :or :merge)
      (into #{}
            (comp (remove (comp constraint-schema-types sm/type))
                  (mapcat get-schema-keys))
            (sm/children schema))

      (if (sm/ref? schema)
        (get-schema-keys (sm/deref schema))
        (ex/raise :type :internal
                  :code :unknown-params-schema
                  :hint (str "cannot read the keys of a params schema of type "
                             (sm/type schema)))))))

(defn- default-sso-access
  "Returns the access check of the `[type id]` reference of a method that
  declares none: whether the profile may read the resource, through the
  share link `share-id` too for a file when the request carries one."
  [[type id] share-id]
  (case type
    :team    (fn [cfg profile-id]
               (teams/has-read-permissions? cfg profile-id id))
    :project (fn [cfg profile-id]
               (projects/has-read-permissions? cfg profile-id id))
    :file    (if (some? share-id)
               (fn [cfg profile-id]
                 (files/has-read-permissions? cfg profile-id id share-id))
               (fn [cfg profile-id]
                 (files/has-read-permissions? cfg profile-id id)))))

(defn- default-sso-ref
  "Returns the parsed `[type id]` reference of a method that declares no
  access check for it. A project or a file is reached through the read
  permission on the team that owns it as well: the read permission on a
  file or a project in the trash fails, and a handler may reach the team
  through it and check only the team."
  [[type :as ref] share-id]
  {:ref         ref
   :access      (default-sso-access ref share-id)
   :team-access (not= :team type)})

(defn- parse-sso-ref
  "Parses one `[type id access]` reference that the ::rpc/sso-refs function
  of a method returns into a `{:ref [type id] :access fn}` map, or nil when
  the id is not a uuid."
  [share-id [type id access]]
  (when-not (contains? sso-ref-types type)
    (ex/raise :type :internal
              :code :invalid-sso-ref
              :hint (str "unknown SSO reference type: " type)))
  (when-let [id (uuid/coerce id)]
    (if (some? access)
      {:ref    [type id]
       :access access}
      (default-sso-ref [type id] share-id))))

(def ^:private sql:get-team-id-for-sso-file
  "SELECT p.team_id
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
    WHERE f.id = ?")

(defn- get-sso-team-id
  "Returns the team that owns the resource of a `[type id]` reference, or
  nil when the id names none. A soft-deleted row resolves too: whether the
  profile may still reach it is for the access check to say."
  [cfg [type id]]
  (case type
    :team    (:id (db/exec-one! cfg ["SELECT id FROM team WHERE id = ?" id]))
    :project (:team-id (db/exec-one! cfg ["SELECT team_id FROM project WHERE id = ?" id]))
    :file    (:team-id (db/exec-one! cfg [sql:get-team-id-for-sso-file id]))))

(def ^:private sql:get-team-ids-for-sso-files
  "SELECT f.id, p.team_id
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
    WHERE f.id = ANY(?)")

(defn- get-sso-team-ids-for-files
  "Returns a map from each of `file-ids` that names a file to the id of the
  team that owns it."
  [cfg file-ids]
  (db/run! cfg (fn [{:keys [::db/conn]}]
                 (->> (db/exec! conn [sql:get-team-ids-for-sso-files
                                      (db/create-array conn "uuid" file-ids)])
                      (into {} (map (juxt :id :team-id)))))))

(defn- get-sso-ref-teams
  "Resolves each of the parsed `refs` to the team that owns its resource,
  and returns `[team-id ref]` pairs in the order of `refs`, without the
  refs whose id names nothing. The teams of the files are read at once."
  [cfg refs]
  (let [file-ref?  (fn [{[type] :ref}] (= :file type))
        file-ids   (into [] (comp (filter file-ref?) (map (comp second :ref))) refs)
        file-teams (if (seq file-ids)
                     (get-sso-team-ids-for-files cfg file-ids)
                     {})]
    (into []
          (keep (fn [{[_ id :as ref] :ref :as sso-ref}]
                  (when-let [team-id (if (file-ref? sso-ref)
                                       (get file-teams id)
                                       (get-sso-team-id cfg ref))]
                    [team-id sso-ref])))
          refs)))

(defn- check-sso-ref-team
  "Returns true when the resource of the parsed `ref` still belongs to
  `team-id`, the team the gate resolved it to, or no longer exists. Raises
  :nitrate-unavailable when it moved to another team: its access check
  ran against where it is now, and the gate would check the team it left.
  The request fails as temporary, and the next one resolves the new team."
  [cfg {[type :as ref] :ref} team-id]
  (or (= :team type)
      (let [current (get-sso-team-id cfg ref)]
        (when (and (some? current) (not= team-id current))
          (ex/raise :type :nitrate-unavailable
                    :hint "a resource of the request moved to another team while it was checked"))
        true)))

(defn- sso-check
  "Returns `check` with :access, a function that runs the access check of
  its references, and :applies, the delayed result of that function."
  [check access]
  (assoc check
         :access  access
         :applies (delay (access))))

(defn- recheck-sso-access
  "Returns `check` with its access check to run again, for a check that
  did not apply."
  [{:keys [access] :as check}]
  (sso-check check access))

(defn- get-team-sso-checks
  "Builds one SSO check per team of the `[team-id ref]` pairs, in the order
  the teams first appear, so a team is looked up once however many of the
  resources of the request it owns. The check of a team applies when the
  profile may reach one of its resources. Its access check runs the reach
  of every resource of the team, not only until one passes, so each of
  them is read again, and one that moved to another team while the gate
  ran fails the request."
  [team-refs]
  (let [refs-by-team (group-by first team-refs)]
    (->> team-refs
         (map first)
         (distinct)
         (mapv (fn [team-id]
                 (sso-check {:team-id team-id}
                            (fn []
                              (reduce (fn [reached [_ {:keys [reach]}]]
                                        (or (reach) reached))
                                      false
                                      (get refs-by-team team-id)))))))))

(defn- organization-sso-check
  "Builds the SSO check of an organization the request names. It applies
  when the profile belongs to the organization or owns it. Its team, which
  the client needs to restart the SSO flow, is the first team that
  `resource-checks` let the profile reach."
  [cfg profile-id organization-id resource-checks]
  (sso-check {:organization-id organization-id
              :team-id         (delay (some (fn [{:keys [team-id applies]}]
                                              (when (force applies)
                                                team-id))
                                            resource-checks))}
             (fn []
               (nitrate/organization-access? cfg profile-id organization-id))))

(defn- get-sso-checks
  "Returns the SSO checks of a request, in the order the gate runs them:
  the organization the request names, then the teams that own the teams,
  projects, and files it reaches, each team once. See `wrap-nitrate-sso`
  for where they come from."
  [cfg profile-id params {:keys [direct-params organization-param share-id-param sso-refs]}]
  (let [share-id        (when share-id-param
                          (uuid/coerce (:share-id params)))
        method-refs     (when sso-refs
                          (keep (partial parse-sso-ref share-id) (sso-refs cfg params)))
        method-ids      (into #{} (map :ref) method-refs)
        direct-refs     (->> direct-params
                             (keep (fn [[param type]]
                                     (when-let [id (uuid/coerce (get params param))]
                                       [type id])))
                             (distinct)
                             (remove method-ids)
                             (map #(default-sso-ref % share-id)))
        file-ref?       (fn [{[type] :ref}] (= :file type))
        team-refs       (->> (concat direct-refs
                                     (remove file-ref? method-refs)
                                     (filter file-ref? method-refs))
                             (get-sso-ref-teams cfg)
                             (map (fn [[team-id {:keys [access team-access] :as ref}]]
                                    [team-id (assoc ref :reach (fn []
                                                                 (and (or (access cfg profile-id)
                                                                          (and team-access
                                                                               (teams/has-read-permissions? cfg profile-id team-id)))
                                                                      (check-sso-ref-team cfg ref team-id))))])))
        resource-checks (get-team-sso-checks team-refs)
        organization-id (when organization-param
                          (uuid/coerce (:organization-id params)))]
    (cond->> resource-checks
      (some? organization-id)
      (cons (organization-sso-check cfg profile-id organization-id resource-checks)))))

(defn- get-request-session
  "Returns the session that authenticated the request of `profile-id`, or
  nil when none did, as when an access token authenticated it."
  [request profile-id]
  (let [session (session/get-session request)]
    (when (= profile-id (:profile-id session))
      session)))

(defn- get-invalidation-match
  "How the `invalidations` predicates match the policy `entry`: nil when
  none does, :unowned when they match it only as the policy of a team in
  no organization with SSO, and :exact otherwise."
  [invalidations entry]
  (let [matches (into #{} (comp (map #(% entry)) (filter identity)) invalidations)]
    (cond
      (empty? matches)        nil
      (= #{:unowned} matches) :unowned
      :else                   :exact)))

(defn- fetch-sso-policy-entry
  "Reads from Nitrate the SSO policy of an organization, or of the
  organization of a team, for `profile-id`, and stores its cache entry
  under `cache-key` unless an invalidation made while the read ran
  matches the entry. Returns `[entry match]`, where `match` is how the
  invalidations matched the entry (see `get-invalidation-match`), nil
  when the entry was stored."
  [cfg cache-key organization-id team-id profile-id]
  (let [invalidations (atom [])]
    (swap! organization-sso-policy-reads conj invalidations)
    (try
      (let [policy (nitrate/get-sso-policy cfg organization-id team-id profile-id)
            ;; Only an organization the request names directly may stand
            ;; in for the one Nitrate reports: a team answers for its own
            ;; organization alone.
            entry  {:policy          policy
                    :organization-id (or (:organization-id policy) organization-id)
                    :team-id         team-id
                    :profile-id      profile-id}]
        (locking organization-sso-policy-lock
          (let [match (get-invalidation-match @invalidations entry)]
            (when (nil? match)
              (cache/invalidate organization-sso-policy-cache cache-key)
              (cache/get organization-sso-policy-cache cache-key (constantly entry)))
            [entry match])))
      (finally
        (swap! organization-sso-policy-reads disj invalidations)))))

(defn- get-sso-policy-entry
  "Reads from Nitrate the SSO policy of an organization, or of the
  organization of a team, for `profile-id`, and caches it under
  `cache-key`. Returns the cache entry. A policy that an invalidation made
  while the read ran matches may be out of date: it is neither cached nor
  used, the policy is read again, and the request fails as temporary when
  that keeps happening. An invalidation that does not match the policy
  leaves the read alone.

  Every organization invalidation matches the policy of a team in no
  organization with SSO, since it may be the first SSO configuration of
  the organization of the team. A read that only those invalidations
  match answers the request without being cached: it was right when the
  request began, and the next request reads the policy again."
  [cfg cache-key organization-id team-id profile-id]
  (loop [attempt 1]
    (let [[entry match] (fetch-sso-policy-entry cfg cache-key organization-id team-id profile-id)]
      (cond
        (not= :exact match)
        entry

        (< attempt sso-policy-load-attempts)
        (recur (inc attempt))

        :else
        (ex/raise :type :nitrate-unavailable
                  :hint "organization SSO policy changed while it was read")))))

(defn- check-organization-sso
  "Runs one SSO check of a request and returns its result, or nil when the
  check does not apply. An organization check is decided by the policy of
  its organization, and a team check by the policy of its team. The
  cached policy is decided again against the session of this request, and
  serves only when it lets the request through. Otherwise, and when none
  is cached, the policy is read from Nitrate once the access check of the
  reference lets the profile reach it."
  [cfg request profile-id {:keys [organization-id team-id applies]}]
  (when-let [ref (if (some? organization-id)
                   [:organization organization-id]
                   (some->> (force team-id) (vector :team)))]
    (let [session   (get-request-session request profile-id)
          cache-key [profile-id ref]
          decide    (fn [entry]
                      (-> (nitrate/authorize-sso-policy (:policy entry) session)
                          (assoc :organization-id (:organization-id entry))))
          cached    (some-> (cache/get organization-sso-policy-cache cache-key) decide)
          result    (if (:authorized cached)
                      cached
                      (when (force applies)
                        (decide (get-sso-policy-entry cfg cache-key organization-id
                                                      (when (nil? organization-id) (force team-id))
                                                      profile-id))))]
      (when (some? result)
        (when (:exception result)
          (submit-sso-exception-access-event cfg request profile-id
                                             (:organization-id result) team-id))
        (assoc result :team-id (force team-id))))))

(defn- run-sso-check
  "Runs one SSO check of a request, and raises :nitrate-sso-required when
  it does not let the request through. Returns its result, or nil when
  the check does not apply."
  [cfg request profile-id check]
  (let [result (check-organization-sso cfg request profile-id check)]
    (when (and (some? result)
               (not (:authorized result)))
      (ex/raise :type :authentication
                :code :nitrate-sso-required
                :organization-id (:organization-id result)
                :team-id (:team-id result)
                :hint "organization SSO authentication required"))
    result))

(defn- wrap-nitrate-sso
  "Enforce Nitrate organization SSO authentication for RPC handlers.

   Checks the organizations of what a request names or reaches, from the
   references that the method declares:
   1. Direct references: the :organization-id, :team-id, :project-id, and
      :file-id params when the ::sm/params schema of the method declares
      them, and the :id param dispatched by ::rpc/id-type metadata (:team,
      :project, or :file). A key that an open schema lets through without
      declaring it is not a reference.
   2. Indirect references: the ::rpc/sso-refs metadata function, called
      with cfg and params, returns `[type id]` or `[type id access]` for the
      other ids the method takes, where type is :team, :project, or :file
      and `access` is a `(fn [cfg profile-id])` predicate. A method returns
      one for a direct param too when that param needs another access check:
      it replaces the direct reference to the same resource.

   Before any SSO lookup, each reference is resolved and checked for access:
   - An id that names nothing, or a resource that the access check does not
     let the profile reach, is skipped. The handler raises its own error,
     so a profile without access learns nothing about the organization,
     and an optional id the handler does not need does not fail the request.
   - The access check of a team, project, or file is its own `access`
     predicate, or the read permission on it by default, through the
     request's :share-id too for a file when the schema declares one. By
     default, a project or a file is reached through the read permission on
     the team that owns it as well, since a handler may resolve the team
     through one in the trash and check only the team. The check has to let
     through every profile that the handler lets through: a narrower one
     would skip the SSO of profiles that can use the resource.
   - An :organization-id is checked when the profile belongs to the
     organization or owns it (nitrate/organization-access?).
   - Once every check has run, right before the handler, the access checks
     of the skipped references run again, and each one that passes now is
     checked like the others, with its lookup and challenge: access that
     the profile gains while the lookups run, as by accepting an
     invitation, does not reach the handler unchecked. Access gained
     between that last access check and the permission check of the
     handler is an accepted residual.

   A client-supplied :organization-id never replaces the organization of a
   team, project, or file: both are checked, so naming another organization
   cannot skip the SSO of the one that owns what the request reads. The
   references are grouped by the team that owns them, the teams of their
   files read at once, and each team is checked once.

   A method whose handler would choose a resource the request leaves out
   declares a ::rpc/sso-params function, called with cfg and params, that
   makes that choice and returns the params with it. The gate reads the
   references of the completed params and passes them to the handler, so
   the handler acts on the resource the gate checked, and a change made
   after the gate cannot make it choose another.

   A method whose handler refuses the whole request when the profile cannot
   reach one of its references, as a batch does, runs the checks of the
   handler in its ::rpc/sso-refs function, before any Nitrate lookup:
   they raise the error of the handler, with no SSO data, and the
   references the function returns once they pass carry an access check
   that lets them through. So the gate checks the team of every reference
   of the request, and never skips one that a change made after its
   checks could put back in reach of the handler. A single reference that
   the profile cannot reach is still left to the handler.

   A team, project, or file is checked against the team that owns it when
   the request arrives. Once its access check passes, its team is read
   again, the final access checks included: when it moved to another team
   in between, the request fails as :nitrate-unavailable rather than check
   the team it left, and the next request resolves the new one. Each check
   reads the policy of its organization or team with
   nitrate/get-sso-policy, and caches it by [profile-id organization or
   team] for 15 minutes. The cache keeps no decision: every request
   decides the policy again with nitrate/authorize-sso-policy, against the
   session that authenticated it and the expiry of its grant, so the grant
   of one session never lets another session or an access token through. A
   cached policy that refuses the request is read again before the gate
   refuses it. The policies are dropped when a team changes organization,
   when an organization changes its SSO (the policies of teams that
   Nitrate reported in no organization with SSO included), and when a
   profile leaves its SSO exceptions list or the organization. A read in
   flight during one of those invalidations that matches its policy is
   read again rather than cached or used, and the request fails as
   :nitrate-unavailable after `sso-policy-load-attempts` reads. A read
   that organization invalidations match only as the policy of a team in
   no organization with SSO answers the request once without being cached:
   it was right when the request began, a change of another organization
   does not fail the request, and the next request reads the policy again.
   An invalidation that does not match the policy leaves the read alone.

   The gate runs after the rate and concurrency limits and before the
   conditional check and the transaction of the method (see `wrap`). Its
   Nitrate calls, the ones of the access checks included, share one time
   budget, the default request timeout of the HTTP client, retries and
   the wait for each response included (nitrate/with-request-budget). A
   policy read fails as :nitrate-unavailable when the budget runs out or
   Nitrate gives no conclusive answer: only a valid policy or the absence
   that the endpoint confirms is cached and decided.

   Only activates when:
   - The :admin-console flag is enabled
   - Endpoint requires authentication (::auth true by default)
   - Endpoint is not marked with ::nitrate/sso false

   Raises :nitrate-sso-required error if user is not authorized in one of those
   organizations. The error carries that :organization-id and a :team-id, so
   the client can restart the SSO flow (via :check-nitrate-sso) instead of
   reporting a plain permission failure. The :team-id is the team of the
   failing reference, or, for the :organization-id param, the first team of
   the request that the profile may reach."
  [_ f mdata]
  (if (and (contains? cf/flags :admin-console)
           (::auth mdata true) ;; only for endpoints that needs auth
           (::nitrate/sso mdata true))
    (let [declared (if-let [schema (::sm/params mdata)]
                     (get-schema-keys schema)
                     #{})
          id-type  (::id-type mdata)
          options  {:direct-params      (cond-> (filterv (comp declared first) sso-resource-params)
                                          (contains? sso-ref-types id-type)
                                          (conj [:id id-type]))
                    :organization-param (contains? declared :organization-id)
                    :share-id-param     (contains? declared :share-id)
                    :sso-refs           (::sso-refs mdata)}
          complete (::sso-params mdata)]
      (fn [cfg params]
        (if-let [profile-id (::profile-id params)]
          (let [request  (-> (meta params) (get ::http/request))
                ;; Only the gate runs under the budget: the handler gets
                ;; the cfg of the request untouched.
                gate-cfg (nitrate/with-request-budget cfg)
                params   (cond->> params
                           (some? complete) (complete gate-cfg))]
            (let [skipped (into []
                                (remove (partial run-sso-check gate-cfg request profile-id))
                                (get-sso-checks gate-cfg profile-id params options))
                  ;; The access checks run again, all of them before any
                  ;; lookup, for the access gained while the lookups ran.
                  gained  (into []
                                (comp (map recheck-sso-access)
                                      (filter (comp force :applies)))
                                skipped)]
              (run! (partial run-sso-check gate-cfg request profile-id) gained))
            (f cfg params))
          (f cfg params))))
    f))

;; The SSO gate runs inside the rate and concurrency limits, so a refused
;; request makes no Nitrate lookup and the permit covers the lookups. It
;; runs before the conditional check, so a cached response never skips it,
;; and outside the transaction of the method, so no transaction waits on
;; Nitrate.
(defn- wrap
  [cfg f mdata]
  (as-> f $
    (wrap-db-transaction cfg $ mdata)
    (cond/wrap cfg $ mdata)
    (retry/wrap-retry cfg $ mdata)
    (wrap-nitrate-sso cfg $ mdata)
    (climit/wrap cfg $ mdata)
    (wrap-metrics cfg $ mdata)
    (rlimit/wrap cfg $ mdata)
    (wrap-audit cfg $ mdata)
    (wrap-params-validation cfg $ mdata)
    (wrap-authentication cfg $ mdata)))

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
    ;; Inside the concurrency limit, as in `wrap`
    (wrap-nitrate-sso cfg $ mdata)
    (climit/wrap cfg $ mdata)
    (wrap-metrics cfg $ mdata)
    (wrap-audit cfg $ mdata)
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
  (assert (valid-methods? (::management-methods params)) "expect valid methods map"))

(defmethod ig/init-key ::routes
  [_ {:keys [::methods ::management-methods ::setup/shared-keys] :as cfg}]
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
