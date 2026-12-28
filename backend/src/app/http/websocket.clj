;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.http.websocket
  "A penpot notification service for file cooperative edition."
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-json :as changes-json]
   [app.common.json :as json]
   [app.common.logging :as l]
   [app.common.pprint :as pp]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.transit :as t]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as sql]
   [app.features.file-changes :as fchanges]
   [app.http.content-negotiation :as cnegot]
   [app.http.session :as session]
   [app.metrics :as mtx]
   [app.msgbus :as mbus]
   [app.nitrate :as nitrate]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.teams :as teams]
   [app.rpc.notifications :as notifications]
   [app.util.websocket :as ws]
   [integrant.core :as ig]
   [promesa.exec.csp :as sp]
   [yetti.websocket :as yws]))

(def recv-labels
  (into-array String ["recv"]))

(def send-labels
  (into-array String ["send"]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; WEBSOCKET HOOKS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def state
  "Registry of the websocket connections held by this backend instance.

  Holds `:connections` (connection id -> connection data) and
  `:by-profile` (profile id -> set of connection ids). Both live in the
  same atom so a single `swap!` keeps them consistent, and so the
  profile index never has to be rebuilt by scanning every connection.

  NOTE: the registry is local to one backend instance, unlike the
  message bus, which is shared. Code that must reach connections
  regardless of which instance owns them has to go through the bus."
  (atom {:connections {}
         :by-profile {}}))

(defn register-connection
  "Adds `wsp` to the registry under `id`, indexing it by its profile."
  [id wsp]
  (let [profile-id (::profile-id wsp)]
    (swap! state
           (fn [st]
             (-> st
                 (update :connections assoc id wsp)
                 (cond-> profile-id
                   (update-in [:by-profile profile-id]
                              (fnil conj #{}) id)))))))

(defn unregister-connection
  "Removes the connection `id` from the registry and from the profile
  index."
  [id]
  (swap! state
         (fn [{:keys [connections] :as st}]
           (let [owner   (::profile-id (get connections id))
                 indexed (disj (get-in st [:by-profile owner] #{}) id)]
             (cond-> (assoc st :connections (dissoc connections id))
               (and owner (seq indexed))
               (update :by-profile assoc owner indexed)
               (and owner (empty? indexed))
               (update :by-profile dissoc owner))))))

(defn get-connection
  "Returns the connection data registered under `id`, or nil."
  [id]
  (get-in @state [:connections id]))

(defn connections-for-profile
  "Returns the set of connection ids currently held by `profile-id`."
  [profile-id]
  (get-in @state [:by-profile profile-id] #{}))

;; REPL HELPERS

(defn repl-get-connections-for-file
  [file-id]
  (->> (vals (:connections @state))
       (filter #(= file-id (-> % ::ws/state deref ::file-subscription :file-id)))
       (map ::ws/id)))

(defn repl-get-connections-for-team
  [team-id]
  (->> (vals (:connections @state))
       (filter #(= team-id (-> % ::ws/state deref ::team-subscription :team-id)))
       (map ::ws/id)))

(defn repl-close-connection
  [id]
  (when-let [{:keys [::ws/close-ch]} (get-connection id)]
    (sp/put! close-ch [8899 "closed from server"])
    (sp/close! close-ch)))

(defn repl-get-connection-info
  [id]
  (when-let [wsp (get-connection id)]
    (let [subs (some-> wsp ::ws/state deref)]
      {:id               id
       :created-at       (::created-at wsp)
       :profile-id       (::profile-id wsp)
       :session-id       (::session-id wsp)
       :user-agent       (::ws/user-agent wsp)
       :ip-addr          (::ws/remote-addr wsp)
       :last-activity-at (::ws/last-activity-at wsp)
       :subscribed-file  (-> subs ::file-subscription :file-id)
       :subscribed-team  (-> subs ::team-subscription :team-id)
       :subscribed-org   (-> subs ::team-subscription :organization-id)})))

(defn repl-print-connection-info
  [id]
  (some-> id repl-get-connection-info pp/pprint))

(defn repl-print-connection-info-for-file
  [file-id]
  (some->> (repl-get-connections-for-file file-id)
           (map repl-get-connection-info)
           (pp/pprint)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SUBSCRIPTIONS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; A subscription is authorized once, when it is opened, and that
;; single decision is then trusted for as long as the connection
;; lives. Two things bound that: a mutation that changes access
;; announces it (see the revocation section below), and the relay
;; re-checks on an interval.

(def default-revalidation-interval
  "How long a subscription may rely on the authorization it was granted
  with before its relay loop re-checks it.

  This is the safety net for what the announcement cannot cover: an
  access change made outside a Penpot command. Nitrate transferring the
  ownership of an organization is an HTTP call to another service that
  fires no RPC here, and rows deleted straight over SQL fire nothing
  either. Both are rare, so the interval is generous; the cost is one
  permission query per subscription per interval."
  (ct/duration {:minutes 5}))

(defn revalidation-interval
  []
  (cf/get :subscription-revalidation-interval default-revalidation-interval))

(defn- still-authorized?
  "Runs the `check-access` permission check, reporting instead of
  throwing when the lookup itself fails.

  A transient database error must not close a subscription that is still
  legitimate, and the next tick tries again. This is one of two places
  that fail open, deliberately: the announcement path (`watch-revocations`
  below) also logs and moves on when a re-check throws. An interrupt is
  not a lookup failure and is rethrown."
  [check-access]
  (try
    (boolean (check-access))
    (catch InterruptedException cause
      (throw cause))
    (catch Throwable cause
      (l/error :hint "cannot re-check a websocket subscription"
               :cause cause)
      true)))

(defn- file-readable?
  "Checks the same gates as `:subscribe-file`: the file must still exist
   and the profile must be able to read it. A missing file returns false;
   lookup errors propagate so callers can choose how to handle them."
  [cfg profile-id file-id]
  (and (some? (bfc/get-minimal-file cfg file-id
                                    {::db/throw-if-not-exists false}))
       (files/has-read-permissions? cfg profile-id file-id)))

(defn- team-readable?
  "Same shape for teams: the team must still exist (a soft-deleted row
  grants nothing) and the profile must read it. `:subscribe-team` has
  no existence gate of its own; the re-check adds one, matching the
  file side. Selects only `:id` and `:deleted-at` — `db/get*` filters
  soft-deleted rows through the `deleted_at` column, so it must be
  in the projection."
  [cfg profile-id team-id]
  (and (some? (db/get* cfg :team {:id team-id}
                       {::sql/columns [:id :deleted-at]}))
       (teams/has-read-permissions? cfg profile-id team-id)))

(defn- stop-file-relay
  [msgbus {:keys [channel confirmation]}]
  (when confirmation
    (sp/close! confirmation))
  (sp/close! channel)
  (mbus/purge! msgbus [channel]))

(defn- close-file-subscription*
  "Closes the file subscription held by `wsp` when it matches `file-id`
  and `expected-channel`. Returns true when it closed a subscription."
  [{:keys [::mbus/msgbus]} {:keys [::ws/state ::session-id ::profile-id]} file-id expected-channel]
  (locking state
    (when-let [subs (::file-subscription @state)]
      (when (and (= (:file-id subs) file-id)
                 (or (nil? expected-channel)
                     (identical? (:channel subs) expected-channel)))
        (swap! state dissoc ::file-subscription)
        (stop-file-relay msgbus subs)
        (mbus/pub! msgbus
                   :topic file-id
                   :message {:type :leave-file
                             :file-id file-id
                             :session-id session-id
                             :profile-id profile-id})
        true))))

(defn close-file-subscription
  "Tears down the file subscription held by the connection `wsp`, if it
  is subscribed to `file-id`.

  Announces the departure so the remaining participants drop the
  presence of this session, closes the relay channel and removes the
  subscription from the bus.

  Does nothing when the connection is subscribed to a different file,
  so it is safe to call for a subscription that is already gone. A
  caller that did asynchronous work supplies the expected channel, so
  it cannot close a replacement subscription to the same file.

  Always returns nil so message handlers do not reply with connection
  state."
  ([cfg wsp file-id]
   (close-file-subscription* cfg wsp file-id nil)
   nil)
  ([cfg wsp file-id expected-channel]
   (close-file-subscription* cfg wsp file-id expected-channel)
   nil))

(defn- publish-file-presence
  [{:keys [::mbus/msgbus]} {:keys [::session-id ::profile-id]} type
   {:keys [file-id can-edit page-id]}]
  (mbus/pub! msgbus
             :topic file-id
             :message (d/without-nils
                       {:type type
                        :file-id file-id
                        :session-id session-id
                        :profile-id profile-id
                        :can-edit can-edit
                        :page-id page-id})))

(defn- refresh-file-edit-permission
  "Recomputes whether the session of `wsp` can edit `file-id`. When the
  answer differs from the one stored in its file subscription, stores it
  and publishes a `:presence` message so the other sessions of the file
  stop (or start) counting on this one to save changes.

  Returns true when it published a change."
  [cfg {:keys [::ws/state ::profile-id] :as wsp} file-id channel]
  (let [can-edit (boolean (files/has-edit-permissions? cfg profile-id file-id))]
    (locking state
      (let [subs (::file-subscription @state)]
        (when (and (= file-id (:file-id subs))
                   (identical? channel (:channel subs))
                   (not= can-edit (:can-edit subs)))
          (swap! state assoc-in [::file-subscription :can-edit] can-edit)
          (when-not (:confirmation subs)
            (publish-file-presence cfg wsp :presence (assoc subs :can-edit can-edit))
            true))))))

(defn close-team-subscription
  "Tears down the team subscription held by the connection `wsp`, if it
  is subscribed to `team-id`.

  Closing the channel is what stops the relay, so no further team or
  organization traffic reaches this connection.

  Does nothing when the connection is subscribed to a different team,
  so it is safe to call for a subscription that is already gone."
  [{:keys [::mbus/msgbus]} {:keys [::ws/state]} team-id]
  (let [subs (::team-subscription @state)]
    (when (= (:team-id subs) team-id)
      (let [ch (:channel subs)]
        (sp/close! ch)
        (mbus/purge! msgbus [ch])
        (swap! state dissoc ::team-subscription)
        nil))))


(defn- start-relay
  "Forwards `channel` into the client output channel of `wsp`, and keeps
  a re-check of `check-access` running on a fixed cadence. When access no
  longer holds, `close-fn` tears the subscription down, which closes the
  channel and ends the loop.

  The loop waits on the subscription channel and a one-shot tick channel
  together, with priority on the tick: when both hold something, the tick
  wins, so a steady stream of messages can never push the re-check away.
  A single tick channel covers a whole cadence and message turns reuse
   it, so busy files don't churn timers; the cadence holds under load
   because nothing moves the tick. A closed channel returns nil when
   its buffer is empty, ending the relay.

  `on-forward` runs for every forwarded message, which is how the file
  relay announces presence."
  [{:keys [::ws/output-ch] :as wsp} channel check-access close-fn on-forward]
  (let [interval-ms (inst-ms (revalidation-interval))]
    (sp/go-loop [tick-ch (sp/timeout-chan interval-ms)]
      (let [[message port] (sp/alts! [tick-ch channel] :priority true)]
        (cond
          (identical? port tick-ch)
          (do
            (when-not (still-authorized? check-access)
              (l/info :hint
                      "closing websocket subscription on re-check"
                      :profile-id (::profile-id wsp))
              (close-fn))
            (when-not (sp/closed? channel)
              (recur (sp/timeout-chan interval-ms))))

          (nil? message)
          ;; The channel was closed, which means the subscription is gone
          ;; and the relay ends.
          nil

          :else
          (do
            (sp/put! output-ch message)
            (when on-forward (on-forward message))
            (recur tick-ch)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; WEBSOCKET HANDLER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn resolve-encoder
  "Resolve the outbound message encoder for the negotiated format.
  The transit encoding is the default for unexpected format values."
  [format]
  (cnegot/resolve-encoder format))

(defn resolve-decoder
  "Resolve the inbound message decoder for the negotiated format.
  The transit decoding is the default for unexpected format values."
  [format]
  (case format
    :transit t/decode-str
    :json    #(json/decode % {:key-fn json/read-kebab-key})
    t/decode-str))

(def ^:private message-schemas
  {:subscribe-team (sm/validator [:map [:type [:= :subscribe-team]] [:team-id :uuid]])
   :subscribe-file (sm/validator [:map [:type [:= :subscribe-file]] [:file-id :uuid]
                                  [:version {:optional true} [:maybe :string]]])
   :unsubscribe-file (sm/validator [:map [:type [:= :unsubscribe-file]] [:file-id :uuid]])
   :keepalive (sm/validator [:map [:type [:= :keepalive]]])
   :broadcast (sm/validator [:map [:type [:= :broadcast]]])
   :pointer-update (sm/validator [:map [:type [:= :pointer-update]]
                                  [:file-id :uuid] [:page-id :uuid]
                                  [:zoom {:optional true} [:maybe number?]]
                                  [:zoom-inverse {:optional true} [:maybe number?]]
                                  [:vbox {:optional true} [:maybe :map]]
                                  [:vport {:optional true} [:maybe :map]]
                                  [:position [:map [:x number?] [:y number?]]]])
   :presence-update (sm/validator [:map [:type [:= :presence-update]]
                                   [:file-id :uuid]
                                   [:page-id {:optional true} [:maybe :uuid]]])})

(def ^:private json-message-types
  (into {} (map (fn [k] [(name k) k])) (keys message-schemas)))

(defn- safe-request-id?
  [id]
  (or (uuid? id)
      (and (integer? id) (<= -9007199254740991 id 9007199254740991))
      (and (string? id) (<= (count id) 128))))

(defn prepare-message
  "Validate a decoded client message, coercing only known JSON fields."
  [format message]
  (let [message (if (and (= format :json) (map? message))
                  (let [type (get json-message-types (:type message))
                        id-keys (case type
                                  :subscribe-team [:team-id]
                                  (:subscribe-file :unsubscribe-file) [:file-id]
                                  (:pointer-update :presence-update) [:file-id :page-id]
                                  [])]
                    (reduce (fn [m k]
                              (if (string? (get m k))
                                (update m k uuid/parse*)
                                m))
                            (assoc message :type type)
                            id-keys))
                  message)
        validator (when (map? message) (get message-schemas (:type message)))]
    (if (and validator (validator message))
      {:message message}
      {:error (cond-> {:type :error
                       :error {:type :validation :code :invalid-websocket-message}}
                (safe-request-id? (:request-id message))
                (assoc :request-id (:request-id message)))})))

(defmulti handle-message
  (fn [_ _ message]
    (:type message)))

(defmethod handle-message :open
  [{:keys [::mbus/msgbus]} {:keys [::ws/id ::ws/output-ch ::ws/state ::profile-id ::session-id] :as wsp} _]
  (l/trace :fn "handle-message" :event "open" :conn-id id)
  (let [ch (sp/chan :buf (sp/dropping-buffer 16)
                    :xf  (remove #(= (:session-id %) session-id)))]

    ;; Subscribe to the profile channel and forward all messages to websocket output
    ;; channel (send them to the client).
    (swap! state assoc ::profile-subscription {:channel ch})

    ;; Forward the subscription messages directly to the websocket output channel
    (sp/pipe ch output-ch false)

    ;; Subscribe to the profile topic on msgbus/redis
    (mbus/sub! msgbus :topic profile-id :chan ch)

    ;; Subscribe to the system topic on msgbus/redis
    (mbus/sub! msgbus :topic (str uuid/zero) :chan ch)))

(defmethod handle-message :close
  [{:keys [::mbus/msgbus]} {:keys [::ws/id ::ws/state ::profile-id ::session-id]} _]
  (l/trace :fn "handle-message" :event "close" :conn-id id)
  (let [psub (::profile-subscription @state)
        tsub (::team-subscription @state)
        msg  {:type :disconnect
              :profile-id profile-id
              :session-id session-id}]

    ;; Close profile subscription if exists
    (when-let [ch (:channel psub)]
      (sp/close! ch)
      (mbus/purge! msgbus [ch]))

    ;; Close team subscription if exists
    (when-let [ch (:channel tsub)]
      (sp/close! ch)
      (mbus/purge! msgbus [ch]))

    ;; Close file subscription if exists
    (locking state
      (when-let [{:keys [topic] :as fsub} (::file-subscription @state)]
        (swap! state dissoc ::file-subscription)
        (stop-file-relay msgbus fsub)
        (mbus/pub! msgbus :topic topic :message msg)))))

(defn- get-team-organization-id
  "Returns the id of the organization that owns `team-id`, or nil when
  the team has no organization or nitrate cannot be reached."
  [cfg team-id]
  (try
    (-> (nitrate/call cfg :get-team-organization {:team-id team-id})
        (dm/get-in [:organization :id]))
    (catch Throwable cause
      (l/warn :hint "unable to resolve team organization"
              :team-id team-id
              :cause cause)
      nil)))

(defn- compatible-message?
  [{:keys [type changes origin session-id profile-id revn vern revision-ids catch-up-verified] :as message}]
  (and (if (contains? message :origin)
         (and (= :system origin) (nil? session-id) (nil? profile-id))
         (or (not (or catch-up-verified (fchanges/indivisible-effect? changes)))
             (and (uuid? session-id) (uuid? profile-id))))
       (or (not= :file-change type)
           (not (or origin (some cpc/resolved-change? changes)))
           (true? catch-up-verified))
       (or (not catch-up-verified)
           (and (nat-int? revn) (sm/valid-safe-int? vern)
                (vector? revision-ids) (= 1 (count revision-ids))
                (uuid? (first revision-ids))))))

(defn- encode-message-changes
  [format {:keys [changes] :as message}]
  (cond
    (not (contains? message :changes))
    message

    (= :json format)
    (try
      (update message :changes changes-json/encode-changes)
      (catch InterruptedException cause (throw cause))
      (catch Exception _ nil))

    (and (vector? changes) (every? cpc/valid-change? changes))
    message))

(defn- project-message
  [format {:keys [type] :as message}]
  (let [public (dissoc message :document-attrs :changes-version)]
    (case type
      :library-revision
      (select-keys message [:type :topic :file-id :revn :vern])

      ;; A legacy team projection is not evidence of a complete revision.
      :library-change
      (assoc (select-keys message [:topic :file-id :revn :vern]) :type :file-invalidated :library-change true)

      :file-invalidated
      (dissoc public :session-id)

      :file-change
      (or (when (compatible-message? message)
            (encode-message-changes format public))
          (assoc (select-keys message [:topic :file-id :revn :vern]) :type :file-invalidated))

      public)))

(defn- subscription-channel
  "Filter the author before stripping identity from notices, then project
  for the socket format before enqueueing any client data."
  [{:keys [::session-id ::format]}]
  (sp/chan :buf (sp/dropping-buffer 64)
           :xf (comp (remove #(= (:session-id %) session-id))
                     (map #(project-message format %)))))

(defmethod handle-message :subscribe-team
  [cfg {:keys [::ws/id ::ws/state ::profile-id] :as wsp} {:keys [team-id]}]
  (l/trace :fn "handle-message" :event "subscribe-team" :team-id team-id :conn-id id)
  (teams/check-read-permissions! cfg profile-id team-id)
  (let [prev-subs       (::team-subscription @state)
        organization-id (get-team-organization-id cfg team-id)
        ;; Resolved server-side so a client only hears its readable team's org
        topics          (cond-> [team-id]
                          (some? organization-id)
                          (conj organization-id))
        channel         (subscription-channel wsp)]

    ;; Team access covers revision notices, not the library's file data.
    (let [subs {:team-id team-id
                :organization-id organization-id
                :channel channel
                :topic team-id}]
      (swap! state assoc ::team-subscription subs))

    (start-relay wsp channel
                 #(team-readable? cfg profile-id team-id)
                 #(close-team-subscription cfg wsp team-id)
                 nil)

    (mbus/sub! (::mbus/msgbus cfg) :topics topics :chan channel)

    ;; Close previous subscription if exists
    (when-let [ch (:channel prev-subs)]
      (sp/close! ch)
      (mbus/purge! (::mbus/msgbus cfg) [ch]))))

(defn- start-file-relay
  [cfg {:keys [::profile-id ::ws/state] :as wsp} file-id channel]
  (start-relay wsp channel
               #(file-readable? cfg profile-id file-id)
               #(close-file-subscription cfg wsp file-id channel)
               (fn [{:keys [type]}]
                 (when (contains? #{:join-file :leave-file :disconnect} type)
                   (locking state
                     (let [subs (::file-subscription @state)]
                       (when (identical? channel (:channel subs))
                         (publish-file-presence cfg wsp :presence subs))))))))

(defn- active-file-channel?
  [state channel]
  (and (identical? channel (get-in @state [::file-subscription :channel]))
       (not (sp/closed? channel))))

(defn- confirm-file-subscription
  [cfg {:keys [::profile-id ::ws/state ::ws/output-ch ::ws/close-ch] :as wsp}
   {:keys [file-id channel confirmation]} subscription-id]
  (sp/go
    (try
      (if (and (true? (sp/take! confirmation))
               (active-file-channel? state channel)
               ;; Unlike periodic revalidation, confirmation must fail closed.
               (file-readable? cfg profile-id file-id))
        (locking state
          (when (and (active-file-channel? state channel)
                     (not (some-> close-ch sp/closed?)))
            (swap! state update ::file-subscription dissoc :confirmation)
            (start-file-relay cfg wsp file-id channel)
            (publish-file-presence cfg wsp :join-file (::file-subscription @state))
            ;; Do not wait for output space with teardown locked out.
            (sp/offer! output-ch {:type :file-subscription-ready
                                  :topic file-id
                                  :subscription-id subscription-id})))
        (close-file-subscription cfg wsp file-id channel))
      (catch InterruptedException cause
        (close-file-subscription cfg wsp file-id channel)
        (throw cause))
      (catch Throwable cause
        (close-file-subscription cfg wsp file-id channel)
        (l/error :hint "cannot confirm a websocket file subscription"
                 :file-id file-id
                 :profile-id profile-id
                 :cause cause)))))

(defmethod handle-message :subscribe-file
  [{:keys [::mbus/msgbus] :as cfg} {:keys [::ws/id ::ws/state ::profile-id] :as wsp}
   {:keys [file-id subscription-id] :as params}]
  (l/trace :fn "handle-message" :event "subscribe-file" :file-id file-id :conn-id id)
  (when (and (contains? params :subscription-id) (not (uuid? subscription-id)))
    (ex/raise :type :validation
              :code :invalid-subscription-id
              :hint "subscription-id must be a UUID"))
  (bfc/check-file-exists cfg file-id)
  (files/check-read-permissions! cfg profile-id file-id)
  (let [channel      (subscription-channel wsp)
        confirmation (when subscription-id (sp/chan :buf 1))
        can-edit     (boolean (files/has-edit-permissions? cfg profile-id file-id))
        subs         {:file-id file-id :channel channel :topic file-id
                      :confirmation confirmation :can-edit can-edit}]
    (locking state
      (let [[previous] (swap-vals! state assoc ::file-subscription subs)]
        (when-let [prev-subs (::file-subscription previous)]
          (stop-file-relay msgbus prev-subs)))
      (if confirmation
        (do
          (mbus/subscribe-confirmed msgbus file-id channel confirmation)
          (confirm-file-subscription cfg wsp subs subscription-id)
          nil)
        (do
          (start-file-relay cfg wsp file-id channel)
          (mbus/sub! msgbus :topic file-id :chan channel)
          (publish-file-presence cfg wsp :join-file subs))))))

(defmethod handle-message :unsubscribe-file
  [cfg {:keys [::ws/id] :as wsp} {:keys [file-id] :as params}]
  (l/trace :fn "handle-message" :event "unsubscribe-file" :file-id file-id :conn-id id)
  (close-file-subscription cfg wsp file-id))

(defmethod handle-message :presence-update
  [cfg {:keys [::ws/state] :as wsp} {:keys [file-id page-id]}]
  (locking state
    (let [subs (::file-subscription @state)]
      (when (= file-id (:file-id subs))
        (swap! state assoc-in [::file-subscription :page-id] page-id)
        (when-not (:confirmation subs)
          (publish-file-presence cfg wsp :presence (assoc subs :page-id page-id)))))))

(defmethod handle-message :keepalive
  [_ _ _]
  (l/trace :fn "handle-message" :event :keepalive))

(defmethod handle-message :broadcast
  [{:keys [::mbus/msgbus]} {:keys [::ws/id ::session-id ::profile-id]} message]
  (l/trace :fn "handle-message" :event "broadcast" :conn-id id)
  (let [message (-> message
                    (assoc :subs-id profile-id)
                    (assoc :profile-id profile-id)
                    (assoc :session-id session-id))]
    (mbus/pub! msgbus :topic profile-id :message message)))

(defmethod handle-message :pointer-update
  [{:keys [::mbus/msgbus]} {:keys [::ws/state ::session-id ::profile-id]} {:keys [file-id] :as message}]
  (when-let [subs (::file-subscription @state)]
    (when (= file-id (:file-id subs))
      (let [message (-> message
                        (assoc :subs-id file-id)
                        (assoc :profile-id profile-id)
                        (assoc :session-id session-id))]
        (mbus/pub! msgbus :topic file-id :message message)))))

(defmethod handle-message :default
  [_ {:keys [::ws/id]} message]
  (l/warn :hint "received unexpected message"
          :message message
          :conn-id id))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SUBSCRIPTION REVOCATION
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; A subscription is authorized once, when it is opened, and that single
;; decision is then trusted for as long as the connection lives. The
;; mutation that changes access announces it on
;; `app.rpc.notifications/internal-revocation-topic`, and every backend
;; re-verifies the subscriptions it owns for that profile.
;;
;; The announcement travels over the message bus precisely because this
;; registry is local: the RPC that revokes access runs on whichever
;; instance received the request, which is usually not the one holding
;; the socket.

(defn revalidate-profile-subscriptions
  "Re-checks every subscription held by the connections of `profile-id`
  and closes the ones that are no longer authorized.

  The event is the trigger, the fresh check is the decision.
  `file-readable?` and `team-readable?` mirror the gates of
  `:subscribe-file` and extend them to teams: resource exists
  (a soft-deleted row grants nothing) and the profile reads it.
  The organization-owner fallback keeps a downgrade to viewer and a
  non-member owner from being mistaken for revocations — but not a
  soft-deleted resource.

  A file subscription that stays readable gets its edit permission
  recomputed, and a change is announced to the other sessions.

  Returns the number of subscriptions it closed."
  [cfg profile-id]
  (let [closed (volatile! 0)]
    (doseq [id (connections-for-profile profile-id)]
      (when-let [wsp (get-connection id)]
        (let [subs (some-> wsp ::ws/state deref)
              fsub (get subs ::file-subscription)
              tsub (get subs ::team-subscription)]
          (when-let [{:keys [file-id channel]} fsub]
            (if (file-readable? cfg profile-id file-id)
              (refresh-file-edit-permission cfg wsp file-id channel)
              (when (close-file-subscription* cfg wsp file-id channel)
                (vswap! closed inc))))
          (when (and tsub
                     (not (team-readable? cfg profile-id
                                          (:team-id tsub))))
            (close-team-subscription cfg wsp (:team-id tsub))
            (vswap! closed inc)))))
    @closed))

(defn- get-team-file-ids
  [cfg team-ids file-ids]
  (if (and (seq team-ids) (seq file-ids))
    (db/run! cfg
             (fn [{:keys [::db/conn]}]
               (into #{}
                     (map :id)
                     (db/exec! conn ["SELECT f.id FROM file AS f
                                       JOIN project AS p ON p.id = f.project_id
                                      WHERE f.id = ANY(?) AND p.team_id = ANY(?)"
                                     (db/create-array conn "uuid" file-ids)
                                     (db/create-array conn "uuid" team-ids)]))))
    #{}))

(defn- revalidate-profile-root-teams
  "Recheck only local subscriptions to these teams and their current files.
   Membership is not an index: an organization owner can read without it."
  [cfg team-ids]
  (when (seq team-ids)
    (let [team-ids (set team-ids)
          connections (mapv (fn [wsp] [wsp (some-> wsp ::ws/state deref)])
                            (vals (:connections @state)))
          file-ids (into #{} (keep (comp :file-id ::file-subscription second)) connections)
          affected-files (get-team-file-ids cfg team-ids file-ids)
          closed (volatile! 0)]
      (doseq [[wsp subs] connections]
        (let [profile-id (::profile-id wsp)
              file-id (-> subs ::file-subscription :file-id)
              team-id (-> subs ::team-subscription :team-id)]
          (when (and (contains? affected-files file-id)
                     (not (file-readable? cfg profile-id file-id)))
            (close-file-subscription cfg wsp file-id)
            (vswap! closed inc))
          (when (and (contains? team-ids team-id)
                     (not (team-readable? cfg profile-id team-id)))
            (close-team-subscription cfg wsp team-id)
            (vswap! closed inc))))
      @closed)))

(defn- watch-revocations
  "Consumes revocation events and applies them to the connections this
  instance owns. Returns the subscription channel, which `ig/halt-key!`
  closes to stop the loop."
  [{:keys [::mbus/msgbus] :as cfg}]
  (let [ch (sp/chan :buf (sp/dropping-buffer 64))]
    (mbus/sub! msgbus
               :topic notifications/internal-revocation-topic
               :chan ch)
    (sp/go-loop []
      (when-let [{:keys [type profile-id team-id team-ids]} (sp/take! ch)]
        (try
          (cond
            (= :profile-permissions-changed type)
            (when (pos? (revalidate-profile-subscriptions cfg profile-id))
              (l/debug :hint "revoked websocket subscriptions"
                       :profile-id profile-id))

            (= :team-permissions-changed type)
            (let [revoked (->> (teams/get-team-members cfg team-id)
                               (map :id)
                               (map #(revalidate-profile-subscriptions cfg %))
                               (reduce + 0))]
              (when (pos? revoked)
                (l/debug :hint "revoked websocket subscriptions"
                         :team-id team-id
                         :count revoked)))

            (= :profile-root-teams-changed type)
            (revalidate-profile-root-teams cfg team-ids))
          (catch Throwable cause
            (l/error :hint "cannot revalidate websocket subscriptions"
                     :profile-id profile-id
                     :team-id team-id
                     :cause cause)))
        (recur)))
    ch))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; INTEGRANT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private schema:revocation-watcher
  [:map
   ::mbus/msgbus
   ::db/pool
   [:app.nitrate/client {:optional true} [:maybe :map]]])

(defmethod ig/assert-key ::revocation-watcher
  [_ params]
  (assert (sm/valid? schema:revocation-watcher params)))

(defmethod ig/init-key ::revocation-watcher
  [_ cfg]
  (watch-revocations cfg))

(defmethod ig/halt-key! ::revocation-watcher
  [_ ch]
  (sp/close! ch))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HTTP HANDLER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- on-connect
  [{:keys [::mtx/metrics]} {:keys [::ws/id] :as wsp}]
  (let [created-at (ct/now)]
    (l/trace :fn "on-connect" :conn-id id)
    (register-connection id wsp)
    (mtx/run! metrics
              :id :websocket-active-connections
              :inc 1)

    (assoc wsp ::ws/on-disconnect
           (fn []
             (l/trace :fn "on-disconnect" :conn-id id)
             (unregister-connection id)
             (mtx/run! metrics :id :websocket-active-connections :dec 1)
             (mtx/run! metrics
                       :id :websocket-session-timing
                       :val (/ (inst-ms (ct/diff created-at (ct/now))) 1000.0))))))

(defn- on-rcv-message
  [{:keys [::mtx/metrics ::profile-id ::session-id]} message]
  (mtx/run! metrics
            :id :websocket-messages-total
            :labels recv-labels
            :inc 1)
  (assoc message :profile-id profile-id :session-id session-id))

(defn- on-snd-message
  [{:keys [::mtx/metrics]} message]
  (mtx/run! metrics
            :id :websocket-messages-total
            :labels send-labels
            :inc 1)
  message)

(defn http-handler
  "The websocket upgrade request handler. Returns the upgrade
  response containing the websocket listener built with the
  codecs of the negotiated payload format."
  [cfg {:keys [params ::session/profile-id] :as request}]
  (let [session-id (some-> params :session-id uuid/parse*)
        format     (cnegot/negotiate-format request)]
    (when-not (uuid? session-id)
      (ex/raise :type :validation
                :code :missing-session-id
                :hint "missing or invalid session-id found"))

    (cond
      (not profile-id)
      (ex/raise :type :authentication
                :hint "authentication required")

      ;; WORKAROUND: we use the adapter specific predicate for
      ;; performance reasons; for now, the ring default impl for
      ;; `upgrade-request?` parses all requests headers before perform
      ;; any checking.
      (not (yws/upgrade-request? request))
      (ex/raise :type :validation
                :code :websocket-request-expected
                :hint "this endpoint only accepts websocket connections")

      :else
      (do
        (l/trace :hint "websocket request"
                 :profile-id profile-id
                 :session-id session-id
                 :format format)
        {::yws/listener (ws/listener request
                                     ::ws/on-rcv-message (partial on-rcv-message cfg)
                                     ::ws/on-snd-message (partial on-snd-message cfg)
                                     ::ws/on-connect (partial on-connect cfg)
                                     ::ws/handler (partial handle-message cfg)
                                     ::ws/encode-fn (resolve-encoder format)
                                     ::ws/decode-fn (resolve-decoder format)
                                     ::ws/prepare-fn (partial prepare-message format)
                                     ::format format
                                     ::profile-id profile-id
                                     ::session-id session-id)}))))


(def ^:private schema:routes-params
  [:map
   ::mbus/msgbus
   ::mtx/metrics
   ::db/pool
   ::session/manager])

(defmethod ig/assert-key ::routes
  [_ params]
  (assert (sm/valid? schema:routes-params params)))

(defmethod ig/init-key ::routes
  [_ cfg]
  ["/ws/notifications" {:middleware [[session/authz cfg]]
                        :handler (partial http-handler cfg)}])
