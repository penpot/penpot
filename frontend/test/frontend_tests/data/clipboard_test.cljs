;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.clipboard-test
  "`copy-text` reports success only once the clipboard write resolves,
  and an error toast when it rejects (#12648)."
  (:require
   [app.main.data.clipboard :as dclp]
   [app.main.data.notifications :as ntf]
   [app.main.store :as st]
   [app.util.i18n :refer [tr]]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defonce ^:private original-clipboard
  (unchecked-get js/navigator "clipboard"))

(defn- restore-clipboard
  []
  (unchecked-set js/navigator "clipboard" original-clipboard))

(t/use-fixtures :each {:after restore-clipboard})

(defn- set-clipboard
  "Install a `navigator.clipboard` whose `writeText` calls `write`."
  [write]
  (unchecked-set js/navigator "clipboard" #js {:writeText write}))

(defn- get-notification
  [event]
  (:notification (ptk/update event {})))

(defn- ^:async copy
  "Run `copy-text` over the installed clipboard. Resolves to the events
  emitted and the number of `on-copied` calls."
  [text]
  (let [emitted (atom [])
        copied  (atom 0)]
    (await (mock/with-mocks*
             {st/emit! (mock/stub (fn [& events] (swap! emitted into events) nil))}
             (await (dclp/copy-text text #(swap! copied inc)))))
    {:events @emitted :copied @copied}))

(t/deftest ^:async unavailable-clipboard-shows-the-https-error
  (unchecked-set js/navigator "clipboard" nil)
  (let [{:keys [events copied]} (await (copy "width: 100px;"))]
    (t/is (= 0 copied))
    (t/is (= 1 (count events)))
    (t/is (= ::ntf/show (ptk/type (first events))))
    (let [notification (get-notification (first events))]
      (t/is (= :error (:level notification)))
      (t/is (= ntf/default-timeout (:timeout notification)))
      (t/is (= (tr "errors.clipboard-api-unavailable") (:content notification))))))

(t/deftest ^:async denied-write-shows-the-permission-error
  (set-clipboard (fn [_]
                   (js/Promise.reject (js/DOMException. "denied" "NotAllowedError"))))
  (let [{:keys [events copied]} (await (copy "width: 100px;"))]
    (t/is (= 0 copied))
    (t/is (= 1 (count events)))
    (t/is (= (tr "errors.clipboard-permission-denied")
             (:content (get-notification (first events)))))))

(t/deftest ^:async other-rejection-shows-the-copy-failed-error
  (set-clipboard (fn [_]
                   (js/Promise.reject (js/Error. "Document is not focused."))))
  (let [{:keys [events copied]} (await (copy "width: 100px;"))]
    (t/is (= 0 copied))
    (t/is (= 1 (count events)))
    (let [notification (get-notification (first events))]
      (t/is (= :error (:level notification)))
      (t/is (= (tr "errors.clipboard-copy-failed") (:content notification))))))

(t/deftest ^:async successful-write-calls-on-copied-without-a-toast
  (let [written (atom nil)]
    (set-clipboard (fn [text]
                     (reset! written text)
                     (js/Promise.resolve)))
    (let [{:keys [events copied]} (await (copy "width: 100px;"))]
      (t/is (= "width: 100px;" @written))
      (t/is (= 1 copied))
      (t/is (empty? events)))))

(t/deftest ^:async a-throwing-on-copied-is-not-a-clipboard-failure
  (set-clipboard (fn [_] (js/Promise.resolve)))
  (let [emitted (atom [])
        failure (js/Error. "analytics failed")
        caught  (atom nil)]
    (await (mock/with-mocks*
             {st/emit! (mock/stub (fn [& events] (swap! emitted into events) nil))}
             (await (-> (dclp/copy-text "width: 100px;" #(throw failure))
                        (.catch #(reset! caught %))))))
    (t/is (identical? failure @caught))
    (t/is (empty? @emitted))))
