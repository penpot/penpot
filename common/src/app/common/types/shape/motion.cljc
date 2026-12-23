;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.shape.motion
  "The motions of a layer: how it, or other layers of its board, move in the
  prototype without changing to another board.

  They live only in the layer that starts them. An interaction makes a change
  that stays (the board, an overlay); a motion goes back when what started it
  ends, or plays by itself."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.types.color :as clr]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.types.shape.shadow :as ctss]
   [app.common.uuid :as uuid]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMA
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def max-motions 16)

(def trigger-types
  #{:hover :press :appear :scroll :loop})

(def origin-types
  #{:center :top :bottom :left :right})

(def neutral-values
  "What a layer has when it's where it was drawn."
  {:x 0 :y 0 :scale 1 :rotate 0 :opacity 1})

(def schema:step
  [:map {:title "MotionStep"}
   [:at [::sm/number {:min 0 :max 1}]]
   [:x {:optional true} ::sm/safe-number]
   [:y {:optional true} ::sm/safe-number]
   [:scale {:optional true} [::sm/number {:min 0 :max 100}]]
   [:rotate {:optional true} ::sm/safe-number]
   [:opacity {:optional true} [::sm/number {:min 0 :max 1}]]])

(defn- growing?
  [steps]
  (or (empty? steps)
      (apply < (map :at steps))))

(def schema:steps
  [:and {:title "MotionSteps"
         :gen/gen (sg/elements [[{:at 1 :scale 1.05}]
                                [{:at 0 :y 24 :opacity 0} {:at 1 :y 0 :opacity 1}]
                                [{:at 0 :x -4} {:at 0.5 :x 8 :rotate 3} {:at 1 :x 0}]])}
   [:vector {:min 1 :max 16} schema:step]
   [:fn {:error/message "the steps have to be sorted"} growing?]])

(def ^:private schema:look-fill
  "Without images, because nothing would keep their files, and without the
  colors of the libraries, because nothing would update them."
  [:and
   [:map {:title "MotionLookFill" :closed true}
    [:fill-opacity {:optional true} [::sm/number {:min 0 :max 1}]]
    [:fill-color {:optional true} clr/schema:hex-color]
    [:fill-color-gradient {:optional true} clr/schema:gradient]]
   [:fn #(not= (contains? % :fill-color) (contains? % :fill-color-gradient))]])

(def ^:private schema:look-stroke
  [:map {:title "MotionLookStroke" :closed true}
   [:stroke-color clr/schema:hex-color]
   [:stroke-opacity {:optional true} [::sm/number {:min 0 :max 1}]]
   [:stroke-width {:optional true} ::sm/non-negative-safe-number]
   [:stroke-style {:optional true} [::sm/one-of #{:solid :dotted :dashed :mixed}]]
   [:stroke-alignment {:optional true} [::sm/one-of #{:center :inner :outer}]]])

(def schema:look
  "How the layer is painted while the motion is active. The texts only change
  their fills."
  [:map {:title "MotionLook" :closed true}
   [:fills {:optional true} [:vector {:max 8 :gen/max 2} schema:look-fill]]
   [:strokes {:optional true} [:vector {:max 8 :gen/max 2} schema:look-stroke]]
   [:shadow {:optional true} [:vector {:max 8 :gen/max 1} ctss/schema:shadow]]
   [:r1 {:optional true} ::sm/non-negative-safe-number]
   [:r2 {:optional true} ::sm/non-negative-safe-number]
   [:r3 {:optional true} ::sm/non-negative-safe-number]
   [:r4 {:optional true} ::sm/non-negative-safe-number]])

(def look-triggers
  "The triggers with a state where the layer can have another look."
  #{:hover :press})

(def schema:target
  [:map {:title "MotionTarget"}
   [:shape ::sm/uuid]
   [:steps schema:steps]
   [:look {:optional true} schema:look]])

(def schema:time
  [::sm/int {:min 0 :max 60000}])

(defn- valid-looks?
  [{:keys [trigger targets]}]
  (or (contains? look-triggers trigger)
      (not-any? :look targets)))

(def ^:private schema:motion-attrs
  [:map {:title "Motion"}
   [:id ::sm/uuid]
   [:trigger [::sm/one-of trigger-types]]
   [:duration schema:time]
   [:delay schema:time]
   [:easing [::sm/one-of ctsi/easing-types]]
   [:origin [::sm/one-of origin-types]]
   [:stagger {:optional true} schema:time]
   [:targets [:vector {:min 1 :max 64 :gen/max 2} schema:target]]])

(def schema:motion
  [:and {:gen/gen (->> (sg/generator schema:motion-attrs)
                       (sg/fmap (fn [motion]
                                  (cond-> motion
                                    (not (valid-looks? motion))
                                    (update :targets (partial mapv #(dissoc % :look)))))))}
   schema:motion-attrs
   [:fn {:error/message "only a hover or a press can change the look"} valid-looks?]])

(def schema:motions
  [:vector {:max max-motions :gen/max 2} schema:motion])

(def check-motion
  (sm/check-fn schema:motion))

(def valid-motions?
  (sm/lazy-validator schema:motions))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; EDITION
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private default-steps
  {:hover  [{:at 1 :scale 1.05}]
   :press  [{:at 1 :scale 0.96}]
   :appear [{:at 0 :y 24 :opacity 0}]
   :scroll [{:at 0 :y 60} {:at 1 :y -60}]
   :loop   [{:at 0.5 :y -8}]})

(def ^:private default-durations
  {:hover 200 :press 120 :appear 600 :scroll 0 :loop 4000})

(defn default-target
  [trigger shape-id]
  {:shape shape-id
   :steps (get default-steps trigger)})

(defn default-motion
  [trigger shape-id]
  {:id (uuid/next)
   :trigger trigger
   :duration (get default-durations trigger)
   :delay 0
   :easing (case trigger
             :loop :ease-in-out
             :scroll :linear
             :ease-out)
   :origin :center
   :targets [(default-target trigger shape-id)]})

(defn add-motion
  [motions motion]
  (conj (or motions []) (check-motion motion)))

(defn default-shadow
  [id]
  [{:id id
    :style :drop-shadow
    :color {:color clr/black :opacity 0.2}
    :offset-x 0
    :offset-y 12
    :blur 24
    :spread 0
    :hidden false}])

(def presets
  "The effects that are offered to start with. They become normal motions."
  [{:id :lift
    :trigger :hover
    :steps [{:at 1 :y -8}]
    :look {:shadow (default-shadow nil)}}
   {:id :grow
    :trigger :hover
    :steps [{:at 1 :scale 1.05}]}
   {:id :press
    :trigger :press
    :steps [{:at 1 :scale 0.96}]}
   {:id :reveal-text
    :trigger :hover
    :content? true
    :steps [{:at 0 :y 16 :opacity 0} {:at 1}]}])

(defn preset-motion
  "The motion of a preset for a layer. The ones that are for the content move the
  texts of the layer, or the layer if it has none."
  [preset-id shape-id text-ids]
  (let [{:keys [trigger steps look content?]} (d/seek #(= preset-id (:id %)) presets)
        targets (if (and content? (seq text-ids)) (take 64 text-ids) [shape-id])]
    (assoc (default-motion trigger shape-id)
           :targets (mapv #(d/without-nils {:shape % :steps steps :look look}) targets))))

(defn can-have-look?
  "The groups and the elements of a svg have nothing of their own to paint."
  [shape]
  (not (contains? #{:group :svg-raw} (:type shape))))

(defn- index-of-motion
  [motions id]
  (d/index-of-pred motions #(= id (:id %))))

(defn update-motion
  "It's not an error if the motion doesn't exist: it can be removed by another
  user at the same time."
  [motions id f & args]
  (if-let [index (index-of-motion motions id)]
    (update motions index #(check-motion (apply f % args)))
    motions))

(defn remove-motion
  [motions id]
  (d/removev #(= id (:id %)) motions))

(defn move-motion
  "Move the motion some positions down, or up if they are negative."
  [motions id positions]
  (if-let [index (index-of-motion motions id)]
    (let [others   (remove-motion motions id)
          position (-> (+ index positions) (max 0) (min (count others)))]
      (-> (subvec others 0 position)
          (conj (nth motions index))
          (into (subvec others position))))
    motions))

(defn- find-step
  [steps at]
  (d/seek #(== at (:at %)) steps))

(defn get-step-value
  "The value of an attribute in one of the steps. A step that doesn't exist is
  the drawn layer."
  [steps at attr]
  (get (find-step steps at) attr (get neutral-values attr)))

(defn- update-step
  "The steps and the values that are the same as the drawn layer are not kept,
  but there is always one step."
  [steps at attr value]
  (let [step   (or (find-step steps at) {:at at})
        step   (if (== value (get neutral-values attr))
                 (dissoc step attr)
                 (assoc step attr value))
        others (d/removev #(== at (:at %)) steps)]
    (if (and (= [:at] (keys step)) (seq others) (contains? #{0 1} at))
      others
      (into [] (sort-by :at (conj others step))))))

(defn set-step-value
  "Change one value of the steps of a target."
  [motion shape-id at attr value]
  (update motion :targets
          (fn [targets]
            (mapv #(cond-> %
                     (= shape-id (:shape %))
                     (update :steps update-step at attr value))
                  targets))))

(defn update-look
  "Change how a target is painted. Without any attribute there is no look."
  [motion shape-id f & args]
  (update motion :targets
          (fn [targets]
            (mapv (fn [target]
                    (if (= shape-id (:shape target))
                      (let [look (d/without-nils (apply f (:look target) args))]
                        (if (seq look)
                          (assoc target :look look)
                          (dissoc target :look)))
                      target))
                  targets))))

(defn add-target
  [motion shape-id]
  (cond-> motion
    (not-any? #(= shape-id (:shape %)) (:targets motion))
    (update :targets conj (default-target (:trigger motion) shape-id))))

(defn remove-target
  "The last target stays: a motion that moves nothing has to be removed."
  [motion shape-id]
  (cond-> motion
    (next (:targets motion))
    (update :targets #(d/removev (comp #{shape-id} :shape) %))))

(defn- update-targets
  "Replace the layer of each target with what `f` gives for it. The targets, and
  then the motions, that end without a layer are removed."
  [motions f]
  (into []
        (keep (fn [motion]
                (let [targets (into []
                                    (keep (fn [target]
                                            (when-let [id (f (:shape target))]
                                              (assoc target :shape id))))
                                    (:targets motion))]
                  (when (seq targets)
                    (assoc motion :targets targets)))))
        motions))

(defn remap-targets
  "Point the targets to the new layers of a copy. The ones that were not copied
  stay only if `keep?` is true for them."
  [motions ids-map keep?]
  (update-targets motions #(or (get ids-map %) (when (keep? %) %))))

(defn remove-targets
  "Remove the targets whose layer is in the set `ids`."
  [motions ids]
  (update-targets motions #(when-not (contains? ids %) %)))

(defn targets-any?
  "Check if any of the layers of the set `ids` is a target."
  [motions ids]
  (boolean (some (fn [motion]
                   (some #(contains? ids (:shape %)) (:targets motion)))
                 motions)))

(defn update-motions
  "Update the motions of a layer. A layer without them doesn't have the attr."
  [shape f & args]
  (if-let [motions (:motions shape)]
    (let [motions (apply f motions args)]
      (if (seq motions)
        (assoc shape :motions motions)
        (dissoc shape :motions)))
    shape))

(defn uses-motions?
  "Check if any of the layers has motions."
  [objects]
  (boolean (some #(seq (:motions %)) (vals objects))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PLAY
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn complete-steps
  "The steps with all their values, and with the two ends."
  [steps]
  (let [steps (mapv #(merge neutral-values %) steps)]
    (cond-> steps
      (not (zero? (:at (first steps))))
      (->> (into [(assoc neutral-values :at 0)]))

      (not (== 1 (:at (peek steps))))
      (conj (assoc neutral-values :at 1)))))

(defn interpolate
  "The values between two of them, being `t` 0 the first and 1 the second. The
  easings can go out of that range."
  [from to t]
  (reduce-kv (fn [result k neutral]
               (let [a (get from k neutral)
                     b (get to k neutral)]
                 (assoc result k (+ a (* t (- b a))))))
             {}
             neutral-values))

(defn sample
  "The values of the steps for a progress between 0 and 1."
  [steps progress]
  (let [steps    (complete-steps steps)
        progress (-> progress (max 0) (min 1))
        [a b]    (or (d/seek (fn [[_ b]] (<= progress (:at b)))
                             (partition 2 1 steps))
                     (take-last 2 steps))]
    (interpolate a b (/ (- progress (:at a))
                        (- (:at b) (:at a))))))

(defn apply-look
  "The layer painted with the look of a motion."
  [shape look]
  (if (= :text (:type shape))
    (if-let [fills (:fills look)]
      (d/update-when shape :position-data (partial mapv #(assoc % :fills fills)))
      shape)
    (merge shape look)))

(defn origin-point
  "The point of the layer that doesn't move when it's scaled or rotated."
  [selrect origin]
  (let [{:keys [x y width height]} selrect]
    {:x (+ x (case origin
               :left 0
               :right width
               (/ width 2)))
     :y (+ y (case origin
               :top 0
               :bottom height
               (/ height 2)))}))

(defn values->transform
  "The css transform for the values. The functions and their order are always the
  same, so the browser can animate from any of them to any other. The origin is
  part of it, because the `transform-origin` of the svg elements is not reliable."
  [{:keys [x y scale rotate]} center]
  (let [cx (:x center)
        cy (:y center)]
    (dm/str "translate(" (+ cx x) "px, " (+ cy y) "px)"
            " rotate(" rotate "deg)"
            " scale(" scale ")"
            " translate(" (- cx) "px, " (- cy) "px)")))

(defn target-delay
  "Milliseconds that the target in that position waits."
  [motion index]
  (+ (:delay motion)
     (* index (get motion :stagger 0))))
