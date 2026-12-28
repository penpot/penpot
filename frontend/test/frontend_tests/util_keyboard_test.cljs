;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util-keyboard-test
  (:require
   [app.config :as cf]
   [app.util.keyboard :as kbd]
   [cljs.test :as t :include-macros true]))

(defn- key-event
  [{:keys [key code ctrl? meta? shift? alt?] :or {code "KeyV"}}]
  #js {:key      key
       :code     code
       :ctrlKey  (boolean ctrl?)
       :metaKey  (boolean meta?)
       :shiftKey (boolean shift?)
       :altKey   (boolean alt?)})

(t/deftest paste-without-formatting-is-ctrl-shift-v-outside-macos
  (with-redefs [cf/check-platform? (constantly false)]
    (t/is (true? (kbd/paste-without-formatting? (key-event {:key "V" :ctrl? true :shift? true}))))
    (t/is (false? (kbd/paste-without-formatting? (key-event {:key "V" :meta? true :shift? true}))))))

(t/deftest paste-without-formatting-is-cmd-shift-v-on-macos
  (with-redefs [cf/check-platform? (constantly true)]
    (t/is (true? (kbd/paste-without-formatting? (key-event {:key "v" :meta? true :shift? true}))))
    (t/is (false? (kbd/paste-without-formatting? (key-event {:key "v" :ctrl? true :shift? true}))))))

(t/deftest paste-without-formatting-needs-shift-and-no-alt
  (with-redefs [cf/check-platform? (constantly false)]
    (t/is (false? (kbd/paste-without-formatting? (key-event {:key "v" :ctrl? true}))))
    (t/is (false? (kbd/paste-without-formatting? (key-event {:key "V" :ctrl? true :shift? true :alt? true}))))))

(t/deftest paste-without-formatting-follows-the-physical-key-on-other-layouts
  ;; A Cyrillic layout gives a non-Latin key on the V key.
  (with-redefs [cf/check-platform? (constantly false)]
    (t/is (true? (kbd/paste-without-formatting? (key-event {:key "\u041C" :ctrl? true :shift? true}))))
    (t/is (false? (kbd/paste-without-formatting? (key-event {:key "C" :code "KeyC" :ctrl? true :shift? true}))))))
