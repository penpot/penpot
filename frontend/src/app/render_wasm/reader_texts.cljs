;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.render-wasm.reader-texts
  "Lays out with the renderer the texts that a reader (viewer, thumbnails)
  sets to the values of their tokens: the correction drops the position
  data of the texts whose content changes and can't measure them."
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.logging :as log]
   [app.common.logic.tokens-propagation :as cltp]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.api.fonts :as wasm.fonts]
   [beicon.v2.core :as rx]))

(defn texts-without-position-data
  "Texts of `objects` without position data."
  [objects]
  (into []
        (filter #(and (cfh/text-shape? %) (nil? (:position-data %))))
        (vals objects)))

(def ^:private fonts-retry-ms 20)

;; Longest wait for the fonts of the texts, which then take a fallback font
(def ^:private fonts-max-wait-ms 5000)

(defn wait-for-fonts
  "Observable that emits once `(fonts-ready?)` is true, checked every
  `fonts-retry-ms`, or after `max-wait-ms`."
  ([fonts-ready?]
   (wait-for-fonts fonts-ready? fonts-max-wait-ms))
  ([fonts-ready? max-wait-ms]
   (->> (rx/timer 0 fonts-retry-ms)
        (rx/filter #(or (fonts-ready?) (>= (* % fonts-retry-ms) max-wait-ms)))
        (rx/take 1))))

(defn- fonts-ready?
  "True when the renderer has the fonts of the texts `shapes`, or they
  failed to load."
  [shapes]
  (every? #(wasm.fonts/font-ready? (wasm.fonts/make-font-data %))
          (into #{} (mapcat #(wasm.fonts/get-content-fonts (:content %))) shapes)))

(defn- set-shapes
  "Observable that emits once the renderer holds the texts `shapes` of
  `objects`, laid out with their fonts: `wasm.api/set-objects-callback`
  doesn't wait for a font that another layout is loading."
  [shapes objects]
  (->> (rx/create
        (fn [subs]
          (wasm.api/set-objects-callback shapes
                                         objects
                                         (fn []
                                           (rx/push! subs shapes)
                                           (rx/end! subs)))
          nil))
       (rx/mapcat (fn [_] (wait-for-fonts #(fonts-ready? shapes))))
       (rx/map (fn [_]
                 ;; Laid out when set, maybe before their fonts arrived
                 (run! #(wasm.fonts/force-update-text-layout (:id %)) shapes)
                 shapes))))

(defn- measure
  "Size of the text `shape`, held by the renderer, laid out with its content."
  [{:keys [id]}]
  (when-let [{:keys [width height]} (wasm.api/get-text-dimensions id)]
    (when (and (pos? width) (pos? height))
      {:width width :height height})))

(def ^:private wasm-renderer
  {:set-shapes    set-shapes
   :measure       measure
   :position-data wasm.api/calculate-position-data})

(defn layout-texts
  "Observable of `objects` with the texts without position data laid out:
  the ones that grow with their content resized to it, and the layouts
  that hold them laid out again (`cltp/resize-texts`), and all of them
  with their position data.

  `renderer` (the wasm one by default, with an initialized context) has
  `:set-shapes`, shapes and their objects to observable that emits once
  they are set,
  `:measure`, text to its `{:width :height}`, and `:position-data`."
  ([objects]
   (layout-texts objects wasm-renderer))
  ([objects {:keys [set-shapes measure position-data]}]
   (let [texts (texts-without-position-data objects)]
     (if (empty? texts)
       (rx/of objects)
       (->> (set-shapes texts objects)
            (rx/mapcat
             (fn [_]
               (let [sizes   (into {}
                                   (keep (fn [shape]
                                           (when (cltp/auto-size-text? shape)
                                             (some->> (measure shape) (vector (:id shape))))))
                                   texts)
                     objects (cltp/resize-texts objects sizes)
                     texts   (texts-without-position-data objects)]
                 (->> (set-shapes texts objects)
                      (rx/map
                       (fn [_]
                         (reduce (fn [objects {:keys [id] :as shape}]
                                   (if-let [data (position-data shape)]
                                     (assoc-in objects [id :position-data] data)
                                     objects))
                                 objects
                                 texts))))))))))))

(defn- with-own-renderer
  "Observable of the result of `layout`, a function that returns an
  observable, run on a renderer context of its own, or of nil when the
  context can't be created."
  [layout]
  ;; Positive size required: OffscreenCanvas(0, 0) crashes
  ;; `_set_render_options` on some browsers.
  (if (wasm.api/init-canvas-context (js/OffscreenCanvas. 64 64))
    (->> (layout)
         (rx/map (fn [objects]
                   (wasm.api/clear-canvas)
                   objects))
         (rx/catch (fn [cause]
                     (wasm.api/clear-canvas)
                     (rx/throw cause))))
    (rx/of nil)))

(defn layout-reader-texts
  "Observable of `objects` with their texts without position data laid out
  (`layout-texts`) once `module`, a promise of the wasm module, resolves.
  `with-renderer` runs a function that returns an observable on a renderer
  context and gives an observable of its result, or of nil when there is
  no context; by default the context is one of its own. When the renderer
  can't be used, the texts take `fallback`, map of text id to position
  data."
  ([module objects fallback]
   (layout-reader-texts module objects fallback with-own-renderer))
  ([module objects fallback with-renderer]
   (let [fallback-objects #(cltp/restore-position-data objects fallback)
         on-error         (fn [cause]
                            (log/wrn :hint "unable to lay out the texts of a reader" :cause cause)
                            (rx/of (fallback-objects)))]
     (if (empty? (texts-without-position-data objects))
       (rx/of objects)
       (->> (rx/from module)
            (rx/mapcat
             (fn [ready?]
               (if ready?
                 (->> (with-renderer #(layout-texts objects))
                      (rx/map #(or % (fallback-objects))))
                 (rx/of (fallback-objects)))))
            (rx/catch on-error))))))
