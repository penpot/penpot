;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.viewer-smart-animate-test
  (:require
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.main.ui.viewer.smart-animate :as smart-animate]
   [cljs.test :as t :include-macros true]))

(def ^:private orig-id (uuid/custom 1 1))
(def ^:private dest-id (uuid/custom 1 2))

(defn- id
  [n]
  (uuid/custom 2 n))

(defn- make-shape
  [id name type params]
  (cts/setup-shape (merge {:id id :name name :type type
                           :x 0 :y 0 :width 100 :height 50}
                          params)))

(defn- make-objects
  "The boards are in different places of the page, as in a real file."
  [orig-children dest-children]
  (let [orig {:x 1000 :y 0 :width 400 :height 400}
        dest {:x 2000 :y 0 :width 400 :height 400}]
    (into {orig-id (assoc (make-shape orig-id "Start" :frame orig)
                          :shapes (mapv :id orig-children))
           dest-id (assoc (make-shape dest-id "End" :frame dest)
                          :shapes (mapv :id dest-children))}
          (map (juxt :id identity))
          (concat orig-children dest-children))))

(defn- get-size
  [objects id]
  (let [{:keys [x y width height]} (:selrect (get objects id))]
    {:x x :y y :width width :height height :base-width width :base-height height}))

(defn- calc-layers
  [objects]
  (smart-animate/calc-layers
   {:objects objects
    :orig-frame (get objects orig-id)
    :dest-frame (get objects dest-id)
    :orig-size (get-size objects orig-id)
    :dest-size (get-size objects dest-id)
    :offset (gpt/point 0 0)}))

(defn- get-layer
  [layers id]
  (first (filter #(= id (:id %)) layers)))

(t/deftest the-place-of-the-boards-in-the-page-does-not-matter
  (let [layers (calc-layers (make-objects [(make-shape (id 1) "Card" :rect {:x 1010})]
                                          [(make-shape (id 2) "Card" :rect {:x 2010})]))]
    (t/is (nil? (get-layer layers (id 2))))
    (t/is (= [0 0] (:opacity (get-layer layers (id 1)))))))

(t/deftest a-layer-that-moves-is-shown-only-once
  (let [layers (calc-layers (make-objects [(make-shape (id 1) "Card" :rect {:x 1010})]
                                          [(make-shape (id 2) "Card" :rect {:x 2110})]))
        dest   (get-layer layers (id 2))]
    (t/is (= [0 0] (:opacity (get-layer layers (id 1)))))
    (t/is (nil? (:opacity dest)))
    (t/is (gmt/m-equal (gmt/translate-matrix -100 0) (first (:matrices dest)) 0.001))
    (t/is (gmt/m-equal (gmt/matrix) (last (:matrices dest)) 0.001))))

(t/deftest the-opacity-goes-from-one-layer-to-the-other
  (let [layers (calc-layers (make-objects [(make-shape (id 1) "Card" :rect {:x 1000 :opacity 0.2})]
                                          [(make-shape (id 2) "Card" :rect {:x 2000 :opacity 0.8})]))]
    (t/is (= [0.2 0.8] (:opacity (get-layer layers (id 2)))))))

(t/deftest a-layer-that-changes-its-fill-fades-over-the-other
  (let [red    [{:fill-color "#ff0000" :fill-opacity 1}]
        blue   [{:fill-color "#0000ff" :fill-opacity 1}]
        layers (calc-layers (make-objects [(make-shape (id 1) "Card" :rect {:x 1000 :fills red})]
                                          [(make-shape (id 2) "Card" :rect {:x 2000 :fills blue})]))]
    (t/is (= [1 1 1 0] (:opacity (get-layer layers (id 1)))))
    (t/is (= [0 1] (:opacity (get-layer layers (id 2)))))))

(t/deftest layers-without-pair-fade
  (let [layers (calc-layers (make-objects [(make-shape (id 1) "Old" :rect {:x 1000})]
                                          [(make-shape (id 2) "New" :rect {:x 2000 :opacity 0.5})]))]
    (t/is (= [1 0] (:opacity (get-layer layers (id 1)))))
    (t/is (= [0 0.5] (:opacity (get-layer layers (id 2)))))))

(t/deftest the-background-of-the-destination-does-not-cover-the-origin
  (let [layers (calc-layers (make-objects [] []))]
    (t/is (= [0 0] (:background (get-layer layers dest-id))))
    (t/is (nil? (get-layer layers orig-id)))))

(t/deftest a-layer-that-goes-away-is-not-covered-by-the-ones-below-it
  (let [layers (calc-layers (make-objects [(make-shape (id 1) "Card" :rect {:x 1000})
                                           (make-shape (id 2) "Old" :rect {:x 1010})]
                                          [(make-shape (id 3) "Card" :rect {:x 2000})]))]
    (t/is (= [1 1 0] (:opacity (get-layer layers (id 1)))))
    (t/is (= [0 1 1] (:offset (get-layer layers (id 1)))))
    (t/is (= [0 0] (:opacity (get-layer layers (id 3)))))))

(t/deftest a-layer-over-the-one-that-goes-away-still-covers-it
  (let [layers (calc-layers (make-objects [(make-shape (id 1) "Old" :rect {:x 1010})
                                           (make-shape (id 2) "Card" :rect {:x 1000})]
                                          [(make-shape (id 3) "Card" :rect {:x 2000})]))]
    (t/is (= [0 0] (:opacity (get-layer layers (id 2)))))
    (t/is (nil? (get-layer layers (id 3))))))

(t/deftest a-layer-does-not-hide-under-one-that-comes-below-it
  (let [layers (calc-layers (make-objects [(make-shape (id 1) "Card" :rect {:x 1000})
                                           (make-shape (id 2) "Old" :rect {:x 1010})]
                                          [(make-shape (id 3) "New" :rect {:x 2010})
                                           (make-shape (id 4) "Card" :rect {:x 2000})]))]
    (t/is (= [0 0] (:opacity (get-layer layers (id 1)))))))

(t/deftest a-group-that-does-not-change-is-hidden-in-one-piece
  (let [objects (-> (make-objects [(make-shape (id 1) "Menu" :group {:x 1000})]
                                  [(make-shape (id 2) "Menu" :group {:x 2000})])
                    (assoc-in [(id 1) :shapes] [(id 3)])
                    (assoc-in [(id 2) :shapes] [(id 4)])
                    (assoc (id 3) (make-shape (id 3) "Item" :rect {:x 1010}))
                    (assoc (id 4) (make-shape (id 4) "Item" :rect {:x 2010})))
        layers  (calc-layers objects)]
    (t/is (= [0 0] (:opacity (get-layer layers (id 1)))))
    (t/is (nil? (get-layer layers (id 2))))
    (t/is (nil? (get-layer layers (id 3))))
    (t/is (nil? (get-layer layers (id 4))))))
