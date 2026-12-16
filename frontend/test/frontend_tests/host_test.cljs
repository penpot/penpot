;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.host-test
  (:require
   [app.common.uuid :as uuid]
   [app.main.host :as host]
   [app.main.mcp-local :as local]
   [app.main.store :as st]
   [app.util.globals :as globals]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [potok.v2.core :as ptk]))

(defn- with-tab
  "Simulates navigation within one tab, retaining its session storage."
  [run]
  (let [storage (js/Map.)
        window  #js {:sessionStorage #js {:setItem #(.set storage %1 %2)
                                          :getItem #(.get storage %)
                                          :removeItem #(.delete storage %)}
                     :history #js {:replaceState (fn [_ _ url] (set! (.-href globals/location) url))}}]
    (with-redefs [globals/window window globals/location #js {}]
      (letfn [(navigate [path]
                (set! (.-href globals/location) (str "https://design.penpot.app/" path))
                (local/initialize)
                (local/get-config))]
        (try
          (run navigate storage)
          (finally
            (navigate "?mcp=default")))))))

(t/deftest local-mode-is-tab-scoped-and-survives-login
  (with-tab
    (fn [navigate storage]
      (t/is (= {:server-url "ws://localhost:4402"} (navigate "?mcp=local&screen=auth-login")))
      (t/is (= "https://design.penpot.app/?screen=auth-login" (.-href globals/location)))
      (t/is (some? (navigate "?screen=dashboard")))
      ;; A fresh tab has separate storage, even with the same account.
      (.clear storage)
      (t/is (nil? (navigate ""))))))

(t/deftest custom-local-endpoint-survives-login-and-clears-with-mode
  (with-tab
    (fn [navigate storage]
      (let [config {:server-url "ws://localhost:4412"}]
        (t/is (= config (navigate "?mcp=local&mcp-ws=ws%3A%2F%2Flocalhost%3A4412#dashboard")))
        (t/is (= "https://design.penpot.app/#dashboard" (.-href globals/location)))
        (t/is (= config (navigate "?screen=dashboard")))
        (t/is (nil? (navigate "?mcp=default")))
        (t/is (nil? (navigate ""))))
      ;; Older tabs stored the mode instead of the resolved URL.
      (.set storage local/storage-key "local")
      (t/is (= {:server-url "ws://localhost:4402"} (navigate ""))))))

(t/deftest invalid-local-endpoints-do-not-fall-back-or-overwrite-storage
  (with-tab
    (fn [navigate storage]
      (doseq [target ["https://localhost:4412" "ws://foreign.example:4412"
                      "ws://user@localhost:4412" "ws://localhost:4412/path"
                      "ws://localhost:4412/?token=x" "ws://localhost:70000"
                      "ws://localhost:0" ""]]
        (navigate "?mcp=local")
        (t/is (thrown? js/Error (navigate (str "?mcp=local&mcp-ws=" (js/encodeURIComponent target)))))
        (t/is (nil? (local/get-config)))
        (t/is (= "ws://localhost:4402" (.get storage local/storage-key)))))))

(t/deftest custom-local-endpoint-works-when-session-storage-is-disabled
  (with-tab
    (fn [navigate _]
      (set! (.-setItem (.-sessionStorage globals/window)) (fn [_ _] (throw (js/Error. "disabled"))))
      (t/is (= {:server-url "ws://localhost:4412"} (navigate "?mcp=local&mcp-ws=ws%3A%2F%2Flocalhost%3A4412"))))))

(t/deftest host-api-reports-auth-without-plugin-and-returns-detached-data
  (let [state  (atom {})
        stream (rx/subject)
        window #js {:dispatchEvent (fn [_])}
        seen   (atom [])]
    (with-redefs [st/state state st/stream stream globals/window window]
      (host/initialize)
      (let [api         (unchecked-get window "penpotHost")
            unsubscribe (.subscribe api #(swap! seen conj (js->clj % :keywordize-keys true)))]
        (try
          (t/is (= "checking" (:authentication (last @seen))))
          (rx/push! stream (ptk/data-event :app.main.data.profile/profile-fetched {:id uuid/zero}))
          (t/is (= "login-required" (:authentication (last @seen))))
          (rx/push! stream (ptk/data-event :app.main.data.profile/set-profile {:id (uuid/next)}))
          (t/is (= "authenticated" (:authentication (last @seen))))
          (swap! state assoc :mcp {:connection-status "error" :token "secret" :session-id "tab"})
          (t/is (= "authenticated" (:authentication (last @seen))))
          (t/is (= {:status "error" :sessionId "tab"} (:mcp (last @seen))))
          (let [snapshot (.getStatus api)]
            (set! (.-status (.-mcp snapshot)) "forged")
            (t/is (= "error" (.-status (.-mcp (.getStatus api))))))
          (rx/push! stream (ptk/data-event :app.main.data.auth/logged-out))
          (t/is (= "login-required" (:authentication (last @seen))))
          (unsubscribe)
          (let [count-before (count @seen)]
            (swap! state assoc :mcp {:connection-status "connected"})
            (t/is (= count-before (count @seen))))
          (finally
            (unsubscribe)
            (remove-watch state :app.main.host/status)
            (rx/end! stream)
            ;; Leave module state clean for other tests.
            (reset! @#'host/authentication "checking")))))))
