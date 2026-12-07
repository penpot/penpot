;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-search-test
  "The dashboard search page passes the team resolved for the route to the
  search event. The event must not read `:current-team-id`: in the commit
  that rebuilds the dashboard subtree, the cleanup of `finalize-team`
  clears it before the child mount effects run."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.common.uuid :as uuid]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.dashboard.search :as search]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(defn- next-immediate
  "Resolves after the tasks React's scheduler queued with `setImmediate`
  so far have run."
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- ^:async mounted-search-calls
  "Mounts `search-page*` for `team` and resolves to the `search-files`
  calls the page produces. Restores the store and the jsdom globals
  before resolving.

  The page emits into the real store, so the test covers the page, the
  event and its watch. jsdom has no `ResizeObserver`, so the grid width
  hook receives an empty resize stream. The result store is emptied for
  the mount so the page only renders the searching placeholder."
  [team]
  (let [calls     (atom [])
        original  @st/state
        window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        document  (.-document window)
        container (.getElementById document "root")
        root      (rdc/createRoot container)
        prev-win  (.-window js/globalThis)
        prev-doc  (.-document js/globalThis)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (reset! st/state {})
    (try
      (let [result (await
                    (mock/with-mocks*
                      {rp/cmd! (mock/stub (fn [cmd params]
                                            (swap! calls conj [cmd params])
                                            (rx/of [])))
                       wapi/observe-resize (mock/stub (fn [_] (rx/empty)))}
                      (rd/flushSync
                       (fn []
                         (.render root (mf/element search/search-page*
                                                   #js {:team team :searchTerm "logo"}))))
                      (await (async/wait-for #(seq @calls) "the page requests the search"))
                      (rd/flushSync #(.unmount root))
                      @calls))]
        ;; react-dom reads the global `window` again from its scheduler,
        ;; so it stays installed until that turn has run.
        (await (next-immediate))
        result)
      (finally
        (reset! st/state original)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)
        (.close window)))))

(t/deftest ^:async the-search-page-passes-the-team-id-from-its-props
  (let [team-id (uuid/next)
        team    {:id team-id :name "Team" :is-default false}
        calls   (await (mounted-search-calls team))]
    (t/is (= [[:search-files {:team-id team-id :search-term "logo"}]] calls))))
