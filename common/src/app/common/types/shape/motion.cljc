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
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.types.color :as clr]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.types.shape.shadow :as ctss]
   [app.common.types.token :as cto]
   [app.common.uuid :as uuid]
   [cuerdas.core :as str]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMA
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def max-motions 16)

(def trigger-types
  #{:hover :press :appear :scroll :loop})

(def origin-types
  #{:center :top :bottom :left :right})

(def repeat-types
  "If a motion that starts when its layer appears plays again each time."
  #{:once :every-time})

(def direction-types
  "If each turn of a loop starts again, or goes back from where the previous one
  ended."
  #{:normal :alternate})

(def split-types
  "The pieces of a text that move one by one."
  #{:word :letter})

(def default-split
  {:by :word :each 60})

(def marquee-directions
  #{:left :right :up :down})

(def default-marquee
  "The speed is in pixels per second. While the pointer is over the board it's
  multiplied by the one of the hover."
  {:direction :left :speed 60 :gap 40 :hover-speed 0})

(def default-amount
  "The part of the layer that has to be visible to say that it appeared."
  0.2)

(def default-range
  "The part of the way of a layer through the screen where the scroll moves it:
  it goes from 0, when its top enters from below, to 1, when its bottom leaves
  above."
  [0 1])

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

(def schema:time
  [::sm/int {:min 0 :max 60000}])

(def schema:easing
  "The name of a curve, or its four numbers."
  [:or
   [::sm/one-of ctsi/easing-types]
   [:and {:gen/gen (sg/elements [[0.4 0 0.2 1] [0.34 1.56 0.64 1]])}
    [:tuple ::sm/safe-number ::sm/safe-number ::sm/safe-number ::sm/safe-number]
    [:fn cto/valid-cubic-bezier?]]])

(def schema:tokens
  "The names of the tokens where the values come from. The motion always has the
  values too, to be played without them."
  [:map {:title "MotionTokens"}
   [:duration {:optional true} cto/schema:token-name]
   [:easing {:optional true} cto/schema:token-name]])

(def schema:split
  "The milliseconds are the ones between a piece and the next."
  [:map {:title "MotionSplit"}
   [:by [::sm/one-of split-types]]
   [:each schema:time]])

(def schema:target
  [:map {:title "MotionTarget"}
   [:shape ::sm/uuid]
   [:steps schema:steps]
   [:look {:optional true} schema:look]
   [:split {:optional true} schema:split]])

(def schema:range
  [:and {:title "MotionRange"
         :gen/gen (sg/elements [[0 1] [0 0.5] [0.25 0.75]])}
   [:tuple
    [::sm/number {:min 0 :max 1}]
    [::sm/number {:min 0 :max 1}]]
   [:fn {:error/message "the range has to grow"} (fn [[start end]] (< start end))]])

(def schema:marquee
  [:map {:title "MotionMarquee"}
   [:direction [::sm/one-of marquee-directions]]
   [:speed [::sm/number {:min 1 :max 5000}]]
   [:gap [::sm/number {:min 0 :max 10000}]]
   [:hover-speed [::sm/number {:min 0 :max 1}]]])

(defn- valid-looks?
  [{:keys [trigger targets]}]
  (or (contains? look-triggers trigger)
      (not-any? :look targets)))

(defn- valid-splits?
  [{:keys [trigger targets]}]
  (or (= :appear trigger)
      (not-any? :split targets)))

(defn- valid-marquee?
  "It moves what is inside of its layer, so it can't have more targets."
  [{:keys [trigger targets marquee]}]
  (or (nil? marquee)
      (and (= :loop trigger)
           (= 1 (count targets)))))

(def ^:private schema:motion-attrs
  [:map {:title "Motion"}
   [:id ::sm/uuid]
   [:trigger [::sm/one-of trigger-types]]
   [:duration schema:time]
   [:delay schema:time]
   [:easing schema:easing]
   [:tokens {:optional true} schema:tokens]
   [:origin [::sm/one-of origin-types]]
   [:stagger {:optional true} schema:time]
   [:amount {:optional true} [::sm/number {:min 0 :max 1}]]
   [:repeat {:optional true} [::sm/one-of repeat-types]]
   [:range {:optional true} schema:range]
   [:direction {:optional true} [::sm/one-of direction-types]]
   [:marquee {:optional true} schema:marquee]
   [:targets [:vector {:min 1 :max 64 :gen/max 2} schema:target]]])

(def schema:motion
  [:and {:gen/gen (->> (sg/generator schema:motion-attrs)
                       (sg/fmap (fn [motion]
                                  (cond-> motion
                                    (not (valid-looks? motion))
                                    (update :targets (partial mapv #(dissoc % :look)))

                                    (not (valid-splits? motion))
                                    (update :targets (partial mapv #(dissoc % :split)))

                                    (not (valid-marquee? motion))
                                    (dissoc :marquee)))))}
   schema:motion-attrs
   [:fn {:error/message "only a hover or a press can change the look"} valid-looks?]
   [:fn {:error/message "only what appears can divide a text"} valid-splits?]
   [:fn {:error/message "a marquee is a loop with only one target"} valid-marquee?]])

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
   :scroll [{:at 0 :y -60} {:at 1 :y 60}]
   :loop   [{:at 1 :y -12}]})

(def ^:private default-durations
  {:hover 200 :press 120 :appear 600 :scroll 0 :loop 2000})

(defn- default-easing
  [trigger]
  (case trigger
    :loop :ease-in-out
    :scroll :linear
    :ease-out))

(defn default-target
  [trigger shape-id]
  {:shape shape-id
   :steps (get default-steps trigger)})

(defn default-motion
  [trigger shape-id]
  (cond-> {:id (uuid/next)
           :trigger trigger
           :duration (get default-durations trigger)
           :delay 0
           :easing (default-easing trigger)
           :origin :center
           :targets [(default-target trigger shape-id)]}
    (= :loop trigger)
    (assoc :direction :alternate)))

(defn set-trigger
  "Change what starts the motion. What only the previous trigger has is removed,
  and what nobody changed takes the value that is usual for the new one."
  [{previous :trigger :as motion} trigger]
  (if (= previous trigger)
    motion
    (cond-> (assoc motion :trigger trigger)
      (and (= (:duration motion) (get default-durations previous))
           (nil? (dm/get-in motion [:tokens :duration])))
      (assoc :duration (get default-durations trigger))

      (and (= (:easing motion) (default-easing previous))
           (nil? (dm/get-in motion [:tokens :easing])))
      (assoc :easing (default-easing trigger))

      (not= :appear trigger)
      (dissoc :amount :repeat)

      (not= :scroll trigger)
      (dissoc :range)

      (= :loop trigger)
      (assoc :direction :alternate)

      (= :loop previous)
      (dissoc :direction :marquee)

      :always
      (update :targets
              (partial mapv
                       (fn [target]
                         (cond-> target
                           (or (some? (:marquee motion))
                               (= (:steps target) (get default-steps previous)))
                           (assoc :steps (get default-steps trigger))

                           (not (contains? look-triggers trigger))
                           (dissoc :look)

                           (not= :appear trigger)
                           (dissoc :split))))))))

(defn easing->css
  [easing]
  (if (keyword? easing)
    (d/name easing)
    (dm/str "cubic-bezier(" (str/join ", " easing) ")")))

(defn detach-token
  "Forget the token of an attribute, that keeps its value."
  [motion attr]
  (let [tokens (dissoc (:tokens motion) attr)]
    (if (empty? tokens)
      (dissoc motion :tokens)
      (assoc motion :tokens tokens))))

(defn set-value
  "Set by hand an attribute that can have a token."
  [motion attr value]
  (-> motion
      (assoc attr value)
      (detach-token attr)))

(defn- token-value->value
  "The value for the attribute, or nil if the one of the token can't be used."
  [attr value]
  (case attr
    :duration (when (number? value)
                (-> value (max 0) (min 60000) (mth/round) (int)))
    :easing   (when (cto/valid-cubic-bezier? value)
                (vec value))))

(defn set-token
  "Take the value of an attribute from a token, that has to be resolved."
  [motion attr {:keys [name resolved-value]}]
  (if-let [value (token-value->value attr resolved-value)]
    (-> motion
        (assoc attr value)
        (assoc-in [:tokens attr] name))
    motion))

(defn token-names
  "The names of the tokens that the motions use."
  [motions]
  (into [] (comp (mapcat (comp vals :tokens)) (distinct)) motions))

(defn rename-tokens
  "`renames` goes from the old names to the new ones."
  [motions renames]
  (mapv (fn [motion]
          (d/update-when motion :tokens update-vals #(get renames % %)))
        motions))

(defn set-token-values
  "The motions with the current values of their tokens. The ones of the tokens
  that are not there any more are kept."
  [motions resolved-tokens]
  (mapv (fn [motion]
          (reduce-kv (fn [motion attr token-name]
                       (if-let [token (get resolved-tokens token-name)]
                         (set-token motion attr (assoc token :name token-name))
                         motion))
                     motion
                     (:tokens motion)))
        motions))

(defn set-range-value
  "Change where the scroll starts to move the layers, with the index 0, or where
  it ends, with 1. The one that changes never goes past the other."
  [motion index value]
  (let [[start end] (get motion :range default-range)]
    (assoc motion :range
           (if (zero? index)
             [(-> value (max 0) (min (- end 0.01))) end]
             [start (-> value (max (+ start 0.01)) (min 1))]))))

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
    :steps [{:at 0 :y 16 :opacity 0} {:at 1}]}
   {:id :fade-up
    :trigger :appear
    :steps [{:at 0 :y 24 :opacity 0}]}
   {:id :fade-in
    :trigger :appear
    :steps [{:at 0 :opacity 0}]}
   {:id :scale-in
    :trigger :appear
    :steps [{:at 0 :scale 0.9 :opacity 0}]}
   {:id :split-words
    :trigger :appear
    :steps [{:at 0 :y 24 :opacity 0}]
    :split default-split}
   {:id :split-letters
    :trigger :appear
    :steps [{:at 0 :y 16 :opacity 0}]
    :split {:by :letter :each 30}}
   {:id :parallax
    :trigger :scroll
    :steps [{:at 0 :y -60} {:at 1 :y 60}]}
   {:id :float
    :trigger :loop
    :steps [{:at 1 :y -12}]}
   {:id :spin
    :trigger :loop
    :steps [{:at 1 :rotate 360}]
    :attrs {:direction :normal :easing :linear :duration 8000}}
   {:id :marquee
    :trigger :loop
    :steps [{:at 1}]
    :attrs {:direction :normal :easing :linear :marquee default-marquee}}])

(defn can-have-preset?
  "Only the boards have layers that can go around inside of them, and only the
  texts can be divided."
  [preset-id shape]
  (case preset-id
    :marquee                      (= :frame (:type shape))
    (:split-words :split-letters) (= :text (:type shape))
    true))

(defn preset-motion
  "The motion of a preset for a layer. The ones that are for the content move the
  texts of the layer, or the layer if it has none."
  [preset-id shape-id text-ids]
  (let [{:keys [trigger steps look split content? attrs]} (d/seek #(= preset-id (:id %)) presets)
        targets (if (and content? (seq text-ids)) (take 64 text-ids) [shape-id])]
    (-> (default-motion trigger shape-id)
        (merge attrs)
        (assoc :targets (mapv #(d/without-nils {:shape % :steps steps :look look :split split}) targets)))))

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

(defn set-split
  "Divide the text of a target, or leave it in one piece without `split`."
  [motion shape-id split]
  (update motion :targets
          (fn [targets]
            (mapv #(cond
                     (not= shape-id (:shape %)) %
                     (some? split)              (assoc % :split split)
                     :else                      (dissoc % :split))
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

(def ^:private max-copies 8)

(defn marquee-layout
  "How far the content of a board goes in each turn of a marquee, and where its
  copies have to be so there is never a hole, being 0 the one that was drawn.
  The copies are limited, so if the content is too small the gap grows."
  [{:keys [direction gap]} board content]
  (let [[start size]   (if (contains? #{:left :right} direction)
                         [:x :width]
                         [:y :height])
        length         (get content size)
        board-start    (get board start)
        board-size     (get board size)
        ;; From the start of the content to each side of the board
        before         (- board-start (get content start))
        after          (+ before board-size)
        distance       (max 1
                            (+ length gap)
                            (/ board-size (- max-copies 3)))
        first-copy     (-> (/ (- before length) distance) (mth/floor) (inc) (min 0))
        last-copy      (-> (/ after distance) (mth/ceil) (max 1))]
    {:distance distance
     :copies (->> (range first-copy (inc last-copy))
                  ;; The drawn one is the first, and then the nearest
                  (sort-by abs)
                  (take max-copies)
                  (mapv #(* % distance)))}))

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
