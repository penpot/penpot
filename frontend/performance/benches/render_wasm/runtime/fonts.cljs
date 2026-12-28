;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.runtime.fonts
  (:require
   [benches.render-wasm.runtime.commands :refer [defcommand]]))

(defcommand upload
  "Uploads supplied font bytes for a renderer face. Returns a Promise of the
  command context. The face supplies encoded family ID, weight and style."
  [rtx face bytes]
  ((get-in rtx [:hooks :upload-font]) face bytes)
  rtx)
