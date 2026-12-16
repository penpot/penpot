;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.kitchen.fallbacks
  "Fallbacks of the shape types the Kitchen experiments installed in
  this build add: type to a function of a shape of that type and its
  objects, which returns the core shape that replaces it when the
  experiment is removed from a file. Core ships it empty; the weaver
  rewrites this namespace in the woven tree to load each experiment's
  fallbacks.")

(def fallbacks
  {})
