;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.render-wasm.api.texts
  (:require
   [app.common.render-wasm.text-content :as tc]
   [app.render-wasm.api.fonts :as f]))

(defn- get-encoding-options
  []
  {:normalize-paragraph f/normalize-paragraph-font
   :normalize-span      f/normalize-span-font})

(defn write-shape-text
  "Appends one paragraph to the current text shape using workspace font variants."
  [spans paragraph text]
  (tc/write-shape-text! spans paragraph text (get-encoding-options)))

(defn write-content
  "Appends saved paragraphs to the current text shape using workspace font variants."
  [content]
  (tc/write-content content (get-encoding-options)))
