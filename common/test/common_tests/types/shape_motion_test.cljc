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

;; --- Trigger

(t/deftest another-trigger-changes-what-nobody-edited
  (let [motion (ctsm/set-trigger (make-motion card) :appear)]
    (t/is (= (dissoc (ctsm/default-motion :appear card) :id)
             (dissoc motion :id)))))

(t/deftest another-trigger-keeps-what-was-edited
  (let [motion (-> (make-motion card)
                   (assoc :duration 350)
                   (ctsm/set-step-value card 1 :scale 2)
                   (ctsm/set-trigger :appear))]
    (t/is (= 350 (:duration motion)))
    (t/is (= [{:at 1 :scale 2}] (get-in motion [:targets 0 :steps])))))

(t/deftest another-trigger-removes-what-it-does-not-have
  (let [motion (-> (first (with-look :hover look))
                   (ctsm/set-trigger :appear)
                   (assoc :amount 0.5 :repeat :every-time))]
    (t/is (ctsm/valid-motions? [motion]))
    (t/is (nil? (get-in motion [:targets 0 :look])))
    (t/is (= #{} (set (keys (select-keys (ctsm/set-trigger motion :hover) [:amount :repeat])))))))

(t/deftest the-amount-is-a-part-of-the-layer
  (let [motion (ctsm/default-motion :appear card)]
    (t/is (ctsm/valid-motions? [(assoc motion :amount 1 :repeat :once)]))
    (t/is (not (ctsm/valid-motions? [(assoc motion :amount 1.5)])))
    (t/is (not (ctsm/valid-motions? [(assoc motion :repeat :twice)])))))

(t/deftest the-range-of-the-scroll-has-to-grow
  (let [motion (ctsm/default-motion :scroll card)
        with   #(vector (assoc motion :range %))]
    (t/is (ctsm/valid-motions? (with [0.2 0.8])))
    (t/is (not (ctsm/valid-motions? (with [0.8 0.2]))))
    (t/is (not (ctsm/valid-motions? (with [0.5 0.5]))))
    (t/is (not (ctsm/valid-motions? (with [0 1.5]))))))

(t/deftest the-ends-of-the-range-do-not-cross
  (let [motion (-> (ctsm/default-motion :scroll card)
                   (ctsm/set-range-value 1 0.5))]
    (t/is (= [0 0.5] (:range motion)))
    (t/is (= [0.49 0.5] (:range (ctsm/set-range-value motion 0 0.8))))
    (t/is (= [0 0.01] (:range (ctsm/set-range-value motion 1 0))))
    (t/is (nil? (:range (ctsm/set-trigger motion :hover))))))

(t/deftest a-loop-has-a-direction
  (let [motion (ctsm/set-trigger (make-motion card) :loop)]
    (t/is (= :alternate (:direction motion)))
    (t/is (= :ease-in-out (:easing motion)))
    (t/is (ctsm/valid-motions? [motion (assoc motion :direction :normal)]))
    (t/is (not (ctsm/valid-motions? [(assoc motion :direction :sideways)])))
    (t/is (nil? (:direction (ctsm/set-trigger motion :hover))))))

;; --- Presets

(t/deftest only-a-text-that-appears-is-divided
  (let [motion (ctsm/preset-motion :split-letters card [])]
    (t/is (= {:by :letter :each 30} (get-in motion [:targets 0 :split])))
    (t/is (ctsm/valid-motions? [motion]))
    (t/is (not (ctsm/valid-motions? [(assoc motion :trigger :hover)])))
    (t/is (nil? (get-in (ctsm/set-trigger motion :hover) [:targets 0 :split])))
    (t/is (= {:by :word :each 10}
             (get-in (ctsm/set-split motion card {:by :word :each 10}) [:targets 0 :split])))
    (t/is (not (contains? (get-in (ctsm/set-split motion card nil) [:targets 0]) :split)))
    (t/is (= motion (ctsm/set-split motion image nil)))
    (t/is (ctsm/can-have-preset? :split-words {:type :text}))
    (t/is (not (ctsm/can-have-preset? :split-words {:type :rect})))))

(t/deftest a-marquee-is-a-loop-of-one-board
  (let [motion (ctsm/preset-motion :marquee card [])]
    (t/is (= ctsm/default-marquee (:marquee motion)))
    (t/is (ctsm/valid-motions? [motion]))
    (t/is (not (ctsm/valid-motions? [(assoc motion :trigger :hover)])))
    (t/is (not (ctsm/valid-motions? [(update motion :targets conj {:shape (uuid/next) :steps [{:at 1}]})])))
    (t/is (not (ctsm/valid-motions? [(assoc-in motion [:marquee :speed] 0)])))
    (t/is (ctsm/can-have-preset? :marquee {:type :frame}))
    (t/is (not (ctsm/can-have-preset? :marquee {:type :rect})))
    (let [motion (ctsm/set-trigger motion :hover)]
      (t/is (nil? (:marquee motion)))
      (t/is (= [{:at 1 :scale 1.05}] (get-in motion [:targets 0 :steps]))))))

(defn- covered?
  "Check that there is never a hole bigger than the gap in the board."
  [{:keys [distance copies]} board content]
  (let [end (+ (:x board) (:width board))]
    (every? (fn [part]
              (let [places (->> copies
                                (map #(- (+ (:x content) %) (* part distance)))
                                (filter #(and (< % end)
                                              (> (+ % (:width content)) (:x board))))
                                (sort))
                    hole   (- distance (:width content))]
                (and (seq places)
                     (<= (- (first places) (:x board)) (+ hole 0.001))
                     (<= (- end (+ (last places) (:width content))) (+ hole 0.001))
                     (every? (fn [[a b]] (mth/close? distance (- b a))) (partition 2 1 places)))))
            [0 0.25 0.5 0.75 0.999])))

(t/deftest the-copies-of-a-marquee-fill-the-board
  (let [layout (fn [board content]
                 (ctsm/marquee-layout {:direction :left :gap 20} board content))
        board  {:x 50 :y 0 :width 200 :height 40}]
    (t/testing "the drawn one and the ones that fit"
      (let [content {:x 60 :y 10 :width 140 :height 20}]
        (t/is (= {:distance 160 :copies [0 160 320]} (layout board content)))
        (t/is (covered? (layout board content) board content))))

    (t/testing "a content bigger than the board needs only another one"
      (let [content {:x 50 :y 10 :width 900 :height 20}]
        (t/is (= [0 920] (:copies (layout board content))))))

    (t/testing "a content that is not in the start has one before"
      (let [content {:x 150 :y 10 :width 60 :height 20}]
        (t/is (some neg? (:copies (layout board content))))
        (t/is (covered? (layout board content) board content))))

    (t/testing "there are never more than eight"
      (let [board   {:x 0 :y 0 :width 1440 :height 40}
            content {:x 0 :y 0 :width 10 :height 20}
            result  (layout board content)]
        (t/is (<= 2 (count (:copies result)) 8))
        (t/is (= 288 (:distance result)))
        (t/is (covered? result board content))))

    (t/testing "the vertical ones use the height"
      (t/is (= 60 (:distance (ctsm/marquee-layout {:direction :up :gap 20}
                                                  {:x 0 :y 0 :width 100 :height 100}
                                                  {:x 0 :y 0 :width 90 :height 40})))))))

(t/deftest the-spin-does-not-change-its-speed
  (t/is (= {:direction :normal :easing :linear}
           (select-keys (ctsm/preset-motion :spin card []) [:direction :easing]))))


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

(t/deftest a-motion-takes-values-from-tokens
  (let [motion (-> (ctsm/default-motion :hover card)
                   (ctsm/set-token :duration {:name "time.fast" :resolved-value 150.4})
                   (ctsm/set-token :easing {:name "curve.out" :resolved-value [0.4 0 0.2 1]}))]
    (t/is (= 150 (:duration motion)))
    (t/is (= [0.4 0 0.2 1] (:easing motion)))
    (t/is (= {:duration "time.fast" :easing "curve.out"} (:tokens motion)))
    (t/is (ctsm/valid-motions? [motion]))
    (t/is (= "cubic-bezier(0.4, 0, 0.2, 1)" (ctsm/easing->css (:easing motion))))
    (t/is (= "ease-out" (ctsm/easing->css :ease-out)))
    (t/is (= ["time.fast" "curve.out"] (ctsm/token-names [motion motion])))
    ;; A value set by hand forgets its token
    (t/is (= {:easing "curve.out"} (:tokens (ctsm/set-value motion :duration 300))))
    (t/is (not (contains? (-> motion
                              (ctsm/detach-token :duration)
                              (ctsm/detach-token :easing))
                          :tokens)))
    ;; The time of a token is not the usual one of the trigger, even if it's the same
    (t/is (= 200 (-> (ctsm/set-token motion :duration {:name "time" :resolved-value 200})
                     (ctsm/set-trigger :press)
                     (:duration))))))

(t/deftest the-motions-follow-their-tokens
  (let [motions [(-> (ctsm/default-motion :hover card)
                     (ctsm/set-token :duration {:name "time" :resolved-value 200}))]]
    (t/is (= 300 (-> (ctsm/set-token-values motions {"time" {:resolved-value 300}})
                     (get-in [0 :duration]))))
    ;; Without the token, or if it's wrong, the value is kept
    (t/is (= motions (ctsm/set-token-values motions {})))
    (t/is (= motions (ctsm/set-token-values motions {"time" {:errors [{}]}})))
    (t/is (= ["quick"] (ctsm/token-names (ctsm/rename-tokens motions {"time" "quick"}))))))

(t/deftest only-valid-curves-are-saved
  (let [motion (ctsm/default-motion :hover card)]
    (t/is (ctsm/valid-motions? [(assoc motion :easing [0.34 1.56 0.64 1])]))
    (t/is (not (ctsm/valid-motions? [(assoc motion :easing [1.34 1.56 0.64 1])])))
    (t/is (not (ctsm/valid-motions? [(assoc motion :easing [0.34 1.56 0.64])])))))
