;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-mcp-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.plugins :as dp]
   [app.main.data.profile :as du]
   [app.main.data.workspace.mcp :as mcp]
   [app.main.mcp-local :as local]
   [app.plugins.register :as preg]
   [app.util.globals :as globals]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as a]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(t/deftest ^:async test-initialize-once-per-authenticated-session
  (let [stream (rx/subject)
        events (atom [])
        profile {:id (uuid/next)}]
    (await
     (mock/with-mocks*
       {cf/flags #{:mcp}
        preg/wait-for-runtime (fn [] (js/Promise.resolve true))}
       (let [subscription (rx/subs! #(swap! events conj (ptk/type %))
                                    (ptk/watch (mcp/initialize) {} stream))]
         (try
           (rx/push! stream (du/set-profile profile))
           (await (a/wait-for #(= 1 (count @events)) "init event after login"))
           (rx/push! stream (du/set-profile profile))
           (rx/push! stream (ptk/data-event :app.main.data.workspace/finalize-workspace))
           (await (a/settle))
           (t/is (= [:app.main.data.workspace.mcp/init] @events))
           (rx/push! stream (ptk/data-event :app.main.data.auth/logged-out))
           (rx/push! stream (du/set-profile profile))
           (await (a/wait-for #(= 2 (count @events)) "init event after re-login"))
           (t/is (= [:app.main.data.workspace.mcp/init
                     :app.main.data.workspace.mcp/init] @events))
           (finally
             (rx/dispose! subscription)
             (rx/end! stream))))))))

(t/deftest ^:async test-initialize-ignores-reloaded-profile
  (let [stream   (rx/subject)
        events   (atom [])
        id       (uuid/next)
        ;; equal id in a distinct instance, as a decode after the uuid cache is cleared
        reloaded (uuid/uuid (str id))]
    (t/is (not (identical? id reloaded)))
    (await
     (mock/with-mocks*
       {cf/flags #{:mcp}
        preg/wait-for-runtime (fn [] (js/Promise.resolve true))}
       (let [subscription (rx/subs! #(swap! events conj (ptk/type %))
                                    (ptk/watch (mcp/initialize) {} stream))]
         (try
           (rx/push! stream (du/set-profile {:id id}))
           (await (a/wait-for #(= 1 (count @events))))
           (rx/push! stream (du/set-profile {:id reloaded}))
           (await (a/settle))
           (t/is (= [:app.main.data.workspace.mcp/init] @events))
           (finally
             (rx/dispose! subscription)
             (rx/end! stream))))))))

(t/deftest ^:async test-mcp-control-visibility
  (doseq [[description flags mcp-state menu? controls?]
          [["local mode without hosted MCP or token"
            #{} {:enabled true :local true} true true]
           ["local mode ignores an expired hosted token"
            #{:mcp} {:enabled true :local true :token-valid false} true true]
           ["disabled local runtime"
            #{} {:enabled false :local true} true false]
           ["hosted mode with valid credentials"
            #{:mcp} {:enabled true :token-valid true} true true]
           ["hosted mode without credentials"
            #{:mcp} {:enabled true} true false]
           ["hosted mode with an expired token"
            #{:mcp} {:enabled true :token-valid false} true false]
           ["hosted setup remains available before enabling MCP"
            #{:mcp} {:enabled false :token-valid true} true false]
           ["hosted feature disabled despite stored credentials"
            #{} {:enabled true :token-valid true} false false]
           ["no MCP configuration"
            #{} nil false false]]]
    (t/testing description
      (await
       (mock/with-mocks*
         {cf/flags flags}
         (t/is (= menu? (mcp/menu-visible? mcp-state)))
         (t/is (= controls? (mcp/connection-controls-visible? mcp-state))))))))

(t/deftest ^:async test-local-controls-remain-visible-after-disconnect
  (await
   (mock/with-mocks*
     {cf/flags #{}}
     (let [initial      {:mcp {:enabled true :local true}}
           connecting   (ptk/update (mcp/connect-mcp) initial)
           connected    (ptk/update (mcp/update-mcp-connection-status "connected" "local-session")
                                    connecting)
           disconnected (ptk/update (mcp/user-disconnect-mcp) connected)]
       (t/is (= "connected" (get-in connected [:mcp :connection-status])))
       (t/is (= "local-session" (get-in connected [:mcp :session-id])))
       (t/is (= "disconnected" (get-in disconnected [:mcp :connection-status])))
       (t/is (nil? (get-in disconnected [:mcp :session-id])))
       (doseq [state [initial connecting connected disconnected]]
         (t/is (mcp/connection-controls-visible? (:mcp state))))))))

(t/deftest test-update-mcp-status
  (t/testing "enables MCP in profile props and mcp state"
    (let [state  {:profile {:props {:mcp-enabled false}} :mcp {}}
          result (ptk/update (mcp/update-mcp-status true) state)]
      (t/is (true? (get-in result [:profile :props :mcp-enabled])))
      (t/is (true? (get-in result [:mcp :enabled])))))

  (t/testing "disables MCP in profile props and mcp state"
    (let [state  {:profile {:props {:mcp-enabled true}} :mcp {:enabled true}}
          result (ptk/update (mcp/update-mcp-status false) state)]
      (t/is (false? (get-in result [:profile :props :mcp-enabled])))
      (t/is (false? (get-in result [:mcp :enabled]))))))

(t/deftest test-extension-status
  (t/testing "keeps a session the plugin is reconnecting"
    (t/is (= "connecting" (mcp/extension-status "disconnected" true))))

  (t/testing "reports the disconnect once the user has stopped the connection"
    (t/is (= "disconnected" (mcp/extension-status "disconnected" false)))
    (t/is (= "disconnected" (mcp/extension-status "disconnected" nil))))

  (t/testing "passes other statuses through"
    (t/is (= "connected" (mcp/extension-status "connected" true)))
    (t/is (= "error" (mcp/extension-status "error" true)))))

(t/deftest test-update-mcp-connection-status
  (t/testing "sets connection status to connected"
    (let [state  {:mcp {:connection-requested true :connection-status "disconnected"}}
          result (ptk/update (mcp/update-mcp-connection-status "connected") state)]
      (t/is (= "connected" (get-in result [:mcp :connection-status])))))

  (t/testing "sets connection status to disconnected"
    (let [state  {:mcp {:connection-requested true :connection-status "connected"}}
          result (ptk/update (mcp/update-mcp-connection-status "disconnected") state)]
      (t/is (= "disconnected" (get-in result [:mcp :connection-status]))))))

(t/deftest test-init-sets-enabled
  (t/testing "init sets :mcp :enabled to true when profile has mcp-enabled"
    (let [state  {:mcp {} :profile {:props {:mcp-enabled true}}}
          result (ptk/update (mcp/init) state)]
      (t/is (true? (get-in result [:mcp :enabled])))))

  (t/testing "init sets :mcp :enabled to false when profile has mcp-disabled"
    (let [state  {:mcp {:enabled true} :profile {:props {:mcp-enabled false}}}
          result (ptk/update (mcp/init) state)]
      (t/is (false? (get-in result [:mcp :enabled])))))

  (t/testing "init sets :mcp :enabled to false when profile has no mcp-enabled prop"
    (let [state  {:mcp {:enabled true} :profile {:props {}}}
          result (ptk/update (mcp/init) state)]
      (t/is (false? (get-in result [:mcp :enabled]))))))

(t/deftest test-init-mcp-state
  (let [token-id (uuid/next)]
    (t/testing "with valid MCP token (future expiration)"
      (let [future-date (ct/plus (ct/now) #js {:hours 24})
            tokens      [{:id token-id :type "mcp" :token "abc123" :expires-at future-date}]
            event       (#'mcp/init-mcp-state tokens)
            state       {:mcp {}}
            result      (ptk/update event state)]
        (t/is (= "abc123" (get-in result [:mcp :token])))
        (t/is (= token-id (get-in result [:mcp :token-id])))
        (t/is (true? (get-in result [:mcp :token-valid])))
        ;; deref should return the token when valid
        (t/is (some? @event))))

    (t/testing "with MCP token with no expiration"
      (let [tokens [{:id token-id :type "mcp" :token "abc123" :expires-at nil}]
            event  (#'mcp/init-mcp-state tokens)
            state  {:mcp {}}
            result (ptk/update event state)]
        (t/is (= "abc123" (get-in result [:mcp :token])))
        (t/is (true? (get-in result [:mcp :token-valid])))
        (t/is (some? @event))))

    (t/testing "with expired MCP token"
      (let [past-date (ct/minus (ct/now) #js {:hours 24})
            tokens    [{:id token-id :type "mcp" :token "abc123" :expires-at past-date}]
            event     (#'mcp/init-mcp-state tokens)
            state     {:mcp {}}
            result    (ptk/update event state)]
        (t/is (= "abc123" (get-in result [:mcp :token])))
        (t/is (false? (get-in result [:mcp :token-valid])))
        ;; deref should return nil when token is expired
        (t/is (nil? @event))))

    (t/testing "with no MCP token"
      (let [tokens [{:id token-id :type nil :token "regular-token"}]
            event  (#'mcp/init-mcp-state tokens)
            state  {:mcp {:existing "data"}}
            result (ptk/update event state)]
        ;; state should be unchanged when no MCP token exists
        (t/is (= {:mcp {:existing "data"}} result))
        (t/is (nil? @event))))

    (t/testing "with mixed tokens finds MCP token"
      (let [regular-id (uuid/next)
            mcp-id     (uuid/next)
            tokens     [{:id regular-id :type nil :token "regular"}
                        {:id mcp-id :type "mcp" :token "mcp-token" :expires-at nil}]
            event      (#'mcp/init-mcp-state tokens)
            result     (ptk/update event {:mcp {}})]
        (t/is (= "mcp-token" (get-in result [:mcp :token])))
        (t/is (= mcp-id (get-in result [:mcp :token-id])))))))

(t/deftest test-delete-access-token-optimistic-update
  (let [token-1 {:id (uuid/next) :name "token-1"}
        token-2 {:id (uuid/next) :name "token-2"}
        token-3 {:id (uuid/next) :name "token-3"}]

    (t/testing "removes token from :access-tokens optimistically"
      (let [state  {:access-tokens [token-1 token-2 token-3]}
            event  (du/delete-access-token {:id (:id token-2)})
            result (ptk/update event state)]
        (t/is (= 2 (count (:access-tokens result))))
        (t/is (= [token-1 token-3] (:access-tokens result)))))

    (t/testing "state unchanged when token id not found"
      (let [state  {:access-tokens [token-1 token-2]}
            event  (du/delete-access-token {:id (uuid/next)})
            result (ptk/update event state)]
        (t/is (= 2 (count (:access-tokens result))))))))

(t/deftest ^:async test-enable-does-not-connect
  (let [events (atom [])]
    (await (a/observe (ptk/watch (mcp/update-mcp-status true) {} (rx/empty))
                      :on-next #(swap! events conj %)))
    (t/is (empty? @events))))

(t/deftest ^:async test-connect-is-local
  (let [event  (mcp/connect-mcp)
        state  (ptk/update event {:mcp {:enabled true :token-valid true}})
        events (atom [])]
    (t/is (true? (get-in state [:mcp :connection-requested])))
    (await (a/observe (ptk/watch event state (rx/empty))
                      :on-next #(swap! events conj (ptk/type %))))
    (t/is (= [:app.main.data.workspace.mcp/connect] @events))))

(defn- connect
  "Runs the effect of a connection request made with the given MCP state."
  [mcp-state]
  (let [event (mcp/connect-mcp)]
    (ptk/effect event (ptk/update event {:mcp mcp-state}) nil)))

(t/deftest ^:async test-session-lock-follows-connection-request
  (let [requests (atom [])
        released (atom 0)
        locks    #js {:request (fn [lock-name options callback]
                                 (swap! requests conj [lock-name (.-mode options)])
                                 (.then (callback nil) #(swap! released inc)))}]
    (await
     (mock/with-mocks*
       {globals/navigator #js {:locks locks}}
       (connect {:enabled false})
       (t/is (empty? @requests))
       (connect {:enabled true :token-valid true})
       (connect {:enabled true :token-valid true})
       (t/is (= [["penpot-mcp-session" "shared"]] @requests))
       (ptk/effect (mcp/user-disconnect-mcp) nil nil)
       (await (a/settle))
       (t/is (= 1 @released))
       (ptk/effect (mcp/user-disconnect-mcp) nil nil)
       (await (a/settle))
       (t/is (= 1 @released))))))

(t/deftest ^:async test-session-lock-retried-after-failed-request
  (let [requests (atom 0)
        locks    #js {:request (fn [_ _ _]
                                 (swap! requests inc)
                                 (js/Promise.reject (js/Error. "lock request denied")))}]
    (await
     (mock/with-mocks*
       {globals/navigator #js {:locks locks}}
       (connect {:enabled true :token-valid true})
       (await (a/settle))
       (connect {:enabled true :token-valid true})
       (await (a/settle))
       (t/is (= 2 @requests))))))

(t/deftest test-disconnect-clears-connection-intent
  (let [state  {:mcp {:connection-requested true
                      :connection-status "connecting"
                      :session-id "pq3gxqddgj"}}
        result (ptk/update (mcp/user-disconnect-mcp) state)]
    (t/is (false? (get-in result [:mcp :connection-requested])))
    (t/is (= "disconnected" (get-in result [:mcp :connection-status])))
    (t/is (nil? (get-in result [:mcp :session-id])))))

(t/deftest test-init-clears-previous-app-connection
  (let [state  {:profile {:props {:mcp-enabled true}}
                :mcp {:connection-requested true
                      :connection-status "connected"
                      :session-id "pq3gxqddgj"}}
        result (ptk/update (mcp/init) state)]
    (t/is (false? (get-in result [:mcp :connection-requested])))
    (t/is (= "disconnected" (get-in result [:mcp :connection-status])))
    (t/is (nil? (get-in result [:mcp :session-id])))))

(t/deftest test-late-status-cannot-reconnect
  (let [state {:mcp {:connection-requested false :connection-status "disconnected"}}]
    (t/is (= state (ptk/update (mcp/update-mcp-connection-status "connected") state)))))

(t/deftest test-mcp-manifest-versioned-by-build
  (let [old-manifest (#'mcp/get-mcp-manifest "https://example.test/penpot/" "2.19.5-build")
        new-manifest (#'mcp/get-mcp-manifest "https://example.test/penpot/" "2.20.0-build")]
    (t/is (string? (:url new-manifest)))
    (t/is (string? (:code new-manifest)))
    (t/is (= "https://example.test/penpot/plugins/mcp/" (:host new-manifest)))
    (t/is (= "https://example.test/penpot/plugins/mcp/manifest.json?version=2.20.0-build" (:url new-manifest)))
    (t/is (= "plugin.js?version=2.19.5-build" (:code old-manifest)))
    (t/is (= "plugin.js?version=2.20.0-build" (:code new-manifest)))))

(t/deftest test-mcp-manifest-encodes-build-tag
  (let [manifest (#'mcp/get-mcp-manifest "https://example.test/" "build&other=1")]
    (t/is (= "plugin.js?version=build%26other%3D1" (:code manifest)))))

(t/deftest test-mcp-manifest-versions-default-code
  (with-redefs [mcp/default-manifest (assoc @#'mcp/default-manifest :code "custom.js")]
    (let [manifest (#'mcp/get-mcp-manifest "https://example.test/" "build")]
      (t/is (= "custom.js?version=build" (:code manifest))))))

(t/deftest test-plugin-callbacks-stop-with-app-session
  (doseq [stop-event [:app.main.data.auth/logged-out
                      :app.main.data.workspace.mcp/init]]
    (let [stream    (rx/subject)
          extension (atom nil)
          calls     (atom 0)
          closed    (atom 0)]
      (with-redefs [dp/start-plugin! (fn [_ ^js extensions]
                                       (reset! extension (.-mcp extensions)))
                    dp/close-plugin! (fn [_] (swap! closed inc))]
        (ptk/effect (#'mcp/init-mcp-plugin {:token "test-token"}) nil stream)
        (.on ^js @extension "connect" #(swap! calls inc))
        (rx/push! stream (ptk/data-event :app.main.data.workspace.mcp/connect))
        (t/is (= 1 @calls))
        (rx/push! stream (ptk/data-event :app.main.data.workspace/finalize-workspace))
        (t/is (zero? @closed))
        (rx/push! stream (ptk/data-event stop-event))
        (t/is (= 1 @closed))
        (t/is (false? (.isConnectionRequested ^js @extension)))
        (.on ^js @extension "connect" #(swap! calls inc))
        (rx/push! stream (ptk/data-event :app.main.data.workspace.mcp/connect))
        (t/is (= 1 @calls))
        (rx/end! stream)))))

(t/deftest ^:async test-local-init-does-not-fetch-tokens-or-change-profile
  (let [stream  (rx/subject)
        events  (atom [])
        profile {:props {:mcp-enabled false}}]
    (await
     (mock/with-mocks*
       {local/get-config (fn [] {:server-url "ws://localhost:4402"})}
       (let [event (mcp/init)
             state (ptk/update event {:profile profile
                                      :mcp {:token "hosted-secret" :token-valid true}})]
         (t/is (= profile (:profile state)))
         (t/is (true? (get-in state [:mcp :local])))
         (t/is (nil? (get-in state [:mcp :token])))
         (await (a/observe (ptk/watch event state stream)
                           :on-next #(swap! events conj (ptk/type %))))
         (t/is (= [:app.main.data.workspace.mcp/init-mcp-plugin
                   :app.main.data.workspace.mcp/connect-mcp] @events))
         (t/is (true? (get-in (ptk/update (mcp/connect-mcp) state)
                              [:mcp :connection-requested]))))))
    (rx/end! stream)))

(t/deftest ^:async test-local-init-without-hosted-mcp-feature
  (let [stream (rx/subject)
        events (atom [])]
    (await
     (mock/with-mocks*
       {cf/flags #{}
        local/get-config (fn [] {:server-url "ws://localhost:4402"})
        preg/wait-for-runtime (fn [] (js/Promise.resolve true))}
       (let [subscription (rx/subs! #(swap! events conj (ptk/type %))
                                    (ptk/watch (mcp/initialize) {} stream))]
         (try
           (rx/push! stream (du/set-profile {:id (uuid/next)}))
           (await (a/wait-for #(= 1 (count @events))))
           (t/is (= [:app.main.data.workspace.mcp/init] @events))
           (finally
             (rx/dispose! subscription)
             (rx/end! stream))))))))
