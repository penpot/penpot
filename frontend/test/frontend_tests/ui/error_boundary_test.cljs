;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.error-boundary-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.config :as cf]
   [app.main.refs :as refs]
   [app.main.ui.error-boundary :as eb]
   [cljs.test :as t :include-macros true]
   [goog.functions :as gfn]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(defn- match
  "A route match like the one `refs/route` holds, with `screen` as the
  screen name and `params` as the query map. `rt/match` builds a fresh
  keyword for the screen on every navigation, so the caller gets a
  different object each time — like the real one."
  [screen params]
  {:data {:name (keyword (name screen))}
   :params {:path {} :query params}
   :query-params params})

(t/deftest reset-keys-is-a-real-js-array
  ;; `react-error-boundary` reads `resetKeys` with `.length` and `.some`
  ;; inside `componentDidUpdate`. A ClojureScript vector has neither, so
  ;; passing one throws `some is not a function` the first time the
  ;; boundary is in error state and the route changes.
  (t/is (array? (eb/reset-keys nil)))
  (t/is (array? (eb/reset-keys (match :workspace {})))))

(t/deftest reset-keys-holds-the-screen-name
  (t/is (= "workspace"
           (aget (eb/reset-keys (match :workspace {:team-id "team-1"})) 0)))
  ;; `app` renders `page*` only once a route exists, so the first render
  ;; has no match yet. The boundary has to get through that and reset
  ;; when the first screen arrives.
  (t/is (nil? (aget (eb/reset-keys nil) 0))))

(t/deftest reset-keys-ignores-params-of-the-same-screen
  ;; A param change on the same screen is not a new screen. Replaying
  ;; the screen that just crashed is the one thing to avoid, so the
  ;; entries the library compares with `Object.is` must stay put when
  ;; only params move — even though the route map, and the keyword in
  ;; it, are fresh objects on every navigation.
  (let [a (eb/reset-keys (match :workspace {:team-id "team-1"}))
        b (eb/reset-keys (match :workspace {:team-id "team-2"}))]
    (t/is (= (alength a) (alength b)))
    (t/is (identical? (aget a 0) (aget b 0)))))

(t/deftest reset-keys-changes-when-the-screen-changes
  ;; This is what lets every exit from the error page work: each of them
  ;; only navigates, and none of them reaches `reset-error-boundary`.
  (let [a (eb/reset-keys (match :workspace {:team-id "team-1"}))
        b (eb/reset-keys (match :dashboard-recent {}))]
    (t/is (= (alength a) (alength b)))
    (t/is (not (identical? (aget a 0) (aget b 0))))))

(defn- render-error
  [error]
  (let [window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        container (.getElementById (.-document window) "root")
        caught    (atom [])
        reloads   (atom [])
        root      (rdc/createRoot container #js {:onCaughtError #(swap! caught conj %1)})
        previous  (.-window js/globalThis)
        child     (fn [] (throw error))
        fallback  (fn [_] (mf/html [:div "fallback"]))]
    (set! (.-window js/globalThis) window)
    (try
      (with-redefs [refs/route          (l/atom nil)
                    gfn/debounce        (fn [f _] f)
                    cf/throttled-reload (fn [& args] (swap! reloads conj args))]
        (rd/flushSync
         #(.render root (mf/element eb/error-boundary*
                                    #js {:fallback fallback
                                         :children (mf/element child)})))
        {:caught @caught :reloads @reloads :markup (.-innerHTML container)})
      (finally
        (rd/flushSync #(.unmount root))
        (.close window)
        (set! (.-window js/globalThis) previous)))))

(t/deftest extension-dynamic-import-error-does-not-reload
  (let [error (js/TypeError. "Failed to fetch dynamically imported module")]
    (set! (.-stack error) "TypeError\n    at load (chrome-extension://abc/script.js:1:1)")
    (let [{:keys [caught reloads markup]} (render-error error)]
      (t/is (= [error] caught))
      (t/is (= "<div>fallback</div>" markup))
      (t/is (empty? reloads)))))

(t/deftest application-dynamic-import-error-reloads
  (let [error (js/TypeError. "Failed to fetch dynamically imported module")]
    (set! (.-stack error) "TypeError\n    at load (https://example.com/js/app.js:1:1)")
    (let [{:keys [caught reloads markup]} (render-error error)]
      (t/is (= [error] caught))
      (t/is (= "<div>fallback</div>" markup))
      (t/is (= [[:reason (.-message error)]] (mapv vec reloads))))))
