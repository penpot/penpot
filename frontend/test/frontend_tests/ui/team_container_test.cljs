;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.team-container-test
  "`team-container*` renders the same hooks with and without a team id.
  React throws when the hook count changes between two renders of the
  same component, so these tests mount it and render it again; the
  documents come from jsdom since the runner has no DOM."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.common.uuid :as uuid]
   [app.main.data.team :as dtm]
   [app.main.data.websocket :as dws]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui :as ui]
   [app.main.ui.dashboard :as dashboard]
   [app.util.avatars :as avatars]
   [app.util.globals :as g]
   [app.util.storage :as storage]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [okulary.core :as l]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(def ^:private team-id (uuid/next))

;; refs/team and the dashboard refs close over this store at namespace load.
;; Other test namespaces can replace st/state without restoring it.
(def ^:private refs-store st/state)

(defn- next-immediate
  "Resolves after the tasks React's scheduler queued with `setImmediate`
  so far have run."
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- ^:async render-with
  "Mounts `team-container*` once and renders it again with each of
  `team-ids`, in order. Resolves to the errors React reported and the
  markup left in the document.

  react-dom reads the global `window` while it renders, and its scheduler
  does so again on a later turn, so the jsdom one stays installed until
  the root is unmounted and the scheduler has run.

  The effect is replaced by a hook that does nothing: the real one raises
  for an invalid id, and what is under test is the render. It must still
  take a hook slot, because React only compares the hooks of two renders
  when the first one had any."
  [team-ids]
  (let [errors    (volatile! [])
        on-error  (fn [error _info] (vswap! errors conj error))
        window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        container (.getElementById (.-document window) "root")
        root      (rdc/createRoot container #js {:onUncaughtError on-error
                                                 :onCaughtError on-error
                                                 :onRecoverableError on-error})
        child     (mf/html [:span "inside"])
        previous  (.-window js/globalThis)]
    (set! (.-window js/globalThis) window)
    (try
      (with-redefs [refs/team (l/atom {:id team-id :permissions {:can-edit true}})
                    mf/useEffect (fn [_f _deps] (mf/use-ref nil))]
        (doseq [id team-ids]
          (rd/flushSync
           (fn []
             (.render root (mf/element (deref #'ui/team-container*)
                                       #js {:teamId id :children child}))))))
      (let [markup (.-innerHTML container)]
        (rd/flushSync #(.unmount root))
        (await (next-immediate))
        {:errors @errors
         :markup markup})
      (finally
        (set! (.-window js/globalThis) previous)))))

(t/deftest ^:async team-id-arriving-after-the-first-render-keeps-the-hooks
  (let [{:keys [errors markup]} (await (render-with [nil team-id]))]
    (t/is (empty? (map #(.-message %) errors)))
    (t/is (str/includes? markup "inside"))))

(t/deftest ^:async team-id-leaving-after-the-first-render-keeps-the-hooks
  (let [{:keys [errors markup]} (await (render-with [team-id nil]))]
    (t/is (empty? (map #(.-message %) errors)))
    (t/is (= "" markup))))

(t/deftest ^:async dashboard-unmounts-and-remounts-when-the-current-team-changes
  (let [id          (uuid/next)
        team        {:id id :name "Team" :permissions {:can-edit true}}
        profile     {:id (uuid/next) :props {:onboarding-viewed true}}
        previous    st/state
        refs-state  @refs-store
        prev-error  @st/on-error
        prev-events @st/last-events
        prev-window (.-window js/globalThis)
        prev-doc    (.-document js/globalThis)
        prev-add    (.-addEventListener js/globalThis)
        prev-remove (.-removeEventListener js/globalThis)
        window      (.-window (JSDOM. "<!doctype html><html><body><div id=\"root\"></div></body></html>"))
        document    (.-document window)
        container   (.getElementById document "root")
        errors      (atom [])
        calls       (atom [])
        on-error    (fn [error _] (swap! errors conj error))
        root        (rdc/createRoot container #js {:onUncaughtError on-error
                                                   :onCaughtError on-error
                                                   :onRecoverableError on-error})
        searches    #(filter (fn [[cmd _]] (= cmd :search-files)) @calls)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (set! (.-addEventListener js/globalThis) (.bind (.-addEventListener window) window))
    (set! (.-removeEventListener js/globalThis) (.bind (.-removeEventListener window) window))
    (reset! st/on-error #(swap! errors conj %))
    (set! st/state refs-store)
    (reset! st/state {:current-team-id id :teams {id team} :projects {} :profile profile})
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [& args]
                               (swap! calls conj args)
                               (rx/empty)))
          dws/send (mock/stub (fn [_] (ptk/data-event ::websocket-send)))
          wapi/observe-resize (mock/stub (fn [_] (rx/empty)))
          avatars/generate (fn [_] "data:image/png;base64,AA==")
          g/document document
          storage/user (atom {})
          storage/session (atom {})}
         (try
           (rd/flushSync
            (fn []
              (.render root
                       (mf/element (deref #'ui/team-container*)
                                   #js {:teamId id
                                        :children (mf/element dashboard/dashboard*
                                                              #js {:profile profile
                                                                   :teamId id
                                                                   :section :dashboard-search
                                                                   :searchTerm "logo"})}))))
           (await (async/wait-for #(seq (searches)) "initial search"))
           (await (async/wait-for #(some? (.querySelector container "[data-testid='dashboard-header']"))
                                  "dashboard to mount"))
           (t/is (= [[:search-files {:team-id id :search-term "logo"}]]
                    (mapv vec (searches))))
           (t/is (some? (.querySelector container "[data-testid='dashboard-header']")))
           (st/emit! (dtm/finalize-team id))
           (await (async/wait-for #(nil? (.querySelector container "[data-testid='dashboard-header']"))
                                  "dashboard to unmount"))
           (t/is (nil? (:current-team-id @st/state)))
           (await (async/settle))
           (t/is (= 1 (count (searches))))
           (st/emit! (dtm/initialize-team id))
           (await (async/wait-for #(= 2 (count (searches))) "search after team restoration"))
           (t/is (= id (:current-team-id @st/state)))
           (t/is (some? (.querySelector container "[data-testid='dashboard-header']")))
           (t/is (= [[:search-files {:team-id id :search-term "logo"}]
                     [:search-files {:team-id id :search-term "logo"}]]
                    (mapv vec (searches))))
           (t/is (empty? @errors))
           (finally
             (rd/flushSync #(.unmount root))
             (st/emit! (dtm/finalize-team id))
             (await (next-immediate))))))
      (finally
        (reset! refs-store refs-state)
        (set! st/state previous)
        (reset! st/on-error prev-error)
        (reset! st/last-events prev-events)
        (set! (.-window js/globalThis) prev-window)
        (set! (.-document js/globalThis) prev-doc)
        (set! (.-addEventListener js/globalThis) prev-add)
        (set! (.-removeEventListener js/globalThis) prev-remove)
        (.close window)))))
