;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.revision-commits)

(def editor-tags
  "Tags the editor may report, in wire order."
  [:derived/reflow
   :derived/text-resize
   :derived/component-sync
   :derived/touch-component
   :derived/position-data
   :derived/tokens])
