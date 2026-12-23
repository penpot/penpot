;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.viewer.smart-animate
  "Play the smart animate transition between two boards of the viewer.

  Both boards are in the DOM while the transition lasts, the destination over
  the origin. Every layer with a pair goes from its place in the origin to its
  place in the destination, in both boards at once, so they look like one."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.types.shape.smart-animate :as ctsa]
   [app.main.ui.viewer.viewport-common :as vpc]
   [app.util.dom :as dom]))

(def ^:private steps
  "The rotations need intermediate keyframes; 24 look continuous."
  (mapv #(/ % 24) (range 25)))

(defn- get-opacity
  [shape]
  (d/nilv (:opacity shape) 1))

(defn- still?
  [matrices]
  (every? #(gmt/m-equal % (gmt/matrix) 0.0001) matrices))

(defn- constant-opacity?
  [values shape]
  (every? #(= % (get-opacity shape)) values))

(defn- make-layer
  "The animation of one layer, or nil if it doesn't change. The opacity replaces
  the one of the shape while it plays."
  [side shape matrices opacity]
  (let [matrices (when-not (still? matrices) matrices)
        opacity  (when-not (constant-opacity? opacity shape) opacity)]
    (when (or matrices opacity)
      (d/without-nils
       {:side side
        :id (:id shape)
        :type (:type shape)
        :matrices matrices
        :opacity opacity}))))

(defn- make-pair
  [orig dest same? {orig-matrices :orig dest-matrices :dest}]
  (let [orig-opacity (get-opacity orig)
        dest-opacity (get-opacity dest)
        between      [orig-opacity dest-opacity]]
    (cond
      ;; The boards and groups show their children from both sides, only the
      ;; background of the board has to be chosen.
      (ctsa/container? dest)
      (cond-> [(make-layer :orig orig orig-matrices between)
               (make-layer :dest dest dest-matrices between)]
        (cfh/frame-shape? dest)
        (into (if same?
                [{:side :dest :id (:id dest) :background [0 0]}]
                [{:side :orig :id (:id orig) :background [1 1 1 0]}
                 {:side :dest :id (:id dest) :background [0 1]}])))

      same?
      [(make-layer :orig orig orig-matrices [0 0])
       (make-layer :dest dest dest-matrices between)]

      ;; Two different texts, one over the other, cannot be read
      (cfh/text-shape? dest)
      [(make-layer :orig orig orig-matrices [orig-opacity 0])
       (make-layer :dest dest dest-matrices [0 dest-opacity])]

      ;; The origin stays below until the destination covers it, otherwise the
      ;; background would be seen through both.
      :else
      [(make-layer :orig orig orig-matrices [orig-opacity orig-opacity orig-opacity 0])
       (make-layer :dest dest dest-matrices [0 dest-opacity])])))

(defn calc-layers
  "Calculate what every layer has to do to go from the board `orig-frame` to the
  board `dest-frame`. The sizes are those of their viewports and `offset` is the
  position of the origin viewport seen from the destination one."
  [{:keys [objects orig-frame dest-frame orig-size dest-size offset]}]
  (let [no-delta     (gpt/point 0 0)
        orig-objects (vpc/prepare-objects orig-frame orig-size no-delta objects)
        dest-objects (vpc/prepare-objects dest-frame dest-size no-delta objects)
        match        (ctsa/match-shapes objects (:id orig-frame) (:id dest-frame))
        frames       (ctsa/calc-frames (assoc match
                                              :orig-objects orig-objects
                                              :dest-objects dest-objects
                                              :offset offset)
                                       steps)]
    (into []
          (comp cat (remove nil?))
          [(mapcat (fn [{:keys [orig dest]} matrices]
                     (let [orig (get objects orig)
                           dest (get objects dest)]
                       (make-pair orig dest (ctsa/same-appearance? orig dest) matrices)))
                   (:pairs match)
                   (:pairs frames))
           (map (fn [{:keys [id]} matrices]
                  (let [shape (get objects id)]
                    (make-layer :orig shape matrices [(get-opacity shape) 0])))
                (:leaving match)
                (:leaving frames))
           (map (fn [{:keys [id]} matrices]
                  (let [shape (get objects id)]
                    (make-layer :dest shape matrices [0 (get-opacity shape)])))
                (:entering match)
                (:entering frames))])))

;; --- PLAY

(defn get-layer-nodes
  "The same layer can be twice: once in the svg of the fixed layers and once in
  the svg of the rest."
  [viewport id]
  (dom/query-all viewport (dm/str "[id='shape-" id "']")))

(defn- get-background-nodes
  "The nodes of the board itself, not those of its children."
  [node]
  (->> (dom/query-all node ".fills, .strokes")
       (filter #(identical? node (.closest ^js % "[id^='shape-']")))))

(defn- get-opacity-node
  "The boards have the opacity in a node inside the one of the layer."
  [node type]
  (or (when (= :frame type)
        (dom/query node ".frame-container-wrapper"))
      node))

(defn- animate-node
  [node keyframes options]
  (.animate ^js node keyframes options))

(defn- animate-layer
  [viewport {:keys [id type matrices opacity background]} options]
  (into []
        (mapcat
         (fn [node]
           (cond-> []
             (some? matrices)
             (conj (animate-node node #js {:transform (into-array (map str matrices))} options))

             (some? opacity)
             (conj (animate-node (get-opacity-node node type)
                                 #js {:opacity (into-array opacity)}
                                 options))

             (some? background)
             (into (map #(animate-node % #js {:opacity (into-array background)} options))
                   (get-background-nodes node)))))
        (get-layer-nodes viewport id)))

(defn- calc-offset
  "Where the origin viewport is seen from the destination one, without zoom. The
  viewports are centered, unless `top?`."
  [orig-size dest-size top?]
  (gpt/point (/ (- (:base-width dest-size) (:base-width orig-size)) 2)
             (if top?
               0
               (/ (- (:base-height dest-size) (:base-height orig-size)) 2))))

(defn unclip
  "Let the layers go out of their board while they move."
  [viewport]
  (dom/set-style! viewport "clip-path" "none")
  (doseq [svg (dom/query-all viewport ":scope > svg")]
    (dom/set-style! svg "overflow" "visible")))

(defn- restore-clip
  [viewport]
  (dom/set-style! viewport "clip-path" "")
  (doseq [svg (dom/query-all viewport ":scope > svg")]
    (dom/set-style! svg "overflow" "")))

(defn make-transition
  "Create the animations of all the layers. Returns them with a function that
  cancels them."
  [{:keys [animation orig-viewport dest-viewport] :as params}]
  (let [make-options
        (fn [fill]
          #js {:duration (:duration animation)
               :easing (name (:easing animation))
               :fill fill})

        ;; The origin has to stay hidden until it's removed, while the
        ;; destination has to be itself again as soon as it arrives.
        orig-options (make-options "both")
        dest-options (make-options "none")

        animations
        (into []
              (mapcat (fn [{:keys [side] :as layer}]
                        (if (= :orig side)
                          (animate-layer orig-viewport layer orig-options)
                          (animate-layer dest-viewport layer dest-options))))
              (calc-layers params))]

    {:animations animations
     :cancel (fn [] (run! #(.cancel ^js %) animations))}))

(defn- get-progress
  "How much of the way is done, from 0 to 1, or nil if it's not playing. It's
  not the time: the easing is applied."
  [animation]
  (.-progress ^js (.getComputedTiming ^js (.-effect ^js animation))))

(defn- find-time
  "The time when the animation has the given progress. All the easings grow, so
  it can be found by halves."
  [animation duration progress]
  (loop [start 0 end duration times 20]
    (let [middle (/ (+ start end) 2)]
      (if (zero? times)
        middle
        (do
          (set! (.-currentTime ^js animation) middle)
          (if (< (get-progress animation) progress)
            (recur middle end (dec times))
            (recur start middle (dec times))))))))

(defn animate-boards
  "Play the transition and call `on-finish` when it ends. It can start with a
  part already done, the `progress`. Returns a function that stops it, leaves
  the viewports as they were and returns the progress it had, if any."
  [{:keys [animation orig-viewport dest-viewport orig-frame dest-frame
           orig-size dest-size wrapper-size visible-height progress]
    :as params}
   on-finish]
  (let [;; A page longer than the window is seen from its top
        top?       (> (:height wrapper-size) visible-height)
        offset     (calc-offset orig-size dest-size top?)
        viewports  [orig-viewport dest-viewport]

        _          (doseq [viewport viewports]
                     (unclip viewport)
                     (when top?
                       (dom/set-style! viewport "align-self" "start")))

        transition (when (not= (:id orig-frame) (:id dest-frame))
                     (make-transition (assoc params :offset offset)))

        ;; An animation without effect marks the end, also when no layer moves
        duration   (:duration animation)
        clock      (animate-node dest-viewport #js [] #js {:duration duration
                                                           :easing (name (:easing animation))})]

    (when (some? progress)
      (let [time (find-time clock duration progress)]
        (doseq [animation (cons clock (:animations transition))]
          (set! (.-currentTime ^js animation) time))))

    (set! (.-onfinish ^js clock) on-finish)

    (fn []
      (let [progress (get-progress clock)]
        (.cancel ^js clock)
        (when (some? transition)
          ((:cancel transition)))
        (doseq [viewport viewports]
          (restore-clip viewport)
          (dom/set-style! viewport "align-self" ""))
        progress))))
