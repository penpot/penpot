;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-move-files-test
  "A dashboard drop reads the current selection from the store, not the one
  captured by the last React render, and it only accepts a drag started in
  this dashboard. The target may not have re-rendered after dragstart
  selected the file; that stale render used to send an empty id set and
  open the full-screen error page. The documents come from jsdom since the
  runner has no DOM."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react" :as react]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.common.uuid :as uuid]
   [app.main.data.event :as ev]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.context :as ctx]
   [app.main.ui.dashboard.file-menu :as file-menu]
   [app.main.ui.dashboard.grid :refer [grid-item* line-grid*]]
   [app.main.ui.dashboard.sidebar :refer [sidebar-project*]]
   [app.main.ui.ds.layout.menu :as menu]
   [app.util.globals :as globals]
   [app.util.timers :as ts]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(mf/defc test-menu-item
  [{:keys [id onAction children]}]
  [:button {:data-id id :on-click onAction} children])

(mf/defc test-sub-menu
  [{:keys [children]}]
  [:div children])

(mf/defc test-separator
  [_]
  [:span])

(defn- data-transfer
  [types]
  (let [data (atom {})]
    #js {:types (clj->js types)
         :effectAllowed ""
         :dropEffect ""
         :setData (fn [type value] (swap! data assoc type value))
         :getData (fn [type] (get @data type))
         :setDragImage (fn [& _] nil)}))

(defn- dispatch-event
  ([window element event-type data-transfer]
   (dispatch-event window element event-type data-transfer nil))
  ([window element event-type data-transfer related-target]
   (rd/flushSync
    (fn []
      (let [event (new (.-Event window) event-type
                       #js {:bubbles true :cancelable true})]
        (set! (.-dataTransfer event) data-transfer)
        (when (some? related-target)
          (set! (.-relatedTarget event) related-target))
        (.dispatchEvent element event))))))

(defn- ^:async capture-drop-errors
  "Runs `f` and collects the errors reported while the drop is handled:
  synchronous throws, `console.error` calls that include a `js/Error` and
  `error` events on `window`. Returns the collected errors."
  [window f]
  (let [errors   (atom [])
        on-error (fn [e] (swap! errors conj e))
        prev-log (.-error js/console)]
    (set! (.-error js/console)
          (fn [& args]
            (when (some #(instance? js/Error %) args)
              (swap! errors conj args))))
    (.addEventListener window "error" on-error)
    (try
      (try
        (await (f))
        (catch :default e
          (swap! errors conj e)))
      (finally
        (set! (.-error js/console) prev-log)
        (.removeEventListener window "error" on-error)))
    @errors))

(defn- mount-component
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

(defn- setup-state
  [source-id origin-id target-id selected-files selected-project]
  (reset! st/state
          {:current-team-id (uuid/next)
           :files {source-id {:id source-id
                              :name "Source file"
                              :project-id origin-id}}
           :projects {origin-id {:id origin-id :count 1}
                      target-id {:id target-id :count 0}}
           :selected-files (or selected-files #{})
           :selected-project selected-project
           :dashboard-local {}}))

(defn- grid-item-element
  [file-id origin-id]
  (mf/html
   [:> grid-item* {:file {:id file-id
                          :name "Source file"
                          :project-id origin-id}
                   :origin :files
                   :selected-files {}
                   :can-edit true
                   :can-restore false
                   :layout :list}]))

(defn- line-grid-element
  [project-id team-id can-edit]
  (mf/html
   [:> line-grid* {:project {:id project-id :team-id team-id}
                   :team {:id team-id}
                   :files []
                   :limit 10
                   :create-fn (fn [_] nil)
                   :can-edit can-edit
                   :can-restore false
                   :layout :list}]))

(defn- ^:async run-line-grid-drop
  [{:keys [selected-files selected-project gesture? select-in-store? extra-store-id
           drop-twice? dragend?]
    :or {gesture? true}}]
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)
        source-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files selected-files
        :selected-project selected-project}
       (^:async fn [source target window]
         (setup-state source-id origin-id target-id #{} nil)
         (when (or select-in-store? extra-store-id)
           (swap! st/state assoc
                  :selected-files (cond-> #{source-id}
                                    extra-store-id (conj extra-store-id))
                  :selected-project origin-id))
         (when extra-store-id
           (swap! st/state assoc-in
                  [:files extra-store-id]
                  {:id extra-store-id :name "Other file" :project-id origin-id}))
         (let [source-root (when gesture?
                             (mount-component source
                                              (grid-item-element source-id origin-id)))
               target-root (mount-component target
                                            (line-grid-element target-id team-id true))
               card        (when gesture?
                             (.querySelector source "[role=button]"))
               grid        (.-firstChild target)
               dt          (data-transfer ["penpot/files"])]
           (try
             (when gesture?
               (dispatch-event window card "dragstart" dt))
             (when dragend?
               (dispatch-event window card "dragend" dt))
             (dispatch-event window grid "drop" dt)
             (when drop-twice?
               (dispatch-event window grid "drop" dt))
             (await (async/settle))
             {:source-id source-id
              :target-id target-id
              :extra-store-id extra-store-id
              :moves (vec (filter #(= :move-files (:cmd %)) @mock/rpc-calls))}
             (finally
               (when card
                 (dispatch-event window card "dragend" dt))
               (when source-root
                 (rd/flushSync #(.unmount source-root)))
               (rd/flushSync #(.unmount target-root))))))))))

(defn- ^:async run-line-grid-highlight
  [{:keys [same-project?]}]
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files {}
        :selected-project origin-id}
       (^:async fn [_ target window]
         (reset! st/state
                 {:current-team-id (uuid/next)
                  :files {}
                  :projects {origin-id {:id origin-id :count 0}
                             target-id {:id target-id :count 0}}
                  :selected-files #{}
                  :selected-project (if same-project? target-id origin-id)
                  :dashboard-local {}})
         (let [root   (mount-component target
                                       (line-grid-element target-id team-id true))
               grid   (.-firstChild target)
               before (.querySelector target "li")]
           (try
             (dispatch-event window grid "dragenter"
                             (data-transfer ["penpot/files"])
                             (.-body (.-document window)))
             (await (async/settle))
             {:before before
              :after  (.querySelector target "li")}
             (finally
               (rd/flushSync #(.unmount root))))))))))

(defn- ^:async run-line-grid-malformed-token
  []
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)
        source-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files {}
        :selected-project nil}
       (^:async fn [_ target window]
         (setup-state source-id origin-id target-id #{source-id} origin-id)
         (let [root (mount-component target
                                     (line-grid-element target-id team-id true))
               grid (.-firstChild target)
               dt   (data-transfer ["penpot/files"
                                    "x-penpot-dashboard-drag"
                                    "penpot/dashboard-drag"])]
           (.setData dt "x-penpot-dashboard-drag" "{not transit")
           (.setData dt "penpot/dashboard-drag" "{not transit")
           (try
             (let [errors (await (capture-drop-errors
                                  window
                                  (fn []
                                    (dispatch-event window grid "drop" dt)
                                    (async/settle))))]
               {:moves  (vec (filter #(= :move-files (:cmd %)) @mock/rpc-calls))
                :errors errors})
             (finally
               (rd/flushSync #(.unmount root))))))))))

(defn- sidebar-element
  [target-id team-id can-edit]
  (mf/html
   [:> sidebar-project* {:item {:id target-id
                                :name "Target"
                                :team-id team-id}
                         :is-selected false
                         :can-edit can-edit
                         :can-delete true}]))

(defn- ^:async run-sidebar-drop
  [can-edit type {:keys [gesture? drop-twice? dragend?]
                  :or {gesture? true}}]
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)
        source-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files {}
        :selected-project nil}
       (^:async fn [source target window]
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
         (let [source-root (when gesture?
                             (mount-component source
                                              (grid-item-element source-id origin-id)))
               root        (mount-component target
                                            (sidebar-element target-id team-id can-edit))
               item        (.querySelector target "li")
               card        (when gesture?
                             (.querySelector source "[role=button]"))
               dt          (data-transfer [type])]
           (try
             (when gesture?
               (dispatch-event window card "dragstart" dt))
             (when dragend?
               (dispatch-event window card "dragend" dt))
             (dispatch-event window item "drop" dt)
             (when drop-twice?
               (dispatch-event window item "drop" dt))
             (await (async/settle))
             {:source-id source-id
              :target-id target-id
              :moves (vec (filter #(= :move-files (:cmd %)) @mock/rpc-calls))}
             (finally
               (when card
                 (dispatch-event window card "dragend" dt))
               (when source-root
                 (rd/flushSync #(.unmount source-root)))
               (rd/flushSync #(.unmount root))))))))))

(defn- ^:async run-sidebar-highlight
  [{:keys [same-project?]}]
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files {}
        :selected-project target-id}
       (^:async fn [_ target window]
         (reset! st/state
                 {:current-team-id team-id
                  :files {}
                  :projects {origin-id {:id origin-id :count 0}
                             target-id {:id target-id :count 0}}
                  :selected-files #{}
                  :selected-project (if same-project? target-id origin-id)
                  :dashboard-local {}})
         (let [root   (mount-component target
                                       (sidebar-element target-id team-id false))
               item   (.querySelector target "li")
               before (.-className item)]
           (try
             (dispatch-event window item "dragenter"
                             (data-transfer ["penpot/files"]))
             (await (async/settle))
             {:before before
              :after  (.-className item)}
             (finally
               (rd/flushSync #(.unmount root))))))))))

(defn- ^:async run-sidebar-malformed-token
  []
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)
        source-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files {}
        :selected-project nil}
       (^:async fn [_ target window]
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
         (let [root (mount-component target
                                     (sidebar-element target-id team-id true))
               item (.querySelector target "li")
               dt   (data-transfer ["penpot/files"
                                    "x-penpot-dashboard-drag"
                                    "penpot/dashboard-drag"])]
           (.setData dt "x-penpot-dashboard-drag" "{not transit")
           (.setData dt "penpot/dashboard-drag" "{not transit")
           (try
             (let [errors (await (capture-drop-errors
                                  window
                                  (fn []
                                    (dispatch-event window item "drop" dt)
                                    (async/settle))))]
               {:moves  (vec (filter #(= :move-files (:cmd %)) @mock/rpc-calls))
                :errors errors})
             (finally
               (rd/flushSync #(.unmount root))))))))))

(defn- ^:async run-line-grid-drop-without-data-transfer
  []
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)
        source-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files {}
        :selected-project nil}
       (^:async fn [_ target window]
         (setup-state source-id origin-id target-id #{source-id} origin-id)
         (let [root (mount-component target
                                     (line-grid-element target-id team-id true))
               grid (.-firstChild target)]
           (try
             (let [errors (await (capture-drop-errors
                                  window
                                  (fn []
                                    (dispatch-event window grid "drop" nil)
                                    (async/settle))))]
               {:moves  (vec (filter #(= :move-files (:cmd %)) @mock/rpc-calls))
                :errors errors})
             (finally
               (rd/flushSync #(.unmount root))))))))))

(defn- ^:async run-sidebar-drop-without-data-transfer
  []
  (let [team-id   (uuid/next)
        origin-id (uuid/next)
        target-id (uuid/next)
        source-id (uuid/next)]
    (await
     (with-dashboard-dom
       {:selected-files {}
        :selected-project nil}
       (^:async fn [_ target window]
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
         (let [root (mount-component target
                                     (sidebar-element target-id team-id true))
               item (.querySelector target "li")]
           (try
             (let [errors (await (capture-drop-errors
                                  window
                                  (fn []
                                    (dispatch-event window item "drop" nil)
                                    (async/settle))))]
               {:moves  (vec (filter #(= :move-files (:cmd %)) @mock/rpc-calls))
                :errors errors})
             (finally
               (rd/flushSync #(.unmount root))))))))))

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

(t/deftest ^:async line-grid-drop-without-a-local-gesture-does-nothing
  (let [{:keys [moves]}
        (await (run-line-grid-drop
                {:selected-files {}
                 :selected-project nil
                 :gesture? false
                 :select-in-store? true}))]
    (t/is (empty? moves))))

(t/deftest ^:async line-grid-dragstart-preserves-a-store-group
  (let [other-id (uuid/next)
        {:keys [source-id moves]}
        (await (run-line-grid-drop
                {:selected-files {}
                 :selected-project nil
                 :extra-store-id other-id}))]
    (t/is (= 1 (count moves)))
    (t/is (= #{source-id other-id}
             (get-in (first moves) [:params :ids])))))

(t/deftest ^:async line-grid-highlight-uses-the-current-origin
  (let [{:keys [before after]} (await (run-line-grid-highlight {}))]
    (t/is (nil? before))
    (t/is (some? after))))

(t/deftest ^:async line-grid-does-not-highlight-the-origin-project
  (let [{:keys [before after]}
        (await (run-line-grid-highlight {:same-project? true}))]
    (t/is (nil? before))
    (t/is (nil? after))))

(t/deftest ^:async line-grid-drop-ignores-a-malformed-token
  (let [{:keys [moves errors]} (await (run-line-grid-malformed-token))]
    (t/is (empty? moves))
    (t/is (empty? errors))))

(t/deftest ^:async sidebar-drop-ignores-a-malformed-token
  (let [{:keys [moves errors]} (await (run-sidebar-malformed-token))]
    (t/is (empty? moves))
    (t/is (empty? errors))))

(t/deftest ^:async line-grid-drop-without-data-transfer-does-nothing
  (let [{:keys [moves errors]} (await (run-line-grid-drop-without-data-transfer))]
    (t/is (empty? moves))
    (t/is (empty? errors))))

(t/deftest ^:async sidebar-drop-without-data-transfer-does-nothing
  (let [{:keys [moves errors]} (await (run-sidebar-drop-without-data-transfer))]
    (t/is (empty? moves))
    (t/is (empty? errors))))

(t/deftest ^:async sidebar-drop-uses-the-current-selection
  (let [{:keys [source-id target-id moves]}
        (await (run-sidebar-drop true "penpot/files" {}))]
    (t/is (= 1 (count moves)))
    (t/is (= {:ids #{source-id} :project-id target-id}
             (:params (first moves))))))

(t/deftest ^:async sidebar-drop-without-a-local-gesture-does-nothing
  (let [{:keys [moves]}
        (await (run-sidebar-drop true "penpot/files" {:gesture? false}))]
    (t/is (empty? moves))))

(t/deftest ^:async sidebar-drop-requires-edit-permission
  (let [{:keys [moves]}
        (await (run-sidebar-drop false "penpot/files" {}))]
    (t/is (empty? moves))))

(t/deftest ^:async sidebar-drop-requires-internal-files
  (let [{:keys [moves]}
        (await (run-sidebar-drop true "Files" {}))]
    (t/is (empty? moves))))

(t/deftest ^:async sidebar-highlight-does-not-require-edit-permission
  (let [{:keys [before after]} (await (run-sidebar-highlight {}))]
    (t/is (not= before after))))

(t/deftest ^:async sidebar-does-not-highlight-the-origin-project
  (let [{:keys [before after]}
        (await (run-sidebar-highlight {:same-project? true}))]
    (t/is (= before after))))

(t/deftest ^:async line-grid-drop-cannot-be-replayed
  (let [{:keys [moves]}
        (await (run-line-grid-drop
                {:selected-files {}
                 :selected-project nil
                 :select-in-store? true
                 :drop-twice? true}))]
    (t/is (= 1 (count moves)))))

(t/deftest ^:async line-grid-drop-after-dragend-does-nothing
  (let [{:keys [moves]}
        (await (run-line-grid-drop
                {:selected-files {}
                 :selected-project nil
                 :select-in-store? true
                 :dragend? true}))]
    (t/is (empty? moves))))

(t/deftest ^:async sidebar-drop-cannot-be-replayed
  (let [{:keys [moves]}
        (await (run-sidebar-drop true "penpot/files" {:drop-twice? true}))]
    (t/is (= 1 (count moves)))))

(t/deftest ^:async sidebar-drop-after-dragend-does-nothing
  (let [{:keys [moves]}
        (await (run-sidebar-drop true "penpot/files" {:dragend? true}))]
    (t/is (empty? moves))))

(t/deftest ^:async cross-team-file-menu-move-emits-destination-and-runs-success
  (let [dom       (JSDOM. "<!doctype html><html><body><div id='root'></div></body></html>")
        window    (.-window dom)
        document  (.-document window)
        container (.getElementById document "root")
        prev-win  (.-window js/globalThis)
        prev-doc  (.-document js/globalThis)
        prev-act  (.-IS_REACT_ACT_ENVIRONMENT js/globalThis)
        previous  @st/state
        source    (uuid/next)
        dest      (uuid/next)
        project   (uuid/next)
        file-id   (uuid/next)
        emitted   (atom [])
        calls     (atom [])]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) true)
    (try
      (reset! st/state {:current-team-id source})
      (await
       (mock/with-mocks*
         {globals/document document
          globals/window window
          refs/permissions (atom {:can-edit true})
          menu/menu-item* test-menu-item
          menu/sub-menu* test-sub-menu
          menu/menu-separator* test-separator
          st/emit! (mock/stub (fn [event] (swap! emitted conj event)))
          rp/cmd! (mock/stub
                   (fn
                     ([cmd]
                      (if (= cmd :get-all-projects)
                        (rx/of [{:id project :name "Target" :team-id dest :team-name "Destination"}])
                        (rx/empty)))
                     ([cmd params]
                      (swap! calls conj [cmd params])
                      (rx/of nil))))}
         (let [root (rdc/createRoot container)]
           (try
             (await
              (react/act
               #(.render root
                         (mf/html [:> (mf/provider ctx/current-team-id) {:value source}
                                   [:> file-menu/file-menu-items*
                                    {:files [{:id file-id :name "File" :project-id (uuid/next)}]
                                     :on-edit identity :navigate false :origin :files
                                     :can-edit true :can-restore false}]]))))
             (await (async/wait-for #(.querySelector container (str "[data-id='" project "']"))
                                    "destination project in file menu"))
             (let [button (.querySelector container (str "[data-id='" project "']"))]
               (await (react/act #(.click button))))
             (t/is (seq @emitted) (str "emitted types: " (map ptk/type @emitted)))
             (let [move (first (filter #(= :app.main.data.dashboard/move-files (ptk/type %)) @emitted))
                   prepared (#'ev/make-event (uuid/next) move)]
               (t/is (= dest (get-in prepared [:props :team-id])))
               (t/is (= dest (get-in prepared [:props :dest-team-id])))
               (t/is (= source (get-in prepared [:props :source-team-id])))
               (await (async/->promise (ptk/watch move @st/state (rx/empty))))
               (t/is (= [[:move-files {:ids #{file-id} :project-id project}]] @calls))
               (let [go (first (filter #(= :app.main.data.common/go-to-dashboard-files
                                           (ptk/type %)) @emitted))
                     nav (await (async/->promise (ptk/watch go @st/state (rx/empty))))]
                 (t/is (= {:team-id dest :project-id project} (:params @nav)))))
             (finally
               (await (react/act #(.unmount root)))
               (await (async/settle)))))))
      (finally
        (reset! st/state previous)
        (.close window)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)
        (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) prev-act)))))
