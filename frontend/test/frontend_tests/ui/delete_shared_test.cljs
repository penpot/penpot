;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.delete-shared-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react" :as react]
   ["react-dom/client" :as rdc]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.delete-shared :as dialog]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(defn- ^:async with-dialog
  [origin count-libraries response test-fn]
  (let [window       (.-window (JSDOM. "<!doctype html><div id='root'></div>"))
        document     (.-document window)
        container    (.getElementById document "root")
        root         (rdc/createRoot container)
        old-window   (.-window js/globalThis)
        old-document (.-document js/globalThis)
        old-act      (.-IS_REACT_ACT_ENVIRONMENT js/globalThis)
        accepted     (atom 0)
        cancelled    (atom 0)]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) true)
    (try
      (await
       (mock/with-mocks*
         {globals/document document
          rp/cmd! (mock/stub (fn [_ _] response))
          st/emit! (mock/stub (fn [& _]))
          i18n/tr (fn ([key] key) ([key & _] key))}
         (try
           (await (react/act
                   #(.render root
                             (mf/element dialog/delete-shared-dialog
                                         {:ids [:library]
                                          :origin origin
                                          :count-libraries count-libraries
                                          :on-accept (fn [] (swap! accepted inc))
                                          :on-cancel (fn [] (swap! cancelled inc))}))))
           (await (test-fn window container accepted cancelled))
           (finally
             (await (react/act #(.unmount root)))))))
      (finally
        (.close window)
        (set! (.-window js/globalThis) old-window)
        (set! (.-document js/globalThis) old-document)
        (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) old-act)))))

(t/deftest ^:async unpublish-warns-while-references-are-pending
  (await (with-dialog :unpublish 1 (rx/subject)
           (fn [_ container _ _]
             (t/is (str/includes? (.-textContent container) "modals.unpublish-shared-confirm.warning"))
             (t/is (not (str/includes? (.-textContent container) "no-files-message")))))))

(t/deftest ^:async unpublish-warns-when-references-fail
  (await (with-dialog :unpublish 2 (rx/throw (js/Error. "failed"))
           (fn [_ container _ _]
             (t/is (str/includes? (.-textContent container) "modals.unpublish-shared-confirm.warning"))
             (t/is (not (str/includes? (.-textContent container) "no-files-message")))))))

(t/deftest ^:async unpublish-warns-when-references-are-empty
  (await (with-dialog :unpublish 1 (rx/of [])
           (fn [_ container _ _]
             (t/is (str/includes? (.-textContent container) "modals.unpublish-shared-confirm.warning"))
             (t/is (not (str/includes? (.-textContent container) "no-files-message")))))))

(t/deftest ^:async delete-and-move-have-distinct-warnings
  (await (with-dialog :delete 2 (rx/of [])
           (fn [_ container _ _]
             (t/is (str/includes? (.-textContent container) "modals.delete-shared-confirm.warning"))
             (t/is (not (str/includes? (.-textContent container) "modals.unpublish-shared-confirm.warning"))))))
  (await (with-dialog :move 1 (rx/of [])
           (fn [_ container _ _]
             (t/is (not (str/includes? (.-textContent container) "confirm.warning")))))))

(t/deftest ^:async cancel-does-not-accept
  (await (with-dialog :unpublish 1 (rx/subject)
           (^:async fn [_ container accepted cancelled]
             (let [buttons (.querySelectorAll container "button")]
               (await (react/act #(.click (.item buttons 1)))))
             (t/is (= 0 @accepted))
             (t/is (= 1 @cancelled))))))

(t/deftest ^:async button-confirms-the-action
  (await (with-dialog :delete 1 (rx/subject)
           (^:async fn [_ container accepted _]
             (let [buttons (.querySelectorAll container "button")]
               (await (react/act #(.click (.item buttons 2)))))
             (t/is (= 1 @accepted))))))

(t/deftest ^:async move-button-confirms-the-action
  (await (with-dialog :move 1 (rx/of [{:id :consumer :name "Consumer"}])
           (^:async fn [_ container accepted _]
             (t/is (str/includes? (.-textContent container) "Consumer"))
             (let [buttons (.querySelectorAll container "button")]
               (await (react/act #(.click (.item buttons 2)))))
             (t/is (= 1 @accepted))))))

(t/deftest ^:async enter-confirms-the-action
  (await (with-dialog :unpublish 1 (rx/subject)
           (^:async fn [window _ accepted _]
             (await (react/act #(.dispatchEvent (.-document window)
                                                (new (.-KeyboardEvent window) "keydown" #js {:key "Enter" :keyCode 13 :bubbles true}))))
             (t/is (= 1 @accepted))))))
