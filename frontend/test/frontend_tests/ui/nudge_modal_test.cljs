;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.nudge-modal-test
  (:require
   [app.main.data.modal :as modal]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.workspace.nudge :as nudge]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.transfer-dialog :as fixture]
   [potok.v2.core :as ptk]))

(defn- ^:async with-nudge-dialog
  [f]
  (await
   (fixture/with-dom
     {:nudge-option nudge/nudge-modal}
     (^:async fn [{:keys [app window document] :as context}]
       (let [events (atom [])]
         (await
          (mock/with-mocks*
            {globals/document document
             globals/window window
             refs/profile (atom nil)
             dom/get-root (fn [] app)
             i18n/tr (fn ([key] key) ([key & _] key))
             st/emit! (mock/stub (fn [& emitted] (swap! events into emitted)))}
            (await
             (fixture/with-mounted-dialog
               context :nudge-option {}
               (^:async fn [context]
                 (await (f (assoc context :events events)))))))))))))

(defn- press-enter
  [window target]
  (let [event (new (.-KeyboardEvent window) "keydown"
                   #js {:key "Enter" :code "Enter" :bubbles true :cancelable true})]
    (.dispatchEvent target event)
    event))

(t/deftest ^:async nudge-modal-accepts-enter-while-dialog-is-focused
  (await
   (with-nudge-dialog
     (^:async fn [{:keys [container window document events]}]
       (let [dialog (.querySelector container "[role='dialog']")
             event  (press-enter window dialog)]
         (t/is (some? dialog))
         (t/is (identical? dialog (.-activeElement document)))
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::modal/hide-modal] (mapv ptk/type @events))))))))

(t/deftest ^:async nudge-modal-leaves-enter-to-focused-numeric-input
  (await
   (with-nudge-dialog
     (^:async fn [{:keys [container window document events]}]
       (let [input (.querySelector container "input#nudge-small")]
         (t/is (some? input))
         (set! (.-attachEvent input) (fn [_ _]))
         (set! (.-detachEvent input) (fn [_ _]))
         (.focus input)
         (await (async/settle))
         (t/is (identical? input (.-activeElement document)))
         (let [event (press-enter window input)]
           (t/is (false? (.-defaultPrevented event)))
           (t/is (empty? @events))))))))
