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

(t/deftest a-layer-waits-until-its-owner-appears
  (let [motion (make-motion :appear image)
        tracks (get (motion/index-motions {card {:id card :motions [motion]}}) image)]
    (t/is (= (assoc ctsm/neutral-values :y 24 :opacity 0)
             (motion/get-appear-values tracks #{})))
    (t/is (= ctsm/neutral-values
             (motion/get-appear-values tracks #{[card (:id motion)]})))
    ;; The hover doesn't know anything about it
    (t/is (= ctsm/neutral-values (motion/get-rest-values tracks)))))

(t/deftest a-layer-bigger-than-the-screen-can-appear
  (let [screen {:width 400 :height 800}]
    (t/is (mth/close? 0.5 (motion/get-threshold 0.5 {:width 100 :height 100} screen)))
    (t/is (mth/close? 0.05 (motion/get-threshold 0.5 {:width 400 :height 8000} screen)))
    (t/is (mth/close? 0.5 (motion/get-threshold 0.5 {:width 0 :height 0} screen)))))

(t/deftest the-progress-goes-from-one-side-of-the-screen-to-the-other
  (let [progress (fn [scroll & {:as motion}]
                   (motion/scroll-progress {:top 1000
                                            :height 200
                                            :viewport 800
                                            :scroll scroll
                                            :motion motion}))]
    (t/is (mth/close? 0 (progress 200)))
    (t/is (mth/close? 0.5 (progress 700)))
    (t/is (mth/close? 1 (progress 1200)))
    (t/is (mth/close? 0 (progress 0)))
    (t/is (mth/close? 1 (progress 5000)))
    (t/is (mth/close? 1 (progress 700 :range [0 0.5])))
    (t/is (mth/close? 0.5 (progress 700 :range [0.25 0.75])))))

(t/deftest the-layers-of-a-pinned-board-use-its-scroll
  (let [interaction {:event-type :while-scrolling
                     :destination button
                     :scroll-start :top
                     :scroll-distance 600
                     :scroll-pin true}
        objects     (fn [interaction]
                      {uuid/zero {:id uuid/zero}
                       card      {:id card :parent-id uuid/zero :interactions [interaction]}
                       button    {:id button :parent-id uuid/zero}
                       image     {:id image :parent-id card}})]
    (t/is (= card (-> (motion/get-pinned-scene (objects interaction) image) :board :id)))
    (t/is (= card (-> (motion/get-pinned-scene (objects interaction) card) :board :id)))
    (t/is (nil? (motion/get-pinned-scene (objects interaction) button)))
    (t/is (nil? (motion/get-pinned-scene (objects (assoc interaction :scroll-pin false)) image)))
    (t/is (nil? (motion/get-pinned-scene (objects (assoc interaction :scroll-start :enter)) image)))))

(t/deftest the-layers-of-a-loop-are-watched
  (let [player (motion/make-player {card {:id card :motions [(make-motion :loop image)]}}
                                   (volatile! #{})
                                   false)]
    (t/is (motion/watched? player image))
    (t/is (not (motion/watched? player card)))))

(t/deftest the-loops-that-rotate-are-inside
  (let [turn  (ctsm/preset-motion :spin image [])
        float (ctsm/preset-motion :float image [])
        order (fn [& motions]
                (->> (get (motion/index-motions {image {:id image :motions motions}}) image)
                     (motion/sort-loops)
                     (map (comp :id :motion))))]
    (t/is (= [(:id turn) (:id float)] (order turn float)))
    (t/is (= [(:id turn) (:id float)] (order float turn)))))

(t/deftest only-a-board-makes-a-marquee-of-itself
  (let [motion (ctsm/preset-motion :marquee card [])
        player #(motion/make-player {card {:id card :motions [%]}} (volatile! #{}) false)]
    (t/is (= motion (:motion (motion/get-marquee (player motion) card))))
    (t/is (motion/watched? (player motion) card))
    (t/is (empty? (motion/sort-loops (get-in (player motion) [:tracks card]))))
    (t/is (nil? (motion/get-marquee (player (assoc-in motion [:targets 0 :shape] image)) image)))
    (t/is (nil? (motion/get-marquee nil card)))))
