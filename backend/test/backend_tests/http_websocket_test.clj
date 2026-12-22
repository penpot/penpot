;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.http-websocket-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-json :as changes-json]
   [app.common.files.migrations :as fmg]
   [app.common.json :as json]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.transit :as tr]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.http :as http]
   [app.http.session :as session]
   [app.http.websocket :as ws]
   [app.msgbus :as mbus]
   [app.nitrate :as nitrate]
   [app.redis :as rds]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.teams :as teams]
   [app.rpc.notifications :as ntf]
   [app.srepl.helpers :as h]
   [app.util.blob :as blob]
   [app.util.websocket :as util-ws]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [promesa.exec.csp :as sp]
   [yetti.adapter :as yt]
   [yetti.websocket :as yws])
  (:import
   io.undertow.Undertow
   io.undertow.Undertow$ListenerInfo
   java.net.http.HttpClient
   java.net.http.WebSocket
   java.net.http.WebSocket$Listener
   java.net.InetSocketAddress
   java.net.URI
   java.util.concurrent.TimeUnit))

(defn- with-clean-registry
  "Runs `f` against an empty connection registry, restoring the previous
  contents afterwards so tests cannot leak connections into each other."
  [f]
  (let [saved @ws/state]
    (reset! ws/state {:connections {} :by-profile {}})
    (try (f)
         (finally (reset! ws/state saved)))))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset with-clean-registry)

(defn make-wsp
  [profile-id state output-ch]
  {::util-ws/id (uuid/next)
   ::util-ws/state state
   ::util-ws/output-ch output-ch
   ::ws/format :transit
   ::ws/profile-id profile-id
   ::ws/session-id (uuid/next)})

(t/deftest subscribe-file-permission-check
  (let [profile1 (th/create-profile* 1 {:is-active true})
        profile2 (th/create-profile* 2 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile1)
                                     :project-id (:default-project-id profile1)})
        cfg      th/*system*
        state    (atom {})
        output-ch (sp/chan :buf (sp/dropping-buffer 64))]

    (t/testing "rejects unauthorized user"
      (let [wsp (make-wsp (:id profile2) state output-ch)]
        (t/is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"not found"
               ((get-method ws/handle-message :subscribe-file)
                cfg wsp {:file-id (:id file)})))))

    (t/testing "permission check passes for authorized user"
      (t/is (nil? (files/check-read-permissions! cfg (:id profile1) (:id file)))))))

(t/deftest subscribe-team-permission-check
  (let [profile1 (th/create-profile* 1 {:is-active true})
        profile2 (th/create-profile* 2 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id profile1)})
        cfg      th/*system*
        state    (atom {})
        output-ch (sp/chan :buf (sp/dropping-buffer 64))]

    (t/testing "rejects unauthorized user"
      (let [wsp (make-wsp (:id profile2) state output-ch)]
        (t/is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"not found"
               ((get-method ws/handle-message :subscribe-team)
                cfg wsp {:team-id (:id team)})))))

    (t/testing "permission check passes for authorized user"
      (t/is (nil? (teams/check-read-permissions! cfg (:id profile1) (:id team)))))))

(defn- subscribed-topics
  "Runs :subscribe-team for `profile-id` on `team-id` with `nitrate-call`
  standing in for nitrate; returns the topics and the stored subscription."
  [profile-id team-id nitrate-call]
  (let [state     (atom {})
        output-ch (sp/chan :buf (sp/dropping-buffer 64))
        wsp       (make-wsp profile-id state output-ch)
        calls     (atom [])]
    (with-redefs [nitrate/call nitrate-call
                  mbus/sub!    (fn [_ & {:keys [topics]}]
                                 (swap! calls conj topics))]
      ((get-method ws/handle-message :subscribe-team)
       th/*system* wsp {:team-id team-id}))
    (some-> @state ::ws/team-subscription :channel sp/close!)
    {:topics @calls
     :subscription (::ws/team-subscription @state)}))

(t/deftest subscribe-team-subscribes-to-team-organization
  (let [profile (th/create-profile* 1 {:is-active true})
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        org-id  (uuid/next)]

    (t/testing "adds the organization topic when the team has one"
      (let [{:keys [topics subscription]}
            (subscribed-topics (:id profile) team-id
                               (fn [_ method params]
                                 (when (= :get-team-organization method)
                                   {:id (:team-id params)
                                    :organization {:id org-id}})))]
        (t/is (= [[team-id org-id]] topics))
        (t/is (= org-id (:organization-id subscription)))))

    (t/testing "subscribes only to the team when it has no organization"
      (let [{:keys [topics subscription]}
            (subscribed-topics (:id profile) team-id (constantly nil))]
        (t/is (= [[team-id]] topics))
        (t/is (nil? (:organization-id subscription)))))

    (t/testing "subscribes to the team when nitrate fails"
      (let [{:keys [topics]}
            (subscribed-topics (:id profile) team-id
                               (fn [& _] (throw (ex-info "nitrate down" {}))))]
        (t/is (= [[team-id]] topics))))))

(t/deftest pointer-update-validates-file-id
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        cfg      th/*system*
        file-id  (:id file)
        sub-ch   (sp/chan :buf (sp/dropping-buffer 64))
        state    (atom {::ws/file-subscription {:file-id file-id
                                                :channel sub-ch
                                                :topic file-id}})
        output-ch (sp/chan :buf (sp/dropping-buffer 64))
        wsp      (make-wsp (:id profile) state output-ch)]

    (t/testing "skips publish when file-id does not match subscription"
      (let [wrong-msg {:type :pointer-update
                       :file-id (uuid/next)
                       :position {:x 10 :y 20}
                       :zoom 1.0}]
        (t/is (nil?
               ((get-method ws/handle-message :pointer-update)
                cfg wsp wrong-msg)))))

    (t/testing "does nothing when no file subscription exists"
      (let [empty-state (atom {})
            empty-wsp   (make-wsp (:id profile) empty-state output-ch)
            msg         {:type :pointer-update
                         :file-id file-id
                         :position {:x 10 :y 20}
                         :zoom 1.0}]
        (t/is (nil?
               ((get-method ws/handle-message :pointer-update)
                cfg empty-wsp msg)))))))

(t/deftest presence-update-publishes-the-page
  (let [profile   (th/create-profile* 1 {:is-active true})
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
        file-id   (:id file)
        page-id   (uuid/next)
        state     (atom {::ws/file-subscription {:file-id file-id
                                                 :channel (sp/chan :buf (sp/dropping-buffer 64))
                                                 :topic file-id
                                                 :can-edit true}})
        output-ch (sp/chan :buf (sp/dropping-buffer 64))
        wsp       (make-wsp (:id profile) state output-ch)
        published (atom [])]

    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! published conj message))]
      (t/testing "keeps the page and tells the other sessions"
        ((get-method ws/handle-message :presence-update)
         th/*system* wsp {:type :presence-update :file-id file-id :page-id page-id})
        (t/is (= page-id (-> @state ::ws/file-subscription :page-id)))
        (t/is (= [{:type :presence
                   :file-id file-id
                   :session-id (::ws/session-id wsp)
                   :profile-id (:id profile)
                   :can-edit true
                   :page-id page-id}]
                 @published)))

      (t/testing "ignores other files"
        (reset! published [])
        ((get-method ws/handle-message :presence-update)
         th/*system* wsp {:type :presence-update :file-id (uuid/next) :page-id page-id})
        (t/is (empty? @published))))))

(t/deftest subscribe-file-knows-whether-the-session-can-edit
  (let [profile1  (th/create-profile* 1 {:is-active true})
        file      (th/create-file* 1 {:profile-id (:id profile1)
                                      :project-id (:default-project-id profile1)})
        state     (atom {})
        output-ch (sp/chan :buf (sp/dropping-buffer 64))
        wsp       (make-wsp (:id profile1) state output-ch)
        published (atom [])]
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! published conj message))
                  mbus/sub! (fn [& _] nil)]
      ((get-method ws/handle-message :subscribe-file)
       th/*system* wsp {:file-id (:id file)}))
    (some-> @state ::ws/file-subscription :channel sp/close!)
    (t/is (true? (-> @state ::ws/file-subscription :can-edit)))
    (t/is (true? (:can-edit (first @published))))))
;; --- SUBSCRIPTION REVOCATION
;;
;; GHSA-m53j-2766-6jqw: a websocket subscription checks read permission
;; once, at subscribe time. Once the connection is subscribed to the
;; message-bus topic it keeps receiving live content for the rest of its
;; life, even after access is revoked.

(def ^:private revocation-timeout-ms
  "How long to wait for a message that should never arrive. Long enough
  to absorb the round trip through redis, short enough to keep the test
  fast."
  500)

(def ^:private delivery-timeout-ms
  "How long to wait for a message the save publishes through redis."
  5000)

(defn- drain-window!
  "Blocks for up to `ms` draining `ch`, and returns the first message
  matching `type` (a single type or a set), or nil when the window passes."
  [ch type ms]
  (let [types    (if (set? type) type #{type})
        deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [remain (- deadline (System/currentTimeMillis))]
        (when (pos? remain)
          (let [[msg _] (sp/alts! [ch (sp/timeout-chan remain)])]
            (if (contains? types (:type msg))
              msg
              (recur))))))))

(defn- poll-msg!
  "Drains `ch` for up to `ms`, returning the first message matching `type`
  (a single type or a set), or nil when none arrives.

  Draining rather than reading a single message matters for the negative
  assertions: a live subscription also carries presence traffic, so
  \"no `:file-change` arrived\" is the property under test, not \"the
  channel stayed empty\"."
  [ch type ms]
  (let [result (promise)]
    (sp/go
      (when-let [msg (drain-window! ch type ms)]
        (deliver result msg)))
    (deref result (inc ms) nil)))

(defn- collect-messages
  "Keep every message until all expected types arrive or the deadline passes."
  [ch expected ms]
  (let [result   (promise)
        deadline (sp/timeout-chan ms)]
    (sp/go
      (loop [remaining expected
             messages  []]
        (if (empty? remaining)
          (deliver result messages)
          (let [[message _] (sp/alts! [deadline ch] :priority true)]
            (if (nil? message)
              (deliver result messages)
              (recur (disj remaining (:type message))
                     (conj messages message)))))))
    (deref result (+ ms 100) [])))

(def ^:private delivery-attempts
  "How many times a positive delivery assertion publishes before giving
  up. The second attempt only happens when the subscription was not known
  to redis yet; more than that means the traffic is not flowing at all."
  3)

(defn- poll-published!
  "Publishes with `publish!` and returns the first message of `type` that
  reaches `ch`, publishing again when a window of `ms` passes without one.

  The subscription reaches redis through an asynchronous action, so a
  message published right after subscribing can be lost before redis knows
  the subscription, and a single publish makes the test bet on winning
  that race. Repeating it after a window that saw nothing removes the
  race without weakening the assertion: the test still proves that the
  client receives a message it published, and a publish only repeats when
  the window saw nothing."
  [ch publish! type ms]
  (let [result (promise)]
    (sp/go
      (loop [attempt 1]
        (when (<= attempt delivery-attempts)
          (publish!)
          (if-let [msg (drain-window! ch type ms)]
            (deliver result msg)
            (recur (inc attempt))))))
    (deref result (+ (* (inc delivery-attempts) ms) 100) nil)))

(defn- open-registered-connection
  "Registers a connection for `profile-id` in the real registry, so the
  revocation watcher can find it, and returns the pieces a test needs to
  drive it and inspect what it did."
  [profile-id]
  (let [id       (uuid/next)
        output   (sp/chan :buf (sp/dropping-buffer 64))
        ws-state (atom {})
        wsp      (make-wsp profile-id ws-state output)]
    (ws/register-connection id wsp)
    {:id id :wsp wsp :state ws-state :output output}))

(defn- open-subscription!
  "Opens a registered subscription for `profile-id` and returns the
  output channel that receives whatever it forwards.

  The connection goes through the real registry on purpose: these tests
  assert the end-to-end path, where a mutation announces the change and
  the watcher closes the subscription."
  [handler profile-id params]
  (let [{:keys [wsp output]} (open-registered-connection profile-id)]
    ((get-method ws/handle-message handler) th/*system* wsp params)
    output))

(defn- wait-until
  "Polls `pred` until it holds or `ms` elapses. Returns whether it held."
  [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond
        (pred)                                   true
        (>= (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 25) (recur))))))

(defn- subscribe
  [{:keys [wsp] :as conn} handler params]
  ((get-method ws/handle-message handler) th/*system* wsp params)
  conn)

(defn- subscribed-file [conn] (-> @(:state conn) ::ws/file-subscription :file-id))
(defn- subscribed-team [conn] (-> @(:state conn) ::ws/team-subscription :team-id))

(t/deftest root-only-profile-deletion-rejects-new-subscriptions
  (let [owner (th/create-profile* 1 {:is-active true})
        file (th/create-file* 1 {:profile-id (:id owner)
                                 :project-id (:default-project-id owner)})
        conn (open-registered-connection (:id owner))]
    (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
      (t/is (th/success? (th/command! {::th/type :delete-profile
                                       ::rpc/profile-id (:id owner)}))))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (subscribe conn :subscribe-file {:file-id (:id file)})))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (subscribe conn :subscribe-team {:team-id (:default-team-id owner)})))))

(t/deftest root-only-profile-deletion-revalidates-existing-subscriptions
  (let [owner (th/create-profile* 1 {:is-active true})
        file (th/create-file* 1 {:profile-id (:id owner)
                                 :project-id (:default-project-id owner)})
        conn (-> (open-registered-connection (:id owner))
                 (subscribe :subscribe-file {:file-id (:id file)})
                 (subscribe :subscribe-team {:team-id (:default-team-id owner)}))]
    (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
      (t/is (th/success? (th/command! {::th/type :delete-profile
                                       ::rpc/profile-id (:id owner)}))))
    (ws/revalidate-profile-subscriptions th/*system* (:id owner))
    (t/is (nil? (subscribed-file conn)))
    (t/is (nil? (subscribed-team conn)))))

(t/deftest root-only-profile-deletion-preserves-unrelated-shared-team
  (let [owner (th/create-profile* 1 {:is-active true})
        member (th/create-profile* 2 {:is-active true})
        team (th/create-team* 1 {:profile-id (:id owner)})
        _ (th/create-team-role* {:team-id (:id team) :profile-id (:id member) :role :editor})
        project (th/create-project* 1 {:profile-id (:id owner) :team-id (:id team)})
        file (th/create-file* 1 {:profile-id (:id owner) :project-id (:id project)})
        conn (-> (open-registered-connection (:id owner))
                 (subscribe :subscribe-file {:file-id (:id file)})
                 (subscribe :subscribe-team {:team-id (:id team)}))]
    (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
      (t/is (th/success? (th/command! {::th/type :delete-profile
                                       ::rpc/profile-id (:id member)}))))
    (t/is (zero? (ws/revalidate-profile-subscriptions th/*system* (:id owner))))
    (t/is (= (:id file) (subscribed-file conn)))
    (t/is (= (:id team) (subscribed-team conn)))))

(defn- publisher!
  "Returns a fn that publishes `message` on `topic` through the system
  msgbus, the same path as save notifications."
  []
  (let [msgbus (::mbus/msgbus th/*system*)]
    (fn [topic message]
      (mbus/pub! msgbus :topic topic :message message))))

(defn- save-params
  [profile file session-id revn]
  {::rpc/profile-id (:id profile)
   :id (:id file) :session-id session-id :revn revn :vern 0
   :features cfeat/supported-features})

(defn- set-shape-attr
  [page-id shape-id attr value]
  {:type :mod-obj :page-id page-id :id shape-id
   :operations [{:type :set :attr attr :val value}]})

(defn- get-broken-file-fixture
  [i]
  (let [profile (th/create-profile* i {:is-active true})
        file    (th/create-file* i {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        page-id (first (get-in file [:data :pages]))
        shape   (uuid/next)
        changes [(th/add-rect-change page-id shape)
                 (set-shape-attr page-id shape :frame-id (uuid/next))]
        out     (with-redefs [cf/flags (disj cf/flags :file-validation :file-schema-validation)]
                  (th/command! (assoc (save-params profile file (uuid/next) 0)
                                      ::th/type :update-file-v2
                                      :commits [(th/editor-commit changes)])))]
    (t/is (th/success? out))
    (t/is (= 1 (-> out :result :written peek :revn)))
    {:file file :profile profile :page-id page-id :shape shape :revn 1}))

(defn- save-v2
  [{:keys [profile file]} session-id revn changes]
  (th/command! (assoc (save-params profile file session-id revn)
                      ::th/type :update-file-v2
                      :commits [(th/editor-commit changes revn)])))

(defn- get-written-redo
  [file-id save-result]
  (let [id (get-in save-result [:result :written 0 :id])]
    (->> (th/db-get :file-data {:file-id file-id :id id})
         :data blob/decode :commits (into [] (mapcat :redo-changes)))))

(defn- await-topic
  [conn topic]
  (let [publish (publisher!)
        probe   (uuid/next)
        msg     (poll-published! (:output conn) #(publish topic {:type probe}) probe 500)]
    (t/is (= probe (:type msg)))))

(defn- close-save-subscriptions
  [{:keys [id wsp state output]}]
  (when-let [file-id (get-in @state [::ws/file-subscription :file-id])]
    (ws/close-file-subscription th/*system* wsp file-id))
  (when-let [team-id (get-in @state [::ws/team-subscription :team-id])]
    (ws/close-team-subscription th/*system* wsp team-id))
  (ws/unregister-connection id)
  (sp/close! output))

(t/deftest shared-restore-reaches-the-initiating-team-session-only
  (let [owner      (th/create-profile* 1 {:is-active true})
        outsider   (th/create-profile* 2 {:is-active true})
        owner-id   (:id owner)
        team-id    (:id (th/create-team* 1 {:profile-id owner-id}))
        project    (th/create-project* 1 {:profile-id owner-id :team-id team-id})
        other-team (:default-team-id outsider)
        org-id     (uuid/next)
        file       (th/create-file* 1 {:profile-id owner-id
                                       :project-id (:id project)
                                       :is-shared true})
        file-id    (:id file)
        snapshot   (th/command! {::th/type :create-file-snapshot
                                 ::rpc/profile-id owner-id
                                 :file-id file-id
                                 :label "Shared version"})
        snap-id    (get-in snapshot [:result :id])
        page-id    (first (get-in file [:data :pages]))
        saved      (binding [cf/flags (disj cf/flags :file-catch-up)]
                     (save-v2 {:profile owner :file file} (uuid/next) 0
                              [{:type :mod-page :id page-id :name "Before restore"}]))
        caller     (open-registered-connection owner-id)
        other      (open-registered-connection (:id outsider))
        peer       (open-registered-connection owner-id)
        session-id (get-in caller [:wsp ::ws/session-id])]
    (t/is (th/success? snapshot))
    (t/is (= 1 (-> saved :result :written peek :revn)))
    (try
      (let [call nitrate/call]
        (with-redefs [nitrate/call (fn [cfg method params]
                                     (if (= :get-team-organization method)
                                       {:organization {:id org-id}}
                                       (call cfg method params)))]
          (subscribe caller :subscribe-team {:team-id team-id})
          (subscribe other :subscribe-team {:team-id other-team})))
      (subscribe caller :subscribe-file {:file-id file-id})
      (subscribe peer :subscribe-file {:file-id file-id})
      (await-topic caller team-id)
      (await-topic caller file-id)
      (await-topic other other-team)
      ;; Both team relays hear the organization topic, so a broadcast there
      ;; would also reach the other team.
      (await-topic other org-id)
      (await-topic peer file-id)

      (th/db-update! :file {:vern Integer/MAX_VALUE} {:id file-id})
      (let [restore       (th/command! {::th/type :restore-file-snapshot
                                        ::rpc/profile-id owner-id
                                        ::rpc/session-id session-id
                                        :file-id file-id
                                        :id snap-id})
            {:keys [revn vern]} (th/db-get :file {:id file-id})
            created-at (:created-at (th/db-get :file-change {:file-id file-id :id snap-id}))
            restore-types #{:library-restored :file-restored :file-invalidated}
            file-event (poll-msg! (:output peer) restore-types delivery-timeout-ms)
            probe      (uuid/next)
            publish    (publisher!)
            ;; The restore queues its notice before returning. This probe
            ;; follows that notice through the same file subscription.
            _          (publish file-id {:type probe})
            received   (group-by :type (collect-messages (:output caller)
                                                         #{:library-restored probe}
                                                         delivery-timeout-ms))]
        (t/is (th/success? restore))
        (t/is (nil? (:result restore)))
        (t/is (= 2 revn))
        (t/is (= Integer/MIN_VALUE vern))
        (t/is (= {:type :file-restored :topic file-id :file-id file-id
                  :revn revn :vern vern :session-id session-id :profile-id owner-id
                  :label "Shared version"
                  :created-at (inst-ms created-at)}
                 (update file-event :created-at #(some-> % inst-ms))))
        ;; The bus adds :topic for routing; it is not part of the payload.
        (t/is (= [{:type :library-restored :topic team-id :file-id file-id
                   :revn 2 :vern vern}]
                 (:library-restored received)))
        (t/is (= [{:type probe :topic file-id}] (get received probe)))
        (t/is (not-any? received [:file-restored :file-invalidated]))
        (t/is (nil? (poll-msg! (:output other) restore-types revocation-timeout-ms)))
        (t/is (nil? (poll-msg! (:output caller) restore-types revocation-timeout-ms)))
        (t/is (nil? (poll-msg! (:output peer) restore-types revocation-timeout-ms)))
        (t/is (= :object-not-found
                 (th/ex-code (:error (th/command! {::th/type :get-file
                                                   ::rpc/profile-id (:id outsider)
                                                   :id file-id}))))))
      (finally
        (close-save-subscriptions caller)
        (close-save-subscriptions other)
        (close-save-subscriptions peer)))))

(t/deftest subscriptions-only-need-a-topic
  (let [file {:type :subscribe-file :file-id (uuid/next)}
        team {:type :subscribe-team :team-id (uuid/next)}]
    (t/is (= file (:message (ws/prepare-message :transit file))))
    (t/is (= team (:message (ws/prepare-message :transit team))))
    (t/is (= team (:message (ws/prepare-message :json {:type "subscribe-team" :team-id (str (:team-id team))}))))))

(defn- get-json-message
  [message]
  (-> ((#'ws/resolve-encoder :json) message)
      (json/decode :key-fn json/read-kebab-key)))

(defn- with-notification-sockets
  [profile f]
  (let [cfg     th/*system*
        token   (->> (session/create-session (::session/manager cfg) {:profile-id (:id profile)})
                     (#'session/assign-token cfg)
                     :token)
        handler (#'http/router-handler (::http/router cfg))
        ^Undertow server (yt/start! (yt/server handler {:http/host "127.0.0.1" :http/port 0 :xnio/io-threads 1}))
        sockets (atom [])]
    (try
      (let [^Undertow$ListenerInfo listener (first (.getListenerInfo server))
            ^InetSocketAddress addr (.getAddress listener)
            origin (str "ws://127.0.0.1:" (.getPort addr))]
        (with-open [client (HttpClient/newHttpClient)]
          (try
            (f (fn [format session-id]
                 (let [output  (sp/chan :buf 64)
                       decode  (ws/resolve-decoder format)
                       buffer  (StringBuilder.)
                       receive (reify WebSocket$Listener
                                 (onText [_ socket data last-frame]
                                   (.append buffer ^CharSequence data)
                                   (when last-frame
                                     (sp/offer! output (update (decode (str buffer)) :type keyword))
                                     (.setLength buffer 0))
                                   (.request ^WebSocket socket 1)
                                   nil))
                       uri     (URI/create (str origin "/ws/notifications?session-id=" session-id
                                                (when (= format :json) "&_fmt=json")))
                       socket  (-> (.newWebSocketBuilder client)
                                   (.header "Cookie" (str "auth-token=" token))
                                   (.buildAsync uri receive)
                                   (.get 5 TimeUnit/SECONDS))
                       encode  (ws/resolve-encoder format)]
                   (swap! sockets conj socket)
                   {:output output
                    :send (fn [message]
                            (-> (.sendText ^WebSocket socket (encode message) true)
                                (.get 5 TimeUnit/SECONDS)))})))
            (finally
              (doseq [^WebSocket socket @sockets]
                (.abort socket))))))
      (finally
        (yt/stop! server)))))

(t/deftest a-shared-library-announces-every-written-revision-on-both-socket-formats
  (with-redefs [cf/flags (conj cf/flags :file-catch-up)]
    (let [profile   (th/create-profile* 1 {:is-active true})
          pid       (:id profile)
          team-id   (:default-team-id profile)
          file      (th/create-file* 1 {:profile-id pid :project-id (:default-project-id profile) :is-shared true})
          file-id   (:id file)
          page-id   (uuid/next)
          shape-id  (uuid/next)
          token-id  (uuid/next)
          main-id   (uuid/next)
          component-id (uuid/next)
          session   (uuid/next)
          base      (bfc/get-file th/*system* file-id :realize? true)
          notice    (fn [revn] {:type :library-revision :topic team-id :file-id file-id :revn revn :vern 0})
          types     #{:library-revision :library-change :file-invalidated}
          save      #(save-v2 {:profile profile :file file} session %1 %2)
          receive   #(poll-msg! (:output %1) %2 delivery-timeout-ms)]
      (with-notification-sockets
        profile
        (fn [open]
          (let [author (open :transit session)
                peer   (open :transit (uuid/next))
                json   (open :json (uuid/next))
                viewer (open :transit (uuid/next))
                publish (publisher!)]
            (doseq [conn [author peer json]]
              ((:send conn) {:type :subscribe-team :team-id team-id})
              (t/is (some? (poll-published! (:output conn)
                                            #(publish team-id {:type :revision-test-probe}) :revision-test-probe 500))))
            ((:send viewer) {:type :subscribe-file :file-id file-id :subscription-id (uuid/next)})
            (t/is (some? (receive viewer :file-subscription-ready)))
            (t/is (th/success? (save 0 [{:type :add-page :id page-id :name "Library page"}
                                        (th/add-rect-change page-id shape-id)
                                        {:type :add-obj :id main-id :page-id page-id :parent-id uuid/zero :frame-id uuid/zero
                                         :obj (cts/setup-shape {:id main-id :name "Button" :type :frame
                                                                :parent-id uuid/zero :frame-id uuid/zero
                                                                :main-instance true :component-root true
                                                                :component-id component-id :component-file file-id})}
                                        {:type :add-component :id component-id :name "Button" :path ""
                                         :main-instance-id main-id :main-instance-page page-id}])))
            (t/is (= (notice 1) (receive peer types)))
            (t/is (= (update (get-json-message (notice 1)) :type keyword) (receive json types)))
            (let [first-file (receive viewer :file-change)
                  saved-at   (ct/truncate (ct/in-future {:seconds 1}) :millis)
                  edit       (binding [ct/*clock* (ct/fixed-clock saved-at)]
                               (save 1 [(set-shape-attr page-id shape-id :name "After opening")
                                        {:type :mod-component :id component-id :name "Card"}
                                        {:type :set-token-set :id token-id :attrs {:id token-id :name "Brand"}}]))
                  id         (get-in edit [:result :written 0 :id])]
              (t/is (th/success? edit))
              (t/is (= (notice 2) (receive peer types)))
              (t/is (= (update (get-json-message (notice 2)) :type keyword) (receive json types)))
              (let [second-file (receive viewer :file-change)
                    history     (th/command-raw! {::th/type :get-file-changes ::rpc/profile-id pid
                                                  :file-id file-id :vern 0 :since 0})
                    applied     (reduce #(cpc/process-file-changes %1 (:changes %2) :exact)
                                        base [first-file second-file])]
                (t/is (= [1 2] (mapv :revn (:rows history))))
                (t/is (= [id] (:revision-ids second-file)))
                (t/is (true? (:library-change second-file)))
                (t/is (true? (get-in history [:rows 1 :library-change])))
                (t/is (patches/same-value? (get-written-redo file-id edit) (:changes second-file)))
                (t/is (patches/same-value? (:changes second-file) (get-in history [:rows 1 :changes])))
                (t/is (not (contains? second-file :document-attrs)))
                (t/is (= saved-at (get-in applied [:data :components component-id :modified-at])))
                (t/is (patches/same-data? (:data (bfc/get-file th/*system* file-id :realize? true)) (:data applied))))
              (let [no-op (:result (save 2 [{:type :mod-page :id page-id :name "Library page"}]))]
                (t/is (true? (:accepted-no-effect no-op)))
                (t/is (= [] (:written no-op))))
              (t/is (nil? (poll-msg! (:output author) types revocation-timeout-ms)))
              (t/is (nil? (poll-msg! (:output peer) types revocation-timeout-ms)))
              (t/is (nil? (poll-msg! (:output viewer) :file-change revocation-timeout-ms)))
              (t/is (nil? (poll-msg! (:output json) types revocation-timeout-ms))))))))))

(t/deftest json-relay-keeps-the-file-effect-and-never-forwards-a-legacy-team-projection
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)})
        id      (:id file)
        team    (:default-team-id profile)
        peer    (-> (open-registered-connection (:id profile))
                    (assoc-in [:wsp ::ws/format] :json)
                    (subscribe :subscribe-file {:file-id id}))
        library (-> (open-registered-connection (:id profile))
                    (assoc-in [:wsp ::ws/format] :json)
                    (subscribe :subscribe-team {:team-id team}))
        event   {:file-id id :revn 2 :vern 0 :session-id (uuid/next) :profile-id (:id profile)
                 :revision-ids [(uuid/next)] :document-attrs {:name "Internal"}
                 :changes [{:type :mod-page :id (uuid/next) :name "private"}
                           {:type :mod-obj :id (uuid/next) :page-id (uuid/next)
                            :operations [{:type :patch-applied-tokens :remove [:fill]}]}]}
        invalid {:type :file-invalidated :file-id id :revn 2 :vern 0}]
    (try
      (await-topic peer id)
      (await-topic library team)
      (ntf/notify-change th/*system* (assoc file :team-id team :is-shared true)
                         (assoc event :type :file-change :library-change true)
                         (assoc event :type :library-change :modified-at (ct/now)
                                :changes [{:type :patch-entry :section :colors :id (uuid/next)
                                           :op :modify :set {:name "Shared asset"}}]))
      (let [wire (get-json-message (poll-msg! (:output peer) :file-change delivery-timeout-ms))]
        (t/is (= (str id) (:topic wire)))
        (t/is (= (:changes event) (changes-json/decode-changes (:changes wire))))
        (t/is (not (contains? wire :document-attrs)))
        (t/is (not (contains? wire :catch-up-verified))))
      (t/is (= (assoc invalid :topic team :library-change true)
               (poll-msg! (:output library) :file-invalidated delivery-timeout-ms)))
      (ntf/notify-change th/*system* (assoc file :team-id team :is-shared true)
                         (assoc event :type :file-change :revn 3)
                         nil)
      (t/is (nil? (poll-msg! (:output library) #{:file-invalidated :library-change :library-revision}
                             revocation-timeout-ms)))
      (finally
        (close-save-subscriptions peer)
        (close-save-subscriptions library)))))

(t/deftest system-events-use-the-subscribers-format-and-not-a-human-session
  (do
    (let [profile  (th/create-profile* 1)
          file     (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)})
          id       (:id file)
          team     (:default-team-id profile)
          file-sub {:file-id id}
          conn     (-> (open-registered-connection (:id profile))
                       (subscribe :subscribe-file (assoc file-sub :subscription-id (uuid/next)))
                       (subscribe :subscribe-team {:team-id team}))
          json     (-> (open-registered-connection (:id profile))
                       (assoc-in [:wsp ::ws/format] :json)
                       (subscribe :subscribe-file file-sub))
          publish  (publisher!)
          event    {:type :file-change :file-id id :origin :system :revn 2 :vern 0
                    :revision-ids [(uuid/next)]
                    :catch-up-verified true
                    :changes [{:type :patch-file-context :add-features ["fdata/shape-data-type"]}]}
          lib      (assoc (dissoc event :catch-up-verified) :type :library-change :modified-at (ct/inst 1000)
                          :changes [{:type :patch-entry :op :modify :section :colors
                                     :id (uuid/next) :set {:name "New"}}])]
      (try
        (t/is (some? (poll-msg! (:output conn) :file-subscription-ready 2000)))
        (await-topic conn team)
        (await-topic json id)
        (publish id (assoc event :document-attrs {:name "Internal"}))
        (t/is (= (assoc event :topic id) (poll-msg! (:output conn) :file-change delivery-timeout-ms)))
        (let [wire (get-json-message (poll-msg! (:output json) :file-change delivery-timeout-ms))]
          (t/is (= {:type "file-change" :file-id (str id) :topic (str id)
                    :origin "system" :revn 2 :vern 0 :catch-up-verified true
                    :revision-ids (mapv str (:revision-ids event))}
                   (dissoc wire :changes)))
          (t/is (= (:changes event) (changes-json/decode-changes (:changes wire)))))
        (publish team lib)
        (t/is (= {:type :file-invalidated :topic team :file-id id :revn 2 :vern 0 :library-change true}
                 (poll-msg! (:output conn) :file-invalidated delivery-timeout-ms)))
        (publish id (dissoc event :origin))
        (t/is (= :file-invalidated
                 (:type (poll-msg! (:output conn) :file-invalidated delivery-timeout-ms))))
        (t/is (= :file-invalidated
                 (:type (poll-msg! (:output json) :file-invalidated delivery-timeout-ms))))
        (finally
          (close-save-subscriptions conn)
          (close-save-subscriptions json))))))

(t/deftest committed-system-repairs-reach-transit-and-json-listeners
  (do
    (let [profile (th/create-profile* 1)
          pid     (:id profile)
          file    (th/create-file* 1 {:profile-id pid :project-id (:default-project-id profile)
                                      :is-shared true})
          id      (:id file)
          team    (:default-team-id profile)
          page    (first (get-in file [:data :pages]))
          peer    (subscribe (open-registered-connection pid) :subscribe-file
                             {:file-id id :subscription-id (uuid/next)})
          old     (-> (open-registered-connection pid)
                      (assoc-in [:wsp ::ws/format] :json)
                      (subscribe :subscribe-file {:file-id id}))
          library (subscribe (open-registered-connection pid) :subscribe-team
                             {:team-id team})
          legacy  (-> (open-registered-connection pid)
                      (assoc-in [:wsp ::ws/format] :json)
                      (subscribe :subscribe-team {:team-id team}))
          receive #(poll-msg! (:output %1) %2 delivery-timeout-ms)
          notice  {:type :library-revision :topic team :file-id id :vern 0 :revn 1}]
      (try
        (t/is (some? (receive peer :file-subscription-ready)))
        (await-topic old id)
        (await-topic library team)
        (await-topic legacy team)
        (db/tx-run! th/*system* h/process-file! id
                    (fn [file _] (assoc-in file [:data :options :base-font-size] "17")))
        (let [row     (th/db-get :file-change {:file-id id :revn 1 :kind fchanges/revision-kind})
              common  {:file-id id :origin :system :revn 1 :vern 0 :revision-ids [(:id row)]
                       :repaired true
                       :changes [{:type :patch-data :set {:options {:base-font-size "17"}}}]}
              message (receive library :library-revision)]
          (t/is (= notice message))
          (t/is (= (assoc common :topic id :type :file-change :library-change true :catch-up-verified true)
                   (receive peer :file-change)))
          (let [file-wire (get-json-message (receive old :file-change))
                team-wire (get-json-message (receive legacy :library-revision))]
            (t/is (= (:changes common) (changes-json/decode-changes (:changes file-wire))))
            (t/is (= (mapv str (:revision-ids common)) (:revision-ids file-wire)))
            (t/is (true? (:catch-up-verified file-wire)))
            (t/is (= (get-json-message notice) team-wire))))
        (db/tx-run! th/*system* h/process-file! id
                    (fn [file _]
                      (-> file
                          (assoc-in [:data :options :base-font-size] "18")
                          (assoc-in [:data :pages-index page :name] "Private"))))
        (let [full (receive peer :file-change)]
          (t/is (= 2 (:revn full) (count (:changes full))))
          (t/is (= "Private" (get-in full [:changes 1 :set :name])))
          (t/is (true? (:library-change full)))
          (t/is (= (assoc notice :revn 2)
                   (first (sp/alts! [(:output library) (sp/timeout-chan delivery-timeout-ms)])))))
        (finally
          (close-save-subscriptions peer)
          (close-save-subscriptions old)
          (close-save-subscriptions library)
          (close-save-subscriptions legacy))))))

(t/deftest a-retired-change-invalidates-both-socket-formats
  (let [id      (uuid/next)
        notice  {:type :file-invalidated :topic id :file-id id :revn 2 :vern 0}
        message (assoc notice
                       :type :file-change
                       :origin :system :revision-ids [(uuid/next)] :catch-up-verified true
                       :changes [{:type :patch-obj :op :modify :id (uuid/next) :page-id (uuid/next)
                                  :set {:name "Retired"}}])]
    (t/is (= notice (#'ws/project-message :transit message)))
    (t/is (= notice (#'ws/project-message :json message)))))

(t/deftest unconfirmed-transit-file-subscription-receives-token-edits
  (do
    (let [profile (th/create-profile* 1)
          file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)
                                      :is-shared true})
          id      (:id file)
          team    (:default-team-id profile)
          peer    (subscribe (open-registered-connection (:id profile))
                             :subscribe-file {:file-id id})
          legacy  (-> (open-registered-connection (:id profile))
                      (assoc-in [:wsp ::ws/format] :json)
                      (subscribe :subscribe-file {:file-id id}))
          library (subscribe (open-registered-connection (:id profile)) :subscribe-team
                             {:team-id team})
          author  (subscribe (open-registered-connection (:id profile)) :subscribe-team
                             {:team-id team})
          page    (first (get-in file [:data :pages]))
          shape   (uuid/next)
          changes [(th/add-rect-change page shape)
                   {:type :mod-obj :page-id page :id shape
                    :operations [{:type :patch-applied-tokens :set {:fill "brand"}}]}]]
      (try
        (await-topic peer id)
        (await-topic legacy id)
        (await-topic author team)
        (await-topic library team)
        (let [out (th/command! (assoc (save-params profile file (get-in author [:wsp ::ws/session-id]) 0)
                                      ::th/type :update-file-v2
                                      :commits [(th/editor-commit changes)]))
              msg (poll-msg! (:output peer) :file-change delivery-timeout-ms)
              redo (get-written-redo id out)
              applied (cpc/process-changes (:data (fdata/realize th/*system* file)) redo)]
          (t/is (= 1 (-> out :result :written peek :revn) (:revn msg)))
          (t/is (not (contains? msg :changes-version)))
          (t/is (true? (:catch-up-verified msg)))
          (t/is (= redo (:changes msg)))
          (t/is (= {:fill "brand"} (get-in applied [:pages-index page :objects shape :applied-tokens])))
          (t/is (= {:topic team :type :library-revision :file-id id :revn 1 :vern 0}
                   (first (sp/alts! [(:output library) (sp/timeout-chan delivery-timeout-ms)]))))
          (t/is (nil? (poll-msg! (:output author) :library-revision revocation-timeout-ms)))
          (let [wire (get-json-message (poll-msg! (:output legacy) :file-change delivery-timeout-ms))]
            (t/is (= redo (changes-json/decode-changes (:changes wire))))
            (t/is (true? (:catch-up-verified wire)))))
        (finally
          (close-save-subscriptions peer)
          (close-save-subscriptions author)
          (close-save-subscriptions library)
          (close-save-subscriptions legacy))))))

(t/deftest saves-mark-library-deltas-after-sharing-an-open-file
  (let [profile    (th/create-profile* 1 {:is-active true})
        profile-id (:id profile)
        team-id    (:default-team-id profile)
        file       (th/create-file* 1 {:profile-id profile-id :project-id (:default-project-id profile)})
        file-id    (:id file)
        page-id    (first (get-in file [:data :pages]))
        saver      (subscribe (open-registered-connection profile-id) :subscribe-file {:file-id file-id})
        peer       (subscribe (open-registered-connection profile-id) :subscribe-file {:file-id file-id})
        library    (subscribe (open-registered-connection profile-id) :subscribe-team {:team-id team-id})
        session-id (get-in saver [:wsp ::ws/session-id])]
    (try
      (await-topic saver file-id)
      (await-topic peer file-id)
      (await-topic library team-id)
      (t/is (false? (:is-shared file)))
      (t/is (true? (get-in (th/command! {::th/type :set-file-shared
                                         ::rpc/profile-id profile-id
                                         :id file-id
                                         :is-shared true})
                           [:result :is-shared])))
      (let [rect     (th/add-rect-change page-id (uuid/next))
            changes  [{:type :mod-page :id page-id :name "Renamed"} rect]
            out      (save-v2 {:profile profile :file file} session-id 0 changes)
            file-msg (poll-msg! (:output peer) :file-change delivery-timeout-ms)
            team-msg (poll-msg! (:output library) :library-revision delivery-timeout-ms)]
        (t/is (th/success? out))
        (t/is (= 1 (:revn file-msg) (:revn team-msg)))
        (t/is (= session-id (:session-id file-msg)))
        (t/is (true? (:library-change file-msg)))
        (t/is (= (get-written-redo file-id out) (:changes file-msg)))
        (t/is (= {:type :library-revision :topic team-id :file-id file-id :revn 1 :vern 0}
                 team-msg)))
      (t/is (nil? (poll-msg! (:output saver) :file-change revocation-timeout-ms)))
      (finally
        (close-save-subscriptions saver)
        (close-save-subscriptions peer)
        (close-save-subscriptions library)))))

(t/deftest a-page-only-edit-announces-the-shared-head-without-marking-library-impact
  (let [profile    (th/create-profile* 1 {:is-active true})
        profile-id (:id profile)
        team-id    (:default-team-id profile)
        file       (th/create-file* 1 {:profile-id profile-id :project-id (:default-project-id profile)})
        file-id    (:id file)
        page-id    (first (get-in file [:data :pages]))
        peer       (subscribe (open-registered-connection profile-id) :subscribe-file {:file-id file-id})
        library    (subscribe (open-registered-connection profile-id) :subscribe-team {:team-id team-id})
        fixture    {:profile profile :file file}
        session-id (uuid/next)]
    (try
      (await-topic peer file-id)
      (await-topic library team-id)
      (t/testing "A library edit in a private file"
        (let [changes [(th/add-rect-change page-id (uuid/next))]
              out     (save-v2 fixture session-id 0 changes)
              msg     (poll-msg! (:output peer) :file-change delivery-timeout-ms)]
          (t/is (th/success? out))
          (t/is (= (get-written-redo file-id out) (:changes msg)))
          (t/is (not (contains? msg :library-change)))
          (t/is (nil? (poll-msg! (:output library) #{:library-change :library-revision :file-invalidated}
                                 revocation-timeout-ms)))))
      (t/is (true? (get-in (th/command! {::th/type :set-file-shared
                                         ::rpc/profile-id profile-id
                                         :id file-id
                                         :is-shared true})
                           [:result :is-shared])))
      (t/testing "A page-only edit in a shared file"
        (let [changes [{:type :mod-page :id page-id :name "Renamed page"}]
              out     (save-v2 fixture session-id 1 changes)
              msg     (poll-msg! (:output peer) :file-change delivery-timeout-ms)]
          (t/is (th/success? out))
          (t/is (= (get-written-redo file-id out) (:changes msg)))
          (t/is (not (contains? msg :library-change)))
          (t/is (= {:type :library-revision :topic team-id :file-id file-id :revn 2 :vern 0}
                   (poll-msg! (:output library) :library-revision delivery-timeout-ms)))))
      (finally
        (close-save-subscriptions peer)
        (close-save-subscriptions library)))))

(t/deftest the-saver-receives-an-autonomous-migration-notice-but-not-its-own-edit
  (let [profile   (th/create-profile* 1 {:is-active true})
        pid       (:id profile)
        team-id   (:default-team-id profile)
        file      (th/create-file* 1 {:profile-id pid :project-id (:default-project-id profile) :is-shared true})
        file-id   (:id file)
        page-id   (first (get-in file [:data :pages]))
        author    (subscribe (open-registered-connection pid) :subscribe-team {:team-id team-id})
        peer      (subscribe (open-registered-connection pid) :subscribe-team {:team-id team-id})
        session   (get-in author [:wsp ::ws/session-id])
        notice    (fn [revn] {:type :library-revision :topic team-id :file-id file-id :revn revn :vern 0})
        receive   #(poll-msg! (:output %) :library-revision delivery-timeout-ms)]
    (try
      (await-topic author team-id)
      (await-topic peer team-id)
      (th/db-delete! :file-migration {:file-id file-id :name (last fmg/available-migrations)})
      (let [out (save-v2 {:profile profile :file file} session 0
                         [{:type :mod-page :id page-id :name "After migration"}])]
        (t/is (th/success? out))
        (t/is (= 2 (get-in out [:result :written 0 :revn])))
        (t/is (= (notice 1) (receive author) (receive peer)))
        (t/is (= (notice 2) (receive peer)))
        (t/is (nil? (poll-msg! (:output author) #{:library-revision :library-change :file-invalidated}
                               revocation-timeout-ms))))
      (finally
        (close-save-subscriptions author)
        (close-save-subscriptions peer)))))

(t/deftest rolled-back-shared-save-does-not-publish-to-file-or-team
  (let [profile    (th/create-profile* 1 {:is-active true})
        profile-id (:id profile)
        team-id    (:default-team-id profile)
        file       (th/create-file* 1 {:profile-id profile-id
                                       :project-id (:default-project-id profile)
                                       :is-shared true})
        file-id    (:id file)
        page-id    (first (get-in file [:data :pages]))
        peer       (subscribe (open-registered-connection profile-id) :subscribe-file {:file-id file-id})
        library    (subscribe (open-registered-connection profile-id) :subscribe-team {:team-id team-id})
        after      db/after-commit
        fault      (ex-info "Rollback after save notification registration" {})]
    (try
      (await-topic peer file-id)
      (await-topic library team-id)
      (let [out (with-redefs [db/after-commit (fn [callback]
                                                (after callback)
                                                (throw fault))]
                  (save-v2 {:profile profile :file file} (uuid/next) 0
                           [(th/add-rect-change page-id (uuid/next))]))]
        (t/is (identical? fault (:error out)))
        (t/is (= 0 (:revn (th/db-get :file {:id file-id}))))
        (t/is (nil? (poll-msg! (:output peer) :file-change revocation-timeout-ms)))
        (t/is (nil? (poll-msg! (:output library) #{:library-change :library-revision :file-invalidated}
                               revocation-timeout-ms))))
      (finally
        (close-save-subscriptions peer)
        (close-save-subscriptions library)))))

(t/deftest v2-save-sends-one-complete-repair-and-announces-it-to-the-team
  (with-redefs [cf/flags (conj cf/flags :file-validation)]
    (let [{:keys [profile file page-id shape revn] :as fixture} (get-broken-file-fixture 1)
          profile-id (:id profile)
          file-id    (:id file)
          team-id    (:default-team-id profile)
          params     {:file-id file-id}
          saver      (subscribe (open-registered-connection profile-id) :subscribe-file params)
          peer       (subscribe (open-registered-connection profile-id) :subscribe-file params)
          library    (subscribe (open-registered-connection profile-id) :subscribe-team {:team-id team-id})]
      (try
        (await-topic saver file-id)
        (await-topic peer file-id)
        (await-topic library team-id)
        (let [session-id (get-in saver [:wsp ::ws/session-id])
              rename     (set-shape-attr page-id shape :name "repaired edit")
              out        (save-v2 fixture session-id revn
                                  [{:type :mod-page :id page-id :name "Page change"} rename])
              result     (:result out)
              file-msg   (poll-msg! (:output peer) :file-change delivery-timeout-ms)
              lib-msg    (poll-msg! (:output library) :library-revision delivery-timeout-ms)]
          (t/is (th/success? out))
          (t/is (= (inc revn) (-> result :written peek :revn) (:revn file-msg) (:revn lib-msg)))
          (t/is (true? (:library-change file-msg)))
          (t/is (= (mapv :id (:written result)) (:revision-ids file-msg)))
          (t/is (= :before-edit (get-in result [:repair :position])))
          (t/is (= (blob/decode (:changes (th/db-get :file-change {:file-id file-id
                                                                   :id (-> result :written peek :id)})))
                   (:changes file-msg)))
          (t/is (true? (:catch-up-verified file-msg)))
          (t/is (= {:type :library-revision :topic team-id :file-id file-id :revn (inc revn) :vern 0}
                   lib-msg))
          (t/is (= {:session-id session-id :vern 0 :repaired true}
                   (select-keys file-msg [:session-id :repair-base-revn :vern :repaired])))
          (t/is (nil? (poll-msg! (:output saver) :file-change revocation-timeout-ms)))
          (t/is (nil? (poll-msg! (:output peer) :file-change revocation-timeout-ms)))
          (t/is (nil? (poll-msg! (:output library) #{:library-change :library-revision :file-invalidated}
                                 revocation-timeout-ms))))
        (finally
          (close-save-subscriptions saver)
          (close-save-subscriptions peer)
          (close-save-subscriptions library))))))

(t/deftest v2-inline-repair-keeps-its-before-edit-position
  (with-redefs [cf/flags (conj cf/flags :file-validation)]
    (let [{:keys [profile file page-id shape revn]} (get-broken-file-fixture 1)
          team-id    (:default-team-id profile)
          library    (subscribe (open-registered-connection (:id profile)) :subscribe-team {:team-id team-id})
          session-id (uuid/next)
          rename     (set-shape-attr page-id shape :name "edit after repair")]
      (try
        (await-topic library team-id)
        (let [out (th/command! (assoc (save-params profile file session-id revn)
                                      ::th/type :update-file-v2
                                      :commits [(th/editor-commit [rename] revn)]))
              repair (get-in out [:result :repair])
              msg    (poll-msg! (:output library) :library-revision delivery-timeout-ms)]
          (t/is (th/success? out))
          (t/is (= :before-edit (:position repair)))
          (t/is (= {:type :library-revision :topic team-id :file-id (:id file) :revn (inc revn) :vern 0}
                   msg))
          (t/is (nil? (poll-msg! (:output library) :library-change revocation-timeout-ms))))
        (finally
          (close-save-subscriptions library))))))

(t/deftest v2-publishes-the-persisted-repair-and-media-effect-in-both-formats
  (with-redefs [cf/flags (conj cf/flags :file-validation :file-catch-up)]
    (let [{:keys [profile file page-id shape revn] :as fixture} (get-broken-file-fixture 1)
          profile-id (:id profile)
          file-id    (:id file)
          team-id    (:default-team-id profile)
          source     (th/create-file* 2 {:profile-id profile-id :project-id (:default-project-id profile)})
          storage-id (uuid/next)
          _          (th/db-insert! :storage-object {:id storage-id :size 100 :backend "test"})
          image      (th/create-file-media-object* {:file-id (:id source) :media-id storage-id :mtype "image/jpeg"})
          fills      [{:fill-opacity 1 :fill-image (select-keys image [:id :width :height :mtype])}]
          broken     (bfc/get-file th/*system* file-id :realize? true)
          params     {:file-id file-id}
          saver      (subscribe (open-registered-connection profile-id) :subscribe-file params)
          peer       (subscribe (open-registered-connection profile-id) :subscribe-file params)
          json-peer  (-> (open-registered-connection profile-id)
                         (assoc-in [:wsp ::ws/format] :json)
                         (subscribe :subscribe-file params))
          library    (subscribe (open-registered-connection profile-id) :subscribe-team
                                {:team-id team-id})]
      (try
        (await-topic saver file-id)
        (await-topic peer file-id)
        (await-topic json-peer file-id)
        (await-topic library team-id)
        (let [session-id (get-in saver [:wsp ::ws/session-id])
              out        (save-v2 fixture session-id revn
                                  [(set-shape-attr page-id shape :fills fills)])
              result     (:result out)
              [row]      (:written result)
              peer-msg   (poll-msg! (:output peer) :file-change delivery-timeout-ms)
              json-msg   (get-json-message (poll-msg! (:output json-peer) :file-change delivery-timeout-ms))
              lib-msg    (poll-msg! (:output library) :library-revision delivery-timeout-ms)
              notice     {:type :library-revision :topic team-id :file-id file-id :revn (inc revn) :vern 0}
              stored     (bfc/get-file th/*system* file-id :realize? true)
              range      (th/command-raw! {::th/type :get-file-changes ::rpc/profile-id profile-id
                                           :file-id file-id :vern 0 :since revn})
              linked-id  (get-in stored [:data :pages-index page-id :objects shape :fills 0 :fill-image :id])]
          (t/is (th/success? out))
          (t/is (= {:revn revn :vern 0 :media-relinked true :recovery {:mode :none}}
                   (dissoc result :written :repair)))
          (t/is (= {:id (:id row) :revn (inc revn) :position :replace-edit :repaired true}
                   (dissoc (:repair result) :changes)))
          (t/is (uuid? linked-id))
          (t/is (not= (:id image) linked-id))
          (t/is (true? (:library-change peer-msg)))
          (t/is (= [(:id row)] (:revision-ids peer-msg)))
          (t/is (= {:session-id session-id :revn (inc revn) :vern 0 :repaired true
                    :catch-up-verified true}
                   (select-keys peer-msg [:session-id :revn :vern :repaired :repair-base-revn
                                          :changes-version :catch-up-verified :document-attrs])))
          (t/is (= notice lib-msg))
          (t/is (= (get-json-message (dissoc peer-msg :changes)) (dissoc json-msg :changes)))
          (t/is (= (get-written-redo file-id out) (:changes peer-msg) (get-in result [:repair :changes])
                   (get-in range [:rows 0 :changes])
                   (changes-json/decode-changes (:changes json-msg))))
          (t/is (= (:data stored) (cpc/process-changes (:data broken) (:changes peer-msg))))
          (t/is (nil? (poll-msg! (:output peer) :file-change revocation-timeout-ms)))
          (t/is (nil? (poll-msg! (:output library) :library-change revocation-timeout-ms)))
          (t/is (nil? (poll-msg! (:output saver) :file-change revocation-timeout-ms))))
        (finally
          (close-save-subscriptions json-peer)
          (close-save-subscriptions saver)
          (close-save-subscriptions peer)
          (close-save-subscriptions library))))))

(t/deftest later-commit-can-publish-and-sort-before-a-repaired-save
  (with-redefs [cf/flags (conj cf/flags :file-validation)]
    (let [{:keys [profile file page-id shape revn] :as fixture} (get-broken-file-fixture 1)
          peer      (subscribe (open-registered-connection (:id profile)) :subscribe-file
                               {:file-id (:id file)})
          timestamp (ct/now)
          callback  (atom nil)
          after     db/after-commit]
      (try
        (await-topic peer (:id file))
        (let [first-save  (with-redefs [db/after-commit (fn [f] (after #(reset! callback f)))
                                        ct/now          (constantly timestamp)]
                            (save-v2 fixture (uuid/next) revn [(set-shape-attr page-id shape :name "first")]))
              second-save (with-redefs [ct/now (constantly (ct/minus timestamp (ct/duration {:millis 1})))]
                            (save-v2 fixture (uuid/next) revn [(set-shape-attr page-id shape :name "later")]))
              ordinary    (poll-msg! (:output peer) :file-change delivery-timeout-ms)]
          (t/is (th/success? first-save))
          (t/is (th/success? second-save))
          ;; The later edit has the earliest timestamp, but its predecessor
          ;; proof and the rows of its own write follow revision order.
          (t/is (= [(inc revn)]
                   (mapv :revn (get-in second-save [:result :recovery :required]))))
          (t/is (= [(+ revn 2)] (mapv :revn (get-in second-save [:result :written]))))
          (t/is (= (+ revn 2) (-> second-save :result :written peek :revn) (:revn ordinary)))
          (t/is (= [(get-in second-save [:result :written 0 :id])] (:revision-ids ordinary)))
          (@callback)
          (let [aggregate (poll-msg! (:output peer) :file-change delivery-timeout-ms)]
            (t/is (= (inc revn) (:revn aggregate)))
            (t/is (true? (:repaired aggregate)))
            (t/is (= (mapv :id (get-in first-save [:result :written])) (:revision-ids aggregate)))
            (t/is (= (:revision-ids aggregate)
                     (mapv :id (get-in second-save [:result :recovery :required]))))))
        (finally (close-save-subscriptions peer))))))

;; --- CONNECTION REGISTRY

(t/deftest registry-indexes-connections-by-profile
  (let [profile-a (uuid/next)
        profile-b (uuid/next)
        conn-a    (uuid/next)
        conn-b    (uuid/next)
        conn-c    (uuid/next)]

    (t/testing "a profile with no connections has an empty index"
      (t/is (= #{} (ws/connections-for-profile profile-a))))

    (ws/register-connection conn-a {::ws/profile-id profile-a})
    (ws/register-connection conn-b {::ws/profile-id profile-a})
    (ws/register-connection conn-c {::ws/profile-id profile-b})

    (t/testing "connections are indexed under their profile"
      (t/is (= #{conn-a conn-b} (ws/connections-for-profile profile-a)))
      (t/is (= #{conn-c} (ws/connections-for-profile profile-b))))

    (t/testing "connections are retrievable by id"
      (t/is (= profile-a (::ws/profile-id (ws/get-connection conn-a))))
      (t/is (nil? (ws/get-connection (uuid/next)))))

    (t/testing "unregistering removes it from both the map and the index"
      (ws/unregister-connection conn-b)
      (t/is (= #{conn-a} (ws/connections-for-profile profile-a)))
      (t/is (nil? (ws/get-connection conn-b))))

    (t/testing "a profile whose last connection left is dropped from the index"
      (ws/unregister-connection conn-a)
      (t/is (= #{} (ws/connections-for-profile profile-a)))
      (t/is (not (contains? (:by-profile @ws/state) profile-a)))
      (t/is (= #{conn-c} (ws/connections-for-profile profile-b))))

    (t/testing "unregistering an unknown connection is a no-op"
      (ws/unregister-connection (uuid/next))
      (t/is (= #{conn-c} (ws/connections-for-profile profile-b)))
      (t/is (= conn-c (-> (:connections @ws/state) keys first))))))

(t/deftest close-file-subscription-drops-only-the-matching-file
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        other    (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        output   (sp/chan :buf (sp/dropping-buffer 64))
        relay    (sp/chan :buf (sp/dropping-buffer 64))
        ws-state (atom {::ws/file-subscription
                        {:file-id (:id file)
                         :channel relay
                         :topic (:id file)}})
        wsp      (assoc (make-wsp (:id profile) ws-state output)
                        ::ws/state ws-state)]

    (t/testing "closing a file the connection is not subscribed to does nothing"
      (with-redefs [mbus/pub!  (fn [& _] (throw ::unexpected-publish))
                    mbus/purge! (fn [& _] (throw ::unexpected-purge))]
        (t/is (nil? (ws/close-file-subscription th/*system* wsp (:id other))))
        (t/is (some? (::ws/file-subscription @ws-state)))))

    (t/testing "closing the subscribed file purges the bus"
      (let [purged (atom [])]
        (with-redefs [mbus/purge! (fn [_ chans] (swap! purged conj chans))]
          (ws/close-file-subscription th/*system* wsp (:id file))
          (t/is (= 1 (count @purged))))))

    (t/testing "the relay channel is closed so the go-loop stops"
      (t/is (nil? (sp/poll! relay)))
      (t/is (true? (sp/closed? relay))))

    (t/testing "the subscription is forgotten, so closing again is a no-op"
      (t/is (nil? (::ws/file-subscription @ws-state)))
      (with-redefs [mbus/pub! (fn [& _] (throw ::unexpected-publish))]
        (t/is (nil? (ws/close-file-subscription th/*system* wsp (:id file))))))))

(t/deftest unsubscribing-a-file-sends-no-reply
  ;; The io loop sends any map a handler returns, and the connection
  ;; state holds channels that cannot be encoded, so an answer here
  ;; would end the socket on every file switch.
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        output   (sp/chan :buf (sp/dropping-buffer 64))
        ws-state (atom {::ws/profile-subscription {:channel (sp/chan)}
                        ::ws/file-subscription
                        {:file-id (:id file)
                         :channel (sp/chan :buf (sp/dropping-buffer 64))
                         :topic (:id file)}})
        wsp      (assoc (make-wsp (:id profile) ws-state output)
                        ::ws/state ws-state)]
    (t/is (nil? ((get-method ws/handle-message :unsubscribe-file)
                 th/*system* wsp {:file-id (:id file)})))
    (t/is (nil? (::ws/file-subscription @ws-state)))))

(t/deftest revoked-member-stops-receiving-file-changes
  (let [owner   (th/create-profile* 1 {:is-active true})
        editor  (th/create-profile* 2 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})

    (let [project (th/create-project* 1 {:profile-id (:id editor)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id editor)
                                      :project-id (:id project)})
          file-id (:id file)
          publish (publisher!)
          change  {:type :file-change
                   :file-id file-id
                   :revn 1
                   :changes [{:type :mod-page :id (uuid/next) :name "Page"}]}]

      (let [conn (-> (open-registered-connection (:id editor))
                     (subscribe :subscribe-file {:file-id file-id}))
            out (:output conn)]

        (t/testing "member receives file changes before revocation"
          (t/is (some? (poll-published! out #(publish file-id change)
                                        :file-change revocation-timeout-ms))))

        (t/testing "owner removes the member from the team"
          (let [result (th/command! {::th/type :delete-team-member
                                     ::rpc/profile-id (:id owner)
                                     :team-id (:id team)
                                     :member-id (:id editor)})]
            (t/is (th/success? result))))

        (t/testing "the mutation alone drops the subscription"
          (t/is (wait-until #(nil? (subscribed-file conn)) 3000)))

        (t/testing "revoked member stops receiving file changes"
          (publish file-id (assoc change :revn 2))
          (t/is (nil? (poll-msg! out :file-change
                                 revocation-timeout-ms))))))))
(t/deftest revoked-member-stops-receiving-library-revisions
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})

    (let [team-id (:id team)
          publish (publisher!)
          change  {:type :library-revision
                   :file-id (uuid/next)
                   :revn 1 :vern 0}]

      (let [conn (-> (open-registered-connection (:id editor))
                     (subscribe :subscribe-team {:team-id team-id}))
            out (:output conn)]

        (t/testing "member receives revision notices before revocation"
          (t/is (some? (poll-published! out #(publish team-id change)
                                        :library-revision revocation-timeout-ms))))

        (t/testing "member leaves the team"
          (let [result (th/command! {::th/type :leave-team
                                     ::rpc/profile-id (:id editor)
                                     :id team-id})]
            (t/is (th/success? result))))

        (t/testing "leaving drops the team subscription"
          (t/is (wait-until #(nil? (subscribed-team conn)) 3000)))

        (t/testing "revoked member stops receiving revision notices"
          (publish team-id (assoc change :revn 2))
          (t/is (nil? (poll-msg! out :library-revision
                                 revocation-timeout-ms))))))))
(t/deftest role-downgrade-keeps-revocation-irrelevant
  "A role change that does not remove read access must not be treated as
  a revocation: `:viewer` can still read, so the subscription stays."
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})

    (let [project (th/create-project* 1 {:profile-id (:id editor)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id editor)
                                      :project-id (:id project)})
          file-id (:id file)
          publish (publisher!)
          change  {:type :file-change :file-id file-id :revn 1 :changes []}
          out     (open-subscription! :subscribe-file (:id editor)
                                      {:file-id file-id})]

      (t/testing "editor is downgraded to viewer"
        (let [result (th/command! {::th/type :update-team-member-role
                                   ::rpc/profile-id (:id owner)
                                   :team-id (:id team)
                                   :member-id (:id editor)
                                   :role :viewer})]
          (t/is (th/success? result))))

      (t/testing "viewer keeps receiving file changes"
        (t/is (some? (poll-published! out #(publish file-id change)
                                      :file-change revocation-timeout-ms)))))))

;; --- REVOCATION WATCHER
;;
;; The registry is local to a backend instance while the message bus is
;; shared, so a revocation travels over the bus and each instance
;; re-verifies the connections it owns.

(defn- editor-in-team!
  "Builds an owner, an editor with read access to `team`, and a project
  and file inside it."
  [owner-i editor-i]
  (let [owner  (th/create-profile* owner-i {:is-active true})
        editor (th/create-profile* editor-i {:is-active true})
        team   (th/create-team* owner-i {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (let [project (th/create-project* owner-i {:profile-id (:id editor)
                                               :team-id (:id team)})
          file    (th/create-file* owner-i {:profile-id (:id editor)
                                            :project-id (:id project)})]
      {:owner owner :editor editor :team team :file file})))

(defn- delete-team-membership!
  "Takes `profile-id` out of `team-id` the way an external change would:
  a direct row delete. Fires no command and publishes no announcement,
  so no `db/after-commit` hook can race the test."
  [team-id profile-id]
  (db/exec! th/*system*
            ["delete from team_profile_rel where team_id = ? and profile_id = ?"
             team-id profile-id]))

;; --- FILE SUBSCRIPTION CONFIRMATION

(defn- with-held-redis-subscribe
  "Pauses the first Redis SUBSCRIBE for `file-id`, leaving the real bus,
  Redis, and every other topic untouched."
  [file-id f]
  (let [subscribe rds/subscribe
        entered   (promise)
        release   (promise)]
    (with-redefs [rds/subscribe
                  (fn [conn [topic :as topics]]
                    (when (and (str/ends-with? topic (str "." file-id))
                               (deliver entered true))
                      (when-not (= true (deref release 5000 nil))
                        (throw (ex-info "Timed out waiting to release Redis SUBSCRIBE" {}))))
                    (subscribe conn topics))]
      (try
        (f entered release)
        (finally
          (deliver release true))))))

(t/deftest file-subscription-ready-follows-redis-confirmation
  (let [profile         (th/create-profile* 1 {:is-active true})
        profile-id      (:id profile)
        file            (th/create-file* 1 {:profile-id profile-id :project-id (:default-project-id profile)})
        file-id         (:id file)
        page-id         (first (get-in file [:data :pages]))
        fixture         {:file file :profile profile}
        conn            (open-registered-connection profile-id)
        output          (:output conn)
        subscription-id (uuid/next)
        remote-session  (uuid/next)]
    (try
      (with-held-redis-subscribe
        file-id
        (fn [entered release]
          (let [pending (future
                          (subscribe conn :subscribe-file {:file-id file-id
                                                           :subscription-id subscription-id}))]
            (t/is (true? (deref entered 2000 nil)))
            (t/is (= conn (deref pending 10000 ::timeout))
                  "The websocket handler does not wait for Redis")
            (t/is (nil? (poll-msg! output :file-subscription-ready revocation-timeout-ms)))
            (t/is (th/success? (save-v2 fixture (get-in conn [:wsp ::ws/session-id]) 0
                                        [{:type :mod-page :id page-id :name "Before Redis"}])))
            (deliver release true)
            (t/is (= {:type :file-subscription-ready :topic file-id :subscription-id subscription-id}
                     (poll-msg! output :file-subscription-ready 2000)))
            (let [stored (bfc/get-file th/*system* file-id :realize? true)]
              (t/is (= 1 (:revn stored)))
              (t/is (= "Before Redis" (get-in stored [:data :pages-index page-id :name]))))
            (let [changes [{:type :mod-page :id page-id :name "After ready"}]
                  out     (save-v2 fixture remote-session 1 changes)]
              (t/is (th/success? out))
              (t/is (= {:topic file-id :revn 2 :changes (get-written-redo file-id out)}
                       (select-keys (poll-msg! output :file-change 2000) [:topic :revn :changes])))))))
      (finally
        (close-save-subscriptions conn)))))

(t/deftest confirmed-file-subscription-announces-the-page-and-edit-permission-after-the-redis-ack
  (let [profile         (th/create-profile* 1 {:is-active true})
        file            (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)})
        file-id         (:id file)
        page-id         (first (get-in file [:data :pages]))
        conn            (open-registered-connection (:id profile))
        subscription-id (uuid/next)
        published       (atom [])
        pub             mbus/pub!]
    (try
      (with-held-redis-subscribe
        file-id
        (fn [entered release]
          (with-redefs [mbus/pub! (fn [bus & {:keys [topic message]}]
                                    (when (and (= file-id topic)
                                               (contains? #{:presence :join-file} (:type message)))
                                      (swap! published conj message))
                                    (pub bus :topic topic :message message))]
            (subscribe conn :subscribe-file {:file-id file-id :subscription-id subscription-id})
            (t/is (true? (deref entered 2000 nil)))
            (subscribe conn :presence-update {:file-id file-id :page-id page-id})
            (t/is (empty? @published))
            (deliver release true)
            (t/is (= subscription-id
                     (:subscription-id (poll-msg! (:output conn) :file-subscription-ready 2000))))
            (t/is (= [{:type :join-file :can-edit true :page-id page-id}]
                     (mapv #(select-keys % [:type :can-edit :page-id]) @published))))))
      (finally
        (close-save-subscriptions conn)))))

(t/deftest failed-redis-subscription-is-not-ready-and-a-new-attempt-can-recover
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (:id (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)}))
        conn    (open-registered-connection (:id profile))
        peer    (open-registered-connection (:id profile))
        failed  (promise)
        real    rds/subscribe]
    (try
      (with-redefs [rds/subscribe (fn [conn [topic :as topics]]
                                    (if (and (str/ends-with? topic (str "." file-id))
                                             (deliver failed true))
                                      (throw (ex-info "Redis SUBSCRIBE failed" {}))
                                      (real conn topics)))]
        (subscribe conn :subscribe-file {:file-id file-id :subscription-id (uuid/next)})
        (t/is (true? (deref failed 2000 nil)))
        (t/is (nil? (poll-msg! (:output conn) :file-subscription-ready revocation-timeout-ms)))
        (let [new-id (uuid/next)]
          (subscribe peer :subscribe-file {:file-id file-id :subscription-id new-id})
          (t/is (= {:type :file-subscription-ready :topic file-id :subscription-id new-id}
                   (poll-msg! (:output peer) :file-subscription-ready 2000)))
          ((publisher!) file-id {:type :file-change :revn 1})
          (t/is (= 1 (:revn (poll-msg! (:output peer) :file-change 2000))))
          (t/is (nil? (poll-msg! (:output conn) :file-subscription-ready revocation-timeout-ms)))))
      (finally
        (close-save-subscriptions conn)
        (close-save-subscriptions peer)))))

(t/deftest replacing-a-pending-subscription-to-the-same-file-only-confirms-the-new-request
  (let [profile  (th/create-profile* 1 {:is-active true})
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)}))
        conn     (open-registered-connection (:id profile))
        entered  (promise)
        release  (promise)
        new-id   (uuid/next)
        readable files/has-read-permissions?]
    (try
      (with-redefs [files/has-read-permissions?
                    (fn [cfg profile-id candidate-id]
                      (let [allowed (readable cfg profile-id candidate-id)]
                        (when (and (= file-id candidate-id) (deliver entered true))
                          (deref release 5000 nil))
                        allowed))]
        (subscribe conn :subscribe-file {:file-id file-id :subscription-id (uuid/next)})
        (t/is (true? (deref entered 2000 nil)) "The older request is waiting after the Redis ack")
        (subscribe conn :subscribe-file {:file-id file-id :subscription-id new-id})
        (t/is (= {:type :file-subscription-ready :topic file-id :subscription-id new-id}
                 (poll-msg! (:output conn) :file-subscription-ready 2000)))
        (deliver release true)
        (t/is (nil? (poll-msg! (:output conn) :file-subscription-ready revocation-timeout-ms))))
      (finally
        (deliver release true)
        (close-save-subscriptions conn)))))

(t/deftest file-subscription-ready-requires-fresh-read-permission
  (let [{:keys [editor team file]} (editor-in-team! 1 2)
        profile-id (:id editor)
        file-id    (:id file)
        conn       (open-registered-connection profile-id)]
    (try
      (with-held-redis-subscribe
        file-id
        (fn [entered release]
          (subscribe conn :subscribe-file {:file-id file-id :subscription-id (uuid/next)})
          (t/is (true? (deref entered 2000 nil)))
          (delete-team-membership! (:id team) profile-id)
          (deliver release true)
          (t/is (wait-until #(nil? (subscribed-file conn)) 2000))
          (t/is (nil? (poll-msg! (:output conn) :file-subscription-ready revocation-timeout-ms)))))
      (finally
        (close-save-subscriptions conn)))))

(t/deftest a-permission-lookup-error-does-not-confirm-a-file-subscription
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (:id (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)}))
        conn    (open-registered-connection (:id profile))]
    (try
      (with-held-redis-subscribe
        file-id
        (fn [entered release]
          (subscribe conn :subscribe-file {:file-id file-id :subscription-id (uuid/next)})
          (t/is (true? (deref entered 2000 nil)))
          (with-redefs [files/has-read-permissions? (fn [& _]
                                                      (throw (ex-info "Read permission lookup failed" {})))]
            (deliver release true)
            (t/is (wait-until #(nil? (subscribed-file conn)) 2000))
            (t/is (nil? (poll-msg! (:output conn) :file-subscription-ready revocation-timeout-ms))))))
      (finally
        (close-save-subscriptions conn)))))

(t/deftest closing-a-socket-while-redis-is-pending-does-not-announce-ready
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (:id (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)}))
        conn    (open-registered-connection (:id profile))
        peer    (open-registered-connection (:id profile))]
    (try
      (with-held-redis-subscribe
        file-id
        (fn [entered release]
          (subscribe conn :subscribe-file {:file-id file-id :subscription-id (uuid/next)})
          (t/is (true? (deref entered 2000 nil)))
          (ws/handle-message th/*system* (:wsp conn) {:type :close})
          (subscribe peer :subscribe-file {:file-id file-id :subscription-id (uuid/next)})
          (deliver release true)
          (t/is (some? (poll-msg! (:output peer) :file-subscription-ready 2000)))
          (t/is (nil? (poll-msg! (:output conn) :file-subscription-ready revocation-timeout-ms)))))
      (finally
        (close-save-subscriptions conn)
        (close-save-subscriptions peer)))))

(t/deftest file-subscription-confirmation-requires-a-uuid
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (:id (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)}))
        conn    (open-registered-connection (:id profile))]
    (try
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"subscription-id must be a UUID"
                              (subscribe conn :subscribe-file {:file-id file-id
                                                               :subscription-id "not-a-uuid"})))
      (t/is (nil? (subscribed-file conn)))
      (finally
        (close-save-subscriptions conn)))))

(t/deftest failed-legacy-redis-subscription-is-not-proof-for-an-opt-in
  (let [profile         (th/create-profile* 1 {:is-active true})
        profile-id      (:id profile)
        file-id         (:id (th/create-file* 1 {:id (uuid/next)
                                                 :profile-id profile-id
                                                 :project-id (:default-project-id profile)}))
        legacy          (open-registered-connection profile-id)
        confirmed       (open-registered-connection profile-id)
        subscription-id (uuid/next)
        redis-subscribe rds/subscribe
        failed          (promise)]
    (try
      (with-redefs [rds/subscribe (fn [conn [topic :as topics]]
                                    (if (and (str/ends-with? topic (str "." file-id))
                                             (deliver failed true))
                                      (throw (ex-info "Legacy Redis SUBSCRIBE failed" {}))
                                      (redis-subscribe conn topics)))]
        (subscribe legacy :subscribe-file {:file-id file-id})
        (t/is (true? (deref failed 2000 nil)))
        ;; The legacy path keeps its local entry even though SUBSCRIBE failed.
        ;; An opt-in request cannot use that entry as proof.
        (subscribe confirmed :subscribe-file {:file-id file-id :subscription-id subscription-id})
        (t/is (= {:type :file-subscription-ready :topic file-id :subscription-id subscription-id}
                 (poll-msg! (:output confirmed) :file-subscription-ready 2000)))
        (t/is (nil? (poll-msg! (:output legacy) :file-subscription-ready revocation-timeout-ms)))
        ((publisher!) file-id {:type :file-change :revn 1})
        (t/is (= 1 (:revn (poll-msg! (:output legacy) :file-change 2000))))
        (t/is (= 1 (:revn (poll-msg! (:output confirmed) :file-change 2000)))))
      (finally
        (close-save-subscriptions legacy)
        (close-save-subscriptions confirmed)))))

(t/deftest revocation-closes-subscriptions-that-are-no-longer-authorized
  (let [{:keys [editor team file]} (editor-in-team! 1 2)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)})
                   (subscribe :subscribe-team {:team-id (:id team)}))]

      (t/testing "both subscriptions are open before the revocation"
        (t/is (= (:id file) (subscribed-file conn)))
        (t/is (= (:id team) (subscribed-team conn))))

      ;; A direct row delete fires no command and publishes no
      ;; announcement, so the explicit revalidation below is the only
      ;; thing that can close these subscriptions and the count is
      ;; deterministic. A command would announce, and the live watcher
      ;; could close them before the count is taken.
      (t/testing "the member is removed straight over SQL, so nothing announces it"
        (delete-team-membership! (:id team) (:id editor))
        (t/is (= (:id file) (subscribed-file conn)))
        (t/is (= (:id team) (subscribed-team conn))))

      (t/testing "revalidation closes the file and the team subscription"
        (t/is (= 2 (ws/revalidate-profile-subscriptions
                    th/*system* (:id editor)))))

      (t/testing "nothing is left subscribed to relay content"
        (t/is (nil? (subscribed-file conn)))
        (t/is (nil? (subscribed-team conn))))

      (t/testing "revalidating again is a no-op"
        (t/is (zero? (ws/revalidate-profile-subscriptions
                      th/*system* (:id editor))))))))

(t/deftest revocation-keeps-subscriptions-that-are-still-authorized
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)})
                   (subscribe :subscribe-team {:team-id (:id team)}))]

      (t/testing "the editor is downgraded to viewer, which can still read"
        (let [result (th/command! {::th/type :update-team-member-role
                                   ::rpc/profile-id (:id owner)
                                   :team-id (:id team)
                                   :member-id (:id editor)
                                   :role :viewer})]
          (t/is (th/success? result))))

      (t/testing "revalidation closes nothing"
        (t/is (zero? (ws/revalidate-profile-subscriptions
                      th/*system* (:id editor)))))

      (t/testing "both subscriptions survive"
        (t/is (= (:id file) (subscribed-file conn)))
        (t/is (= (:id team) (subscribed-team conn)))))))

(t/deftest revocation-leaves-other-profiles-alone
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)
        other-owner  (th/create-profile* 3 {:is-active true})
        other-editor (th/create-profile* 4 {:is-active true})
        other-team   (th/create-team* 3 {:profile-id (:id other-owner)})]
    (th/create-team-role* {:team-id (:id other-team)
                           :profile-id (:id other-editor)
                           :role :editor})
    (let [other-file (th/create-file* 3 {:profile-id (:id other-editor)
                                         :project-id (:default-project-id
                                                      other-editor)})]

      (let [conn (-> (open-registered-connection (:id editor))
                     (subscribe :subscribe-file {:file-id (:id file)}))
            bystander (-> (open-registered-connection (:id other-editor))
                          (subscribe :subscribe-file {:file-id (:id other-file)}))]

        (th/command! {::th/type :delete-team-member
                      ::rpc/profile-id (:id owner)
                      :team-id (:id team)
                      :member-id (:id editor)})

        (ws/revalidate-profile-subscriptions th/*system* (:id editor))

        (t/testing "the revoked member's subscription is closed"
          (t/is (nil? (subscribed-file conn))))

        (t/testing "a member of another team keeps their subscription"
          (t/is (= (:id other-file) (subscribed-file bystander))))

        (t/testing "revalidating a profile with no connections is safe"
          (t/is (zero? (ws/revalidate-profile-subscriptions
                        th/*system* (uuid/next)))))))))

(t/deftest watcher-consumes-revocation-events-from-the-bus
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)}))]

      ;; Access is taken away the way an external change would take
      ;; it: a direct row delete fires no command and publishes no
      ;; announcement, so the "still subscribed" check cannot race an
      ;; after-commit hook, and the command's own announcement cannot
      ;; mask a broken watcher.
      (delete-team-membership! (:id team) (:id editor))

      (t/testing "the event is not applied until it is announced"
        (t/is (= (:id file) (subscribed-file conn))))

      (ntf/notify-permissions-changed th/*system* (:id editor))

      (t/testing "the watcher closes the subscription off the bus"
        (t/is (wait-until #(nil? (subscribed-file conn)) 3000))))))

(t/deftest internal-revocation-events-are-not-delivered-to-clients
  (let [profile (th/create-profile* 1 {:is-active true})
        id      (uuid/next)
        output  (sp/chan :buf (sp/dropping-buffer 64))
        wsp     (assoc (make-wsp (:id profile) (atom {}) output)
                       ::ws/id id)]

    (ws/register-connection id wsp)
    ((get-method ws/handle-message :open) th/*system* wsp nil)

    (t/testing "the client does receive its own profile traffic"
      (t/is (some? (poll-published!
                    output
                    #(mbus/pub! (::mbus/msgbus th/*system*)
                                :topic (:id profile)
                                :message {:type :notification :text "hello"})
                    :notification
                    revocation-timeout-ms))))

    (t/testing "an internal revocation event never reaches the client"
      (ntf/notify-permissions-changed th/*system* (:id profile))
      (t/is (nil? (poll-msg! output :profile-permissions-changed
                             revocation-timeout-ms))))))


;; --- MUTATIONS THAT ANNOUNCE THE CHANGE
;;
;; The watcher only helps if the mutations that can revoke access
;; actually announce it. Each of these asserts the announcement reaches
;; the bus, and that a change which does not remove access announces
;; nothing harmful.

(defn- captured-events
  "Runs `f` collecting the revocation events published on the internal
  topic, while letting every other publish reach the real bus untouched."
  [f]
  (let [events (atom [])
        real   mbus/pub!]
    (with-redefs [mbus/pub! (fn [bus & {:keys [topic message] :as opts}]
                              (when (= ntf/internal-revocation-topic topic)
                                (swap! events conj message))
                              (apply real bus (mapcat identity opts)))]
      (f))
    @events))

(defn- event-for
  [events profile-id]
  (first (filter #(= profile-id (:profile-id %)) events)))

(t/deftest root-only-profile-deletion-announces-revalidation
  (let [owner (th/create-profile* 1 {:is-active true})
        visible (atom [])
        events (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
                 (captured-events
                  #(let [publish mbus/pub!]
                     (with-redefs [mbus/pub! (fn [bus & {:keys [message] :as opts}]
                                               (when (= :profile-root-teams-changed (:type message))
                                                 (swap! visible conj
                                                        (some? (:deleted-at
                                                                (th/db-get :profile {:id (:id owner)}
                                                                           {::db/remove-deleted false})))))
                                               (apply publish bus (mapcat identity opts)))]
                       (t/is (th/success? (th/command! {::th/type :delete-profile
                                                        ::rpc/profile-id (:id owner)})))))))]
    (t/is (some #(and (= :profile-root-teams-changed (:type %))
                      (contains? (set (:team-ids %)) (:default-team-id owner)))
                events))
    (t/is (= [true] @visible))))

(defn- mark-root-only-profile
  [profile-id]
  (db/tx-run! th/*system*
              (fn [{:keys [::db/conn]}]
                (db/get* conn :profile {:id profile-id} {::db/for-update true})
                (db/update! conn :profile {:deleted-at (ct/now)} {:id profile-id}))))

(defn- subscription-closed
  [state key]
  (let [closed (promise)]
    (add-watch state key
               (fn [_ _ _ current]
                 (when (and (nil? (::ws/file-subscription current))
                            (nil? (::ws/team-subscription current)))
                   (deliver closed true))))
    closed))

(t/deftest deleting-root-only-profile-announces-to-nonmember-organization-owner
  (let [owner (th/create-profile* 1 {:is-active true})
        visitor (th/create-profile* 2 {:is-active true})
        team-id (:default-team-id owner)
        file (th/create-file* 1 {:profile-id (:id owner)
                                 :project-id (:default-project-id owner)})]
    (with-redefs [nitrate/organization-owner-of-team? (fn [_ pid tid]
                                                        (and (= pid (:id visitor))
                                                             (= tid team-id)))]
      (let [conn (-> (open-registered-connection (:id visitor))
                     (subscribe :subscribe-file {:file-id (:id file)})
                     (subscribe :subscribe-team {:team-id team-id}))
            closed (subscription-closed (:state conn) ::producer-closed)
            channel (with-redefs [mbus/sub! (fn [& _])]
                      (#'ws/watch-revocations th/*system*))
            publish mbus/pub!]
        (try
          (with-redefs [cf/flags (conj cf/flags :root-only-deletion)
                        mbus/pub! (fn [bus & {:keys [topic message] :as opts}]
                                    (if (and (= topic ntf/internal-revocation-topic)
                                             (= :profile-root-teams-changed (:type message)))
                                      (sp/put! channel message)
                                      (apply publish bus (mapcat identity opts))))]
            (t/is (th/success? (th/command! {::th/type :delete-profile
                                             ::rpc/profile-id (:id owner)})))
            (t/is (= true (deref closed 3000 false)))
            (t/is (nil? (subscribed-file conn)))
            (t/is (nil? (subscribed-team conn))))
          (finally (sp/close! channel)))))))

(t/deftest profile-root-event-closes-nonmember-organization-owner-subscriptions
  (let [owner (th/create-profile* 1 {:is-active true})
        visitor (th/create-profile* 2 {:is-active true})
        other (th/create-profile* 3 {:is-active true})
        file (th/create-file* 1 {:profile-id (:id owner)
                                 :project-id (:default-project-id owner)})
        other-file (th/create-file* 2 {:profile-id (:id other)
                                       :project-id (:default-project-id other)})
        team-id (:default-team-id owner)]
    (with-redefs [nitrate/organization-owner-of-team? (fn [_ pid tid]
                                                        (and (= pid (:id visitor))
                                                             (= tid team-id)))]
      (let [conn (-> (open-registered-connection (:id visitor))
                     (subscribe :subscribe-file {:file-id (:id file)})
                     (subscribe :subscribe-team {:team-id team-id}))
            unrelated (-> (open-registered-connection (:id other))
                          (subscribe :subscribe-file {:file-id (:id other-file)})
                          (subscribe :subscribe-team {:team-id (:default-team-id other)}))
            closed (subscription-closed (:state conn) ::closed)
            checked (atom [])
            check-file files/has-read-permissions?
            check-team teams/has-read-permissions?
            channel (with-redefs [mbus/sub! (fn [& _])]
                      (#'ws/watch-revocations th/*system*))]
        (try
          (mark-root-only-profile (:id owner))
          (with-redefs [files/has-read-permissions? (fn [cfg profile-id file-id]
                                                      (swap! checked conj profile-id)
                                                      (check-file cfg profile-id file-id))
                        teams/has-read-permissions? (fn [cfg profile-id team-id]
                                                      (swap! checked conj profile-id)
                                                      (check-team cfg profile-id team-id))]
            (sp/put! channel {:type :profile-root-teams-changed :team-ids [team-id]})
            (t/is (= true (deref closed 3000 false)))
            (t/is (nil? (subscribed-file conn)))
            (t/is (nil? (subscribed-team conn)))
            (t/is (= (:id other-file) (subscribed-file unrelated)))
            (t/is (= (:default-team-id other) (subscribed-team unrelated)))
            (t/is (not (some #{(:id other)} @checked))))
          (finally (sp/close! channel)))))))

(t/deftest profile-root-periodic-revalidation-closes-nonmember-owner
  (let [owner (th/create-profile* 1 {:is-active true})
        visitor (th/create-profile* 2 {:is-active true})
        team-id (:default-team-id owner)
        file (th/create-file* 1 {:profile-id (:id owner)
                                 :project-id (:default-project-id owner)})]
    (with-redefs [nitrate/organization-owner-of-team? (fn [_ pid tid]
                                                        (and (= pid (:id visitor))
                                                             (= tid team-id)))
                  ws/revalidation-interval (constantly (ct/duration {:millis 50}))]
      (let [conn (-> (open-registered-connection (:id visitor))
                     (subscribe :subscribe-file {:file-id (:id file)})
                     (subscribe :subscribe-team {:team-id team-id}))
            closed (subscription-closed (:state conn) ::periodic-closed)]
        (mark-root-only-profile (:id owner))
        (t/is (= true (deref closed 3000 false)))))))

(t/deftest profile-root-event-preserves-shared-team
  (let [owner (th/create-profile* 1 {:is-active true})
        member (th/create-profile* 2 {:is-active true})
        team-id (:default-team-id owner)
        file (th/create-file* 1 {:profile-id (:id owner)
                                 :project-id (:default-project-id owner)})
        _ (th/create-team-role* {:team-id team-id :profile-id (:id member) :role :editor})
        conn (-> (open-registered-connection (:id member))
                 (subscribe :subscribe-file {:file-id (:id file)})
                 (subscribe :subscribe-team {:team-id team-id}))
        channel (with-redefs [mbus/sub! (fn [& _])]
                  (#'ws/watch-revocations th/*system*))
        done (promise)
        revalidate ws/revalidate-profile-subscriptions]
    (mark-root-only-profile (:id owner))
    (try
      (with-redefs [ws/revalidate-profile-subscriptions
                    (fn [cfg profile-id]
                      (let [result (revalidate cfg profile-id)]
                        (deliver done true)
                        result))]
        (sp/put! channel {:type :profile-root-teams-changed :team-ids [team-id]})
        (sp/put! channel {:type :profile-permissions-changed :profile-id (uuid/next)})
        (t/is (= true (deref done 3000 false)))
        (t/is (= (:id file) (subscribed-file conn)))
        (t/is (= team-id (subscribed-team conn))))
      (finally (sp/close! channel)))))

(t/deftest removing-a-member-announces-the-revocation
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (let [events (captured-events
                  #(th/command! {::th/type :delete-team-member
                                 ::rpc/profile-id (:id owner)
                                 :team-id (:id team)
                                 :member-id (:id editor)}))]
      (t/is (= {:type :profile-permissions-changed
                :profile-id (:id editor)}
               (event-for events (:id editor)))))))

(t/deftest a-role-change-announces-and-still-closes-nothing
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (let [project (th/create-project* 1 {:profile-id (:id editor)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id editor)
                                      :project-id (:id project)})
          events  (captured-events
                   #(th/command! {::th/type :update-team-member-role
                                  ::rpc/profile-id (:id owner)
                                  :team-id (:id team)
                                  :member-id (:id editor)
                                  :role :viewer}))]

      (t/testing "the change is announced so subscriptions get re-checked"
        (t/is (some? (event-for events (:id editor)))))

      (t/testing "a viewer can still read, so the subscription survives"
        (let [conn (-> (open-registered-connection (:id editor))
                       (subscribe :subscribe-file {:file-id (:id file)}))]
          (t/is (zero? (ws/revalidate-profile-subscriptions
                        th/*system* (:id editor))))
          (t/is (some? (subscribed-file conn))))))))

(defn- set-team-member-can-edit
  "Changes the edit permission of `profile-id` in `team-id` with a direct
  row update, which announces nothing."
  [team-id profile-id can-edit]
  (db/exec! th/*system*
            ["update team_profile_rel set can_edit = ? where team_id = ? and profile_id = ?"
             can-edit team-id profile-id]))

(defn- create-editor-of-owner-file
  "Builds an owner and a team editor, and a project and file of the
  owner in that team, so the editor edits it only through its team role."
  [owner-i editor-i]
  (let [owner  (th/create-profile* owner-i {:is-active true})
        editor (th/create-profile* editor-i {:is-active true})
        team   (th/create-team* owner-i {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (let [project (th/create-project* owner-i {:profile-id (:id owner)
                                               :team-id (:id team)})
          file    (th/create-file* owner-i {:profile-id (:id owner)
                                            :project-id (:id project)})]
      {:owner owner :editor editor :team team :file file})))

(t/deftest revalidation-announces-a-changed-edit-permission
  (let [{:keys [editor team file]} (create-editor-of-owner-file 1 2)
        file-id   (:id file)
        page-id   (uuid/next)
        published (atom [])
        conn      (-> (open-registered-connection (:id editor))
                      (subscribe :subscribe-file {:file-id file-id}))
        session   (-> conn :wsp ::ws/session-id)]

    (swap! (:state conn) assoc-in [::ws/file-subscription :page-id] page-id)

    ;; Only the messages of this session count: relays left open by other
    ;; tests may publish presence for the same profile and file ids
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                              (when (= session (:session-id message))
                                (swap! published conj message)))]
      (t/testing "nothing is announced while the permission holds"
        (t/is (zero? (ws/revalidate-profile-subscriptions th/*system* (:id editor))))
        (t/is (empty? @published)))

      (t/testing "losing edition updates the subscription and tells the file"
        (set-team-member-can-edit (:id team) (:id editor) false)
        (t/is (zero? (ws/revalidate-profile-subscriptions th/*system* (:id editor))))
        (t/is (= file-id (subscribed-file conn)))
        (t/is (false? (-> @(:state conn) ::ws/file-subscription :can-edit)))
        (t/is (= [{:type :presence
                   :file-id file-id
                   :session-id session
                   :profile-id (:id editor)
                   :can-edit false
                   :page-id page-id}]
                 @published)))

      (t/testing "an unchanged permission is not announced again"
        (reset! published [])
        (ws/revalidate-profile-subscriptions th/*system* (:id editor))
        (t/is (empty? @published)))

      (t/testing "regaining edition is announced too"
        (set-team-member-can-edit (:id team) (:id editor) true)
        (ws/revalidate-profile-subscriptions th/*system* (:id editor))
        (t/is (true? (-> @(:state conn) ::ws/file-subscription :can-edit)))
        (t/is (= [true] (map :can-edit @published)))))

    (some-> @(:state conn) ::ws/file-subscription :channel sp/close!)))

(t/deftest demoting-an-editor-tells-the-other-sessions-of-the-file
  (let [{:keys [owner editor team file]} (create-editor-of-owner-file 1 2)
        file-id  (:id file)
        received (atom [])
        editor-c (-> (open-registered-connection (:id editor))
                     (subscribe :subscribe-file {:file-id file-id}))
        session  (-> editor-c :wsp ::ws/session-id)
        owner-c  (-> (open-registered-connection (:id owner))
                     (subscribe :subscribe-file {:file-id file-id}))
        demoted? (fn []
                   (some #(and (= :presence (:type %))
                               (= session (:session-id %))
                               (false? (:can-edit %)))
                         @received))]

    (sp/go-loop []
      (when-let [msg (sp/take! (:output owner-c))]
        (swap! received conj msg)
        (recur)))

    (t/testing "the editor is downgraded to viewer through the RPC"
      (t/is (th/success? (th/command! {::th/type :update-team-member-role
                                       ::rpc/profile-id (:id owner)
                                       :team-id (:id team)
                                       :member-id (:id editor)
                                       :role :viewer}))))

    (t/testing "the demoted session keeps its subscription without edition"
      (t/is (wait-until #(false? (-> @(:state editor-c) ::ws/file-subscription :can-edit))
                        3000))
      (t/is (= file-id (subscribed-file editor-c))))

    (t/testing "the other session hears that the demoted one cannot edit"
      (t/is (wait-until demoted? 3000)))

    (doseq [conn [editor-c owner-c]]
      (some-> @(:state conn) ::ws/file-subscription :channel sp/close!))
    (sp/close! (:output owner-c))))

(t/deftest deleting-a-file-announces-to-the-whole-team
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (let [project (th/create-project* 1 {:profile-id (:id editor)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id editor)
                                      :project-id (:id project)})
          events  (captured-events
                   #(th/command! {::th/type :delete-file
                                  ::rpc/profile-id (:id owner)
                                  :id (:id file)}))]

      ;; One event per team: the watcher resolves the members itself, so
      ;; a large team cannot overflow the bounded publish buffers.
      (t/is (= [{:type :team-permissions-changed
                 :team-id (:id team)}]
               events)))))

(t/deftest deleting-a-team-announces-once
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (let [events (captured-events
                  #(th/command! {::th/type :delete-team
                                 ::rpc/profile-id (:id owner)
                                 :id (:id team)}))]
      (t/is (= [{:type :team-permissions-changed
                 :team-id (:id team)}]
               events)))))

(t/deftest team-event-closes-every-member-subscription
  (let [{:keys [editor team file]} (editor-in-team! 1 2)
        other (th/create-profile* 3 {:is-active true})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id other)
                           :role :editor})
    (let [other-project (th/create-project* 3 {:profile-id (:id other)
                                               :team-id (:id team)})
          other-file    (th/create-file* 3 {:profile-id (:id other)
                                            :project-id (:id other-project)})]
      (let [conn (-> (open-registered-connection (:id editor))
                     (subscribe :subscribe-file {:file-id (:id file)}))
            conn2 (-> (open-registered-connection (:id other))
                      (subscribe :subscribe-file {:file-id (:id other-file)}))]

        ;; Same shape as the watcher test above: a direct soft-delete
        ;; publishes nothing, so this test owns the fan-out of one event
        ;; and the announcement of `delete-team` is left to
        ;; `deleting-a-team-announces-once`. A second notify here would
        ;; make the test pass even if that announcement disappeared.
        (db/update! th/*system* :team {:deleted-at (ct/now)} {:id (:id team)})

        (t/testing "nothing closes until the event arrives"
          (t/is (some? (subscribed-file conn)))
          (t/is (some? (subscribed-file conn2))))

        (t/testing "one team event reaches the watcher off the bus"
          (ntf/notify-team-permissions-changed th/*system* (:id team))
          (t/is (wait-until #(nil? (subscribed-file conn)) 3000))
          (t/is (wait-until #(nil? (subscribed-file conn2)) 3000)))))))

(t/deftest rolled-back-revocation-announces-nothing
  (let [editor (th/create-profile* 2 {:is-active true})
        events (captured-events
                #(try
                   (db/tx-run! th/*system*
                               (fn [_cfg]
                                 (ntf/notify-permissions-changed th/*system* (:id editor))
                                 (throw (ex-info "boom" {}))))
                   (catch clojure.lang.ExceptionInfo _)))]
    (t/is (empty? events))))

(t/deftest leaving-a-team-announces-and-tells-only-the-leaver
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        other  (th/create-profile* 3 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id other)
                           :role :editor})
    (let [published (atom [])
          real      mbus/pub!]
      (with-redefs [mbus/pub! (fn [bus & args]
                                (let [opts (apply hash-map args)]
                                  (swap! published conj opts))
                                (apply real bus args))]
        (th/command! {::th/type :leave-team
                      ::rpc/profile-id (:id editor)
                      :id (:id team)}))

      (t/testing "the leaver is told they were removed, so the client leaves"
        (let [msg (->> @published
                       (filter #(= (:id editor) (:topic %)))
                       (map :message)
                       first)]
          (t/is (= :team-membership-change (:type msg)))
          (t/is (= :removed (:change msg)))
          (t/is (= (:id team) (:team-id msg)))))

      (t/testing "no other member is told they were removed"
        (t/is (empty? (filter #(= (:id other) (:topic %)) @published)))))))

(t/deftest deleting-a-share-link-announces-nothing
  ;; A share-link visitor never passes the websocket subscribe check:
  ;; `check-read-permissions!` is called without a share-id, and that
  ;; arity only considers team membership. There is no subscription to
  ;; revoke, so announcing would be noise.
  (let [owner (th/create-profile* 1 {:is-active true})
        file  (th/create-file* 1 {:profile-id (:id owner)
                                  :project-id (:default-project-id owner)})]
    (th/command! {::th/type :create-share-link
                  ::rpc/profile-id (:id owner)
                  :file-id (:id file)
                  :who-comment "none"
                  :who-inspect "none"
                  :pages #{}})
    (let [link-id (:id (db/exec-one! th/*system*
                                     ["select id from share_link where file_id = ?"
                                      (:id file)]))
          events  (captured-events
                   #(th/command! {::th/type :delete-share-link
                                  ::rpc/profile-id (:id owner)
                                  :id link-id}))]
      (t/is (some? link-id))
      (t/is (empty? events)))))

;; --- PERIODIC REVALIDATION
;;
;; The announcement path is the primary mechanism. This interval is the
;; safety net for access changes that fire no command here, such as
;; Nitrate transferring the ownership of an organization, or rows
;; deleted straight over SQL.

(t/deftest revalidation-interval-defaults-to-five-minutes
  (t/is (= (ct/duration {:minutes 5}) ws/default-revalidation-interval))
  (t/is (= (ct/duration {:minutes 5}) (ws/revalidation-interval))))

(t/deftest revalidation-is-configurable
  (with-redefs [cf/get (fn [k default] (if (= :subscription-revalidation-interval k)
                                         (ct/duration {:seconds 30})
                                         default))]
    (t/is (= (ct/duration {:seconds 30}) (ws/revalidation-interval)))))

(t/deftest interval-recheck-drops-a-subscription-without-any-announcement
  (let [{:keys [editor team file]} (editor-in-team! 1 2)]

    (with-redefs [cf/get (fn [k default]
                           (if (= :subscription-revalidation-interval k)
                             (ct/duration {:millis 150})
                             default))]
      (let [conn (-> (open-registered-connection (:id editor))
                     (subscribe :subscribe-file {:file-id (:id file)}))
            out (:output conn)]

        (t/testing "the subscription is live at first"
          (t/is (some? (subscribed-file conn))))

        ;; Access is taken away the way an external change would take
        ;; it: a direct row delete fires no command and publishes no
        ;; announcement, so the interval is the only thing that can
        ;; close the subscription.
        (delete-team-membership! (:id team) (:id editor))

        (t/testing "the interval re-check drops it anyway"
          (t/is (wait-until #(nil? (subscribed-file conn)) 3000)))

        (t/testing "and nothing reaches the client afterwards"
          (mbus/pub! (::mbus/msgbus th/*system*)
                     :topic (:id file)
                     :message {:type :file-change :file-id (:id file) :revn 9})
          (t/is (nil? (poll-msg! out :file-change
                                 revocation-timeout-ms))))))))

(t/deftest interval-recheck-keeps-a-subscription-that-still-holds
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)]

    (with-redefs [cf/get (fn [k default]
                           (if (= :subscription-revalidation-interval k)
                             (ct/duration {:millis 150})
                             default))]
      (let [conn (-> (open-registered-connection (:id editor))
                     (subscribe :subscribe-file {:file-id (:id file)}))
            out (:output conn)]

        (t/testing "a downgrade to viewer still allows reading"
          (t/is (th/success? (th/command! {::th/type :update-team-member-role
                                           ::rpc/profile-id (:id owner)
                                           :team-id (:id team)
                                           :member-id (:id editor)
                                           :role :viewer}))))

        ;; Wait for at least two interval ticks, so a re-check that
        ;; wrongly closed the subscription would have run.
        (Thread/sleep 500)

        (t/testing "the subscription survives the interval"
          (t/is (some? (subscribed-file conn))))

        (t/testing "and traffic still flows"
          (t/is (some? (poll-published!
                        out
                        #(mbus/pub! (::mbus/msgbus th/*system*)
                                    :topic (:id file)
                                    :message {:type :file-change
                                              :file-id (:id file)
                                              :revn 3})
                        :file-change
                        revocation-timeout-ms))))))))

(t/deftest interval-recheck-covers-the-team-subscription-too
  (let [{:keys [editor team]} (editor-in-team! 1 2)]

    (with-redefs [cf/get (fn [k default]
                           (if (= :subscription-revalidation-interval k)
                             (ct/duration {:millis 150})
                             default))]
      (let [conn (-> (open-registered-connection (:id editor))
                     (subscribe :subscribe-team {:team-id (:id team)}))]

        (t/is (some? (subscribed-team conn)))

        ;; Same external-change shape as above: no command, no
        ;; announcement, only the interval.
        (delete-team-membership! (:id team) (:id editor))

        (t/testing "the team subscription is dropped by the interval"
          (t/is (wait-until #(nil? (subscribed-team conn)) 3000)))))))

(t/deftest a-false-check-closes-the-subscription
  (let [{:keys [editor file]} (editor-in-team! 1 2)]

    (with-redefs [cf/get (fn [k default]
                           (if (= :subscription-revalidation-interval k)
                             (ct/duration {:millis 150})
                             default))]
      (let [conn (-> (open-registered-connection (:id editor))
                     (subscribe :subscribe-file {:file-id (:id file)}))]

        (with-redefs [files/has-read-permissions? (fn [& _] false)]
          (t/testing "a check that returns false closes it"
            (t/is (wait-until #(nil? (subscribed-file conn)) 3000))))))))

(t/deftest resubscribe-stops-previous-revalidation
  (let [profile (th/create-profile* 1 {:is-active true})
        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]

    (with-redefs [cf/get (fn [k default]
                           (if (= :subscription-revalidation-interval k)
                             (ct/duration {:millis 150})
                             default))]
      (let [counts (atom {})
            real   files/has-read-permissions?]
        (with-redefs [files/has-read-permissions?
                      (fn [cfg pid fid]
                        (swap! counts update fid (fnil inc 0))
                        (real cfg pid fid))]
          (let [conn (-> (open-registered-connection (:id profile))
                         (subscribe :subscribe-file {:file-id (:id file1)}))]

            (t/testing "the first subscription is re-checked on the interval"
              (t/is (wait-until #(pos? (get @counts (:id file1) 0)) 3000)))

            (t/testing "resubscribing moves the relay to the new file"
              (subscribe conn :subscribe-file {:file-id (:id file2)})
              (t/is (wait-until #(>= (get @counts (:id file2) 0) 2) 3000)))

            (t/testing "the previous subscription stops revalidating"
              (let [old (get @counts (:id file1) 0)]
                (Thread/sleep 400)
                (t/is (= old (get @counts (:id file1) 0)))))))))))

;; --- EFFECT TESTS
;;
;; Announcing is not the same as revoking: these assert the subscription
;; actually drops and the content stops flowing.

(t/deftest deleting-a-file-closes-open-subscriptions
  (let [{:keys [owner editor file]} (editor-in-team! 1 2)
        publish (publisher!)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)}))
          out (:output conn)]

      (th/command! {::th/type :delete-file
                    ::rpc/profile-id (:id owner)
                    :id (:id file)})

      (t/testing "the file subscription drops without any manual publish"
        (t/is (wait-until #(nil? (subscribed-file conn)) 3000)))

      (t/testing "no file content reaches the client afterwards"
        (publish (:id file) {:type :file-change :file-id (:id file) :revn 9})
        (t/is (nil? (poll-msg! out :file-change revocation-timeout-ms)))))))

(t/deftest deleting-a-project-closes-open-subscriptions
  (let [{:keys [owner editor file]} (editor-in-team! 1 2)
        project-id (:project-id file)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)}))
          out (:output conn)]

      (th/command! {::th/type :delete-project
                    ::rpc/profile-id (:id owner)
                    :id project-id})

      (t/testing "the file subscription drops"
        (t/is (wait-until #(nil? (subscribed-file conn)) 3000)))

      (t/testing "no file content reaches the client afterwards"
        (mbus/pub! (::mbus/msgbus th/*system*)
                   :topic (:id file)
                   :message {:type :file-change :file-id (:id file) :revn 9})
        (t/is (nil? (poll-msg! out :file-change revocation-timeout-ms)))))))

(t/deftest deleting-a-team-closes-open-subscriptions
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)})
                   (subscribe :subscribe-team {:team-id (:id team)}))]

      (th/command! {::th/type :delete-team
                    ::rpc/profile-id (:id owner)
                    :id (:id team)})

      (t/testing "both subscriptions drop"
        (t/is (wait-until #(nil? (subscribed-file conn)) 3000))
        (t/is (wait-until #(nil? (subscribed-team conn)) 3000))))))

(t/deftest moving-a-file-closes-source-team-subscriptions
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team-a (th/create-team* 1 {:profile-id (:id owner)})
        team-b (th/create-team* 2 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team-a)
                           :profile-id (:id editor)
                           :role :editor})
    (let [project-a (th/create-project* 1 {:profile-id (:id owner)
                                           :team-id (:id team-a)})
          project-b (th/create-project* 2 {:profile-id (:id owner)
                                           :team-id (:id team-b)})
          file      (th/create-file* 1 {:profile-id (:id editor)
                                        :project-id (:id project-a)})
          conn      (-> (open-registered-connection (:id editor))
                        (subscribe :subscribe-file {:file-id (:id file)}))]

      (th/command! {::th/type :move-files
                    ::rpc/profile-id (:id owner)
                    :ids #{(:id file)}
                    :project-id (:id project-b)})

      (t/testing "a member left behind in the source team loses the subscription"
        (t/is (wait-until #(nil? (subscribed-file conn)) 3000))))))

(t/deftest moving-a-project-closes-source-team-subscriptions
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team-a (th/create-team* 1 {:profile-id (:id owner)})
        team-b (th/create-team* 2 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team-a)
                           :profile-id (:id editor)
                           :role :editor})
    (let [project-a (th/create-project* 1 {:profile-id (:id owner)
                                           :team-id (:id team-a)})
          project-b (th/create-project* 2 {:profile-id (:id owner)
                                           :team-id (:id team-b)})
          file      (th/create-file* 1 {:profile-id (:id editor)
                                        :project-id (:id project-a)})
          conn      (-> (open-registered-connection (:id editor))
                        (subscribe :subscribe-file {:file-id (:id file)})
                        (subscribe :subscribe-team {:team-id (:id team-a)}))]

      (th/command! {::th/type :move-project
                    ::rpc/profile-id (:id owner)
                    :team-id (:id team-b)
                    :project-id (:id project-a)})

      (t/testing "the file subscription drops: the file only lives in team-b now"
        (t/is (wait-until #(nil? (subscribed-file conn)) 3000)))

      (t/testing "the team subscription survives: the editor is still a member of team-a"
        (t/is (= (:id team-a) (subscribed-team conn)))))))

(t/deftest close-team-subscription-is-idempotent
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})
        other   (th/create-team* 2 {:profile-id (:id profile)})
        output  (sp/chan :buf (sp/dropping-buffer 64))
        relay   (sp/chan :buf (sp/dropping-buffer 64))
        ws-state (atom {::ws/team-subscription
                        {:team-id (:id team)
                         :channel relay
                         :topic (:id team)}})
        wsp     (assoc (make-wsp (:id profile) ws-state output)
                       ::ws/state ws-state)]

    (t/testing "closing a team the connection is not subscribed to does nothing"
      (with-redefs [mbus/purge! (fn [& _] (throw ::unexpected-purge))]
        (t/is (nil? (ws/close-team-subscription th/*system* wsp (:id other))))
        (t/is (some? (::ws/team-subscription @ws-state)))))

    (t/testing "closing the subscribed team purges the bus and the relay stops"
      (let [purged (atom [])]
        (with-redefs [mbus/purge! (fn [_ chans] (swap! purged conj chans))]
          (ws/close-team-subscription th/*system* wsp (:id team))
          (t/is (= 1 (count @purged)))))
      (t/is (nil? (sp/poll! relay)))
      (t/is (true? (sp/closed? relay))))

    (t/testing "the subscription is forgotten, so closing again is a no-op"
      (t/is (nil? (::ws/team-subscription @ws-state)))
      (t/is (nil? (ws/close-team-subscription th/*system* wsp (:id team)))))))

(t/deftest losing-a-team-keeps-the-other-file-subscription
  (let [{:keys [owner editor team]} (editor-in-team! 1 2)
        other-team (th/create-team* 3 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id other-team)
                           :profile-id (:id editor)
                           :role :editor})
    (let [other-project (th/create-project* 3 {:profile-id (:id editor)
                                               :team-id (:id other-team)})
          other-file    (th/create-file* 3 {:profile-id (:id editor)
                                            :project-id (:id other-project)})
          conn          (-> (open-registered-connection (:id editor))
                            (subscribe :subscribe-team {:team-id (:id team)})
                            (subscribe :subscribe-file {:file-id (:id other-file)}))]

      (th/command! {::th/type :delete-team-member
                    ::rpc/profile-id (:id owner)
                    :team-id (:id team)
                    :member-id (:id editor)})

      (t/testing "the lost team subscription drops"
        (t/is (wait-until #(nil? (subscribed-team conn)) 3000)))

      (t/testing "the file subscription on the other team survives"
        (t/is (some? (subscribed-file conn)))))))

;; The revocation watcher is the only integrant key here, so it is the
;; only one that compiles this schema at boot: a ref with no registered
;; schema crashes the boot with :malli.core/invalid-schema instead of
;; asserting. The test system builds the component, but assert-key only
;; runs its check with *assert* set, so pin the compilation here.
(t/deftest revocation-watcher-schema-resolves-every-ref
  (t/testing "the schema compiles"
    (t/is (sm/schema? (sm/schema @#'ws/schema:revocation-watcher))))

  (t/testing "every ref the key injects is registered"
    (t/is (= #{::db/pool ::mbus/msgbus}
             (disj (set (sm/keys @#'ws/schema:revocation-watcher))
                   :app.nitrate/client))))
  (t/testing "the nitrate client is optional, so a nil one passes"
    (t/is (sm/valid? @#'ws/schema:revocation-watcher
                     {::db/pool (:app.db/pool th/*system*)
                      ::mbus/msgbus (:app.msgbus/msgbus th/*system*)})))
  (t/testing "a non-map nitrate client is rejected"
    (t/is (not (sm/valid? @#'ws/schema:revocation-watcher
                          {::db/pool (:app.db/pool th/*system*)
                           ::mbus/msgbus (:app.msgbus/msgbus th/*system*)
                           :app.nitrate/client "not-a-client"})))))

(t/deftest organization-owner-keeps-read-only-access
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)}))]

      ;; The admin-console flag is off in tests, so Nitrate never grants
      ;; this; stand in for an organization owner expelled from the team.
      (with-redefs [nitrate/organization-owner-of-team? (fn [& _] true)]
        (th/command! {::th/type :delete-team-member
                      ::rpc/profile-id (:id owner)
                      :team-id (:id team)
                      :member-id (:id editor)})

        (t/testing "revalidation closes nothing for an organization owner"
          (t/is (zero? (ws/revalidate-profile-subscriptions
                        th/*system* (:id editor)))))

        (t/testing "the read-only subscription survives"
          (t/is (some? (subscribed-file conn))))))))

(t/deftest soft-deleted-file-closes-org-owner-subscription
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)}))]

      ;; The admin-console flag is off in tests, so Nitrate never grants
      ;; this; stand in for an organization owner expelled from the team.
      (with-redefs [nitrate/organization-owner-of-team? (fn [& _] true)]
        ;; Access is taken away the way an external change would take
        ;; it: a direct row soft-delete fires no command and publishes no
        ;; announcement. Both membership and the org-owner fallback
        ;; reject a deleted file.
        (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id file)})

        (t/testing "revalidation closes the subscription although Nitrate still grants read-only"
          (t/is (= 1 (ws/revalidate-profile-subscriptions
                      th/*system* (:id editor)))))
        (t/testing "the read-only subscription is gone"
          (t/is (nil? (subscribed-file conn))))))))

(t/deftest soft-deleted-team-closes-org-owner-subscription
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-team {:team-id (:id team)}))]

      ;; The org-owner fallback also checks the team's deleted_at.
      (with-redefs [nitrate/organization-owner-of-team? (fn [& _] true)]
        (db/update! th/*system* :team {:deleted-at (ct/now)} {:id (:id team)})

        (t/testing "revalidation closes the subscription although Nitrate still grants read-only"
          (t/is (= 1 (ws/revalidate-profile-subscriptions
                      th/*system* (:id editor)))))
        (t/testing "the read-only subscription is gone"
          (t/is (nil? (subscribed-team conn))))))))

(t/deftest soft-deleted-project-closes-org-owner-file-subscription
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)}))]

      ;; The admin-console flag is off in tests, so Nitrate never grants
      ;; this; stand in for an organization owner expelled from the team.
      (with-redefs [nitrate/organization-owner-of-team? (fn [& _] true)]
        ;; A direct row soft-delete fires no command and publishes no
        ;; announcement. Membership and the org-owner fallback both
        ;; reject a deleted project.
        (db/update! th/*system* :project {:deleted-at (ct/now)}
                    {:id (:project-id file)})

        (t/testing "revalidation closes the file subscription although Nitrate still grants read-only"
          (t/is (= 1 (ws/revalidate-profile-subscriptions
                      th/*system* (:id editor)))))
        (t/testing "the read-only subscription is gone"
          (t/is (nil? (subscribed-file conn))))))))

(t/deftest soft-deleted-team-closes-org-owner-file-subscription
  (let [{:keys [owner editor team file]} (editor-in-team! 1 2)]

    (let [conn (-> (open-registered-connection (:id editor))
                   (subscribe :subscribe-file {:file-id (:id file)}))]

      ;; Same shape with the ancestor unavailable at the team level:
      ;; membership and resolve-team-id both reject the deleted team.
      (with-redefs [nitrate/organization-owner-of-team? (fn [& _] true)]
        (db/update! th/*system* :team {:deleted-at (ct/now)} {:id (:id team)})

        (t/testing "revalidation closes the file subscription although Nitrate still grants read-only"
          (t/is (= 1 (ws/revalidate-profile-subscriptions
                      th/*system* (:id editor)))))
        (t/testing "the read-only subscription is gone"
          (t/is (nil? (subscribed-file conn))))))))

;; --- POLLING HELPERS

(t/deftest a-delivery-assertion-republishes-when-the-subscription-lands-late
  ;; The subscription reaches redis through an asynchronous action, so the
  ;; first publish of a delivery assertion can be lost before redis knows
  ;; the subscription. The assertion republishes: this pins that it does,
  ;; and that it stops as soon as a message arrives.
  (let [ch        (sp/chan :buf (sp/dropping-buffer 8))
        published (atom 0)
        publish!  (fn []
                    (when (= 2 (swap! published inc))
                      (sp/put! ch {:type :notification :text "hello"})))]
    (t/is (some? (poll-published! ch publish! :notification 50)))
    (t/is (= 2 @published)
          "the second publish is the last one, once the message arrived")))

(t/deftest resolve-encoder-defaults-to-transit
  (let [encode (ws/resolve-encoder :transit)
        msg    {:type :join-file
                :file-id (uuid/next)
                :profile-id (uuid/next)}]
    (t/is (= msg (tr/decode-str (encode msg))))))

(t/deftest resolve-encoder-unexpected-format-falls-back-to-transit
  (let [encode (ws/resolve-encoder :foo)
        msg    {:type :join-file :file-id (uuid/next)}]
    (t/is (= msg (tr/decode-str (encode msg))))))

(t/deftest resolve-encoder-json
  (let [encode  (ws/resolve-encoder :json)
        file-id (uuid/next)
        encoded (encode {:type :join-file :file-id file-id})]
    (t/is (string? encoded))
    (t/is (= "join-file" (get (json/decode encoded) "type")))
    (t/is (= (str file-id) (get (json/decode encoded) "fileId")))))

(t/deftest resolve-decoder-defaults-to-transit
  (let [decode (ws/resolve-decoder :transit)
        msg    {:type :subscribe-file :file-id (uuid/next)}]
    (t/is (= msg (decode (tr/encode-str msg {:type :json-verbose}))))))

(t/deftest resolve-decoder-unexpected-format-falls-back-to-transit
  (let [decode (ws/resolve-decoder :foo)
        msg    {:type :subscribe-file :file-id (uuid/next)}]
    (t/is (= msg (decode (tr/encode-str msg {:type :json-verbose}))))))

(t/deftest resolve-decoder-json
  (let [decode (ws/resolve-decoder :json)
        file-id (uuid/next)
        decoded (decode (str "{\"type\":\"subscribe-file\","
                             "\"fileId\":\"" file-id "\"}"))]
    (t/is (= "subscribe-file" (:type decoded)))
    (t/is (= (str file-id) (:file-id decoded)))))

(t/deftest inbound-message-contract
  (let [id (uuid/next)
        page (uuid/next)
        messages [{:type :subscribe-team :team-id id}
                  {:type :subscribe-file :file-id id :version "test"}
                  {:type :unsubscribe-file :file-id id}
                  {:type :keepalive}
                  {:type :broadcast :payload {:file-id (str id)}}
                  {:type :pointer-update :file-id id :page-id page
                   :position {:x 10 :y 20} :zoom 1}
                  {:type :presence-update :file-id id :page-id page}
                  {:type :presence-update :file-id id}]]
    (doseq [message messages]
      (t/is (= message (:message (ws/prepare-message :transit message))))
      (let [json-message (-> message
                             (update :type name)
                             (cond-> (:file-id message) (update :file-id str)
                                     (:team-id message) (update :team-id str)
                                     (:page-id message) (update :page-id str)))]
        (t/is (= message (:message (ws/prepare-message :json json-message))))))
    (doseq [message [nil 1 [] {} {:type :open} {:type :close}
                     {:type :unknown} {:type :subscribe-team}
                     {:type :subscribe-file :file-id "invalid"}
                     {:type :unsubscribe-file :file-id 42}
                     {:type :pointer-update :file-id id :page-id "invalid"}
                     {:type :pointer-update :file-id id}
                     {:type :presence-update :page-id page}
                     {:type :presence-update :file-id id :page-id "invalid"}
                     {:type "keepalive"}]]
      (t/is (= {:type :validation :code :invalid-websocket-message}
               (-> (ws/prepare-message :transit message) :error :error))
            (pr-str message)))))

(t/deftest invalid-message-request-id-is-safe
  (doseq [format [:json :transit]]
    (let [encode (ws/resolve-encoder format)
          decode (ws/resolve-decoder format)
          prepare (fn [id]
                    (->> {:type :unknown :request-id id}
                         encode
                         decode
                         (ws/prepare-message format)
                         :error))]
      (doseq [id [0 9007199254740991 -9007199254740991 "request"]]
        (t/is (= id (:request-id (prepare id)))))
      (doseq [id [nil 9007199254740992 -9007199254740992 1.5 {} (apply str (repeat 129 "x"))]]
        (t/is (not (contains? (prepare id) :request-id))))
      (let [id (uuid/next)]
        (t/is (= (if (= format :json) (str id) id)
                 (:request-id (prepare id))))))))

(t/deftest invalid-fields-are-rejected-for-both-formats
  (let [id      (uuid/next)
        pointer {:type :pointer-update :file-id id :page-id id
                 :position {:x 1 :y 2}}
        cases   [nil 1 [] {} {:type :open} {:type :close} {:type :unknown}
                 {:type :subscribe-team}
                 {:type :subscribe-team :team-id "invalid"}
                 {:type :subscribe-team :team-id 42}
                 {:type :subscribe-file}
                 {:type :subscribe-file :file-id "invalid"}
                 {:type :subscribe-file :file-id 42}
                 {:type :subscribe-file :file-id id :version 42}
                 {:type :unsubscribe-file}
                 {:type :unsubscribe-file :file-id "invalid"}
                 {:type :unsubscribe-file :file-id 42}
                 (dissoc pointer :file-id)
                 (assoc pointer :file-id "invalid")
                 (dissoc pointer :page-id)
                 (assoc pointer :page-id "invalid")
                 (assoc pointer :page-id 42)
                 (dissoc pointer :position)
                 (assoc pointer :position {:x "invalid" :y 2})
                 (assoc pointer :position {:x 1})
                 (assoc pointer :zoom "invalid")
                 (assoc pointer :zoom-inverse "invalid")
                 (assoc pointer :vbox "invalid")
                 (assoc pointer :vport "invalid")]]
    (doseq [format [:json :transit]
            message cases]
      (let [encode (ws/resolve-encoder format)
            decode (ws/resolve-decoder format)
            result (ws/prepare-message format (decode (encode message)))]
        (t/is (= {:type :error
                  :error {:type :validation :code :invalid-websocket-message}}
                 (:error result))
              (str (name format) " " (pr-str message)))))
    (t/is (some? (:error (ws/prepare-message :transit
                                             {:type :subscribe-file :file-id (str id)}))))))

(t/deftest invalid-frames-do-not-disconnect-or-dispatch
  (doseq [format [:json :transit]]
    (let [received (atom [])
          replies (promise)
          closed (promise)
          sent (atom [])
          encode (ws/resolve-encoder format)
          decode (ws/resolve-decoder format)
          listener (util-ws/listener {}
                                     ::util-ws/prepare-fn (partial ws/prepare-message format)
                                     ::util-ws/encode-fn encode
                                     ::util-ws/decode-fn decode
                                     ::util-ws/on-rcv-message identity
                                     ::util-ws/on-snd-message identity
                                     ::util-ws/handler (fn [_ msg]
                                                         (swap! received conj msg)
                                                         (when (= :close (:type msg)) (deliver closed true))
                                                         nil))]
      (with-redefs [yws/set-idle-timeout! (fn [& _])
                    yws/open? (constantly true)
                    yws/send (fn [_ frame]
                               (when (= 2 (count (swap! sent conj (decode frame))))
                                 (deliver replies true)))
                    yws/close (fn [& _])]
        ((:on-open listener) :channel)
        ((:on-message listener) :channel (encode {:type :unknown :request-id 42}))
        ((:on-message listener) :channel (encode nil))
        (t/is (true? (deref replies 3000 false)))
        ((:on-message listener) :channel (encode {:type :keepalive}))
        (t/is (wait-until #(some (fn [msg] (= :keepalive (:type msg))) @received) 3000))
        ((:on-close listener) :channel 1000 "done")
        (t/is (true? (deref closed 3000 false)))
        (let [errors @sent]
          (if (= format :json)
            (do (t/is (= "invalid-websocket-message" (get-in (first errors) [:error :code])))
                (t/is (= 42 (:request-id (first errors)))))
            (do (t/is (= :invalid-websocket-message (get-in (first errors) [:error :code])))
                (t/is (= 42 (:request-id (first errors))))))
          (t/is (= 2 (count errors)))
          (t/is (not (contains? (second errors) :request-id))))
        (t/is (not-any? #(= :unknown (:type %)) @received))))))

(t/deftest invalid-json-pointer-keeps-listener-open
  (let [file-id   (uuid/next)
        page-id   (uuid/next)
        state     (atom {::ws/file-subscription {:file-id file-id}})
        wsp       (make-wsp (uuid/next) state (sp/chan))
        published (atom [])
        handled   (atom [])
        replied   (promise)
        delivered (promise)
        closed    (promise)
        decode    (ws/resolve-decoder :json)
        listener  (util-ws/listener
                   {}
                   ::util-ws/prepare-fn (partial ws/prepare-message :json)
                   ::util-ws/encode-fn (ws/resolve-encoder :json)
                   ::util-ws/decode-fn decode
                   ::util-ws/on-rcv-message identity
                   ::util-ws/on-snd-message identity
                   ::util-ws/handler (fn [_ message]
                                       (swap! handled conj (:type message))
                                       (case (:type message)
                                         :pointer-update (ws/handle-message th/*system* wsp message)
                                         :close (deliver closed true)
                                         nil)))
        invalid   (str "{\"type\":\"pointer-update\",\"fileId\":\"" file-id
                       "\",\"pageId\":\"invalid\",\"position\":{\"x\":1,\"y\":2},"
                       "\"requestId\":42}")
        valid     (str "{\"type\":\"pointer-update\",\"fileId\":\"" file-id
                       "\",\"pageId\":\"" page-id "\",\"position\":{\"x\":1,\"y\":2}}")]
    (with-redefs [yws/set-idle-timeout! (fn [& _])
                  yws/open? (constantly true)
                  yws/send (fn [_ frame] (deliver replied (decode frame)))
                  yws/close (fn [& _])
                  mbus/pub! (fn [_ & {:keys [topic message]}]
                              (when (= topic file-id)
                                (swap! published conj message)
                                (deliver delivered true)))]
      ((:on-open listener) :channel)
      (try
        ;; Another subscription may publish while this listener is active.
        (mbus/pub! (::mbus/msgbus th/*system*)
                   :topic (uuid/next)
                   :message {:type :leave-file :file-id (uuid/next)})
        ((:on-message listener) :channel invalid)
        (t/is (= {:type "error"
                  :error {:type "validation" :code "invalid-websocket-message"}
                  :request-id 42}
                 (deref replied 3000 nil)))
        (t/is (empty? @published))
        (t/is (not-any? #{:pointer-update} @handled))
        ((:on-message listener) :channel valid)
        (t/is (true? (deref delivered 3000 false)))
        (t/is (= 1 (count @published)))
        (t/is (= file-id (:file-id (first @published))))
        (t/is (= page-id (:page-id (first @published))))
        (finally
          ((:on-close listener) :channel 1000 "done")
          (t/is (true? (deref closed 3000 false)))
          (sp/close! (::util-ws/output-ch wsp)))))))

(defn- ws-request
  [{:keys [headers params]}]
  {:params (merge {:session-id (str (uuid/next))} params)
   ::session/profile-id (uuid/next)
   :headers (merge {"upgrade" "websocket"
                    "connection" "Upgrade"}
                   headers)})

(defn- listener-options
  [request]
  (let [original util-ws/listener
        captured (atom nil)]
    (with-redefs [util-ws/listener
                  (fn [request & {:as options}]
                    (reset! captured options)
                    (apply original request (mapcat identity options)))]
      (let [response (ws/http-handler th/*system* request)
            listener (::yws/listener response)]
        (t/is (map? listener))
        (t/is (fn? (:on-open listener)))
        (t/is (fn? (:on-close listener)))
        (t/is (fn? (:on-error listener)))
        (t/is (fn? (:on-message listener)))
        (t/is (fn? (:on-pong listener)))
        (t/is (= #{::util-ws/encode-fn ::util-ws/decode-fn}
                 (set (keys (::util-ws/options (meta listener))))))
        @captured))))

(defn- assert-negative-vern-notifications
  [format]
  (let [json?      (= :json format)
        request    (ws-request (if json? {:headers {"accept" "application/json"}} {}))
        encode     (::util-ws/encode-fn (listener-options request))
        decode     (if json? #(json/decode % :key-fn json/read-kebab-key) tr/decode-str)
        wire-type  (if json? name identity)
        wire-id    (if json? str identity)
        get-event  (fn [conn type]
                     (some-> (poll-msg! (:output conn) type delivery-timeout-ms)
                             encode
                             decode))
        profile    (th/create-profile* 1 {:is-active true})
        profile-id (:id profile)
        team-id    (:default-team-id profile)
        file       (th/create-file* 1 {:profile-id profile-id
                                       :project-id (:default-project-id profile)
                                       :is-shared true})
        file-id    (:id file)
        page-id    (first (get-in file [:data :pages]))
        snapshot   (:result (th/command! {::th/type :create-file-snapshot
                                          ::rpc/profile-id profile-id
                                          :file-id file-id
                                          :label "Shared version"}))
        caller     (assoc-in (open-registered-connection profile-id) [:wsp ::ws/format] format)
        file-peer  (assoc-in (open-registered-connection profile-id) [:wsp ::ws/format] format)
        team-peer  (assoc-in (open-registered-connection profile-id) [:wsp ::ws/format] format)
        session-id (get-in caller [:wsp ::ws/session-id])
        vern       Integer/MIN_VALUE
        common     {:file-id (wire-id file-id) :vern vern}]
    (try
      (subscribe caller :subscribe-team {:team-id team-id})
      (subscribe file-peer :subscribe-file {:file-id file-id})
      (await-topic caller team-id)
      (await-topic file-peer file-id)

      (t/testing "The restore RPC publishes the exact stored head, including the signed wrap"
        (th/db-update! :file {:vern Integer/MAX_VALUE} {:id file-id})
        (let [restored   (th/command! {::th/type :restore-file-snapshot
                                       ::rpc/profile-id profile-id
                                       ::rpc/session-id session-id
                                       :file-id file-id
                                       :id (:id snapshot)})
              created-at (ct/inst (inst-ms (:created-at snapshot)))
              head       (th/db-get :file {:id file-id})]
          (t/is (th/success? restored))
          (t/is (= {:revn 1 :vern vern} (select-keys head [:revn :vern])))
          (t/is (= (assoc common
                          :type (wire-type :file-restored) :topic (wire-id file-id)
                          :session-id (wire-id session-id) :profile-id (wire-id profile-id)
                          :revn (:revn head) :label "Shared version"
                          :created-at (if json? (str created-at) created-at))
                   (get-event file-peer :file-restored)))
          (t/is (= (assoc common :type (wire-type :library-restored)
                          :topic (wire-id team-id) :revn (:revn head))
                   (get-event caller :library-restored)))))

      (t/testing "A save after a wrapped restore sends canonical file redo and a content-free team notice"
        (subscribe team-peer :subscribe-team {:team-id team-id})
        (await-topic team-peer team-id)
        (let [base     (bfc/get-file th/*system* file-id :realize? true)
              rename   {:type :mod-page :id page-id :name "After restore"}
              shape-id (uuid/next)
              rect     (th/add-rect-change page-id shape-id)
              out      (th/command! (assoc (save-params profile file session-id 1)
                                           ::th/type :update-file-v2
                                           :vern vern
                                           :commits [(th/editor-commit [rename rect] 1)]))
              rev-id   (-> out :result :written peek :id)
              file-msg (get-event file-peer :file-change)
              team-msg (get-event team-peer #{:library-revision :library-change :file-invalidated})
              redo     (cond-> (:changes file-msg) json? changes-json/decode-changes)
              applied  (cpc/process-file-changes base redo :exact)
              expected (assoc common :revn 2
                              :session-id (wire-id session-id) :profile-id (wire-id profile-id))]
          (t/is (= [1 vern] ((juxt :revn :vern) base)))
          (t/is (th/success? out))
          (t/is (uuid? rev-id))
          (t/is (= (assoc expected :type (wire-type :file-change) :topic (wire-id file-id)
                          :revision-ids [(wire-id rev-id)] :catch-up-verified true)
                   (dissoc file-msg :changes :library-change)))
          (t/is (= (get-written-redo file-id out) redo))
          (t/is (= "After restore" (get-in applied [:data :pages-index page-id :name])))
          (t/is (some? (get-in applied [:data :pages-index page-id :objects shape-id])))
          (t/is (= (assoc common :type (wire-type :library-revision) :topic (wire-id team-id) :revn 2)
                   team-msg))))
      (finally
        (close-save-subscriptions team-peer)
        (close-save-subscriptions file-peer)
        (close-save-subscriptions caller)))))

(t/deftest negative-vern-notifications-preserve-the-json-wire-contract
  (assert-negative-vern-notifications :json))

(t/deftest negative-vern-notifications-preserve-the-transit-wire-contract
  (assert-negative-vern-notifications :transit))

(t/deftest json-pointer-publishes-typed-transit
  (let [file-id (uuid/next)
        page-id (uuid/next)
        options (listener-options (ws-request {:headers {"accept" "application/json"}}))
        decode (::util-ws/decode-fn options)
        prepare (::util-ws/prepare-fn options)
        receive (::util-ws/on-rcv-message options)
        published (atom nil)
        wsp (make-wsp (uuid/next)
                      (atom {::ws/file-subscription {:file-id file-id}})
                      (sp/chan))
        raw (str "{\"type\":\"pointer-update\",\"fileId\":\"" file-id
                 "\",\"pageId\":\"" page-id "\",\"position\":{\"x\":10,\"y\":20}}")]
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (reset! published message))]
      (let [message (:message (prepare (decode raw)))]
        (ws/handle-message th/*system* wsp (receive message)))
      (let [message (tr/decode-str (tr/encode-str @published {:type :json-verbose}))]
        (t/is (= page-id (:page-id message)))
        (t/is (uuid? (:page-id message)))
        (t/is (= file-id (:file-id message)))))))

(t/deftest http-handler-negotiates-json-codecs
  (let [request (ws-request {:headers {"accept" "application/json"}})
        options (listener-options request)
        encode  (::util-ws/encode-fn options)
        decode  (::util-ws/decode-fn options)
        file-id (uuid/next)
        raw     (str "{\"type\":\"subscribe-file\",\"requestId\":42,"
                     "\"fileId\":\"" file-id "\"}")]
    (let [decoded (decode raw)]
      (t/is (= "subscribe-file" (:type decoded)))
      (t/is (= 42 (:request-id decoded)))
      (t/is (= (str file-id) (:file-id decoded))))
    (let [encoded (encode {:type :join-file
                           :file-id file-id
                           :request-id 42})]
      (t/is (string? encoded))
      (t/is (= "join-file" (get (json/decode encoded) "type")))
      (t/is (= 42 (get (json/decode encoded) "requestId")))
      (t/is (= (str file-id) (get (json/decode encoded) "fileId"))))))

(t/deftest http-handler-negotiates-json-codecs-from-fmt-param
  (let [request (-> (ws-request {:headers {"accept" "application/transit+json"}})
                    (assoc :query-params {:_fmt "json"})
                    (assoc-in [:params :_fmt] "json"))
        options (listener-options request)
        encoded ((::util-ws/encode-fn options) {:type :join-file})]
    (t/is (string? encoded))
    (t/is (= "join-file" (get (json/decode encoded) "type")))))

(t/deftest http-handler-defaults-to-transit-codecs
  (let [request (ws-request {})
        options (listener-options request)
        encode  (::util-ws/encode-fn options)
        decode  (::util-ws/decode-fn options)
        msg     {:type :join-file :file-id (uuid/next)}]
    (t/is (= msg (decode (encode msg))))))
