;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.kitchen.data
  "Data contributions of the Kitchen experiments installed in this
  build, in registry order: `{:experiment <id> :data <contribution>}`.
  Core ships it empty; the weaver rewrites this namespace in the woven
  tree to load each experiment's data namespace. See
  `app.common.kitchen.open` for the shape of a contribution.")

(def contributions
  [])
