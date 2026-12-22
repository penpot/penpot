;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util.avatars-test
  "The runner has no DOM: each test puts a fake document with a fake
  canvas on globalThis and restores the previous one."
  (:require
   [app.util.avatars :as avatars]
   [cljs.test :as t :include-macros true]))

(defn- fake-document
  [to-data-url]
  (let [context #js {:fillRect (fn [& _]) :fillText (fn [& _])}]
    #js {:createElement
         (fn [_]
           #js {:getContext (fn [_] context)
                :toDataURL  to-data-url})}))

(defn- with-document
  [document f]
  (let [prev (.-document js/globalThis)]
    (set! (.-document js/globalThis) document)
    (try
      (f)
      (finally
        (set! (.-document js/globalThis) prev)))))

(t/deftest generate-returns-the-canvas-image
  (with-document (fake-document (fn [] "data:image/png;base64,AA=="))
    #(t/is (= "data:image/png;base64,AA==" (avatars/generate* {:name "Ana Bel"})))))

(t/deftest generate-returns-nil-when-the-browser-blocks-the-canvas
  ;; Anti-fingerprinting settings and extensions make toDataURL throw
  ;; SecurityError ("Tainted canvases may not be exported")
  (with-document (fake-document
                  (fn [] (throw (js/Error. "Tainted canvases may not be exported."))))
    #(t/is (nil? (avatars/generate* {:name "Ana Bel"})))))
