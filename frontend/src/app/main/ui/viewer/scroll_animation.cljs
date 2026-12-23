;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.viewer.scroll-animation
  "Animate a board of the viewer towards another one while the user scrolls.

  The destination board is placed over the origin one, and the same transition
  of smart animate goes back and forth with the scroll instead of the clock."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.types.shape.smart-animate :as ctsa]
   [app.main.ui.viewer.interactions :as interactions]
   [app.main.ui.viewer.quiet :as quiet]
   [app.main.ui.viewer.smart-animate :as smart-animate]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [goog.events :as events]
   [rumext.v2 :as mf]))

(def ^:private quiet-time
  "Milliseconds without scroll or mouse movements to prepare the next scene."
  200)

(defn get-scenes
  "The boards inside `frame`, or itself, that animate while scrolling. A board
  plays only its first scroll interaction."
  [objects frame]
  (into []
        (keep (fn [id]
                (let [shape       (get objects id)
                      interaction (d/seek #(= :while-scrolling (:event-type %))
                                          (:interactions shape))
                      destination (get objects (:destination interaction))]
                  (when (and (some? destination) (not (:hidden shape)))
                    {:orig-frame shape
                     :dest-frame destination
                     :interaction interaction}))))
        (cfh/get-children-ids-with-self objects (:id frame))))

(defn calc-position
  "The place, without zoom, where the viewport of the destination has to be so
  that the corners of both boards coincide. The viewports are bigger than their
  board when it has shadows or strokes."
  [{:keys [orig-frame dest-frame]} size dest-size]
  (let [orig-rect (:selrect orig-frame)
        dest-rect (:selrect dest-frame)]
    (gpt/point (- (- (:x orig-rect) (:x size))
                  (- (:x dest-rect) (:x dest-size)))
               (- (- (:y orig-rect) (:y size))
                  (- (:y dest-rect) (:y dest-size))))))

(defn- reduced-motion?
  []
  (.-matches ^js (.matchMedia globals/window "(prefers-reduced-motion: reduce)")))

(defn- apply-translate
  [node offset]
  (dom/set-style! node "translate" (if (zero? offset) "" (dm/str "0 " offset "px"))))

(defn- get-board-top
  "Distance from the start of the scroll to the top of the board. It's not
  measured in the node of the board, that also has its clickable area."
  [section viewport board size zoom]
  (+ (- (:top (dom/get-bounding-rect viewport))
        (:top (dom/get-bounding-rect section)))
     (dom/get-scroll-pos section)
     (* zoom (- (:y (:selrect board)) (:y size)))))

(defn- get-position
  "The progress of a scene for the current scroll, and what it has to go down."
  [{:keys [interaction]} section board-top zoom]
  (ctsa/calc-scroll-progress interaction
                             {:scroll (dom/get-scroll-pos section)
                              :viewport-height (:height (dom/get-client-size section))
                              :board-top board-top
                              :zoom zoom}))

(defn- started?
  "True when the scene has to be shown right now. Before it starts it looks like
  the board that is below, so there is no hurry to prepare it."
  [{:keys [orig-frame] :as scene} {:keys [section viewport size zoom]}]
  (let [board-top  (get-board-top section viewport orig-frame size zoom)
        height     (* zoom (:height (:selrect orig-frame)))
        {:keys [progress pin-offset]} (get-position scene section board-top zoom)
        bottom     (+ board-top height (* zoom pin-offset))]
    (and (pos? progress)
         (> bottom (dom/get-scroll-pos section)))))

(defn- play-scene
  "Prepare the transition and return the function that moves it to the current
  scroll and the one that removes it."
  [{:keys [section viewport container objects scene size dest-size position zoom]}]
  (let [{:keys [orig-frame dest-frame interaction]} scene

        nodes      (into [] (smart-animate/get-layer-nodes viewport (:id orig-frame)))
        transition (smart-animate/make-transition
                    {:animation (:animation interaction)
                     :objects objects
                     :orig-frame orig-frame
                     :dest-frame dest-frame
                     :orig-viewport viewport
                     :dest-viewport container
                     :orig-size size
                     :dest-size dest-size
                     :offset (gpt/negate position)})
        duration   (-> interaction :animation :duration)
        board-top  (get-board-top section viewport orig-frame size zoom)
        reduced?   (reduced-motion?)]

    (smart-animate/unclip container)
    (run! #(.pause ^js %) (:animations transition))

    {:move
     (fn []
       (let [{:keys [progress pin-offset]}
             (get-position scene section board-top zoom)
             progress   (if reduced? (if (< progress 0.5) 0 1) progress)
             pin-offset (if reduced? 0 pin-offset)]

         (run! #(set! (.-currentTime ^js %) (* progress duration))
               (:animations transition))

         ;; The nodes of the svg use its units and the container those of the screen
         (run! #(apply-translate % pin-offset) nodes)
         (apply-translate container (* pin-offset zoom))

         ;; Until it arrives, the interactions are those of the origin
         (if (< progress 1)
           (dom/set-attribute! container "inert" "")
           (dom/remove-attribute! container "inert"))))

     :clean
     (fn []
       (run! #(apply-translate % 0) nodes)
       ((:cancel transition)))}))

(mf/defc scroll-scene*
  {::mf/private true}
  [{:keys [scene page frame size zoom section-ref viewport-ref interactions-mode calculate-size]}]
  (let [container-ref (mf/use-ref nil)
        dest-frame    (:dest-frame scene)
        objects       (:objects page)

        dest-size
        (mf/with-memo [objects dest-frame zoom]
          (calculate-size objects dest-frame zoom))

        position
        (mf/with-memo [scene size dest-size]
          (calc-position scene size dest-size))]

    ;; It cannot be a layout effect: the ref of the section belongs to a parent
    ;; and it's not ready until all the layout effects of its children run.
    (mf/with-effect [scene objects size dest-size position zoom]
      (let [section   (mf/ref-val section-ref)
            {:keys [move clean]}
            (play-scene {:section section
                         :viewport (mf/ref-val viewport-ref)
                         :container (mf/ref-val container-ref)
                         :objects objects
                         :scene scene
                         :size size
                         :dest-size dest-size
                         :position position
                         :zoom zoom})
            pending   (volatile! nil)
            on-scroll (fn [_]
                        (when (nil? @pending)
                          (vreset! pending
                                   (js/requestAnimationFrame
                                    (fn [_]
                                      (vreset! pending nil)
                                      (move))))))
            keys      [(events/listen section "scroll" on-scroll)
                       (events/listen globals/window "resize" on-scroll)]]
        (move)
        (dom/set-style! (mf/ref-val container-ref) "visibility" "visible")
        (fn []
          (run! events/unlistenByKey keys)
          (some-> @pending js/cancelAnimationFrame)
          (clean))))

    [:div {:ref container-ref
           :data-testid "scroll-scene"
           ;; Hidden until the layers are in their place
           :style {:visibility "hidden"
                   :position "absolute"
                   :z-index 2
                   :left (* (:x position) zoom)
                   :top (* (:y position) zoom)
                   :width (:width dest-size)
                   :height (:height dest-size)}}
     [:> interactions/viewport*
      {:frame dest-frame
       :base-frame frame
       :frame-offset position
       :size dest-size
       :page page
       :is-secondary true
       :interactions-mode interactions-mode}]]))

(mf/defc scroll-scenes*
  "All the boards of `frame` that animate with the scroll."
  [{:keys [page frame size zoom section-ref viewport-ref] :as props}]
  (let [objects  (:objects page)
        scenes   (mf/with-memo [objects frame]
                   (get-scenes objects frame))
        get-id   (comp :id :orig-frame)

        ;; Each scene adds another board to the page: prepare those that can be
        ;; seen, and the others one by one when the user is not doing anything
        ready*   (mf/use-state #{})
        ready    (deref ready*)
        waiting  (mf/with-memo [scenes ready]
                   (into [] (remove #(contains? ready (get-id %))) scenes))]

    (mf/with-effect [waiting size zoom]
      (when (seq waiting)
        (let [section   (mf/ref-val section-ref)
              context   {:section section
                         :viewport (mf/ref-val viewport-ref)
                         :size size
                         :zoom zoom}
              add       (fn [scenes]
                          (when (seq scenes)
                            (swap! ready* into (map get-id) scenes)))
              on-scroll (fn [_]
                          (add (filter #(started? % context) waiting)))
              key       (events/listen section "scroll" on-scroll)
              cancel    (quiet/on-quiet section quiet-time #(add (take 1 waiting)))]
          (on-scroll nil)
          (fn []
            (events/unlistenByKey key)
            (cancel)))))

    (for [scene (filter #(contains? ready (get-id %)) scenes)]
      [:> scroll-scene* (mf/spread-props props {:key (dm/str (-> scene :orig-frame :id))
                                                :scene scene})])))
