;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen.installed
  "Manifests of the Kitchen experiments installed in this build, in
  registry order. The weaver rewrites this namespace in the woven tree
  from each experiment's `experiment.yaml`.

  FIXME: hand-written list of the v0 experiments until the weaver
  exists; core must ship it empty.")

(def experiments
  [{:id :font-change
    :name "Font change"
    :description "Rename font families from the Fonts page of the dashboard."
    :variants [{:id :default :name "Default"}]}

   {:id :double-click-last-shape
    :name "Double click to create the last shape"
    :description "Double-click an empty spot of the canvas to create the last shape you drew."
    :variants [{:id :default-size :name "Default size"}
               {:id :last-size :name "Last size used"}]}

   {:id :viewer-board-link
    :name "Viewer board link"
    :description "Copy a link to the current board from the viewer."
    :variants [{:id :default :name "Default"}]}])
