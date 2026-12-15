;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.render-wasm.kitchen.feeds
  "Shape attributes experiments send to the renderer, with the function
  that sends each. Core ships it empty; the weaver rewrites it in the
  woven tree from the manifests' `wasm.feeds`.")

(def feeds
  [])
