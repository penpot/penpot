;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.shape-motion-test
  (:require
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.types.shape.motion :as ctsm]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def card (uuid/custom 1 1))
(def image (uuid/custom 1 2))
(def title (uuid/custom 1 3))
(def other (uuid/custom 1 4))

(defn- make-motion
  [& ids]
  (-> (ctsm/default-motion :hover (first ids))
      (as-> motion (reduce ctsm/add-target motion (rest ids)))))

(defn- target-ids
  [motions]
  (mapv #(mapv :shape (:targets %)) motions))

(defn- decode
  [value]
  (sm/decode ctsm/schema:motions value (sm/json-transformer)))

;; --- Look

(def look
  {:fills [{:fill-color "#00ff00" :fill-opacity 1}]
   :r1 20})

(defn- with-look
  [trigger look]
  [(-> (ctsm/default-motion trigger card)
       (assoc-in [:targets 0 :look] look))])

(t/deftest only-the-hover-and-the-press-change-the-look
  (t/is (ctsm/valid-motions? (with-look :hover look)))
  (t/is (ctsm/valid-motions? (with-look :press look)))
  (doseq [trigger [:appear :scroll :loop]]
    (t/is (not (ctsm/valid-motions? (with-look trigger look))))))

(t/deftest the-looks-have-no-images-nor-library-colors
  (t/is (not (ctsm/valid-motions? (with-look :hover {:fills [{:fill-opacity 1}]}))))
  (t/is (not (ctsm/valid-motions? (with-look :hover {:fills [{:fill-color "#00ff00" :fill-color-ref-id card}]}))))
  (t/is (not (ctsm/valid-motions? (with-look :hover {:opacity 1})))))

(t/deftest the-look-survives-the-json
  (let [motions (with-look :hover look)]
    (t/is (= motions (decode (sm/encode ctsm/schema:motions motions (sm/json-transformer)))))))

(t/deftest the-look-paints-the-layer
  (let [painted (ctsm/apply-look {:type :rect :r1 0 :r2 0 :fills []} look)]
    (t/is (= (:fills look) (:fills painted)))
    (t/is (= [20 0] [(:r1 painted) (:r2 painted)])))
  (let [painted (ctsm/apply-look {:type :text :position-data [{:text "a"} {:text "b"}]} look)]
    (t/is (= [(:fills look) (:fills look)] (mapv :fills (:position-data painted))))
    (t/is (nil? (:r1 painted)))))

(t/deftest a-look-without-attributes-is-removed
  (let [motion  (make-motion card)
        painted (ctsm/update-look motion card assoc :r1 8)]
    (t/is (= {:r1 8} (get-in painted [:targets 0 :look])))
    (t/is (= motion (ctsm/update-look painted card dissoc :r1)))
    (t/is (= motion (ctsm/update-look motion image assoc :r1 8)))))

;; --- Presets

(t/deftest the-presets-are-valid-motions
  (doseq [{:keys [id trigger]} ctsm/presets]
    (let [motion (ctsm/preset-motion id card [image title])]
      (t/is (ctsm/valid-motions? [motion]))
      (t/is (= trigger (:trigger motion))))))

(t/deftest the-reveal-moves-the-texts
  (t/is (= [[image title]] (target-ids [(ctsm/preset-motion :reveal-text card [image title])])))
  (t/is (= [[card]] (target-ids [(ctsm/preset-motion :reveal-text card [])])))
  (t/is (= [[card]] (target-ids [(ctsm/preset-motion :lift card [image])]))))

;; --- Schema

(t/deftest every-trigger-has-a-valid-default
  (t/is (ctsm/valid-motions? (mapv #(ctsm/default-motion % card) ctsm/trigger-types))))

(t/deftest there-is-a-maximum-of-motions
  (t/is (ctsm/valid-motions? (vec (repeat 16 (make-motion card)))))
  (t/is (not (ctsm/valid-motions? (vec (repeat 17 (make-motion card)))))))

(t/deftest a-motion-needs-targets
  (t/is (not (ctsm/valid-motions? [(assoc (make-motion card) :targets [])]))))

(t/deftest the-steps-have-to-be-sorted
  (let [with-steps #(vector (assoc-in (make-motion card) [:targets 0 :steps] %))]
    (t/is (ctsm/valid-motions? (with-steps [{:at 0 :x 1} {:at 0.5 :x 2} {:at 1 :x 3}])))
    (t/is (not (ctsm/valid-motions? (with-steps [{:at 0.5 :x 1} {:at 0.5 :x 2}]))))
    (t/is (not (ctsm/valid-motions? (with-steps [{:at 1 :x 1} {:at 0 :x 2}]))))
    (t/is (not (ctsm/valid-motions? (with-steps [{:at 2 :x 1}]))))))

(t/deftest an-unknown-trigger-is-not-valid
  (t/is (not (ctsm/valid-motions? [(assoc (make-motion card) :trigger :blink)]))))

(t/deftest json-is-decoded
  (let [motion {:id (str (uuid/next)) :trigger "hover" :duration 200 :delay 0
                :easing "ease-out" :origin "center"
                :targets [{:shape (str image) :steps [{:at 1 :scale 1.1}]}]}
        result (decode [motion])]
    (t/is (ctsm/valid-motions? result))
    (t/is (= :hover (:trigger (first result))))
    (t/is (= [[image]] (target-ids result)))))

(t/deftest json-that-is-not-a-map-is-not-valid
  (doseq [value ["hover" 3 [nil] ["hover"] [{:targets "all"}] [{:targets [3]}]]]
    (t/is (not (ctsm/valid-motions? (decode value))))))

;; --- Edition

(t/deftest motions-change-their-order
  (let [ids     (repeatedly 3 uuid/next)
        motions (mapv #(assoc (make-motion card) :id %) ids)
        [a b c] ids]
    (t/is (= [b a c] (mapv :id (ctsm/move-motion motions a 1))))
    (t/is (= [c a b] (mapv :id (ctsm/move-motion motions c -2))))
    (t/is (= ids (mapv :id (ctsm/move-motion motions a -1))))
    (t/is (= ids (mapv :id (ctsm/move-motion motions c 1))))))

(t/deftest a-motion-that-is-not-there-changes-nothing
  (let [motions [(make-motion card)]]
    (t/is (= motions (ctsm/update-motion motions (uuid/next) assoc :duration 1)))
    (t/is (= motions (ctsm/remove-motion motions (uuid/next))))
    (t/is (= motions (ctsm/move-motion motions (uuid/next) 1)))))

(t/deftest the-values-of-the-steps-are-edited
  (let [steps  #(get-in % [:targets 0 :steps])
        motion (make-motion card)
        moved  (ctsm/set-step-value motion card 0 :y 20)]
    (t/is (= 1.05 (ctsm/get-step-value (steps motion) 1 :scale)))
    (t/is (= 1 (ctsm/get-step-value (steps motion) 0 :scale)))
    (t/is (= [{:at 0 :y 20} {:at 1 :scale 1.05}] (steps moved)))
    (t/is (= [{:at 1 :scale 1.05}] (steps (ctsm/set-step-value moved card 0 :y 0))))
    (t/is (= [{:at 1}] (steps (ctsm/set-step-value motion card 1 :scale 1))))
    (t/is (= motion (ctsm/set-step-value motion image 1 :scale 3)))))

(t/deftest a-layer-is-a-target-only-once
  (t/is (= [[card image]] (target-ids [(make-motion card image image)]))))

(t/deftest the-last-target-is-not-removed
  (let [motion (make-motion card image)]
    (t/is (= [[image]] (target-ids [(ctsm/remove-target motion card)])))
    (t/is (= [[image]] (target-ids [(-> motion
                                        (ctsm/remove-target card)
                                        (ctsm/remove-target image))])))))

(t/deftest the-copied-targets-get-the-new-ids
  (let [motions [(make-motion card image title)]]
    (t/is (= [[other title]]
             (target-ids (ctsm/remap-targets motions {card other} #{title}))))))

(t/deftest a-motion-without-targets-disappears
  (let [motions [(make-motion card) (make-motion image title)]]
    (t/is (= [[title]] (target-ids (ctsm/remove-targets motions #{card image}))))))

(t/deftest a-layer-without-motions-does-not-have-the-attr
  (let [shape {:id card :motions [(make-motion image)]}]
    (t/is (= {:id card} (ctsm/update-motions shape ctsm/remove-targets #{image})))
    (t/is (= {:id card} (ctsm/update-motions {:id card} ctsm/remove-targets #{image})))))

;; --- Play

(t/deftest the-missing-ends-are-the-drawn-layer
  (let [steps [{:at 0.5 :y -8}]]
    (t/is (every? (fn [[k v]] (mth/close? v (get ctsm/neutral-values k)))
                  (ctsm/sample steps 0)))
    (t/is (mth/close? -4 (:y (ctsm/sample steps 0.25))))
    (t/is (mth/close? -8 (:y (ctsm/sample steps 0.5))))
    (t/is (mth/close? 0 (:y (ctsm/sample steps 1))))))

(t/deftest the-ends-can-be-other-than-the-drawn-layer
  (let [steps [{:at 0 :opacity 0 :y 24} {:at 1 :scale 2}]]
    (t/is (mth/close? 0 (:opacity (ctsm/sample steps 0))))
    (t/is (mth/close? 0.5 (:opacity (ctsm/sample steps 0.5))))
    (t/is (mth/close? 1.5 (:scale (ctsm/sample steps 0.5))))
    (t/is (mth/close? 0 (:y (ctsm/sample steps 1))))))

(t/deftest the-origin-is-inside-the-transform
  (let [selrect {:x 10 :y 20 :width 100 :height 40}]
    (t/is (= "translate(60px, 40px) rotate(0deg) scale(1) translate(-60px, -40px)"
             (ctsm/values->transform ctsm/neutral-values
                                     (ctsm/origin-point selrect :center))))
    (t/is (= {:x 60 :y 60} (ctsm/origin-point selrect :bottom)))
    (t/is (= {:x 10 :y 40} (ctsm/origin-point selrect :left)))))

(t/deftest each-target-waits-for-the-previous
  (let [motion (assoc (make-motion card) :delay 100 :stagger 40)]
    (t/is (= [100 140 180] (mapv #(ctsm/target-delay motion %) (range 3))))
    (t/is (= 100 (ctsm/target-delay (dissoc motion :stagger) 2)))))
