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
  "How many times a key press with `key` accepts a plugin dialog."
  [key]
  (let [count*  (atom 0)
        handler (#'plugins/accept-on-enter #(swap! count* inc))]
    (handler #js {:key key})
    @count*))

(t/deftest only-enter-accepts-a-plugin-dialog
  (t/is (= 1 (accepted-by "Enter")))
  (t/is (= 0 (accepted-by "a")))
  (t/is (= 0 (accepted-by "Tab")))
  (t/is (= 0 (accepted-by "ArrowDown")))
  (t/is (= 0 (accepted-by "Escape"))))
