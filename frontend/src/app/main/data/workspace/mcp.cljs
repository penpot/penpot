;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.mcp
  (:require
   [app.common.data :as d]
   [app.common.logging :as log]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.config :as cf]
   [app.main.broadcast :as mbc]
   [app.main.data.auth :as-alias auth]
   [app.main.data.plugins :as dp]
   [app.main.data.profile :as du]
   [app.main.mcp-local :as mcp-local]
   [app.main.store :as st]
   [app.plugins.register :as preg]
   [app.util.globals :as globals]
   [app.util.timers :as ts]
   [beicon.v2.core :as rx]
   [beicon.v2.operators :as rxo]
   [potok.v2.core :as ptk]))

(def reconnect-fallback-interval 60000)

(def reconnect-fallback-statuses
  #{"disconnected" "error"})

(log/set-level! :info)

(def ^:private
  default-manifest
  {:code "plugin.js"
   :name "Penpot MCP Plugin"
   :version 2
   :plugin-id preg/mcp-plugin-id
   :description "This plugin enables interaction with the Penpot MCP server"
   :allow-background true
   :scope "global"
   :permissions
   preg/mcp-permissions})

(defn- get-mcp-manifest
  [public-uri build-tag]
  (let [host-uri     (u/join public-uri "plugins/mcp/")
        manifest-uri (u/join host-uri "manifest.json")]
    (-> default-manifest
        (update :code #(str (u/add-query-param % :version build-tag)))
        (assoc :url (str (u/add-query-param manifest-uri :version build-tag))
               :host (str host-uri)))))

(defonce interval-sub
  (atom nil))

;; Resolves the promise that keeps the session Web Lock held; nil when none is.
(defonce ^:private session-lock-release
  (atom nil))

(defn- hold-session-lock
  "Holds a shared Web Lock while the MCP connection is requested. Chrome
  does not freeze a page that holds a Web Lock, and a frozen page cannot
  run the plugin."
  []
  (when-let [locks (and (nil? @session-lock-release)
                        (unchecked-get globals/navigator "locks"))]
    (let [released (js/Promise. (fn [resolve] (reset! session-lock-release resolve)))
          release  @session-lock-release]
      (-> (.request locks "penpot-mcp-session" #js {:mode "shared"} (constantly released))
          (.catch (fn [cause]
                    ;; lets a later connection request try again, unless a
                    ;; newer lock request has already replaced this one
                    (compare-and-set! session-lock-release release nil)
                    (log/warn :hint "unable to hold the MCP session lock" :cause cause)))))))

(defn- release-session-lock
  []
  (when-let [release @session-lock-release]
    (reset! session-lock-release nil)
    (release)))

(defn menu-visible?
  "Whether MCP menus are available for this tab, including local mode without hosted MCP."
  [mcp-state]
  (boolean (or (:local mcp-state)
               (contains? cf/flags :mcp))))

(defn connection-controls-visible?
  "Whether the tab can show MCP status and connection controls.
  Local connections need no hosted token; hosted connections require a valid one."
  [mcp-state]
  (boolean (and (menu-visible? mcp-state)
                (:enabled mcp-state)
                (or (:local mcp-state)
                    (:token-valid mcp-state)))))

(defn connect-mcp
  []
  (ptk/reify ::connect-mcp
    ptk/UpdateEvent
    (update [_ state]
      (if (and (get-in state [:mcp :enabled])
               (or (get-in state [:mcp :local])
                   (get-in state [:mcp :token-valid])))
        (update state :mcp assoc
                :connection-requested true
                :connection-status "connecting")
        state))

    ptk/WatchEvent
    (watch [_ state _]
      (if (get-in state [:mcp :connection-requested])
        (rx/of (ptk/data-event ::connect))
        (rx/empty)))

    ptk/EffectEvent
    (effect [_ state _]
      (when (get-in state [:mcp :connection-requested])
        (hold-session-lock)))))

(defn- start-reconnect-watcher
  []
  (when (nil? @interval-sub)
    (reset!
     interval-sub
     (ts/interval
      reconnect-fallback-interval
      (fn []
        ;; Slow app-level fallback. The plugin owns normal WebSocket
        ;; reconnects; this only restarts it if the app remains in a
        ;; failed connection state.
        (when (and (get-in @st/state [:mcp :connection-requested])
                   (contains? reconnect-fallback-statuses
                              (-> @st/state :mcp :connection-status)))
          (.log js/console "Reconnecting to MCP...")
          (st/emit! (ptk/data-event ::connect))))))))

(defn stop-reconnect-watcher!
  []
  (when @interval-sub
    (rx/dispose! @interval-sub)
    (reset! interval-sub nil)))

(declare user-disconnect-mcp)

;; This event will arrive when the mcp is enabled in the dashboard
(defn update-mcp-status
  [value]
  (ptk/reify ::update-mcp-status
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (update :mcp assoc :enabled value)
          (update-in [:profile :props] assoc :mcp-enabled value)))

    ptk/WatchEvent
    (watch [_ _ _]
      (if (false? value)
        (rx/of (user-disconnect-mcp))
        (rx/empty)))))

(defn update-mcp-connection-status
  ([value]
   (update-mcp-connection-status value nil))
  ([value session-id]
   (ptk/reify ::update-mcp-plugin-connection
     ptk/UpdateEvent
     (update [_ state]
       (if (get-in state [:mcp :connection-requested])
         (update state :mcp assoc
                 :connection-status value
                 :session-id session-id)
         state)))))

;; This event will arrive when the user selects disconnect on the menu
(defn user-disconnect-mcp
  []
  (ptk/reify ::user-disconnect-mcp
    ptk/UpdateEvent
    (update [_ state]
      (update state :mcp assoc
              :connection-requested false
              :connection-status "disconnected"
              :session-id nil))

    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (ptk/data-event ::disconnect)))

    ptk/EffectEvent
    (effect [_ _ _]
      (release-session-lock)
      (stop-reconnect-watcher!))))

(defn- extension-hello?
  "Checks if a window message is a browser extension's request for the
  MCP session, posted on this page by its content script."
  [event]
  (and (identical? (unchecked-get event "source") globals/window)
       (= (unchecked-get event "origin") (.-origin globals/location))
       (= "penpot-mcp-extension:hello"
          (some-> (unchecked-get event "data") (unchecked-get "type")))))

(defn extension-status
  "Returns the connection status to announce to a browser extension. The
  plugin also reports `disconnected` while it reconnects, so the
  extension, which forgets a session on `disconnected`, only hears it
  once the user has stopped the connection."
  [status connection-requested?]
  (if (and (= status "disconnected") connection-requested?)
    "connecting"
    status))

(defn- announce-session
  "Posts the MCP session of this page to a browser extension, which keeps
  this tab from being discarded."
  [status session-id]
  (.postMessage globals/window
                #js {:type "penpot-mcp:session"
                     :sessionId session-id
                     :status status}
                (.-origin globals/location)))

(defn- init-mcp-plugin
  "Waits the plugin runtime and initializes the bundled MCP plugin."
  [{:keys [token server-url local]}]
  (ptk/reify ::init-mcp-plugin
    ptk/EffectEvent
    (effect [_ _ stream]
      (let [manifest  (get-mcp-manifest cf/public-uri cf/compiled-version-tag)

            stopper-s (rx/merge
                       (rx/filter (ptk/type? ::auth/logged-out) stream)
                       (rx/filter (ptk/type? ::stop-mcp-plugin) stream)
                       (rx/filter (ptk/type? ::init) stream))

            active?   (atom true)

            ;; Whether a browser extension asked for the session; nothing is
            ;; posted on the page before that.
            announce? (atom false)

            on-message
            (fn [event]
              (when (extension-hello? event)
                (reset! announce? true)
                (let [{:keys [connection-status connection-requested session-id]} (get @st/state :mcp)]
                  (announce-session (extension-status connection-status connection-requested)
                                    session-id))))

            extension #js {:getToken (constantly token)
                           :getServerUrl #(or server-url (str cf/mcp-ws-uri))
                           :isRemote #(not local)
                           :isConnectionRequested #(and @active?
                                                        (get-in @st/state [:mcp :connection-requested]))
                           :setMcpStatus
                           (fn [status session-id]
                             (when @active?
                               (when (and (= status "connected")
                                          (get-in @st/state [:mcp :connection-requested]))
                                 (start-reconnect-watcher))
                               (st/emit! (update-mcp-connection-status status session-id))
                               (when @announce?
                                 (announce-session (extension-status status (get-in @st/state [:mcp :connection-requested]))
                                                   session-id))
                               (log/info :hint "MCP STATUS" :status status)))

                           :on
                           (fn [event cb]
                             (when-let [event
                                        (when @active?
                                          (case event
                                            "disconnect" ::disconnect
                                            "connect" ::connect
                                            nil))]

                               (->> stream
                                    (rx/filter (ptk/type? event))
                                    (rx/take-until stopper-s)
                                    (rx/subs! (fn [_] (cb))))))}]

        (->> stopper-s
             (rx/take 1)
             (rx/subs! (fn [_]
                         (reset! active? false)
                         (.removeEventListener globals/window "message" on-message)
                         (when @announce?
                           (announce-session "disconnected" nil))
                         (release-session-lock)
                         (stop-reconnect-watcher!)
                         (dp/close-plugin! default-manifest))))
        (.addEventListener globals/window "message" on-message)
        ;; A content script that said hello before this listener existed
        ;; says it again
        (.postMessage globals/window #js {:type "penpot-mcp:ready"} (.-origin globals/location))
        (dp/start-plugin! manifest #js {:mcp extension})))))

(defn- stop-mcp-plugin
  []
  (ptk/reify ::stop-mcp-plugin
    ptk/EffectEvent
    (effect [_ _ _]
      (dp/close-plugin! default-manifest))))

(defn- init-mcp-state
  [access-tokens]
  (let [token  (d/seek #(= "mcp" (:type %)) access-tokens)
        valid? (and token
                    (as-> (get token :expires-at) expires-at
                      (or (nil? expires-at)
                          (> expires-at (ct/now)))))]

    (ptk/reify ::init-mcp-state
      IDeref
      (-deref [_]
        (when valid? token))

      ptk/UpdateEvent
      (update [_ state]
        (if token
          (update state :mcp (fn [state]
                               (-> state
                                   (assoc :token (:token token))
                                   (assoc :token-id (:id token))
                                   (assoc :token-valid valid?))))
          state)))))

(defn init
  "Initialize MCP runtime. This event expects plugin runtime initialized."
  []
  (ptk/reify ::init
    ptk/UpdateEvent
    (update [_ state]
      (let [local-config (mcp-local/get-config)
            mcp-enabled? (or (some? local-config)
                             (-> state :profile :props :mcp-enabled boolean))]
        ;; A local tab must neither inherit hosted credentials nor change profile props.
        (assoc state :mcp
               {:enabled mcp-enabled?
                :local (some? local-config)
                :connection-requested false
                :connection-status "disconnected"
                :session-id nil})))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [stopper-s  (rx/merge
                        (rx/filter (ptk/type? ::auth/logged-out) stream)
                        (rx/filter (ptk/type? ::init) stream))

            mcp-state  (get state :mcp)]

        (if (:local mcp-state)
          ;; No access-token request or cross-tab preference subscription in local mode.
          ;; connect-mcp records intent before the async plugin UI becomes ready.
          (rx/of (init-mcp-plugin (assoc (mcp-local/get-config) :local true))
                 (connect-mcp))
          (->> (rx/merge
                (rx/of (du/fetch-access-tokens))

                ;; Wait until access tokens are initialized and are
                ;; setup on the state
                (->> stream
                     (rx/filter (ptk/type? ::du/access-tokens-fetched))
                     (rx/map deref)
                     (rx/take 1)
                     (rx/map init-mcp-state))

                (if (:enabled mcp-state)
                  (->> stream
                       (rx/filter (ptk/type? ::init-mcp-state))
                       (rx/take 1)
                       (rx/map deref)
                       (rx/filter some?)
                       (rx/map init-mcp-plugin))
                  (rx/empty))

                (->> mbc/stream
                     (rx/filter (mbc/type? :mcp/enable))
                     (rx/mapcat (fn [_]
                                  ;; initialize the idle plugin now that MCP is enabled
                                  (rx/of (update-mcp-status true)
                                         (init)))))

                (->> mbc/stream
                     (rx/filter (mbc/type? :mcp/disable))
                     (rx/mapcat (fn [_]
                                  (rx/of (update-mcp-status false)
                                         (user-disconnect-mcp)
                                         (stop-mcp-plugin))))))

               (rx/take-until stopper-s)))))))

(defn initialize
  "Initialize the MCP controller for each authenticated app session."
  []
  (ptk/reify ::initialize
    ptk/WatchEvent
    (watch [_ _ stream]
      (if (or (contains? cf/flags :mcp) (some? (mcp-local/get-config)))
        (->> stream
             (rx/filter #(or (ptk/type? ::du/set-profile %)
                             (ptk/type? ::auth/logged-out %)))
             (rx/map #(when (ptk/type? ::du/set-profile %)
                        (:id (deref %))))
             ;; by value: a reloaded profile can carry its id in a new uuid instance
             (rx/pipe (rxo/distinct-contiguous =))
             (rx/switch-map
              (fn [profile-id]
                (if profile-id
                  (->> (rx/from (preg/wait-for-runtime))
                       (rx/map (fn [_] (init))))
                  (rx/empty))))
             (rx/take-until (rx/filter (ptk/type? ::initialize) stream)))
        (rx/empty)))))
