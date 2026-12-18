;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.notifications
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.msgbus :as mbus]))

(defn- invalidation
  [{:keys [id revn vern]}]
  {:type :file-invalidated :file-id id :revn revn :vern vern})

(defn- team-message
  [file {file-changes :changes :as message} {:keys [changes session-id] :as library}]
  (if (and (fchanges/indivisible-effect? file-changes)
           (or library (and (:is-shared file) (some fchanges/library-effect? file-changes)))
           (or (not= file-changes changes)
               (not-every? fchanges/library-safe? file-changes)))
    ;; Keep the author filter on the bus. The relay removes the session
    ;; before forwarding the notice to any other client.
    (cond-> (assoc (invalidation (merge file (select-keys message [:revn :vern]))) :library-change true)
      (or session-id (:session-id message)) (assoc :session-id (or session-id (:session-id message))))
    library))

(defn notify-change
  "Capture optional file and team messages in the writing transaction.
  The callback owns neither the connection nor a lazy file. Maintenance may run offline."
  [{:keys [::mbus/msgbus]} {:keys [id team-id] :as file} message library]
  (let [library (when team-id (team-message file message library))]
    (when (and msgbus (or message library))
      (db/after-commit
       (fn []
         (when message
           (mbus/pub! msgbus :topic id :message message))
         (when library
           (mbus/pub! msgbus :topic team-id :message library)))))))

(defn notify-file-invalidated
  ([cfg file]
   (notify-file-invalidated cfg file nil))
  ([cfg file session-id]
   (let [message (cond-> (invalidation file)
                   session-id (assoc :session-id session-id))]
     (notify-change cfg file message (when (:is-shared file) (assoc message :library-change true))))))

(defn notify-revision
  "Publish the certified file effect, never its proof or internal
  Document supplement on the team topic."
  [cfg file {:keys [id redo-changes library-change] :as row} document-attrs]
  (let [common  (assoc (select-keys row [:file-id :revn :origin :repaired
                                         :profile-id :session-id])
                       :vern (:vern file) :revision-ids [id])
        event   (cond-> (assoc common :type :file-change :changes redo-changes
                               :catch-up-verified true :document-attrs document-attrs)
                  library-change (assoc :library-change true))
        library (when library-change
                  (assoc common :type :library-change :changes redo-changes
                         :modified-at (:modified-at file)))]
    (notify-change cfg file event library)))

(defn notify-team-change
  [cfg team notification]
  (let [msgbus (::mbus/msgbus cfg)
        team-id (:id team)]
    (mbus/pub! msgbus
               :topic team-id
               :message {:type :team-organization-change
                         :team team
                         :notification notification})))


(defn notify-user-organization-change
  [cfg profile-id organization-id organization-name notification]
  (let [msgbus (::mbus/msgbus cfg)]
    (mbus/pub! msgbus
               :topic profile-id
               :message {:type :user-organization-change
                         :topic profile-id
                         :organization-id organization-id
                         :organization-name organization-name
                         :notification notification})))


(defn notify-organization-deletion
  [cfg organization-id organization-name teams deleted-teams]
  (let [msgbus (::mbus/msgbus cfg)]
    (mbus/pub! msgbus
               :topic organization-id
               :message {:type :organization-deleted
                         :organization-id organization-id
                         :organization-name organization-name
                         :teams teams
                         :deleted-teams deleted-teams})))

(defn notify-organization-member-role-change
  "Tells the dashboards open on a team of the organization that a member
  changed between Editor and Viewer, so they read the team members and
  invitations again."
  [cfg organization-id profile-id role]
  (let [msgbus (::mbus/msgbus cfg)]
    (mbus/pub! msgbus
               :topic organization-id
               :message {:type :organization-member-role-change
                         :organization-id organization-id
                         :profile-id profile-id
                         :role role})))

(defn notify-organization-change-sso
  [cfg organization-id]
  (let [msgbus (::mbus/msgbus cfg)]
    (mbus/pub! msgbus
               :topic organization-id
               :message {:type :organization-change-sso
                         :organization-id organization-id})))

;; --- Subscription revocation

;; A websocket subscription is authorized once, when it is opened, and
;; that single decision is trusted for as long as the connection lives.
;; A mutation that can take access away announces it here, and every
;; backend re-verifies the subscriptions it owns for that profile.
;;
;; The announcement travels over the message bus precisely because the
;; connection registry is local to one backend instance, while the RPC
;; that revokes access runs on whichever instance received the request,
;; which is usually not the one holding the socket.

(def internal-revocation-topic
  "Message-bus topic carrying backend-internal revocation events.

  A fixed uuid that is never a real resource id, so it cannot collide
  with a file, team or profile topic — and deliberately not the
  `uuid/zero` system topic, which is piped straight into the client
  output channel, so anything published there would reach every
  connected client.

  No client can subscribe here. `:subscribe-file` and `:subscribe-team`
  only accept ids that first pass a permission check, so a client can
  never make the bus deliver this topic to it."
  (uuid/uuid "ffffffff-ffff-ffff-ffff-ffffffffffff"))

(defn notify-permissions-changed
  "Asks every backend to re-verify the websocket subscriptions currently
  held by `profile-id`.

  Deferred past the commit: the watcher decides from a fresh permission
  check on another connection, so announcing before the transaction
  commits would let it see the old state and close nothing. Outside a
  transaction the announcement goes out immediately.

  The watcher always decides from a fresh permission check, so an extra
  announcement is safe: it closes nothing whose access still holds."
  [cfg profile-id]
  (db/after-commit
   (fn []
     (let [msgbus (::mbus/msgbus cfg)]
       (mbus/pub! msgbus
                  :topic internal-revocation-topic
                  :message {:type :profile-permissions-changed
                            :profile-id profile-id})))))

(defn notify-team-permissions-changed
  "Asks every backend to re-verify the subscriptions of every member of
  `team-id`.

  Used when a change can move a resource out of the reach of a whole
  team (moving, deleting or soft-deleting files, projects and teams). One
  event per team: the watcher resolves the members itself, so a large
  team cannot overflow the bounded publish buffers on the way out.

  Like `notify-permissions-changed`, deferred past the commit."
  [cfg team-id]
  (db/after-commit
   (fn []
     (let [msgbus (::mbus/msgbus cfg)]
       (mbus/pub! msgbus
                  :topic internal-revocation-topic
                  :message {:type :team-permissions-changed
                            :team-id team-id})))))
