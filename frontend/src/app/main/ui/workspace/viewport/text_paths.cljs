;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns app.main.ui.workspace.viewport.text-paths
  "Curves of texts on a path, drawn on demand as a guide."
  (:require
   [app.common.data.macros :as dm]
   [app.common.types.path :as path]
   [rumext.v2 :as mf]))

(mf/defc text-path-guides*
  [{:keys [ids objects zoom]}]
  [:g.text-path-guides {:pointer-events "none"}
   (for [id ids
         :let [content (dm/get-in objects [id :text-path :content])]
         :when (some? content)]
     [:path {:key (dm/str id)
             :d (str (path/content content))
             :style {:fill "none"
                     :stroke "var(--color-accent-tertiary)"
                     :stroke-width (/ 1 zoom)
                     :stroke-dasharray (dm/str (/ 4 zoom) " " (/ 4 zoom))}}])])
