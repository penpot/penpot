;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.notifications
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cpc]
   [app.common.logging :as log]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.common :as dc]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.persistence :as dps]
   [app.main.data.persistence.order :as porder]
   [app.main.data.plugins :as dpl]
   [app.main.data.websocket :as dws]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.common :as dwc]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.layout :as dwly]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.pages :as-alias dwpg]
   [app.main.data.workspace.texts :as dwt]
   [app.main.data.workspace.tokens.application :as dwta]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.util.globals :refer [global]]
   [app.util.mouse :as mse]
   [app.util.object :as obj]
   [app.util.rxops :as rxs]
   [app.util.websocket :as ws]
   [beicon.v2.core :as rx]
   [clojure.set :as set]
   [potok.v2.core :as ptk]))

;; FIXME: this ns should be renamed to something different

(declare process-message)
(declare handle-presence)
(declare handle-pointer-update)
(declare handle-file-change)
(declare handle-file-deleted)
(declare handle-file-restored)
(declare handle-library-change)
(declare handle-library-restored)
(declare handle-pointer-send)
(declare handle-export-update)
(declare refresh-team-permissions)
(declare send-presence-update)

(defn- resubscribed?
  "True when `event` is a new subscription to `file-id`, which a reload of
  the open file starts."
  [file-id event]
  (and (ptk/type? ::initialize event)
       (= file-id (:file-id (deref event)))))

(def ^:private subscription-ready-timeout-ms 5000)

(defn- recovery-current?
  [state file-id load-id]
  (and (some? load-id)
       (= file-id (:current-file-id state))
       (= load-id (:workspace-load-id state))
       (nil? (get-in state [:workspace-global :preview-id]))))

(defn- resubscribe-file
  [load-id {:keys [file-id] :as message} retry?]
  (ptk/reify ::resubscribe-file
    ptk/WatchEvent
    (watch [_ state stream]
      (if (recovery-current? state file-id load-id)
        (let [subscription-id (uuid/next)
              ready           (->> stream
                                   (rx/filter (ptk/type? ::dws/message))
                                   (rx/map deref)
                                   (rx/filter (fn [{:keys [type topic] :as msg}]
                                                (and (= :file-subscription-ready type)
                                                     (= file-id topic)
                                                     (= subscription-id (:subscription-id msg)))))
                                   (rx/map (constantly true)))
              timeout         (->> (rx/timer subscription-ready-timeout-ms)
                                   (rx/map (constantly false)))
              stopper         (rx/filter #(contains? #{::initialize ::finalize
                                                       ::dw/initialize-workspace ::dw/finalize-workspace
                                                       :app.main.data.workspace.versions/enter-preview
                                                       ::resubscribe-file
                                                       ::dws/opened ::dws/initialize ::dws/finalize}
                                                     (ptk/type %))
                                         stream)]
          (->> (rx/merge
                ;; Listen before sending. Only the first matching ready or
                ;; timeout can end this attempt, even if both arrive.
                (->> (rx/merge ready timeout)
                     (rx/take 1)
                     (rx/map (fn [ready?]
                               (cond
                                 ready? (dps/request-catch-up file-id load-id {:reconnected true})
                                 retry? (resubscribe-file load-id message false)
                                 :else (dps/request-catch-up file-id load-id {:force-reload true})))))
                (rx/of (dws/send (assoc message :subscription-id subscription-id))
                       (send-presence-update)))
               (rx/take-until stopper)))
        (if (and (= file-id (:current-file-id state))
                 (= load-id (:workspace-load-id state)))
          (rx/of (dws/send message) (send-presence-update))
          (rx/empty))))))

(defn- recover-file
  [load-id {:keys [file-id] :as file-msg} catch-up?]
  (ptk/reify ::recover-file
    ptk/WatchEvent
    (watch [_ state _]
      (if (recovery-current? state file-id load-id)
        (rx/of (if catch-up?
                 (resubscribe-file load-id file-msg true)
                 (dps/request-catch-up file-id load-id {:force-reload true})))
        (rx/empty)))))

(defn initialize
  "Subscribes to the notifications of `file-id` and its team until the file
  is left or a new subscription starts. A new subscription to the same file
  replaces this one, so a reload never doubles the handled messages."
  [team-id file-id]
  (ptk/reify ::initialize
    IDeref
    (-deref [_] {:file-id file-id})

    ptk/WatchEvent
    (watch [_ state stream]
      (let [stopped-by  (volatile! nil)
            stopper     (->> stream
                             (rx/filter #(or (ptk/type? ::finalize %)
                                             (ptk/type? ::initialize %)))
                             (rx/tap #(vreset! stopped-by %)))
            profile-id (:profile-id state)
            organization-id (dm/get-in state [:teams team-id :organization :id])

            load-id      (:workspace-load-id state)
            catch-up?    (and (some? load-id) (contains? cf/flags :file-catch-up))
            opened?      (volatile! (boolean (some-> (:ws-conn state) ws/open?)))
            file-msg     {:type :subscribe-file
                          :file-id file-id
                          :version (obj/get global "penpotVersion")}
            team-msg     {:type :subscribe-team
                          :team-id team-id}
            subscribe    #(rx/of (dws/send file-msg) (dws/send team-msg))

            endmsg     {:type :unsubscribe-file
                        :file-id file-id}

            stream     (->> (rx/merge
                             ;; Send the subscription message
                             (subscribe)

                             ;; Subscribe to notifications of the subscription
                             (->> stream
                                  (rx/filter (ptk/type? ::dws/message))
                                  (rx/map deref)
                                  (rx/filter (fn [{:keys [topic] :as msg}]
                                               (or (= topic uuid/zero)
                                                   (= topic profile-id)
                                                   (= topic team-id)
                                                   (= topic file-id)
                                                   (when (some? organization-id)
                                                     (= topic organization-id)))))
                                  (rx/map #(process-message % team-id load-id)))

                             ;; If the socket was not open at initialization,
                             ;; the first opened event is the initial subscription.
                             (->> stream
                                  (rx/filter (ptk/type? ::dws/opened))
                                  (rx/mapcat
                                   (fn [_]
                                     (let [reconnect? @opened?]
                                       (vreset! opened? true)
                                       (rx/concat
                                        (if (and catch-up? reconnect?)
                                          (rx/of (resubscribe-file load-id file-msg true)
                                                 (dws/send team-msg))
                                          (rx/concat (subscribe) (rx/of (send-presence-update))))
                                        (when (and reconnect? (not catch-up?))
                                          (rx/of (recover-file load-id file-msg false))))))))

                             ;; The other sessions learn the page this one opens
                             (->> stream
                                  (rx/filter (ptk/type? ::dwpg/initialized))
                                  (rx/map (fn [_] (send-presence-update))))

                             ;; A frozen tab may miss messages without a socket close.
                             (if (exists? js/document)
                               (->> (rx/merge
                                     (rx/from-event js/document "resume")
                                     (->> (rx/from-event js/document "visibilitychange")
                                          (rx/filter #(= "visible" (.-visibilityState js/document)))))
                                    (rx/debounce 500)
                                    (rx/map (fn [_] (recover-file load-id file-msg catch-up?))))
                               (rx/empty))

                             ;; A permissions message sent while the socket
                             ;; was down is lost: read them again
                             (->> stream
                                  (rx/filter (ptk/type? ::dws/opened))
                                  (rx/map #(refresh-team-permissions team-id)))

                             ;; Emit presence event for current user;
                             ;; this is because websocket server don't
                             ;; emits this for the same user.
                             (rx/of (handle-presence {:type :connect
                                                      :session-id (:session-id state)
                                                      :profile-id (:profile-id state)}))

                             ;; Emit to all other connected users the current pointer
                             ;; position changes.
                             (->> stream
                                  (rx/filter mse/pointer-event?)
                                  (rx/filter #(= :viewport (mse/get-pointer-source %)))
                                  (rx/pipe (rxs/throttle 50))
                                  (rx/map #(handle-pointer-send file-id (:pt %)))))

                            (rx/take-until stopper))]

        (rx/concat
         stream
         ;; The server keeps one file subscription per connection: an
         ;; unsubscribe sent after the new subscribe would end it
         (rx/defer #(if (resubscribed? file-id @stopped-by)
                      (rx/empty)
                      (rx/of (dws/send endmsg)))))))))

(defn- switch-team-edition
  "Applies `change-event`, a change of the session permissions in
  `team-id`. When the open file belongs to that team, the workspace
  switches to view and comment, or back to edition when `can-edit`."
  [state team-id change-event can-edit]
  ;; A change to another team must not touch the open file: only
  ;; the team that owns it changes what can be done here
  (if (not= team-id (:current-team-id state))
    (rx/of change-event)
    (rx/concat
     (rx/of :interrupt
            (dwe/clear-edition-mode)
            (dwc/set-workspace-read-only false))
     (->> (rx/of change-event
                 ::dwt/update-editor-state)
          ;; Delay so anything that launched :interrupt can finish
          (rx/delay 100))
     (if can-edit
       (rx/of (dwly/set-options-mode :design))
       (rx/of (modal/hide)
              (dwly/set-options-mode :inspect)
              (dpl/close-current-plugin {:close-only-edition-plugins? true}))))))

(defn- handle-change-team-role
  [{:keys [team-id role] :as msg}]
  (ptk/reify ::handle-change-team-role
    ptk/WatchEvent
    (watch [_ state _]
      (switch-team-edition state team-id (dc/change-team-role msg) (not= :viewer role)))))

(defn- handle-change-team-permissions
  [{:keys [team-id permissions] :as msg}]
  (ptk/reify ::handle-change-team-permissions
    ptk/WatchEvent
    (watch [_ state _]
      (switch-team-edition state team-id
                           (dc/change-team-permissions msg)
                           (true? (:can-edit permissions))))))

(def ^:private permission-flags
  [:is-owner :is-admin :can-edit])

(defn apply-fetched-team-permissions
  "Applies `permissions`, the current ones of `team-id` read from the
  backend, when they differ from the session's. The open file switches
  between view and edition as if the change had been pushed."
  [team-id permissions]
  (ptk/reify ::apply-fetched-team-permissions
    ptk/WatchEvent
    (watch [_ state _]
      (let [permissions (select-keys permissions permission-flags)
            current     (select-keys (if (= team-id (:current-team-id state))
                                       (:permissions state)
                                       (dm/get-in state [:teams team-id :permissions]))
                                     permission-flags)
            change      (dc/change-team-permissions {:team-id team-id
                                                     :permissions permissions})]
        (cond
          (= permissions current)
          (rx/empty)

          (not= (true? (:can-edit permissions)) (true? (:can-edit current)))
          (switch-team-edition state team-id change (true? (:can-edit permissions)))

          :else
          (rx/of change))))))

(defn refresh-team-permissions
  "Reads the session's permissions in `team-id` again, after a reconnect
  that may have lost a permissions message, and applies them."
  [team-id]
  (ptk/reify ::refresh-team-permissions
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :get-team {:id team-id})
           (rx/map #(apply-fetched-team-permissions team-id (:permissions %)))
           ;; The membership messages handle a team the session lost
           (rx/catch (fn [cause]
                       (log/warn :hint "unable to refresh the team permissions"
                                 :team-id (str team-id)
                                 :cause cause)
                       (rx/empty)))))))

(def ^:private schema:change-message
  [:and
   [:map
    [:file-id ::sm/uuid]
    [:origin {:optional true} [:= :system]]
    [:session-id {:optional true} ::sm/uuid]
    [:profile-id {:optional true} ::sm/uuid]
    [:revn :int]
    [:vern {:optional true} :int]
    [:changes cpc/schema:changes]
    [:catch-up-verified {:optional true} :boolean]
    [:revision-ids {:optional true} [:vector ::sm/uuid]]
    [:repair-base-revn {:optional true} :int]
    [:repaired {:optional true} :boolean]
    [:library-change {:optional true} :boolean]]
   [:fn porder/valid-socket-identity?]])

(def ^:private schema:handle-file-change
  [:and schema:change-message
   [:map {:title "handle-file-change"}
    [:type [:= :file-change]]
    [:vern :int]]])

(def ^:private schema:handle-library-change
  [:and schema:change-message
   [:map {:title "handle-library-change"}
    [:type [:= :library-change]]
    [:modified-at ::ct/inst]]])

(def ^:private valid-file-change? (sm/lazy-validator schema:handle-file-change))
(def ^:private valid-library-change? (sm/lazy-validator schema:handle-library-change))

(defn- process-change-message
  [{:keys [type file-id vern revn] :as msg} load-id]
  (let [library? (= type :library-change)
        valid?   (if library? valid-library-change? valid-file-change?)
        handler  (if library? handle-library-change handle-file-change)]
    (if (valid? msg)
      (handler (assoc msg :load-id load-id))
      ;; A malformed or newer delta must not end the receive stream.
      (when (and (uuid? file-id) (int? vern) (int? revn))
        (dps/reconcile-invalidated-file
         (cond-> (select-keys msg [:file-id :vern :revn])
           library? (assoc :library-change true))
         load-id)))))

(defn- process-message
  [{:keys [type topic file-id library-change vern revn] :as msg} team-id load-id]
  (case type
    :join-file               (handle-presence msg)
    :leave-file              (handle-presence msg)
    :presence                (handle-presence msg)
    :disconnect              (handle-presence msg)
    :pointer-update          (handle-pointer-update msg)
    :file-change             (when (= topic file-id)
                               (process-change-message msg load-id))
    :file-invalidated        (when (and (uuid? file-id) (int? vern) (int? revn)
                                        (if (true? library-change)
                                          (= topic team-id)
                                          (and (nil? library-change) (= topic file-id))))
                               (dps/reconcile-invalidated-file msg load-id))
    :file-deleted            (handle-file-deleted (assoc msg :load-id load-id))
    :file-restored           (handle-file-restored (assoc msg :load-id load-id))
    :library-change          (when (= topic team-id)
                               (process-change-message msg load-id))
    :library-revision        (when (and (= topic team-id) (uuid? file-id) (int? vern) (nat-int? revn))
                               (dps/request-catch-up file-id load-id {:minimum revn :notice-vern vern
                                                                      :library-notice true}))
    :library-restored        (when (= topic team-id)
                               (handle-library-restored (assoc msg :load-id load-id)))
    :notification            (dc/handle-notification msg)
    :team-role-change        (handle-change-team-role msg)
    :team-permissions-change (handle-change-team-permissions msg)
    :team-membership-change  (dc/team-membership-change msg)
    :team-organization-change         (dc/handle-change-team-organization msg)
    :organization-change-sso (dc/handle-organization-change-sso msg)
    nil))

(defn- handle-pointer-send
  [file-id point]
  (ptk/reify ::handle-pointer-send
    ptk/WatchEvent
    (watch [_ state _]
      (let [page-id (:current-page-id state)
            local   (:workspace-local state)

            message {:type :pointer-update
                     :file-id file-id
                     :page-id page-id
                     :zoom (:zoom local)
                     :zoom-inverse (:zoom-inverse local)
                     :vbox (:vbox local)
                     :vport (:vport local)
                     :position point}]
        (rx/of (dws/send message))))))

(defn send-presence-update
  "Tell the other sessions of the file the page of this one."
  []
  (ptk/reify ::send-presence-update
    ptk/WatchEvent
    (watch [_ state _]
      (when-let [file-id (:current-file-id state)]
        (rx/of (dws/send {:type :presence-update
                          :file-id file-id
                          :page-id (:current-page-id state)}))))))

;; --- Finalize Websocket

(defn finalize
  [_]
  (ptk/reify ::finalize))

;; --- Handle: Presence

(def ^:private presence-palette
  #{"#f49ef7" ; pink
    "#75cafc" ; blue
    "#fdcf79" ; gold
    "#a9bdfa" ; indigo
    "#faa6b7" ; red
    "#cbaaff" ; purple
    "#f9b489" ; orange
    "#dee563" ; yellow -> default presence color
    "#b1e96f" ; lemon
    })

(defn handle-presence
  [{:keys [type session-id profile-id version page-id can-edit] :as message}]
  (letfn [(get-next-color [presence]
            (let [xfm   (comp (map second)
                              (map :color)
                              (remove nil?))
                  used  (into #{} xfm presence)
                  avail (set/difference presence-palette used)]
              ;; If all colores are used we select the default one
              (or (first avail) "#dee563")))

          (update-color [color presence]
            (if (some? color)
              color
              (get-next-color presence)))

          (update-session [session presence]
            (-> session
                (assoc :id session-id)
                (assoc :profile-id profile-id)
                (assoc :updated-at (ct/now))
                (cond-> (some? version) (assoc :version version))
                ;; The pointer of another page is not shown when the session comes back
                (cond-> (and (some? page-id) (not= page-id (:page-id session))) (dissoc :point))
                (cond-> (some? page-id) (assoc :page-id page-id))
                (cond-> (boolean? can-edit) (assoc :can-edit can-edit))
                (update :color update-color presence)
                (assoc :text-color "#000000")))

          (update-presence [presence]
            (-> presence
                (update session-id update-session presence)
                (d/without-nils)))]

    (ptk/reify ::handle-presence
      ptk/UpdateEvent
      (update [_ state]
        (if (or (= :disconnect type) (= :leave-file type))
          (update state :workspace-presence dissoc session-id)
          (update state :workspace-presence update-presence))))))


(defn handle-pointer-update
  [{:keys [page-id session-id position zoom zoom-inverse vbox vport] :as msg}]
  (ptk/reify ::handle-pointer-update
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:workspace-presence session-id]
                 (fn [session]
                   (assoc session
                          :zoom zoom
                          :zoom-inverse zoom-inverse
                          :vbox vbox
                          :vport vport
                          :point position
                          :updated-at (ct/now)
                          :page-id page-id))))))

(defn- current-opening?
  [state msg]
  (or (not (contains? msg :load-id))
      (= (:load-id msg) (:workspace-load-id state))))

(defn- apply-change
  [state msg effects]
  (dps/apply-remote-message (assoc msg :load-id (:workspace-load-id state)) effects))

(defn- library-effects
  [state file-id changes notify-token-update?]
  (let [consumer-id (:current-file-id state)
        context     {:file-id consumer-id
                     :load-id (:workspace-load-id state)
                     :vern (:vern (dsh/lookup-file state consumer-id))}]
    (rx/of (dwl/library-change-effects file-id changes notify-token-update?
                                       {:before (:tokens-lib (dsh/lookup-file-data state file-id))
                                        :previous-tokens (dwta/active-tokens state) :context context})
           (dwl/notify-sync-file))))

(defn handle-file-change
  [{:keys [file-id changes library-change repaired] :as msg}]
  (dm/assert! "expected valid parameters" (valid-file-change? msg))

  (ptk/reify ::handle-file-change
    ptk/WatchEvent
    (watch [_ state _]
      (if (and (= file-id (:current-file-id state)) (current-opening? state msg))
        (let [effects (fn [previous]
                        (rx/concat
                         (rx/of (dwe/clear-removed-edition))
                         ;; Keep the repair warning and any rejection link.
                         (if library-change
                           (library-effects previous file-id changes (not repaired))
                           (rx/empty))))]
          (rx/of (apply-change state msg effects)))
        (rx/empty)))))

(defn handle-file-deleted
  [{:keys [file-id] :as msg}]
  (ptk/reify ::handle-file-deleted
    ptk/WatchEvent
    (watch [_ state _]
      (let [curr-file-id (:current-file-id state)
            team-id      (:current-team-id state)]
        ;; If the deleted file is the currently open one
        (when (and (= file-id curr-file-id) (current-opening? state msg))
          (rx/of
           (rt/nav :dashboard-recent {:team-id team-id})))))))

(def ^:private
  schema:handle-file-restored
  [:map {:title "handle-file-restored"}
   [:type :keyword]
   [:file-id ::sm/uuid]
   [:vern :int]
   [:revn {:optional true} [:and :int [:>= 0]]]
   [:profile-id {:optional true} ::sm/uuid]
   [:label {:optional true} :string]
   [:created-at {:optional true} ::ct/inst]])

(def ^:private check-file-restored-params
  (sm/check-fn schema:handle-file-restored))

(defn- restorer-fullname
  "Name of the user who restored the file, when known: by `profile-id`, or
  else by the presence of the session that restored it."
  [state profile-id session-id]
  (when-let [profile-id (or profile-id
                            (dm/get-in state [:workspace-presence session-id :profile-id]))]
    (dm/get-in state [:profiles profile-id :fullname])))

(defn handle-file-restored
  "Ask persistence to read and install a peer's restore if it is newer."
  [{:keys [file-id vern revn session-id profile-id label created-at] :as msg}]

  (assert (check-file-restored-params msg)
          "expected valid parameters")

  (ptk/reify ::handle-file-restored
    ptk/WatchEvent
    (watch [_ state _]
      (when (and (= file-id (:current-file-id state)) (current-opening? state msg))
        (rx/of (dps/reconcile-restored-file
                (cond-> {:file-id file-id
                         :vern vern
                         :fullname (restorer-fullname state profile-id session-id)
                         :label label
                         :date created-at}
                  (some? revn) (assoc :revn revn))
                (:workspace-load-id state)))))))

(defn handle-library-change
  [{:keys [file-id] :as msg}]
  (dm/assert! "expected valid arguments" (valid-library-change? msg))

  (ptk/reify ::handle-library-change
    ptk/WatchEvent
    (watch [_ state _]
      ;; The open file consumes only its complete file-topic delta. The
      ;; team topic is filtered and may arrive before or after that delta.
      (if-let [scope (and (current-opening? state msg) (dps/get-library-link-scope state file-id))]
        (rx/of (apply-change state (assoc msg :library-scope scope) nil))
        (rx/empty)))))

(defn handle-library-restored
  [{:keys [topic file-id revn vern] :as msg}]
  (ptk/reify ::handle-library-restored
    ptk/WatchEvent
    (watch [_ state _]
      (when (and (current-opening? state msg)
                 (uuid? topic) (= topic (:current-team-id state))
                 (uuid? file-id) (int? revn) (int? vern))
        (rx/of (dps/reconcile-restored-library msg))))))
