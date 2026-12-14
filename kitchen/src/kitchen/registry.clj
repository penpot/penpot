;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.registry
  "The registry: which experiments are installed, from which repository,
  at which commit, and in which order.

      experiments:
        - id: viewer-board-link
          path: experiments/viewer-board-link   # relative to this file
          commit: 3f2a9c1                       # or working-tree

  The order decides how hooks and overrides of the same point chain."
  (:require
   [clj-yaml.core :as yaml]
   [clojure.java.io :as io]))

(defn get-entries
  "Returns the registry entries of the file at `path`, in order, as
  `{:id :dir :commit}` maps with `dir` resolved against the folder of
  the registry file."
  [path]
  (let [file (io/file path)
        base (.getParentFile (.getAbsoluteFile file))
        data (yaml/parse-string (slurp file))]
    (mapv (fn [{:keys [id path commit]}]
            {:id     (some-> id str)
             :dir    (io/file base (str path))
             :commit (str commit)})
          (:experiments data))))
