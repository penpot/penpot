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
   [app.common.geom.rect :as grc]
   [app.common.types.shape.smart-animate :as ctsa]
   [app.util.dom :as dom]
   [app.util.object :as obj]))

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

(defn- get-paint-order
  "The ids of the layers inside a board, from the bottom to the top."
  [objects id]
  (into []
        (mapcat #(cons % (get-paint-order objects %)))
        (:shapes (get objects id))))

(defn- overlaps?
  [shape other]
  (grc/overlaps-rects? (grc/points->rect (:points shape))
                       (grc/points->rect (:points other))))

(defn- find-over
  "The layers of `ids` that are over the layer in its board, and touch it."
  [objects order ids id]
  (let [shape (get objects id)]
    (->> (rseq order)
         (take-while #(not= % id))
         (filter #(contains? ids %))
         (filter #(overlaps? shape (get objects %))))))

(defn- find-under
  [objects order ids id]
  (find-over objects (into [] (rseq order)) ids id))

(defn- calc-below
  "All the origin viewport is below the destination one. When a layer looks the
  same in both, it's shown in the destination, unless it would cover something
  that was over it and goes away. Returns the ids of the origin layers that
  have to be shown in the origin instead."
  [objects orig-frame dest-frame {:keys [pairs leaving entering]}]
  (let [visible?   (fn [id] (not (zero? (get-opacity (get objects id)))))
        same?      (fn [{:keys [orig dest]}]
                     (ctsa/same-appearance? (get objects orig) (get objects dest)))
        orig-order (get-paint-order objects (:id orig-frame))
        dest-order (get-paint-order objects (:id dest-frame))
        changing   (into []
                         (comp (remove #(= (:id orig-frame) (:orig %)))
                               (remove same?))
                         pairs)
        ;; The box of a path says little about where it's drawn, so it's not
        ;; a reason to leave a layer over one that goes away
        path?      (fn [id] (let [shape (get objects id)]
                              (or (cfh/path-shape? shape) (cfh/bool-shape? shape))))
        goes       (into #{} (filter visible?) (concat (map :id leaving) (map :orig changing)))
        comes      (into #{}
                         (comp (filter visible?) (remove path?))
                         (concat (map :id entering) (map :dest changing)))
        candidates (into {}
                         (comp (remove #(and (not (:whole %))
                                             (ctsa/container? (get objects (:dest %)))))
                               (filter same?)
                               (map (juxt :orig :dest)))
                         pairs)]
    (if (empty? goes)
      #{}
      (reduce (fn [result id]
                (if-let [dest (get candidates id)]
                  (cond-> result
                    (and (seq (find-over objects orig-order (into goes result) id))
                         (empty? (find-under objects dest-order comes dest)))
                    (conj id))
                  result))
              #{}
              (rseq orig-order)))))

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
  [orig dest {:keys [same? below? whole?]} {orig-matrices :orig dest-matrices :dest}]
  (let [orig-opacity (get-opacity orig)
        dest-opacity (get-opacity dest)
        between      [orig-opacity dest-opacity]]
    (cond
      ;; The boards and groups show their children from both sides, only the
      ;; background of the board has to be chosen.
      (and (ctsa/container? dest) (not whole?))
      (cond-> [(make-layer :orig orig orig-matrices between)
               (make-layer :dest dest dest-matrices between)]
        (cfh/frame-shape? dest)
        (into (if same?
                [{:side :dest :id (:id dest) :background [0 0]}]
                [{:side :orig :id (:id orig) :background [1 1 1 0]}
                 {:side :dest :id (:id dest) :background [0 1]}])))

      ;; The origin goes away at the very end, when the destination is itself again
      (and same? below?)
      [(some-> (make-layer :orig orig orig-matrices [orig-opacity dest-opacity 0])
               (assoc :offset [0 1 1]))
       (make-layer :dest dest dest-matrices [0 0])]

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

(defn- move-to-viewport
  "Put the box of the layers in the coordinates of the viewport. It's the only
  thing that the frames need, and moving the entire shapes is much slower."
  [objects size ids]
  (into {}
        (map (fn [id]
               (let [shape (get objects id)]
                 [id (update shape :selrect
                             (fn [{:keys [x y width height]}]
                               {:x (- x (:x size))
                                :y (- y (:y size))
                                :width width
                                :height height}))])))
        ids))

(defn calc-layers
  "Calculate what every layer has to do to go from the board `orig-frame` to the
  board `dest-frame`. The sizes are those of their viewports and `offset` is the
  position of the origin viewport seen from the destination one."
  [{:keys [objects orig-frame dest-frame orig-size dest-size offset]}]
  (let [match        (->> (ctsa/match-shapes objects (:id orig-frame) (:id dest-frame))
                          (ctsa/collapse-pairs objects))
        orig-ids     (map :id (:leaving match))
        dest-ids     (map :id (:entering match))
        orig-objects (move-to-viewport objects orig-size (into orig-ids (map :orig (:pairs match))))
        dest-objects (move-to-viewport objects dest-size (into dest-ids (map :dest (:pairs match))))
        below        (calc-below objects orig-frame dest-frame match)
        frames       (ctsa/calc-frames (assoc match
                                              :orig-objects orig-objects
                                              :dest-objects dest-objects
                                              :offset offset)
                                       steps)]
    (into []
          (comp cat (remove nil?))
          [(mapcat (fn [{:keys [orig dest whole]} matrices]
                     (let [orig (get objects orig)
                           dest (get objects dest)]
                       (make-pair orig dest
                                  {:same? (ctsa/same-appearance? orig dest)
                                   :below? (contains? below (:id orig))
                                   :whole? whole}
                                  matrices)))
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

(defn- index-layer-nodes
  "All the nodes of the layers of a viewport by the id of their node. Searching
  them one by one goes through all the page each time."
  [viewport]
  (when (some? viewport)
    (group-by #(.-id ^js %) (dom/query-all viewport "[id^='shape-']"))))

(defn- animate-layer
  [nodes {:keys [id type matrices opacity offset background]} options]
  (into []
        (mapcat
         (fn [node]
           (cond-> []
             (some? matrices)
             (conj (animate-node node #js {:transform (into-array (map str matrices))} options))

             (some? opacity)
             (conj (animate-node (get-opacity-node node type)
                                 (cond-> #js {:opacity (into-array opacity)}
                                   (some? offset)
                                   (obj/set! "offset" (into-array offset)))
                                 options))

             (some? background)
             (into (map #(animate-node % #js {:opacity (into-array background)} options))
                   (get-background-nodes node)))))
        (get nodes (dm/str "shape-" id))))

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

        orig-nodes (index-layer-nodes orig-viewport)
        dest-nodes (index-layer-nodes dest-viewport)

        animations
        (into []
              (mapcat (fn [{:keys [side] :as layer}]
                        (if (= :orig side)
                          (animate-layer orig-nodes layer orig-options)
                          (animate-layer dest-nodes layer dest-options))))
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
  part already done, the `progress`. The origin stays where it was seen before
  the navigation moved the scroll, `scroll-diff` pixels away. Returns a function
  that stops it, leaves the viewports as they were and returns the progress it
  had, if any."
  [{:keys [animation orig-viewport dest-viewport orig-frame dest-frame
           orig-size dest-size wrapper-size visible-height progress
           scroll-diff zoom]
    :as params}
   on-finish]
  (let [;; A page longer than the window is seen from its top
        top?       (> (:height wrapper-size) visible-height)
        scroll-diff (d/nilv scroll-diff 0)
        offset     (-> (calc-offset orig-size dest-size top?)
                       (update :y - (/ scroll-diff (d/nilv zoom 1))))
        viewports  (remove nil? [orig-viewport dest-viewport])

        _          (doseq [viewport viewports]
                     (unclip viewport)
                     (when top?
                       (dom/set-style! viewport "align-self" "start")))

        _          (when (and (some? orig-viewport) (not (zero? scroll-diff)))
                     (dom/set-style! orig-viewport "translate" (dm/str "0 " (- scroll-diff) "px")))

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
          (dom/set-style! viewport "align-self" "")
          (dom/set-style! viewport "translate" ""))
        progress))))
