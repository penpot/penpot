;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.kitchen.installed
  "Manifests of the Kitchen experiments installed in this build, in
  registry order. Core ships it empty; the weaver rewrites this
  namespace in the woven tree from each experiment's `experiment.yaml`.")

(def experiments
  [])
