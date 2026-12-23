;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.viewer-motion-test
  (:require
   [app.common.math :as mth]
   [app.common.types.shape.motion :as ctsm]
   [app.common.uuid :as uuid]
   [app.main.ui.viewer.motion :as motion]
   [cljs.test :as t :include-macros true]))

(def ^:private card (uuid/custom 1 1))
(def ^:private button (uuid/custom 1 2))
(def ^:private image (uuid/custom 1 3))

(defn- make-motion
  [trigger & ids]
  (reduce ctsm/add-target
          (ctsm/default-motion trigger (first ids))
          (rest ids)))

(defn- make-objects
  "The hover of the card moves the image and the button, and the button also
  moves the image."
  []
  {card   {:id card :motions [(make-motion :hover image button)]}
   button {:id button :motions [(make-motion :hover image) (make-motion :press image)]}
   image  {:id image}})

(defn- choose
  [owners]
  (when-let [{:keys [owner motion]} (motion/choose-track
                                     (get (motion/index-motions (make-objects)) image)
                                     owners)]
    [owner (:trigger motion)]))

(t/deftest the-tracks-are-indexed-by-the-moved-layer
  (let [index (motion/index-motions (make-objects))]
    (t/is (= #{image button} (set (keys index))))
    (t/is (= [[card 1]] (mapv (juxt :owner :index) (get index button))))
    (t/is (= 3 (count (get index image))))))

(t/deftest the-hidden-layers-move-nothing
  (t/is (= #{image}
           (set (keys (motion/index-motions (assoc-in (make-objects) [card :hidden] true)))))))

(t/deftest the-press-goes-before-the-hover
  (t/is (= :press (motion/active-state {:hover? true :press? true})))
  (t/is (= :hover (motion/active-state {:hover? true})))
  (t/is (= :hover (motion/active-state {:focus? true})))
  (t/is (nil? (motion/active-state {:hover? false}))))

(t/deftest without-pointer-there-is-nothing-to-play
  (t/is (nil? (choose {})))
  (t/is (nil? (choose {card {:hover? false :order 3}}))))

(t/deftest the-last-hover-goes-before-the-others
  (t/is (= [card :hover] (choose {card {:hover? true :order 1}})))
  (t/is (= [button :hover] (choose {card {:hover? true :order 1}
                                    button {:hover? true :order 2}}))))

(t/deftest the-press-goes-before-a-later-hover
  (t/is (= [button :press] (choose {card {:hover? true :order 2}
                                    button {:hover? true :press? true :order 1}}))))

(t/deftest the-keyboard-is-as-the-pointer
  (t/is (= [card :hover] (choose {card {:focus? true :order 1}}))))

(t/deftest a-layer-rests-where-its-motion-starts
  (let [tracks (fn [steps]
                 [{:owner card
                   :index 0
                   :motion (assoc-in (make-motion :hover image) [:targets 0 :steps] steps)}])]
    (t/is (= ctsm/neutral-values (motion/get-rest-values (tracks [{:at 1 :scale 2}]))))
    (t/is (= (assoc ctsm/neutral-values :opacity 0)
             (motion/get-rest-values (tracks [{:at 0 :opacity 0} {:at 1 :opacity 1}]))))
    (t/is (= ctsm/neutral-values (motion/get-rest-values [])))))

(t/deftest the-origin-changes-with-the-frames
  (let [frames (motion/make-keyframes [(assoc ctsm/neutral-values :at 0)
                                       (assoc ctsm/neutral-values :at 0.5)
                                       (assoc ctsm/neutral-values :at 1)]
                                      {:x 0 :y 0}
                                      {:x 100 :y 50})]
    (t/is (= [0 0.5 1] (mapv #(.-offset ^js %) frames)))
    (t/is (= "translate(50px, 25px) rotate(0deg) scale(1) translate(-50px, -25px)"
             (.-transform ^js (aget frames 1))))
    (t/is (mth/close? 1 (.-opacity ^js (aget frames 1))))))

(t/deftest a-finger-that-moves-is-not-a-tap
  (t/is (motion/tap? [10 10] [13 14]))
  (t/is (not (motion/tap? [10 10] [10 30]))))
