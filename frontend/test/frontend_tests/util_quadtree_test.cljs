;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util-quadtree-test
  (:require
   [app.common.uuid :as uuid]
   [app.util.quadtree :as qdt]
   [cljs.test :as t :include-macros true]))

(def ^:private bounds #js {:x 0 :y 0 :width 1000 :height 1000})

(defn- rect
  [x y width height]
  #js {:x x :y y :width width :height height})

(defn- cell-id
  [i]
  (uuid/custom 1 i))

(defn- make-grid
  "An index with 400 cells of 10x10, 50 units apart: enough to split the
  tree to its last level."
  []
  (reduce (fn [index i]
            (qdt/insert index (cell-id i)
                        (rect (* 50 (mod i 20)) (* 50 (quot i 20)) 10 10)
                        i))
          (qdt/create bounds)
          (range 400)))

(defn- search-ids
  [index area]
  (into #{} (map #(unchecked-get % "id")) (es6-iterator-seq (qdt/search index area))))

(t/deftest search-finds-the-inserted-nodes
  (let [index (make-grid)]
    (t/is (= (into #{} (map cell-id) (range 400))
             (search-ids index bounds)))
    (t/is (contains? (search-ids index (rect 52 52 1 1)) (cell-id 21)))))

(t/deftest remove-all-removes-only-the-given-ids
  (let [index   (make-grid)
        removed (into #{} (map cell-id) (range 0 400 3))]
    (qdt/remove-all index removed)
    (t/is (= (into #{} (comp (map cell-id) (remove removed)) (range 400))
             (search-ids index bounds)))
    (t/is (not (contains? (search-ids index (rect 2 2 1 1)) (cell-id 0))))
    (t/is (contains? (search-ids index (rect 52 2 1 1)) (cell-id 1)))))

(t/deftest remove-all-edits-the-index-in-place
  (let [index (make-grid)]
    (t/is (identical? index (qdt/remove-all index [(cell-id 0)])))
    (t/is (not (contains? (search-ids index (rect 2 2 1 1)) (cell-id 0))))))

(t/deftest remove-all-finds-ids-by-value
  (let [index (make-grid)]
    (qdt/remove-all index #{(uuid/uuid (str (cell-id 0)))})
    (t/is (not (contains? (search-ids index (rect 2 2 1 1)) (cell-id 0))))))

(t/deftest remove-all-ignores-unknown-ids
  (let [index (make-grid)]
    (qdt/remove-all index [(uuid/next)])
    (t/is (= 400 (count (search-ids index bounds))))))

(t/deftest remove-all-removes-a-node-from-every-leaf-it-spans
  (let [index (make-grid)
        id    (uuid/next)]
    (qdt/insert index id (rect 0 0 1000 1000) :whole)
    (qdt/remove-all index [id])
    (t/is (= 400 (count (search-ids index bounds))))
    (t/is (not (contains? (search-ids index (rect 990 990 1 1)) id)))))

(t/deftest insert-replaces-the-node-with-the-same-id
  (let [index (make-grid)]
    (qdt/insert index (cell-id 0) (rect 920 920 5 5) 0)
    (t/is (not (contains? (search-ids index (rect 2 2 1 1)) (cell-id 0))))
    (t/is (contains? (search-ids index (rect 922 922 1 1)) (cell-id 0)))
    (t/is (= 400 (count (search-ids index bounds))))))

(t/deftest removed-ids-can-be-inserted-again
  (let [index (make-grid)]
    (qdt/remove-all index [(cell-id 0)])
    (qdt/insert index (cell-id 0) (rect 2 2 5 5) 0)
    (t/is (contains? (search-ids index (rect 3 3 1 1)) (cell-id 0)))))
