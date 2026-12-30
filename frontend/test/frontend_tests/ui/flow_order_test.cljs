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
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [app.main.store :as st]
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

(defn- get-workspace-markup
  [flows]
  (with-redefs [workspace/flow-item* (fn [props]
                                       (react/createElement "span" nil (:name (.-flow ^js props))))]
    (rds/renderToStaticMarkup (mf/element workspace/page-flows* #js {:flows flows}))))

(def ^:private dom-globals
  ["CSS" "NodeFilter" "MutationObserver" "Node" "Element" "HTMLElement"
   "HTMLButtonElement" "HTMLInputElement" "HTMLTextAreaElement"
   "HTMLSelectElement" "SVGElement" "SVGSVGElement" "ShadowRoot"
   "DOMRect" "getComputedStyle" "CustomEvent" "KeyboardEvent"
   "MouseEvent" "PointerEvent" "requestAnimationFrame"
   "cancelAnimationFrame"])

(defn- ^:async with-mounted
  [component props f]
  (let [window    (.-window (JSDOM. "<!doctype html><html><body><div id='root'></div></body></html>"
                                    #js {:pretendToBeVisual true}))
        document  (.-document window)
        node      (.getElementById document "root")
        root      (rdc/createRoot node)
        rerender  (fn [next-props]
                    (rd/flushSync #(.render root (mf/element component next-props))))
        old-win   (.-window js/globalThis)
        old-doc   (.-document js/globalThis)
        old-act   (.-IS_REACT_ACT_ENVIRONMENT js/globalThis)
        previous  (into {} (map (fn [k] [k (unchecked-get js/globalThis k)])) dom-globals)]
    (set! (.-scrollTo (.-prototype (.-Element window))) (fn [& _]))
    (set! (.-scrollIntoView (.-prototype (.-Element window))) (fn [& _]))
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) true)
    (doseq [k dom-globals]
      (let [value (unchecked-get window k)]
        (when (some? value)
          (unchecked-set js/globalThis k value))))
    (await
     (mock/with-mocks*
       {globals/document document
        globals/window window}
       (try
         (rerender props)
         (await (f node window document rerender))
         (finally
           (try
             (rd/flushSync #(.unmount root))
             (await (js/Promise. (fn [resolve] (js/setImmediate resolve))))
             (finally
               (doseq [[k v] previous]
                 (unchecked-set js/globalThis k v))
               (set! (.-window js/globalThis) old-win)
               (set! (.-document js/globalThis) old-doc)
               (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) old-act)
               (.close window)))))))))

(defn- ^:async click
  [node]
  (await (react/act #(.click node))))

(defn- get-menu-body
  [window]
  (.-body (.-document window)))

(defn- menu-items
  [window]
  (array-seq (.querySelectorAll (get-menu-body window) "[role='menu'] [data-testid]")))

(defn- get-menu-item
  [window id]
  (.querySelector (get-menu-body window)
                  (str "[role='menu'] [data-testid='" id "']")))

(defn- ^:async open-menu
  [node window]
  (let [button (.querySelector node "button")]
    (when-not (= "true" (.getAttribute button "aria-expanded"))
      (await (click button)))
    (await (th/wait-for #(some? (.querySelector (get-menu-body window) "[role='menu']"))
                        "viewer menu opens"))))

(defn- ^:async wait-menu-closed
  [node]
  (await (th/wait-for #(= "false" (.getAttribute (.querySelector node "button") "aria-expanded"))
                      "viewer menu closes")))

(defn- ^:async select-menu-item
  [node window id expected-event-count events]
  (await (open-menu node window))
  (await (click (get-menu-item window id)))
  (await (th/wait-for #(= expected-event-count (count @events))
                      (str "viewer menu item " id " selection")))
  (await (wait-menu-closed node))
  (last @events))

(defn- ^:async get-viewer-flow-names
  [flows]
  (await
   (with-mounted
     viewer/flows-menu*
     #js {:page {:flows flows :frames [{:id board-id}]} :index 0}
     (^:async fn [node window _document _rerender]
       (await (open-menu node window))
       (mapv #(.-textContent %) (menu-items window))))))

(t/deftest ^:async viewer-menu-renders-the-ordered-flows
  (let [flows (get-flows)]
    (t/is (= ["Alpha" "Beta"]
             (await (get-viewer-flow-names flows))))
    (t/is (= ["Aardvark" "Alpha"]
             (await (get-viewer-flow-names (assoc-in flows [second-id :name] "Aardvark")))))))

(t/deftest workspace-menu-renders-the-ordered-flows
  (let [markup (get-workspace-markup (get-flows))
        renamed (get-workspace-markup (assoc-in (get-flows) [second-id :name] "Aardvark"))]
    (t/is (= [">Alpha</span>" ">Beta</span>"]
             (mapv first (re-seq #">(Alpha|Beta)</span>" markup))))
    (t/is (= [">Aardvark</span>" ">Alpha</span>"]
             (mapv first (re-seq #">(Aardvark|Alpha)</span>" renamed))))))

(t/deftest ^:async flow-menus-order-numeric-names-naturally
  (let [flows {first-id {:id first-id :name "Flow 10" :starting-frame board-id}
               second-id {:id second-id :name "Flow 2" :starting-frame board-id}}
        names #(mapv first (re-seq #">Flow (2|10)</span>" %))
        expected [">Flow 2</span>" ">Flow 10</span>"]]
    (t/is (= ["Flow 2" "Flow 10"] (await (get-viewer-flow-names flows))))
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
          (^:async fn [node window _document _rerender]
            (let [button (.querySelector node "button")]
              (t/is (= "Shared" (.-textContent button)))
              (await (open-menu node window))
              (t/is (= (mapv str [first-id second-id third-id])
                       (mapv #(.getAttribute % "data-testid") (menu-items window))))
              (t/is (some? (.querySelector (get-menu-item window (str third-id)) "svg")))
              (t/is (nil? (.querySelector (get-menu-item window (str first-id)) "svg")))
              (let [event (await (select-menu-item node window (str first-id) 1 events))]
                (t/is (= 1 (await (get-viewer-index event)))))
              (t/is (= "Duplicate" (.-textContent button)))
              (await (open-menu node window))
              (t/is (some? (.querySelector (get-menu-item window (str first-id)) "svg")))
              (t/is (nil? (.querySelector (get-menu-item window (str third-id)) "svg")))
              (let [event (await (select-menu-item node window (str second-id) 2 events))]
                (t/is (= 2 (await (get-viewer-index event)))))
              (await (open-menu node window))
              (t/is (some? (.querySelector (get-menu-item window (str second-id)) "svg")))
              (t/is (nil? (.querySelector (get-menu-item window (str first-id)) "svg")))
              (let [event (await (select-menu-item node window (str third-id) 3 events))]
                (t/is (= 1 (await (get-viewer-index event)))))
              (t/is (= "Shared" (.-textContent button)))
              (await (open-menu node window))
              (t/is (some? (.querySelector (get-menu-item window (str third-id)) "svg")))
              (t/is (nil? (.querySelector (get-menu-item window (str second-id)) "svg")))))))))))

(t/deftest ^:async viewer-flow-selection-reactivates-current-flow
  (let [events (atom [])
        flows  (get-interaction-flows)
        page   {:flows flows
                :frames [{:id board-id} {:id other-board-id}]}]
    (await
     (mock/with-mocks*
       {st/emit! (mock/stub #(swap! events conj %))}
       (await
        (with-mounted
          viewer/flows-menu*
          #js {:page page :index 0}
          (^:async fn [node window _document rerender]
            (await (open-menu node window))
            (t/is (some? (.querySelector (get-menu-item window (str third-id)) "svg")))
            (let [event (await (select-menu-item node window (str third-id) 1 events))]
              (t/is (some? event))
              (t/is (= 1 (await (get-viewer-index event)))))
            (await (react/act #(rerender #js {:page page :index 1})))
            (await (open-menu node window))
            (t/is (some? (.querySelector (get-menu-item window (str third-id)) "svg")))
            (let [event (await (select-menu-item node window (str third-id) 2 events))]
              (await (th/settle))
              (t/is (= 2 (count @events)))
              (t/is (some? event))
              (t/is (= 1 (await (get-viewer-index event))))))))))))

(t/deftest ^:async viewer-flow-menu-has-fallback-accessible-label
  (await
   (with-mounted
     viewer/flows-menu*
     #js {:page {:flows (get-interaction-flows)
                 :frames [{:id fallback-board-id}]}
          :index 0}
     (^:async fn [node window document _rerender]
       (let [button (.querySelector node "button")]
         (t/is (= "workspace.options.flows.flow-starts" (.-textContent button))))
       (await (open-menu node window))
       (let [menu       (.querySelector (get-menu-body window) "[role='menu']")
             label-id   (.getAttribute menu "aria-labelledby")
             label-node (.getElementById document label-id)]
         (t/is (some? label-node))
         (t/is (= "workspace.options.flows.flow-starts" (.-textContent label-node))))))))

(t/deftest ^:async viewer-interactions-mode-selection-updates-mode-and-marks-tick
  (let [events (atom [])]
    (await
     (mock/with-mocks*
       {st/emit! (mock/stub #(swap! events conj %))}
       (await
        (with-mounted
          viewer/interactions-menu*
          #js {:interactionsMode :show}
          (^:async fn [node window _document rerender]
            (await (open-menu node window))
            (t/is (some? (.querySelector (get-menu-item window "show") "svg")))
            (t/is (nil? (.querySelector (get-menu-item window "hide") "svg")))
            (t/is (= "true" (.getAttribute (get-menu-item window "show") "aria-checked")))
            (t/is (= "false" (.getAttribute (get-menu-item window "hide") "aria-checked")))
            (let [event (await (select-menu-item node window "hide" 1 events))
                  state (ptk/update event {:viewer-local {}})]
              (t/is (= :app.main.data.viewer/set-interactions-mode (ptk/type event)))
              (t/is (= :hide (get-in state [:viewer-local :interactions-mode])))
              (t/is (false? (get-in state [:viewer-local :show-interactions]))))
            (await (react/act #(rerender #js {:interactionsMode :hide})))
            (await (open-menu node window))
            (t/is (nil? (.querySelector (get-menu-item window "show") "svg")))
            (t/is (some? (.querySelector (get-menu-item window "hide") "svg")))
            (t/is (= "false" (.getAttribute (get-menu-item window "show") "aria-checked")))
            (t/is (= "true" (.getAttribute (get-menu-item window "hide") "aria-checked"))))))))))

(t/deftest ^:async viewer-interactions-mode-reactivates-current-selection
  (let [events (atom [])]
    (await
     (mock/with-mocks*
       {st/emit! (mock/stub #(swap! events conj %))}
       (await
        (with-mounted
          viewer/interactions-menu*
          #js {:interactionsMode :show}
          (^:async fn [node window _document _rerender]
            (let [event (await (select-menu-item node window "show" 1 events))]
              (await (th/settle))
              (t/is (= 1 (count @events)))
              (t/is (some? event))
              (t/is (= :app.main.data.viewer/set-interactions-mode (ptk/type event)))
              (let [state (ptk/update event {:viewer-local {}})]
                (t/is (= :show (get-in state [:viewer-local :interactions-mode]))))))))))))

(t/deftest ^:async workspace-flow-start-controls-navigate-to-each-board
  (let [events (atom [])
        flows  (get-interaction-flows)]
    (await
     (mock/with-mocks*
       {st/emit! (mock/stub #(swap! events conj %))}
       (await
        (with-mounted
          workspace/page-flows* #js {:flows flows}
          (^:async fn [node _window _document _rerender]
            (let [inputs  (array-seq (.querySelectorAll node "input"))
                  buttons (mapv #(.querySelector (.-parentElement (.-parentElement %)) "button") inputs)]
              (t/is (= ["Duplicate" "Duplicate" "Shared"] (mapv #(.-value %) inputs)))
              (await (click (nth buttons 0)))
              (await (th/wait-for #(= 1 (count @events)) "first workspace navigation"))
              (t/is (= :app.main.data.common/go-to-viewer (ptk/type (last @events))))
              (let [result (await (get-watch-events (last @events) {}))]
                (t/is (= {:section "interactions" :frame-id board-id}
                         (:params @(last result)))))
              (await (click (nth buttons 1)))
              (await (th/wait-for #(= 2 (count @events)) "second workspace navigation"))
              (t/is (= :app.main.data.common/go-to-viewer (ptk/type (last @events))))
              (let [result (await (get-watch-events (last @events) {}))]
                (t/is (= {:section "interactions" :frame-id other-board-id}
                         (:params @(last result)))))
              (await (click (nth buttons 2)))
              (await (th/wait-for #(= 3 (count @events)) "shared-board workspace navigation"))
              (t/is (= :app.main.data.common/go-to-viewer (ptk/type (last @events))))
              (let [result (await (get-watch-events (last @events) {}))]
                (t/is (= {:section "interactions" :frame-id board-id}
                         (:params @(last result)))))))))))))
