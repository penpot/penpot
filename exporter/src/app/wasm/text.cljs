;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.wasm.text
  (:require
   [app.common.render-wasm.api.text :as text]
   [app.common.render-wasm.helpers :as h]
   [app.common.render-wasm.text-content :as tc]
   [app.common.render-wasm.wasm :as wasm]))

(defn set-shape-text!
  "Replaces the current text shape's content and updates its layout. Nil
   content leaves the shape unchanged."
  [content]
  (when content
    (text/clear)
    (text/set-vertical-align (:vertical-align content))
    (tc/write-content content {})
    (h/call wasm/internal-module "_update_shape_text_layout")))
