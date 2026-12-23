;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.viewer.motion
  "Play the motions of the layers in the viewer.

  Each viewport has a player, that knows which layers move others and the nodes
  of the ones that are moved. It animates the nodes by itself: nothing of this
  goes through the store or draws the board again. A page without motions has no
  player and its DOM is the same as always."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.rect :as grc]
   [app.common.types.shape.motion :as ctsm]
   [app.common.types.shape.smart-animate :as ctsa]
   [app.common.uuid :as uuid]
   [app.main.ui.context :as ctx]
   [app.main.ui.shapes.shape :refer [shape-container]]
   [app.main.ui.viewer.split-text :as split]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.object :as obj]
   [cuerdas.core :as str]
   [goog.events :as events]
   [rumext.v2 :as mf]))

(def player-ctx (mf/create-context nil))

(def memory-ctx
  "The motions that play only once and already did it. It has to live more than
  the boards, that are drawn again when the user comes back to them."
  (mf/create-context nil))

(def copy-ctx
  "True inside the copies of the layers of a marquee."
  (mf/create-context false))

(def ^:private tap-distance
  "Pixels that a finger can move while it touches the screen and still be a tap."
  8)

(defn reduced-motion?
  []
  (.-matches ^js (.matchMedia globals/window "(prefers-reduced-motion: reduce)")))

;; --- Tracks
;;
;; A track is one target of a motion, seen from the layer that is moved: the
;; layer that starts the motion, the motion, and the position in its targets.

(def ^:private state-triggers
  #{:hover :press})

(defn index-motions
  "The tracks of each layer that is moved by others or by itself."
  [objects]
  (reduce (fn [result {:keys [id motions hidden]}]
            (if hidden
              result
              (reduce (fn [result [motion index target]]
                        (update result (:shape target) (fnil conj [])
                                {:owner id :motion motion :index index}))
                      result
                      (for [motion         motions
                            [index target] (d/enumerate (:targets motion))]
                        [motion index target]))))
          {}
          (vals objects)))

(defn- state-track?
  [{:keys [motion]}]
  (contains? state-triggers (:trigger motion)))

(defn- appear-track?
  [{:keys [motion]}]
  (= :appear (:trigger motion)))

(defn- scroll-track?
  [{:keys [motion]}]
  (= :scroll (:trigger motion)))

(defn- loop-track?
  [{:keys [motion]}]
  (and (= :loop (:trigger motion))
       (nil? (:marquee motion))))

(defn- marquee-track?
  "A layer can't make a marquee of another one."
  [shape-id {:keys [owner motion index]}]
  (and (some? (:marquee motion))
       (= shape-id owner (dm/get-in motion [:targets index :shape]))))

(defn sort-loops
  "The loops of a layer from the inside to the outside. The ones that rotate go
  first, or they would turn the way of the others too."
  [tracks]
  (->> (filter loop-track? tracks)
       (sort-by (fn [{:keys [motion index]}]
                  (if (some :rotate (dm/get-in motion [:targets index :steps])) 0 1)))))

(defn- get-steps
  [{:keys [motion index]}]
  (ctsm/complete-steps (dm/get-in motion [:targets index :steps])))

(defn active-state
  "What a layer is doing, being the press the most important."
  [{:keys [hover? press? focus?]}]
  (cond
    press?               :press
    (or hover? focus?)   :hover
    :else                nil))

(defn choose-track
  "The track that a layer has to play for the state of the layers that move it:
  a press goes before a hover, and the last one that started before the others."
  [tracks owners]
  (->> tracks
       (filter (fn [{:keys [owner motion]}]
                 (let [state (get owners owner)]
                   (case (:trigger motion)
                     :press (true? (:press? state))
                     :hover (some? (active-state (dissoc state :press?)))
                     false))))
       (sort-by (fn [{:keys [owner motion]}]
                  [(if (= :press (:trigger motion)) 1 0)
                   (dm/get-in owners [owner :order] 0)]))
       (last)))

(defn- get-start-values
  [tracks]
  (or (->> tracks
           (map #(dissoc (first (get-steps %)) :at))
           (d/seek #(not= ctsm/neutral-values %)))
      ctsm/neutral-values))

(defn get-rest-values
  "The values of a layer when nothing moves it. A motion can start in a place
  that is not the one where the layer was drawn."
  [tracks]
  (get-start-values (filter state-track? tracks)))

(defn- appear-key
  [{:keys [owner motion]}]
  [owner (:id motion)])

(defn get-appear-values
  "The values of a layer that waits for its owner to appear, or that already did
  it. `seen` has the keys of the motions that started."
  [tracks seen]
  (let [tracks (filter appear-track? tracks)]
    (if-let [track (d/seek #(contains? seen (appear-key %)) tracks)]
      (dissoc (peek (get-steps track)) :at)
      (get-start-values tracks))))

(defn- interpolate-center
  [from to t]
  {:x (+ (:x from) (* t (- (:x to) (:x from))))
   :y (+ (:y from) (* t (- (:y to) (:y from))))})

(defn make-keyframes
  "The frames for the browser. Each motion can have its own origin, so the origin
  goes from one to the other too."
  [steps from-center center]
  (into-array
   (map (fn [{:keys [at opacity] :as values}]
          #js {:offset at
               :opacity opacity
               :transform (ctsm/values->transform values (interpolate-center from-center center at))})
        steps)))

;; --- Layers
;;
;; The state of a node: the values and origin that it has when it's still, or
;; the steps that it's playing.

(defn- apply-values
  [node values center]
  (let [still? (= ctsm/neutral-values (select-keys values (keys ctsm/neutral-values)))]
    (dom/set-style! node "transform" (if still? "" (ctsm/values->transform values center)))
    (dom/set-style! node "opacity" (if still? "" (dm/str (:opacity values))))))

(defn- get-current
  "The values and origin that a layer shows right now."
  [{:keys [animation steps from-center center values]}]
  (if (some? animation)
    (let [progress (or (.-progress ^js (.getComputedTiming ^js (.-effect ^js animation))) 1)]
      {:values (ctsm/sample steps progress)
       :center (interpolate-center from-center center progress)})
    {:values values
     :center center}))

(defn- stop
  [layer]
  (when-let [animation (:animation @layer)]
    (set! (.-onfinish ^js animation) nil)
    (.cancel ^js animation)
    (vswap! layer dissoc :animation))
  ;; The pieces of its text go away with their animations
  (when-let [remove-pieces (:remove-pieces @layer)]
    (remove-pieces))
  (vswap! layer dissoc :remove-pieces :waiting))

(defn- finish
  "Leave the last values in the node. An animation that is only finished keeps
  its place in the browser forever."
  [layer]
  (let [{:keys [node steps center]} @layer
        values (dissoc (peek steps) :at)]
    (apply-values node values center)
    (vswap! layer assoc :values values)
    (stop layer)))

(defn- play
  "Go from where the layer is now to the end of the steps."
  [layer {:keys [steps center duration delay easing]}]
  (let [current (get-current @layer)
        steps   (into [(assoc (:values current) :at 0)] (rest steps))
        reduced? (reduced-motion?)]
    (vswap! layer assoc
            :steps steps
            :from-center (:center current)
            :center center)
    (if (or reduced? (zero? (+ duration delay)))
      (finish layer)
      (let [animation (.animate ^js (:node @layer)
                                (make-keyframes steps (:center current) center)
                                #js {:duration duration
                                     :delay delay
                                     :easing (ctsm/easing->css easing)
                                     :fill "both"})]
        ;; The new one is already over the old one, so there is no empty frame
        (stop layer)
        (set! (.-onfinish ^js animation) #(finish layer))
        (vswap! layer assoc :animation animation)))))

(defn- play-pieces
  "Like `play`, but with the pieces of the text one after the other."
  [layer shape split {:keys [steps center duration delay easing] :as params}]
  (let [waiting #js {}]
    (vswap! layer assoc :waiting waiting)
    ;; With another font the letters would be in other places
    (.then ^js (.. ^js globals/document -fonts -ready)
           (fn []
             (when (identical? waiting (:waiting @layer))
               (if-let [{:keys [pieces remove]} (split/make-pieces (:node @layer) shape split)]
                 (let [last-index (dec (count pieces))]
                   (vswap! layer assoc
                           :remove-pieces remove
                           :steps steps
                           :center center)
                   (apply-values (:node @layer) ctsm/neutral-values center)
                   (doseq [[index {:keys [node selrect]}] (d/enumerate pieces)]
                     (let [center    (ctsm/origin-point selrect :center)
                           animation (.animate ^js node
                                               (make-keyframes steps center center)
                                               #js {:duration duration
                                                    :delay (+ delay (split/piece-delay split index))
                                                    :easing (ctsm/easing->css easing)
                                                    :fill "both"})]
                       (when (= index last-index)
                         (set! (.-onfinish ^js animation)
                               #(when (identical? waiting (:waiting @layer))
                                  (finish layer)))))))
                 (play layer params)))))))

;; --- Looks
;;
;; The other looks of a layer are drawn over it and appear while it disappears.
;; Being added, and not one over the other, a color that is not opaque doesn't let
;; see what is behind in the middle of the change.

(defn- look-key
  [{:keys [owner motion]}]
  (dm/str owner "-" (:id motion)))

(defn- get-look
  [{:keys [motion index]}]
  (dm/get-in motion [:targets index :look]))

(defn- show-look
  "Change to the look of the track, or to the drawn one, with the same time as
  its movement. The nodes of the loops are between the layer and its looks."
  [layer track {:keys [duration delay easing]}]
  (let [current    (if (some-> track get-look) (look-key track) "drawn")
        transition (if (reduced-motion?)
                     "none"
                     (dm/str "opacity " duration "ms " (ctsm/easing->css easing) " " delay "ms"))
        selector   (dm/str ":scope"
                           (str/repeat " > [data-motion=loop]" (:loops @layer))
                           " > [data-motion=looks] > [data-look]")]
    (doseq [node (array-seq (.querySelectorAll ^js (:node @layer) selector))]
      (dom/set-style! node "transition" transition)
      (dom/set-style! node "opacity" (if (= current (dom/get-attribute node "data-look")) "1" "0")))))

;; --- Player

(defn make-player
  "The motions that are in `memory` already played. The ones of a player that is
  `settled?` too: its layers are always where they end."
  [objects memory settled?]
  (let [tracks  (index-motions objects)
        appears (->> (mapcat val tracks)
                     (filter appear-track?)
                     (group-by :owner))]
    {:objects objects
     :tracks  tracks
     ;; The layers moved by each one
     :targets (reduce-kv (fn [result id tracks]
                           (reduce #(update %1 (:owner %2) (fnil conj #{}) id)
                                   result
                                   (filter state-track? tracks)))
                         {}
                         tracks)
     ;; The tracks that start when each layer appears
     :appears appears
     :memory  memory
     :seen    (volatile! (if settled?
                           (into #{} (comp (mapcat val) (map appear-key)) appears)
                           @memory))
     ;; The layers that never stop, and those of them that are in the screen
     :loops   (into #{}
                    (comp (filter (fn [[id tracks]]
                                    (some #(or (loop-track? %) (marquee-track? id %)) tracks)))
                          (map key))
                    tracks)
     :shown   (volatile! #{})
     ;; The nodes that say if a layer is in the screen. They don't move
     :areas   (volatile! {})
     :scroll? (boolean (some #(some scroll-track? %) (vals tracks)))
     ;; The svg with the layers that go with the scroll
     :viewport (volatile! nil)
     ;; What the user is doing with each one
     :owners  (volatile! {})
     :order   (volatile! 0)
     ;; The nodes of each moved layer, for each kind of motion. They can be two,
     ;; because the fixed layers are in another svg
     :layers  (volatile! {})}))

(defn owner?
  "Check if the layer moves something when the user is over it or presses it."
  [player shape-id]
  (contains? (:targets player) shape-id))

(defn watched?
  "Check if something starts or stops when the layer is in the screen."
  [player shape-id]
  (or (contains? (:appears player) shape-id)
      (contains? (:loops player) shape-id)))

(defn get-marquee
  "The track that makes the layers of a board go around. There is only one."
  [player shape-id]
  (d/seek #(marquee-track? shape-id %) (get-in player [:tracks shape-id])))

(defn- get-layers
  [player kind shape-id]
  (get-in @(:layers player) [kind shape-id]))

(defn- place
  "Leave the layer in other values, without any animation."
  [layer values]
  (stop layer)
  (vswap! layer assoc :values values)
  (apply-values (:node @layer) values (:center @layer)))

(defn moved?
  [player shape-id]
  (contains? (:tracks player) shape-id))

(defn- refresh-layer
  "Play what corresponds to the state of the owners, if it's not already there."
  [player shape-id layer]
  (let [tracks   (get-in player [:tracks shape-id])
        track    (choose-track tracks @(:owners player))
        previous (:track @layer)]
    (when (not= track previous)
      (let [{:keys [motion index]} (or track previous)
            {:keys [duration easing origin]} motion
            timing {:duration duration
                    ;; Everything goes back at the same time
                    :delay    (if (some? track) (ctsm/target-delay motion index) 0)
                    :easing   easing}]
        (vswap! layer assoc :track track)
        (show-look layer track timing)
        (play layer
              (assoc timing
                     :steps  (if (some? track)
                               (get-steps track)
                               [{:at 0} (assoc (get-rest-values tracks) :at 1)])
                     :center (ctsm/origin-point (:selrect @layer) origin)))))))

(defn- update-owner
  [player shape-id changes]
  (when (owner? player shape-id)
    (let [owners   (:owners player)
          previous (get @owners shape-id)
          current  (merge previous changes)]
      (when (not= previous current)
        (vswap! owners assoc shape-id
                (cond-> current
                  (not= (active-state previous) (active-state current))
                  (assoc :order (vswap! (:order player) inc))))
        (doseq [target-id (get-in player [:targets shape-id])
                layer     (get-layers player :state target-id)]
          (refresh-layer player target-id layer))))))

(defn- rest-player
  "Leave all the layers as when nothing moves them, without any transition."
  [player]
  (vreset! (:owners player) {})
  (doseq [[shape-id layers] (:state @(:layers player))
          layer             layers]
    (vswap! layer dissoc :track)
    (show-look layer nil {:duration 0 :delay 0 :easing :linear})
    (place layer (get-rest-values (get-in player [:tracks shape-id])))))

(defn- get-values
  "Where a layer has to be before any animation."
  [player kind shape-id]
  (let [tracks (get-in player [:tracks shape-id])]
    (case kind
      :state  (get-rest-values tracks)
      ;; The scroll moves it before the first frame
      :scroll ctsm/neutral-values
      :loop   ctsm/neutral-values
      :marquee ctsm/neutral-values
      :appear (get-appear-values tracks @(:seen player)))))

(defn- add-layer
  "Register the node of a layer, that for a loop is only of one of its tracks.
  Returns the function that removes it."
  [player kind shape-id track node selrect center]
  (let [layer (volatile! {:node node
                          :track (when (contains? #{:loop :marquee} kind) track)
                          :loops (count (filter loop-track? (get-in player [:tracks shape-id])))
                          :selrect selrect
                          :center center
                          :values (get-values player kind shape-id)})]
    (vswap! (:layers player) update-in [kind shape-id] (fnil conj #{}) layer)
    (when (= kind :state)
      (refresh-layer player shape-id layer))
    (fn []
      (stop layer)
      (vswap! (:layers player) update-in [kind shape-id] disj layer))))

;; --- Appear

(defn- add-area
  "Register the node that says if a layer is in the screen. Returns the function
  that removes it."
  [player shape-id node]
  (vswap! (:areas player) update shape-id (fnil conj #{}) node)
  #(vswap! (:areas player) update shape-id disj node))

(defn- get-track-target
  [{:keys [motion index]}]
  (dm/get-in motion [:targets index :shape]))

(defn- show
  "The owner of the tracks, all of the same motion, appeared."
  [player tracks]
  (let [{:keys [motion] :as track} (first tracks)
        seen-key                   (appear-key track)]
    (when-not (contains? @(:seen player) seen-key)
      (vswap! (:seen player) conj seen-key)
      (when (not= :every-time (:repeat motion))
        (vswap! (:memory player) conj seen-key))
      (doseq [track tracks
              layer (get-layers player :appear (get-track-target track))]
        (let [shape  (get-in player [:objects (get-track-target track)])
              split  (dm/get-in motion [:targets (:index track) :split])
              params {:steps    (get-steps track)
                      :center   (ctsm/origin-point (:selrect @layer) (:origin motion))
                      :duration (:duration motion)
                      :delay    (ctsm/target-delay motion (:index track))
                      :easing   (:easing motion)}]
          (if (and (some? split) (split/can-split? shape) (not (reduced-motion?)))
            (play-pieces layer shape split params)
            (play layer params)))))))

(defn- hide
  "The owner of the tracks, all of the same motion, is out of the screen. If it
  has to play again its layers go back while nobody sees them."
  [player tracks]
  (let [{:keys [motion] :as track} (first tracks)
        seen-key                   (appear-key track)]
    (when (and (= :every-time (:repeat motion))
               (contains? @(:seen player) seen-key))
      (vswap! (:seen player) disj seen-key)
      (doseq [shape-id (map get-track-target tracks)
              layer    (get-layers player :appear shape-id)]
        (place layer (get-values player :appear shape-id))))))

(defn get-threshold
  "The part of a layer that has to be visible. The ones that are bigger than the
  screen can't show more than what fits in it."
  [amount size screen]
  (let [fit (fn [k]
              (if (pos? (get size k))
                (min 1 (/ (get screen k) (get size k)))
                1))]
    (* amount (fit :width) (fit :height))))

(defn- observe
  "Call `on-change` with the last change of the node in the screen. Returns the
  function that stops it."
  [node on-change options]
  (let [observer (js/IntersectionObserver. #(on-change (peek (vec %))) options)]
    (.observe ^js observer node)
    #(.disconnect ^js observer)))

(defn- watch-appear
  [player tracks node section]
  (let [amount    (get-in (first tracks) [:motion :amount] ctsm/default-amount)
        threshold (get-threshold amount
                                 (dom/get-bounding-rect node)
                                 (dom/get-client-size section))
        on-change (fn [entry]
                    (cond
                      (not (.-isIntersecting ^js entry))
                      (hide player tracks)

                      (>= (.-intersectionRatio ^js entry) (- threshold 0.001))
                      (show player tracks)))]
    (observe node on-change #js {:root section
                                 :threshold #js [0 threshold]})))

;; --- Loop

(defn- start-marquee
  [layer]
  (let [{:keys [node track distance rate]} @layer
        {:keys [direction speed]}          (-> track :motion :marquee)
        end       (if (contains? #{:left :right} direction)
                    (dm/str "translate(" (- distance) "px, 0px)")
                    (dm/str "translate(0px, " (- distance) "px)"))
        animation (.animate ^js node
                            #js [#js {:transform "translate(0px, 0px)"}
                                 #js {:transform end}]
                            #js {:duration (* 1000 (/ distance speed))
                                 :direction (if (contains? #{:left :up} direction) "normal" "reverse")
                                 :iterations js/Infinity})]
    (when (some? rate)
      (.updatePlaybackRate ^js animation rate))
    (vswap! layer assoc :animation animation)))

(defn- set-marquee-rate
  "Change the speed from where the layers are now."
  [player shape-id rate]
  (doseq [layer (get-layers player :marquee shape-id)]
    (vswap! layer assoc :rate rate)
    (when-let [animation (:animation @layer)]
      (.updatePlaybackRate ^js animation rate))))

(defn- start-loop
  [layer]
  (let [{:keys [node track selrect]} @layer
        {:keys [motion index]}       track
        {:keys [duration easing]}    motion
        center (ctsm/origin-point selrect (:origin motion))]
    (when (pos? duration)
      (vswap! layer assoc :animation
              (.animate ^js node
                        (make-keyframes (get-steps track) center center)
                        #js {:duration duration
                             :delay (ctsm/target-delay motion index)
                             :easing (ctsm/easing->css easing)
                             :direction (d/name (get motion :direction :normal))
                             :iterations js/Infinity
                             :fill "backwards"})))))

(defn- refresh-loop
  "The loops only work while somebody can see them, and then they go on from
  where they were."
  [player shape-id]
  (let [playing? (and (contains? @(:shown player) shape-id)
                      (not (.-hidden ^js globals/document)))]
    (doseq [kind  [:loop :marquee]
            layer (get-layers player kind shape-id)]
      (let [animation (:animation @layer)]
        (cond
          (and playing? (nil? animation)) (if (= kind :marquee)
                                            (start-marquee layer)
                                            (start-loop layer))
          playing?                        (.play ^js animation)
          (some? animation)               (.pause ^js animation))))))

(defn- refresh-loops
  [player]
  (run! #(refresh-loop player %) (:loops player)))

(defn- watch-loop
  [player shape-id node section]
  (observe node
           (fn [entry]
             (vswap! (:shown player) (if (.-isIntersecting ^js entry) conj disj) shape-id)
             (refresh-loop player shape-id))
           ;; A layer can be drawn beside the screen to go through it
           #js {:root section
                :rootMargin "10% 100%"}))

;; --- Screen

(defn- watch
  "Start the motions of the layers that are in the screen. Returns the function
  that stops watching them."
  [player appears? loops?]
  (let [section (dom/get-element "viewer-section")
        areas   @(:areas player)
        stops   (-> []
                    (into (when appears?
                            (for [[owner-id nodes] areas
                                  tracks           (vals (group-by appear-key (get-in player [:appears owner-id])))
                                  node             nodes]
                              (watch-appear player tracks node section))))
                    (into (when loops?
                            (for [shape-id (:loops player)
                                  node     (get areas shape-id)]
                              (watch-loop player shape-id node section)))))]
    #(run! (fn [stop-watching] (stop-watching)) stops)))

(defn- use-screen
  "The boards that wait behind the current one don't watch anything. The size
  changes with the zoom."
  [player is-still is-settled size]
  (let [active? (and (seq (:appears player)) (not is-still))
        loops?  (and (seq (:loops player))
                     (or (not is-still) is-settled)
                     (not (reduced-motion?)))
        watch?  (or active? loops?)]
    ;; The board can be the same as before, and then it starts again
    (mf/with-layout-effect [player active?]
      (when active?
        (run! #(hide player %) (->> (mapcat val (:appears player))
                                    (group-by appear-key)
                                    (vals)))))

    (mf/with-effect [player watch? active? loops? size]
      (when watch?
        (let [stop-watching (volatile! (watch player active? loops?))
              on-resize     (fn []
                              (@stop-watching)
                              (vreset! stop-watching (watch player active? loops?)))
              keys          [(events/listen globals/window "resize" on-resize)
                             (events/listen globals/document "visibilitychange" #(refresh-loops player))]]
          (fn []
            (run! events/unlistenByKey keys)
            (@stop-watching)
            (vreset! (:shown player) #{})
            (refresh-loops player)))))))

;; --- Scroll

(defn- apply-range
  [progress motion]
  (let [[start end] (get motion :range ctsm/default-range)]
    (-> (/ (- progress start) (- end start)) (max 0) (min 1))))

(defn scroll-progress
  "How much of its motion corresponds to a layer. All are pixels of the screen,
  and `top` is measured from the start of the scroll."
  [{:keys [top height viewport scroll motion]}]
  (apply-range (/ (- (+ scroll viewport) top)
                  (+ viewport height))
               motion))

(defn get-content-top
  "Distance from the start of the scroll to a rect of the design. It's not
  measured in its node, because the motions can move it."
  [section viewport rect size zoom]
  (+ (- (:top (dom/get-bounding-rect viewport))
        (:top (dom/get-bounding-rect section)))
     (dom/get-scroll-pos section)
     (* zoom (- (:y rect) (:y size)))))

(defn get-pinned-scene
  "The board that contains the layer, or is it, and stays still while the scroll
  animates it. Its layers don't go through the screen in the meantime."
  [objects shape-id]
  (->> (cons shape-id (cfh/get-parent-ids objects shape-id))
       (some (fn [id]
               (let [shape       (get objects id)
                     interaction (d/seek #(= :while-scrolling (:event-type %))
                                         (:interactions shape))]
                 (when (and (:scroll-pin interaction)
                            (= :top (:scroll-start interaction))
                            (contains? objects (:destination interaction)))
                   {:board shape
                    :interaction interaction}))))))

(defn- get-meter
  "The function that says, for a scroll, the progress of the track."
  [{:keys [objects viewport]} {:keys [owner motion]} section size zoom]
  (let [height   (:height (dom/get-client-size section))
        get-top  #(get-content-top section @viewport % size zoom)]
    (if-let [{:keys [board interaction]} (get-pinned-scene objects owner)]
      (let [top (get-top (:selrect board))]
        (fn [scroll]
          (-> (ctsa/calc-scroll-progress interaction
                                         {:scroll scroll
                                          :viewport-height height
                                          :board-top top
                                          :zoom zoom})
              (:progress)
              (apply-range motion))))
      (let [rect (grc/points->rect (dm/get-in objects [owner :points]))
            top  (get-top rect)]
        (fn [scroll]
          (scroll-progress {:top top
                            :height (* zoom (:height rect))
                            :viewport height
                            :scroll scroll
                            :motion motion}))))))

(def ^:private scroll-time
  "The animations that the scroll moves need some duration."
  1000)

(defn- move-layer
  "Put the layer where it has to be for a scroll. If there is more than one
  motion, it's the last one that started."
  [layer meters scroll]
  (let [places           (mapv (fn [[track get-progress]] [track (get-progress scroll)]) meters)
        [track progress] (or (last (filter #(pos? (second %)) places))
                             (first places))]
    (when (not= track (:track @layer))
      (let [motion    (:motion track)
            center    (ctsm/origin-point (:selrect @layer) (:origin motion))
            animation (.animate ^js (:node @layer)
                                (make-keyframes (get-steps track) center center)
                                #js {:duration scroll-time
                                     :easing (ctsm/easing->css (:easing motion))
                                     :fill "both"})]
        (.pause ^js animation)
        (stop layer)
        (vswap! layer assoc :track track :animation animation :progress nil)))
    ;; The ones that are far from the screen don't change
    (when (not= progress (:progress @layer))
      (set! (.-currentTime ^js (:animation @layer)) (* progress scroll-time))
      (vswap! layer assoc :progress progress))))

(defn- prepare-scroll
  "Measure everything at once. Returns the function that moves all the layers to
  the current scroll, that doesn't read the layout again."
  [player section size zoom]
  (let [items (into []
                    (for [[shape-id layers] (:scroll @(:layers player))
                          :let              [meters (into []
                                                          (comp (filter scroll-track?)
                                                                (map #(vector % (get-meter player % section size zoom))))
                                                          (get-in player [:tracks shape-id]))]
                          layer             layers]
                      [layer meters]))]
    (fn []
      (let [scroll (dom/get-scroll-pos section)]
        (run! (fn [[layer meters]] (move-layer layer meters scroll)) items)))))

(defn- use-scroll
  "Only one listener moves all the layers of the board. The one that a navigation
  leaves behind stays as it was."
  [player is-still size zoom]
  (let [active? (and (:scroll? player) (not is-still))]
    ;; Before the browser paints, or the layers would jump to their place
    (mf/with-layout-effect [player active? size zoom]
      (when (and active? (not (reduced-motion?)))
        (let [section   (dom/get-element "viewer-section")
              move      (volatile! (prepare-scroll player section size zoom))
              pending   (volatile! nil)
              on-scroll (fn [_]
                          (when (nil? @pending)
                            (vreset! pending
                                     (js/requestAnimationFrame
                                      (fn [_]
                                        (vreset! pending nil)
                                        (@move))))))
              on-resize (fn [_]
                          (vreset! move (prepare-scroll player section size zoom))
                          (@move))
              keys      [(events/listen section "scroll" on-scroll)
                         (events/listen globals/window "resize" on-resize)]]
          (@move)
          (fn []
            (run! events/unlistenByKey keys)
            (some-> @pending js/cancelAnimationFrame)))))))

(defn use-viewport-ref
  "The ref of the svg that goes with the scroll."
  []
  (let [player (mf/use-ctx player-ctx)]
    (mf/use-fn
     (mf/deps player)
     (fn [node]
       (when (and (some? player) (some? node))
         (vreset! (:viewport player) node))))))

;; --- Events

(defn touch?
  [event]
  (= "touch" (.-pointerType ^js event)))

(defn on-enter
  [player shape-id event]
  ;; A finger enters and leaves with each touch: see `use-taps`
  (when-not (touch? event)
    (when-let [{:keys [motion]} (get-marquee player shape-id)]
      (set-marquee-rate player shape-id (-> motion :marquee :hover-speed)))
    (update-owner player shape-id {:hover? true})))

(defn on-leave
  [player shape-id event]
  (when (and (not (touch? event))
             (some? (get-marquee player shape-id)))
    (set-marquee-rate player shape-id 1))
  (update-owner player shape-id
                (cond-> {:press? false}
                  (not (touch? event))
                  (assoc :hover? false))))

(defn on-press
  [player shape-id]
  (update-owner player shape-id {:press? true}))

(defn on-release
  [player shape-id]
  (update-owner player shape-id {:press? false}))

(defn- itself?
  "The focus of the layers that are inside arrives here too."
  [event]
  (identical? (dom/get-target event) (dom/get-current-target event)))

(defn on-focus
  "The clicks give the focus too, but the browser only shows it when it comes
  from the keyboard."
  [player shape-id event]
  (when (and (itself? event)
             (.matches ^js (dom/get-target event) ":focus-visible"))
    (update-owner player shape-id {:focus? true})))

(defn on-blur
  [player shape-id event]
  (when (itself? event)
    (update-owner player shape-id {:focus? false})))

(defn get-place
  [event]
  [(.-clientX ^js event) (.-clientY ^js event)])

(defn tap?
  "Check if a finger that went down in a place and up in the other one wanted to
  touch what is there, and not to scroll."
  [[x1 y1] [x2 y2]]
  (< (js/Math.hypot (- x2 x1) (- y2 y1)) tap-distance))

(defn- get-owner-ids
  "The layers that contain the node, or are it, and move something."
  [player node]
  (loop [node node
         ids  #{}]
    (if-let [node (some-> ^js node (.closest "[data-motion-owner]"))]
      (recur (dom/get-parent node)
             (into ids
                   (filter #(= (dm/str %) (dom/get-attribute node "data-motion-owner")))
                   (keys (:targets player))))
      ids)))

(defn- use-taps
  "There is no hover with a finger: the layer that is touched stays as if the
  mouse was over it until the finger touches another place."
  [player]
  (mf/with-effect [player]
    (when (some? player)
      (let [start  (volatile! nil)
            on-down
            (fn [event]
              (let [event (dom/event->browser-event event)]
                (vreset! start (when (touch? event) (get-place event)))))

            on-up
            (fn [event]
              (let [event  (dom/event->browser-event event)
                    target (dom/get-target event)]
                (when (and (touch? event)
                           (some? @start)
                           (tap? @start (get-place event)))
                  (let [ids (when-not (some-> ^js target (.closest "[inert]"))
                              (get-owner-ids player target))]
                    (doseq [id (keys (:targets player))]
                      (update-owner player id {:hover? (contains? ids id)}))))
                (vreset! start nil)))

            keys   [(events/listen globals/document "pointerdown" on-down true)
                    (events/listen globals/document "pointerup" on-up true)
                    (events/listen globals/document "pointercancel" #(vreset! start nil) true)]]
        #(run! events/unlistenByKey keys)))))

;; --- Components

(mf/defc player-provider*
  "Give a player to the layers of a viewport. The viewports that wait behind the
  current one have to be `still`. The ones that only show where another board goes
  have to be `settled`, because nobody waits for their layers to appear."
  [{:keys [objects is-still is-settled size children]}]
  (let [memory (or (mf/use-ctx memory-ctx)
                   (mf/with-memo [] (volatile! #{})))
        player (mf/with-memo [objects memory is-settled]
                 (when (ctsm/uses-motions? objects)
                   (make-player objects memory (true? is-settled))))
        zoom   (mf/use-ctx ctx/current-zoom)]
    (use-taps player)
    (use-scroll player is-still size zoom)
    (use-screen player is-still is-settled size)

    (mf/with-effect [player is-still]
      (when (and (some? player) is-still)
        (rest-player player)))

    [:& (mf/provider player-ctx) {:value player}
     children]))

(defn- get-rest-style
  "The first frame has to be already in its place."
  [values center]
  (when (not= ctsm/neutral-values values)
    #js {:transform (ctsm/values->transform values center)
         :opacity (:opacity values)}))

(mf/defc mover*
  "The node that one kind of motions moves."
  {::mf/private true}
  [{:keys [kind shape tracks children]}]
  (let [player   (mf/use-ctx player-ctx)
        node-ref (mf/use-ref nil)
        shape-id (dm/get-prop shape :id)
        selrect  (dm/get-prop shape :selrect)
        origin   (-> tracks first :motion :origin)

        center
        (mf/with-memo [selrect origin]
          (ctsm/origin-point selrect origin))]

    (mf/with-layout-effect [player kind shape-id selrect center]
      (add-layer player kind shape-id (first tracks) (mf/ref-val node-ref) selrect center))

    [:g {:ref node-ref
         :data-motion (d/name kind)
         :style (get-rest-style (get-values player kind shape-id) center)}
     children]))

(mf/defc hit-area*
  "The place where the pointer has to be to start a motion, or that has to be in
  the screen. It doesn't move with the layers, or they would escape from the
  pointer and come back forever."
  [{:keys [shape transform]}]
  (let [player   (mf/use-ctx player-ctx)
        node-ref (mf/use-ref nil)
        shape-id (:id shape)
        copy?    (mf/use-ctx copy-ctx)
        scroll   (filter scroll-track? (get-in player [:tracks shape-id]))
        {:keys [x y width height]} (:selrect shape)

        area
        (mf/html
         [:rect {:ref node-ref
                 :data-motion "area"
                 :x x
                 :y y
                 ;; The browsers don't draw a rect without size, and the lines are so
                 :width (max 1 width)
                 :height (max 1 height)
                 :fill "none"
                 :pointer-events (if (or (owner? player shape-id)
                                         (some? (get-marquee player shape-id)))
                                   "all"
                                   "none")
                 :transform transform}])]

    (mf/with-layout-effect [player shape-id copy?]
      (when (and (watched? player shape-id) (not copy?))
        (add-area player shape-id (mf/ref-val node-ref))))

    ;; The scroll doesn't depend on the pointer, so the area can go with it
    (if (seq scroll)
      [:> mover* {:kind :scroll :shape shape :tracks scroll} area]
      area)))

(mf/defc marquee*
  "The layers of a board going around. The copies are drawn once and only one
  node moves, that comes back when the next copy is in the place of the first."
  [{:keys [shape track childs component]}]
  (let [player    (mf/use-ctx player-ctx)
        node-ref  (mf/use-ref nil)
        shape-id  (dm/get-prop shape :id)
        selrect   (dm/get-prop shape :selrect)
        marquee   (-> track :motion :marquee)
        still?    (reduced-motion?)

        {:keys [distance copies]}
        (mf/with-memo [marquee selrect childs]
          (when-let [content (->> (remove :hidden childs)
                                  (keep (comp grc/points->rect :points))
                                  (seq)
                                  (grc/join-rects))]
            (ctsm/marquee-layout marquee selrect content)))]

    (mf/with-layout-effect [player shape-id track selrect distance]
      (when (some? distance)
        (let [remove-layer (add-layer player :marquee shape-id track (mf/ref-val node-ref) selrect nil)]
          (doseq [layer (get-layers player :marquee shape-id)]
            (vswap! layer assoc :distance distance))
          (refresh-loop player shape-id)
          remove-layer)))

    [:g {:ref node-ref :data-motion "marquee"}
     (for [offset (if still? [0] copies)]
       (let [copy? (not (zero? offset))]
         [:& (mf/provider copy-ctx) {:key (dm/str offset) :value copy?}
          [:g {:class "frame-children"
               :aria-hidden (when copy? true)
               :transform (when copy?
                            (if (contains? #{:left :right} (:direction marquee))
                              (dm/str "translate(" offset ", 0)")
                              (dm/str "translate(0, " offset ")")))}
           (for [child childs]
             [:& component {:key (dm/str (:id child)) :shape child}])]]))]))

(def ^:private look-style
  #js {:opacity 0
       :mixBlendMode "plus-lighter"
       :pointerEvents "none"})

(defn- without-childs
  [props shape]
  (cond-> (-> (obj/clone props)
              (obj/set! "shape" shape))
    (cfh/frame-shape? shape)
    (obj/set! "childs" [])))

(mf/defc look-shape*
  "The layer with the look of a motion. The container outside already has its
  opacity and blend mode."
  {::mf/private true}
  [{:keys [track component params]}]
  (let [shape    (unchecked-get params "shape")
        ;; Two nodes can't have the same id
        look-id  (mf/with-memo [] (uuid/next))
        shape    (mf/with-memo [shape track look-id]
                   (cond-> (-> (ctsm/apply-look shape (get-look track))
                               (assoc :id look-id)
                               (dissoc :blend-mode))
                     (not (cfh/frame-shape? shape))
                     (assoc :opacity 1)))]
    [:g {:data-look (look-key track)
         :aria-hidden true
         :style look-style}
     [:> shape-container {:shape shape}
      [:> component (without-childs params shape)]]]))

(mf/defc looks*
  "A layer that can have more than one look. The ones of a board are only its
  background: its layers are drawn once, over all of them."
  {::mf/private true}
  [{:keys [tracks component params]}]
  (let [shape  (unchecked-get params "shape")
        board? (cfh/frame-shape? shape)]
    [:*
     [:g {:data-motion "looks" :style #js {:isolation "isolate"}}
      [:g {:data-look "drawn"}
       [:> component (without-childs params shape)]]
      (for [track tracks]
        [:> look-shape* {:key (look-key track)
                         :track track
                         :component component
                         :params params}])]
     (when board?
       [:> component (-> (obj/clone params)
                         (obj/set! "shape" (assoc shape :fills [] :strokes [] :shadow [])))])]))

(mf/defc moved-shape
  "Draw a layer inside the nodes that move it. The node of the layer itself has
  other owners: smart animate, the scroll scenes and the fixed layers.

  It receives the same props as the component of the layer, because some wrappers
  change them."
  {::mf/wrap-props false}
  [props]
  (let [shape     (unchecked-get props "shape")
        component (unchecked-get props "component")
        player    (mf/use-ctx player-ctx)
        tracks    (get-in player [:tracks (dm/get-prop shape :id)])
        state     (filter state-track? tracks)
        appear    (filter appear-track? tracks)
        scroll    (filter scroll-track? tracks)

        looks     (when-not (or (cfh/group-shape? shape)
                                (cfh/svg-raw-shape? shape))
                    (filter get-look state))
        params    (-> (obj/clone props)
                      (obj/unset! "component"))

        content
        (mf/html
         (if (seq looks)
           [:> looks* {:tracks looks
                       :component component
                       :params params}]
           [:> component params]))

        ;; Each loop has its own node, to float and spin at the same time
        content
        (reduce (fn [content track]
                  (mf/html [:> mover* {:kind :loop :shape shape :tracks [track]} content]))
                content
                (sort-loops tracks))

        content
        (if (seq state)
          (mf/html [:> mover* {:kind :state :shape shape :tracks state} content])
          content)

        content
        (if (seq appear)
          (mf/html [:> mover* {:kind :appear :shape shape :tracks appear} content])
          content)]

    (if (seq scroll)
      [:> mover* {:kind :scroll :shape shape :tracks scroll} content]
      content)))
