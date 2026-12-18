;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.notifications-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react" :as react]
   ["react-dom/client" :as rdc]
   [app.main.data.notifications :as ntf]
   [app.main.store :as st]
   [app.main.ui.notifications :as ui]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [okulary.core :as l]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(defn- ^:async with-notifications
  [f]
  (let [window       (.-window (JSDOM. "<!doctype html><div id='root'></div>"))
        document     (.-document window)
        old-window   (.-window js/globalThis)
        old-document (.-document js/globalThis)
        old-act      (.-IS_REACT_ACT_ENVIRONMENT js/globalThis)
        container    (.getElementById document "root")
        store        (ptk/store {:state {:route {:data {:name :workspace}}
                                         :workspace-load-id :opening}
                                 :on-error #(t/is false (str %))})
        emit         (fn [& events] (react/act #(apply ptk/emit! store events)))
        click        (fn [^js node] (react/act #(.click node)))]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) true)
    (try
      (await
       (mock/with-mocks*
         {ui/ref:notification (l/derived :notification store)
          ui/ref:editor-notifications (l/derived ntf/get-editor-notifications store)
          st/state store
          st/emit! (fn
                     ([event] (ptk/emit! store event))
                     ([event & events] (apply ptk/emit! store event events)))}
         (let [root (rdc/createRoot container)]
           (try
             (await (react/act #(.render root (mf/html [:> ui/current-notification*]))))
             (await (f container emit click))
             (finally
               (await (react/act #(.unmount root))))))))
      (finally
        (rx/dispose! store)
        (.close window)
        (set! (.-window js/globalThis) old-window)
        (set! (.-document js/globalThis) old-document)
        (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) old-act)))))

(defn- retry-notice
  [retries]
  (ntf/show {:content "Retry reading the consumer" :type :toast
             :links [{:label "Retry" :callback (fn [_] (swap! retries inc))}]}))

(defn- four-toasts
  [retries]
  [(retry-notice retries)
   (ntf/show {:content "Library rejected" :type :toast})
   (ntf/show {:content "Snapshot saved" :type :toast})
   (ntf/show {:content "Tokens updated" :type :toast})])

(defn- sync-dialog
  [actions]
  (let [act (fn [action]
              (fn [_]
                (swap! actions conj action)
                (st/emit! (ntf/hide :tag :sync-dialog))))]
    (ntf/dialog :content "There are updates in shared libraries"
                :tag :sync-dialog
                :cancel {:label "Dismiss" :callback (act :dismiss)}
                :accept {:label "Update" :callback (act :update)})))

(defn- get-dialog-button
  [^js container label]
  (some (fn [^js node] (when (= label (.-textContent node)) node))
        (array-seq (.querySelectorAll container "[data-testid='actionable'] button"))))

(t/deftest ^:async closing-the-library-notice-keeps-the-rendered-retry-action
  (let [retries (atom 0)]
    (await
     (with-notifications
       (^:async fn [^js container emit click]
         (await (emit (retry-notice retries)
                      (ntf/show {:content "Library rejected" :type :toast})))
         (let [alerts (.querySelectorAll container "[role='alert']")]
           (t/is (= 2 (.-length alerts)))
           (await (click (.querySelector (.item alerts 1) "button"))))
         (t/is (= 1 (.-length (.querySelectorAll container "[role='alert']"))))
         (await (click (.querySelector container "[role='alert'] a")))
         (t/is (= 1 @retries)))))))

(t/deftest ^:async retry-and-dismiss-act-independently-when-the-notices-coexist
  (let [retries (atom 0)
        actions (atom [])]
    (await
     (with-notifications
       (^:async fn [^js container emit click]
         (await (apply emit (four-toasts retries)))
         (let [retry    (.querySelector container "[role='alert'] a")
               document (.-ownerDocument container)]
           (.focus retry)
           (await (emit (sync-dialog actions)))
           (t/is (identical? retry (.-activeElement document)))
           (let [alerts (.querySelectorAll container "[role='alert']")]
             (t/is (= 4 (.-length alerts)))
             (await (click (.querySelector (.item alerts 3) "button"))))
           (t/is (= 3 (.-length (.querySelectorAll container "[role='alert']"))))
           (t/is (identical? retry (.querySelector container "[role='alert'] a")))
           (t/is (some? (get-dialog-button container "Dismiss")))
           (await (click retry))
           (t/is (= 1 @retries))
           (t/is (empty? @actions))
           (await (click (get-dialog-button container "Dismiss")))
           (t/is (= [:dismiss] @actions))
           (t/is (nil? (get-dialog-button container "Dismiss")))
           (t/is (identical? retry (.querySelector container "[role='alert'] a")))))))))

(t/deftest ^:async updating-the-library-keeps-the-rendered-retry-action
  (let [retries (atom 0)
        actions (atom [])]
    (await
     (with-notifications
       (^:async fn [^js container emit click]
         (await (emit (sync-dialog actions)))
         (let [^js update (get-dialog-button container "Update")
               document   (.-ownerDocument container)]
           (.focus update)
           (await (apply emit (four-toasts retries)))
           (t/is (identical? update (.-activeElement document)))
           (await (click update))
           (t/is (= [:update] @actions))
           (t/is (nil? (get-dialog-button container "Update")))
           (await (click (.querySelector container "[role='alert'] a")))
           (t/is (= 1 @retries))))))))

(t/deftest ^:async tab-and-enter-keep-their-native-behavior-in-the-shared-scroll-region
  (await
   (with-notifications
     (^:async fn [^js container emit _]
       (await (emit (retry-notice (atom 0))))
       (let [retry    (.querySelector container "[role='alert'] a")
             document (.-ownerDocument container)
             window   (.-defaultView document)
             keys     (atom [])
             press    (fn [key shift]
                        (.dispatchEvent retry (new (.-KeyboardEvent window) "keydown"
                                                   #js {:key key :shiftKey shift
                                                        :bubbles true :cancelable true})))]
         (.addEventListener document "keydown"
                            (fn [^js event]
                              (swap! keys conj (.-key event))
                              (when (contains? #{"Tab" "Enter"} (.-key event))
                                (.preventDefault event))))
         (await (emit (sync-dialog (atom []))))
         (t/is (true? (press "Tab" false)))
         (t/is (true? (press "Tab" true)))
         (t/is (true? (press "Enter" false)))
         (t/is (true? (press "ArrowDown" false)))
         (t/is (= ["ArrowDown"] @keys))
         (await (emit (ntf/hide :tag :sync-dialog)))
         (t/is (false? (press "Tab" false)))
         (t/is (false? (press "Enter" false)))
         (t/is (= ["ArrowDown" "Tab" "Enter"] @keys)))))))
