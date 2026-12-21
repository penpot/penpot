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
