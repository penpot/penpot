;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.text-editor-merge-test
  "Merge of the spans exported by the WASM editor into the content tree."
  (:require
   [app.render-wasm.text-editor :as text-editor]
   [cljs.test :as t :include-macros true]))

(def ^:private content
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph"
                           :font-size "24"
                           :children [{:text "Hello" :font-size "24"}]}]}]})

(t/deftest emptied-text-keeps-one-empty-paragraph
  (let [merged (text-editor/merge-exported-texts-into-content content [])]
    (t/is (= [{:type "paragraph"
               :font-size "24"
               :children [{:text "" :font-size "24"}]}]
             (get-in merged [:children 0 :children])))))

(t/deftest exported-text-replaces-span-text
  (let [merged (text-editor/merge-exported-texts-into-content
                content [[{:p 0 :s 0 :t "Bye"}]])]
    (t/is (= "Bye" (get-in merged [:children 0 :children 0 :children 0 :text])))))
