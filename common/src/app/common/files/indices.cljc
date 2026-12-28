;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.indices
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.uuid :as uuid]))

(defn get-clip-parents
  "The shapes that clip the shape at `shape-id`: the boards above it that
  clip their content, the bools above it, and the mask of each masked
  group above it."
  [objects shape-id]
  (let [parent->clips
        (fn [parent]
          (cond-> []
            (or (and (cfh/frame-shape? parent)
                     (not (:show-content parent))
                     (not= uuid/zero (dm/get-prop parent :id)))
                (cfh/bool-shape? parent))
            (conj parent)

            (:masked-group parent)
            (conj (get objects (->> parent :shapes first)))))]
    (into []
          (comp (map (d/getf objects))
                (mapcat parent->clips))
          (cfh/get-parent-ids objects shape-id))))
