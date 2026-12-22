;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.plugin-dialogs-keys-test
  (:require
   [app.main.ui.workspace.plugins :as plugins]
   [cljs.test :as t :include-macros true]))

(defn- accepted-by
  "How many times a key press with `key` accepts a plugin dialog. `opts`
  can set the event `:target` and `:repeat`."
  ([key]
   (accepted-by key {}))
  ([key {:keys [target repeat] :or {target #js {:tagName "DIV"} repeat false}}]
   (let [count*  (atom 0)
         handler (#'plugins/accept-on-enter #(swap! count* inc))]
     (handler #js {:key key :target target :repeat repeat})
     @count*)))

(t/deftest only-enter-accepts-a-plugin-dialog
  (t/is (= 1 (accepted-by "Enter")))
  (t/is (= 0 (accepted-by "a")))
  (t/is (= 0 (accepted-by "Tab")))
  (t/is (= 0 (accepted-by "ArrowDown")))
  (t/is (= 0 (accepted-by "Escape"))))

(t/deftest enter-on-a-button-is-left-to-the-button
  ;; Enter on Cancel or the close button must run that button, not accept.
  (t/is (= 0 (accepted-by "Enter" {:target #js {:tagName "BUTTON"}}))))

(t/deftest held-enter-does-not-accept-a-plugin-dialog
  ;; A held Enter (for example from launching the plugin) sends repeated
  ;; keydown events that must not accept a dialog that has just opened.
  (t/is (= 0 (accepted-by "Enter" {:repeat true}))))
