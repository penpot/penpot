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
   [app.common.types.shape.motion :as ctsm]
   [app.common.uuid :as uuid]
   [app.main.ui.shapes.shape :refer [shape-container]]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.object :as obj]
   [goog.events :as events]
   [rumext.v2 :as mf]))

(def player-ctx (mf/create-context nil))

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

(defn get-rest-values
  "The values of a layer when nothing moves it. A motion can start in a place
  that is not the one where the layer was drawn."
  [tracks]
  (or (->> (filter state-track? tracks)
           (map #(dissoc (first (get-steps %)) :at))
           (d/seek #(not= ctsm/neutral-values %)))
      ctsm/neutral-values))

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
    (vswap! layer dissoc :animation)))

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
                                     :easing (d/name easing)
                                     :fill "both"})]
        ;; The new one is already over the old one, so there is no empty frame
        (stop layer)
        (set! (.-onfinish ^js animation) #(finish layer))
        (vswap! layer assoc :animation animation)))))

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
  its movement."
  [layer track {:keys [duration delay easing]}]
  (let [current    (if (some-> track get-look) (look-key track) "drawn")
        transition (if (reduced-motion?)
                     "none"
                     (dm/str "opacity " duration "ms " (d/name easing) " " delay "ms"))]
    (doseq [node (array-seq (.querySelectorAll ^js (:node @layer)
                                               ":scope > [data-motion=looks] > [data-look]"))]
      (dom/set-style! node "transition" transition)
      (dom/set-style! node "opacity" (if (= current (dom/get-attribute node "data-look")) "1" "0")))))

;; --- Player

(defn make-player
  [objects]
  (let [tracks (index-motions objects)]
    {:tracks  tracks
     ;; The layers moved by each one
     :targets (reduce-kv (fn [result id tracks]
                           (reduce #(update %1 (:owner %2) (fnil conj #{}) id)
                                   result
                                   (filter state-track? tracks)))
                         {}
                         tracks)
     ;; What the user is doing with each one
     :owners  (volatile! {})
     :order   (volatile! 0)
     ;; The nodes of each moved layer. They can be two, because the fixed layers
     ;; are in another svg
     :layers  (volatile! {})}))

(defn owner?
  "Check if the layer moves something when the user is over it or presses it."
  [player shape-id]
  (contains? (:targets player) shape-id))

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
                layer     (get @(:layers player) target-id)]
          (refresh-layer player target-id layer))))))

(defn- rest-player
  "Leave all the layers as when nothing moves them, without any transition."
  [player]
  (vreset! (:owners player) {})
  (doseq [[shape-id layers] @(:layers player)
          layer             layers]
    (let [values (get-rest-values (get-in player [:tracks shape-id]))]
      (stop layer)
      (vswap! layer #(-> % (dissoc :track) (assoc :values values)))
      (show-look layer nil {:duration 0 :delay 0 :easing :linear})
      (apply-values (:node @layer) values (:center @layer)))))

(defn- add-layer
  "Register the node of a layer. Returns the function that removes it."
  [player shape-id node selrect center]
  (let [layer (volatile! {:node node
                          :selrect selrect
                          :center center
                          :values (get-rest-values (get-in player [:tracks shape-id]))})]
    (vswap! (:layers player) update shape-id (fnil conj #{}) layer)
    (refresh-layer player shape-id layer)
    (fn []
      (stop layer)
      (vswap! (:layers player) update shape-id disj layer))))

;; --- Events

(defn touch?
  [event]
  (= "touch" (.-pointerType ^js event)))

(defn on-enter
  [player shape-id event]
  ;; A finger enters and leaves with each touch: see `use-taps`
  (when-not (touch? event)
    (update-owner player shape-id {:hover? true})))

(defn on-leave
  [player shape-id event]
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
  current one have to be `still`."
  [{:keys [objects is-still children]}]
  (let [player (mf/with-memo [objects]
                 (when (ctsm/uses-motions? objects)
                   (make-player objects)))]
    (use-taps player)

    (mf/with-effect [player is-still]
      (when (and (some? player) is-still)
        (rest-player player)))

    [:& (mf/provider player-ctx) {:value player}
     children]))

(mf/defc hit-area*
  "The place where the pointer has to be to start a motion. It doesn't move with
  the layers, or they would escape from the pointer and come back forever."
  [{:keys [shape transform]}]
  (let [{:keys [x y width height]} (:selrect shape)]
    [:rect {:data-motion "area"
            :x x
            :y y
            :width width
            :height height
            :fill "none"
            :pointer-events "all"
            :transform transform}]))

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

(defn- get-rest-style
  "The first frame has to be already in its place."
  [values center]
  (when (not= ctsm/neutral-values values)
    #js {:transform (ctsm/values->transform values center)
         :opacity (:opacity values)}))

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
        node-ref  (mf/use-ref nil)
        shape-id  (dm/get-prop shape :id)
        selrect   (dm/get-prop shape :selrect)
        tracks    (get-in player [:tracks shape-id])
        state     (filter state-track? tracks)
        origin    (-> state first :motion :origin)

        center
        (mf/with-memo [selrect origin]
          (ctsm/origin-point selrect origin))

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
           [:> component params]))]

    (mf/with-layout-effect [player shape-id selrect center]
      (when-let [node (mf/ref-val node-ref)]
        (add-layer player shape-id node selrect center)))

    (if (seq state)
      [:g {:ref node-ref
           :data-motion "state"
           :style (get-rest-style (get-rest-values tracks) center)}
       content]
      content)))
