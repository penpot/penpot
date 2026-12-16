;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.branches-list-test
  "A row of the branch list opens its branch from the keyboard as it does
  from a click: Enter or Space on the row itself. A key pressed inside the
  row, in the rename input or on the options button, keeps its own
  meaning and does not open the branch."
  (:require
   [app.main.ui.workspace.sidebar.branches :as brs]
   [cljs.test :as t :include-macros true]))

(def ^:private row #js {:tagName "LI"})
(def ^:private rename-input #js {:tagName "INPUT"})

(defn- key-event
  "A key-down event for `key`, pressed on `target` and handled by the row."
  [key target]
  #js {:key key :target target :currentTarget row})

(t/deftest enter-on-the-row-opens-the-branch
  (t/is (true? (brs/entry-key-opens? (key-event "Enter" row)))))

(t/deftest space-on-the-row-opens-the-branch
  (t/is (true? (brs/entry-key-opens? (key-event " " row)))))

(t/deftest another-key-on-the-row-does-not-open-the-branch
  (t/is (false? (brs/entry-key-opens? (key-event "a" row))))
  (t/is (false? (brs/entry-key-opens? (key-event "Tab" row)))))

(t/deftest enter-inside-the-row-keeps-its-own-meaning
  (t/is (false? (brs/entry-key-opens? (key-event "Enter" rename-input)))
        "Enter in the rename input commits the name, it does not open the branch"))
