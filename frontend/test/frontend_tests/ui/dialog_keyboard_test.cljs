;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dialog-keyboard-test
  (:require
   [app.main.data.shortcuts :as shortcuts]
   [app.main.store :as st]
   [app.main.ui.alert :as alert]
   [app.main.ui.confirm :as confirm]
   [app.main.ui.delete-shared :as delete-shared]
   [app.main.ui.modal :refer [dialog*]]
   [app.main.ui.workspace.plugins :as plugins]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.transfer-dialog :as fixture]
   [rumext.v2 :as mf]))

(mf/defc test-dialog*
  []
  [:> dialog* {:size "small"}
   [:div "Dialog content"]])

(defn- ^:async with-dialog
  [components type props f]
  (await
   (fixture/with-dom
     components
     (^:async fn [{:keys [window document app] :as context}]
       (await
        (mock/with-mocks*
          {globals/document document
           globals/window window
           dom/get-root (fn [] app)
           dom/get-body (fn [] (.-body document))
           i18n/tr (fn ([key] key) ([key & _] key))
           st/emit! (mock/stub (fn [& _]))}
          (await
           (fixture/with-mounted-dialog
             context type props
             (^:async fn [context]
               (await (f context)))))))))))

(defn- find-button
  [container label]
  (some (fn [button]
          (when (= label (.-textContent button))
            button))
        (array-seq (.querySelectorAll container "button"))))

(defn- press-enter
  [window target]
  (let [event (new (.-KeyboardEvent window) "keydown"
                   #js {:key "Enter" :code "Enter" :bubbles true :cancelable true})]
    (.dispatchEvent target event)
    event))

(t/deftest suspended-shortcuts-do-not-run-or-prevent-default
  (let [calls     (atom 0)
        prevented (atom 0)
        event     #js {:preventDefault (fn [] (swap! prevented inc))}
        handler   (#'shortcuts/wrap-cb :test (fn [_] (swap! calls inc)))]
    (shortcuts/suspend-shortcuts)
    (try
      (handler event)
      (t/is (= 0 @calls))
      (t/is (= 0 @prevented))
      (finally
        (shortcuts/resume-shortcuts)))
    (handler event)
    (t/is (= 1 @calls))
    (t/is (= 1 @prevented))))

(t/deftest ^:async a-ds-dialog-suspends-shortcuts-while-open
  (let [calls     (atom 0)
        prevented (atom 0)
        event     #js {:preventDefault (fn [] (swap! prevented inc))}
        handler   (#'shortcuts/wrap-cb :test (fn [_] (swap! calls inc)))]
    (await
     (with-dialog
       {:test-dialog test-dialog*}
       :test-dialog
       {}
       (^:async fn [_]
         (handler event)
         (t/is (= 0 @calls))
         (t/is (= 0 @prevented)))))
    (handler event)
    (t/is (= 1 @calls))
    (t/is (= 1 @prevented))))

(t/deftest ^:async confirm-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        canceled (atom 0)]
    (await
     (with-dialog
       {:confirm confirm/confirm-dialog}
       :confirm
       {:title "Title"
        :message "Message"
        :on-accept #(swap! accepted inc)
        :on-cancel #(swap! canceled inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "ds.confirm-cancel")
               accept (find-button container "ds.confirm-ok")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @canceled))
           (.click cancel)
           (t/is (= 1 @canceled))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async alert-does-not-accept-enter-by-default
  (let [accepted (atom 0)]
    (await
     (with-dialog
       {:alert alert/alert-dialog}
       :alert
       {:title "Title"
        :message "Message"
        :on-accept #(swap! accepted inc)}
       (^:async fn [{:keys [container window]}]
         (let [accept (find-button container "ds.alert-ok")
               event  (press-enter window accept)]
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async delete-shared-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        canceled (atom 0)]
    (await
     (with-dialog
       {:delete-shared-libraries delete-shared/delete-shared-dialog}
       :delete-shared-libraries
       {:ids #{}
        :origin :delete
        :count-libraries 1
        :on-accept #(swap! accepted inc)
        :on-cancel #(swap! canceled inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "labels.cancel")
               accept (find-button container "modals.delete-shared-confirm.accept")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @canceled))
           (.click cancel)
           (t/is (= 1 @canceled))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async plugin-permissions-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-permissions plugins/plugins-permissions-dialog}
       :plugin-permissions
       {:plugin {:name "Test" :host "example.com" :permissions #{}}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "ds.confirm-cancel")
               accept (find-button container "ds.confirm-allow")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @closed))
           (.click cancel)
           (t/is (= 1 @closed))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async plugin-permissions-update-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-permissions-update plugins/plugins-permissions-updated-dialog}
       :plugin-permissions-update
       {:plugin {:name "Test" :host "example.com" :permissions #{}}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "ds.confirm-cancel")
               accept (find-button container "ds.confirm-allow")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @closed))
           (.click cancel)
           (t/is (= 1 @closed))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))

(t/deftest ^:async plugin-try-out-does-not-accept-enter-from-cancel
  (let [accepted (atom 0)
        closed   (atom 0)]
    (await
     (with-dialog
       {:plugin-try-out plugins/plugins-try-out-dialog}
       :plugin-try-out
       {:plugin {:name "Test" :host "https://example.com" :icon "icon.png"}
        :on-accept #(swap! accepted inc)
        :on-close #(swap! closed inc)}
       (^:async fn [{:keys [container window]}]
         (let [cancel (find-button container "workspace.plugins.try-out.cancel")
               accept (find-button container "workspace.plugins.try-out.try")
               event  (press-enter window cancel)]
           (t/is (some? cancel))
           (t/is (some? accept))
           (t/is (false? (.-defaultPrevented event)))
           (t/is (= 0 @accepted))
           (t/is (= 0 @closed))
           (.click cancel)
           (t/is (= 1 @closed))
           (t/is (= 0 @accepted))
           (.click accept)
           (t/is (= 1 @accepted))))))))
