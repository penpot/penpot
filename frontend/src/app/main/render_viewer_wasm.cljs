;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.render-viewer-wasm
  "WASM offscreen rendering for the shared viewer (snapshot + fixed-scroll)."
  (:require
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.render-wasm.api.select :as wselect]
   [app.common.render-wasm.wasm :as wasm]
   [app.render-wasm.api :as wasm.api]
   [app.util.dom :as dom]
   [app.util.timers :as ts]
   [app.util.webapi :as webapi]
   [goog.events :as events]
   [promesa.core :as p]
   [rumext.v2 :as mf]))

;; The WASM module is a single global instance; serialize offscreen work.
(defonce ^:private wasm-render-queue (atom (p/resolved nil)))

(defn- enqueue-wasm-render!
  [task]
  (let [next-p (-> @wasm-render-queue
                   (p/handle (fn [_ _] (task))))]
    (reset! wasm-render-queue (p/handle next-p (fn [_ _] nil)))
    next-p))

(defonce ^:private viewer-snapshot
  (atom {:os-canvas nil
         :page-key  nil
         :canvas-w  0
         :canvas-h  0
         :dpr       1}))

(defn- reset-viewer-snapshot! []
  (reset! viewer-snapshot
          {:os-canvas nil
           :page-key nil
           :canvas-w 0
           :canvas-h 0
           :dpr 1}))

(defn release-viewer-renderer
  "Releases the renderer while the viewer owns its canvas."
  []
  (let [{:keys [os-canvas cancel]} @viewer-snapshot]
    (reset-viewer-snapshot!)
    (try
      (when (and (some? os-canvas) (identical? os-canvas wasm/canvas))
        (reset! wasm/disable-request-render? false)
        (wasm.api/clear-canvas))
      (finally
        (when cancel (cancel))))))

(defn release-viewer-viewport
  "Releases the renderer for the onscreen viewer."
  []
  (when (:page-key @viewer-snapshot)
    (release-viewer-renderer)))

(defn- open-viewer-canvas
  [width height]
  (release-viewer-renderer)
  (when (nil? wasm/canvas)
    (let [canvas (js/OffscreenCanvas. width height)]
      (try
        (when (wasm.api/init-canvas-context canvas)
          (reset! viewer-snapshot {:os-canvas canvas})
          canvas)
        (catch :default cause
          (when (identical? canvas wasm/canvas)
            (wasm.api/clear-canvas))
          (throw cause))))))

(defn with-temporary-renderer
  "Runs one viewer job in the render queue and releases its canvas on completion.
   The job receives the canvas and a predicate for whether it still owns it."
  [width height current? task]
  (enqueue-wasm-render!
   (fn []
     (when (current?)
       (when-let [canvas (open-viewer-canvas width height)]
         (let [stopped (p/deferred)
               active? #(and (current?) (identical? canvas wasm/canvas))
               work    (p/then (p/resolved nil)
                               (fn [_]
                                 (when (active?)
                                   (task canvas active?))))]
           (swap! viewer-snapshot assoc :cancel #(p/resolve! stopped nil))
           (-> (p/race [work stopped])
               (p/finally (fn [_ _]
                            (when (identical? canvas (:os-canvas @viewer-snapshot))
                              (release-viewer-renderer)))))))))))

(defn- draw-bitmap!
  "Blit the rendered OffscreenCanvas onto the visible 2D `canvas`. Firefox+NVIDIA
  can't `drawImage` a managed OffscreenCanvas directly (yields transparent
  pixels), but `drawImage` of an `ImageBitmap` works — so go through
  `createImageBitmap` (GPU-side, correct orientation, no CPU readback)."
  [canvas os-canvas object-id vis-w vis-h]
  (-> (js/createImageBitmap os-canvas)
      (p/then
       (fn [bitmap]
         (p/create
          (fn [resolve reject]
            (ts/raf
             (fn []
               (try
                 (resolve
                  (when (.-isConnected ^js canvas)
                    (let [ctx2d (.getContext canvas "2d")]
                      (.clearRect ctx2d 0 0 vis-w vis-h)
                      (.drawImage ctx2d bitmap 0 0 vis-w vis-h)
                      (dom/set-attribute! canvas "id" (str "screenshot-" object-id))
                      true)))
                 (catch :default cause
                   (reject cause))
                 (finally
                   (.close bitmap)))))))))
      (p/catch
       (fn [cause]
         (ts/schedule
          (fn []
            (ex/raise :type :wasm-error
                      :code :viewer-canvas-failed
                      :hint "Viewer canvas failed"
                      :cause cause)))
         nil))))

(defn- viewer-disable-wasm-ui-overlay!
  "Workspace WASM UI (rulers + rounded viewport frame) is composited in
  `present_frame`; the viewer must not show that chrome."
  []
  (wasm.api/set-rulers-frame-visible! false)
  (wasm.api/set-rulers-visible! false))

(defn- viewer-apply-layer-mask!
  [include-ids clear-fills-ids]
  (wasm.api/clear-render-include-filter!)
  (when (seq include-ids)
    (wasm.api/set-render-include-filter! include-ids))
  (doseq [id clear-fills-ids]
    (wselect/use-shape id)
    (wasm.api/clear-shape-fills!)))

(defn- viewer-restore-layer-mask!
  [page-objects clear-fills-ids]
  (wasm.api/clear-render-include-filter!)
  (doseq [id clear-fills-ids]
    (wselect/use-shape id)
    (wasm.api/set-shape-fills id (get-in page-objects [id :fills] []) false)))

(defn- viewer-do-render!
  [page-objects canvas os-canvas object-id vis-w vis-h scale size
   include-ids clear-fills-ids finish]
  (viewer-disable-wasm-ui-overlay!)
  (viewer-apply-layer-mask! include-ids clear-fills-ids)
  (wasm.api/set-viewer-viewport! scale size)
  (wasm.api/render-sync-shape object-id)
  (viewer-restore-layer-mask! page-objects clear-fills-ids)
  (p/finally (draw-bitmap! canvas os-canvas object-id vis-w vis-h)
             (fn [_ _] (finish))))

(defn- render-to-canvas*
  [objects canvas os-canvas active? bounds scale object-id]
  (p/create
   (fn [resolve reject]
     (reset! wasm/disable-request-render? true)
     (wasm.api/initialize-viewport
      objects scale bounds
      :background-opacity 0
      :force-sync true
      :on-render
      (fn []
        (try
          (if (active?)
            (do
              (viewer-disable-wasm-ui-overlay!)
              (wasm.api/render-sync-shape object-id)
              (p/then (draw-bitmap! canvas os-canvas object-id (.-width canvas) (.-height canvas))
                      resolve))
            (resolve nil))
          (catch :default cause
            (reject cause))))))))

(defn render-to-canvas
  "Renders one shape into a canvas through the viewer's render queue."
  [objects ^js canvas bounds scale object-id on-render]
  (-> (with-temporary-renderer (.-width canvas) (.-height canvas) #(.-isConnected canvas)
        (fn [os-canvas active?]
          (render-to-canvas* objects canvas os-canvas active?
                             bounds scale object-id)))
      (p/catch (fn [cause]
                 (js/console.error "Error rendering the canvas:" cause)))
      (p/then (fn [drawn?]
                (when (and drawn? (.-isConnected canvas) (fn? on-render))
                  (on-render))))))

(defn- render-viewer-frame*
  [page-key page-objects canvas size scale object-id
   {:keys [include-ids clear-fills-ids] :or {clear-fills-ids #{}}}]
  (p/create
   (fn [resolve _reject]
     (let [prev-disable @wasm/disable-request-render?
           finished?    (volatile! false)
           finish       (fn finish []
                          (when-not @finished?
                            (vreset! finished? true)
                            (when (identical? finish (:cancel @viewer-snapshot))
                              (swap! viewer-snapshot dissoc :cancel))
                            (reset! wasm/disable-request-render? prev-disable)
                            (resolve nil)))
           failed       (fn [cause]
                          (js/console.error "viewer-snapshot: render error" cause)
                          (finish))
           vis-w        (.-width canvas)
           vis-h        (.-height canvas)
           dpr          (wasm.api/get-dpr)
           snap         @viewer-snapshot
           same-page?   (and (some? page-key) (identical? page-key (:page-key snap)))
           same-size?   (and (= vis-w (:canvas-w snap))
                             (= vis-h (:canvas-h snap))
                             (= dpr (:dpr snap)))
           os           (:os-canvas snap)
           do-render!   (fn [os-canvas]
                          (try
                            (if (and (identical? os-canvas wasm/canvas)
                                     (.-isConnected ^js canvas))
                              (viewer-do-render! page-objects canvas os-canvas object-id
                                                 vis-w vis-h scale size include-ids
                                                 clear-fills-ids finish)
                              (finish))
                            (catch :default cause
                              (failed cause))))]

       (reset! wasm/disable-request-render? true)

       (try
         (if (and same-page?
                  (wasm.api/initialized?)
                  (identical? os wasm/canvas))
           (do
             (swap! viewer-snapshot assoc :cancel finish)
             (when-not same-size?
               (wasm.api/resize-offscreen-canvas! os vis-w vis-h)
               (swap! viewer-snapshot assoc :canvas-w vis-w :canvas-h vis-h :dpr dpr))
             (do-render! os))
           (if-let [os-canvas (open-viewer-canvas vis-w vis-h)]
             (do
               (reset! wasm/disable-request-render? true)
               (swap! viewer-snapshot assoc
                      :page-key page-key :canvas-w vis-w :canvas-h vis-h :dpr dpr :cancel finish)
               (wasm.api/initialize-viewport
                page-objects scale size
                :background-opacity 0
                :force-sync true
                :on-render #(do-render! os-canvas)))
             (finish)))
         (catch :default cause
           (failed cause)))))))

(defn- use-fixed-scroll-sync!
  [enabled? layer-ref]
  (mf/use-layout-effect
   (mf/deps enabled?)
   (fn []
     (when enabled?
       (let [section (dom/get-element "viewer-section")
             sync!
             (fn []
               (when-let [layer (mf/ref-val layer-ref)]
                 (dom/set-style! layer "transform"
                                 (dm/str "translate("
                                         (or (dom/get-h-scroll-pos section) 0) "px, "
                                         (or (dom/get-scroll-pos section) 0) "px)"))))]
         (when section
           (sync!)
           (let [key (events/listen section "scroll" (fn [_] (sync!)))]
             #(events/unlistenByKey key))))))))

(defn- use-viewer-dpr-key
  "Bump a counter when browser zoom changes devicePixelRatio so WASM canvases
  are resized like the workspace viewport."
  []
  (let [dpr-key (mf/use-state 0)]
    (mf/use-effect
     (mf/deps [])
     (fn []
       (webapi/on-dpr-change (fn [_] (swap! dpr-key inc)))))
    @dpr-key))

(defn- use-viewer-wasm-layers!
  [page-id page-objects size scale frame-id not-fixed-ref fixed-ref
   not-fixed-include-ids fixed-include-ids fixed-clear-fills-ids delta dpr-key]
  ;; The hot-areas SVG shifts every object by `-(size + delta)` so the frame
  ;; `selrect` lands flush against the overlay snap side, ignoring the extra
  ;; padding reserved for shadows/blur/strokes. Bake the same `delta` into the
  ;; WASM view origin so the rendered canvas aligns with that SVG (otherwise it
  ;; appears offset by the shadow margin).
  (let [render-size (-> size
                        (update :x + (:x delta 0))
                        (update :y + (:y delta 0)))]
    (mf/use-layout-effect
     (mf/deps page-id page-objects render-size scale frame-id dpr-key
              not-fixed-include-ids fixed-include-ids fixed-clear-fills-ids)
     (fn []
       (when (get page-objects frame-id)
         (->> @wasm.api/module
              (p/fmap
               (fn [ready?]
                 (when ready?
                   (let [not-fixed-canvas (mf/ref-val not-fixed-ref)
                         fixed-canvas     (mf/ref-val fixed-ref)
                         passes
                         (cond-> []
                           not-fixed-canvas
                           (conj {:canvas not-fixed-canvas
                                  :opts   (cond-> {}
                                            (seq not-fixed-include-ids)
                                            (assoc :include-ids not-fixed-include-ids))})

                           (and fixed-canvas (seq fixed-include-ids))
                           (conj {:canvas fixed-canvas
                                  :opts   (cond-> {:include-ids fixed-include-ids}
                                            (seq fixed-clear-fills-ids)
                                            (assoc :clear-fills-ids fixed-clear-fills-ids))}))]
                     (when (seq passes)
                       (enqueue-wasm-render!
                        (fn []
                          (reduce (fn [chain {:keys [canvas opts]}]
                                    (p/then chain
                                            #(when (.-isConnected ^js canvas)
                                               (render-viewer-frame* page-id page-objects
                                                                     canvas render-size scale frame-id opts))))
                                  (p/resolved nil)
                                  passes))))))))))))))

(defn use-viewer-wasm-viewport!
  "WASM render passes and fixed-scroll DOM sync for the viewer viewport."
  [page-id page-objects size scale frame-id
   not-fixed-ref fixed-ref fixed-scroll-layer-ref
   not-fixed-include-ids fixed-include-ids fixed-clear-fills-ids delta]
  (use-fixed-scroll-sync! (some? fixed-scroll-layer-ref) fixed-scroll-layer-ref)
  (let [dpr-key (use-viewer-dpr-key)]
    (use-viewer-wasm-layers! page-id page-objects size scale frame-id
                             not-fixed-ref fixed-ref
                             not-fixed-include-ids fixed-include-ids fixed-clear-fills-ids
                             delta dpr-key)))
