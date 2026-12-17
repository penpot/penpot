;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.loggers.audit.consumers.admin-console
  "The admin console transport of the audit log consumer.

  It reads the stream from its own cursor and ingests the allowlisted
  events, enriched with the name of their team, the emails of the
  profiles they mention and, for an org role change, the member's name
  (the admin console shows people, not ids). Rows outside the
  allowlist or not recorded by the backend count as skipped for the
  cursor and never reach the destination.

  The allowlist lives here: it is this consumer's contract, not the
  producer's (the producer only inserts rows). The component starts the
  consumer loop at boot when its flag is on; the mechanics (the tick
  mutex, the cursor, the frontier of the pass, the GC) live in
  `app.loggers.audit.consumers`."
  (:require
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.loggers.audit :as audit]
   [app.loggers.audit.consumers :as consumers]
   [app.metrics :as mtx]
   [app.nitrate :as nitrate]
   [integrant.core :as ig]))

(def event-names
  "The event names the admin console archives. Each consumer owns its
  filter now: the producer only inserts the row, and this consumer
  decides on read which events concern it.

  Only rows with `source` \"backend\" are archived. Any signed-in
  profile can push a row with any of these names through the browser
  endpoint (`push-audit-events`, `source` \"frontend\") and point it at
  any organization or member, so a browser row is never evidence that
  the action happened. Every name here has a backend producer; there is
  no browser exception. The telemetry shadows are skipped by the same
  rule."
  #{"accept-organization-invitation"
    "accept-organization-invitation-from"
    "accept-team-invitation"
    "accept-team-invitation-from"
    "add-member-to-organization"
    "add-organization-sso-exception"
    "add-team-to-organization"
    "assign-organization-attribute"
    "auditlog-exported"
    "auditlog-guide-downloaded"
    "cancel-organization-invitation"
    "create-export-binfile-job"
    "create-file"
    "create-organization"
    "create-organization-attribute"
    "create-organization-invitation"
    "create-project"
    "create-team"
    "create-team-access-request"
    "create-team-invitation"
    "create-team-invitations"
    "create-webhook"
    "delete-file"
    "delete-font"
    "delete-organization"
    "delete-organization-attribute"
    "delete-organization-member"
    "delete-project"
    "delete-team"
    "delete-team-invitation"
    "delete-team-member"
    "leave-team"
    "move-files"
    "move-project"
    "move-team-to-organization"
    "organization-sso-auth-failed"
    "organization-sso-auth-started"
    "organization-sso-auth-succeeded"
    "organization-sso-exception-access"
    "organization-sso-token-issued"
    "organization-sso-token-revoked"
    "permanently-delete-team-files"
    "remove-organization-sso-exception"
    "remove-organization-team"
    "remove-team-from-organization"
    "rename-organization"
    "rename-project"
    "restore-deleted-team-files"
    "sso-config-deleted"
    "sso-config-tested"
    "success-activate-organization-sso"
    "success-apply-organization-sso-changes"
    "transfer-team-ownership"
    "unassign-organization-attribute"
    "update-organization-attribute"
    "update-organization-invitation"
    "update-organization-invitation-role"
    "update-organization-member-role"
    "update-organization-permissions"
    "update-team-invitation"
    "update-team-invitation-role"
    "update-team-member-role"
    "update-team-photo"
    "verify-token"})

;; Props id key -> email prop filled from profile.email (admin-console path only).
;; Some producers store ids as UUID strings (e.g. :user-who-send-invitation).
(def ^:private id->email-prop
  {:profile-id                 :profile-email
   :user-id                    :user-email
   :member-id                  :member-email
   :user-who-send-invitation   :user-who-send-invitation-email})

;; Events whose :member-id is also named (:member-name from profile.fullname).
;; Kept to the events that need it: the org role entry names its member.
(def ^:private member-named-events
  #{"update-organization-member-role"})

(defn- collect-member-ids-needing-name
  [events]
  (into #{}
        (keep (fn [{:keys [name props]}]
                (when (and (contains? member-named-events name)
                           (not (contains? props :member-name)))
                  (uuid/coerce (:member-id props)))))
        events))

(defn- collect-team-ids-needing-name
  [events]
  (into #{}
        (comp (map :props)
              (keep (fn [props]
                      (when-let [team-id (and (not (contains? props :team-name))
                                              (uuid/coerce (:team-id props)))]
                        team-id))))
        events))

(defn- collect-profile-ids-needing-email
  [events]
  (into #{}
        (mapcat (fn [{:keys [props]}]
                  (keep (fn [[id-key email-key]]
                          (when-not (contains? props email-key)
                            (uuid/coerce (get props id-key))))
                        id->email-prop)))
        events))

(defn- collect-actor-ids-needing-profile
  "Actor ids (event :profile-id) that still need top-level :profile-email
  and/or :profile-name. Skips uuid/zero and non-uuids."
  [events]
  (into #{}
        (keep (fn [event]
                (when (or (not (contains? event :profile-email))
                          (not (contains? event :profile-name)))
                  (when-let [id (uuid/coerce (:profile-id event))]
                    (when-not (uuid/zero? id)
                      id)))))
        events))

(defn- load-team-names
  [conn ids]
  (if (seq ids)
    (let [arr  (db/create-array conn "uuid" ids)
          rows (db/exec! conn ["SELECT id, name FROM team WHERE id = ANY(?)" arr])]
      (into {} (map (juxt :id :name) rows)))
    {}))

(defn- load-profiles
  "Batch-load profile email and fullname (including soft-deleted)."
  [conn ids]
  (if (seq ids)
    (let [arr  (db/create-array conn "uuid" ids)
          rows (db/exec! conn ["SELECT id, email, fullname FROM profile WHERE id = ANY(?)" arr])]
      (into {} (map (juxt :id identity) rows)))
    {}))

(defn- maybe-assoc-team-name
  [event team-names]
  (let [props (:props event)]
    (if-let [team-name (and (not (contains? props :team-name))
                            (when-let [team-id (uuid/coerce (:team-id props))]
                              (get team-names team-id)))]
      (assoc-in event [:props :team-name] team-name)
      event)))

(defn- maybe-assoc-emails
  [event profiles]
  (update event :props
          (fn [props]
            (reduce-kv (fn [props id-key email-key]
                         (if-let [email (and (not (contains? props email-key))
                                             (when-let [id (uuid/coerce (get props id-key))]
                                               (:email (get profiles id))))]
                           (assoc props email-key email)
                           props))
                       props
                       id->email-prop))))

(defn- maybe-assoc-member-name
  "Fill-only :member-name from the member's fullname, for the events in
  `member-named-events`. Omitted when the profile is absent or unnamed."
  [event profiles]
  (let [props (:props event)]
    (if-let [fullname (and (contains? member-named-events (:name event))
                           (not (contains? props :member-name))
                           (when-let [id (uuid/coerce (:member-id props))]
                             (not-empty (:fullname (get profiles id)))))]
      (assoc-in event [:props :member-name] fullname)
      event)))

(defn- maybe-assoc-actor-profile
  "Fill-only top-level :profile-email / :profile-name from the event
  actor (:profile-id). Omits keys when the id is missing, zero, the
  profile row is absent, or the corresponding column is empty
  (fullname defaults to \"\" in the schema)."
  [event profiles]
  (let [id (uuid/coerce (:profile-id event))]
    (if (or (nil? id) (uuid/zero? id))
      event
      (if-let [profile (get profiles id)]
        (cond-> event
          (and (not (contains? event :profile-email))
               (not-empty (:email profile)))
          (assoc :profile-email (:email profile))

          (and (not (contains? event :profile-name))
               (not-empty (:fullname profile)))
          (assoc :profile-name (:fullname profile)))
        event))))

(defn- enrich-events
  "Enrich allowlisted events before the admin-console ingest:
  1. Fill missing :team-name from team id (including soft-deleted).
  2. Fill missing emails from matching id keys in props (including
     soft-deleted profiles): :profile-email, :user-email, :member-email,
     :user-who-send-invitation-email.
  3. Fill missing top-level :profile-email / :profile-name from the
     event actor (:profile-id), including soft-deleted profiles; omit
     when there is no usable actor id or the value is empty.
  4. Fill a missing :member-name for the events in `member-named-events`."
  [{:keys [::db/conn]} events]
  (let [team-ids    (collect-team-ids-needing-name events)
        profile-ids (-> (collect-profile-ids-needing-email events)
                        (into (collect-actor-ids-needing-profile events))
                        (into (collect-member-ids-needing-name events)))
        team-names  (load-team-names conn team-ids)
        profiles    (load-profiles conn profile-ids)]
    (mapv (fn [event]
            (-> event
                (maybe-assoc-team-name team-names)
                (maybe-assoc-emails profiles)
                (maybe-assoc-member-name profiles)
                (maybe-assoc-actor-profile profiles)))
          events)))

(defn- trusted-sso-provenance?
  [event]
  (and (= "backend" (:source event))
       (= "app" (get-in event [:context :initiator]))
       (= "rpc-v1" (get-in event [:context :sso-audit-provenance]))))

(defn- pending-sso-exemptions?
  [event]
  (let [exemptions (get-in event [:props :sso-exemptions])]
    (and (trusted-sso-provenance? event)
         (vector? exemptions)
         (seq exemptions))))

(defn- send-events
  "Ingest rows into the admin console. Returns {:processed :skipped}
  (filtered-out rows count as skipped); throws carrying the attempted
  count as :events. Enrich failures propagate untouched: a local
  DB/decode failure is ours, not the destination's, and must not count as
  a send failure."
  [cfg rows]
  (let [move-enabled (true? (cf/get :admin-console-move-audit-enabled))
        events   (filterv #(and (contains? event-names (:name %))
                                (= "backend" (:source %)))
                          rows)
        total    (count rows)
        skipped  (- total (count events))
        host     (::host cfg)]
    (when (and (not move-enabled)
               (some #(or (= "move-files" (:name %))
                          (pending-sso-exemptions? %))
                     events))
      (ex/raise :type ::consumers/retry
                :code :admin-console-move-audit-disabled
                :hint "scoped audit delivery awaits opt-in"))
    (if (empty? events)
      {:processed 0 :skipped skipped}
      ;; Enrich first, outside the try: a local DB/decode failure is
      ;; ours, not the destination's, and must not count as
      ;; admin-console/failed.
      ;; The receiver must filter exemptions to the recipient organization.
      ;; Old rows can contain forged props, and management ingest accepts
      ;; context, but its initiator is the authenticated shared-key identity.
      (let [events   (mapv #(update % :props
                                    (fn [props]
                                      (let [context (:context %)
                                            trusted (and (= "backend" (:source %))
                                                         (= "app" (:initiator context)))
                                            move    (and trusted
                                                         (= "move-files" (:name %))
                                                         (= "rpc-v1" (:move-audit-provenance context)))
                                            sso     (and move-enabled (trusted-sso-provenance? %))]
                                        (cond-> (audit/without-private-audit-props props)
                                          (or move sso) (merge (select-keys props [:sso-exemptions]))
                                          move (merge (select-keys props [:move-audit-scope]))))))
                           events)
            enriched (enrich-events cfg events)
            n        (count events)]
        (try
          (nitrate/call cfg :ingest-audit-log {:events enriched})
          (l/dbg :hint "consumer events chunk ingested"
                 :consumer "admin-console"
                 :host host
                 :processed n
                 :skipped skipped)
          {:processed n :skipped skipped}
          (catch Throwable cause
            (l/dbg :hint "consumer events chunk failed"
                   :consumer "admin-console"
                   :host host
                   :events n
                   :code :admin-console-send-failed)
            (throw (ex/raise :type :internal
                             :code :admin-console-send-failed
                             :hint "unable to archive events to the admin console"
                             :cause cause
                             :events n))))))))

(defn- process-chunk
  "Send one chunk to the admin console. Returns {:processed :skipped}:
  the rows outside the allowlist, or not recorded by the backend, count
  as skipped. Throws on failure, same contract as the nexus one."
  [cfg rows]
  (let [decoded (mapv consumers/decode-row rows)
        _       (l/trc :hint "consumer events chunk"
                       :consumer "admin-console"
                       :events (count decoded))]
    (send-events cfg decoded)))

(defmethod ig/assert-key ::consumer
  [_ cfg]
  ;; No assert on the admin-console client: it inits to nil without the
  ;; :admin-console flag, and the component skips on its flag anyway.
  (assert (db/pool? (::db/pool cfg)) "expected a valid database pool")
  (assert (mtx/metrics? (::mtx/metrics cfg)) "expected a valid metrics instance"))

(defn- prepare
  "Resolve the destination once at boot. An incomplete configuration
  raises here and the worker does not start: a consumer whose ingest can
  never reach its destination would fail every pass without advancing
  its cursor, and while enabled it also holds the audit-log GC. The host
  travels in the cfg so the per-chunk logs do not resolve it again."
  [cfg]
  (let [uri (some-> (cf/get :admin-console-uri) u/uri)]
    (when (nil? uri)
      (ex/raise :type :internal
                :code :task-not-configured
                :hint "admin-console consumer not configured, missing :admin-console-uri"))
    (let [host (u/get-domain uri)]
      (l/dbg :hint "audit log consumer initialized"
             :consumer "admin-console"
             :host host)
      (assoc cfg ::host host))))

(def consumer
  "The allowlisted full rows travel to the admin console."
  {:id      consumers/admin-console
   :flag    :admin-console
   :label   "admin-console"
   :options {:pause-ms 60000}
   :prepare prepare
   :process process-chunk})

(defmethod ig/init-key ::consumer
  [_ cfg]
  (consumers/init cfg consumer))

(defmethod ig/halt-key! ::consumer
  [_ thread]
  (consumers/halt thread))
