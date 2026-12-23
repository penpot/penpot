;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.viewer
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes.bounds :as gsb]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.types.shape.smart-animate :as ctsa]
   [app.common.types.text :as txt]
   [app.main.data.comments :as dcm]
   [app.main.data.viewer :as dv]
   [app.main.data.viewer.shortcuts :as sc]
   [app.main.fonts :as fonts]
   [app.main.refs :as refs]
   [app.main.render-viewer-wasm :as rwv]
   [app.main.store :as st]
   [app.main.ui.context :as ctx]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.product.loader :refer [loader*]]
   [app.main.ui.hooks :as hooks]
   [app.main.ui.modal :refer [modal-container*]]
   [app.main.ui.viewer.comments :refer [comments-layer comments-sidebar*]]
   [app.main.ui.viewer.header :as header]
   [app.main.ui.viewer.inspect :as inspect]
   [app.main.ui.viewer.interactions :as interactions]
   [app.main.ui.viewer.login]
   [app.main.ui.viewer.lost-hover :refer [use-lost-hover]]
   [app.main.ui.viewer.motion :as motion]
   [app.main.ui.viewer.quiet :as quiet]
   [app.main.ui.viewer.scroll-animation :as scroll-animation]
   [app.main.ui.viewer.share-link]
   [app.main.ui.viewer.smart-animate :as smart-animate]
   [app.main.ui.viewer.thumbnails :refer [thumbnails-panel*]]
   [app.util.dom :as dom]
   [app.util.dom.normalize-wheel :as nw]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [app.util.object :as obj]
   [app.util.webapi :as wapi]
   [cuerdas.core :as str]
   [goog.events :as events]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def current-animations-ref
  (l/derived :viewer-animations st/state))

(def current-overlays-ref
  (l/derived :viewer-overlays st/state))

(def ^:private no-offset
  (gpt/point 0 0))

(def ^:private max-drawn-boards 16)

(def ^:private quiet-time
  "Milliseconds without scroll or mouse movements to draw the next board."
  300)

(defn- calculate-size
  "Calculate the total size we must reserve for the frame, including possible paddings
   added because shadows, blur, or strokes."
  [objects frame zoom]
  (let [{:keys [x y width height]} (gsb/get-object-bounds objects frame {:ignore-margin? false})]
    {:base-width  width
     :base-height height
     :x           x
     :y           y
     :width       (* width zoom)
     :height      (* height zoom)
     :vbox        (dm/fmt "% % % %" 0 0 width height)}))

(defn calculate-delta
  "Calculate the displacement we need to apply so that the original selrect appears in the
   same position as if it had no extra paddings, depending on the side the frame will
   be snapped to."
  [size selrect [snap-v snap-h] zoom]
  (let [delta-x (case snap-h
                  :left   (- (:x1 selrect) (:x size))
                  :right  (- (:x2 selrect) (+ (:x size) (/ (:width size) zoom)))
                  :center (- (/ (- (:width selrect) (/ (:width size) zoom)) 2)
                             (- (:x size) (:x1 selrect))))
        delta-y (case snap-v
                  :top    (- (:y1 selrect) (:y size))
                  :bottom (- (:y2 selrect) (+ (:y size) (/ (:height size) zoom)))
                  :center (- (/ (- (:height selrect) (/ (:height size) zoom)) 2)
                             (- (:y size) (:y1 selrect))))]
    (gpt/point (* delta-x zoom) (* delta-y zoom))))

(defn- calculate-wrapper
  [size1 size2 zoom]
  (cond
    (nil? size1) size2
    (nil? size2) size1
    :else (let [width  (max (:base-width size1) (:base-width size2))
                height (max (:base-height size1) (:base-height size2))]
            {:width  (* width zoom)
             :height (* height zoom)
             :vbox   (str "0 0 " width " " height)})))

(mf/defc viewer-pagination
  [{:keys [index num-frames left-bar right-bar comment-sidebar] :as props}]
  (let [go-prev-frame  (mf/use-fn #(st/emit! dv/select-prev-frame))
        go-next-frame  (mf/use-fn #(st/emit! dv/select-next-frame))
        go-first-frame (mf/use-fn #(st/emit! dv/select-first-frame))]
    [:*
     (when (pos? index)
       [:> icon-button* {:variant "secondary"
                         :class (stl/css :viewer-go-button)
                         :tooltip-class (stl/css-case :viewer-go-prev true
                                                      :left-bar left-bar)
                         :tooltip-placement "right"
                         :aria-label (tr "labels.previous")
                         :icon i/arrow-left
                         :on-click go-prev-frame}])
     (when (< (+ index 1) num-frames)
       [:> icon-button* {:variant "secondary"
                         :class (stl/css :viewer-go-button)
                         :tooltip-class (stl/css-case :viewer-go-next true
                                                      :comment-sidebar comment-sidebar
                                                      :right-bar right-bar)
                         :tooltip-placement "left"
                         :aria-label (tr "labels.next")
                         :icon i/arrow-right
                         :on-click go-next-frame}])
     [:div {:class (stl/css-case :viewer-bottom true
                                 :left-bar left-bar)}
      [:> icon-button* {:variant "secondary"
                        :class (stl/css :reset-button)
                        :tooltip-class (stl/css :reset-button-wrapper)
                        :tooltip-placement "top-right"
                        :aria-label (tr "viewer.go-to-first-board")
                        :icon i/reload
                        :on-click go-first-frame}]
      [:span {:class (stl/css :counter)}
       (str/join " / " [(+ index 1) num-frames])]
      [:span]]]))

(mf/defc viewer-pagination-and-sidebar
  {::mf/wrap [mf/memo]}
  [{:keys [section index users frame page]}]
  (let [comments-local  (mf/deref refs/comments-local)
        show-sidebar?   (and (= section :comments) (:show-sidebar? comments-local))]
    [:*
     [:& viewer-pagination
      {:index index
       :num-frames (count (:frames page))
       :comment-sidebar show-sidebar?}]

     (when show-sidebar?
       [:> comments-sidebar*
        {:profiles users
         :frame frame
         :page page}])]))

(mf/defc viewer-overlay
  [{:keys [overlay page frame zoom wrapper-size interactions-mode]}]
  (let [close-click-outside? (:close-click-outside overlay)
        background-overlay?  (:background-overlay overlay)
        overlay-frame        (:frame overlay)
        overlay-position     (:position overlay)
        fixed-base?          (:fixed-source? overlay)

        size
        (mf/with-memo [page overlay zoom]
          (calculate-size (:objects page) (:frame overlay) zoom))

        delta
        (mf/with-memo [size overlay-frame overlay zoom]
          (calculate-delta size (:selrect overlay-frame) (:snap-to overlay) zoom))

        on-click
        (mf/use-fn
         (mf/deps overlay close-click-outside?)
         (fn [_]
           (when close-click-outside?
             (if-let [animation (:animation overlay)]
               (st/emit! (dv/close-overlay (:id overlay) (ctsi/invert-direction animation)))
               (st/emit! (dv/close-overlay (:id overlay)))))))]

    [:*
     (when (or close-click-outside? background-overlay?)
       [:div {:class (stl/css-case  :viewer-overlay-background true
                                    :visible background-overlay?)
              :style {:width (:width wrapper-size)
                      :height (:height wrapper-size)
                      :position "absolute"
                      :left 0
                      :top 0}
              :on-click on-click}])

     (if fixed-base?
       [:div {:class (stl/css :viewport-container-wrapper)
              :style {:position "absolute"
                      :left (* (:x overlay-position) zoom)
                      :top (* (:y overlay-position) zoom)
                      :width (:width size)
                      :height (:height size)
                      :z-index 2}}
        [:div {:class (stl/css :viewer-overlay :viewport-container)
               :id (dm/str "overlay-" (:id overlay-frame))
               :style {:width (:width size)
                       :height (:height size)
                       :position "fixed"}}
         [:> interactions/viewport*
          {:frame overlay-frame
           :base-frame frame
           :frame-offset overlay-position
           :size size
           :delta delta
           :page page
           :interactions-mode interactions-mode}]]]

       [:div {:class (stl/css :viewer-overlay :viewport-container)
              :id (dm/str "overlay-" (:id overlay-frame))
              :style {:width (:width size)
                      :height (:height size)
                      :left (* (:x overlay-position) zoom)
                      :top (* (:y overlay-position) zoom)}}
        [:> interactions/viewport*
         {:frame overlay-frame
          :base-frame frame
          :frame-offset overlay-position
          :size size
          :delta delta
          :page page
          :interactions-mode interactions-mode}]])]))

(mf/defc viewer-board*
  "A board of the page with its own size. Those that are not `visible` wait,
  already drawn, for a navigation that shows them."
  {::mf/private true
   ::mf/wrap [mf/memo]}
  [{:keys [page frame zoom container-ref is-current is-visible interactions-mode children]}]
  (let [size (mf/with-memo [page frame zoom]
               (calculate-size (:objects page) frame zoom))]
    [:div {:class (stl/css :viewport-container)
           :ref container-ref
           :inert (when-not is-current true)
           :style {:width (:width size)
                   :height (:height size)
                   :display (when-not is-visible "none")
                   :z-index (if is-current 1 0)
                   :position "relative"}}

     [:> interactions/viewport*
      {:frame frame
       :base-frame frame
       :frame-offset no-offset
       :size size
       :page page
       :is-secondary (not is-current)
       :interactions-mode interactions-mode}]

     children]))

(defn- reusable?
  "The delays of a board start when it's drawn, so those that have them can't be
  drawn before they are shown."
  [objects frame-id]
  (and (some? (get objects frame-id))
       (->> (cfh/get-children-ids-with-self objects frame-id)
            (mapcat #(:interactions (get objects %)))
            (not-any? #(= :after-delay (:event-type %))))))

(defn- get-next-boards
  "The boards where a smart animate can go from `frame`, first those that only
  need the mouse to pass over a layer."
  [objects frame]
  (->> (cfh/get-children-ids-with-self objects (:id frame))
       (mapcat #(:interactions (get objects %)))
       (filter #(and (= :navigate (:action-type %))
                     (= :smart-animate (-> % :animation :animation-type))))
       (sort-by #(if (= :click (:event-type %)) 1 0))
       (map :destination)
       (distinct)))

(defn- use-drawn-boards
  "Ids of the boards that have to be in the page, even if they are not visible:
  the last ones that were shown and the next ones that can be. Drawing a board
  is the slowest part of a navigation, and a smart animate has to start as soon
  as the mouse enters."
  [{:keys [page frame orig-frame section-ref]}]
  (let [objects (:objects page)
        smart?  (mf/with-memo [objects]
                  (ctsa/uses-smart-animate? objects))
        drawn*  (mf/use-state [])
        drawn   (deref drawn*)

        add
        (mf/use-fn
         (fn [id]
           (swap! drawn* (fn [drawn]
                           (vec (take-last max-drawn-boards
                                           (conj (filterv #(not= id %) drawn) id)))))))

        next-id
        (mf/with-memo [objects frame drawn smart?]
          (when smart?
            (->> (get-next-boards objects frame)
                 (take (dec max-drawn-boards))
                 (d/seek #(and (not (d/index-of drawn %))
                               (reusable? objects %))))))]

    (mf/with-effect [objects frame smart?]
      (when (and smart? (reusable? objects (:id frame)))
        (add (:id frame))))

    (mf/with-effect [next-id orig-frame]
      (when (and (some? next-id) (nil? orig-frame))
        (quiet/on-quiet (mf/ref-val section-ref) quiet-time #(add next-id))))

    (when smart? drawn)))

(defn- get-boards
  "The boards to draw. The ones that can be reused have always the same key, so
  a navigation shows and hides them instead of drawing them again."
  [{:keys [objects frames frame orig-frame drawn]}]
  (let [get-key (fn [{:keys [id]} role]
                  (cond
                    (nil? drawn)            role
                    (reusable? objects id)  (dm/str id)
                    :else                   (dm/str role "-" id)))
        shown   (cond-> [{:key (get-key frame "current") :frame frame :current? true}]
                  (and (some? orig-frame) (not= (:id frame) (:id orig-frame)))
                  (conj {:key (get-key orig-frame "orig") :frame orig-frame :orig? true})

                  (= (:id frame) (:id orig-frame))
                  (conj {:key "same" :frame orig-frame :orig? true}))
        used    (into #{} (map (comp :id :frame)) shown)]
    (->> drawn
         (remove used)
         (filter #(and (contains? frames %) (reusable? objects %)))
         (map (fn [id] {:key (dm/str id) :frame (get frames id)}))
         (into shown)
         ;; The order can't change: moving a node stops what it's playing
         (sort-by :key))))

(mf/defc viewer-wrapper
  {::mf/wrap-props false}
  [{:keys [wrapper-size orig-frame orig-viewport-ref smart-animate page file users current-viewport-ref
           size frame interactions-mode overlays zoom section section-ref index]}]

  (mf/use-layout-effect (mf/deps) (fn [] rwv/release-viewer-viewport))
  (let [objects (:objects page)
        drawn   (use-drawn-boards {:page page
                                   :frame frame
                                   :orig-frame orig-frame
                                   :section-ref section-ref})

        _       (use-lost-hover {:objects objects
                                 :frame frame
                                 :orig-frame orig-frame
                                 :section-ref section-ref
                                 :viewport-ref current-viewport-ref})

        ;; The animation arrives before the board. Smart animate doesn't need to
        ;; draw the same one twice in the meantime.
        origin  (when-not (and smart-animate (= (:id frame) (:id orig-frame)))
                  orig-frame)

        ;; They aren't the same maps as those of the objects, and a board is
        ;; drawn again if its map is another one
        frames  (mf/with-memo [page]
                  (d/index-by :id (:frames page)))

        boards  (mf/with-memo [objects frames frame origin drawn]
                  (get-boards {:objects objects
                               :frames frames
                               :frame frame
                               :orig-frame origin
                               :drawn drawn}))]
    [:*
     [:& viewer-pagination-and-sidebar
      {:section section
       :index index
       :page page
       :users users
       :frame frame
       :interactions-mode interactions-mode}]

     [:div {:class (stl/css :viewer-wrapper)
            :style {:width (:width wrapper-size)
                    :height (:height wrapper-size)}}
      ;; The board that was clicked stays in the page behind the new one, and the
      ;; browser would select the texts between both
      [:div {:class (stl/css :viewer-clipper)
             :style {:user-select (when (some? drawn) "none")}}

       (for [{:keys [key current? orig?] :as board} boards]
         [:> viewer-board*
          {:key key
           :page page
           :frame (:frame board)
           :zoom zoom
           :container-ref (cond
                            current? current-viewport-ref
                            orig?    orig-viewport-ref)
           :is-current (true? current?)
           :is-visible (or (true? current?) (true? orig?))
           :interactions-mode interactions-mode}

          (when current?
            [:*
             ;; They would cover the layers that a navigation is still moving
             (when (nil? orig-frame)
               [:> scroll-animation/scroll-scenes*
                {:page page
                 :frame frame
                 :size size
                 :zoom zoom
                 :section-ref section-ref
                 :viewport-ref current-viewport-ref
                 :interactions-mode interactions-mode
                 :calculate-size calculate-size}])

             (for [overlay overlays]
               [:& viewer-overlay
                {:overlay overlay
                 :key (dm/str (:id overlay))
                 :page page
                 :frame frame
                 :zoom zoom
                 :wrapper-size wrapper-size
                 :interactions-mode interactions-mode}])])])]

      (when (= section :comments)
        [:& comments-layer {:file file
                            :users users
                            :frame frame
                            :page page
                            :zoom zoom}])]]))

(mf/defc viewer-content*
  [{:keys [data page-id share-id section index interactions-mode share]}]
  (let [{:keys [file users project permissions]} data
        allowed (or
                 (= section :interactions)
                 (and (= section :comments)
                      (or (:can-edit permissions)
                          (and (true? (:is-logged permissions))
                               (= (:who-comment permissions) "all"))))
                 (and (= section :inspect)
                      (or (:can-edit permissions)
                          (and (true? (:is-logged permissions))
                               (= (:who-inspect permissions) "all")))))

        local (mf/deref refs/viewer-local)

        nav-scroll (:nav-scroll local)
        orig-viewport-ref    (mf/use-ref nil)
        current-viewport-ref (mf/use-ref nil)
        viewer-section-ref   (mf/use-ref nil)
        motion-memory        (mf/with-memo [] (volatile! #{}))

        current-animations (mf/deref current-animations-ref)

        page-id (or page-id (-> file :data :pages first))

        page (mf/use-memo
              (mf/deps data page-id)
              (fn []
                (get-in data [:pages page-id])))

        text-shapes
        (hooks/use-equal-memo
         (->> (:objects page)
              (vals)
              (filter cfh/text-shape?)))

        zoom      (:zoom local)
        zoom-type (:zoom-type local)

        frames    (:frames page)
        frame     (get frames index)

        fullscreen?    (mf/deref header/fullscreen-ref)
        chrome-hidden? (and (mf/deref header/chrome-hidden-ref)
                            (not= section :inspect))
        overlays       (mf/deref current-overlays-ref)

        ;; The transition that is playing and how far the last one went before
        ;; another navigation interrupted it
        playing-ref     (mf/use-ref nil)
        interrupted-ref (mf/use-ref nil)

        ;; How much the page moved because of the last navigation
        nav-scroll-diff-ref (mf/use-ref 0)

        ;; The animation of a navigation arrives before its board. If it interrupts
        ;; a smart animate, that one goes on until everything is ready.
        current-animations
        (let [nav-animation (d/seek :orig-frame-id (vals current-animations))
              playing       (mf/ref-val playing-ref)]
          (if (and (some? nav-animation)
                   (some? playing)
                   (= (:id frame)
                      (:dest-frame-id playing)
                      (:orig-frame-id nav-animation)))
            (:animations playing)
            current-animations))

        orig-frame
        (mf/with-memo [current-animations]
          ;; We assume there can only be one animation with origin (this is used only in
          ;; navigation animations, and we cannot navigate to two different destinations
          ;; at the same time).
          (let [animation-with-origin (d/seek :orig-frame-id (vals current-animations))]
            (when animation-with-origin
              (d/seek #(= (:id %) (:orig-frame-id animation-with-origin)) frames))))

        smart-animate?
        (->> (vals current-animations)
             (some #(and (= :go-to-frame (:kind %))
                         (= :smart-animate (-> % :animation :animation-type))))
             (boolean))

        size
        (mf/with-memo [frame zoom]
          (when frame
            (calculate-size (:objects page) frame zoom)))

        orig-size
        (mf/with-memo [orig-frame zoom]
          (when orig-frame
            (calculate-size (:objects page) orig-frame zoom)))

        wrapper-size
        (mf/with-memo [size orig-size zoom]
          (calculate-wrapper size orig-size zoom))

        play-smart-animate
        (fn [{:keys [orig-frame dest-frame] :as params} on-finish]
          (let [interrupted (mf/ref-val interrupted-ref)
                ;; Going back to where it came from continues from the same point
                progress    (when (and (= (:id orig-frame) (:dest-frame-id interrupted))
                                       (= (:id dest-frame) (:orig-frame-id interrupted)))
                              (- 1 (:progress interrupted)))
                stop        (smart-animate/animate-boards
                             (assoc params
                                    :progress progress
                                    :scroll-diff (mf/ref-val nav-scroll-diff-ref))
                             on-finish)
                playing     {:orig-frame-id (:id orig-frame)
                             :dest-frame-id (:id dest-frame)
                             :animations current-animations}]

            (mf/set-ref-val! interrupted-ref nil)
            (when (not= (:id orig-frame) (:id dest-frame))
              (mf/set-ref-val! nav-scroll-diff-ref 0)
              (mf/set-ref-val! playing-ref playing))

            (fn []
              (let [progress (stop)]
                (mf/set-ref-val! playing-ref nil)
                (mf/set-ref-val! interrupted-ref
                                 (when (some? progress)
                                   (assoc playing :progress progress)))))))

        click-on-screen
        (mf/use-fn
         (mf/deps chrome-hidden?)
         (fn [event]
           ;; With the chrome deliberately hidden, clicking the canvas must
           ;; not bring it back over the design.
           (when-not chrome-hidden?
             (let [origin (dom/get-target event)
                   over-section? (dom/get-data origin "viewer-section")
                   layout (dom/get-element "viewer-layout")
                   has-force? (dom/get-data layout "force-visible")]

               (when over-section?
                 (if (= has-force? "true")
                   (dom/set-data! layout "force-visible" false)
                   (dom/set-data! layout "force-visible" true)))))))

        on-click
        (mf/use-fn
         (mf/deps section)
         (fn [_]
           (when (= section :comments)
             (st/emit! (dcm/close-thread)))))

        set-up-new-size
        (mf/use-fn
         (fn [_]
           (let [viewer-section (dom/get-element "viewer-section")
                 size (dom/get-client-size viewer-section)]
             (st/emit! (dv/set-viewport-size {:size size})))))

        on-wheel
        (mf/use-fn
         (fn [event]
           (let [event  (.getBrowserEvent ^js event)
                 wrapper (dom/get-element "inspect-svg-wrapper")
                 section (dom/get-element "inspect-svg-container")
                 target (.-target event)]
             (when (or (dom/child? target wrapper) (dom/id? target "inspect-svg-container"))
               (let [norm-event ^js (nw/normalize-wheel event)
                     mod? (kbd/mod? event)
                     shift? (kbd/shift? event)
                     delta (.-pixelY norm-event)
                     scroll-pos (if shift?
                                  (dom/get-h-scroll-pos section)
                                  (dom/get-scroll-pos section))
                     new-scroll-pos (+ scroll-pos delta)]
                 (when-not mod?
                   (do
                     (dom/prevent-default event)
                     (dom/stop-propagation event)
                     (if shift?
                       (dom/set-h-scroll-pos! section new-scroll-pos)
                       (dom/set-scroll-pos! section new-scroll-pos)))))))))
        on-thumbnails-close
        (mf/use-fn
         #(st/emit! dv/close-thumbnails-panel))


        on-exit-fullscreen
        (mf/use-fn
         (fn []
           (when (not (dom/fullscreen?))
             (st/emit! (dv/exit-fullscreen)))))]

    (hooks/use-shortcuts ::viewer sc/shortcuts :viewer)
    (when (nil? page)
      (ex/raise :type :not-found))

    (mf/with-effect []
      (when (not allowed)
        (st/emit! (dv/go-to-section :interactions))))

    ;; Set the page title
    (mf/use-effect
     (mf/deps (:name file))
     (fn []
       (let [name (:name file)]
         (dom/set-html-title (str "\u25b6 " (tr "title.viewer" name))))))

    (mf/with-effect []
      (let [events
            [(events/listen globals/window "click" on-click)
             (events/listen (mf/ref-val viewer-section-ref) "wheel" on-wheel #js {"passive" false})]]

        (doseq [event dom/fullscreen-events]
          (.addEventListener globals/document event on-exit-fullscreen false))

        (fn []
          (doseq [key events]
            (events/unlistenByKey key))

          (doseq [event dom/fullscreen-events]
            (.removeEventListener globals/document event on-exit-fullscreen)))))

    (mf/use-effect
     (fn []
       (set-up-new-size)
       (.addEventListener js/window "resize" set-up-new-size)
       (fn []
         (.removeEventListener js/window "resize" set-up-new-size))))

    (mf/use-effect
     (mf/deps nav-scroll)
     (fn []
       ;; Set scroll position after navigate
       (when (number? nav-scroll)
         (let [viewer-section (dom/get-element "viewer-section")]
           (st/emit! (dv/reset-nav-scroll))
           (let [last-scroll (dom/get-scroll-pos viewer-section)]
             (dom/set-scroll-pos! viewer-section nav-scroll)
             (mf/set-ref-val! nav-scroll-diff-ref
                              (- last-scroll (dom/get-scroll-pos viewer-section))))))))

    (mf/use-layout-effect
     (mf/deps fullscreen?)
     (fn []
       ;; Trigger dom fullscreen depending on our state
       (let [wrapper         (dom/get-element "viewer-layout")
             fullscreen-dom? (dom/fullscreen?)]
         (when (not= fullscreen? fullscreen-dom?)
           (if fullscreen?
             (let [layout (dom/get-element "viewer-layout")]
               (dom/set-data! layout "force-visible" false)
               (wapi/request-fullscreen wrapper))
             (wapi/exit-fullscreen))))))

    (mf/use-layout-effect
     (mf/deps chrome-hidden?)
     (fn []
       ;; Hiding the chrome hands the height of the top bar back to the
       ;; viewport. Re-measure it, so a fit/fill zoom still describes the
       ;; space that is actually visible.
       (set-up-new-size)))

    (mf/use-effect
     (mf/deps zoom-type chrome-hidden?)
     (fn []
       (case zoom-type
         :fit (st/emit! dv/zoom-to-fit)
         :fill (st/emit! dv/zoom-to-fill)
         nil)))

    (mf/use-effect
     (mf/deps index current-animations zoom-type)
     (fn []
       (case zoom-type
         :fit  (st/emit! dv/zoom-to-fit)
         :fill (st/emit! dv/zoom-to-fill)
         nil)
       ;; Navigate animation needs to be started after navigation
       ;; is complete, and we have the next page index.
       (let [nav-animation (d/seek #(= (:kind %) :go-to-frame) (vals current-animations))]
         (when nav-animation
           (let [orig-viewport    (mf/ref-val orig-viewport-ref)
                 current-viewport (mf/ref-val current-viewport-ref)
                 animation        (:animation nav-animation)]
             (if (= :smart-animate (:animation-type animation))
               (play-smart-animate
                {:animation animation
                 :objects (:objects page)
                 :orig-frame orig-frame
                 :dest-frame frame
                 :orig-viewport orig-viewport
                 :dest-viewport current-viewport
                 :orig-size orig-size
                 :dest-size size
                 :wrapper-size wrapper-size
                 :zoom zoom
                 :visible-height (:height (dom/get-client-size (mf/ref-val viewer-section-ref)))}
                #(st/emit! (dv/complete-animation)))
               (interactions/animate-go-to-frame
                animation
                current-viewport
                orig-viewport
                size
                orig-size
                wrapper-size)))))))

    (mf/use-effect
     (mf/deps current-animations)
     (fn []
       ;; Overlay animations may be started when needed.
       (when current-animations
         (doseq [[overlay-frame-id animation-vals] current-animations]
           (let [overlay-viewport (dom/get-element (str "overlay-" (str (:overlay-id animation-vals))))
                 overlay          (d/seek #(= (:id (:frame %)) overlay-frame-id)
                                          overlays)
                 overlay-size     (calculate-size (:objects page) (:frame overlay) zoom)
                 overlay-position {:x (* (:x (:position overlay)) zoom)
                                   :y (* (:y (:position overlay)) zoom)}
                 orig-frame       (when (:orig-frame-id animation-vals)
                                    (d/seek #(= (:id %) (:orig-frame-id animation-vals)) frames))
                 size             (calculate-size (:objects page) frame zoom)
                 orig-size        (when orig-frame
                                    (calculate-size (:objects page) orig-frame zoom))
                 wrapper-size     (calculate-wrapper size orig-size zoom)]
             (case (:kind animation-vals)
               :open-overlay
               (interactions/animate-open-overlay
                (:animation animation-vals)
                overlay-viewport
                wrapper-size
                overlay-size
                overlay-position)

               :close-overlay
               (interactions/animate-close-overlay
                (:animation animation-vals)
                overlay-viewport
                wrapper-size
                overlay-size
                overlay-position
                (:id (:frame overlay)))

               nil))))))

    (mf/use-effect
     (mf/deps text-shapes)
     (fn []
       (let [text-nodes (->> text-shapes (mapcat #(txt/node-seq txt/is-text-node? (:content %))))
             fonts (into #{} (keep :font-id) text-nodes)]
         (run! fonts/ensure-loaded! fonts))))

    [:div#viewer-layout
     {:class (stl/css-case
              :force-visible (:show-thumbnails local)
              :viewer-layout (not= section :inspect)
              :inspect-layout (= section :inspect))
      :data-fullscreen fullscreen?
      :data-force-visible (:show-thumbnails local)
      :data-chrome-hidden chrome-hidden?}


     [:div {:class (stl/css :viewer-content)}


      [:button {:on-click on-thumbnails-close
                :class (stl/css-case :thumbnails-close true
                                     :invisible (not (:show-thumbnails local false)))}]

      [:> thumbnails-panel* {:frames frames
                             :show (:show-thumbnails local false)
                             :page page
                             :index index
                             :thumbnail-data (:thumbnails file)}]

      [:section#viewer-section {:ref viewer-section-ref
                                :data-viewer-section true
                                :class (stl/css-case :viewer-section true
                                                     :fullscreen fullscreen?)
                                :on-click click-on-screen}
       (cond
         (empty? frames)
         [:section {:class (stl/css :empty-state)}
          [:span (tr "viewer.empty-state")]]

         (nil? frame)
         [:section {:class (stl/css :empty-state)}
          (when (some? index)
            [:span (tr "viewer.frame-not-found")])]

         (some? frame)
         (if (= :inspect section)
           [:& inspect/viewport
            {:frame frame
             :page page
             :file file
             :section section
             :local local
             :size size
             :index index
             :viewer-pagination viewer-pagination
             :interactions-mode interactions-mode
             :share-id share-id}]

           [:& (mf/provider ctx/current-zoom) {:value zoom}
            [:& (mf/provider motion/memory-ctx) {:value motion-memory}
             [:& viewer-wrapper
              {:wrapper-size wrapper-size
               :orig-frame orig-frame
               :orig-viewport-ref orig-viewport-ref
               :smart-animate smart-animate?
               :page page
               :file file
               :users users
               :current-viewport-ref current-viewport-ref
               :size size
               :frame frame
               :interactions-mode interactions-mode
               :overlays overlays
               :zoom zoom
               :section section
               :section-ref viewer-section-ref
               :index index}]]]))]]

     [:& header/header {:project project
                        :index index
                        :file file
                        :page page
                        :frame frame
                        :permissions permissions
                        :zoom zoom
                        :section section
                        :shown-thumbnails (:show-thumbnails local)
                        :interactions-mode interactions-mode
                        :share share}]]))

;; --- Component: Viewer

(defn- page-pending?
  "True when the route asks for the page `page-id`, or the first one, the
  file of the viewer `data` has it, and the viewer shows another one: it is
  about to show it (`dv/show-page`)."
  [{:keys [file] :as data} page-id]
  (and (contains? (dm/get-in file [:data :pages-index])
                  (or page-id (first (dm/get-in file [:data :pages]))))
       (not= page-id (:page-id data))))

(mf/defc viewer*
  [{:keys [file-id share-id page-id] :as props}]
  (mf/use-layout-effect (mf/deps) (fn [] rwv/release-viewer-renderer))

  (let [data     (mf/deref refs/viewer-data)
        pending? (and (some? data) (page-pending? data page-id))]

    ;; The file is fetched once; `dv/show-page` shows each page
    (mf/with-effect [file-id share-id]
      (let [params {:file-id file-id
                    :page-id page-id
                    :share-id share-id}]
        (st/emit! (dv/initialize params))
        (fn []
          (st/emit! (dv/finalize params)))))

    (mf/with-effect [pending? page-id share-id]
      (when pending?
        (st/emit! (dv/show-page {:page-id page-id :share-id share-id}))))

    (if (and (some? data) (not pending?))
      (let [props (obj/merge props #js {:data data :key (dm/str file-id)})]
        [:*
         [:> modal-container*]
         [:> viewer-content* props]])

      [:> loader*  {:title (tr "labels.loading")
                    :overlay true}])))


(mf/defc viewer-page*
  {::mf/lazy-load true}
  [{:keys [file-id] :as props}]

  (mf/with-effect [file-id]
    (when-not (uuid? file-id)
      (ex/raise :type :not-found
                :code :missing-file-id
                :hint "provided file-id is invalid uuid or nil")))

  (when (uuid? file-id)
    [:> viewer* props]))
