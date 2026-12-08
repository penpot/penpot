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

(t/deftest local-mode-is-tab-scoped-and-survives-login
  (let [storage (js/Map.)
        written (atom [])
        window  #js {:sessionStorage #js {:setItem #(.set storage %1 %2)
                                          :getItem #(.get storage %)
                                          :removeItem #(.delete storage %)}
                     :history #js {:replaceState (fn [_ _ url] (swap! written conj url))}}]
    (with-redefs [globals/window window
                  globals/location #js {:href "https://design.penpot.app/?mcp=local&screen=auth-login"}]
      (try
        (local/initialize)
        (t/is (= {:server-url "ws://localhost:4402"} (local/get-config)))
        (t/is (= ["https://design.penpot.app/?screen=auth-login"] @written))
        (set! (.-href globals/location) "https://design.penpot.app/?screen=dashboard")
        (local/initialize)
        (t/is (some? (local/get-config)))
        ;; A fresh tab has separate storage, even with the same account.
        (.clear storage)
        (local/initialize)
        (t/is (nil? (local/get-config)))
        (set! (.-href globals/location) "https://design.penpot.app/?mcp=local")
        (local/initialize)
        (set! (.-href globals/location) "https://design.penpot.app/?mcp=default")
        (local/initialize)
        (t/is (nil? (local/get-config)))
        (finally
          (.clear storage)
          (set! (.-href globals/location) "https://design.penpot.app/")
          (local/initialize))))))

(t/deftest custom-local-endpoint-survives-login-and-clears-with-mode
  (let [storage (js/Map.)
        written (atom [])
        window  #js {:sessionStorage #js {:setItem #(.set storage %1 %2)
                                          :getItem #(.get storage %)
                                          :removeItem #(.delete storage %)}
                     :history #js {:replaceState (fn [_ _ url] (swap! written conj url))}}]
    (with-redefs [globals/window window
                  globals/location #js {:href "https://localhost:3449/?mcp=local&mcp-ws=ws%3A%2F%2Flocalhost%3A4412#dashboard"}]
      (try
        (local/initialize)
        (t/is (= {:server-url "ws://localhost:4412"} (local/get-config)))
        (t/is (= ["https://localhost:3449/#dashboard"] @written))
        (set! (.-href globals/location) "https://localhost:3449/?screen=dashboard")
        (local/initialize)
        (t/is (= {:server-url "ws://localhost:4412"} (local/get-config)))
        (set! (.-href globals/location) "https://localhost:3449/?mcp=default")
        (local/initialize)
        (t/is (nil? (local/get-config)))
        (t/is (zero? (.-size storage)))
        ;; Sessions from the first prototype retain their default endpoint.
        (.set storage local/storage-key "local")
        (set! (.-href globals/location) "https://localhost:3449/")
        (local/initialize)
        (t/is (= {:server-url "ws://localhost:4402"} (local/get-config)))
        (finally
          (.clear storage)
          (set! (.-href globals/location) "https://localhost:3449/")
          (local/initialize))))))

(t/deftest invalid-local-endpoints-do-not-fall-back-or-overwrite-storage
  (let [storage (js/Map.)
        window  #js {:sessionStorage #js {:setItem #(.set storage %1 %2)
                                          :getItem #(.get storage %)
                                          :removeItem #(.delete storage %)}
                     :history #js {:replaceState (fn [_ _ _])}}]
    (with-redefs [globals/window window globals/location #js {:href "https://localhost:3449/"}]
      (doseq [target ["https://localhost:4412" "ws://foreign.example:4412"
                      "ws://user@localhost:4412" "ws://localhost:4412/path"
                      "ws://localhost:4412/?token=x" "ws://localhost:70000"
                      "ws://localhost:0" ""]]
        (set! (.-href globals/location)
              (str "https://localhost:3449/?mcp=local&mcp-ws=" (js/encodeURIComponent target)))
        (t/is (thrown? js/Error (local/initialize)))
        (t/is (nil? (local/get-config)))
        (t/is (zero? (.-size storage)))))))

(t/deftest custom-local-endpoint-works-when-session-storage-is-disabled
  (with-redefs [globals/window #js {:sessionStorage #js {:setItem (fn [_ _] (throw (js/Error. "disabled")))}
                                    :history #js {:replaceState (fn [_ _ _])}}
                globals/location #js {:href "https://localhost:3449/?mcp=local&mcp-ws=ws%3A%2F%2Flocalhost%3A4412"}]
    (try
      (local/initialize)
      (t/is (= {:server-url "ws://localhost:4412"} (local/get-config)))
      (finally
        (set! (.-href globals/location) "https://localhost:3449/?mcp=default")
        (local/initialize)))))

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
