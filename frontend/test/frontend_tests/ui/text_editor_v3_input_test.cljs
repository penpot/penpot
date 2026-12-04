;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.text-editor-v3-input-test
  "The capture surface of the v3 text editor keeps typed text for the macOS
  accent menu, and empties when the caret moves away, outside a composition."
  (:require
   ["jsdom" :refer [JSDOM]]
   [app.common.uuid :as uuid]
   [app.main.ui.workspace.shapes.text.v3-editor :as v3]
   [app.render-wasm.text-editor :as text-editor]
   [cljs.test :as t :include-macros true]))

(defn- keydown
  "Fake keyboard event, as React hands it to `on-key-down`."
  [key {:keys [composing? key-code mod?]}]
  #js {:key key
       :keyCode (or key-code 0)
       :ctrlKey (boolean mod?)
       :metaKey false
       :nativeEvent #js {:isComposing (boolean composing?)}})

(defn- with-surface
  "Calls `f` with a jsdom capture surface holding `text`, the jsdom globals
  installed and a pending caret style set. Returns the result of `f`."
  [text f]
  (let [window   (.-window (JSDOM. "<!doctype html><div contenteditable=\"true\"></div>"))
        document (.-document window)
        node     (.querySelector document "div")
        prev-win (.-window js/globalThis)
        prev-doc (.-document js/globalThis)]
    (set! (.-textContent node) text)
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (text-editor/merge-pending-caret-styles! uuid/zero {:font-weight "700"})
    (try
      (f node)
      (finally
        (text-editor/clear-pending-caret-styles!)
        (set! (.-window js/globalThis) prev-win)
        (set! (.-document js/globalThis) prev-doc)))))

(defn- after-key-down
  "Text left in a surface holding \"o\" and the pending caret style, after
  `key` is pressed."
  [key opts]
  (with-surface "o"
    (fn [node]
      (v3/abandon-caret-on-key-down (keydown key opts) node)
      {:text  (.-textContent node)
       :style (text-editor/get-pending-caret-styles uuid/zero)})))

(t/deftest a-key-that-moves-the-caret-empties-the-surface
  (doseq [key ["ArrowLeft" "ArrowDown" "Home" "Enter" "Backspace" "Delete"]]
    (t/is (= {:text "" :style nil} (after-key-down key {})) key)))

(t/deftest select-all-empties-the-surface
  (t/is (= {:text "" :style nil} (after-key-down "a" {:mod? true})))
  (t/is (= {:text "" :style nil} (after-key-down "A" {:mod? true}))))

(t/deftest a-character-key-keeps-the-text-for-the-accent-menu
  (doseq [key ["o" "a" "1" "Shift"]]
    (t/is (= "o" (:text (after-key-down key {}))) key)
    (t/is (some? (:style (after-key-down key {}))) key)))

(t/deftest a-key-of-a-composition-keeps-the-text
  (doseq [[mode opts] {"isComposing" {:composing? true}
                       "keyCode 229" {:key-code 229}}]
    (t/is (= "o" (:text (after-key-down "ArrowLeft" opts))) mode)))

(t/deftest a-pointer-press-empties-the-surface
  (with-surface "o"
    (fn [node]
      (v3/abandon-caret-on-pointer-down node false)
      (t/is (= "" (.-textContent node)))
      (t/is (nil? (text-editor/get-pending-caret-styles uuid/zero))))))

(t/deftest a-pointer-press-during-a-composition-keeps-the-text
  (with-surface "あ"
    (fn [node]
      (v3/abandon-caret-on-pointer-down node true)
      (t/is (= "あ" (.-textContent node)))
      (t/is (nil? (text-editor/get-pending-caret-styles uuid/zero))))))
