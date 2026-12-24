;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.host
  "Read-only, host-neutral status API. Available independently of MCP/login;
  native hosts adapt this API to their own transport without access to the store."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.helpers :as dsh]
   [app.main.data.profile :as profile]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.util.globals :as globals]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defonce ^:private authentication (atom "checking"))
(defonce ^:private listeners (atom #{}))
(defonce ^:private last-status (atom nil))
(defonce ^:private subscription (atom nil))

(defn get-status
  "Projects only public status fields; never returns profiles, tokens or store
  objects. The immutable projection is converted afresh for each JS consumer."
  [state auth-status]
  (let [file-id (when (= :workspace (rt/lookup-name state))
                  (uuid/parse* (:file-id (rt/get-params state))))
        ready?  (and file-id
                     (nil? (:exception state))
                     (= file-id (:current-file-id state) (:workspace-ready state))
                     (some? (:current-page-id state))
                     (some? (dsh/lookup-page state file-id (:current-page-id state))))]
    {:version 1
     :authentication auth-status
     :application (if (:exception state) "error" "ready")
     :mcp {:status (get-in state [:mcp :connection-status] "disconnected")
           :sessionId (get-in state [:mcp :session-id])}
     :workspace {:status (cond ready? "ready" file-id "loading" :else "none")
                 :fileId (some-> file-id str)
                 :fileName (when file-id (:name (dsh/lookup-file state file-id)))}}))

(defn- notify-listener
  [callback status]
  (try
    (callback (clj->js status))
    ;; A host callback must not break editor state updates or other subscribers.
    (catch :default cause
      (js/console.error "Penpot host status subscriber failed" cause))))

(defn- publish
  []
  (let [status (get-status @st/state @authentication)]
    (when (not= status @last-status)
      (reset! last-status status)
      (doseq [callback @listeners]
        (notify-listener callback status)))))

(defn- subscribe
  [callback]
  (when-not (fn? callback)
    (throw (js/TypeError. "Expected a status callback")))
  (swap! listeners conj callback)
  ;; Immediate delivery avoids a race between reading and subscribing.
  (notify-listener callback (get-status @st/state @authentication))
  (fn []
    (swap! listeners disj callback)
    nil))

(defn initialize
  "Installs window.penpotHost with getStatus/subscribe. Auth is learned from
  verified profile events, never from cached cookies or route appearance."
  []
  (when-let [previous @subscription]
    (rx/dispose! previous))
  (reset! subscription
          (->> st/stream
               (rx/subs!
                (fn [event]
                  (cond
                    (or (profile/profile-fetched? event)
                        (ptk/type? :app.main.data.profile/set-profile event))
                    (reset! authentication
                            (if (profile/is-authenticated? @event)
                              "authenticated"
                              "login-required"))

                    (ptk/type? :app.main.data.auth/logged-out event)
                    (reset! authentication "login-required"))
                  (publish)))))
  (add-watch st/state ::status (fn [_ _ _ _] (publish)))
  (unchecked-set globals/window "penpotHost"
                 (js/Object.freeze
                  #js {:getStatus #(clj->js (get-status @st/state @authentication))
                       :subscribe subscribe}))
  (publish)
  ;; Hosts can subscribe without polling, even when they attach before app init.
  (.dispatchEvent globals/window (js/Event. "penpot-host-ready")))
