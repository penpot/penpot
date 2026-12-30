;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.comments-menus-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react" :as react]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.main.data.comments :as dcm]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.layout.menu :as menu]
   [app.main.ui.viewer.comments :as viewer]
   [app.main.ui.workspace.comments :as workspace]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as th]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(def ^:private labels
  {"labels.comments" "Comments"
   "labels.show-all-comments" "Show all comments"
   "labels.show-your-comments" "Show your comments"
   "labels.show-mentions" "Show mentions"
   "labels.hide-resolved-comments" "Hide resolved comments"
   "labels.show-comments-list" "Show comments list"})

(defn- translate
  ([key] (get labels key key))
  ([key & _args] (get labels key key)))

(def ^:private dom-globals
  ["CSS" "NodeFilter" "MutationObserver" "Node" "Element" "HTMLElement"
   "HTMLButtonElement" "HTMLInputElement" "HTMLTextAreaElement"
   "HTMLSelectElement" "SVGElement" "SVGSVGElement" "ShadowRoot"
   "DOMRect" "getComputedStyle" "CustomEvent" "KeyboardEvent"
   "MouseEvent" "PointerEvent" "requestAnimationFrame"
   "cancelAnimationFrame"])

(defn- ^:async with-mounted
  [component props initial-local f]
  (let [window        (.-window (JSDOM. "<!doctype html><html><body><div id='root'></div></body></html>"
                                        #js {:pretendToBeVisual true}))
        document      (.-document window)
        node          (.getElementById document "root")
        root          (rdc/createRoot node)
        local         (atom initial-local)
        emitted       (atom [])
        old-win       (.-window js/globalThis)
        old-doc       (.-document js/globalThis)
        old-act       (.-IS_REACT_ACT_ENVIRONMENT js/globalThis)
        previous      (into {} (map (fn [k] [k (unchecked-get js/globalThis k)])) dom-globals)
        record-event  (fn [event]
                        (swap! emitted conj event)
                        (swap! local #(:comments-local (ptk/update event {:comments-local %}))))
        emit          (fn
                        ([] nil)
                        ([event] (record-event event))
                        ([event & events]
                         (doseq [event (cons event events)]
                           (record-event event))
                         nil))]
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
       {refs/comments-local local
        i18n/tr translate
        st/emit! emit
        globals/document document
        globals/window window}
       (try
         (rd/flushSync #(.render root (mf/element component props)))
         (await (f node window local emitted))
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

(defn- get-menu-item
  [window id]
  (.querySelector (.-body (.-document window))
                  (str "[role='menu'] [data-testid='" id "']")))

(defn- ^:async open-menu
  [node window]
  (let [button (.querySelector node "button")]
    (t/is (some? button) "the menu trigger is rendered")
    (when button
      (when-not (= "true" (.getAttribute button "aria-expanded"))
        (await (click button)))
      (await (th/wait-for #(some? (.querySelector (.-body (.-document window)) "[role='menu']"))
                          "the comments menu opens")))))

(defn- ^:async wait-menu-closed
  [node window]
  (await
   (th/wait-for
    #(let [button (.querySelector node "button")]
       (and (= "false" (.getAttribute button "aria-expanded"))
            (nil? (.querySelector (.-body (.-document window)) "[role='menu']"))))
    "the comments menu closes")))

(defn- selected?
  [window id]
  (some? (.querySelector (get-menu-item window id) "svg")))

(t/deftest ^:async viewer-filter-selection-updates-mode-tick-and-closes
  (await
   (with-mounted
     viewer/comments-menu #js {} {:mode :all :show :all :show-sidebar? false}
     (^:async fn [node window local emitted]
       (let [trigger (.querySelector node "[data-testid='viewer-comments-dropdown']")]
         (t/is (some? trigger))
         (t/is (= "Comments" (.-textContent trigger)))
         (await (open-menu node window))
         (t/is (= ["Show all comments" "Show your comments" "Show mentions"]
                  (mapv #(.-textContent (get-menu-item window %))
                        ["all" "yours" "mentions"])))
         (let [menu (.querySelector (.-body (.-document window)) "[role='menu']")]
           (t/is (re-find #"comments-menu" (.-className menu)))
           (t/is (= "272px" (.-maxInlineSize (.-style menu)))))
         (t/is (selected? window "all"))
         (t/is (not (selected? window "yours")))
         (await (click (get-menu-item window "yours")))
         (await (th/wait-for #(= 1 (count @emitted)) "the viewer filter event"))
         (await (wait-menu-closed node window))
         (t/is (= :yours (:mode @local)))
         (t/is (= ::dcm/update-filters (ptk/type (first @emitted))))
         (await (open-menu node window))
         (t/is (selected? window "yours"))
         (t/is (not (selected? window "all"))))))))

(t/deftest ^:async viewer-resolved-toggle-updates-show-and-closes
  (await
   (with-mounted
     viewer/comments-menu #js {} {:mode :all :show :all :show-sidebar? false}
     (^:async fn [node window local _emitted]
       (await (open-menu node window))
       (t/is (= "Hide resolved comments"
                (.-textContent (get-menu-item window "pending"))))
       (t/is (not (selected? window "pending")))
       (await (click (get-menu-item window "pending")))
       (await (wait-menu-closed node window))
       (t/is (= :pending (:show @local)))
       (await (open-menu node window))
       (t/is (selected? window "pending"))
       (await (click (get-menu-item window "pending")))
       (await (wait-menu-closed node window))
       (t/is (= :all (:show @local)))))))

(t/deftest ^:async viewer-list-toggle-updates-options-and-closes
  (await
   (with-mounted
     viewer/comments-menu #js {} {:mode :all :show :all :show-sidebar? false}
     (^:async fn [node window local _emitted]
       (await (open-menu node window))
       (t/is (= "Show comments list"
                (.-textContent (get-menu-item window "show"))))
       (t/is (not (selected? window "show")))
       (await (click (get-menu-item window "show")))
       (await (wait-menu-closed node window))
       (t/is (true? (:show-sidebar? @local)))
       (await (open-menu node window))
       (t/is (selected? window "show"))
       (await (click (get-menu-item window "show")))
       (await (wait-menu-closed node window))
       (t/is (false? (:show-sidebar? @local)))))))

(t/deftest ^:async sidebar-filter-selection-updates-label-tick-and-closes
  (await
   (with-mounted
     workspace/sidebar-options #js {:from-viewer false} {:show :all}
     (^:async fn [node window local _emitted]
       (t/is (= "Show all comments" (.-textContent (.querySelector node "button"))))
       (await (open-menu node window))
       (let [menu (.querySelector (.-body (.-document window)) "[role='menu']")]
         (t/is (re-find #"comment-mode-menu" (.-className menu)))
         (t/is (= "256px" (.-maxInlineSize (.-style menu)))))
       (t/is (selected? window "all"))
       (await (click (get-menu-item window "mentions")))
       (await (wait-menu-closed node window))
       (t/is (= :mentions (:mode @local)))
       (t/is (= "Show mentions" (.-textContent (.querySelector node "button"))))
       (await (open-menu node window))
       (t/is (selected? window "mentions"))
       (t/is (not (selected? window "all")))))))

(t/deftest ^:async sidebar-resolved-toggle-preserves-viewer-trigger-and-closes
  (await
   (with-mounted
     workspace/sidebar-options #js {:from-viewer true} {:mode :all :show :pending}
     (^:async fn [node window local _emitted]
       (let [trigger  (.querySelector node "button")
             wrapper  (.-parentElement trigger)]
         (t/is (re-find #"mode-dropdown-trigger" (.-className wrapper)))
         (t/is (re-find #"viewer-mode-dropdown-trigger" (.-className wrapper))))
       (await (open-menu node window))
       (t/is (selected? window "pending"))
       (await (click (get-menu-item window "pending")))
       (await (wait-menu-closed node window))
       (t/is (= :all (:show @local)))))))

(t/deftest menu-selection-conversion-ignores-select-all
  (t/is (nil? (menu/selection->array "all"))))

(t/deftest menu-selection-conversion-unwraps-a-set
  (let [selection (js/Set. #js ["pending"])]
    (t/is (= ["pending"] (array-seq (menu/selection->array selection))))))
