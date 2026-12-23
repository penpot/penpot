;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util.dom.pointer-test
  (:require
   [app.util.dom :as dom]
   [cljs.test :as t :include-macros true]))

(defn- fake-target
  "A target that behaves like the browser: releasing a pointer it does not
  capture throws NotFoundError."
  [captured?]
  (let [released (atom 0)]
    {:released released
     :target   #js {:hasPointerCapture (fn [_] captured?)
                    :releasePointerCapture
                    (fn [_]
                      (if captured?
                        (swap! released inc)
                        (throw (js/Error. "No active pointer with the given id is found."))))}}))

(t/deftest release-pointer-without-capture-does-not-throw
  ;; Scripted pointer events reach the pointerup handler with no capture
  (let [{:keys [target released]} (fake-target false)]
    (dom/release-pointer #js {:pointerId 7 :target target})
    (t/is (= 0 @released))))

(t/deftest release-pointer-with-capture-releases-it
  (let [{:keys [target released]} (fake-target true)]
    (dom/release-pointer #js {:pointerId 7 :target target})
    (t/is (= 1 @released))))

(defn- dom-error
  [name]
  (doto (js/Error. "pointer error")
    (aset "name" name)))

(defn- capture-target
  "A target whose setPointerCapture throws `error`, or records the captured
  id when `error` is nil."
  [error]
  (let [captured (atom nil)]
    {:captured captured
     :target   #js {:setPointerCapture
                    (fn [pointer-id]
                      (if error
                        (throw error)
                        (reset! captured pointer-id)))}}))

(t/deftest capture-pointer-with-an-unknown-pointer-id-does-not-throw
  ;; Scripted pointerdown events can carry an id with no active pointer
  (let [{:keys [target captured]} (capture-target (dom-error "NotFoundError"))]
    (dom/capture-pointer #js {:pointerId 99 :target target})
    (t/is (nil? @captured))))

(t/deftest capture-pointer-captures-an-active-pointer
  (let [{:keys [target captured]} (capture-target nil)]
    (dom/capture-pointer #js {:pointerId 1 :target target})
    (t/is (= 1 @captured))))

(t/deftest set-pointer-capture-throws-other-errors
  (let [{:keys [target]} (capture-target (dom-error "InvalidStateError"))]
    (t/is (thrown? js/Error (dom/set-pointer-capture target 1)))))
