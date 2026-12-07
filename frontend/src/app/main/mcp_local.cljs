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

(defn initialize
  "Consumes ?mcp=local before routing/login and retains the override in this
  tab's sessionStorage. ?mcp=default explicitly clears it. The prototype
  deliberately accepts no arbitrary WebSocket URL from navigation parameters."
  []
  (let [url   (js/URL. (.-href globals/location))
        mode  (.get (.-searchParams url) "mcp")
        store (.-sessionStorage globals/window)]
    (try
      (case mode
        "local" (.setItem store storage-key "local")
        "default" (.removeItem store storage-key)
        nil)
      (reset! configuration
              (when (= "local" (.getItem store storage-key))
                {:server-url default-server-url}))
      (catch :default _
        ;; Storage may be disabled. Honour explicit activation for this load.
        (reset! configuration
                (when (= mode "local") {:server-url default-server-url}))))
    (when (#{"local" "default"} mode)
      (.delete (.-searchParams url) "mcp")
      (.replaceState (.-history globals/window) nil "" (str url)))))
