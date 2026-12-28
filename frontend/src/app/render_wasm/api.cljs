;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.render-wasm.api
  "A WASM based render API"
  (:require
   ["react-dom/server" :as rds]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.files.focus :as cpf]
   [app.common.files.helpers :as cfh]
   [app.common.fonts :as cfnt]
   [app.common.geom.shapes.text :as gsht]
   [app.common.logging :as log]
   [app.common.math :as mth]
   [app.common.render-wasm.api.modifiers :as modifiers]
   [app.common.render-wasm.api.props :as props]
   [app.common.render-wasm.api.select :as wselect]
   [app.common.render-wasm.api.text :as text-api]
   [app.common.render-wasm.helpers :as h]
   [app.common.render-wasm.mem :as mem]
   [app.common.render-wasm.mem.heap32 :as mem.h32]
   [app.common.render-wasm.serialize-shape :as serialize-shape]
   [app.common.render-wasm.serializers :as sr]
   [app.common.render-wasm.serializers.color :as sr-clr]
   [app.common.render-wasm.wasm :as wasm]
   [app.common.types.color :as clr]
   [app.common.types.fills :as types.fills]
   [app.common.types.page :as ctp]
   [app.common.types.path :as path]
   [app.common.types.path.impl :as path.impl]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.text :as txt]
   [app.common.types.text-path :as ctxp]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.event :as-alias ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.notifications :as ntf]
   [app.main.data.render-wasm :as drw]
   [app.main.data.workspace.texts-v3 :as texts]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.shapes.text]
   ;; Required for side effects: binds the generated enums.
   [app.render-wasm.api.enums]
   [app.render-wasm.api.fonts :as f]
   [app.render-wasm.api.texts :as t]
   [app.render-wasm.api.webgl :as webgl]
   [app.render-wasm.deserializers :as dr]
   [app.render-wasm.gesture :as wasm-gesture]
   [app.render-wasm.performance :as perf]
   [app.render-wasm.rulers-state :as rulers-state]
   [app.render-wasm.text-editor :as text-editor]
   [app.render-wasm.text-paste :as text-paste]
   [app.util.debug :as dbg]
   [app.util.dom :as dom]
   [app.util.functions :as fns]
   [app.util.globals :as ug]
   [app.util.i18n :refer [tr]]
   [app.util.modules :as mod]
   [app.util.text.content :as tc]
   [app.util.timers :as timers]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]
   [promesa.core :as p]
   [rumext.v2 :as mf]))

(def use-dpr? (contains? cf/flags :render-wasm-dpr))

(defn- wasm-get-numeric-value
  "Read a positive numeric query param (e.g. `?dpr=2`)."
  [name]
  (when-let [raw (let [p (rt/get-params @st/state)]
                   (get p name))]
    (let [n (if (string? raw) (js/parseFloat raw) raw)]
      (when (and (number? n) (not (js/isNaN n)) (pos? n))
        n))))

;; --- Page transition state (WASM viewport)
;;
;; Goal: avoid showing tile-by-tile rendering during page switches (and initial load),
;; by keeping a blurred snapshot overlay visible until WASM dispatches
;; `penpot:wasm:tiles-complete`.
;;
;; - `page-transition?`: true while the overlay should be considered active.
;;   Pan/zoom into WASM is frozen until `tiles-complete` (atlas still empty).
;; - `transition-image*`: image shown by the UI overlay (usually an `ImageBitmap`
;;   snapshot of the WebGL canvas; on initial load it may be a tiny SVG data-url
;;   string derived from the page background color).
;; - `transition-epoch*`: monotonic counter used to ignore stale async work/events
;;   when the user clicks pages rapidly (A -> B -> C).
;; - `transition-tiles-handler*`: the currently installed DOM event handler for
;;   `penpot:wasm:tiles-complete`, so we can remove/replace it safely.
(defonce page-transition? (atom false))
(defonce context-loss-overlay? (atom false))
;; Skipped set-view-box during transition; flushed when the overlay ends.
(defonce ^:private viewport-dirty-during-transition? (atom false))
;; When true (initial load) the overlay clips out the ruler strips so the live
;; rulers show through. False (page switch / context loss) keeps the snapshot's
;; baked-in rulers full-bleed to avoid a blank-strip flicker on canvas remount.
(defonce transition-reveal-rulers? (atom false))
(defonce transition-image* (atom nil))
(defonce transition-epoch* (atom 0))
(defonce transition-tiles-handler* (atom nil))
(defonce snapshot-tiles-handler* (atom nil))

(def ^:private snapshot-capture-debounce-ms 1000)
;; Guards against stacking readbacks: one capture may still be in flight when
;; the next `tiles-complete` arrives.
(defonce ^:private snapshot-capture-in-flight? (atom false))


(defn initialized?
  "True when the WASM render context is safe for normal application calls.
  False while missing/lost or while `reload-renderer!` is reconstructing it.

  App/data code and tests should use this (tests can `set!` it). Prefer
  `(initialized?)` over `(wasm/ready?)` inside this namespace so readiness
  stays mockable; use `wasm/live?` for reload-internal ops."
  []
  (wasm/ready?))

(declare sync-workspace-local-viewport!)


(defn set-transition-image-from-background!
  "Sets `transition-image*` to a data URL representing a solid background color."
  [background]
  (when (string? background)
    (let [svg (str "<svg xmlns='http://www.w3.org/2000/svg' width='1' height='1'>"
                   "<rect width='1' height='1' fill='" background "'/>"
                   "</svg>")]
      (reset! transition-image*
              (str "data:image/svg+xml;charset=utf-8," (js/encodeURIComponent svg))))))

(defn begin-page-transition!
  []
  (reset! page-transition? true)
  (reset! viewport-dirty-during-transition? false)
  (swap! transition-epoch* inc))

(defn emit-page-painted
  "Signal that the current page's shapes are in WASM and safe for
  post-load work (e.g. deleted-font scan). Used after page transitions
  and after vern-driven viewport reloads that skip the transition."
  ([]
   (when-let [page-id (:current-page-id @st/state)]
     (emit-page-painted page-id)))
  ([page-id]
   (st/emit! (ptk/data-event ::page-painted page-id))))

(defn end-page-transition!
  []
  (reset! page-transition? false)
  (when-let [prev @transition-tiles-handler*]
    (.removeEventListener ^js ug/document "penpot:wasm:tiles-complete" prev))
  (reset! transition-tiles-handler* nil)
  (reset! transition-image* nil)
  ;; Keyboard/wheel may have moved workspace-local while WASM was frozen.
  (when (and (initialized?) @viewport-dirty-during-transition?)
    (reset! viewport-dirty-during-transition? false)
    (sync-workspace-local-viewport! @st/state))
  ;; First full tile pass for this page is on screen; page-open work that
  ;; must not race upload (deleted-font scan) can start now.
  (emit-page-painted))

(defn- set-transition-tiles-complete-handler!
  "Installs a tiles-complete handler bound to the current transition epoch.
   Replaces any previous handler so rapid page switching doesn't end the wrong transition."
  [epoch f]
  (when-let [prev @transition-tiles-handler*]
    (.removeEventListener ^js ug/document "penpot:wasm:tiles-complete" prev))
  (letfn [(handler [_]
            (when (= epoch @transition-epoch*)
              (.removeEventListener ^js ug/document "penpot:wasm:tiles-complete" handler)
              (reset! transition-tiles-handler* nil)
              (f)))]
    (reset! transition-tiles-handler* handler)
    (.addEventListener ^js ug/document "penpot:wasm:tiles-complete" handler)))

(defn arm-page-transition-end!
  "Arms the end of an active page transition: installs a `tiles-complete` handler
   (bound to the current epoch) that ends the transition on the next full frame.

   Called once the target page's shapes have been loaded into WASM, so the
   earlier/empty frames rendered while the previous page is still mounted and
   while the fresh canvas re-initializes cannot dismiss the blur prematurely.
   No-op when no transition is active."
  []
  (when @page-transition?
    (set-transition-tiles-complete-handler! @transition-epoch* end-page-transition!)))

(defn start-initial-load-transition!
  "Starts a page-transition workflow for initial file open.

   - Sets `page-transition?` to true
   - Uses a solid background-color placeholder as the transition image
   - The tiles-complete handler that ends the transition is armed later, once
     the page's shapes are loaded (see `arm-page-transition-end!`)"
  [background]
  (reset! transition-reveal-rulers? true) ; reveal the live rulers
  ;; If something already toggled `page-transition?` (e.g. legacy init code paths),
  ;; ensure we still have a deterministic placeholder on initial load.
  (when (or (not @page-transition?) (nil? @transition-image*))
    (set-transition-image-from-background! background))
  (when-not @page-transition?
    ;; Start the transition. The tiles-complete → end handler is armed later,
    ;; once the target page's shapes are loaded (see `arm-page-transition-end!`),
    ;; so an earlier/empty frame can't dismiss the overlay prematurely.
    (begin-page-transition!)))

(defn- start-context-loss-overlay!
  []
  (reset! context-loss-overlay? true))

(defn- end-context-loss-overlay!
  []
  (reset! context-loss-overlay? false)
  (when-not @page-transition?
    (reset! transition-image* nil)))

(defn listen-tiles-render-complete-once!
  "Registers a one-shot listener for `penpot:wasm:tiles-complete`, dispatched from WASM
  when a full tile pass finishes."
  [f]
  (.addEventListener ^js ug/document
                     "penpot:wasm:tiles-complete"
                     (fn [_]
                       (f))
                     #js {:once true}))

(def ^:const UUID-U8-SIZE 16)
(def ^:const UUID-U32-SIZE (/ UUID-U8-SIZE 4))

(def ^:const GRID-LAYOUT-ROW-U8-SIZE 8)
(def ^:const GRID-LAYOUT-COLUMN-U8-SIZE 8)
(def ^:const GRID-LAYOUT-CELL-U8-SIZE 36)

(def ^:const DEBOUNCE_DELAY_MS 100)

(defonce ^:private view-interaction-active? (atom false))

;; Threshold below which we use synchronous processing (no chunking overhead)
(def ^:const ASYNC_THRESHOLD 100)

;; Text editor events.
(def ^:const TEXT_EDITOR_EVENT_NONE 0)
(def ^:const TEXT_EDITOR_EVENT_CONTENT_CHANGED 1)
(def ^:const TEXT_EDITOR_EVENT_SELECTION_CHANGED 2)
(def ^:const TEXT_EDITOR_EVENT_STYLES_CHANGED 3)
(def ^:const TEXT_EDITOR_EVENT_NEEDS_LAYOUT 4)

;; Re-export public WebGL functions
(def draw-thumbnail-to-canvas webgl/draw-thumbnail-to-canvas)

;; Re-export public text editor functions
(def text-editor-apply-theme text-editor/text-editor-apply-theme)
(def text-editor-focus text-editor/text-editor-focus)
(def text-editor-blur text-editor/text-editor-blur)
(def text-editor-set-cursor-from-offset text-editor/text-editor-set-cursor-from-offset)
(def text-editor-set-cursor-from-point text-editor/text-editor-set-cursor-from-point)
(def text-editor-toggle-overtype-mode text-editor/text-editor-toggle-overtype-mode)
(def text-editor-pointer-down text-editor/text-editor-pointer-down)
(def text-editor-pointer-down-extend text-editor/text-editor-pointer-down-extend)
(def text-editor-pointer-move text-editor/text-editor-pointer-move)
(def text-editor-pointer-up text-editor/text-editor-pointer-up)
(def text-editor-get-current-styles text-editor/text-editor-get-current-styles)
(def text-editor-has-focus? text-editor/text-editor-has-focus?)
(def text-editor-has-selection? text-editor/text-editor-has-selection?)
(def text-editor-get-active-shape-id text-editor/text-editor-get-active-shape-id)
(def text-editor-select-all text-editor/text-editor-select-all)
(def text-editor-select-word-boundary text-editor/text-editor-select-word-boundary)
(def text-editor-select-paragraph text-editor/text-editor-select-paragraph)
(def text-editor-sync-content text-editor/text-editor-sync-content)


(defn get-dpr
  "Returns the current device pixel ratio. Use instead of `dpr` wherever
   the value must reflect browser-zoom changes that happen after load.

   Override with query param `?dpr=2` (or any positive number) for HiDPI repro
   without relying on the real `devicePixelRatio`."
  []
  (or (wasm-get-numeric-value :dpr)
      (if use-dpr?
        (let [d (.-devicePixelRatio ^js ug/window)]
          ;; In workers `ug/window` is a mock without `devicePixelRatio`,
          ;; so guard against nil/NaN/non-positive values.
          (if (and (number? d) (pos? d)) d 1.0))
        1.0)))

(def noop-fn
  (constantly nil))

;;
(def shape-wrapper-factory nil)

(let [^js ch (js/MessageChannel.)]
  (defn- yield-to-browser
    "Returns a promise that resolves after yielding to the browser's event loop.
     Uses MessageChannel for near-zero delay (avoids setTimeout's 4ms minimum
     after nesting depth > 5). Same technique used by React's scheduler."
    []
    (p/create
     (fn [resolve _reject]
       (set! (.-onmessage (.-port1 ch))
             (fn [_] (resolve nil)))
       (.postMessage (.-port2 ch) nil)))))

;; Based on app.main.render/object-svg
(mf/defc object-svg*
  [{:keys [shape objects]}]
  (let [shape-wrapper (shape-wrapper-factory objects)]
    [:svg {:version "1.1"
           :xmlns "http://www.w3.org/2000/svg"
           :xmlnsXlink "http://www.w3.org/1999/xlink"
           :fill "none"}
     [:& shape-wrapper {:shape shape}]]))

(defn is-text-editor-wasm-enabled
  [state]
  (let [runtime-features (get state :features-runtime)
        enabled-features (get state :features)]
    (or (contains? runtime-features "text-editor-wasm/v1")
        (contains? enabled-features "text-editor-wasm/v1"))))

(defn get-static-markup
  [shape objects]
  (->
   (mf/element object-svg* #js {:shape shape :objects objects})
   (rds/renderToStaticMarkup)))

;; forward declare helpers so render can call them
(declare request-render)
(declare fonts-from-text-content)
(declare reload-renderer!)
(declare request-render-preserving-target)
(declare render-pending?)

(defn- needs-more-render-frames?
  "True when WASM still has progressive tile work (visible or interest ring)."
  []
  (or (= wasm/internal-frame-type wasm/FRAME_TYPE_PARTIAL)
      (= wasm/internal-frame-type wasm/FRAME_TYPE_VIEWPORT_READY)))

(defn- internal-render
  ([]
   (internal-render 0))
  ([timestamp]
   (internal-render timestamp wasm/internal-frame-type))
  ([timestamp flags]
   (set! wasm/internal-frame-type (h/call wasm/internal-module "_render" timestamp flags))
   (when (needs-more-render-frames?)
     (request-render "frame-type-partial"))))

(defn- build-reload-payload
  "Builds renderer reload payload from current application state.
   Avoids keeping heavyweight object snapshots in memory."
  []
  (let [state      @st/state
        file-id    (:current-file-id state)
        page-id    (:current-page-id state)
        page       (dsh/lookup-page state file-id page-id)
        objects    (dsh/lookup-page-objects state file-id page-id)
        focus      (:workspace-focus-selected state)
        local      (:workspace-local state)
        zoom       (:zoom local)
        vbox       (:vbox local)
        canvas     wasm/canvas
        background (get page :background clr/canvas)]
    {:canvas canvas
     :base-objects (cpf/focus-objects objects focus)
     :zoom zoom
     :vbox vbox
     :background background
     :page-id page-id}))

(declare set-rulers-colors!
         set-rulers-visible!
         set-rulers-frame-visible!
         set-rulers-offsets!
         set-rulers-selection!)

(defn push-ruler-theme-colors!
  []
  (if-let [{:keys [bg border label accent]} (rulers-state/theme-colors)]
    (set-rulers-colors! bg border label accent)
    (js/console.error "Failed to resolve ruler CSS colors")))

(defn- sync-rulers-to-wasm!
  [{:keys [show-rulers? frame-visible? offset-x offset-y ruler-selection push-colors?]
    :or {push-colors? true frame-visible? true}}]
  (when push-colors? (push-ruler-theme-colors!))
  (set-rulers-frame-visible! frame-visible?)
  (set-rulers-visible! show-rulers?)
  (when show-rulers?
    (set-rulers-offsets! offset-x offset-y)
    (set-rulers-selection! ruler-selection)))

(defn- sync-frame-grids-to-wasm
  [visible?]
  (h/call wasm/internal-module "_set_frame_grids_visible" (if visible? 1 0)))

(defn free-gpu-resources
  []
  ;; Do not use `wasm/live?` here: after `webglcontextrestored` we keep
  ;; `context-lost?` true until re-init, but the browser context is usable again
  ;; and must release GPU objects before `_clean_up` / context deletion.
  (when (and wasm/context-initialized? (wasm/module-ready?))
    (h/call wasm/internal-module "_free_gpu_resources")))

;; When set, the next render keeps the previously presented frame on screen
;; while the new tiles are rasterized, instead of clearing the canvas first.
;; See `request-render-preserving-target`.
(defonce ^:private preserve-target-render? (atom false))

(defn- drain-text-editor-events!
  "Pop and handle every pending text-editor event.

   StylesChanged syncs the caret's current styles to the toolbar. Returns true
   when some event needs a full shape re-render (content or layout changed)."
  []
  (loop [needs-render? false]
    (let [ev (text-editor/text-editor-poll-event)]
      (if (or (nil? ev) (= ev TEXT_EDITOR_EVENT_NONE))
        needs-render?
        (do
          (when (= ev TEXT_EDITOR_EVENT_STYLES_CHANGED)
            (let [current-styles (text-editor/text-editor-get-current-styles)
                  shape-id (text-editor/text-editor-get-active-shape-id)]
              ;; Keep the caret color matching the text at the caret position.
              (text-editor/text-editor-apply-caret-color (:fills current-styles))
              (st/emit! (texts/v3-update-text-editor-styles shape-id current-styles))))
          (recur (or needs-render?
                     (= ev TEXT_EDITOR_EVENT_CONTENT_CHANGED)
                     (= ev TEXT_EDITOR_EVENT_NEEDS_LAYOUT))))))))

;; This should never be called from the outside.
(defn- render
  [timestamp]
  (when (wasm/live?)
    ;; SYNC-TILES makes WASM keep the last presented frame while the new tiles
    ;; are rasterized, rather than clearing to the background first. The flag is
    ;; one-shot on both sides: WASM clears it when the render loop starts, so
    ;; the progressive continuation frames behave normally.
    (if (compare-and-set! preserve-target-render? true false)
      (internal-render timestamp (bit-or wasm/internal-frame-type wasm/RENDER_FLAG_SYNC_TILES))
      (internal-render timestamp))

    ;; Update text editor blink (so cursor toggles) using the same timestamp
    (try
      (when (is-text-editor-wasm-enabled @st/state)
        (text-editor/text-editor-update-blink timestamp)
        ;; The editor overlay is painted by the WASM frame composition; only
        ;; content/layout changes need a full shape re-render here.
        (when (drain-text-editor-events!)
          (request-render-preserving-target "text-editor-content")))
      (catch :default e
        (js/console.error "text-editor overlay/update failed:" e)))

    (set! wasm/internal-frame-id nil)
    (ug/dispatch! (ug/event "penpot:wasm:render"))))

(defn render-ui-only
  "Renders only the canvas background and UI surface (rulers/frame) without
   rebuilding shape tiles. Fast synchronous call used to show the viewport
   frame immediately before a potentially slow tile rebuild."
  []
  (when (wasm/live?)
    (h/call wasm/internal-module "_render_ui_only")))

(defn render-from-backbuffer!
  "Re-present the last fully rendered frame with the UI overlay (rulers,
   selection band) redrawn on top, reusing the crisp Backbuffer instead of
   rebuilding it from the scale-capped document atlas.

   For UI-only updates that must not kick off a progressive shape re-render. The
   alternative — blitting shapes from the cached tile atlas (WASM
   `_render_from_cache`, what pan/zoom uses in `set-view-box`) — is fine at
   normal zoom, but on a zoomed-in view (>1000%) it is a heavy upscale that
   flashes crisp->blurry->crisp. Reusing the Backbuffer is pixel-identical at
   any zoom. Only valid on a stable viewbox; pan/zoom must keep using the atlas
   blit, whose preview tracks the moving viewport."
  []
  (when (wasm/live?)
    (h/call wasm/internal-module "_render_from_backbuffer")))

(defn render-text-editor-overlay!
  "Repaint the text-editor caret and selection over the last fully rendered
   frame, without a full (tile-rebuilding) render.

   Caret/selection changes — the blink, clicks, drag-selection, arrow-key
   navigation — never alter the shapes. `text-editor-render-caret` re-composes
   the frame from the Backbuffer (which still holds the last complete render)
   and draws the caret/selection overlay on top, so the shapes are pixel
   identical to the last full render at any zoom level. A full `request-render`
   would instead blank the canvas and re-rasterize tiles progressively, which
   flashes on zoomed-in views; blitting from the cached tile atlas
   (`_render_from_cache`) would instead look softer when upscaled (the atlas is
   scale-capped), so the blink would alternate crisp/soft — a subtler flash.
   Pending editor events are still drained so the style toolbar stays in sync; a
   full render is only requested when content or layout actually changed."
  []
  (when (and (wasm/live?)
             ;; Skip when a render is already pending: `text-editor-render-caret`
             ;; composes from the Backbuffer, but a progressive render (multiple
             ;; rAF frames at high zoom) is still rebuilding it. Compositing then
             ;; would show a half-built frame — a sparse, timing-dependent flash.
             ;; The in-flight render draws the overlay itself when it completes.
             (not (render-pending?)))
    (when (is-text-editor-wasm-enabled @st/state)
      (text-editor/text-editor-update-blink (js/performance.now))
      ;; Drain before painting so the caret color (updated on StylesChanged when
      ;; the caret crosses into differently-colored text) is applied before the
      ;; overlay is drawn, instead of lagging a frame behind.
      (let [needs-render? (drain-text-editor-events!)]
        (text-editor/text-editor-render-caret)
        (when needs-render?
          (request-render-preserving-target "text-editor-content"))))))

;; CSS-pixel blur radius for the page-transition snapshot (DPR-scaled in WASM).
(def ^:private TRANSITION_BLUR_RADIUS 4.0)

(defn render-blurred-snapshot!
  "Blurs the current page into the canvas so a following
   `capture-canvas-snapshot` grabs an already-blurred transition frame."
  []
  (when (wasm/live?)
    (h/call wasm/internal-module "_render_blurred_snapshot" TRANSITION_BLUR_RADIUS)))

(defn render-sync
  []
  (when (initialized?)
    (h/call wasm/internal-module "_render_sync")
    (set! wasm/internal-frame-id nil)))

(defn render-sync-shape
  [id]
  (when (initialized?)
    (let [buffer (uuid/get-u32 id)]
      (h/call wasm/internal-module "_render_sync_shape"
              (aget buffer 0)
              (aget buffer 1)
              (aget buffer 2)
              (aget buffer 3))
      (set! wasm/internal-frame-id nil))))

(defn render-preview!
  "Render a lightweight preview without tile caching.
   Used during progressive loading for fast feedback."
  []
  (when (initialized?)
    (h/call wasm/internal-module "_render_preview")))


(defonce pending-render (atom false))
(defonce shapes-loading? (atom false))

;; Bumped by `clear-canvas`. An async load started under an older value
;; belongs to a torn-down renderer and stops at its next chunk.
(defonce ^:private load-generation (atom 0))

(defonce deferred-render? (atom false))

;; Page whose shapes and pending images/fonts are in the WASM pool and can
;; be exported. Cleared when the renderer tears down or a new page load starts.
(defonce ^:private export-ready-page* (atom nil))

(defn page-export-ready?
  "True when `page-id` is loaded in WASM and its pending resources have
  finished, so a shape export can return the page image."
  [page-id]
  (and (initialized?)
       (some? page-id)
       (= page-id @export-ready-page*)))

(defn reset-page-export-ready
  []
  (reset! export-ready-page* nil))

(defn mark-page-export-ready
  [page-id]
  (when (uuid? page-id)
    (reset! export-ready-page* page-id)
    (st/emit! (ptk/data-event ::page-export-ready page-id))))

(defn announce-page-export-ready
  "Emit export readiness again when a page is already marked ready.

  A reload can mark the page ready while `initialized?` is still false.
  Waiters drop that event, so the ready signal is sent again once reload
  has finished and the renderer is usable."
  []
  (when-let [page-id @export-ready-page*]
    (mark-page-export-ready page-id)))

;; Each `request-render` captures this number. `stop-progressive-render!`
;; increments it so already-scheduled rAFs become no-ops.
;;
;; Why: ViewportReady asks for another frame for the interest ring. If the
;; page changes before that frame runs, `_init` leaves an empty shapes pool
;; and `_render` panics ("Root shape not found"). Cancel alone is not enough
;; when the current `_render` itself schedules the next rAF after we cancelled.
(defonce ^:private render-seq* (atom 0))

(defn render-pending?
  "True while a render has been scheduled but not yet completed — including the
   frames of an in-progress progressive render."
  []
  @pending-render)

(defn capture-canvas-snapshot
  "Captures the viewport canvas into `wasm/canvas-snapshot` (an `ImageBitmap`)
   and closes the replaced snapshot unless the transition overlay is still
   showing it (a replaced snapshot can never become displayed again, so closing
   it is safe). Returns a promise resolving to the bitmap (or nil)."
  []
  (let [^js prev wasm/canvas-snapshot]
    (-> (webgl/capture-canvas-snapshot)
        (p/then (fn [^js bitmap]
                  (when (and (some? prev)
                             (some? bitmap)
                             (not (identical? prev bitmap))
                             (not (identical? prev @transition-image*)))
                    (.close prev))
                  bitmap)))))

(defn- canvas-snapshot-capture-idle?
  "The capture is a full GPU readback of the canvas. On Firefox (out-of-process
  WebGL) `createImageBitmap` blocks the main thread on a synchronous
  `Msg_ReadPixels` until the whole queued GL command backlog has drained, so it
  must never run while more frames are still coming."
  []
  (and (initialized?)
       (some? wasm/canvas)
       (not @snapshot-capture-in-flight?)
       (not @view-interaction-active?)
       (not @shapes-loading?)
       (not @page-transition?)
       (not (render-pending?))))

(declare schedule-canvas-snapshot-capture!)

(defn- capture-canvas-snapshot-when-idle!
  []
  ;; Retry instead of waiting for another `tiles-complete`: WASM notifies once
  ;; per render cycle (`ViewportReady` sets `viewport_presented`, so the
  ;; interest-ring `Full` stays silent), and that notification is what armed us.
  (if-not (canvas-snapshot-capture-idle?)
    (schedule-canvas-snapshot-capture!)
    (timers/schedule-on-idle
     (fn []
       (if-not (canvas-snapshot-capture-idle?)
         (schedule-canvas-snapshot-capture!)
         (do
           (reset! snapshot-capture-in-flight? true)
           (-> (capture-canvas-snapshot)
               (p/catch (fn [_] nil))
               (p/finally (fn [_ _] (reset! snapshot-capture-in-flight? false))))))))))

(defonce ^:private schedule-canvas-snapshot-capture!
  (fns/debounce capture-canvas-snapshot-when-idle! snapshot-capture-debounce-ms))

(defn- start-canvas-snapshot-listener!
  []
  (when-let [prev @snapshot-tiles-handler*]
    (.removeEventListener ^js ug/document "penpot:wasm:tiles-complete" prev))
  (let [handler (fn [_] (schedule-canvas-snapshot-capture!))]
    (reset! snapshot-tiles-handler* handler)
    (.addEventListener ^js ug/document "penpot:wasm:tiles-complete" handler)))

(defn- stop-canvas-snapshot-listener!
  []
  (when-let [prev @snapshot-tiles-handler*]
    (.removeEventListener ^js ug/document "penpot:wasm:tiles-complete" prev))
  (reset! snapshot-tiles-handler* nil)
  (reset! snapshot-capture-in-flight? false)
  (when-let [cancel (unchecked-get schedule-canvas-snapshot-capture! "cancel")]
    (cancel)))

(defn- stop-progressive-render!
  "Cancels the pending tile pass and invalidates its follow-up work."
  []
  (swap! render-seq* inc)
  (let [frame-id wasm/internal-frame-id]
    (set! wasm/internal-frame-id nil)
    (reset! pending-render false)
    (set! wasm/internal-frame-type wasm/FRAME_TYPE_NONE)
    (when frame-id
      (timers/cancel-af! frame-id))))

(defn- register-deferred-render!
  []
  (reset! deferred-render? true))

(defn request-render
  [_requester]
  ;; Use `wasm/live?` (not `wasm/ready?`) so reload-internal
  ;; renders can run while `reloading?` still blocks external mutations.
  (when (and (wasm/live?) (not @wasm/disable-request-render?))
    (if @shapes-loading?
      (register-deferred-render!)
      (when-not @pending-render
        (reset! pending-render true)
        (let [seq-n    @render-seq*
              frame-id (timers/raf
                        (fn [ts]
                          ;; Dropped if `stop-progressive-render!` ran since we scheduled.
                          (when (= seq-n @render-seq*)
                            (reset! pending-render false)
                            (set! wasm/internal-frame-id nil)
                            (try
                              (render ts)
                              (catch :default e
                                ;; A failed render (e.g. a WASM panic) must not strand an
                                ;; active page-transition. Force ending of it so the
                                ;; workspace is shown without a blur.
                                (end-page-transition!)
                                (throw e))))))]
          (set! wasm/internal-frame-id frame-id))))))

(defn request-render-preserving-target
  "Like `request-render`, but keeps the previously presented frame on screen
   while the new tiles are rasterized instead of blanking the canvas first.

   A plain `request-render` goes through WASM's `reset_canvas`, which clears to
   the background colour and then fills the viewport tile by tile. When that
   rasterization spans more than one frame — as it does on zoomed-in views,
   where glyphs are expensive to raster — the cleared canvas is visible as a
   flash. Preserving the target is what the renderer already does after a
   pan/zoom gesture for exactly this reason.

   Use for shape edits on a stable viewbox (typing in the text editor), where
   the previous frame is a good stand-in until the new one is ready."
  [requester]
  (reset! preserve-target-render? true)
  (request-render requester))

(defn- begin-shapes-loading!
  []
  (reset! shapes-loading? true)
  (let [was-pending @pending-render]
    (stop-progressive-render!)
    (reset! deferred-render? was-pending)))

(defn- end-shapes-loading!
  []
  (let [was-loading (compare-and-set! shapes-loading? true false)]
    (reset! deferred-render? false)
    ;; Always trigger a render after loading completes
    ;; This ensures shapes are displayed even if no deferred render was requested
    (when was-loading
      (request-render "set-objects:flush"))))

(declare get-text-dimensions)

(defn has-shape
  [id]
  (when (wasm/live?)
    (let [buffer (uuid/get-u32 id)

          result
          (h/call wasm/internal-module "_has_shape"
                  (aget buffer 0)
                  (aget buffer 1)
                  (aget buffer 2)
                  (aget buffer 3))]
      (= result 1))))

(defn- text-content-fonts
  "Content fonts and fallback faces (emoji, Noto, ...) of a text content."
  [content]
  {:fonts          (f/get-content-fonts content)
   :fallback-fonts (fonts-from-text-content content false)})

(defn- upload-text-content
  [shape-id content {:keys [fonts fallback-fonts]}]

  ;; Cache content for text editor sync
  (text-editor/cache-shape-text-content! shape-id content)

  ;; Skip when the GL/WASM context is not usable. Use `wasm/live?` (not
  ;; `initialized?`) so context-restore reload can re-upload text while
  ;; `reloading?` still blocks external app callers. Geometry shapes already
  ;; use `live?` via `set-shape-base-props`; text must match that path.
  (when (wasm/live?)
    (text-api/clear)

    (text-api/set-vertical-align (get content :vertical-align))

    (let [result (f/store-fonts (concat fonts fallback-fonts))]
      (t/write-content content)
      (f/load-fallback-fonts-for-editor! fallback-fonts)
      (h/call wasm/internal-module "_update_shape_text_layout")
      result)))

(defn set-shape-text-content
  "This function sets shape text content and returns a stream that loads the needed fonts asynchronously"
  [shape-id content]
  (upload-text-content shape-id content (text-content-fonts content)))

(defn apply-styles-to-selection
  "Apply style attrs to the currently selected text spans.
   Updates the cached content, pushes to WASM, and returns {:shape-id :content} for saving.
   `:with-fills?` also returns the selection's `:fills`."
  [styles & [opts]]
  (let [result (text-editor/apply-styles-to-selection styles wselect/use-shape set-shape-text-content opts)]
    (request-render "apply-styles-to-selection")
    result))

(defn apply-paragraph-attrs-to-selection
  "Apply paragraph attrs to the paragraphs the editor selection touches.
   Returns {:shape-id :content} for saving."
  [attrs]
  (let [result (text-editor/apply-paragraph-attrs-to-selection attrs wselect/use-shape set-shape-text-content)]
    (request-render "apply-paragraph-attrs-to-selection")
    result))

(defn apply-pending-caret-styles!
  "Apply the shape's pending caret style over `range` (the just-typed text) and
   clear it; returns {:shape-id :content} or nil when there is none."
  [shape-id range]
  (when-let [styles (text-editor/get-pending-caret-styles shape-id)]
    (let [result (text-editor/apply-styles-to-range
                  shape-id range styles wselect/use-shape set-shape-text-content)]
      (text-editor/clear-pending-caret-styles!)
      (request-render "apply-pending-caret-styles")
      result)))

(defn apply-paste-styles
  "Restyle the text just pasted at `start` with `fragment`: its overrides, or its full
   styles when copied in Penpot. Nil when the shape has no cached content."
  [shape-id fragment start penpot?]
  (when-let [content (text-editor/get-cached-content shape-id)]
    (let [content (if penpot?
                    (text-paste/apply-content-styles content fragment start)
                    (text-paste/apply-fragment-styles content fragment start))]
      (wselect/use-shape shape-id)
      (set-shape-text-content shape-id content)
      (request-render "apply-paste-styles")
      {:shape-id shape-id
       :content  content})))

(defn set-parent-id
  [id]
  (let [buffer (uuid/get-u32 id)]
    (h/call wasm/internal-module "_set_parent"
            (aget buffer 0)
            (aget buffer 1)
            (aget buffer 2)
            (aget buffer 3))))

(defn set-shape-clip-content
  [clip-content]
  (h/call wasm/internal-module "_set_shape_clip_content" clip-content))

(defn set-shape-type
  [type]
  (h/call wasm/internal-module "_set_shape_type" (sr/translate-shape-type type)))

(defn set-masked
  [masked]
  (props/set-masked masked))

(defn set-shape-selrect
  [selrect]
  (props/set-shape-selrect selrect))

(defn set-shape-transform
  [transform]
  (props/set-shape-transform transform))

(defn set-shape-rotation
  [rotation]
  (props/set-shape-rotation rotation))

(defn set-shape-children
  [children]
  (perf/begin-measure "set-shape-children")
  (let [children (into [] (filter uuid?) children)]
    (if (empty? children)
      (h/call wasm/internal-module "_set_children_0")
      (let [size   (mem/get-alloc-size children UUID-U8-SIZE)
            offset (mem/alloc->offset-32 size)
            heap   (mem/get-heap-u32)]
        (reduce
         (fn [offset id]
           (mem.h32/write-uuid offset heap id))
         offset
         children)
        (h/call wasm/internal-module "_set_children"))))
  (perf/end-measure "set-shape-children")
  nil)


(defn- get-texture-id-for-gl-object
  "Registers a WebGL texture with Emscripten's GL object system and returns its ID"
  [texture]
  (let [gl-obj (unchecked-get wasm/internal-module "GL")
        textures (.-textures ^js gl-obj)
        new-id (.getNewId ^js gl-obj textures)]
    (aset textures new-id texture)
    new-id))

(defn- svg-blob?
  [^js blob]
  (str/starts-with? (.-type blob) "image/svg"))

(defn- store-svg-image
  "Sends raw SVG bytes to the renderer that owns the request."
  [shape-id image-id thumbnail? ^js blob]
  (let [generation @load-generation]
    (-> (.arrayBuffer blob)
        (p/then
         (fn [buffer]
           (when (and (= generation @load-generation) (wasm/live?))
             (let [image-bytes (js/Uint8Array. buffer)
                   ;; Header: 16 bytes shape uuid + 16 bytes image uuid
                   ;; + 4 bytes thumbnail flag, then the raw SVG payload.
                   offset      (mem/alloc (+ 36 (.-byteLength image-bytes)))
                   heap        (mem/get-heap-u8)
                   dview       (mem/get-data-view)]
               (-> offset
                   (mem/write-uuid dview shape-id)
                   (mem/write-uuid dview image-id)
                   (mem/write-u32 dview (if thumbnail? 1 0))
                   (mem/write-buffer heap image-bytes))
               (h/call wasm/internal-module "_store_image")
               true)))))))

(defn- store-image-url!
  "Registers the public URL an image was loaded from so SVG export can emit a
   linked `<image href>` instead of a Skia base64 embed."
  [image-id url]
  (when (and (wasm/live?) (some? url) (not (str/blank? url)))
    (let [buffer (uuid/get-u32 image-id)
          encoder (js/TextEncoder.)
          encoded (.encode encoder url)
          size (.-byteLength encoded)
          offset (mem/alloc size)
          heap (mem/get-heap-u8)]
      (.set heap encoded offset)
      (h/call wasm/internal-module "_store_image_url"
              (aget buffer 0)
              (aget buffer 1)
              (aget buffer 2)
              (aget buffer 3))
      true)))

;; Header of `_store_image_from_texture`: 32 bytes (2 UUIDs) + 4 bytes
;; (thumbnail) + 4 bytes (texture ID) + 8 bytes (dimensions).
(def ^:private texture-header-size 48)

(defn- get-max-texture-size
  [^js gl]
  (.getParameter gl (.-MAX_TEXTURE_SIZE gl)))

(defn- fits-texture?
  [^js gl ^js img]
  (let [max-size (get-max-texture-size gl)]
    (and (<= (.-width img) max-size)
         (<= (.-height img) max-size))))

(defn- fit-to-max-side
  "Returns `[width height]` scaled so the longest side is `max-side`."
  [width height max-side]
  (let [scale (/ max-side (max width height))
        fit   (fn [side] (mth/clamp (mth/round (* side scale)) 1 max-side))]
    [(fit width) (fit height)]))

(defn- store-image-texture
  "Creates a WebGL texture from a decoded image and passes the texture ID to
   WASM. This avoids decoding the image twice (once in browser, once in WASM).
   `original` holds the encoded bytes of an image scaled down to fit the GPU
   texture limit, so exports keep the original resolution."
  [^js gl shape-id image-id thumbnail? ^js img original]
  (let [texture     (webgl/create-webgl-texture-from-image gl img)
        texture-id  (get-texture-id-for-gl-object texture)
        width       (.-width img)
        height      (.-height img)
        total-bytes (+ texture-header-size (if original (.-byteLength ^js original) 0))
        offset      (mem/alloc->offset-32 total-bytes)
        heap32      (mem/get-heap-u32)]

    ;; 1. Set shape id (offset + 0 to offset + 3)
    (mem.h32/write-uuid offset heap32 shape-id)

    ;; 2. Set image id (offset + 4 to offset + 7)
    (mem.h32/write-uuid (+ offset 4) heap32 image-id)

    ;; 3. Set thumbnail flag as u32 (offset + 8)
    (aset heap32 (+ offset 8) (if thumbnail? 1 0))

    ;; 4. Set texture ID (offset + 9)
    (aset heap32 (+ offset 9) texture-id)

    ;; 5. Set width (offset + 10)
    (aset heap32 (+ offset 10) width)

    ;; 6. Set height (offset + 11)
    (aset heap32 (+ offset 11) height)

    ;; 7. Append the encoded original, if any
    (when original
      (.set ^js (mem/get-heap-u8) original (+ (* offset 4) texture-header-size)))

    (h/call wasm/internal-module "_store_image_from_texture")
    true))

(defn- store-downscaled-image
  "Shares a scaled texture and the original image bytes with the renderer."
  [^js gl shape-id image-id thumbnail? ^js blob ^js img]
  (let [generation     @load-generation
        current?       #(and (= generation @load-generation) (wasm/live?))
        [width height] (fit-to-max-side (.-width img) (.-height img) (get-max-texture-size gl))]
    (-> (js/createImageBitmap blob #js {:resizeWidth   width
                                        :resizeHeight  height
                                        :resizeQuality "high"})
        (p/then
         (^:async fn [^js scaled]
           (try
             (when (and (current?) (fits-texture? gl scaled))
               (let [buffer (await (.arrayBuffer blob))]
                 (when (current?)
                   (store-image-texture gl shape-id image-id thumbnail? scaled (js/Uint8Array. buffer)))))
             (finally
               (.close scaled))))))))

(defn- store-raster-image
  "Shares a decoded image as a WebGL texture within the GPU texture limit."
  [shape-id image-id thumbnail? ^js blob ^js img]
  (try
    (when-let [gl (webgl/get-webgl-context)]
      (if (fits-texture? gl img)
        (store-image-texture gl shape-id image-id thumbnail? img nil)
        (store-downscaled-image gl shape-id image-id thumbnail? blob img)))
    (finally
      (.close img))))

(defn- fetch-image
  "Loads an image into the renderer that owns the request."
  [shape-id image-id thumbnail?]
  (let [url        (cf/resolve-file-media {:id image-id} thumbnail?)
        generation @load-generation
        current?   #(= generation @load-generation)]
    (store-image-url! image-id url)
    {:key url
     :thumbnail? thumbnail?
     :callback
     (fn []
       (if (current?)
         (->> (rx/from (-> (js/fetch url)
                           (p/then (fn [^js response] (.blob response)))))
              (rx/mapcat
               (fn [^js blob]
                 (if (current?)
                   (rx/from
                    (if (svg-blob? blob)
                      (store-svg-image shape-id image-id thumbnail? blob)
                      (p/then (js/createImageBitmap blob)
                              (fn [^js bitmap]
                                (if (current?)
                                  (store-raster-image shape-id image-id thumbnail? blob bitmap)
                                  (.close bitmap))))))
                   (rx/empty))))
              (rx/catch
               (fn [cause]
                 (log/error :hint "Could not fetch image"
                            :image-id image-id
                            :thumbnail? thumbnail?
                            :url url
                            :cause cause)
                 (rx/empty))))
         (rx/empty)))}))

(defn- get-fill-images
  [leaf]
  (filter :fill-image (:fills leaf)))

(defn- process-fill-image
  [shape-id fill thumbnail?]
  (when-let [image (:fill-image fill)]
    (let [id (get image :id)
          buffer (uuid/get-u32 id)
          cached-image? (h/call wasm/internal-module "_is_image_cached"
                                (aget buffer 0)
                                (aget buffer 1)
                                (aget buffer 2)
                                (aget buffer 3)
                                thumbnail?)]
      ;; Always register the URL (SVG export needs it even when bytes are cached).
      (store-image-url! id (cf/resolve-file-media {:id id} thumbnail?))
      (when (zero? cached-image?)
        (fetch-image shape-id id thumbnail?)))))

(defn set-shape-text-images
  ([shape-id content]
   (set-shape-text-images shape-id content false))
  ([shape-id content thumbnail?]
   (let [paragraph-set (first (get content :children))
         paragraphs (get paragraph-set :children)]
     (->> paragraphs
          (mapcat :children)
          (mapcat get-fill-images)
          (map #(process-fill-image shape-id % thumbnail?))))))

(defn set-shape-fills
  "Writes fill records (unless `write?` is false) and returns pending image
   fetches. When fills were already uploaded in `_set_shapes_batch`, pass
   `write?` false so only image fetches remain."
  ([shape-id fills thumbnail?]
   (set-shape-fills shape-id fills thumbnail? true))
  ([shape-id fills thumbnail? write?]
   (let [fills (if write?
                 (props/write-shape-fills! fills)
                 (when (seq fills)
                   (types.fills/coerce fills)))]
     (when fills
       (keep (fn [id]
               (let [buffer        (uuid/get-u32 id)
                     cached-image? (h/call wasm/internal-module "_is_image_cached"
                                           (aget buffer 0)
                                           (aget buffer 1)
                                           (aget buffer 2)
                                           (aget buffer 3)
                                           thumbnail?)]
                 (store-image-url! id (cf/resolve-file-media {:id id} thumbnail?))
                 (when (zero? cached-image?)
                   (fetch-image shape-id id thumbnail?))))
             (types.fills/get-image-ids fills))))))

(defn- stroke-image-ids
  [strokes]
  (into []
        (comp (remove :hidden)
              (keep #(get-in % [:stroke-image :id])))
        (or strokes [])))

(defn set-shape-strokes
  "Writes stroke records (unless `write?` is false) and returns pending image
   fetches for stroke image fills."
  ([shape-id strokes thumbnail?]
   (set-shape-strokes shape-id strokes thumbnail? true))
  ([shape-id strokes thumbnail? write?]
   (let [image-ids (if write?
                     (props/write-shape-strokes! strokes)
                     (stroke-image-ids strokes))]
     (keep (fn [image-id]
             (let [buffer        (uuid/get-u32 image-id)
                   cached-image? (h/call wasm/internal-module "_is_image_cached"
                                         (aget buffer 0)
                                         (aget buffer 1)
                                         (aget buffer 2)
                                         (aget buffer 3)
                                         thumbnail?)]
               (store-image-url! image-id (cf/resolve-file-media {:id image-id} thumbnail?))
               (when (zero? cached-image?)
                 (fetch-image shape-id image-id thumbnail?))))
           image-ids))))

(defn set-shape-svg-attrs
  [attrs]
  (props/set-shape-svg-attrs attrs))

(defn set-shape-grids
  [grids]
  (props/set-shape-grids grids))

(defn set-shape-path-content
  "Upload path content in chunks to WASM."
  [content]
  (props/set-shape-path-content content))

(defn set-shape-text-path
  [shape]
  (props/set-shape-text-path
   (some-> (:text-path shape)
           (assoc :content (ctxp/get-local-content shape)))))

(defn preview-text-path
  "Lay text `shape` on its `:text-path` without committing it, while the
  curve or the offset is being edited."
  [shape]
  (wselect/use-shape (:id shape))
  (set-shape-text-path shape)
  (text-api/update-layout-for (:id shape))
  (request-render "text-path-preview"))

(defn set-shape-svg-raw-content
  [content]
  (props/set-shape-svg-raw-content content))

(defn set-shape-blend-mode
  [blend-mode]
  ;; These values correspond to skia::BlendMode representation
  ;; https://rust-skia.github.io/doc/skia_safe/enum.BlendMode.html
  (when (initialized?)
    (h/call wasm/internal-module "_set_shape_blend_mode" (sr/translate-blend-mode blend-mode))))

(defn set-shape-opacity
  [opacity]
  (h/call wasm/internal-module "_set_shape_opacity" (or opacity 1)))

(defn set-constraints-h
  [constraint]
  (when constraint
    (h/call wasm/internal-module "_set_shape_constraint_h" (sr/translate-constraint-h constraint))))

(defn set-constraints-v
  [constraint]
  (when constraint
    (h/call wasm/internal-module "_set_shape_constraint_v" (sr/translate-constraint-v constraint))))

(defn set-shape-constraints
  [constraint-h constraint-v]
  (h/call wasm/internal-module "_clear_shape_constraints")
  (set-constraints-h constraint-h)
  (set-constraints-v constraint-v))

(defn set-shape-hidden
  [hidden]
  (h/call wasm/internal-module "_set_shape_hidden" hidden))

(defn set-shape-hide-fill-on-export
  [hide]
  (h/call wasm/internal-module "_set_shape_hide_fill_on_export" hide))

(defn clear-shape-fills!
  "Clear the fills of the currently-selected shape (call `use-shape` first).
  Equivalent to `set-shape-fills` with an empty collection."
  []
  (when (initialized?)
    (h/call wasm/internal-module "_clear_shape_fills")))

(defn set-shape-bool-type
  [bool-type]
  (props/set-shape-bool-type bool-type))

(defn set-shape-blur
  [blur]
  (props/set-shape-blur blur))

(defn set-shape-background-blur
  [background-blur]
  (props/set-shape-background-blur background-blur))

(defn set-shape-corners
  [corners]
  (let [[r1 r2 r3 r4] (map #(d/nilv % 0) corners)]
    (h/call wasm/internal-module "_set_shape_corners" r1 r2 r3 r4)))

(defn set-flex-layout
  [shape]
  (let [dir        (-> (get shape :layout-flex-dir :row)
                       (sr/translate-layout-flex-dir))
        gap        (get shape :layout-gap)
        row-gap    (get gap :row-gap 0)
        column-gap (get gap :column-gap 0)

        align-items     (-> (get shape :layout-align-items) sr/translate-layout-align-items)
        align-content   (-> (get shape :layout-align-content) sr/translate-layout-align-content)
        justify-items   (-> (get shape :layout-justify-items) sr/translate-layout-justify-items)
        justify-content (-> (get shape :layout-justify-content) sr/translate-layout-justify-content)
        wrap-type       (-> (get shape :layout-wrap-type) sr/translate-layout-wrap-type)

        [padding-top padding-right padding-bottom padding-left] (ctl/paddings shape)]

    (h/call wasm/internal-module
            "_set_flex_layout_data"
            dir
            row-gap
            column-gap
            align-items
            align-content
            justify-items
            justify-content
            wrap-type
            padding-top
            padding-right
            padding-bottom
            padding-left)))

(defn set-grid-layout-data
  [shape]
  (let [dir        (-> (get shape :layout-grid-dir :row)
                       (sr/translate-layout-grid-dir))
        gap        (get shape :layout-gap)
        row-gap    (get gap :row-gap 0)
        column-gap (get gap :column-gap 0)

        align-items     (-> (get shape :layout-align-items) sr/translate-layout-align-items)
        align-content   (-> (get shape :layout-align-content) sr/translate-layout-align-content)
        justify-items   (-> (get shape :layout-justify-items) sr/translate-layout-justify-items)
        justify-content (-> (get shape :layout-justify-content) sr/translate-layout-justify-content)

        [padding-top padding-right padding-bottom padding-left] (ctl/paddings shape)]

    (h/call wasm/internal-module
            "_set_grid_layout_data"
            dir
            row-gap
            column-gap
            align-items
            align-content
            justify-items
            justify-content
            padding-top
            padding-right
            padding-bottom
            padding-left)))

(defn set-grid-layout-rows
  [entries]
  ;; Only allocate when there are entries; an empty list would alloc 0 bytes.
  ;; The wasm side reads an empty buffer as zero rows.
  (when (seq entries)
    (let [size    (mem/get-alloc-size entries GRID-LAYOUT-ROW-U8-SIZE)
          offset  (mem/alloc size)
          dview   (mem/get-data-view)]

      (reduce (fn [offset {:keys [type value]}]
                (-> offset
                    (mem/write-u8 dview (sr/translate-grid-track-type type))
                    (+ 3) ;; padding
                    (mem/write-f32 dview value)
                    (mem/assert-written offset GRID-LAYOUT-ROW-U8-SIZE)))

              offset
              entries)))

  (h/call wasm/internal-module "_set_grid_rows"))

(defn set-grid-layout-columns
  [entries]
  ;; Only allocate when there are entries; an empty list would alloc 0 bytes.
  ;; The wasm side reads an empty buffer as zero columns.
  (when (seq entries)
    (let [size   (mem/get-alloc-size entries GRID-LAYOUT-COLUMN-U8-SIZE)
          offset (mem/alloc size)
          dview  (mem/get-data-view)]

      (reduce (fn [offset {:keys [type value]}]
                (-> offset
                    (mem/write-u8 dview (sr/translate-grid-track-type type))
                    (+ 3) ;; padding
                    (mem/write-f32 dview value)
                    (mem/assert-written offset GRID-LAYOUT-COLUMN-U8-SIZE)))
              offset
              entries)))

  (h/call wasm/internal-module "_set_grid_columns"))

(defn set-grid-layout-cells
  [cells]
  ;; Only allocate when there are cells; an empty collection would alloc 0
  ;; bytes. The wasm side reads an empty buffer as zero cells.
  (when (seq cells)
    (let [size    (mem/get-alloc-size cells GRID-LAYOUT-CELL-U8-SIZE)
          offset  (mem/alloc size)
          dview   (mem/get-data-view)]

      (reduce-kv (fn [offset _ cell]
                   (let [shape-id  (-> (get cell :shapes) first)]
                     (-> offset
                         (mem/write-i32 dview (get cell :row))
                         (mem/write-i32 dview (get cell :row-span))
                         (mem/write-i32 dview (get cell :column))
                         (mem/write-i32 dview (get cell :column-span))

                         (mem/write-u8 dview (sr/translate-align-self (get cell :align-self)))
                         (mem/write-u8 dview (sr/translate-justify-self (get cell :justify-self)))

                         ;; padding
                         (+ 2)

                         (mem/write-uuid dview (d/nilv shape-id uuid/zero))
                         (mem/assert-written offset GRID-LAYOUT-CELL-U8-SIZE))))

                 offset
                 cells)))

  (h/call wasm/internal-module "_set_grid_cells"))

(defn set-grid-layout
  [shape]
  (set-grid-layout-data shape)
  (set-grid-layout-rows (get shape :layout-grid-rows))
  (set-grid-layout-columns (get shape :layout-grid-columns))
  (set-grid-layout-cells (get shape :layout-grid-cells)))

(defn set-layout-data
  [shape]
  (let [[margin-top margin-right margin-bottom margin-left] (ctl/child-margins shape)

        h-sizing      (-> (get shape :layout-item-h-sizing) sr/translate-layout-sizing)
        v-sizing      (-> (get shape :layout-item-v-sizing) sr/translate-layout-sizing)
        align-self    (-> (get shape :layout-item-align-self) sr/translate-align-self)

        max-h         (get shape :layout-item-max-h)
        has-max-h     (some? max-h)
        min-h         (get shape :layout-item-min-h)
        has-min-h     (some? min-h)
        max-w         (get shape :layout-item-max-w)
        has-max-w     (some? max-w)
        min-w         (get shape :layout-item-min-w)
        has-min-w     (some? min-w)
        is-absolute   (boolean (get shape :layout-item-absolute))
        z-index       (get shape :layout-item-z-index)]
    (h/call wasm/internal-module
            "_set_layout_data"
            margin-top
            margin-right
            margin-bottom
            margin-left
            h-sizing
            v-sizing
            has-max-h
            (d/nilv max-h 0)
            has-min-h
            (d/nilv min-h 0)
            has-max-w
            (d/nilv max-w 0)
            has-min-w
            (d/nilv min-w 0)

            (d/nilv align-self 0)
            is-absolute
            (d/nilv z-index 0))))

(defn has-any-layout-prop? [shape]
  (some #(and (keyword? %)
              (str/starts-with? (name %) "layout-"))
        (keys shape)))

(defn clear-layout
  []
  (h/call wasm/internal-module "_clear_shape_layout"))

(defn- set-shape-layout
  [shape]
  (clear-layout)
  (when (ctl/flex-layout? shape)
    (set-flex-layout shape))

  (when (ctl/grid-layout? shape)
    (set-grid-layout shape)))

(defn set-shape-shadows
  [shadows]
  (props/set-shape-shadows shadows))

(defn fonts-from-text-content [content fallback-fonts-only?]
  (let [paragraph-set (first (get content :children))
        paragraphs    (get paragraph-set :children)
        total         (count paragraphs)]
    (loop [index  0
           emoji? false
           langs  #{}]

      (if (< index total)
        (let [paragraph (nth paragraphs index)
              spans    (get paragraph :children)]
          (if (empty? (seq spans))
            (recur (inc index)
                   emoji?
                   langs)

            (let [text   (apply str (map :text spans))
                  emoji? (if emoji? emoji? (cfnt/contains-emoji? text))
                  langs  (cfnt/collect-used-languages langs text)]

              ;; FIXME: this should probably be somewhere else
              (when fallback-fonts-only? (t/write-shape-text spans paragraph text))

              (recur (inc index)
                     emoji?
                     langs))))

        (let [updated-fonts
              (-> #{}
                  (cond-> ^boolean emoji? (cfnt/add-emoji-font))
                  (cfnt/add-noto-fonts langs))
              fallback-fonts (filter #(get % :is-fallback) updated-fonts)]

          (if fallback-fonts-only? updated-fonts fallback-fonts))))))

(defn set-shape-grow-type
  [grow-type]
  (when (initialized?)
    (props/set-shape-grow-type grow-type)))

(defn get-text-warp-bounds
  "Bounds of the bent glyphs of text `id`, relative to its selrect origin
  and unrotated. `nil` when the text is not warped."
  [id]
  (when (initialized?)
    (wselect/use-shape id)
    (let [ptr (h/call wasm/internal-module "_get_text_warp_bounds")]
      (when-not (zero? ptr)
        (let [offset  (mem/->offset-32 ptr)
              heapf32 (mem/get-heap-f32)
              result  {:x (aget heapf32 offset)
                       :y (aget heapf32 (+ offset 1))
                       :width (aget heapf32 (+ offset 2))
                       :height (aget heapf32 (+ offset 3))}]
          (mem/free)
          result)))))

(defn get-text-dimensions
  ([id]
   (wselect/use-shape id)
   (get-text-dimensions))
  ([]
   (if-not (initialized?)
     {:x 0 :y 0 :width 0 :height 0 :max-width 0}
     (let [ptr (h/call wasm/internal-module "_get_text_dimensions")]
       ;; NULL pointer when there is no current shape or it is not a text.
       (when-not (zero? ptr)
         (let [offset    (mem/->offset-32 ptr)
               heapf32   (mem/get-heap-f32)
               width     (aget heapf32 (+ offset 0))
               height    (aget heapf32 (+ offset 1))
               max-width (aget heapf32 (+ offset 2))

               x (aget heapf32 (+ offset 3))
               y (aget heapf32 (+ offset 4))]
           (mem/free)
           {:x x :y y :width width :height height :max-width max-width}))))))

(defn intersect-position-in-shape
  [id position]
  (if (initialized?)
    (let [buffer (uuid/get-u32 id)
          result
          (h/call wasm/internal-module "_intersect_position_in_shape"
                  (aget buffer 0)
                  (aget buffer 1)
                  (aget buffer 2)
                  (aget buffer 3)
                  (:x position)
                  (:y position))]
      (= result 1))
    false))

(defn view-interaction-start!
  []
  (when (and (initialized?)
             (not @page-transition?)
             (not @view-interaction-active?))
    (h/call wasm/internal-module "_set_view_start")
    (reset! view-interaction-active? true)))

(defn view-interaction-end!
  []
  (when (and (initialized?) @view-interaction-active?)
    (perf/begin-measure "render-finish")
    (h/call wasm/internal-module "_set_view_end")
    (perf/end-measure "render-finish")
    (reset! view-interaction-active? false)))

(defn- view-gesture-active?
  "True while a pointer-driven pan or zoom gesture is in progress."
  []
  (let [local (get @st/state :workspace-local)]
    (or (:panning local) (:zooming local))))

(defn finalize-view-interaction!
  "Ends an in-progress pan/zoom view interaction and triggers a full-quality
   render. No-ops when no view interaction is active.

   `finish-panning` runs on every pointerup, so without this guard we would
   call `internal-render` (and WASM `reset_canvas`) on plain clicks."
  []
  (when (and @view-interaction-active? (initialized?))
    (view-interaction-end!)
    ;; Preserve the last presented frame while the new one renders. A plain render
    ;; goes through WASM `reset_canvas`, which clears to the background and
    ;; re-rasterizes the viewport tile by tile — a visible flash on zoomed-in
    ;; views. The content is unchanged across a view-interaction end (only the
    ;; view moved), so there is nothing to clear; SYNC-TILES sets `preserve_target`
    ;; and lets the new tiles replace the old frame in place. Zoom-end already did
    ;; this implicitly (`zoom_changed`); this extends it to pan/resize-triggered
    ;; ends (e.g. selecting a shape opens the options panel and resizes the
    ;; viewport), which previously blanked.
    (internal-render (js/performance.now) wasm/RENDER_FLAG_SYNC_TILES)))

(def render-finish
  (letfn [(do-render []
            ;; Check if context is still initialized before executing
            ;; to prevent errors when navigating quickly
            (when (initialized?)
              (if (view-gesture-active?)
                ;; Pan/zoom pause: render without ending the interaction.
                (internal-render (js/performance.now) wasm/RENDER_FLAG_SYNC_TILES)
                (finalize-view-interaction!))))]
    (fns/debounce do-render DEBOUNCE_DELAY_MS)))

(defn set-view-box
  [zoom vbox]
  ;; Frozen during page transition: tile atlas is empty/incomplete and
  ;; render_from_cache would present a blank workspace.
  (if @page-transition?
    (reset! viewport-dirty-during-transition? true)
    (when (initialized?)
      (perf/begin-measure "set-view-box")
      (view-interaction-start!)
      (h/call wasm/internal-module "_set_view" zoom (- (:x vbox)) (- (:y vbox)))
      (perf/end-measure "set-view-box")

      (perf/begin-measure "render-from-cache")
      (h/call wasm/internal-module "_render_from_cache" 0)
      (render-finish)
      (perf/end-measure "render-from-cache"))))

(defn sync-workspace-local-viewport!
  "Pushes `[:workspace-local :zoom]` and `:vbox` into WASM."
  [state]
  (when (initialized?)
    (let [zoom (get-in state [:workspace-local :zoom])
          vbox (get-in state [:workspace-local :vbox])]
      (when (and zoom vbox)
        (set-view-box zoom vbox)))))

(defn- ensure-text-content
  "Guarantee that the shape always sends a valid text tree to WASM. When the
  content is nil (freshly created text) we fall back to
  tc/default-text-content so the renderer receives typography information."
  [content]
  (or content (tc/default-text-content)))

(def ^:private empty-text-font-state
  {:font-index {} :pending-faces #{}})

(defn- text-font-face-keys-state
  "All font-face keys for the `text-content-fonts` of a text, and the subset
  not WASM-ready yet."
  [{:keys [fonts fallback-fonts]}]
  (reduce
   (fn [acc font]
     (let [font-data (f/make-font-data font)
           key       (f/font-data-key font-data)
           pending?  (not (f/font-ready? font-data))]
       (-> acc
           (update :font-face-keys conj key)
           (cond-> pending?
             (update :pending-font-face-keys conj key)))))
   {:font-face-keys #{} :pending-font-face-keys #{}}
   (into #{} (concat fonts fallback-fonts))))

(defn- acc-text-font-state
  [{:keys [font-index pending-faces]} id font-face-keys pending-font-face-keys]
  {:font-index (reduce (fn [idx face]
                         (update idx face (fnil conj #{}) id))
                       font-index
                       (or font-face-keys #{}))
   :pending-faces (into (or pending-faces #{})
                        (or pending-font-face-keys #{}))})

(defn text-font-state-for-shape
  "Build the font-face index for a single text shape (incremental updates)."
  [shape]
  (if (cfh/text-shape? shape)
    (let [content (ensure-text-content (:content shape))
          {:keys [font-face-keys pending-font-face-keys]}
          (text-font-face-keys-state (text-content-fonts content))]
      (acc-text-font-state empty-text-font-state
                           (:id shape)
                           font-face-keys
                           pending-font-face-keys))
    empty-text-font-state))

(defn- shape-ids-for-pending-fonts
  [{:keys [font-index pending-faces]}]
  (when (seq pending-faces)
    (into #{}
          (mapcat #(get font-index % []))
          pending-faces)))

(defn- set-object-host-attrs
  "Host-specific attrs after structural upload (text/svg-raw/grid; optionally
   fills/strokes). When `skip-layout?` is true, flex+layout-item were already in
   the batch; only grid tracks/cells are applied here. When
   `skip-fills-strokes?` is true, fill/stroke records were already in the batch;
   only image fetches remain.

   Always `use-shape` first: after a multi-shape batch the WASM current shape is
   the last record in the chunk, not this shape."
  [shape objects skip-layout? & {:keys [skip-fills-strokes?] :or {skip-fills-strokes? false}}]
  (let [id      (dm/get-prop shape :id)
        type    (dm/get-prop shape :type)
        fills   (get shape :fills)
        strokes (if (= type :group) [] (get shape :strokes))
        content (let [content (get shape :content)]
                  (if (= type :text)
                    (ensure-text-content content)
                    content))
        write-fills-strokes? (not skip-fills-strokes?)
        needs-current? (or write-fills-strokes?
                           (= type :text)
                           (and (some? content) (= type :svg-raw))
                           (if skip-layout?
                             (ctl/grid-layout? shape)
                             true))]

    (when needs-current?
      (wselect/use-shape id))

    (when (and (some? content) (= type :svg-raw))
      (set-shape-svg-raw-content (get-static-markup shape objects)))

    (if skip-layout?
      (when (ctl/grid-layout? shape)
        (set-grid-layout shape))
      (do (set-shape-layout shape)
          (set-layout-data shape)))

    (let [is-text? (= type :text)
          text-fonts (when is-text? (text-content-fonts content))
          {:keys [font-face-keys pending-font-face-keys]}
          (when is-text? (text-font-face-keys-state text-fonts))
          text-content-pending (when is-text? (upload-text-content id content text-fonts))
          pending-thumbnails (into [] (concat
                                       text-content-pending
                                       (when is-text? (set-shape-text-images id content true))
                                       (set-shape-fills id fills true write-fills-strokes?)
                                       (set-shape-strokes id strokes true write-fills-strokes?)))
          pending-full (into [] (concat
                                 (when is-text? (set-shape-text-images id content false))
                                 (set-shape-fills id fills false write-fills-strokes?)
                                 (set-shape-strokes id strokes false write-fills-strokes?)))]
      {:thumbnails pending-thumbnails
       :full pending-full
       :font-face-keys (or font-face-keys #{})
       :pending-font-face-keys (or pending-font-face-keys #{})})))

(defn set-object
  [shape objects]
  (if-not (and shape (wasm/live?))
    {:thumbnails [] :full [] :font-face-keys #{} :pending-font-face-keys #{}}
    (do
      (perf/begin-measure "set-object")
      (let [prepared (serialize-shape/serialize-shape shape)
            result (set-object-host-attrs prepared objects false)]
        (perf/end-measure "set-object")
        result))))

(defn- update-text-layouts
  "Synchronously update text layouts for all shapes and send rect updates
   to the worker index."
  [text-ids]
  (run! text-api/update-layout-for text-ids))

(defn- force-update-text-layouts
  "Like update-text-layouts but forces a relayout. Use after pending fonts
   resolve so layouts (and the extrect/tiles derived from them) use real glyph
   metrics instead of fallback-font estimates."
  [text-ids]
  (run! f/force-update-text-layout text-ids))

(defn- text-size-stale?
  "Check if the WASM-measured dimensions of an auto-grow text shape differ
   from its stored size by more than `tolerance` on an axis that grows and
   does not fill its layout parent."
  [{:keys [id] :as shape} tolerance]
  (when-let [{:keys [width height]} (get-text-dimensions id)]
    (gsht/text-size-drifted? shape width height tolerance)))

(defonce ^:private pending-stale-selrect-ids (atom #{}))
(defonce ^:private stale-selrect-sync-token (atom 0))

(defn- flush-stale-selrect-sync!
  []
  (when-let [ids (seq (first (reset-vals! pending-stale-selrect-ids #{})))]
    (st/emit! (ptk/data-event ::stale-text-selrects {:ids (vec ids)}))))

(defn- schedule-stale-selrect-sync!
  "Coalesce stale-selrect emissions and defer until the first viewport tile
   pass completes, then run on idle so page load can paint first."
  [stale-ids]
  (swap! pending-stale-selrect-ids into stale-ids)
  (let [token (swap! stale-selrect-sync-token inc)
        flush-on-idle!
        (fn []
          (when (= token @stale-selrect-sync-token)
            (timers/schedule-on-idle
             (fn []
               (when (= token @stale-selrect-sync-token)
                 (flush-stale-selrect-sync!))))))]
    (listen-tiles-render-complete-once! flush-on-idle!)))

(defn- sync-stale-text-selrects!
  "Emit the ids of auto-grow text shapes whose stored size drifted from the
   measured layout on an axis that grows and does not fill its layout
   parent, so the workspace resizes them (data-event instead of a
   direct call to avoid a circular dependency; see the watcher in
   `app.main.data.workspace/initialize-workspace`). The default tolerance is
   0.1px, as in the classic renderer."
  ([shapes]
   (sync-stale-text-selrects! shapes 0.1))
  ([shapes tolerance]
   (let [stale-ids (into []
                         (comp (filter cfh/text-shape?)
                               (filter (comp #{:auto-width :auto-height} :grow-type))
                               (filter #(text-size-stale? % tolerance))
                               (map :id))
                         shapes)]
     (when (seq stale-ids)
       (schedule-stale-selrect-sync! stale-ids)))))

(defn- shape-ids-for-failed-fonts
  "Ids of the texts that use a face that failed to load. WASM lays them out
   with a fallback font, so their measured size must not be saved: it would
   be wrong and the heal records no undo step."
  [{:keys [font-index]}]
  (into #{}
        (comp (filter f/font-failed?) (mapcat font-index))
        (keys font-index)))

(defn- sync-loaded-text-selrects
  "Check the auto-grow texts just loaded into WASM, so a text whose stored
   size came from elsewhere (e.g. a component sync while its page was closed)
   is resized to its layout. Texts still waiting for a font are left to
   `relayout-after-fonts!`, which checks them once the font arrives, with
   its own 0.1px tolerance. Texts using a face that failed to load are
   skipped: their layout comes from a fallback font and would save a wrong
   size with no undo step. This check runs on every page load, so it uses
   1px: the classic renderer stores whole-pixel sizes and WASM fractional
   ones, and a finer tolerance would rewrite the same texts each time a page
   opens."
  [shapes text-font-state]
  (let [skip-ids (into (or (shape-ids-for-pending-fonts text-font-state) #{})
                       (shape-ids-for-failed-fonts text-font-state))]
    (sync-stale-text-selrects! (into [] (remove (comp skip-ids :id)) shapes) 1)))

(defn- relayout-after-fonts!
  "Relayout text shapes once their pending fonts have resolved. Font fetches
   are deduped per URL, so only shapes that use a not-yet-ready face at upload
   time need a forced relayout; then re-sync selrects that drifted for those
   shapes only, leaving out the texts whose face failed to load."
  [shapes text-font-state]
  (let [text-ids (into [] (comp (filter cfh/text-shape?) (map :id)) shapes)
        affected-ids (or (shape-ids-for-pending-fonts text-font-state) #{})
        shapes-by-id (d/index-by :id shapes)]
    (when (seq text-ids)
      (if (seq affected-ids)
        (let [failed-ids      (shape-ids-for-failed-fonts text-font-state)
              affected-shapes (into []
                                    (comp (remove failed-ids) (keep shapes-by-id))
                                    affected-ids)]
          (force-update-text-layouts affected-ids)
          (sync-stale-text-selrects! affected-shapes))
        (update-text-layouts text-ids)))))

(defn process-pending
  [shapes thumbnails full text-font-state on-complete]
  (let [generation @load-generation
        pending-thumbnails
        (d/index-by :key :callback thumbnails)

        pending-full
        (d/index-by :key :callback full)]

    ;; Run text layouts synchronously so shapes are immediately correct.
    (let [text-ids (into [] (comp (filter cfh/text-shape?) (map :id)) shapes)]
      (when (seq text-ids)
        (update-text-layouts text-ids)))

    (if (or (seq pending-thumbnails) (seq pending-full))
      (->> (rx/concat
            (->> (rx/from (vals pending-thumbnails))
                 (rx/merge-map (fn [callback] (if (fn? callback) (callback) (rx/empty))))
                 (rx/reduce conj [])
                 (rx/catch #(rx/empty)))
            (->> (rx/from (vals pending-full))
                 (rx/mapcat (fn [callback] (if (fn? callback) (callback) (rx/empty))))
                 (rx/reduce conj [])
                 (rx/catch #(rx/empty))))
           (rx/subs!
            noop-fn
            noop-fn
            (fn []
              ;; Callers wait on `on-complete` (worker jobs hold the serial
              ;; queue), so it must run even when the relayout throws.
              (try
                (when (= generation @load-generation)
                  (relayout-after-fonts! shapes text-font-state)
                  (request-render "images-loaded"))
                (finally
                  (when (fn? on-complete) (on-complete)))))))
      ;; No pending images — complete immediately.
      (when on-complete (on-complete)))))

(defn process-objects
  "Takes multiple shapes, calling `set-object` for each one and accumulating
  their thumbnails, full-image callbacks, and text font state. Then calls
  `process-pending` once for the whole batch, so text layouts are updated for
  all shapes after pending fonts and images are processed."
  [shapes objects]
  (let [total-shapes (count shapes)
        {:keys [thumbnails full text-font-state]}
        (loop [index 0
               thumbnails-acc (transient [])
               full-acc (transient [])
               font-state-acc empty-text-font-state]
          (if (< index total-shapes)
            (let [shape (nth shapes index)
                  {:keys [thumbnails full font-face-keys pending-font-face-keys]}
                  (set-object shape objects)]
              (recur (inc index)
                     (reduce conj! thumbnails-acc thumbnails)
                     (reduce conj! full-acc full)
                     (acc-text-font-state font-state-acc
                                          (:id shape)
                                          font-face-keys
                                          pending-font-face-keys)))
            {:thumbnails (persistent! thumbnails-acc)
             :full (persistent! full-acc)
             :text-font-state font-state-acc}))]
    (process-pending shapes thumbnails full text-font-state noop-fn)))

(def ^:private ^:const BATCH_MAX_SHAPES 512)

(defn- process-shapes-chunk
  "Process up to `BATCH_MAX_SHAPES` shapes starting at `start-index`.

   Structural attrs are uploaded in one `_set_shapes_batch` FFI per chunk;
   host-specific attrs (fills/strokes/text/grid/path) stay per-shape.

   Returns {:thumbnails [...] :full [...] :text-font-state {...} :next-index n}"
  [shapes objects start-index thumbnails-acc full-acc text-font-state-acc]
  (let [total     (count shapes)
        end-index (min total (+ start-index BATCH_MAX_SHAPES))
        chunk     (into [] (subvec (if (vector? shapes) shapes (vec shapes))
                                   start-index end-index))
        prepared  (serialize-shape/serialize-shapes-batch
                   chunk
                   {:include-layout? true
                    :include-fills-strokes? true})]

    (loop [xs prepared
           t-acc (transient thumbnails-acc)
           f-acc (transient full-acc)
           font-state-acc text-font-state-acc]
      (if-let [shape (first xs)]
        (let [{:keys [thumbnails full font-face-keys pending-font-face-keys]}
              (set-object-host-attrs shape objects true :skip-fills-strokes? true)]
          (recur (next xs)
                 (reduce conj! t-acc thumbnails)
                 (reduce conj! f-acc full)
                 (acc-text-font-state font-state-acc
                                      (:id shape)
                                      font-face-keys
                                      pending-font-face-keys)))
        {:thumbnails (persistent! t-acc)
         :full (persistent! f-acc)
         :text-font-state font-state-acc
         :next-index end-index}))))

(defn- set-objects-async
  "Asynchronously process shapes in time-budgeted chunks, yielding to the
   browser between chunks so the UI stays responsive.
   Returns a promise that resolves when all shapes are processed."
  [shapes objects render-callback on-shapes-ready on-resources-ready]
  (let [total-shapes (count shapes)
        generation   @load-generation
        stale?       #(not= generation @load-generation)]
    (p/create
     (fn [resolve _reject]
       (letfn [(process-next-chunk [index thumbnails-acc full-acc text-font-state-acc]
                 (cond
                   ;; The renderer was torn down; the next one has its own load.
                   (stale?)
                   (resolve nil)

                   (< index total-shapes)
                   ;; Process one time-budgeted chunk
                   (let [{:keys [thumbnails full text-font-state next-index]}
                         (process-shapes-chunk shapes objects index
                                               thumbnails-acc full-acc text-font-state-acc)]
                     ;; Yield to browser, then continue with next chunk
                     (-> (yield-to-browser)
                         (p/then (fn [_]
                                   (process-next-chunk next-index thumbnails full text-font-state)))))
                   ;; All chunks done - finalize
                   :else
                   (do
                     (perf/end-measure "set-objects")

                     ;; Notify that shapes are loaded and tiles rebuilt
                     (when on-shapes-ready (on-shapes-ready))
                     (if-not (wasm/live?)
                       (do
                         (end-shapes-loading!)
                         (resolve nil))
                       (do
                         ;; Show shapes immediately: end loading overlay + unblock rendering
                         (h/call wasm/internal-module "_end_loading")
                         (end-shapes-loading!)

                         ;; Rebuild the tile index so _render knows which shapes
                         ;; map to which tiles after a page switch.
                         (h/call wasm/internal-module "_set_view_end")
                         (reset! view-interaction-active? false)

                         ;; Text layouts must run after _end_loading (they
                         ;; depend on state that is only correct when loading
                         ;; is false).  Each call touch_shape → touched_ids.
                         (let [text-ids (into [] (comp (filter cfh/text-shape?) (map :id)) shapes)]
                           (when (seq text-ids)
                             (update-text-layouts text-ids)
                             (sync-loaded-text-selrects shapes text-font-state-acc)))
                         (if render-callback
                           (render-callback)
                           (request-render "set-objects-complete"))
                         (ug/dispatch! (ug/event "penpot:wasm:set-objects"))
                         (resolve nil)

                         ;; Kick off image fetches in the background.
                         ;; The promise is already resolved so these don't
                         ;; block the caller. Export waits for this work:
                         ;; `on-resources-ready` runs only after the images
                         ;; and fonts queued with the shapes have settled.
                         (let [pending-thumbnails (d/index-by :key :callback thumbnails-acc)
                               pending-full       (d/index-by :key :callback full-acc)
                               finish-resources
                               (fn []
                                 (when-not (stale?)
                                   (when (fn? on-resources-ready)
                                     (on-resources-ready))))]
                           (if (or (seq pending-thumbnails) (seq pending-full))
                             (->> (rx/concat
                                   (->> (rx/from (vals pending-thumbnails))
                                        (rx/merge-map
                                         (fn [callback]
                                           (if (fn? callback) (callback) (rx/empty))))
                                        (rx/reduce conj []))
                                   (->> (rx/from (vals pending-full))
                                        (rx/mapcat
                                         (fn [callback]
                                           (if (fn? callback) (callback) (rx/empty))))
                                        (rx/reduce conj [])))
                                  (rx/subs!
                                   noop-fn
                                   (fn [_] (finish-resources))
                                   (fn []
                                     (when-not (stale?)
                                       (relayout-after-fonts! shapes text-font-state-acc)
                                       (request-render "images-loaded"))
                                     (finish-resources))))
                             (finish-resources))))))))]
         (process-next-chunk 0 [] [] empty-text-font-state))))))


;; This is a version of process-pending that doesn't have sideffects
;; with like request render or update layout.
(defn- process-pending-no-sideffects
  [thumbnails full on-complete]
  (let [pending-thumbnails
        (d/index-by :key :callback thumbnails)

        pending-full
        (d/index-by :key :callback full)]

    (if (or (seq pending-thumbnails) (seq pending-full))
      (->> (rx/concat
            (->> (rx/from (vals pending-thumbnails))
                 (rx/merge-map (fn [callback] (if (fn? callback) (callback) (rx/empty))))
                 (rx/reduce conj [])
                 (rx/catch #(rx/empty)))
            (->> (rx/from (vals pending-full))
                 (rx/mapcat (fn [callback] (if (fn? callback) (callback) (rx/empty))))
                 (rx/reduce conj [])
                 (rx/catch #(rx/empty))))
           (rx/subs!
            noop-fn
            noop-fn
            (fn []
              (when (fn? on-complete) (on-complete)))))
      ;; No pending images — complete immediately.
      (when on-complete (on-complete)))))

(defn set-objects-callback
  "Sets the shapes and when the async operations are done calls the callback. Won't
  interact with the rendering pipeline, this call is only to set the model (used currently
  in the viewer)."
  [shapes objects set-objects-cb]
  (let [total-shapes (count shapes)
        {:keys [thumbnails full]}
        (loop [index 0 thumbnails-acc (transient []) full-acc (transient [])]
          (if (< index total-shapes)
            (let [shape (nth shapes index)
                  {:keys [thumbnails full]} (set-object shape objects)]
              (recur (inc index)
                     (reduce conj! thumbnails-acc thumbnails)
                     (reduce conj! full-acc full)))
            {:thumbnails (persistent! thumbnails-acc) :full (persistent! full-acc)}))]

    (process-pending-no-sideffects thumbnails full set-objects-cb)))

(defn- set-objects-sync
  "Synchronously process all shapes (for small shape counts)."
  [shapes objects render-callback on-shapes-ready on-resources-ready]
  (let [generation   @load-generation
        prepared     (serialize-shape/serialize-shapes-batch
                      shapes
                      {:include-layout? true
                       :include-fills-strokes? true})
        total-shapes (count prepared)
        {:keys [thumbnails full text-font-state]}
        (loop [index 0
               thumbnails-acc (transient [])
               full-acc (transient [])
               font-state-acc empty-text-font-state]
          (if (< index total-shapes)
            (let [shape (nth prepared index)
                  {:keys [thumbnails full font-face-keys pending-font-face-keys]}
                  (set-object-host-attrs shape objects true :skip-fills-strokes? true)]
              (recur (inc index)
                     (reduce conj! thumbnails-acc thumbnails)
                     (reduce conj! full-acc full)
                     (acc-text-font-state font-state-acc
                                          (:id shape)
                                          font-face-keys
                                          pending-font-face-keys)))
            {:thumbnails (persistent! thumbnails-acc)
             :full (persistent! full-acc)
             :text-font-state font-state-acc}))]
    (perf/end-measure "set-objects")
    (when on-shapes-ready (on-shapes-ready))
    (when (wasm/live?)
      ;; Rebuild the tile index so _render knows which shapes
      ;; map to which tiles after a page switch.
      (h/call wasm/internal-module "_set_view_end")
      (reset! view-interaction-active? false)
      (process-pending shapes thumbnails full text-font-state
                       (fn []
                         (when render-callback (render-callback))
                         (when (= generation @load-generation)
                           (when-not render-callback
                             (request-render "set-objects-sync-complete"))
                           (ug/dispatch! (ug/event "penpot:wasm:set-objects"))
                           (when (fn? on-resources-ready)
                             (on-resources-ready)))))
      (sync-loaded-text-selrects shapes text-font-state))))

(defn get-render-shape
  "Return the shape `id` of `objects` to send to the renderer, or nil
  when it has no id. A page that lost its root keeps an id-less stub
  `{:shapes [...]}` under `uuid/zero` (#13243): rebuild the root for it."
  [objects id]
  (let [shape (get objects id)]
    (cond
      (some? (:id shape))                  shape
      (and (some? shape) (= uuid/zero id)) (ctp/make-root-shape objects))))

(defn- shapes-in-tree-order
  "Returns shapes sorted in tree order (parents before children).
   This ensures parent shapes are processed before their children,
   maintaining proper shape reference consistency in WASM."
  [objects]
  ;; Get IDs in tree order starting from root (uuid/zero)
  ;; If root doesn't exist (e.g., filtered thumbnail data), fall back to
  ;; finding top-level shapes (those without a parent in objects) and
  ;; traversing from there.
  (let [root    (get-render-shape objects uuid/zero)
        objects (cond-> objects (some? root) (assoc uuid/zero root))

        ordered-ids
        (if (contains? objects uuid/zero)
          (cfh/get-children-ids-with-self objects uuid/zero)
          (->> objects
               (remove (fn [[_ shape]] (contains? objects (:parent-id shape))))
               (mapcat (fn [[id _]] (cfh/get-children-ids-with-self objects id)))))]
    (into []
          (keep #(get-render-shape objects %))
          ordered-ids)))

(defn set-objects
  "Set all shape objects for rendering.

   Shapes are processed in tree order (parents before children)
   to maintain proper shape reference consistency in WASM.

   on-shapes-ready is an optional callback invoked right after shapes are
   loaded into WASM (and tiles rebuilt for async). It fires before image
   loading begins, allowing callers to reveal the page content during
   transitions."
  ([objects]
   (set-objects objects nil nil false))
  ([objects render-callback]
   (set-objects objects render-callback nil false))
  ([objects render-callback on-shapes-ready force-sync]
   (set-objects objects render-callback on-shapes-ready force-sync nil))
  ([objects render-callback on-shapes-ready force-sync on-resources-ready]
   (when (wasm/live?)
     (perf/begin-measure "set-objects")
     ;; Pruned, not emptied: the texts kept on the page stay editable with
     ;; their styles while a large page loads.
     (text-editor/retain-cached-contents objects)
     (let [shapes (shapes-in-tree-order objects)
           total-shapes (count shapes)]
       (if (or force-sync (< total-shapes ASYNC_THRESHOLD))
         (set-objects-sync shapes objects render-callback on-shapes-ready on-resources-ready)
         (do
           (begin-shapes-loading!)
           (h/call wasm/internal-module "_begin_loading")
           ;; NOTE: to render a loading overlay in the future
           ;;  (when-not on-shapes-ready
           ;;    (h/call wasm/internal-module "_render_loading_overlay"))
           (try
             (-> (set-objects-async shapes objects render-callback on-shapes-ready on-resources-ready)
                 (p/catch (fn [error]
                            (h/call wasm/internal-module "_end_loading")
                            (end-shapes-loading!)
                            (js/console.error "Async WASM shape loading failed" error))))
             (catch :default error
               (h/call wasm/internal-module "_end_loading")
               (end-shapes-loading!)
               (js/console.error "Async WASM shape loading failed" error)
               (throw error)))
           nil))))))

(defn clear-focus-mode
  []
  (when (initialized?)
    (h/call wasm/internal-module "_clear_focus_mode")
    (request-render "clear-focus-mode")))

(defn set-focus-mode
  [entries]
  (when (and (initialized?) (not ^boolean (empty? entries)))
    (let [size   (mem/get-alloc-size entries UUID-U8-SIZE)
          offset (mem/alloc->offset-32 size)
          heap   (mem/get-heap-u32)]

      (reduce (fn [offset id]
                (mem.h32/write-uuid offset heap id))
              offset
              entries)

      (h/call wasm/internal-module "_set_focus_mode")
      (request-render "set-focus-mode"))))

(defn clear-render-include-filter!
  "Clear the viewer include filter (render all shapes in the subtree again)."
  []
  (when (initialized?)
    (h/call wasm/internal-module "_clear_render_include_filter")))

(defn set-render-include-filter!
  "Restrict the next render to `shape-ids` and descendants of whitelisted nodes.
  Used for viewer fixed-scroll layers; does not change shape hidden flags."
  [shape-ids]
  (when (and (initialized?) (seq shape-ids))
    (let [ids    (vec shape-ids)
          size   (mem/get-alloc-size ids UUID-U8-SIZE)
          offset (mem/alloc->offset-32 size)
          heap   (mem/get-heap-u32)]
      (reduce (fn [offset id]
                (mem.h32/write-uuid offset heap id))
              offset
              ids)
      (h/call wasm/internal-module "_set_render_include_filter"))))

(defn set-structure-modifiers
  [entries]
  (when (initialized?)
    (modifiers/set-structure-modifiers entries)))

;; Axes the pixel grid rounds, as `propagate_modifiers` expects them.
(defn propagate-modifiers
  "Propagates geometry transforms when the renderer is ready.

  Args:
    entries: Collection of [uuid {:transform matrix :kind kind}].
    snap-pixel?: Whether to round geometry to the pixel grid.
    snap-ignore-axis: Axis to leave unsnapped, :x, :y or nil.

  Returns:
    A vector of [uuid matrix], or [] for an unavailable renderer or empty
    entries."
  [entries snap-pixel? snap-ignore-axis]
  (if (initialized?)
    (modifiers/propagate-modifiers entries snap-pixel? snap-ignore-axis)
    []))

(defn get-selection-rect
  [entries]

  (when (and (initialized?) (not ^boolean (empty? entries)))
    (let [size    (mem/get-alloc-size entries UUID-U8-SIZE)
          offset  (mem/alloc->offset-32 size)
          heapu32 (mem/get-heap-u32)]

      (reduce (fn [offset id]
                (mem.h32/write-uuid offset heapu32 id))
              offset
              entries)

      (let [offset (-> (h/call wasm/internal-module "_get_selection_rect")
                       (mem/->offset-32))
            result (dr/read-selection-rect (mem/get-heap-f32) offset)]
        (mem/free)
        result))))

(defn set-canvas-background
  [background]
  (when (initialized?)
    (let [rgba (sr-clr/hex->u32argb background 1)]
      ;; Background is baked into every tile. Cancel Partial/ViewportReady so we
      ;; do not continue a progressive pass whose tile cache was just cleared —
      ;; that drops already-finished tiles from the queue and leaves bg-only holes.
      (stop-progressive-render!)
      (h/call wasm/internal-module "_set_canvas_background" rgba)
      (request-render "set-canvas-background"))))

(defn clean-modifiers
  []
  (when (initialized?)
    (modifiers/clean-modifiers)))

(defn set-modifiers-start
  "Enables interactive rendering for shape transforms when the renderer is ready."
  []
  (when (initialized?)
    (modifiers/set-modifiers-start)))

(defn set-modifiers-end
  "Ends interactive rendering for shape transforms when the renderer is ready.

  A subsequent render produces the final full-quality image."
  []
  (when (initialized?)
    (modifiers/set-modifiers-end)))

(defn set-modifiers
  [entries]
  (when (initialized?)
    (assert (vector? entries) "expected a vector for `set-modifiers`")
    (when (seq entries)
      (modifiers/set-modifiers entries)
      (request-render "set-modifiers"))))

(defn initialize-viewport
  [base-objects zoom vbox &
   {:keys [background background-opacity on-render on-shapes-ready force-sync page-id]
    :or {background-opacity 1}}]
  (when (wasm/live?)
    (let [rgba (when background (sr-clr/hex->u32argb background background-opacity))
          total-shapes (count (vals base-objects))
          generation @load-generation]

      ;; Stop Partial/ViewportReady follow-ups before we clear the shapes pool.
      (stop-progressive-render!)
      (when page-id (reset-page-export-ready))
      (when rgba (h/call wasm/internal-module "_set_canvas_background" rgba))
      (h/call wasm/internal-module "_set_view" zoom (- (:x vbox)) (- (:y vbox)))
      (h/call wasm/internal-module "_init_shapes_pool" total-shapes)
      (set-objects base-objects on-render on-shapes-ready force-sync
                   (when page-id
                     (fn []
                       (when (= generation @load-generation)
                         (mark-page-export-ready page-id))))))))

(defn- run-resource-callbacks!
  [entries]
  (if (seq entries)
    (p/create
     (fn [resolve _reject]
       (->> (rx/from (vals (d/index-by :key :callback entries)))
            (rx/merge-map (fn [callback] (if (fn? callback) (callback) (rx/empty))))
            (rx/reduce conj [])
            (rx/subs! (fn [_] (resolve nil))
                      (fn [_cause] (resolve nil))
                      (fn [] (resolve nil))))))
    (p/resolved nil)))

(defn- replay-font-resources!
  [fonts]
  (let [pending (into [] (f/store-fonts fonts))]
    (run-resource-callbacks! pending)))

(defn- derive-font-resources
  [base-objects payload-fonts]
  (let [object-fonts
        (->> (vals base-objects)
             (filter cfh/text-shape?)
             (mapcat (fn [shape]
                       (let [content (ensure-text-content (:content shape))
                             direct-fonts (f/get-content-fonts content)
                             ;; `true` would call `write-shape-text`, which requires
                             ;; an active current shape in WASM and can panic during
                             ;; reload pre-processing. We only need fallback font
                             ;; discovery here, so use side-effect free mode.
                             fallback-fonts (fonts-from-text-content content false)]
                         (concat direct-fonts fallback-fonts))))
             (into #{}))]
    (into [] (set (concat payload-fonts object-fonts)))))

(defn- replay-image-resources!
  [image-resources]
  (let [pending
        (into []
              (keep (fn [{:keys [shape-id image-id thumbnail?]}]
                      (when (and (uuid? image-id) (or (nil? shape-id) (uuid? shape-id)))
                        (fetch-image (or shape-id uuid/zero) image-id (boolean thumbnail?)))))
              image-resources)]
    (run-resource-callbacks! pending)))

(defn- wait-next-frame!
  []
  (p/create
   (fn [resolve _reject]
     (timers/raf (fn [] (resolve nil))))))

(defn resize-viewbox
  "Resizes the WASM viewbox. No-ops unless the GL context is live
  (`wasm/live?`), so callers cannot hit `_resize_viewbox` during
  teardown / pre-init after WebGL context loss. Allowed during reload
  once re-init has succeeded."
  [width height]
  (when (wasm/live?)
    (h/call wasm/internal-module "_resize_viewbox" width height)))

(defn set-viewer-viewport!
  "Update viewer zoom/pan and rebuild the tile index (frame hops in the viewer).
  `vbox` must have at least `:x` and `:y` keys (design-space top-left corner)."
  [zoom vbox]
  (when (initialized?)
    (h/call wasm/internal-module "_set_view" zoom (- (:x vbox)) (- (:y vbox)))
    (h/call wasm/internal-module "_set_view_end")
    (reset! view-interaction-active? false)))

(defn- debug-flags
  []
  (cond-> 0
    (dbg/enabled? :wasm-viewbox)
    (bit-or 2r00000000000000000000000000000001)
    (contains? cf/flags :render-wasm-info)
    (bit-or 2r00000000000000000000000000001000)))

(defn set-render-options!
  "Updates WASM render options with a new DPR value."
  [new-dpr]
  (when (wasm/live?)
    (h/call wasm/internal-module "_set_render_options" (debug-flags) new-dpr)))

(defn resize-offscreen-canvas!
  "Resize a persistent OffscreenCanvas to new physical-pixel dimensions and
  update the WASM render surfaces accordingly (via `_resize_viewbox`). The
  design state (shape pool) is preserved so `set-objects` is not needed again."
  [canvas new-physical-w new-physical-h]
  (when (wasm/live?)
    (let [dpr     (get-dpr)
          [pw ph] (webgl/clamp-physical-size new-physical-w new-physical-h)]
      (set! (.-width canvas) pw)
      (set! (.-height canvas) ph)
      (set-render-options! dpr)
      (resize-viewbox (/ new-physical-w dpr) (/ new-physical-h dpr)))))

(defn resize-canvas!
  "Sizes the canvas drawing buffer, the WASM render surface and the DPR from a
   single source of truth (the canvas CSS client size) so the GL framebuffer
   and the Skia target surface stay the same size. A size mismatch leaves an
   unpainted strip on the top/right edges because the GL framebuffer origin is
   bottom-left, so a smaller Skia surface is anchored to the bottom-left of the
   larger drawing buffer."
  ([canvas]
   (resize-canvas! canvas (get-dpr)))
  ([canvas new-dpr]
   (when (wasm/live?)
     (let [[css-w css-h]   (webgl/canvas-css-size canvas new-dpr)
           css-w           (mth/max 1 css-w)
           css-h           (mth/max 1 css-h)
           [phys-w phys-h] (webgl/clamp-physical-size
                            (mth/floor (* css-w new-dpr))
                            (mth/floor (* css-h new-dpr)))]
       (set! (.-width ^js canvas) phys-w)
       (set! (.-height ^js canvas) phys-h)
       (set-render-options! new-dpr)
       (resize-viewbox css-w css-h)))))

(defn- emit-webgl-event
  "Send a WebGL audit event with the environment details. Built as a plain
  data event so this namespace does not load `app.main.data.event`, which
  the worker build cannot run."
  [event-name props]
  (st/emit! (ptk/data-event ::ev/event
                            (merge (webgl/get-environment)
                                   {::ev/origin "workspace"}
                                   props
                                   {::ev/name event-name}))))

(defn- on-webgl-context-lost
  [event]
  (dom/prevent-default event)
  ;; End any in-flight page transition
  (end-page-transition!)
  ;; Keep the last rendered pixels visible while context is lost/recovering.
  (reset! transition-reveal-rulers? false) ; snapshot has rulers baked in
  (start-context-loss-overlay!)
  (when-let [snapshot wasm/canvas-snapshot]
    (reset! transition-image* snapshot))
  (reset! wasm/context-lost? true)
  (st/async-emit!
   (ntf/show {:content (tr "webgl.webgl-context-lost.toast")
              :type :toast
              :level :warning
              :timeout 5000}))
  (st/emit! (drw/context-lost))
  (emit-webgl-event "webgl-context-lost" {}))

(defn- on-webgl-context-restored
  [event]
  (dom/prevent-default event)
  ;; Keep `context-lost?` / `:render-state :lost` until reload finishes.
  ;; Emitting `context-restored` early flips the UI out of inspect/read-only,
  ;; which can call into WASM while `reload-renderer!` is still between
  ;; `clear-canvas` and re-init (panic). `reloading?` is owned by
  ;; `reload-renderer!`.
  (let [payload (build-reload-payload)]
    (-> (reload-renderer! payload)
        (p/then (fn [_]
                  ;; `init-canvas-context` already cleared the lost atom; emit
                  ;; only after the full reload so layout/viewport sync runs
                  ;; against a live renderer with `wasm/ready?` true.
                  (st/emit! (drw/context-restored))
                  (emit-webgl-event "webgl-context-restored" {})
                  (listen-tiles-render-complete-once! end-context-loss-overlay!)
                  (st/async-emit!
                   (ntf/show {:content (tr "webgl.webgl-context-recovered.toast")
                              :type :toast
                              :level :success
                              :timeout 3000}))))
        (p/catch (fn [cause]
                   (end-context-loss-overlay!)
                   (log/error :hint "wasm reload after context restore failed"
                              :cause cause)
                   nil)))))

;; Stable listener identities, so `removeEventListener` matches across hot reloads
(defonce ^:private webgl-context-lost-listener
  (fn [event] (on-webgl-context-lost event)))

(defonce ^:private webgl-context-restored-listener
  (fn [event] (on-webgl-context-restored event)))

(defn init-canvas-context
  [canvas]
  (if-not (wasm/module-ready?)
    false
    (let [flags      (debug-flags)
          context-id (if (dbg/enabled? :wasm-gl-context-init-error) "fail" "webgl2")
          browser    (sr/translate-browser cf/browser)
          dpr        (get-dpr)
          [css-w css-h] (webgl/canvas-css-size canvas dpr)
          ;; Avoid 0×0 Skia/GL surfaces (crashes on some browsers).
          css-w      (mth/max 1 css-w)
          css-h      (mth/max 1 css-h)
          params     {:antialias_threshold              (wasm-get-numeric-value :antialias_threshold)
                      :viewport_interest_area_threshold (wasm-get-numeric-value :viewport_interest_area_threshold)
                      :max_blocking_time_ms             (wasm-get-numeric-value :max_blocking_time_ms)
                      :node_batch_threshold             (wasm-get-numeric-value :node_batch_threshold)
                      :blur_downscale_threshold         (wasm-get-numeric-value :blur_downscale_threshold)}
          result     (webgl/init-context canvas {:module     wasm/internal-module
                                                 :context-id context-id
                                                 :css-width  css-w
                                                 :css-height css-h
                                                 :dpr        dpr
                                                 :flags      flags
                                                 :browser    browser
                                                 :params     params})
          context-init? (some? result)
          can-listen? (fn? (.-addEventListener ^js canvas))]
      (when result
        (let [{:keys [context handle]} result]
          (set! wasm/gl-context-handle handle)
          (set! wasm/gl-context context)
          (webgl/remember-gpu-info context)

          ;; `init-context` already ran `_init` through `_set_browser` in
          ;; order. Publish the handles, then mark live before sizing so the
          ;; guarded `resize-*` helpers can run (they require `wasm/live?`,
          ;; which is true here even while `reloading?` still blocks app callers).
          (set! wasm/canvas canvas)
          ;; Add event listeners for WebGL context lost
          (when can-listen?
            (.addEventListener canvas "webglcontextlost" webgl-context-lost-listener)
            (.addEventListener canvas "webglcontextrestored" webgl-context-restored-listener))
          (start-canvas-snapshot-listener!)
          (reset! wasm/context-lost? false)
          (set! wasm/context-initialized? true)

          ;; DOM canvas: keep drawing buffer synced to CSS size.
          ;; OffscreenCanvas: no CSS size, so only sync WASM viewbox.
          (if (and (number? (.-clientWidth ^js canvas))
                   (pos? (.-clientWidth ^js canvas)))
            (resize-canvas! canvas dpr)
            (resize-viewbox css-w css-h))))

      context-init?)))

(defn clear-canvas
  "Releases the renderer and attempts to dispose of its browser context.
  Returns false when renderer cleanup fails."
  ([]
   (clear-canvas {}))
  ([{:keys [lose-browser-context?]
     :or {lose-browser-context? true}}]
   (let [cleared? (volatile! true)
         attempt  #(try
                     (%)
                     (catch :default cause
                       (vreset! cleared? false)
                       (log/error :hint "could not tear down the WASM renderer"
                                  :cause cause)))]
     ;; Invalidate pending uploads that check the renderer generation.
     (swap! load-generation inc)
     (reset-page-export-ready)
     ;; Release GPU objects while the context is still current.
     (attempt free-gpu-resources)
     (set! wasm/context-initialized? false)
     (attempt stop-progressive-render!)

     (attempt
      (fn []
        (reset! shapes-loading? false)
        (reset! deferred-render? false)
        (reset! view-interaction-active? false)
        (when wasm/canvas
          (.removeEventListener wasm/canvas "webglcontextlost" webgl-context-lost-listener)
          (.removeEventListener wasm/canvas "webglcontextrestored" webgl-context-restored-listener))
        (stop-canvas-snapshot-listener!)))

     (attempt text-editor/clear-cached-contents)

     (attempt
      (fn []
        (when (wasm/module-ready?)
          (h/call wasm/internal-module "_clean_up"))))

     ;; Browsers limit the number of active WebGL contexts.
     (when-let [handle wasm/gl-context-handle]
       (try
         ;; For hard teardown we can explicitly lose browser context.
         ;; For reload->reinit flows we skip this because immediate context
         ;; recreation may fail on some browsers/GPUs while context is lost.
         (when lose-browser-context?
           (when-let [ctx wasm/gl-context]
             (when-let [lose-ext (.getExtension ^js ctx "WEBGL_lose_context")]
               (.loseContext ^js lose-ext))))
         (catch :default cause
           (log/error :hint "could not release the WebGL context"
                      :cause cause))
         (finally
           (webgl/delete-context! wasm/internal-module handle))))

     (attempt wasm-gesture/reset-after-wasm-reload!)
     (wasm/reset-context-state!)
     @cleared?)))

(defn reload-renderer!
  [{:keys [canvas
           base-objects
           zoom
           vbox
           fonts
           image-resources
           background
           background-opacity
           on-render
           on-shapes-ready
           force-sync
           page-id]
    :or {fonts []
         image-resources []
         background-opacity 1
         force-sync false}
    :as payload}]
  (ug/dispatch! (ug/event "penpot:wasm:reload-start"))
  (reset! wasm/reloading? true)
  (let [fonts (derive-font-resources base-objects fonts)]
    (-> (p/resolved nil)
        ;; Keep teardown strict (`_clean_up` + deleteContext) but do not
        ;; force `loseContext` because we immediately create a new context.
        (p/then (fn [_]
                  (let [was-cleared? (clear-canvas {:lose-browser-context? false})]
                    (when-not was-cleared?
                      (ex/raise :type :wasm-error
                                :code :wasm-reload-context-failure
                                :hint "WASM renderer cleanup failed")))))
        ;; Give browser a frame to settle context deletion before init.
        (p/then (fn [_] (wait-next-frame!)))
        (p/then (fn [_]
                  (let [context-ready? (init-canvas-context canvas)]
                    (when-not context-ready?
                      (ex/raise :type :wasm-error
                                :code :wasm-reload-context-failure
                                :hint "WASM renderer could not create a new WebGL context"))
                    ;; Gesture bookkeeping (`modifiers.cljs`) uses compare-and-set on an atom
                    ;; that survives WASM teardown; reset so it matches fresh `_init` state.
                    (wasm-gesture/reset-after-wasm-reload!))))
        ;; Ensure render surfaces are blank before replay to avoid overpainting.
        (p/then (fn [_] (h/call wasm/internal-module "_reset_canvas")))
        (p/then (fn [_] (replay-font-resources! fonts)))
        (p/then (fn [_] (replay-image-resources! image-resources)))
        (p/then
         (fn []
           (initialize-viewport base-objects zoom vbox
                                :background background
                                :background-opacity background-opacity
                                :on-render on-render
                                :on-shapes-ready on-shapes-ready
                                :force-sync force-sync
                                :page-id page-id)
           (sync-rulers-to-wasm! (rulers-state/from-store @st/state))
           (sync-frame-grids-to-wasm (contains? (:workspace-layout @st/state) :display-guides))
           (request-render "reload-renderer")
           (ug/dispatch! (ug/event "penpot:wasm:reload-complete"))
           (reset! wasm/reloading? false)
           (announce-page-export-ready)
           payload))
        (p/catch
         (fn [cause]
           (ug/dispatch! (ug/event "penpot:wasm:reload-failed"))
           (emit-webgl-event "webgl-reload-failed"
                             {:hint (ex-message cause)
                              :code (some-> (ex-data cause) :code name)})
           (reset! wasm/reloading? false)
           (reset! wasm/context-lost? true)
           (clear-canvas)
           (p/rejected cause))))))

(defn show-grid
  "Show the grid overlay for `id`. The WASM call re-presents the last frame."
  [id]
  (when (initialized?)
    (let [buffer (uuid/get-u32 id)]
      (h/call wasm/internal-module "_show_grid"
              (aget buffer 0)
              (aget buffer 1)
              (aget buffer 2)
              (aget buffer 3)))))

(defn set-rulers-visible!
  [visible?]
  (when (wasm/live?)
    (h/call wasm/internal-module "_set_rulers_visible" (if visible? 1 0))))

(defn set-rulers-frame-visible!
  [visible?]
  (when (wasm/live?)
    (h/call wasm/internal-module "_set_rulers_frame_visible" (if visible? 1 0))))

(defn set-rulers-offsets!
  [offset-x offset-y]
  (when (wasm/live?)
    (h/call wasm/internal-module "_set_rulers_offsets"
            (or offset-x 0) (or offset-y 0))))

(defn set-rulers-selection!
  [rect]
  (when (wasm/live?)
    (if (some? rect)
      (h/call wasm/internal-module "_set_rulers_selection" 1
              (or (:x rect) 0) (or (:y rect) 0)
              (or (:width rect) 0) (or (:height rect) 0))
      (h/call wasm/internal-module "_set_rulers_selection" 0 0 0 0 0))))

(defn set-rulers-colors!
  "Push ruler chrome / accent colors as ARGB u32. Inputs are hex strings
   (e.g. \"#181818\"); call once on theme change."
  [bg-hex border-hex label-hex accent-hex]
  (when (wasm/live?)
    (h/call wasm/internal-module "_set_rulers_colors"
            (sr-clr/hex->u32argb bg-hex 1)
            (sr-clr/hex->u32argb border-hex 1)
            (sr-clr/hex->u32argb label-hex 1)
            (sr-clr/hex->u32argb accent-hex 1))))

(defn clear-grid
  "Hide the hover grid overlay. The WASM call re-presents the last frame."
  []
  (when (initialized?)
    (h/call wasm/internal-module "_hide_grid")))

;; Board grids ---------------------------------------------------------------

(defn set-frame-grids-visible
  "Shows or hides the board grids in the render engine (the \"display
  guides\" setting)."
  [visible?]
  (when (initialized?)
    (sync-frame-grids-to-wasm visible?)
    (request-render-preserving-target "set-frame-grids-visible")))

;; Ruler guides ----------------------------------------------------------------

(defn set-guides
  "Serializes the page guides and sends them to the render engine.
  `guides` is the page `:guides` map (id -> guide); `objects` is the page
  objects map, used to resolve each guide's board clip range."
  [guides objects]
  (when (initialized?)
    (let [size    (sr/get-guides-byte-size guides)
          offset  (mem/alloc->offset-32 size)
          heapu32 (mem/get-heap-u32)
          heapf32 (mem/get-heap-f32)]
      (sr/write-guides guides objects heapu32 heapf32 offset)
      (h/call wasm/internal-module "_set_guides")
      (request-render "set-guides"))))

;; Screen-space hit tolerance for ruler guides. Must match
;; `guide-active-area` in `app.main.ui.workspace.viewport.guides`.
(def ^:private guide-active-area 16)

(defn find-guide-at
  "Returns the serialized guide index at `position` (viewport coordinates),
  or -1 when no guide is within the hit tolerance."
  [position zoom]
  (if (initialized?)
    (h/call wasm/internal-module "_find_guide_at"
            (:x position)
            (:y position)
            zoom
            guide-active-area)
    -1))

(defn get-grid-coords
  [position]
  (when (initialized?)
    (let [offset  (h/call wasm/internal-module
                          "_get_grid_coords"
                          (get position :x)
                          (get position :y))
          heapi32 (mem/get-heap-i32)
          row     (aget heapi32 (mem/->offset-32 (+ offset 0)))
          column  (aget heapi32 (mem/->offset-32 (+ offset 4)))]
      (mem/free)
      [row column])))

(defn shape-to-path
  [id]
  (when (initialized?)
    (wselect/use-shape id)
    (try
      (let [offset (-> (h/call wasm/internal-module "_current_to_path")
                       (mem/->offset-32))
            heap   (mem/get-heap-u32)
            length (aget heap offset)
            data   (mem/slice heap
                              (+ offset 1)
                              (* length path.impl/SEGMENT-U32-SIZE))
            content (path/from-bytes data)]
        (mem/free)
        content)
      (catch :default cause
        (mem/free)
        (throw cause)))))

(defn stroke-to-path
  "Converts a shape's stroke at the given index into a filled path.
   Returns a map {:content <PathData> :even-odd? <boolean>}, or nil when the
   stroke produces no geometry. The buffer carries two header words ahead of
   the segments: [even-odd flag][length] (the flat segment list can't encode
   the fill rule itself)."
  [id stroke-index]
  (when (initialized?)
    (wselect/use-shape id)
    (try
      (let [offset    (-> (h/call wasm/internal-module "_convert_stroke_to_path" stroke-index)
                          (mem/->offset-32))
            heap      (mem/get-heap-u32)
            even-odd? (not (zero? (aget heap offset)))
            length    (aget heap (inc offset))]
        (if (pos? length)
          (let [data    (mem/slice heap
                                   (+ offset 2)
                                   (* length path.impl/SEGMENT-U32-SIZE))
                content (path/from-bytes data)]
            (mem/free)
            {:content content :even-odd? even-odd?})
          (do (mem/free)
              nil)))
      (catch :default cause
        (mem/free)
        (throw cause)))))

(defn calculate-bool*
  [bool-type ids]
  (let [size   (mem/get-alloc-size ids UUID-U8-SIZE)
        offset (mem/alloc->offset-32 size)
        heap   (mem/get-heap-u32)]

    (reduce (fn [offset id]
              (mem.h32/write-uuid offset heap id))
            offset
            (rseq ids))

    (try
      (let [offset
            (-> (h/call wasm/internal-module "_calculate_bool" (sr/translate-bool-type bool-type))
                (mem/->offset-32))

            heap    (mem/get-heap-u32)
            length  (aget heap offset)
            data    (mem/slice heap
                               (+ offset 1)
                               (* length path.impl/SEGMENT-U32-SIZE))
            content (path/from-bytes data)]
        (mem/free)
        content)
      (catch :default cause
        (mem/free)
        (throw cause)))))

(defn calculate-bool
  "WASM implementation of `path/calc-bool-content`.

  It must always return content: the result is stored as the bool shape's `:content`
  and persisted as a file change, so returning `nil` would destroy the path.
  When the render context is unusable, we fall back to the pure CLJS calculation,
  which needs no render context."
  [shape objects]

  ;; We need to be able to calculate the boolean data but we cannot
  ;; depend on the serialization flow.
  ;; start_temp_object / end_temp_object create a new shapes_pool
  ;; temporary and then we serialize the objects needed to calculate the
  ;; boolean object.
  ;; After the content is returned we discard that temporary context
  (if-not (initialized?)
    (path/calc-bool-content shape objects)
    (do
      (h/call wasm/internal-module "_start_temp_objects")

      (try
        (let [bool-type (get shape :bool-type)
              ids (get shape :shapes)
              all-children
              (->> ids
                   (mapcat #(cfh/get-children-with-self objects %)))]

          (h/call wasm/internal-module "_init_shapes_pool" (count all-children))
          (run! #(set-object % objects) all-children)

          (-> (calculate-bool* bool-type ids)
              (path.impl/path-data)))
        (finally
          ;; Always restore the main shapes pool: leaving the temp pool
          ;; active would make the next `_start_temp_objects` panic.
          (h/call wasm/internal-module "_end_temp_objects"))))))

(def POSITION-DATA-U8-SIZE 36)
(def POSITION-DATA-U32-SIZE (/ POSITION-DATA-U8-SIZE 4))

(defn calculate-position-data
  [shape]
  (when (initialized?)
    (wselect/use-shape (:id shape))
    (let [offset (-> (h/call wasm/internal-module "_calculate_position_data")
                     (mem/->offset-32))
          heapf32 (mem/get-heap-f32)
          heapu32 (mem/get-heap-u32)
          length (aget heapu32 offset)

          max-offset (+ offset 1 (* length POSITION-DATA-U32-SIZE))

          result
          (loop [result (transient [])
                 offset (inc offset)]
            (if (< offset max-offset)
              (let [entry (dr/read-position-data-entry heapu32 heapf32 offset)]
                (recur (conj! result entry)
                       (+ offset POSITION-DATA-U32-SIZE)))
              (persistent! result)))

          content (:content shape)]

      (mem/free)

      (into []
            (keep
             (fn [{:keys [paragraph span start-pos end-pos direction x y width height]}]
               (let [element (-> content :children
                                 (get 0) :children ;; paragraph-set
                                 (get paragraph) :children ;; paragraph
                                 (get span))
                     element-text (:text element)]

                 ;; Add comprehensive nil-safety checks
                 ;; Be aware that for RTL texts `start-pos` can be greatert han `end-pos`
                 (when (and element element-text)
                   (let [text (subs element-text start-pos end-pos)]
                     (d/patch-object
                      (txt/get-default-text-attrs)
                      (d/without-nils
                       {:x x
                        :y (+ y height)
                        :width width
                        :height height
                        :direction       (dr/translate-direction direction)
                        :font-id         (get element :font-id)
                        :font-family     (get element :font-family)
                        :font-size       (dm/str (get element :font-size) "px")
                        :font-weight     (get element :font-weight)
                        :text-transform  (get element :text-transform)
                        :text-decoration (get element :text-decoration)
                        :letter-spacing  (dm/str (get element :letter-spacing) "px")
                        :font-style      (get element :font-style)
                        :fills           (get element :fills)
                        :text            text})))))))
            result))))

(defn apply-canvas-blur
  []
  (reset! transition-reveal-rulers? false) ; snapshot has rulers baked in
  (let [already? @page-transition?]
    (begin-page-transition!)
    ;; The tiles-complete → end handler is armed later, once the target page's
    ;; shapes are loaded (see `arm-page-transition-end!`), so a frame rendered
    ;; before the new page is drawn can't dismiss the blur prematurely.
    ;;
    ;; Lock the snapshot for the whole transition: if the user clicks to another page
    ;; while the transition is active, keep showing the original page snapshot until
    ;; the final target page finishes rendering. The caller (sitemap on-click) is
    ;; responsible for ensuring `wasm/canvas-snapshot` was freshly captured
    ;; before invoking us.
    (when-not already?
      (when-let [snapshot wasm/canvas-snapshot]
        (reset! transition-image* snapshot)))))

(defn- read-raster-result
  "Decode `[len][width][height][bytes]` from a `_render_shape_*` raster call."
  [offset]
  (let [heap (mem/get-heap-u8)
        heapu32 (mem/get-heap-u32)
        length (aget heapu32 (mem/->offset-32 offset))
        result (dr/read-image-bytes heap (+ offset 12) length)]
    (mem/free)
    result))

(defn render-shape-pixels
  "Renders a shape subtree to encoded image bytes on the GPU export surface.
  `format` is :png, :jpeg or :webp; jpeg is flattened onto white on the Rust
  side, since it has no alpha channel. With `export?` the root drops its
  fills when it hides them on export."
  [shape-id scale format export?]
  (when (initialized?)
    (let [buffer (uuid/get-u32 shape-id)
          offset (h/call wasm/internal-module "_render_shape_pixels"
                         (aget buffer 0)
                         (aget buffer 1)
                         (aget buffer 2)
                         (aget buffer 3)
                         scale
                         (sr/translate-raster-format format)
                         export?)]
      (read-raster-result offset))))

(defn render-shape-raster
  "Same output as `render-shape-pixels`, but on a CPU Skia surface (no
  GPU/WebGL). Used when the export exceeds the GPU max texture size — the
  same path the headless exporter uses for wasm rasters."
  [shape-id scale format]
  (when (initialized?)
    (let [buffer (uuid/get-u32 shape-id)
          offset (h/call wasm/internal-module "_render_shape_raster"
                         (aget buffer 0)
                         (aget buffer 1)
                         (aget buffer 2)
                         (aget buffer 3)
                         scale
                         (sr/translate-raster-format format))]
      (read-raster-result offset))))

(defn get-shape-extrect
  [shape-id]
  (when (initialized?)
    (let [buffer (uuid/get-u32 shape-id)
          offset (h/call wasm/internal-module "_get_shape_extrect"
                         (aget buffer 0)
                         (aget buffer 1)
                         (aget buffer 2)
                         (aget buffer 3))]
      (when (and (number? offset) (pos? offset))
        (let [heapf32 (mem/get-heap-f32)
              base    (mem/->offset-32 offset)
              x       (aget heapf32 base)
              y       (aget heapf32 (+ base 1))
              w       (aget heapf32 (+ base 2))
              h       (aget heapf32 (+ base 3))]
          (mem/free)
          {:x x :y y :width w :height h})))))

(defn export-target
  [shape-id scale format]
  (when (initialized?)
    (let [buffer (uuid/get-u32 shape-id)]
      (case (h/call wasm/internal-module "_export_target"
                    (aget buffer 0)
                    (aget buffer 1)
                    (aget buffer 2)
                    (aget buffer 3)
                    scale
                    (sr/translate-raster-format format))
        0 :client
        2 :too-large
        :exporter))))

(defn render-shape-pdf
  [shape-id]
  (when (initialized?)
    (let [buffer (uuid/get-u32 shape-id)

          offset
          (h/call wasm/internal-module "_render_shape_pdf"
                  (aget buffer 0)
                  (aget buffer 1)
                  (aget buffer 2)
                  (aget buffer 3))

          heap (mem/get-heap-u8)
          heapu32 (mem/get-heap-u32)
          length (aget heapu32 (mem/->offset-32 offset))
          result (dr/read-image-bytes heap (+ offset 4) length)]
      (mem/free)
      result)))

(defn render-shapes-pdf
  "Renders each shape id as a page of one PDF. IDs are written to the
  transfer buffer (same layout as `set-focus-mode`) before the call."
  [shape-ids]
  (when (and (initialized?) (seq shape-ids))
    (let [ids    (vec shape-ids)
          size   (mem/get-alloc-size ids UUID-U8-SIZE)
          offset (mem/alloc->offset-32 size)
          heap   (mem/get-heap-u32)

          _ (reduce (fn [offset id]
                      (mem.h32/write-uuid offset heap id))
                    offset
                    ids)

          result-offset
          (h/call wasm/internal-module "_render_shapes_pdf")

          heapu8  (mem/get-heap-u8)
          heapu32 (mem/get-heap-u32)
          length  (aget heapu32 (mem/->offset-32 result-offset))
          result  (dr/read-image-bytes heapu8 (+ result-offset 4) length)]
      (mem/free)
      result)))

(defn pdf-export-begin!
  "Opens a progressive multi-page PDF session."
  []
  (when (initialized?)
    (h/call wasm/internal-module "_pdf_export_begin")))

(defn pdf-export-add-page!
  "Appends `shape-id` as the next page of the current PDF session."
  [shape-id]
  (when (initialized?)
    (let [buffer (uuid/get-u32 shape-id)]
      (h/call wasm/internal-module "_pdf_export_add_page"
              (aget buffer 0)
              (aget buffer 1)
              (aget buffer 2)
              (aget buffer 3)))))

(defn pdf-export-finish
  "Closes the PDF session and returns the encoded PDF bytes."
  []
  (when (initialized?)
    (let [offset  (h/call wasm/internal-module "_pdf_export_finish")
          heapu8  (mem/get-heap-u8)
          heapu32 (mem/get-heap-u32)
          length  (aget heapu32 (mem/->offset-32 offset))
          result  (dr/read-image-bytes heapu8 (+ offset 4) length)]
      (mem/free)
      result)))

(defn pdf-export-abort!
  "Drops an in-flight PDF session without returning bytes."
  []
  (when (initialized?)
    (h/call wasm/internal-module "_pdf_export_abort")))

(defn render-shape-svg
  [shape-id scale]
  (when (initialized?)
    (let [buffer (uuid/get-u32 shape-id)
          offset
          (h/call wasm/internal-module "_render_shape_svg"
                  (aget buffer 0)
                  (aget buffer 1)
                  (aget buffer 2)
                  (aget buffer 3)
                  scale)

          heap (mem/get-heap-u8)
          heapu32 (mem/get-heap-u32)
          length (aget heapu32 (mem/->offset-32 offset))
          result (dr/read-image-bytes heap (+ offset 4) length)]
      (mem/free)
      result)))

(defn render-shapes-svg
  "Renders the given shape ids into one SVG document (joined viewBox).
  IDs are written to the transfer buffer (same layout as `render-shapes-pdf`)."
  [shape-ids scale]
  (when (and (initialized?) (seq shape-ids))
    (let [ids    (vec shape-ids)
          size   (mem/get-alloc-size ids UUID-U8-SIZE)
          offset (mem/alloc->offset-32 size)
          heap   (mem/get-heap-u32)

          _ (reduce (fn [offset id]
                      (mem.h32/write-uuid offset heap id))
                    offset
                    ids)

          result-offset
          (h/call wasm/internal-module "_render_shapes_svg" scale)

          heapu8  (mem/get-heap-u8)
          heapu32 (mem/get-heap-u32)
          length  (aget heapu32 (mem/->offset-32 result-offset))
          result  (dr/read-image-bytes heapu8 (+ result-offset 4) length)]
      (mem/free)
      result)))

(defn init-wasm-module
  [module]
  (let [default-fn (unchecked-get module "default")
        href       (cf/resolve-asset-href "js/render-wasm.wasm")]
    (default-fn #js {:locateFile (constantly href)})))

(defn classify-load-failure
  "Classifies a renderer module load error by its message. The messages
  come from Emscripten's abort (`Aborted(...)`) and from the browsers:
  Chrome, Firefox and Safari word the missing WebAssembly SIMD error
  differently. V8 reports a failed memory reservation either as `Out of
  memory` or as `Failed to allocate memory`, depending on how much
  address space is left."
  [message]
  (cond
    (re-find #"SIMD unsupported|unrecognized opcode: fd|wasm-simd is not enabled" message)
    :simd-unsupported

    (re-find #"(?i)out of memory|failed to allocate memory" message)
    :out-of-memory

    (re-find #"fetching of the wasm failed|Failed to fetch|Importing a module script failed|error loading dynamically imported module" message)
    :download-failed

    :else
    :unknown))

(defonce ^:private load-failure (volatile! nil))

(defn get-route-origin
  "Names the part of the app a route belongs to, for the event origin:
  dashboard, workspace, viewer, or the route name itself."
  [route]
  (cond
    (nil? route)
    "app"

    (str/starts-with? (name route) "dashboard")
    "dashboard"

    :else
    (name route)))

(defn record-load-failure
  "Keeps why the renderer module failed to load and sends a
  render-wasm-load-failed event with the reason. The module loads once per
  page, so this runs at most once, from the dashboard, the workspace or the
  viewer."
  [reason hint]
  (vreset! load-failure {:reason reason :hint hint})
  (emit-webgl-event "render-wasm-load-failed"
                    {::ev/origin (get-route-origin (rt/lookup-name @st/state))
                     :reason     (name reason)
                     :hint       hint}))

(defn get-module-load-failure
  "Returns `{:reason <keyword> :hint <message>}` when the renderer module
  failed to load, or nil."
  []
  @load-failure)

(defonce module
  (delay
    (if (exists? js/dynamicImport)
      (let [uri (cf/resolve-asset-href "js/render-wasm.js")]
        (->> (mod/import uri)
             (p/mcat init-wasm-module)
             (p/fmap
              (fn [default]
                (set! wasm/internal-module default)
                true))
             (p/merr
              (fn [cause]
                (js/console.error cause)
                ;; Emscripten also rejects its internal ready promise with
                ;; this same error, and nothing awaits that one: without
                ;; the mark, the global handler shows a generic error toast.
                (ex/mark-handled! cause)
                (let [message (or (ex-message cause) (str cause))]
                  (record-load-failure (classify-load-failure message) message))
                (p/resolved false)))))
      (do
        (record-load-failure :unknown "dynamic import not available")
        (p/resolved false)))))

(defn preload-module!
  "Starts downloading + compiling the WASM engine now instead of on first
   viewport mount. Idempotent: the `delay` caches its in-flight promise."
  []
  @module)

