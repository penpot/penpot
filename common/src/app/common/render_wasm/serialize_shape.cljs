;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.render-wasm.serialize-shape
  "Single source of truth for the host-independent part of serializing a whole
  shape into the WASM design state.

  Both batch serializers call this so they can't drift:
   - the workspace `app.render-wasm.api/set-object` (browser), and
   - the headless exporter `app.wasm.serialize/set-shape!` (Node).

  Structural attrs (base, children, blur, shadows, masked, bool, grow) go
  through the enlarged `_set_shapes_batch` upload. Path geometry stays on the
  chunked path FFI; svg-attrs and board grids are sent per shape after it.
  Host-specific parts remain in each caller AFTER this runs:
   - fills / strokes image bytes (records may already be in cold-load batch),
   - text content (fonts),
   - svg-raw markup (browser React),
   - layout (grid/flex — workspace cold-load batches flex+item via upload;
     incremental edits still use `set-shape-layout` / `set-layout-data`).

  The incremental workspace edit path (`set-wasm-attr!`) is unaffected; it keeps
  dispatching per changed key through the same underlying `props` setters."
  (:require
   [app.common.render-wasm.api.props :as props]
   [app.common.render-wasm.api.select :as wselect]
   [app.common.render-wasm.api.upload :as upload]
   [app.common.render-wasm.svg-derived :as svg-derived]
   [app.common.types.text-path :as ctxp]))

(defn- displayed-grids?
  "True when `shape` is a board with at least one displayed grid. The upload
  resets a board's grids, so only boards that show some need the tail."
  [shape]
  (and (= :frame (:type shape))
       (boolean (some :display (:grids shape)))))

(defn needs-shape-tail?
  "True when `shape` needs the per-shape svg-attrs/path/grids tail after a
  structural upload: svg-attrs present, `:path`/`:bool` with content, a
  board with displayed grids, or text on a curve."
  [shape]
  (let [type (:type shape)]
    (or (some? (:svg-attrs shape))
        (and (contains? #{:path :bool} type)
             (some? (:content shape)))
        (displayed-grids? shape)
        (ctxp/has-text-path? shape))))

(defn- write-shape-tail!
  "Per-shape svg-attrs/path/grids tail after a structural upload."
  [shape]
  (when (some? (:svg-attrs shape))
    (props/set-shape-svg-attrs (:svg-attrs shape)))

  (let [type (:type shape)]
    (when (and (contains? #{:path :bool} type) (some? (:content shape)))
      (props/set-shape-path-content (:content shape)))

    (when (ctxp/has-text-path? shape)
      (props/set-shape-text-path (assoc (:text-path shape)
                                        :content (ctxp/get-local-content shape)))))

  (when (displayed-grids? shape)
    (props/set-shape-grids (:grids shape))))

(defn serialize-shape
  "Applies every host-independent WASM property of `shape`."
  [shape]
  (let [shape (svg-derived/apply-svg-derived shape)]
    (upload/set-shape-upload! shape {:include-layout? false})

    (when (needs-shape-tail? shape)
      (write-shape-tail! shape))

    shape))

(defn serialize-shapes-batch
  "Structural batch upload plus per-shape svg-attrs/path/grids tail.

  Derives via svg-derived, uploads one `_set_shapes_batch` with `opts`,
  then selects each shape needing svg-attrs, path content or grids via
  `use-shape` and applies the tail. Host text/grid/image sequencing stays in
  callers.
  Returns the prepared vector for the downstream host-attrs loop."
  [shapes opts]
  (let [prepared (mapv svg-derived/apply-svg-derived shapes)]
    (when (seq prepared)
      (upload/flush-shapes-batch! prepared opts)
      (doseq [shape prepared]
        (when (needs-shape-tail? shape)
          (wselect/use-shape (:id shape))
          (write-shape-tail! shape))))
    prepared))
