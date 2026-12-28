;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.delete-shared-test
  (:require
   [app.common.uuid :as uuid]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.delete-shared :as dialog]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.transfer-dialog :as fixture]))

(def ^:private distinct-references
  @#'dialog/distinct-references)

(t/deftest a-file-using-several-of-the-libraries-is-listed-once
  (let [file-a (uuid/next)
        file-b (uuid/next)]
    (t/is (= [[file-a "File A"] [file-b "File B"]]
             (distinct-references [[file-a "File A"] [file-b "File B"] [file-a "File A"]])))))

(defn- ^:async with-dialog
  [origin count-libraries response test-fn]
  (let [accepted  (atom 0)
        cancelled (atom 0)]
    (await
     (fixture/with-dom
       {:delete-shared-libraries dialog/delete-shared-dialog}
       (^:async fn [{:keys [window document app] :as context}]
         (await
          (mock/with-mocks*
            {globals/document document
             globals/window window
             dom/get-root (fn [] app)
             dom/get-body (fn [] (.-body ^js document))
             rp/cmd! (mock/stub (fn [_ _] response))
             st/emit! (mock/stub (fn [& _]))
             i18n/tr (fn ([key] key) ([key & _] key))}
            (await
             (fixture/with-mounted-dialog
               context
               :delete-shared-libraries
               {:ids [:library]
                :origin origin
                :count-libraries count-libraries
                :on-accept #(swap! accepted inc)
                :on-cancel #(swap! cancelled inc)}
               (^:async fn [{:keys [container]}]
                 (await (test-fn window container accepted cancelled))))))))))))

(defn- ^js find-button
  [^js container label]
  (some (fn [^js button]
          (when (= label (.-textContent button))
            button))
        (array-seq (.querySelectorAll container "button"))))

(defn- ^js press-enter
  [^js window ^js target]
  (let [event (new (.-KeyboardEvent window) "keydown"
                   #js {:key "Enter" :code "Enter" :bubbles true :cancelable true})]
    (.dispatchEvent target event)
    event))

(t/deftest ^:async unpublish-warns-while-references-are-pending
  (await (with-dialog :unpublish 1 (rx/subject)
           (fn [_ ^js container _ _]
             (t/is (str/includes? (.-textContent container) "modals.unpublish-shared-confirm.warning"))
             (t/is (not (str/includes? (.-textContent container) "no-files-message")))))))

(t/deftest ^:async unpublish-warns-when-references-fail
  (let [response (rx/observe-on :asap (rx/throw (js/Error. "failed")))]
    (await (with-dialog :unpublish 2 response
             (^:async fn [_ ^js container _ _]
               (await (async/settle))
               (t/is (str/includes? (.-textContent container) "modals.unpublish-shared-confirm.warning"))
               (t/is (not (str/includes? (.-textContent container) "no-files-message"))))))))

(t/deftest ^:async unpublish-warns-when-references-are-empty
  (let [response (rx/observe-on :asap (rx/of []))]
    (await (with-dialog :unpublish 1 response
             (^:async fn [_ ^js container _ _]
               (await (async/settle))
               (t/is (str/includes? (.-textContent container) "modals.unpublish-shared-confirm.warning"))
               (t/is (not (str/includes? (.-textContent container) "no-files-message"))))))))

(t/deftest ^:async delete-and-move-have-distinct-warnings
  (await (with-dialog :delete 2 (rx/of [])
           (fn [_ ^js container _ _]
             (t/is (str/includes? (.-textContent container) "modals.delete-shared-confirm.warning"))
             (t/is (not (str/includes? (.-textContent container) "modals.unpublish-shared-confirm.warning"))))))
  (await (with-dialog :move 1 (rx/of [])
           (fn [_ ^js container _ _]
             (t/is (not (str/includes? (.-textContent container) "confirm.warning")))))))

(t/deftest ^:async cancel-does-not-accept
  (await (with-dialog :unpublish 1 (rx/subject)
           (fn [_ container accepted cancelled]
             (.click (find-button container "labels.cancel"))
             (t/is (= 0 @accepted))
             (t/is (= 1 @cancelled))))))

(t/deftest ^:async button-confirms-the-action
  (await (with-dialog :delete 1 (rx/subject)
           (fn [_ container accepted _]
             (.click (find-button container "modals.delete-shared-confirm.accept"))
             (t/is (= 1 @accepted))))))

(t/deftest ^:async move-button-confirms-the-action
  (await (with-dialog :move 1 (rx/of [{:id :consumer :name "Consumer"}])
           (^:async fn [_ ^js container accepted _]
             (await (async/wait-for #(str/includes? (.-textContent container) "Consumer")
                                    "the referenced consumer is displayed"))
             (.click (find-button container "modals.move-shared-confirm.accept"))
             (t/is (= 1 @accepted))))))

(t/deftest ^:async enter-on-the-dialog-confirms-the-action
  (await (with-dialog :unpublish 1 (rx/subject)
           (fn [window ^js container accepted _]
             (let [^js dialog (.querySelector container "[role='dialog']")]
               (t/is (dom/active? dialog))
               (t/is (true? (.-defaultPrevented (press-enter window dialog)))))
             (t/is (= 1 @accepted))))))

(t/deftest ^:async enter-outside-the-dialog-does-not-confirm-the-action
  (await (with-dialog :unpublish 1 (rx/subject)
           (fn [^js window _ accepted _]
             (t/is (false? (.-defaultPrevented (press-enter window (.-document window)))))
             (t/is (= 0 @accepted))))))
