;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.flow-order-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react" :as react]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   ["react-dom/server" :as rds]
   [app.common.data :as d]
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [app.main.store :as st]
   [app.main.ui.components.dropdown :as dropdown]
   [app.main.ui.shapes.export :as export]
   [app.main.ui.viewer.interactions :as viewer]
   [app.main.ui.workspace.sidebar.options.menus.interactions :as workspace]
   [app.util.globals :as globals]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as th]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(def ^:private first-id (uuid/custom 1 1))
(def ^:private second-id (uuid/custom 1 2))
(def ^:private board-id (uuid/custom 2 1))

(defn- get-flows
  []
  {second-id {:id second-id :name "Beta" :starting-frame board-id}
   first-id {:id first-id :name "Alpha" :starting-frame board-id}})

(defn- get-viewer-markup
  [flows]
  (with-redefs [dropdown/dropdown (fn [props] (.-children ^js props))]
    (rds/renderToStaticMarkup
     (mf/element viewer/flows-menu*
                 #js {:page {:flows flows :frames [{:id board-id}]} :index 0}))))

(defn- get-workspace-markup
  [flows]
  (with-redefs [workspace/flow-item* (fn [props]
                                       (react/createElement "span" nil (:name (.-flow ^js props))))]
    (rds/renderToStaticMarkup (mf/element workspace/page-flows* #js {:flows flows}))))

(t/deftest viewer-menu-renders-the-ordered-flows
  (let [markup (get-viewer-markup (get-flows))
        renamed (get-viewer-markup (assoc-in (get-flows) [second-id :name] "Aardvark"))]
    (t/is (= [">Alpha</span>" ">Beta</span>"]
             (mapv first (re-seq #">(Alpha|Beta)</span>" (subs markup (.indexOf markup "<ul"))))))
    (t/is (= [">Aardvark</span>" ">Alpha</span>"]
             (mapv first (re-seq #">(Aardvark|Alpha)</span>" (subs renamed (.indexOf renamed "<ul"))))))))

(t/deftest workspace-menu-renders-the-ordered-flows
  (let [markup (get-workspace-markup (get-flows))
        renamed (get-workspace-markup (assoc-in (get-flows) [second-id :name] "Aardvark"))]
    (t/is (= [">Alpha</span>" ">Beta</span>"]
             (mapv first (re-seq #">(Alpha|Beta)</span>" markup))))
    (t/is (= [">Aardvark</span>" ">Alpha</span>"]
             (mapv first (re-seq #">(Aardvark|Alpha)</span>" renamed))))))

(t/deftest flow-menus-order-numeric-names-naturally
  (let [flows {first-id {:id first-id :name "Flow 10" :starting-frame board-id}
               second-id {:id second-id :name "Flow 2" :starting-frame board-id}}
        expected [">Flow 2</span>" ">Flow 10</span>"]
        names #(mapv first (re-seq #">Flow (2|10)</span>" %))
        viewer (get-viewer-markup flows)]
    (t/is (= expected (names (subs viewer (.indexOf viewer "<ul")))))
    (t/is (= expected (names (get-workspace-markup flows))))))

(t/deftest exported-flow-metadata-uses-the-recovered-key
  (let [page   {:id (uuid/custom 3 1)
                :objects {board-id {:id board-id :type :frame}}
                :flows {first-id {:id second-id :name "Recovered" :starting-frame board-id}}}
        flows  (:flows (ctp/recover-page-flows page))
        markup (rds/renderToStaticMarkup (mf/element export/export-flows* #js {:flows flows}))]
    (t/is (some? (re-find (re-pattern (str first-id)) markup)))
    (t/is (nil? (re-find (re-pattern (str second-id)) markup)))))

(def ^:private third-id (uuid/custom 1 3))
(def ^:private other-board-id (uuid/custom 2 2))
(def ^:private fallback-board-id (uuid/custom 2 3))
(def ^:private page-id (uuid/custom 3 1))

(defn- get-interaction-flows
  []
  ;; The first matching board is deliberately not first in menu order.
  (array-map
   third-id {:id third-id :name "Shared" :starting-frame board-id}
   second-id {:id second-id :name "Duplicate" :starting-frame other-board-id}
   first-id {:id first-id :name "Duplicate" :starting-frame board-id}))

(defn- ^:async with-mounted
  [component props f]
  (let [window   (.-window (JSDOM. "<!doctype html><div id='root'></div>"))
        document (.-document window)
        node     (.getElementById document "root")
        root     (rdc/createRoot node)
        old-win  (.-window js/globalThis)
        old-doc  (.-document js/globalThis)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (await
     (mock/with-mocks*
       {globals/document document}
       (try
         (rd/flushSync #(.render root (mf/element component props)))
         (await (f node window))
         (finally
           (try
             (rd/flushSync #(.unmount root))
             (await (js/Promise. (fn [resolve] (js/setImmediate resolve))))
             (finally
               (set! (.-window js/globalThis) old-win)
               (set! (.-document js/globalThis) old-doc)
               (.close window)))))))))

(defn- click
  [node window]
  (rd/flushSync
   #(.dispatchEvent node (new (.-MouseEvent window) "click" #js {:bubbles true}))))

(defn- get-flow-entry
  [node id]
  (some (fn [entry]
          (when (= id (:id (d/read-string (.getAttribute entry "data-value"))))
            entry))
        (array-seq (.querySelectorAll node "li[data-value]"))))

(defn- ^:async get-watch-events
  [event state]
  (let [events (atom [])]
    (await (th/observe (ptk/watch event state nil) :on-next #(swap! events conj %)))
    @events))

(defn- ^:async get-viewer-index
  [event]
  (t/is (= :app.main.data.viewer/go-to-frame (ptk/type event)))
  (let [state  {:route {:query-params {:page-id (str page-id) :index "1"}}
                :viewer {:pages {page-id {:frames [{:id fallback-board-id}
                                                   {:id board-id}
                                                   {:id other-board-id}]}}}}
        events (await (get-watch-events event state))
        next-event (first events)
        nav-events (await (get-watch-events next-event state))]
    (get-in @(first nav-events) [:params :index])))

(t/deftest ^:async viewer-flow-selection-navigates-to-each-starting-board
  (let [events (atom [])
        flows  (get-interaction-flows)]
    (await
     (mock/with-mocks*
       {st/emit! (mock/stub #(swap! events conj %))}
       (await
        (with-mounted
          viewer/flows-menu*
          #js {:page {:flows flows :frames [{:id board-id}]} :index 0}
          (^:async fn [node window]
            (let [button (.querySelector node "button")]
              (t/is (= "Shared" (.-textContent button)))
              (click button window)
              (t/is (= [first-id second-id third-id]
                       (mapv #(-> % (.getAttribute "data-value") d/read-string :id)
                             (array-seq (.querySelectorAll node "li[data-value]")))))
              (t/is (some? (.querySelector (get-flow-entry node third-id) "svg")))
              (click (get-flow-entry node first-id) window)
              (await (th/wait-for #(= 1 (count @events)) "first viewer navigation"))
              (t/is (= "Duplicate" (.-textContent button)))
              (when (= "false" (.getAttribute button "aria-expanded"))
                (click button window))
              (t/is (some? (.querySelector (get-flow-entry node first-id) "svg")))
              (t/is (= 1 (await (get-viewer-index (last @events)))))
              (click (get-flow-entry node second-id) window)
              (await (th/wait-for #(= 2 (count @events)) "second viewer navigation"))
              (when (= "false" (.getAttribute button "aria-expanded"))
                (click button window))
              (t/is (some? (.querySelector (get-flow-entry node second-id) "svg")))
              (t/is (= 2 (await (get-viewer-index (last @events)))))
              (click (get-flow-entry node third-id) window)
              (await (th/wait-for #(= 3 (count @events)) "shared-board viewer navigation"))
              (t/is (= "Shared" (.-textContent button)))
              (when (= "false" (.getAttribute button "aria-expanded"))
                (click button window))
              (t/is (some? (.querySelector (get-flow-entry node third-id) "svg")))
              (t/is (= 1 (await (get-viewer-index (last @events)))))))))))))

(t/deftest ^:async workspace-flow-start-controls-navigate-to-each-board
  (let [events (atom [])
        flows  (get-interaction-flows)]
    (await
     (mock/with-mocks*
       {st/emit! (mock/stub #(swap! events conj %))}
       (await
        (with-mounted
          workspace/page-flows* #js {:flows flows}
          (^:async fn [node window]
            (let [inputs  (array-seq (.querySelectorAll node "input"))
                  buttons (mapv #(.querySelector (.-parentElement (.-parentElement %)) "button") inputs)]
              (t/is (= ["Duplicate" "Duplicate" "Shared"] (mapv #(.-value %) inputs)))
              (click (nth buttons 0) window)
              (await (th/wait-for #(= 1 (count @events)) "first workspace navigation"))
              (t/is (= :app.main.data.common/go-to-viewer (ptk/type (last @events))))
              (let [result (await (get-watch-events (last @events) {}))]
                (t/is (= {:section "interactions" :frame-id board-id}
                         (:params @(last result)))))
              (click (nth buttons 1) window)
              (await (th/wait-for #(= 2 (count @events)) "second workspace navigation"))
              (t/is (= :app.main.data.common/go-to-viewer (ptk/type (last @events))))
              (let [result (await (get-watch-events (last @events) {}))]
                (t/is (= {:section "interactions" :frame-id other-board-id}
                         (:params @(last result)))))
              (click (nth buttons 2) window)
              (await (th/wait-for #(= 3 (count @events)) "shared-board workspace navigation"))
              (t/is (= :app.main.data.common/go-to-viewer (ptk/type (last @events))))
              (let [result (await (get-watch-events (last @events) {}))]
                (t/is (= {:section "interactions" :frame-id board-id}
                         (:params @(last result)))))))))))))
