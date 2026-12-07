;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-move-files-test
  "A dashboard drop reads the current selection from the store, not the one
  captured by the last React render. The target may not have re-rendered
  after dragstart selected the file; that stale render used to send an
  empty id set and open the full-screen error page. The documents come
  from jsdom since the runner has no DOM."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.common.uuid :as uuid]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.dashboard.grid :refer [grid-item* line-grid*]]
   [app.main.ui.dashboard.sidebar :refer [sidebar-project*]]
   [app.util.globals :as globals]
   [app.util.timers :as ts]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(defn- data-transfer
  [types]
  (let [data (atom {})]
    #js {:types (clj->js types)
         :effectAllowed ""
         :dropEffect ""
         :setData (fn [type value] (swap! data assoc type value))
         :getData (fn [type] (get @data type))
         :setDragImage (fn [& _] nil)}))

(defn- dispatch!
  [window element event-type data-transfer]
  (rd/flushSync
   (fn []
     (let [event (new (.-Event window) event-type
                      #js {:bubbles true :cancelable true})]
       (set! (.-dataTransfer event) data-transfer)
       (.dispatchEvent element event)))))

(defn- mount!
  [container element]
  (let [root (rdc/createRoot container)]
    (rd/flushSync #(.render root element))
    root))

(defn- ^:async with-dashboard-dom
  "Installs a jsdom document, a stale selection in the refs and a quiet
  RPC mock, then runs `f` with the source and target containers and the
  window. The store keeps the live state; only the rendered refs are
  stale."
  [{:keys [selected-files selected-project]} f]
  (let [dom      (JSDOM. "<!doctype html><html><body><div id='source'></div><div id='target'></div></body></html>")
        window   (.-window dom)
        document (.-document window)
        source   (.getElementById document "source")
        target   (.getElementById document "target")
        prev-win (.-window js/globalThis)
        prev-doc (.-document js/globalThis)
        prev-state @st/state]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (try
      (await
       (mock/with-mocks*
         {globals/document document
          globals/window window
          refs/dashboard-local (atom {})
          refs/selected-files (atom (or selected-files {}))
          refs/selected-project (atom selected-project)
          rp/cmd! (mock/stub (fn [cmd params]
                               (swap! mock/rpc-calls conj {:cmd cmd :params params})
                               (rx/empty)))
          ts/raf (fn [f] (f))}
         (let [result (await (f source target window))]
           (await (async/settle))
           result)))
      (finally
        (reset! st/state prev-state)
        (.close window)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))

(defn- setup-state!
  [source-id origin-id target-id]
  (reset! st/state
          {:current-team-id (uuid/next)
           :files {source-id {:id source-id
                              :name "Source file"
                              :project-id origin-id}}
           :projects {origin-id {:id origin-id :count 1}
                      target-id {:id target-id :count 0}}
           :selected-files #{}
           :selected-project nil
           :dashboard-local {}}))

(defn- ^:async run-line-grid-drop
  [{:keys [selected-files selected-project]}]
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)
        source-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files selected-files
        :selected-project selected-project}
       (^:async fn [source target window]
         (setup-state! source-id origin-id target-id)
         (let [source-root
               (mount! source
                       (mf/html
                        [:> grid-item* {:file {:id source-id
                                               :name "Source file"
                                               :project-id origin-id}
                                        :origin :files
                                        :selected-files {}
                                        :can-edit true
                                        :can-restore false
                                        :layout :list}]))
               target-root
               (mount! target
                       (mf/html
                        [:> line-grid* {:project {:id target-id :team-id team-id}
                                        :team {:id team-id}
                                        :files []
                                        :limit 10
                                        :create-fn (fn [_] nil)
                                        :can-edit true
                                        :can-restore false
                                        :layout :list}]))
               card (.querySelector source "[role=button]")
               grid (.-firstChild target)]
           (try
             (dispatch! window card "dragstart" (data-transfer ["penpot/files"]))
             (dispatch! window grid "drop" (data-transfer ["penpot/files"]))
             (await (async/settle))
             {:source-id source-id
              :target-id target-id
              :moves (vec (filter #(= :move-files (:cmd %)) @mock/rpc-calls))}
             (finally
               (rd/flushSync #(.unmount source-root))
               (rd/flushSync #(.unmount target-root))))))))))

(t/deftest ^:async line-grid-drop-uses-the-current-selection
  (let [{:keys [source-id target-id moves]}
        (await (run-line-grid-drop {:selected-files {}
                                    :selected-project nil}))]
    (t/is (= 1 (count moves)))
    (t/is (= {:ids #{source-id} :project-id target-id}
             (:params (first moves))))))

(t/deftest ^:async line-grid-drop-ignores-a-stale-selection
  (let [other-id (uuid/next)
        {:keys [source-id target-id moves]}
        (await (run-line-grid-drop
                {:selected-files {other-id {:id other-id
                                            :name "Other file"
                                            :project-id (uuid/next)}}
                 :selected-project (uuid/next)}))]
    (t/is (= 1 (count moves)))
    (t/is (= {:ids #{source-id} :project-id target-id}
             (:params (first moves)))
          "the live dragstart selection replaces the stale render")))

(defn- ^:async run-sidebar-drop
  [can-edit type]
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)
        source-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files {}
        :selected-project nil}
       (^:async fn [source _ window]
         (reset! st/state
                 {:current-team-id team-id
                  :files {source-id {:id source-id
                                     :name "Source file"
                                     :project-id origin-id}}
                  :projects {origin-id {:id origin-id :count 1}
                             target-id {:id target-id :count 0}}
                  :selected-files #{source-id}
                  :selected-project origin-id
                  :dashboard-local {}})
         (let [root (mount! source
                            (mf/html
                             [:> sidebar-project* {:item {:id target-id
                                                          :name "Target"
                                                          :team-id team-id}
                                                   :is-selected false
                                                   :can-edit can-edit
                                                   :can-delete true}]))
               item (.querySelector source "li")]
           (try
             (dispatch! window item "drop" (data-transfer [type]))
             (await (async/settle))
             {:source-id source-id
              :target-id target-id
              :moves (vec (filter #(= :move-files (:cmd %)) @mock/rpc-calls))}
             (finally
               (rd/flushSync #(.unmount root))))))))))

(t/deftest ^:async sidebar-drop-uses-the-current-selection
  (let [{:keys [source-id target-id moves]}
        (await (run-sidebar-drop true "penpot/files"))]
    (t/is (= 1 (count moves)))
    (t/is (= {:ids #{source-id} :project-id target-id}
             (:params (first moves))))))

(t/deftest ^:async sidebar-drop-requires-edit-permission
  (let [{:keys [moves]} (await (run-sidebar-drop false "penpot/files"))]
    (t/is (empty? moves))))

(t/deftest ^:async sidebar-drop-requires-internal-files
  (let [{:keys [moves]} (await (run-sidebar-drop true "Files"))]
    (t/is (empty? moves))))
