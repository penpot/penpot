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
          path: ../penpot-experiments   # the repository, relative to this file
          folder: viewer-board-link     # optional: the experiment's folder in it
          commit: 3f2a9c1               # or working-tree

  Without `folder`, the experiment is the whole repository.

  The order decides how overrides of the same form chain."
  (:require
   [clj-yaml.core :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as str]))

(defn get-entries
  "Returns the registry entries of the file at `path`, in order, as
  `{:id :dir :folder :commit}` maps: `dir` is the repository, resolved
  against the folder of the registry file, and `folder` the
  experiment's folder in it, or nil for the whole repository."
  [path]
  (let [file (io/file path)
        base (.getParentFile (.getAbsoluteFile file))
        data (yaml/parse-string (slurp file))]
    (mapv (fn [{:keys [id path folder commit]}]
            {:id     (some-> id str)
             :dir    (io/file base (str path))
             :folder (some-> folder str (str/replace #"^/+|/+$" "") not-empty)
             :commit (str commit)})
          (:experiments data))))
