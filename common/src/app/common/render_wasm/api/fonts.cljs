;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns app.common.render-wasm.api.fonts
  (:require
   [app.common.render-wasm.helpers :as h]
   [app.common.render-wasm.mem :as mem]
   [app.common.render-wasm.wasm :as wasm]))

(defn store
  "Uploads supplied font bytes synchronously. `font-bytes` is an ArrayBuffer or
   Uint8Array. `face` has a `:family-id` of four UUID words, a renderer
   `:weight` and `:style`, and optional `:emoji` and `:fallback` booleans.
   Requires an initialized renderer and a free byte slot. The renderer
   consumes the slot. Use `registered?` to check registration."
  [{:keys [family-id weight style emoji fallback]} font-bytes]
  (let [offset (mem/alloc (mem/size font-bytes))]
    (mem/write-buffer offset (mem/get-heap-u8) font-bytes)
    (h/call wasm/internal-module "_store_font"
            (aget family-id 0)
            (aget family-id 1)
            (aget family-id 2)
            (aget family-id 3)
            weight style (boolean emoji) (boolean fallback))))

(defn registered?
  "Returns whether the initialized renderer has registered the given face.
   Emoji faces share one registration."
  [{:keys [family-id weight style emoji]}]
  (not= 0 (h/call wasm/internal-module "_is_font_uploaded"
                  (aget family-id 0)
                  (aget family-id 1)
                  (aget family-id 2)
                  (aget family-id 3)
                  weight style (boolean emoji))))
