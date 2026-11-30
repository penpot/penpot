;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.scale-sidebar-test
  "The scale sidebar derives the displayed factor from the session it
  tracks. These tests mount the panel with mocked workspace refs and
  drive resizes, crops and selection changes through them, so the
  layout-effect wiring is covered and not only the pure helpers."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.common.geom.matrix :as gmt]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.main.features :as features]
   [app.main.refs :as refs]
   [app.main.ui.workspace.sidebar.scale :as scale]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.mock :as mock]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private shape-id (uuid/next))
(def ^:private other-shape-id (uuid/next))

(defn- rect-shape
  [id width height]
  (cts/setup-shape {:id id :type :rect :x 0 :y 0 :width width :height height}))

(defn- crop-modifiers
  "The modifiers the image crop resize previews: they change the image
  fill and keep the picture in place."
  []
  (ctm/change-property (ctm/empty) :fills []))

(defn- crop-change
  "The change-property operation the crop resize carries."
  []
  (-> (crop-modifiers) :structure-parent first))

(defn- next-immediate
  "Resolves after the tasks React's scheduler queued with `setImmediate`
  so far have run."
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- ^:async with-mounted-sidebar
  "Mounts the scale sidebar over mocked workspace refs and calls `run`
  with a map of drivers. The renderer is selected with `wasm?`: the WASM
  renderer reads the crop from the property changes and the preview
  from the geometry modifiers, the legacy one from the store modifiers."
  [wasm? run]
  (let [selected       (l/atom #{shape-id})
        objects        (l/atom {shape-id (rect-shape shape-id 200 100)})
        modifiers      (l/atom {})
        wasm-modifiers (atom nil)
        wasm-props     (l/atom nil)
        errors         (volatile! [])
        console-error  (.-error js/console)
        window         (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        container      (.getElementById (.-document window) "root")
        root           (rdc/createRoot container
                                       #js {:onUncaughtError (fn [e _] (vswap! errors conj e))
                                            :onCaughtError (fn [e _] (vswap! errors conj e))
                                            :onRecoverableError (fn [e _] (vswap! errors conj e))})
        previous       (.-window js/globalThis)
        previous-window globals/window
        previous-document globals/document
        render!        (fn []
                         (rd/flushSync
                          (fn [] (.render root (mf/element scale/scale-sidebar*)))))
        start-crop!    (fn [width]
                         ;; A crop preview: the image fill is changed and
                         ;; the crop window bounds replace the selection
                         ;; size.
                         (if wasm?
                           (do (reset! wasm-props [[shape-id (crop-change)]])
                               (reset! wasm-modifiers {shape-id (gmt/matrix)}))
                           (reset! modifiers {shape-id {:modifiers (crop-modifiers)}}))
                         (reset! objects {shape-id (rect-shape shape-id width 100)})
                         (render!))
        commit-crop!   (fn [width]
                         (if wasm?
                           (do (reset! wasm-props nil)
                               (reset! wasm-modifiers nil))
                           (reset! modifiers {}))
                         (reset! objects {shape-id (rect-shape shape-id width 100)})
                         (render!))]
    (set! (.-window js/globalThis) window)
    ;; `app.util.globals` captures `document` at module load, and the
    ;; runner has no real one: point it at the jsdom window while the
    ;; panel tree is mounted.
    (set! globals/window window)
    (set! globals/document (.-document window))
    (set! (.-error js/console)
          (fn [& args] (vswap! errors conj (str/join " " (mapv str args)))))
    (try
      (with-redefs [refs/selected-shapes selected
                    refs/workspace-page-objects objects
                    refs/workspace-modifiers modifiers
                    refs/workspace-wasm-modifiers wasm-modifiers
                    refs/workspace-wasm-props wasm-props
                    features/active-feature? (fn [_ _] wasm?)
                    i18n/tr (mock/stub (fn [key] key))]
        (render!)
        (run {:markup #(.-innerHTML container)
              :errors @errors

              ;; A committed resize: the selection bounds change with no
              ;; preview modifiers left.
              :resize!
              (fn [width]
                (reset! objects {shape-id (rect-shape shape-id width 100)})
                (render!))

              :start-crop! start-crop!
              :commit-crop! commit-crop!

              :select!
              (fn [id width]
                (reset! selected #{id})
                (reset! objects {id (rect-shape id width 100)})
                (render!))}))
      (finally
        (rd/flushSync #(.unmount root))
        (set! (.-error js/console) console-error)))
    ;; The atom watches queue React updates that run on a later
    ;; scheduler turn: keep the jsdom window installed until they have
    ;; run, react-dom reads the global `window` from there.
    (await (next-immediate))
    (set! globals/document previous-document)
    (set! globals/window previous-window)
    (set! (.-window js/globalThis) previous)
    (.close window)))

(t/deftest ^:async scale-sidebar-shows-the-factor-of-the-selection
  (await
   (with-mounted-sidebar false
     (fn [{:keys [markup]}]
       (t/is (str/includes? (markup) "1x") "a new session starts at 1x")))))

(t/deftest ^:async scale-sidebar-tracks-the-factor-of-a-canvas-resize
  (await
   (with-mounted-sidebar false
     (fn [{:keys [markup resize!]}]
       (resize! 300)
       (t/is (str/includes? (markup) "1.5x") "the resize updates the factor")))))

(t/deftest ^:async scale-sidebar-keeps-the-factor-through-a-crop
  ;; Cropping 300 -> 150 changes the window but not the content: the
  ;; factor must neither move while the crop preview is up nor after
  ;; the crop commits.
  (await
   (with-mounted-sidebar false
     (fn [{:keys [markup errors resize! start-crop! commit-crop!]}]
       (resize! 300)
       (start-crop! 150)
       (t/is (empty? errors) (str/join " | " errors))
       (t/is (str/includes? (markup) "1.5x") "the crop preview keeps the factor")
       (commit-crop! 150)
       (t/is (str/includes? (markup) "1.5x") "the committed crop keeps the factor")
       ;; The next resize is measured from the cropped window.
       (resize! 300)
       (t/is (str/includes? (markup) "3x") "the next resize is measured after the crop")))))

(t/deftest ^:async scale-sidebar-restarts-the-factor-for-a-new-selection
  (await
   (with-mounted-sidebar false
     (fn [{:keys [markup resize! select!]}]
       (resize! 300)
       (t/is (str/includes? (markup) "1.5x"))
       (select! other-shape-id 100)
       (t/is (str/includes? (markup) "1x") "a different selection starts a new session")))))

(t/deftest ^:async scale-sidebar-keeps-the-factor-through-a-wasm-crop
  ;; Same crop flow in the WASM renderer: the crop announces itself in
  ;; the property changes and the geometry preview, not in the store
  ;; modifiers.
  (await
   (with-mounted-sidebar true
     (fn [{:keys [markup errors resize! start-crop! commit-crop!]}]
       (resize! 300)
       (t/is (empty? errors) (str/join " | " errors))
       (t/is (str/includes? (markup) "1.5x"))
       (start-crop! 150)
       (t/is (str/includes? (markup) "1.5x") "the crop preview keeps the factor")
       (commit-crop! 150)
       (t/is (str/includes? (markup) "1.5x") "the committed crop keeps the factor")
       ;; The next resize is measured from the cropped window.
       (resize! 300)
       (t/is (str/includes? (markup) "3x") "the next resize is measured after the crop")))))
