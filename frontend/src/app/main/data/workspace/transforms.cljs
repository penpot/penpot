;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.transforms
  "Events related with shapes transformations"
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.image-crop :as gic]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.modifiers :as gm]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.flex-layout :as gslf]
   [app.common.geom.shapes.grid-layout :as gslg]
   [app.common.logic.shapes :as cls]
   [app.common.math :as mth]
   [app.common.render-wasm.api.select :as wselect]
   [app.common.types.component :as ctk]
   [app.common.types.container :as ctn]
   [app.common.types.modifiers :as ctm]
   [app.common.types.path :as path]
   [app.common.types.path.helpers :as path.helpers]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.shape.attrs :refer [editable-attrs]]
   [app.common.types.shape.layout :as ctl]
   [app.common.uuid :as uuid]
   [app.main.constants :as mconst]
   [app.main.data.changes :as dch]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.collapse :as dwc]
   [app.main.data.workspace.main-propagation :as dwmp]
   [app.main.data.workspace.modifiers :as dwm]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.undo :as dwu]
   [app.main.features :as features]
   [app.main.snap :as snap]
   [app.main.store :as st]
   [app.main.streams :as ms]
   [app.render-wasm.api :as wasm.api]
   [app.util.array :as array]
   [app.util.dom :as dom]
   [app.util.keyboard :as kbd]
   [app.util.mouse :as mse]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

;; -- Helpers --------------------------------------------------------

;; For each of the 8 handlers gives the multiplier for resize
;; for example, right will only grow in the x coordinate and left
;; will grow in the inverse of the x coordinate
(defn get-handler-multiplier
  [handler]
  (case handler
    :right        (gpt/point 1  0)
    :bottom       (gpt/point 0  1)
    :left         (gpt/point -1  0)
    :top          (gpt/point 0 -1)
    :top-right    (gpt/point 1 -1)
    :top-left     (gpt/point -1 -1)
    :bottom-right (gpt/point 1  1)
    :bottom-left  (gpt/point -1  1)))

(defn- get-handler-resize-origin
  "Given a handler, return the coordinate origin for resizes.
   This is the opposite of the handler so for right we want the
   left side as origin of the resize.

   sx, sy => start x/y
   mx, my => middle x/y
   ex, ey => end x/y
  "
  [selrect handler]
  (let [sx     (dm/get-prop selrect :x)
        sy     (dm/get-prop selrect :y)
        width  (dm/get-prop selrect :width)
        height (dm/get-prop selrect :height)
        mx     (+ sx (/ width 2))
        my     (+ sy (/ height 2))
        ex     (+ sx width)
        ey     (+ sy height)]
    (case handler
      :right (gpt/point sx my)
      :bottom (gpt/point mx sy)
      :left (gpt/point ex my)
      :top (gpt/point mx ey)
      :top-right (gpt/point sx ey)
      :top-left (gpt/point ex ey)
      :bottom-right (gpt/point sx sy)
      :bottom-left (gpt/point ex sy))))

(defn- fix-init-point
  "Fix the initial point so the resizes are accurate"
  [initial handler shape]
  (let [selrect (dm/get-prop shape :selrect)
        x       (dm/get-prop selrect :x)
        y       (dm/get-prop selrect :y)
        width   (dm/get-prop selrect :width)
        height  (dm/get-prop selrect :height)]

    (case handler
      :left
      (assoc initial :x x)

      :top
      (assoc initial :y y)

      :top-left
      (-> initial
          (assoc :x x)
          (assoc :y y))

      :bottom-left
      (-> initial
          (assoc :x x)
          (assoc :y (+ y height)))

      :right
      (assoc initial :x (+ x width))

      :top-right
      (-> initial
          (assoc :x (+ x width))
          (assoc :y y))

      :bottom-right
      (-> initial
          (assoc :x (+ x width))
          (assoc :y (+ y height)))

      :bottom
      (assoc initial :y (+ y height)))))

(defn finish-transform []
  (ptk/reify ::finish-transform
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-local dissoc :transform :duplicate-move-started? :line-point-preview))

    ptk/EffectEvent
    (effect [_ _ _]
      (ms/clear-transform-preview!))))

(defn cancel-transform
  "Drops the preview of a cancelled drag, so its shapes stay where they
  were and nothing is committed."
  []
  (ptk/reify ::cancel-transform
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwm/clear-local-transform)
             (finish-transform)))))

(defn- can-start-transform?
  [state]
  (and (dm/get-in state [:permissions :can-edit])
       (not (dm/get-in state [:workspace-global :read-only?]))
       (not (dm/get-in state [:workspace-global :preview-id]))
       (not (plk/locked? state))
       (not (dch/restore-edit-blocked? state (:current-file-id state)))))

(defn- active-transform?
  [state page-id context]
  (and (can-start-transform? state)
       (dwsh/gesture-context-current? state page-id context)))

(defn- transform-cancellation
  [stream page-id context cancelled?]
  (->> stream
       (rx/filter #(or (plk/cancel-gestures? %)
                       (not (active-transform? @st/state page-id context))))
       (rx/tap (fn [_] (vreset! cancelled? true)))))

;; -- Resize --------------------------------------------------------

(defn- shape-has-image-fill?
  [shape]
  (boolean (or (some :fill-image (:fills shape))
               (:fill-image shape))))

(defn start-resize
  "Enter mouse resize mode, until mouse button is released."
  [handler ids shape]
  (letfn [(resize [shape initial layout objects [point lock? center? bounds-resize? point-snap]]
            (let [selrect  (dm/get-prop shape :selrect)
                  width    (dm/get-prop selrect :width)
                  height   (dm/get-prop selrect :height)
                  rotation (dm/get-prop shape :rotation)

                  shape-center (gsh/shape->center shape)
                  shape-transform (:transform shape)
                  shape-transform-inverse (:transform-inverse shape)

                  rotation (or rotation 0)

                  initial (gmt/transform-point-center initial shape-center shape-transform-inverse)
                  initial (fix-init-point initial handler shape)

                  point (gmt/transform-point-center (if (= rotation 0) point-snap point)
                                                    shape-center shape-transform-inverse)

                  shapev (-> (gpt/point width height))

                  scale-text (contains? layout :scale-text)

                  ;; Force lock if the scale text mode is active
                  lock? (or ^boolean lock?
                            ^boolean scale-text)

                  ;; Difference between the origin point in the
                  ;; coordinate system of the rotation
                  deltav (-> (gpt/to-vec initial point)
                             ;; Vector modifiers depending on the handler
                             (gpt/multiply (get-handler-multiplier handler)))

                  ;; Resize vector
                  scalev (-> (gpt/divide (gpt/add shapev deltav) shapev)
                             (gpt/no-zeros))

                  scalev (if ^boolean lock?
                           (let [v (cond
                                     (or (= handler :right)
                                         (= handler :left))
                                     (dm/get-prop scalev :x)

                                     (or (= handler :top)
                                         (= handler :bottom))
                                     (dm/get-prop scalev :y)

                                     :else
                                     (mth/max (dm/get-prop scalev :x)
                                              (dm/get-prop scalev :y)))]
                             (gpt/point v v))
                           scalev)

                  ;; Resize origin point given the selected handler
                  selrect         (dm/get-prop shape :selrect)
                  handler-origin  (get-handler-resize-origin selrect handler)
                  selrect-start   (gpt/point (dm/get-prop selrect :x) (dm/get-prop selrect :y))

                  ;; Image crop (mod key): the shape is a window over a
                  ;; picture that keeps its size and position. Dragging an
                  ;; edge past the fixed one moves the window to the other
                  ;; side instead of flipping it.
                  crop-origin   (if ^boolean center?
                                  (gpt/point (/ width 2) (/ height 2))
                                  (gpt/subtract handler-origin selrect-start))
                  [crop-dx crop-w] (gic/crop-axis width (dm/get-prop crop-origin :x) (dm/get-prop scalev :x))
                  [crop-dy crop-h] (gic/crop-axis height (dm/get-prop crop-origin :y) (dm/get-prop scalev :y))

                  scalev        (if ^boolean bounds-resize?
                                  (gpt/point (/ crop-w width) (/ crop-h height))
                                  scalev)

                  ;; If we want resize from center, displace the shape
                  ;; so it is still centered after resize.
                  displacement  (cond
                                  ^boolean bounds-resize?
                                  (gpt/transform (gpt/point crop-dx crop-dy) shape-transform)

                                  ^boolean center?
                                  (-> shape-center
                                      (gpt/subtract handler-origin)
                                      (gpt/multiply scalev)
                                      (gpt/add handler-origin)
                                      (gpt/subtract shape-center)
                                      (gpt/multiply (gpt/point -1 -1))
                                      (gpt/transform shape-transform)))

                  resize-origin (gmt/transform-point-center
                                 (if ^boolean bounds-resize? selrect-start handler-origin)
                                 shape-center
                                 shape-transform)
                  resize-origin (if (some? displacement)
                                  (gpt/add resize-origin displacement)
                                  resize-origin)

                  ;; Calculate new grow-type for text layers
                  new-grow-type
                  (when (cfh/text-shape? shape)
                    (ctm/next-grow-type (dm/get-prop shape :grow-type) scalev))

                  ;; When the horizontal/vertical scale a flex children with auto/fill
                  ;; we change it too fixed
                  change-width?
                  (not (mth/close? (dm/get-prop scalev :x) 1))

                  change-height?
                  (not (mth/close? (dm/get-prop scalev :y) 1))

                  ;; Keep the picture in place inside the new crop window
                  update-image
                  (fn [img-fill]
                    (update img-fill :transform gic/update-image-transform
                            width height crop-dx crop-dy crop-w crop-h))

                  new-fills
                  (when (and ^boolean bounds-resize? (seq (:fills shape)))
                    (mapv (fn [fill]
                            (cond-> fill
                              (some? (:fill-image fill))
                              (update :fill-image update-image)))
                          (:fills shape)))

                  new-fill-image
                  (when (and ^boolean bounds-resize? (some? (:fill-image shape)))
                    (update-image (:fill-image shape)))]

              (cond-> (ctm/empty)
                (some? displacement)
                (ctm/move displacement)

                :always
                (ctm/resize scalev resize-origin shape-transform shape-transform-inverse)

                (and (or (ctl/any-layout-immediate-child? objects shape) (ctl/any-layout? shape))
                     (not= (:layout-item-h-sizing shape) :fix)
                     ^boolean change-width?)
                (ctm/change-property :layout-item-h-sizing :fix)

                (and (or (ctl/any-layout-immediate-child? objects shape) (ctl/any-layout? shape))
                     (not= (:layout-item-v-sizing shape) :fix)
                     ^boolean change-height?)
                (ctm/change-property :layout-item-v-sizing :fix)

                ;; Set grow-type if it should change
                (and new-grow-type (not= new-grow-type (dm/get-prop shape :grow-type)))
                (ctm/change-property :grow-type new-grow-type)

                (and bounds-resize? (some? new-fills))
                (ctm/change-property :fills new-fills)

                (and bounds-resize? (some? new-fill-image))
                (ctm/change-property :fill-image new-fill-image)

                ^boolean scale-text
                (ctm/scale-content (dm/get-prop scalev :x)))))

          ;; Unifies the instantaneous proportion lock modifier
          ;; activated by Shift key and the shapes own proportion
          ;; lock flag that can be activated on element options.
          (normalize-proportion-lock [[point shift? alt? mod?]]
            (let [has-img? (shape-has-image-fill? shape)
                  bounds-resize? (and has-img? (boolean mod?))
                  proportion-lock? (:proportion-lock shape)
                  lock? (if bounds-resize?
                          (boolean shift?)
                          (or ^boolean proportion-lock?
                              ^boolean shift?))]
              [point
               lock?
               alt?
               bounds-resize?]))]
    (reify
      ptk/UpdateEvent
      (update [_ state]
        (if (and (can-start-transform? state) (not (:blocked shape)))
          (assoc-in state [:workspace-local :transform] :resize)
          state))

      ptk/WatchEvent
      (watch [_ state stream]
        (if (or (:blocked shape) (not (can-start-transform? state)))
          (rx/empty)
          (let [initial-position @ms/mouse-position

                cancelled? (volatile! false)
                stopper    (plk/gesture-stopper stream cancelled?)
                layout     (:workspace-layout state)
                page-id    (:current-page-id state)
                focus      (:workspace-focus-selected state)
                zoom       (dm/get-in state [:workspace-local :zoom] 1)
                objects    (dsh/lookup-page-objects state page-id)
                shape-ids  (filterv (comp not :blocked (d/getf objects)) ids)]

            (if (empty? shape-ids)
              (rx/empty)
              (let [shapes (map (d/getf objects) shape-ids)

                    resize-events-stream
                    (->> ms/mouse-position
                         (rx/filter some?)
                         (rx/with-latest-from ms/mouse-position-shift ms/mouse-position-alt ms/mouse-position-mod)
                         (rx/map normalize-proportion-lock)
                         (rx/switch-map
                          (fn [[point _ _ _ :as current]]
                            (->> (snap/closest-snap-point page-id shapes objects layout zoom focus point)
                                 (rx/map #(conj current %)))))
                         (rx/map #(resize shape initial-position layout objects %))
                         (rx/share))

                    modifiers-stream
                    (if (features/active-feature? state "render-wasm/v1")
                      (rx/merge
                       (->> resize-events-stream
                            (rx/sample mconst/resize-sample-time)
                            (rx/mapcat
                             (fn [modifiers]
                               (let [modif-tree (dwm/create-modif-tree shape-ids modifiers)]
                                 (rx/of
                                  (dwm/set-wasm-modifiers
                                   modif-tree
                                   :ignore-constraints (contains? layout :scale-text))))))
                            (rx/take-until stopper))

                       ;; The last event we need to use the old method so the elements are correctly
                       ;; positioned until all the logic is implemented in wasm
                       (->> resize-events-stream
                            (rx/take-until stopper)
                            (rx/last)
                            (rx/filter (fn [_] (not @cancelled?)))
                            (rx/map
                             #(dwm/apply-wasm-modifiers
                               (dwm/create-modif-tree shape-ids %)
                               :ignore-constraints (contains? layout :scale-text)))))

                      (let [emit-modifiers
                            (fn [modifiers]
                              (let [modif-tree (dwm/create-modif-tree shape-ids modifiers)]
                                (rx/of (dwm/set-modifiers modif-tree (contains? layout :scale-text)))))]
                        ;; Throttle the live preview to limit re-renders; the trailing
                        ;; rx/last applies the exact final frame.
                        (rx/merge
                         (->> resize-events-stream
                              (rx/sample mconst/resize-sample-time)
                              (rx/mapcat emit-modifiers)
                              (rx/take-until stopper))
                         (->> resize-events-stream
                              (rx/take-until stopper)
                              (rx/last)
                              (rx/mapcat emit-modifiers)))))]

                (rx/concat
                 ;; This initial stream waits for some pixels to be move before making the resize
                 ;; if you make a click in the border will not make a resize
                 (->> ms/mouse-position
                      (rx/map #(gpt/to-vec initial-position %))
                      (rx/map #(gpt/length %))
                      (rx/filter #(> % (/ 10 zoom)))
                      (rx/take 1)
                      (rx/take-until stopper)
                      (rx/mapcat (fn [] modifiers-stream)))

                 (rx/defer
                  #(cond
                     @cancelled?
                     (rx/of (cancel-transform))

                     (features/active-feature? state "render-wasm/v1")
                     (rx/of (finish-transform))

                     :else
                     (rx/of (dwm/apply-modifiers)
                            (finish-transform)))))))))))))

(defn start-move-line-point
  "Drags one endpoint of a straight path while keeping the other fixed."
  [selected-shape index]
  (ptk/reify ::start-move-line-point
    ptk/WatchEvent
    (watch [_ state stream]
      (let [page-id (:current-page-id state)
            objects (dsh/lookup-page-objects state page-id)
            id      (:id selected-shape)
            shape   (get objects id)
            content (:content shape)]
        (when (and (can-start-transform? state)
                   (not (:blocked shape))
                   (path/single-line? content))
          (let [context     (dch/get-commit-context state (:current-file-id state))
                wasm?       (features/active-feature? state "render-wasm/v1")
                zoom        (dm/get-in state [:workspace-local :zoom] 1)
                layout      (:workspace-layout state)
                focus       (:workspace-focus-selected state)

                start-point (path.helpers/segment->point (nth content index))
                other-point (path.helpers/segment->point (nth content (if (zero? index) 1 0)))

                cancelled?  (volatile! false)
                stopper     (rx/merge (mse/drag-stopper stream)
                                      (transform-cancellation stream page-id context cancelled?))
                current?    (fn [_]
                              (and (not @cancelled?)
                                   (active-transform? @st/state page-id context)))

                ;; Shift constrains the endpoint around the fixed point.
                position-stream
                (->> ms/mouse-position
                     (rx/filter some?)
                     (rx/with-latest-from ms/mouse-position-shift)
                     (rx/switch-map
                      (fn [[pos shift?]]
                        (if ^boolean shift?
                          (rx/of (path.helpers/position-fixed-angle pos other-point))
                          (snap/closest-snap-point page-id [shape] objects layout zoom focus pos))))
                     (rx/map (fn [pos]
                               (let [delta (gpt/to-vec start-point pos)]
                                 {index {:x (dm/get-prop delta :x)
                                         :y (dm/get-prop delta :y)}})))
                     (rx/share))

                move-endpoint
                (fn [current modifiers]
                  (path/update-geometry current (path/apply-content-modifiers content modifiers)))

                preview-endpoint
                (fn [modifiers]
                  (if wasm?
                    (let [preview (move-endpoint shape modifiers)
                          props   (-> (ctm/empty)
                                      (ctm/change-property :content (:content preview))
                                      (ctm/change-property :selrect (:selrect preview)))]
                      (dwm/set-wasm-modifiers {id {:modifiers props}} {:ignore-snap-pixel true}))
                    #(assoc-in % [:workspace-local :line-point-preview id] modifiers)))]

            ;; Hide selection controls during the drag.
            (rx/concat
             (rx/of #(assoc-in % [:workspace-local :transform] :move))
             (rx/merge
              ;; These samples belong only to the renderer, not to the file.
              (->> position-stream
                   (rx/sample mconst/move-sample-time)
                   (rx/take-until stopper)
                   (rx/filter current?)
                   (rx/map preview-endpoint))
              (->> position-stream
                   (rx/take-until stopper)
                   (rx/last)
                   (rx/filter current?)
                   (rx/mapcat (fn [modifiers]
                                (rx/of
                                 (when-not wasm?
                                   #(update % :workspace-local dissoc :line-point-preview))
                                 (dwsh/update-shapes [id] #(move-endpoint % modifiers)
                                                     {:reg-objects? true
                                                      :page-id page-id
                                                      ::dwsh/gesture-context context}))))))
             (rx/of (when wasm? (dwm/clear-local-transform))
                    (finish-transform)))))))))

(defn trigger-bounding-box-cloaking
  "Trigger the bounding box cloaking (with default timer of 1sec)

  Used to hide bounding-box of shape after changes in sidebar->measures."
  [ids]
  (dm/assert!
   "expected valid coll of uuids"
   (every? uuid? ids))

  (ptk/reify ::trigger-bounding-box-cloaking
    ptk/WatchEvent
    (watch [_ _ stream]
      (rx/concat
       (rx/of #(assoc-in % [:workspace-local :transform] :move))
       (->> (rx/timer 1000)
            (rx/map (fn []
                      #(assoc-in % [:workspace-local :transform] nil)))
            (rx/take-until
             (rx/filter (ptk/type? ::trigger-bounding-box-cloaking) stream)))))))

(defn update-dimensions
  "Change size of shapes, from the sidebar options form
  (will ignore pixel snap)"
  ([ids attr value] (update-dimensions ids attr value nil))
  ([ids attr value {:keys [no-wasm?] :as options}]
   (assert (number? value))
   (assert (every? uuid? ids)
           "expected valid coll of uuids")
   (assert (contains? #{:width :height} attr)
           "expected valid attr")

   (ptk/reify ::update-dimensions
     ptk/WatchEvent
     (watch [_ state _]
       (let [page-id
             (or (get options :page-id)
                 (get state :current-page-id))

             objects
             (dwsh/lookup-changed-objects state page-id)

             modif-tree
             (dwm/build-modif-tree ids objects #(ctm/size-modifiers % {attr value}))]

         (if (and (features/active-feature? state "render-wasm/v1") (not no-wasm?))
           (rx/of (dwm/apply-wasm-modifiers modif-tree (assoc options :ignore-snap-pixel true)))

           (let [modif-tree (gm/set-objects-modifiers modif-tree objects)]
             (rx/of (dwm/apply-modifiers* objects modif-tree nil (assoc options :user-ids (set ids)))))))))))

(defn change-orientation
  "Change orientation of shapes, from the sidebar options form.
  Will ignore pixel snap used in the options side panel"
  [ids orientation]
  (dm/assert!
   "expected valid coll of uuids"
   (every? uuid? ids))
  (dm/assert!
   "expected valid orientation"
   (contains? #{:horiz :vert} orientation))

  (ptk/reify ::change-orientation
    ptk/UpdateEvent
    (update [_ state]
      (if (features/active-feature? state "render-wasm/v1")
        state
        (let [objects     (dsh/lookup-page-objects state)

              get-modifier
              (fn [shape] (ctm/change-orientation-modifiers shape orientation))

              modif-tree
              (-> (dwm/build-modif-tree ids objects get-modifier)
                  (gm/set-objects-modifiers objects))]

          (assoc state
                 :workspace-modifiers modif-tree
                 :workspace-modifiers-ids (set ids)))))

    ptk/WatchEvent
    (watch [_ state _]
      (if (features/active-feature? state "render-wasm/v1")
        (let [objects     (dsh/lookup-page-objects state)

              get-modifier
              (fn [shape] (ctm/change-orientation-modifiers shape orientation))

              modif-tree
              (-> (dwm/build-modif-tree ids objects get-modifier)
                  (gm/set-objects-modifiers objects))]
          (rx/of (dwm/apply-wasm-modifiers modif-tree)))

        (rx/of (dwm/apply-modifiers))))))

;; -- Rotate --------------------------------------------------------

(defn rotation-modifiers
  [angle shapes center]
  (into {}
        (comp
         (remove #(get % :blocked false))
         (filter #(:rotation (get editable-attrs (:type %))))
         (map #(vector (:id %) {:modifiers (ctm/rotation-modifiers % center angle)})))
        shapes))

(defn- scale-content-mode?
  "True while the scale content mode is active. In that mode resizes keep
   proportions so the sidebar can measure the applied scale factor, and a
   rotation would corrupt that measurement."
  [state]
  (contains? (:workspace-layout state) :scale-text))

(defn start-rotate
  "Enter mouse rotate mode, until mouse button is released.
   Disabled while the scale content mode is active."
  [shapes]
  (ptk/reify ::start-rotate
    ptk/UpdateEvent
    (update [_ state]
      (if (and (can-start-transform? state) (not (scale-content-mode? state)))
        (assoc-in state [:workspace-local :transform] :rotate)
        state))

    ptk/WatchEvent
    (watch [_ state stream]
      (if (or (scale-content-mode? state) (not (can-start-transform? state)))
        (rx/empty)
        (let [cancelled?      (volatile! false)
              stopper         (plk/gesture-stopper stream cancelled?)
              group           (gsh/shapes->rect shapes)
              group-center    (grc/rect->center group)
              initial-angle   (gpt/angle @ms/mouse-position group-center)

              calculate-angle
              (fn [pos mod? shift?]
                (let [angle (- (gpt/angle pos group-center) initial-angle)
                      angle (if (neg? angle) (+ 360 angle) angle)
                      angle (if (= angle 360)
                              0
                              angle)
                      angle (if mod?
                              (* (mth/floor (/ angle 45)) 45)
                              angle)
                      angle (if shift?
                              (* (mth/floor (/ angle 15)) 15)
                              angle)]
                  angle))

              angle-stream
              (->> ms/mouse-position
                   (rx/with-latest-from ms/mouse-position-mod ms/mouse-position-shift)
                   (rx/map
                    (fn [[pos mod? shift?]]
                      (calculate-angle pos mod? shift?)))
                   (rx/share))]

          (if (features/active-feature? state "render-wasm/v1")
            (rx/concat
             (rx/merge
              (->> angle-stream
                   (rx/sample mconst/rotation-sample-time)
                   (rx/map #(dwm/set-wasm-modifiers (rotation-modifiers % shapes group-center)
                                                    :ignore-snap-pixel true))
                   (rx/take-until stopper))
              (->> angle-stream
                   (rx/take-until stopper)
                   (rx/last)
                   (rx/filter (fn [_] (not @cancelled?)))
                   (rx/map #(dwm/apply-wasm-modifiers (rotation-modifiers % shapes group-center)
                                                      :ignore-snap-pixel true))))

             (rx/defer #(if @cancelled?
                          (rx/of (cancel-transform))
                          (rx/of (finish-transform)))))

            (let [emit-modifiers
                  (fn [angle] (dwm/set-rotation-modifiers angle shapes group-center))]
              ;; Throttle the live preview to limit re-renders; the trailing
              ;; rx/last applies the exact final frame.
              (rx/concat
               (rx/merge
                (->> angle-stream
                     (rx/sample mconst/rotation-sample-time)
                     (rx/map emit-modifiers)
                     (rx/take-until stopper))
                (->> angle-stream
                     (rx/take-until stopper)
                     (rx/last)
                     (rx/map emit-modifiers)))
               (rx/defer #(if @cancelled?
                            (rx/of (cancel-transform))
                            (rx/of (dwm/apply-modifiers)
                                   (finish-transform))))))))))))

(defn increase-rotation
  "Rotate shapes a fixed angle, from a keyboard action."
  ([ids rotation]
   (increase-rotation ids rotation nil))
  ([ids rotation {:keys [center delta?] :as params} & {:keys [no-wasm?] :as options}]
   (ptk/reify ::increase-rotation
     ptk/WatchEvent
     (watch [_ state _]
       (if (and (features/active-feature? state "render-wasm/v1") (not no-wasm?))
         (let [objects (dsh/lookup-page-objects state)

               get-modifier
               (fn [shape]
                 (let [delta  (if delta? rotation (- rotation (:rotation shape)))
                       center (or center (gsh/shape->center shape))]
                   (ctm/rotation-modifiers shape center delta)))

               modif-tree
               (dwm/build-modif-tree ids objects get-modifier)]

           (rx/of (dwm/apply-wasm-modifiers modif-tree
                                            :ignore-touched (:ignore-touched options)
                                            :ignore-snap-pixel true)))

         (let [page-id (or (:page-id options)
                           (:current-page-id state))
               objects (dsh/lookup-page-objects state page-id)
               shapes  (->> ids (map #(get objects %)))
               options (assoc options :page-id page-id)]
           (rx/concat
            (rx/of (dwm/set-delta-rotation-modifiers rotation shapes (assoc params :page-id page-id)))
            (rx/of (dwm/apply-modifiers options)))))))))

;; -- Move ----------------------------------------------------------

(declare start-move)
(declare start-move-duplicate)
(declare move-shapes-to-frame)
(declare get-displacement)

(defn start-move-selected
  "Enter mouse move mode, until mouse button is released."
  ([] (start-move-selected nil false))
  ([id shift?]
   (ptk/reify ::start-move-selected
     ptk/WatchEvent
     (watch [_ state stream]
       (when (can-start-transform? state)
         (let [initial  (deref ms/mouse-position)

               stopper (plk/gesture-stopper stream (volatile! false) {:interrupt? false})
               zoom    (get-in state [:workspace-local :zoom] 1)

               ;; We toggle the selection so we don't have to wait for the event
               selected
               (cond-> (dsh/lookup-selected state {:omit-blocked? true})
                 (some? id)
                 (d/toggle-selection id shift?))]

           ;; Take the first mouse position and start a move or a duplicate
           (when (or (d/not-empty? selected) (some? id))
             (->> ms/mouse-position
                  (rx/map #(gpt/to-vec initial %))
                  (rx/map #(gpt/length %))
                  (rx/filter #(> % (/ mconst/drag-threshold zoom)))
                  (rx/take 1)
                  (rx/with-latest-from ms/mouse-position-alt)
                  (rx/mapcat
                   (fn [[_ alt?]]
                     (rx/concat
                      (if (some? id)
                        (rx/of (dws/select-shape id shift?))
                        (rx/empty))

                      (if alt?
                        ;; When alt is down we start a duplicate+move
                        (rx/of (start-move-duplicate initial)
                               (dws/duplicate-selected false true))

                        ;; Otherwise just plain old move
                        (rx/of (start-move initial selected))))))
                  (rx/take-until stopper)))))))))

(defn- start-move-duplicate
  [from-position]
  (ptk/reify ::start-move-duplicate
    ptk/UpdateEvent
    (update [_ state]
      (if (can-start-transform? state)
        (-> state
            (assoc-in [:workspace-local :transform] :move)
            (assoc-in [:workspace-local :duplicate-move-started?] true))
        state))

    ptk/WatchEvent
    (watch [_ state stream]
      (when-not (dch/restore-edit-blocked? state (:current-file-id state))
        (->> (rx/merge
              (->> stream
                   (rx/filter (ptk/type? ::dws/duplicate-selected))
                   (rx/map #(start-move from-position nil true)))
              (->> stream
                   (rx/filter plk/cancel-gestures?)
                   (rx/map #(cancel-transform))))
             (rx/take 1)
             (rx/take-until (rx/filter #(or (ptk/type? ::dw/initialize-workspace %)
                                            (ptk/type? ::dw/finalize-workspace %))
                                       stream)))))))

(defn get-drop-cell
  [target-frame objects position]
  (if (features/active-feature? @st/state "render-wasm/v1")
    (do
      (wselect/use-shape target-frame)
      (let [cell (wasm.api/get-grid-coords position)]
        (when (not= cell [-1 -1]) cell)))
    (gslg/get-drop-cell target-frame objects position)))

(defn set-ghost-displacement
  [move-vector]
  (ptk/reify ::set-ghost-displacement
    ptk/EffectEvent
    (effect [_ _ _]
      (when-let [node (dom/get-element-by-class "ghost-outline")]
        (dom/set-property! node "transform" (gmt/translate-matrix move-vector))))))

(defn start-move
  ([from-position] (start-move from-position nil false))
  ([from-position ids] (start-move from-position ids false))
  ([from-position ids from-duplicate?]
   (ptk/reify ::start-move
     ptk/UpdateEvent
     (update [_ state]
       (if (can-start-transform? state)
         (assoc-in state [:workspace-local :transform] :move)
         state))

     ptk/WatchEvent
     (watch [_ state stream]
       (when (can-start-transform? state)
         (let [prev-cell-data (volatile! nil)
               page-id   (:current-page-id state)
               context   (dch/get-commit-context state (:current-file-id state))
               libraries (dsh/lookup-libraries state)
               objects   (dsh/lookup-page-objects state page-id)
               selected  (dsh/lookup-selected state {:omit-blocked? true})
               ids       (if (nil? ids) selected ids)
               shapes    (into []
                               (comp (map (d/getf objects))
                                     (remove #(let [parent (get objects (:parent-id %))]
                                                (and (ctk/in-component-copy? parent)
                                                     (ctl/any-layout? parent)))))
                               ids)

               duplicate-move-started? (get-in state [:workspace-local :duplicate-move-started?] false)

               cancelled? (volatile! false)
               stopper    (plk/gesture-stopper stream cancelled?)
               current?   (fn [_]
                            (and (not @cancelled?)
                                 (active-transform? @st/state page-id context)))
               layout     (get state :workspace-layout)
               zoom       (get-in state [:workspace-local :zoom] 1)
               focus      (:workspace-focus-selected state)

               exclude-frames
               (into #{}
                     (comp (mapcat #(cfh/get-children-ids-with-self objects %))
                           (filter (partial cfh/frame-shape? objects)))
                     selected)

               exclude-frames-siblings
               (into exclude-frames
                     (comp (mapcat (partial cfh/get-siblings-ids objects))
                           (filter (partial ctl/any-layout-immediate-child-id? objects)))
                     selected)

               ;; Frame lookups per pointer move only test frames that can be a target
               frames
               (ctst/get-frames objects)

               with-target-frames
               (fn [excluded]
                 (vary-meta objects assoc ::ctst/index-frames
                            (into [] (remove #(contains? excluded (:id %))) frames)))

               target-objects
               (with-target-frames exclude-frames)

               target-objects-siblings
               (with-target-frames exclude-frames-siblings)

               ;; An asset dragged from the sidebar starts its move before the
               ;; pointer has been over the viewport, with no position yet.
               position (->> ms/mouse-position
                             (rx/filter some?)
                             (rx/filter current?)
                             (rx/map #(gpt/to-vec from-position %)))

               snap-delta
               (rx/concat
                ;; We send the nil first so the stream is not waiting for the first value
                (rx/of nil)
                (->> position
                     ;; FIXME: performance throttle
                     (rx/throttle 20)
                     (rx/switch-map
                      (fn [pos]
                        (->> (snap/closest-snap-move page-id shapes objects layout zoom focus pos)
                             (rx/map #(array pos %)))))))]
           (if (empty? shapes)
             (rx/of (finish-transform))
             ;; Per-gesture caches: `shapes`/`objects`/`libraries` are
             ;; stable for the gesture, so build once and thread through.
             (let [parent-validation-cache
                   (ctn/parent-validation-cache objects shapes libraries)

                   subtree-ids-by-id
                   (into {}
                         (map (fn [id]
                                [id (cfh/get-children-ids-with-self objects id)]))
                         ids)

                   selection-rect-cache
                   (volatile! nil)

                   move-stream
                   (->> position
                        ;; We ask for the snap position but we continue even if the result is not available
                        (rx/with-latest-from snap-delta)

                        ;; We try to use the previous snap so we don't have to wait for the result of the new
                        (rx/map snap/correct-snap-point)

                        (rx/with-latest-from ms/mouse-position-mod)

                        (rx/map
                         (fn [[move-vector mod?]]
                           (let [position         (gpt/add from-position move-vector)
                                 target-frame     (if mod?
                                                    (ctst/top-nested-frame target-objects position)
                                                    (ctst/top-nested-frame target-objects-siblings position))
                                 [target-frame _] (ctn/find-valid-parent-and-frame-ids target-frame objects shapes false libraries parent-validation-cache)
                                 flex-layout?     (ctl/flex-layout? objects target-frame)
                                 grid-layout?     (ctl/grid-layout? objects target-frame)
                                 drop-index       (when flex-layout? (gslf/get-drop-index target-frame objects position))
                                 cell-data        (when (and grid-layout? (not mod?)) (get-drop-cell target-frame objects position))]
                             (array move-vector target-frame drop-index cell-data))))

                        (rx/take-until stopper)
                        (rx/share))

                   modifiers-stream
                   (->> move-stream
                        (rx/with-latest-from array/conj ms/mouse-position-shift)
                        (rx/tap
                         (fn [[_ _ _ cell-data _]]
                           (when (some? cell-data)
                             (vreset! prev-cell-data cell-data))))

                        (rx/map
                         (fn [[move-vector target-frame drop-index cell-data shift?]]
                           (let [cell-data (or cell-data @prev-cell-data)
                                 x-disp? (> (mth/abs (:x move-vector)) (mth/abs (:y move-vector)))
                                 [move-vector snap-ignore-axis]
                                 (cond
                                   (and shift? x-disp?)
                                   [(assoc move-vector :y 0) :y]

                                   shift?
                                   [(assoc move-vector :x 0) :x]

                                   :else
                                   [move-vector nil])]
                             [(-> (dwm/create-modif-tree ids (ctm/move-modifiers move-vector))
                                  (dwm/build-change-frame-modifiers objects selected target-frame drop-index cell-data))
                              snap-ignore-axis])))
                        (rx/share))]

               (if (features/active-feature? state "render-wasm/v1")
                 (let [duplicate-stopper
                       (->> ms/mouse-position-alt
                            (rx/mapcat
                             (fn [alt?]
                               (if (and alt? (not from-duplicate?))
                                 (rx/of true)
                                 (rx/empty)))))]
                   (rx/merge
                    (->> modifiers-stream
                         (rx/take-until duplicate-stopper)
                         ;; Sample at a fixed cadence to keep preview smooth. Unlike a throttle,
                         ;; this tends to avoid perceptible "jumps" while still capping WASM work.
                         (rx/sample mconst/move-sample-time)
                         (rx/filter current?)
                         (rx/map
                          (fn [[modifiers snap-ignore-axis]]
                            (dwm/set-wasm-modifiers modifiers
                                                    :snap-ignore-axis snap-ignore-axis
                                                    :subtree-ids-by-id subtree-ids-by-id
                                                    :selection-rect-cache selection-rect-cache))))

                    (->> move-stream
                         (rx/with-latest-from ms/mouse-position-alt)
                         (rx/filter (fn [[_ alt?]] alt?))
                         (rx/take 1)
                         (rx/mapcat
                          (fn [[_ alt?]]
                            (if (and (not from-duplicate?) alt?)
                              (rx/of (start-move-duplicate from-position)
                                     (dws/duplicate-selected false true))
                              (rx/empty)))))

                    ;; Last event will write the modifiers creating the changes
                    (->> move-stream
                         (rx/last)
                         (rx/take-until duplicate-stopper)
                         (rx/with-latest-from modifiers-stream)
                         (rx/mapcat
                          (fn [[[_ target-frame drop-index drop-cell] [modifiers snap-ignore-axis]]]
                            (let [undo-id (js/Symbol)]
                              (if-not (current? nil)
                                (rx/of (cancel-transform))
                                (rx/of
                                 (dwu/start-undo-transaction undo-id)
                                 (dwm/apply-wasm-modifiers modifiers
                                                           :snap-ignore-axis snap-ignore-axis
                                                           :undo-transation? false
                                                           :page-id page-id
                                                           ::dwsh/gesture-context context
                                                           :subtree-ids-by-id subtree-ids-by-id)
                                 (move-shapes-to-frame ids target-frame drop-index drop-cell)
                                 (finish-transform)
                                 (dwu/commit-undo-transaction undo-id)))))))))

                 (rx/merge
                  (->> modifiers-stream
                       ;; Throttle the live preview to limit re-renders.
                       (rx/sample mconst/move-sample-time)
                       (rx/filter current?)
                       (rx/map
                        (fn [[modifiers snap-ignore-axis]]
                          (dwm/set-modifiers modifiers false false {:snap-ignore-axis snap-ignore-axis}))))

                  (->> move-stream
                       (rx/with-latest-from ms/mouse-position-alt)
                       (rx/filter (fn [[_ alt?]] alt?))
                       (rx/take 1)
                       (rx/mapcat
                        (fn [[_ alt?]]
                          (if (and (not duplicate-move-started?) alt?)
                            (rx/of (start-move-duplicate from-position)
                                   (dws/duplicate-selected false true))
                            (rx/empty)))))

                  (->> move-stream
                       (rx/map (comp set-ghost-displacement first)))

                  ;; Last event will write the modifiers creating the changes
                  (->> move-stream
                       (rx/last)
                       (rx/with-latest-from modifiers-stream)
                       (rx/mapcat
                        (fn [[[_ target-frame drop-index drop-cell] [modifiers snap-ignore-axis]]]
                          (let [undo-id (js/Symbol)]
                            (if-not (current? nil)
                              (rx/of (cancel-transform))
                              (rx/of (dwu/start-undo-transaction undo-id)
                                     ;; Apply the exact final modifiers; the preview may drop the last frame.
                                     (dwm/set-modifiers modifiers false false {:snap-ignore-axis snap-ignore-axis})
                                     (dwm/apply-modifiers {:undo-transation? false
                                                           :page-id page-id
                                                           ::dwsh/gesture-context context})
                                     (move-shapes-to-frame ids target-frame drop-index drop-cell)
                                     (finish-transform)
                                     (dwu/commit-undo-transaction undo-id)))))))))))))))))

(def valid-directions
  #{:up :down :right :left})

(defn reorder-selected-layout-child
  [direction]
  (ptk/reify ::reorder-layout-child
    ptk/WatchEvent
    (watch [it state _]
      (let [selected (dsh/lookup-selected state {:omit-blocked? true})
            objects (dsh/lookup-page-objects state)
            page-id (:current-page-id state)

            get-move-to-index
            (fn [parent-id position]
              (let [parent (get objects parent-id)]
                (if (or (and (ctl/reverse? parent)
                             (or (= direction :left)
                                 (= direction :up)))
                        (and (not (ctl/reverse? parent))
                             (or (= direction :right)
                                 (= direction :down))))
                  (dec position)
                  (+ position 2))))

            move-flex-children
            (fn [changes parent-id children]
              (->> children
                   ;; Add the position to move the children
                   (map (fn [id]
                          (let [position (cfh/get-position-on-parent objects id)]
                            [id (get-move-to-index parent-id position)])))
                   (sort-by second >)
                   (reduce (fn [changes [child-id index]]
                             (pcb/change-parent changes parent-id [(get objects child-id)] index))
                           changes)))

            move-grid-children
            (fn [changes parent-id children]
              (let [parent (get objects parent-id)

                    key-prop (case direction
                               (:up :down) :row
                               (:right :left) :column)
                    key-comp (case direction
                               (:up :left) <
                               (:down :right) >)

                    {:keys [layout-grid-cells]}
                    (->> children
                         (remove #(ctk/in-component-copy-not-head? (get objects %)))
                         (keep #(ctl/get-cell-by-shape-id parent %))
                         (sort-by key-prop key-comp)
                         (reduce (fn [parent {:keys [id row column row-span column-span]}]
                                   (let [[next-row next-column]
                                         (case direction
                                           :up    [(dec row) column]
                                           :right [row (+ column column-span)]
                                           :down  [(+ row row-span) column]
                                           :left  [row (dec column)])
                                         next-cell (ctl/get-cell-by-position parent next-row next-column)]
                                     (cond-> parent
                                       (some? next-cell)
                                       (ctl/swap-shapes id (:id next-cell)))))
                                 parent))]
                (-> changes
                    (pcb/update-shapes
                     [(:id parent)]
                     (fn [shape]
                       (-> shape
                           (assoc :layout-grid-cells layout-grid-cells)
                           ;; We want the previous objects value
                           (ctl/assign-cells objects))))
                    (pcb/reorder-grid-children [(:id parent)]))))

            changes
            (->> selected
                 (group-by #(dm/get-in objects [% :parent-id]))
                 (reduce
                  (fn [changes [parent-id children]]
                    (cond-> changes
                      (ctl/flex-layout? objects parent-id)
                      (move-flex-children parent-id children)

                      (ctl/grid-layout? objects parent-id)
                      (move-grid-children parent-id children)))

                  (-> (pcb/empty-changes it page-id)
                      (pcb/with-objects objects))))

            undo-id (js/Symbol)]

        (rx/of
         (dwu/start-undo-transaction undo-id)
         (dch/commit-changes changes)
         (ptk/data-event :layout/update {:ids selected})
         (dwu/commit-undo-transaction undo-id))))))

(defn nudge-selected-shapes
  "Move shapes a fixed increment in one direction, from a keyboard action."
  [direction shift?]

  (let [same-event (js/Symbol "same-event")]
    (ptk/reify ::nudge-selected-shapes
      IDeref
      (-deref [_] direction)

      ptk/UpdateEvent
      (update [_ state]
        (if (and (can-start-transform? state)
                 (nil? (get state ::current-move-selected)))
          (-> state
              (assoc-in [:workspace-local :transform] :move)
              (assoc ::current-move-selected same-event))
          state))

      ptk/WatchEvent
      (watch [_ state stream]
        (when (= same-event (get state ::current-move-selected))
          (let [page-id     (:current-page-id state)
                context     (dch/get-commit-context state (:current-file-id state))
                options     {:page-id page-id
                             :ignore-snap-pixel true
                             ::dwsh/gesture-context context}
                wasm?       (features/active-feature? state "render-wasm/v1")
                cancelled?  (volatile! false)
                current?    (fn [_]
                              (and (not @cancelled?)
                                   (active-transform? @st/state page-id context)))
                selected    (dsh/lookup-selected state {:omit-blocked? true})
                nudge       (get-in state [:profile :props :nudge] {:big 10 :small 1})
                move-events (->> stream
                                 (rx/filter (ptk/type? ::nudge-selected-shapes))
                                 (rx/filter #(= direction (deref %))))

                idle
                (->> move-events
                     ;; We stop when there's been 1s without movement or after 250ms after a key-up.
                     (rx/switch-map #(rx/merge
                                      (rx/timer 1000)
                                      (->> stream
                                           (rx/filter kbd/keyboard-event?)
                                           (rx/filter kbd/key-up-event?)
                                           (rx/delay 250)))))

                stopper
                (rx/merge idle (transform-cancellation stream page-id context cancelled?))

                scale       (if shift? (gpt/point (or (:big nudge) 10)) (gpt/point (or (:small nudge) 1)))
                mov-vec     (gpt/multiply (get-displacement direction) scale)

                modif-stream
                (->> move-events
                     (rx/scan #(gpt/add %1 mov-vec) (gpt/point 0 0))
                     (rx/map #(dwm/create-modif-tree selected (ctm/move-modifiers %)))
                     (rx/take-until stopper))]

            (rx/concat
             (rx/merge
              (->> modif-stream
                   ;; Sample at a fixed cadence to cap re-renders.
                   (rx/sample mconst/move-sample-time)
                   (rx/filter current?)
                   (rx/map #(if wasm?
                              (dwm/set-wasm-modifiers % {:ignore-snap-pixel true})
                              (dwm/set-modifiers % false true))))
              (->> modif-stream
                   ;; Commit the last value, not the last render sample.
                   (rx/last)
                   (rx/filter current?)
                   (rx/mapcat (fn [modifiers]
                                (if wasm?
                                  (rx/of (dwm/apply-wasm-modifiers modifiers options))
                                  (rx/of (dwm/set-modifiers modifiers false true)
                                         (dwm/apply-modifiers options))))))
              (rx/of (nudge-selected-shapes direction shift?)))
             (rx/defer #(rx/of (if (current? nil)
                                 (finish-transform)
                                 (cancel-transform)))))))))))

(defn move-selected
  "Move shapes a fixed increment in one direction, from a keyboard action."
  [direction shift?]

  (assert (contains? valid-directions direction))
  (assert (boolean? shift?))

  (ptk/reify ::move-selected
    ptk/WatchEvent
    (watch [_ state _]
      (when (can-start-transform? state)
        (let [objects         (dsh/lookup-page-objects state)
              selected        (dsh/lookup-selected state {:omit-blocked? true})
              selected-shapes (map (d/getf objects) selected)]
          (if (every? #(and (ctl/any-layout-immediate-child? objects %)
                            (not (ctl/position-absolute? %)))
                      selected-shapes)
            (rx/of (reorder-selected-layout-child direction))
            (rx/of (nudge-selected-shapes direction shift?))))))))

(defn- calculate-delta
  [position bbox relative-to]
  (let [current  (gpt/point (:x bbox) (:y bbox))
        position (gpt/point (or (some-> (:x position) (+ (dm/get-prop relative-to :x)))
                                (:x bbox))
                            (or (some-> (:y position) (+ (dm/get-prop relative-to :y)))
                                (:y bbox)))]
    (gpt/subtract position current)))

(defn update-position
  "Move shapes to a new position. It will resolve to the current frame
  of the shape, unless given the absolute option. In this case it will
  resolve to the root frame of the page.

  The position is a map that can have a partial position (it means it
  can receive {:x 10}."
  ([id position] (update-position id position nil))
  ([id position {:keys [no-wasm?] :as options}]
   (assert (uuid? id) "expected a valid uuid for `id`")
   (assert (map? position) "expected a valid map for `position`")

   (ptk/reify ::update-position
     ptk/WatchEvent
     (watch [_ state _]
       (let [page-id   (or (get options :page-id)
                           (get state :current-page-id))
             objects   (dsh/lookup-page-objects state page-id)
             shape     (get objects id)

             bbox      (-> shape :points grc/points->rect)
             frame     (if (:absolute? options)
                         (cfh/get-frame objects)
                         (cfh/get-parent-frame objects shape))

             delta     (calculate-delta position bbox frame)
             modifiers (dwm/create-modif-tree [id] (ctm/move-modifiers delta))
             apply-opts
             (assoc (select-keys options [:revision-tags :revision-undo-group])
                    :ignore-constraints false
                    :ignore-touched (:ignore-touched options)
                    :ignore-snap-pixel true)]

         (if (and (features/active-feature? state "render-wasm/v1") (not no-wasm?))
           (rx/of (dwm/apply-wasm-modifiers modifiers apply-opts))

           (rx/of (dwm/apply-modifiers (assoc apply-opts :modifiers modifiers :page-id page-id)))))))))

;; -- Sidebar measures transform coalescing ----------------------------

;; The sidebar measures panel numeric inputs emit one event per DOM
;; gesture tick (held arrow keys, mouse wheel, scrub drags). Committing
;; each tick would run a full `apply-modifiers` per DOM event and starve
;; the renderer (React error #185). The events in this section coalesce
;; those bursts at the data layer: the first event of a burst commits
;; immediately (leading edge, so single edits stay synchronous), further
;; ticks commit at most once per `mconst/sidebar-transform-sample-time`
;; (throttle), and a trailing debounced flush guarantees the exact final
;; value lands. All payloads are absolute values, so keeping only the
;; latest queued value per shape/attribute is lossless.

(defn- sidebar-commit-events
  "Build the real commit events for a drained pending entry of `kind`,
  skipping shapes that no longer exist on the queued page."
  [state kind entry]
  (let [options  (:options entry)
        page-id  (or (:page-id options) (:current-page-id state))
        objects  (dsh/lookup-page-objects state page-id)
        options  (assoc options :page-id page-id)
        live-ids (fn [ids] (into [] (filter #(contains? objects %)) ids))]
    (case kind
      ::positions
      (keep (fn [[id position]]
              (when (contains? objects id)
                (update-position id position options)))
            (:positions entry))

      ::dimensions
      (let [ids (live-ids (:ids entry))]
        (when (seq ids)
          (map (fn [[attr value]]
                 (update-dimensions ids attr value options))
               (:values entry))))

      ::rotation
      (let [ids (live-ids (:ids entry))]
        (when (seq ids)
          [(increase-rotation ids (:value entry) nil :page-id page-id)])))))

(defn- flush-sidebar-transforms
  "Internal: atomically drain the pending sidebar transform payloads and
  emit their commit events. No-op when nothing is pending."
  []
  (ptk/reify ::flush-sidebar-transforms
    ptk/UpdateEvent
    (update [_ state]
      (let [pending (::pending-sidebar-transforms state)]
        (-> state
            (dissoc ::pending-sidebar-transforms)
            (assoc ::flushing-sidebar-transforms pending))))

    ptk/WatchEvent
    (watch [_ state _]
      (let [pending (::flushing-sidebar-transforms state)]
        (rx/concat
         (if (empty? pending)
           (rx/empty)
           (->> pending
                (mapcat (fn [[kind entry]] (sidebar-commit-events state kind entry)))
                (rx/from)))
         (rx/of (fn [state] (dissoc state ::flushing-sidebar-transforms))))))))

(defn- queue-sidebar-transform
  "Internal: accumulate the latest payload of `kind` with `update-entry`
  (a fn from the previous pending entry to the new one).

  The very first queued event of the workspace session also installs the
  drain stream that commits pending payloads: a leading flush for the
  first event, at most one flush per
  `mconst/sidebar-transform-sample-time` while a burst is ongoing
  (throttle), and a trailing flush (debounce) that guarantees the exact
  final value lands. The drain stream lives until the workspace is
  finalized, so subsequent bursts reuse it."
  [kind update-entry]
  (let [cur-event (js/Symbol)]
    (ptk/reify ::queue-sidebar-transform
      ptk/UpdateEvent
      (update [_ state]
        (let [state (update-in state [::pending-sidebar-transforms kind]
                               (fn [entry] (update-entry (or entry {}))))]
          (if (nil? (::sidebar-transform-drain state))
            (assoc state ::sidebar-transform-drain cur-event)
            state)))

      ptk/WatchEvent
      (watch [_ state stream]
        (if (= cur-event (::sidebar-transform-drain state))
          (let [stopper (->> stream (rx/filter (ptk/type? :app.main.data.workspace/finalize)))]
            (rx/merge
             ;; Leading edge: commit the payload this first event queued.
             (rx/of (flush-sidebar-transforms))
             ;; At most one commit per window while a burst is ongoing.
             (->> stream
                  (rx/filter (ptk/type? ::queue-sidebar-transform))
                  (rx/throttle mconst/sidebar-transform-sample-time)
                  (rx/map (fn [_] (flush-sidebar-transforms)))
                  (rx/take-until stopper))
             ;; Trailing edge: guarantee the exact final value lands.
             (->> stream
                  (rx/filter (ptk/type? ::queue-sidebar-transform))
                  (rx/debounce mconst/sidebar-transform-sample-time)
                  (rx/map (fn [_] (flush-sidebar-transforms)))
                  (rx/take-until stopper))))
          (rx/empty))))))

(defn update-positions
  "Move multiple shapes to a new position, from the sidebar options form.

  Burst-coalesced (see `queue-sidebar-transform`): rapid successive calls
  from the sidebar numeric inputs commit at most once per
  `mconst/sidebar-transform-sample-time`, and the trailing flush commits
  the exact final position. A single call still commits synchronously."
  ([ids position] (update-positions ids position nil))
  ([ids position options]
   (assert (every? uuid? ids)
           "expected valid coll of uuids")
   (assert (map? position) "expected a valid map for `position`")
   (queue-sidebar-transform
    ::positions
    (fn [entry]
      (-> entry
          (update :positions
                  (fn [positions]
                    (reduce (fn [positions id]
                              (update positions id merge position))
                            (or positions {})
                            ids)))
          (assoc :options options))))))

(defn update-dimensions-coalesced
  "Like `update-dimensions`, but burst-coalesced (see
  `queue-sidebar-transform`); used by the sidebar measures panel numeric
  inputs. The latest queued value per attribute wins."
  ([ids attr value] (update-dimensions-coalesced ids attr value nil))
  ([ids attr value options]
   (assert (number? value))
   (assert (every? uuid? ids)
           "expected valid coll of uuids")
   (assert (contains? #{:width :height} attr)
           "expected valid attr")
   (queue-sidebar-transform
    ::dimensions
    (fn [entry]
      (-> entry
          (assoc-in [:values attr] value)
          (assoc :ids ids :options options))))))

(defn increase-rotation-coalesced
  "Like `increase-rotation` with an absolute rotation value, but
  burst-coalesced (see `queue-sidebar-transform`); used by the sidebar
  measures panel rotation input. The latest queued absolute value wins;
  the delta is recomputed from the current rotation when the burst
  commits."
  [ids rotation]
  (assert (every? uuid? ids)
          "expected valid coll of uuids")
  (assert (number? rotation))
  (queue-sidebar-transform
   ::rotation
   (fn [entry]
     (assoc entry :value rotation :ids ids :options nil))))

(defn position-shapes
  [shapes]
  (ptk/reify ::position-shapes
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects (dsh/lookup-page-objects state)
            shapes  (d/index-by :id shapes)

            modif-tree
            (dwm/build-modif-tree
             (keys shapes)
             objects
             (fn [cshape]
               (let [oshape (get shapes (:id cshape))
                     cpos   (-> cshape :points first gpt/point)
                     opos   (-> oshape :points first gpt/point)]
                 (ctm/move-modifiers (gpt/subtract opos cpos)))))]

        (if (features/active-feature? state "render-wasm/v1")
          (rx/of (dwm/apply-wasm-modifiers modif-tree
                                           {:ignore-constraints false
                                            :ignore-snap-pixel true}))

          (rx/of (dwm/apply-modifiers {:modifiers modif-tree
                                       :ignore-constraints false
                                       :ignore-snap-pixel true})))))))

(defn- cleanup-invalid-moving-shapes [ids objects frame-id]
  (let [lookup   (d/getf objects)
        frame   (get objects frame-id)
        layout?  (:layout frame)

        shapes (->> ids
                    set
                    (cfh/clean-loops objects)
                    (keep lookup)
                    ;;remove shapes inside copies, because we can't change the structure of copies
                    (remove #(ctk/in-component-copy? (get objects (:parent-id %))))
                    ;; remove absolute shapes that won't change parent
                    (remove #(and (ctl/position-absolute? %) (= frame-id (:parent-id %)))))

        shapes
        (cond->> shapes
          (not layout?)
          (remove #(= (:frame-id %) frame-id))

          layout?
          (remove #(and (= (:frame-id %) frame-id)
                        (not= (:parent-id %) frame-id))))]
    (map :id shapes)))

(defn move-shapes-to-frame
  [ids frame-id drop-index cell]
  (ptk/reify ::move-shapes-to-frame
    ptk/WatchEvent
    (watch [it state _]
      (let [page-id (:current-page-id state)
            objects (dsh/lookup-page-objects state page-id)
            data    (dsh/lookup-file-data state)
            ids     (cleanup-invalid-moving-shapes ids objects frame-id)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-page-id page-id)
                        (pcb/with-objects objects)
                        (pcb/with-library-data data)
                        (cls/generate-relocate
                         frame-id
                         drop-index
                         ids
                         :cell cell))

            add-component-to-variant? (and
                                       ;; Any of the shapes is a head
                                       (some (comp ctk/instance-head? objects) ids)
                                       ;; Any ancestor of the destination parent is a variant
                                       (->> (cfh/get-parents-with-self objects frame-id)
                                            (some ctk/is-variant?)))
            add-new-variant? (and
                              ;; The parent is a variant container
                              (-> frame-id objects ctk/is-variant-container?)
                              ;; Any of the shapes is a main instance
                              (some (comp ctk/main-instance? objects) ids))]

        (rx/concat
         (let [shapes  (mapv #(get objects %) ids)
               moved-count (count (filter #(not= (:parent-id %) frame-id) shapes))
               emit-layout-event? (and (cfh/has-layout? objects frame-id)
                                       (pos? moved-count))]
           (when emit-layout-event?
             (rx/of (ev/event {::ev/name "layout-add-element"
                               ::ev/origin "workspace:move-shapes-to-frame"
                               :element-type (cfh/get-selected-type objects ids)
                               :moved moved-count}))))

         ;; Shapes that already belong to the frame leave nothing to move.
         ;; The copy sync is computed only here, so a no-op move inside a
         ;; main does not sync every copy for a commit that is thrown away.
         (when (and (some? frame-id) (seq ids))
           (let [{:keys [changes layout-ids follow-up]}
                 (dwmp/propagate-main-changes state changes page-id)
                 all-layout-ids (-> #{}
                                    (into (filter (partial cfh/has-layout? objects))
                                          (cons frame-id (map #(dm/get-in objects [% :parent-id]) ids)))
                                    (into layout-ids))]
             (rx/of
              (dwmp/commit-with-follow-up
               changes
               (fn [commit]
                 (rx/concat
                  (follow-up commit)
                  (rx/of (dwc/expand-collapse frame-id)
                         (when (seq all-layout-ids)
                           (dwmp/layout-update commit {:page-id page-id :ids all-layout-ids})))))))))
         (when add-component-to-variant?
           (rx/of (ev/event {::ev/name "add-component-to-variant"})))
         (when add-new-variant?
           (rx/of (ev/event {::ev/name "add-new-variant"
                             ::ev/origin "workspace:move-shapes-to-frame"}))))))))

(defn- get-displacement
  "Retrieve the correct displacement delta point for the
  provided direction speed and distances thresholds."
  [direction]
  (case direction
    :up (gpt/point 0 (- 1))
    :down (gpt/point 0 1)
    :left (gpt/point (- 1) 0)
    :right (gpt/point 1 0)))


;; -- Flip ----------------------------------------------------------


(defn flip-horizontal-selected
  ([]
   (flip-horizontal-selected nil))
  ([ids]
   (ptk/reify ::flip-horizontal-selected
     ptk/WatchEvent
     (watch [_ state _]
       (let [objects   (dsh/lookup-page-objects state)
             selected  (or ids (dsh/lookup-selected state {:omit-blocked? true}))
             shapes    (->> selected
                            (map (d/getf objects))
                            (remove ctk/is-variant-container?))
             selected  (->> shapes (map :id))
             selrect   (gsh/shapes->rect shapes)
             center    (grc/rect->center selrect)
             modifiers (dwm/create-modif-tree selected (ctm/resize-modifiers (gpt/point -1.0 1.0) center))]

         (if (features/active-feature? state "render-wasm/v1")
           (rx/of (dwm/apply-wasm-modifiers modifiers {:ignore-snap-pixel true}))
           (rx/of (dwm/apply-modifiers {:modifiers modifiers :ignore-snap-pixel true}))))))))

(defn flip-vertical-selected
  ([]
   (flip-vertical-selected nil))
  ([ids]
   (ptk/reify ::flip-vertical-selected
     ptk/WatchEvent
     (watch [_ state _]
       (let [objects   (dsh/lookup-page-objects state)
             selected  (or ids (dsh/lookup-selected state {:omit-blocked? true}))
             shapes    (->> selected
                            (map #(get objects %))
                            (remove ctk/is-variant-container?))
             selected  (->> shapes (map :id))
             selrect   (gsh/shapes->rect shapes)
             center    (grc/rect->center selrect)
             modifiers (dwm/create-modif-tree selected (ctm/resize-modifiers (gpt/point 1.0 -1.0) center))]
         (if (features/active-feature? state "render-wasm/v1")
           (rx/of (dwm/apply-wasm-modifiers modifiers {:ignore-snap-pixel true}))
           (rx/of (dwm/apply-modifiers {:modifiers modifiers :ignore-snap-pixel true}))))))))

;; -- Scale ---------------------------------------------------------

(defn- anchor->point
  "Returns the point of `rect` selected by `anchor`, a
  `[horizontal vertical]` pair. Horizontal is one of `:left`, `:center`
  or `:right`; vertical is one of `:top`, `:center` or `:bottom`."
  [rect [h v]]
  (let [{:keys [x y width height]} rect]
    (gpt/point (case h
                 :left x
                 :right (+ x width)
                 (+ x (/ width 2)))
               (case v
                 :top y
                 :bottom (+ y height)
                 (+ y (/ height 2))))))

(defn scale-selected
  "Scales the selected shapes and their content (strokes, texts,
  shadows...) by `factor`, keeping the `anchor` point of the selection
  bounds in place. Behaves like a resize in the scale content mode:
  constraints are ignored."
  [factor anchor]
  (dm/assert!
   "expected a positive scale factor"
   (and (number? factor) (pos? factor)))

  (ptk/reify ::scale-selected
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects (dsh/lookup-page-objects state)
            shapes  (->> (dsh/lookup-selected state {:omit-blocked? true})
                         (map (d/getf objects))
                         (remove ctk/is-variant-container?))]
        (if (or (empty? shapes) (mth/close? factor 1))
          (rx/empty)
          (let [ids       (map :id shapes)
                origin    (anchor->point (gsh/shapes->rect shapes) anchor)
                scalev    (gpt/point factor factor)

                modifier
                (fn [shape]
                  (let [grow-type     (get shape :grow-type)
                        new-grow-type (when (cfh/text-shape? shape)
                                        (ctm/next-grow-type grow-type scalev))]
                    (cond-> (ctm/resize-modifiers scalev origin)
                      :always
                      (ctm/scale-content factor)

                      (and (some? new-grow-type) (not= new-grow-type grow-type))
                      (ctm/change-property :grow-type new-grow-type))))

                modif-tree (dwm/build-modif-tree ids objects modifier)]

            (if (features/active-feature? state "render-wasm/v1")
              (rx/of (dwm/apply-wasm-modifiers modif-tree
                                               :ignore-constraints true
                                               :ignore-snap-pixel true))
              (rx/of (dwm/apply-modifiers {:modifiers modif-tree
                                           :ignore-constraints true
                                           :ignore-snap-pixel true})))))))))

(defn fit-layout-modifiers
  [objects frame]
  ;; Set temporaly the auto flag and calculate a reflow to resize and position.
  ;; Only the fill children that the hug would collapse are fixed in the
  ;; temporary objects, so they keep their current size.
  (let [objects
        (-> objects
            (assoc-in [(:id frame) :layout-item-h-sizing] :auto)
            (assoc-in [(:id frame) :layout-item-v-sizing] :auto))

        fix-child
        (if (ctl/flex-layout? frame)
          (partial ctl/fix-child-sizing objects {})
          ctl/toggle-fix-if-auto)

        objects
        (->> (:shapes frame)
             (reduce #(update %1 %2 fix-child) objects))]
    (gm/set-objects-modifiers {(:id frame) {:modifiers (ctm/reflow-modifiers)}} objects)))

(defn selected-fit-content
  []
  (ptk/reify ::selected-fit-content
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects    (dsh/lookup-page-objects state)
            selected   (dsh/lookup-selected state)
            undo-group (uuid/next)

            modifiers
            (->> selected
                 (map (d/getf objects))
                 (filter cfh/frame-shape?)
                 (reduce
                  (fn [modifiers frame]
                    (if (ctl/any-layout? frame)
                      (merge modifiers (fit-layout-modifiers objects frame))
                      (let [new-modif (gsh/fit-frame-modifiers objects frame)]
                        (cond-> modifiers
                          (some? new-modif)
                          (assoc (:id frame) {:modifiers new-modif})))))
                  {}))]
        (if (features/active-feature? state "render-wasm/v1")
          (rx/of (dwm/apply-wasm-modifiers modifiers {:undo-group undo-group}))
          (rx/of (dwm/apply-modifiers {:modifiers modifiers :undo-group undo-group})))))))

(defn resize-text-editor
  [id {:keys [width height]}]
  (ptk/reify ::resize-text-editor
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects (dsh/lookup-page-objects state)
            shape   (get objects id)

            resize-v
            (gpt/point
             (/ width (-> shape :selrect :width))
             (/ height (-> shape :selrect :height)))

            origin
            (first (:points shape))

            modifiers
            {id
             {:modifiers
              (ctm/resize-modifiers
               resize-v
               origin
               (:transform shape (gmt/matrix))
               (:transform-inverse shape (gmt/matrix)))}}]
        (rx/of (dwm/set-wasm-modifiers modifiers))))))
