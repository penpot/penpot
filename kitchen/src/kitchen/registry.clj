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
          repository: https://github.com/Alotor/penpot-experiments.git
          path: viewer-board-link   # optional: the folder in the repository
          commit: 3f2a9c1           # or working-tree, with a local checkout

  Without `path`, the experiment is the whole repository. Several
  experiments can share a repository, each in its own folder. The order
  decides how overrides of the same form chain."
  (:require
   [clj-yaml.core :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as str]))

(defn get-entries
  "Returns the registry entries of the file at `file`, in order, as
  `{:id :repository :path :commit}` maps: `repository` is the
  repository's URL and `path` the experiment's folder in it, or nil for
  the whole repository."
  [file]
  (let [data (yaml/parse-string (slurp (io/file file)))]
    (mapv (fn [{:keys [id repository path commit]}]
            {:id         (some-> id str)
             :repository (some-> repository str)
             :path       (some-> path str (str/replace #"^/+|/+$" "") not-empty)
             :commit     (str commit)})
          (:experiments data))))
