;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.nitrate.sso
  "The organization SSO gate of the RPC methods."
  (:require
   [app.common.exceptions :as ex]
   [app.config :as cf]
   [app.http :as-alias http]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.util.cache :as cache]
   [app.util.services :as-alias sv]))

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

(defn invalidate-organization-sso-cache-for-profile
  "Invalidates the organization-SSO policy cache entries of one profile in one
  organization, so its next request is checked against Nitrate again. Used
  when the profile leaves the organization's SSO exceptions list, or the
  organization itself."
  [organization-id profile-id]
  (invalidate-organization-sso-policies #(and (= (:organization-id %) organization-id)
                                              (= (:profile-id %) profile-id))))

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

(defn- check-organization-policy-identity
  [organization-id entry]
  (when (and organization-id
             (or (not= organization-id (:organization-id entry))
                 (and (some? (get-in entry [:policy :organization-id]))
                      (not= organization-id (get-in entry [:policy :organization-id])))))
    (ex/raise :type :nitrate-unavailable
              :hint "organization SSO policy identifies a different organization"))
  entry)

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
                    :profile-id      profile-id}
            entry  (check-organization-policy-identity organization-id entry)]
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
  is cached, the policy is read from Nitrate when the prepared check
  applies. Prepared references are already reachable, so the gate runs no
  access check; `applies` and `team-id` may be plain values or delays."
  [cfg request profile-id {:keys [organization-id team-id applies]}]
  (when-let [ref (if (some? organization-id)
                   [:organization organization-id]
                   (some->> (force team-id) (vector :team)))]
    (let [session   (get-request-session request profile-id)
          cache-key [profile-id ref]
          decide    (fn [entry]
                      (check-organization-policy-identity organization-id entry)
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
        (assoc result :team-id (force team-id))))))

(defn- run-sso-check
  "Runs one SSO check of a request, and raises :nitrate-sso-required when
  it does not let the request through. Returns its result, or nil when
  the check does not apply."
  [cfg request profile-id exemptions seen-exemptions policies decisions check]
  (let [team-id (when (nil? (:organization-id check)) (force (:team-id check)))
        result  (if (contains? @decisions team-id)
                  (get @decisions team-id)
                  (check-organization-sso cfg request profile-id check))]
    (when (and (some? result)
               (not (:authorized result)))
      (ex/raise :type :authentication
                :code :nitrate-sso-required
                :organization-id (:organization-id result)
                :team-id (:team-id result)
                :hint "organization SSO authentication required"))
    (when (and exemptions (:exception result))
      (doseq [[type id] (force (:resources check))]
        (let [entry (cond-> {:organization-id (:organization-id result)
                             :resource        {:type type :id id}}
                      (and (nil? (:organization-id check)) (:team-id result))
                      (assoc :team-id (:team-id result)))]
          (when-not (contains? @seen-exemptions entry)
            (swap! seen-exemptions conj entry)
            (swap! exemptions conj entry)))))
    (when (and policies result (nil? (:organization-id check)) (:team-id result))
      (swap! policies assoc (:team-id result) (:organization-id result)))
    (when (and team-id result)
      (swap! decisions assoc team-id result))
    result))

(defn- get-prepared-checks
  "Builds the SSO checks of a prepared request from its prepared
  references. Prepared references are already reachable, so no access
  predicate runs here. Organization references come first, and resource
  references are grouped by owning team in first-seen order."
  [method refs]
  (when-not (sequential? refs)
    (ex/raise :type :internal
              :code :invalid-prepared-refs
              :hint "prepared SSO references must be sequential"))
  (doseq [ref refs]
    (when-not (and (map? ref)
                   (contains? #{:team :project :file :organization} (:type ref))
                   (uuid? (:id ref))
                   (or (= :organization (:type ref))
                       (uuid? (:team-id ref))))
      (ex/raise :type :internal
                :code :invalid-prepared-refs
                :hint "prepared SSO references are invalid")))
  (let [org-refs      (filterv #(= :organization (:type %)) refs)
        resource-refs (remove #(= :organization (:type %)) refs)
        grouped       (reduce (fn [{:keys [resources seen] :as acc} ref]
                                (let [team-id (:team-id ref)
                                      resource [(:type ref) (:id ref)]]
                                  (cond-> acc
                                    (not (contains? resources team-id))
                                    (update :teams conj team-id)
                                    (not (contains? seen [team-id resource]))
                                    (-> (update-in [:resources team-id] (fnil conj []) resource)
                                        (update :seen conj [team-id resource])))))
                              {:teams [] :resources {} :seen #{}}
                              resource-refs)
        first-team    (first (:teams grouped))
        org-checks    (mapv (fn [org-ref]
                              (let [first-team (or (:team-id org-ref) first-team)]
                                {:organization-id (:id org-ref)
                                 :team-id         (delay first-team)
                                 :method          method
                                 :resources       (delay [[:organization (:id org-ref)]])
                                 :applies         (delay true)}))
                            org-refs)
        team-checks   (mapv (fn [team-id]
                              (let [team-refs (get-in grouped [:resources team-id])]
                                {:team-id   team-id
                                 :method    method
                                 :resources (delay team-refs)
                                 :applies   (delay true)}))
                            (:teams grouped))]
    (into org-checks team-checks)))

(defn- run-prepared-sso
  [cfg request profile-id method params]
  (let [meta-data (meta params)
        refs      (::rpc/sso-refs meta-data)]
    (when-not (and (true? (::rpc/prepared meta-data))
                   (sequential? refs))
      (ex/raise :type :internal
                :code :missing-prepared-request
                :hint "active prepared SSO path is missing its prepared references"))
    (let [gate-cfg    (if-let [deadline (::nitrate/deadline meta-data)]
                        (assoc cfg ::nitrate/deadline deadline)
                        (nitrate/with-request-budget cfg))
          checks      (get-prepared-checks method refs)
          exemptions  (::audit/sso-exemptions meta-data)
          seen-exemptions (atom (set (when exemptions @exemptions)))
          decisions   (atom {})
          policies    (::audit/sso-team-policies meta-data)]
      (run! (partial run-sso-check gate-cfg request profile-id exemptions seen-exemptions policies decisions) checks)
      (when-let [recheck (::rpc/recheck meta-data)]
        (let [gained (recheck gate-cfg)]
          (when (seq gained)
            (run! (partial run-sso-check gate-cfg request profile-id exemptions seen-exemptions policies decisions)
                  (get-prepared-checks method gained))))))))

(defn wrap-nitrate-sso
  "Enforce Nitrate organization SSO authentication for RPC handlers.

   The gate consumes the prepared SSO references attached to the params
   metadata by the preparation phase (see `app.rpc.prepare`). The
   references are maps with `:type` (`:team`, `:project`, `:file`, or
   `:organization`), `:id`, and for resources the `:team-id` that owns
   them. They are already reachable: preparation resolved each resource
   and checked access before the gate, so the gate performs no resource
   resolution and no access check. It checks organization references
   first, then resource references grouped by their owning team in
   first-seen order, each team once. An explicitly empty prepared list
   runs no policy check. A missing prepared result fails closed as
   :missing-prepared-request; the prepared references and the recheck of
   skipped access are server-only metadata and never client params.

   Organization references are checked when preparation confirms that the
   profile belongs to or owns the organization using strict access. Resource
   references were already checked by preparation, including any recheck
   of access the request gained while another lookup ran.

   A team, project, or file is checked against the team that owns it when
   the preparation resolves it. If it moves to another team while the
   request runs, the request may complete against the team resolved at
   arrival, and the next request resolves the new team. Each check reads
   the policy of its organization or team with nitrate/get-sso-policy, and
   caches it by [profile-id organization or team] for 15 minutes. The
   cache keeps no decision: every request decides the policy again with
   nitrate/authorize-sso-policy, against the session that authenticated it
   and the expiry of its grant, so the grant of one session never lets
   another session or an access token through. A cached policy that
   refuses the request is read again before the gate refuses it. The
   policies are dropped when a team changes organization, when an
   organization changes its SSO (the policies of teams that Nitrate
   reported in no organization with SSO included), and when a profile
   leaves its SSO exceptions list or the organization. A read in flight
   during one of those invalidations that matches its policy is read
   again rather than cached or used, and the request fails as
   :nitrate-unavailable after `sso-policy-load-attempts` reads. A read
   that organization invalidations match only as the policy of a team in
   no organization with SSO answers the request once without being cached:
   it was right when the request began, a change of another organization
   does not fail the request, and the next request reads the policy again.
   An invalidation that does not match the policy leaves the read alone.

   The preparation phase and the gate run after the rate and concurrency
   limits and before the conditional check and the transaction of the
   method (see `wrap`). Their Nitrate calls, the ones of the access checks
   included, share one time budget, the default request timeout of the
   HTTP client, retries and the wait for each response included
   (nitrate/with-request-budget). A policy read fails as
   :nitrate-unavailable when the budget runs out or Nitrate gives no
   conclusive answer: only a valid policy or the absence that the endpoint
   confirms is cached and decided.

   Only activates when:
   - The :admin-console flag is enabled
   - Endpoint requires authentication (::rpc/auth true by default), or
     opts in with ::nitrate/sso-optional-auth
   - Endpoint is not marked with ::nitrate/sso false

   Raises :nitrate-sso-required error if user is not authorized in one of those
   organizations. The error carries that :organization-id and a :team-id, so
   the client can restart the SSO flow (via :check-nitrate-sso) instead of
   reporting a plain permission failure. The :team-id is the team of the
   failing reference, or, for an :organization reference, the first team
   of the request that the profile may reach."
  [_ f mdata]
  (if (and (contains? cf/flags :admin-console)
           (or (::rpc/auth mdata true) (::nitrate/sso-optional-auth mdata))
           (::nitrate/sso mdata true))
    (let [method (::sv/name mdata)]
      (fn [cfg params]
        (if-let [profile-id (::rpc/profile-id params)]
          (do
            (run-prepared-sso cfg (-> (meta params) (get ::http/request))
                              profile-id method params)
            (f cfg (vary-meta params dissoc ::audit/sso-exemptions ::audit/sso-team-policies)))
          (f cfg (vary-meta params dissoc ::audit/sso-exemptions ::audit/sso-team-policies)))))
    (fn [cfg params]
      (f cfg (vary-meta params dissoc ::audit/sso-exemptions ::audit/sso-team-policies)))))
