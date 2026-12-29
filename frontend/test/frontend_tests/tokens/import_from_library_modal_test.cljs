;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.tokens.import-from-library-modal-test
  (:require
   [app.main.data.modal :as modal]
   [app.main.data.workspace.tokens.library-edit :as dwtl]
   [app.main.store :as st]
   [app.main.ui.workspace.tokens.import-from-library :as import-from-library]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.transfer-dialog :as fixture]
   [potok.v2.core :as ptk]))

(defn- ^:async with-import-dialog
  [props f]
  (await
   (fixture/with-dom
     {:tokens/import-from-library
      import-from-library/import-modal-library*}
     (^:async fn [{:keys [app window document] :as context}]
       (let [events (atom [])]
         (await
          (mock/with-mocks*
            {globals/document document
             globals/window window
             st/state (atom {})
             dom/get-root (fn [] app)
             i18n/tr (fn ([key] key) ([key & _] key))
             st/emit! (mock/stub (fn [& emitted] (swap! events into emitted)))}
            (await
             (fixture/with-mounted-dialog
               context :tokens/import-from-library props
               (^:async fn [context]
                 (await (f (assoc context :events events)))))))))))))

(defn- press-enter
  [window target]
  (let [event (new (.-KeyboardEvent window) "keydown"
                   #js {:key "Enter" :code "Enter" :bubbles true :cancelable true})]
    (.dispatchEvent target event)
    event))

(t/deftest ^:async import-modal-library-accepts-enter-when-dialog-is-focused
  (await
   (with-import-dialog
     #js {:file-id (random-uuid)
          :library-id (random-uuid)}
     (^:async fn [{:keys [container window document events]}]
       (let [dialog (.querySelector container "[role='dialog']")
             event  (press-enter window dialog)]
         (t/is (some? dialog))
         (t/is (identical? dialog (.-activeElement document)))
         (t/is (true? (.-defaultPrevented event)))
         (t/is (= [::dwtl/import-tokens-lib
                   ::modal/hide-modal
                   ::modal/show-modal]
                  (mapv ptk/type @events))))))))
