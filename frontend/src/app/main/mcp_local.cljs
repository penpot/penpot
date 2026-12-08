;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.mcp-local
  "Tab-local MCP configuration. Never writes profile or shared browser settings."
  (:require
   [app.util.globals :as globals]))

(def storage-key "penpot:mcp-local")
(def default-server-url "ws://localhost:4402")

(defonce ^:private configuration (atom nil))

(defn get-config
  "Returns the local override, or nil for ordinary hosted MCP behaviour."
  []
  @configuration)

(defn- get-server-url
  "Validates a local-mode endpoint before it can override the plugin target."
  [value]
  (let [url (js/URL. value)]
    (when-not (and (#{"ws:" "wss:"} (.-protocol url))
                   (#{"localhost" "127.0.0.1" "[::1]"} (.-hostname url))
                   (not= "0" (.-port url))
                   (= "/" (.-pathname url))
                   (= "" (.-search url) (.-hash url) (.-username url) (.-password url)))
      (throw (js/Error. "Local MCP requires a loopback WebSocket URL with a valid port and no credentials, path, query or fragment.")))
    (.-origin url)))

(defn initialize
  "Consumes ?mcp=local and optional mcp-ws before routing/login. Retains the
  endpoint in tab-local sessionStorage; ?mcp=default clears the override."
  []
  ;; Invalid explicit configuration must not leave a previous target active.
  (reset! configuration nil)
  (let [url      (js/URL. (.-href globals/location))
        mode     (.get (.-searchParams url) "mcp")
        explicit (when (= mode "local")
                   (get-server-url (or (.get (.-searchParams url) "mcp-ws")
                                       default-server-url)))
        stored   (try
                   (let [store (.-sessionStorage globals/window)]
                     (case mode
                       "local" (.setItem store storage-key explicit)
                       "default" (.removeItem store storage-key)
                       nil)
                     (.getItem store storage-key))
                   (catch :default _
                     ;; Storage may be disabled; explicit activation still works for this load.
                     nil))
        target   (case mode
                   "local" explicit
                   "default" nil
                   (when (some? stored)
                     (get-server-url (if (= stored "local") default-server-url stored))))]
    (reset! configuration (when target {:server-url target}))
    (when (#{"local" "default"} mode)
      (.delete (.-searchParams url) "mcp")
      (.delete (.-searchParams url) "mcp-ws")
      (.replaceState (.-history globals/window) nil "" (str url)))))
