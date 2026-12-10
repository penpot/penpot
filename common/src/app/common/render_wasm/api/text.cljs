;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns app.common.render-wasm.api.text
  (:require
   [app.common.render-wasm.helpers :as h]
   [app.common.render-wasm.serializers :as sr]
   [app.common.render-wasm.wasm :as wasm]
   [app.common.uuid :as uuid]))

(defn clear
  "Clears the current text shape synchronously. Requires a live renderer."
  []
  (h/call wasm/internal-module "_clear_shape_text"))

(defn set-vertical-align
  "Sets vertical alignment on the current text shape. Requires a live renderer."
  [alignment]
  (h/call wasm/internal-module "_set_shape_vertical_align"
          (sr/translate-vertical-align alignment)))

(defn update-layout-for
  "Updates layout and marks the text shape with UUID `id` for redraw when the
   renderer is live."
  [id]
  (when (wasm/live?)
    (let [buffer (uuid/get-u32 id)]
      (h/call wasm/internal-module "_update_shape_text_layout_for"
              (aget buffer 0)
              (aget buffer 1)
              (aget buffer 2)
              (aget buffer 3)))))
