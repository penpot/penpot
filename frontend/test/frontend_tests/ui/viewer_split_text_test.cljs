;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.viewer-split-text-test
  (:require
   [app.main.ui.viewer.split-text :as split]
   [cljs.test :as t :include-macros true]))

(defn- texts
  [text by]
  (mapv :text (split/split-text text by)))

(t/deftest the-words-keep-their-punctuation
  (t/is (= ["It’s" "not" "the" "model."] (texts "It’s not  the model." :word)))
  (t/is (= ["(always)" "wins!"] (texts "(always) wins!" :word)))
  (t/is (= [] (texts "  " :word)))
  (t/is (= [] (texts "" :word))))

(t/deftest the-letters-are-not-broken
  (t/is (= ["İ" "ğ" "n" "e"] (texts "İğ ne" :letter)))
  ;; With the accent as another character
  (t/is (= ["e\u0301" "a"] (texts "e\u0301a" :letter)))
  (t/is (= ["👩‍👩‍👧" "a"] (texts "👩‍👩‍👧a" :letter))))

(t/deftest the-pieces-know-where-they-start
  (let [text "One, two  three"]
    (doseq [by    [:word :letter]
            piece (split/split-text text by)]
      (t/is (= (:text piece)
               (subs text (:start piece) (+ (:start piece) (count (:text piece)))))))))

(t/deftest some-texts-move-in-one-piece
  (let [shape {:type :text :position-data [{:direction "ltr"}]}]
    (t/is (split/can-split? shape))
    (t/is (not (split/can-split? (dissoc shape :position-data))))
    (t/is (not (split/can-split? (assoc shape :strokes [{:stroke-width 1}]))))
    (t/is (not (split/can-split? (update shape :position-data conj {:direction "rtl"}))))
    (t/is (not (split/can-split? (assoc shape :type :rect))))))
