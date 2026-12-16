;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen.registry.plugins
  "Plugin API contributions of the Kitchen experiments. Core ships it
  empty; the weaver rewrites it in the woven tree to load the plugin
  entry namespace of each installed experiment, in registry order. It
  is part of the main module, where the plugin runtime lives.")

(def contributions
  [])
