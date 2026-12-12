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
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(defn- next-immediate
  "Resolves after the tasks React's scheduler queued with `setImmediate`
  so far have run."
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- ^:async mounted-search-calls
  "Mounts `search-page*` for `team` and resolves to the `search-files`
  calls the page produces, plus the global event buffer before and after.

  The page emits into a local Potok store, so the global store's event
  buffer for error reports is not touched. The result store is emptied for
  the mount so the page only renders the searching placeholder, and jsdom
  has no `ResizeObserver`, so the grid width hook receives an empty resize
  stream. The root always unmounts, and the stores and the jsdom globals
  are restored before resolving."
  [team]
  (let [calls         (atom [[:unrelated {}]])
        local-store   (ptk/store {:state {}})
        original      st/state
        original-data @original
        events-before @st/last-events
        window        (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        document      (.-document window)
        container     (.getElementById document "root")
        root          (rdc/createRoot container)
        prev-win      (.-window js/globalThis)
        prev-doc      (.-document js/globalThis)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (reset! original {})
    (set! st/state local-store)
    (try
      (let [result (await
                    (mock/with-mocks*
                      {rp/cmd! (mock/stub (fn [cmd params]
                                            (swap! calls conj [cmd params])
                                            (rx/of [])))
                       wapi/observe-resize (mock/stub (fn [_] (rx/empty)))}
                      (try
                        (rd/flushSync
                         (fn []
                           (.render root (mf/element search/search-page*
                                                     #js {:team team :searchTerm "logo"}))))
                        (await (async/wait-for #(some (fn [[cmd _]] (= cmd :search-files)) @calls)
                                               "the page requests the search"))
                        (filterv #(= :search-files (first %)) @calls)
                        (finally
                          (rd/flushSync #(.unmount root))))))]
        ;; react-dom reads the global `window` again from its scheduler,
        ;; so it stays installed until that turn has run.
        (await (next-immediate))
        {:calls result
         :events-before events-before
         :events-after @st/last-events})
      (finally
        (set! st/state original)
        (reset! original original-data)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)
        (.close window)))))

(t/deftest ^:async the-search-page-passes-the-team-id-from-its-props
  (let [team-id (uuid/next)
        team    {:id team-id :name "Team" :is-default false}
        {:keys [calls events-before events-after]}
        (await (mounted-search-calls team))]
    (t/is (= [[:search-files {:team-id team-id :search-term "logo"}]] calls))
    (t/is (= events-before events-after)
          "the test must not write to the global event buffer")))

(t/deftest ^:async search-waits-for-the-team-to-return
  (let [team-id      (uuid/next)
        team         {:id team-id :name "Team" :is-default false}
        calls        (atom [])
        errors       (atom [])
        local-store  (ptk/store {:state {}})
        original     st/state
        original-data @original
        window       (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        document     (.-document window)
        container    (.getElementById document "root")
        root         (rdc/createRoot container #js {:onUncaughtError #(swap! errors conj %1)})
        prev-win     (.-window js/globalThis)
        prev-doc     (.-document js/globalThis)
        render       (fn [team]
                       (rd/flushSync
                        #(.render root (mf/element search/search-page*
                                                   #js {:team team :searchTerm "logo"}))))
        search-calls (fn [] (filterv #(= :search-files (first %)) @calls))]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (reset! original {})
    (set! st/state local-store)
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [cmd params]
                               (swap! calls conj [cmd params])
                               (rx/of [])))
          wapi/observe-resize (mock/stub (fn [_] (rx/empty)))}
         (try
           (render team)
           (await (async/wait-for #(= 1 (count (search-calls))) "the first search"))
           (render nil)
           (await (async/settle))
           (t/is (empty? @errors))
           (t/is (= [[:search-files {:team-id team-id :search-term "logo"}]]
                    (search-calls)))
           (render team)
           (await (async/wait-for #(= 2 (count (search-calls))) "the resumed search"))
           (t/is (= [[:search-files {:team-id team-id :search-term "logo"}]
                     [:search-files {:team-id team-id :search-term "logo"}]]
                    (search-calls)))
           (finally
             (rd/flushSync #(.unmount root))))))
      (await (next-immediate))
      (finally
        (set! st/state original)
        (reset! original original-data)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)
        (.close window)))))
