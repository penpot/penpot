;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.repository
  "Where the weaver reads a registry entry's experiment from: a local
  folder as it is on disk, or its folder in a repository, at a pinned
  commit, from a bare clone the weaver keeps in its cache and fetches
  again when the commit isn't in it yet."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [kitchen.source :as source])
  (:import
   java.io.File))

(defn- get-cache-dir
  "Returns the folder of the clone of `url` in `cache`: the URL without
  its scheme, with each run of characters other than letters, digits,
  dots and dashes replaced by `_`."
  ^File
  [cache url]
  (io/file cache (-> url
                     (str/replace #"^[A-Za-z][A-Za-z0-9+.-]*://" "")
                     (str/replace #"[^A-Za-z0-9.-]+" "_"))))

(defn- has-commit?
  [dir commit]
  (try
    (source/run-git dir "cat-file" "-e" (str commit "^{commit}"))
    true
    (catch clojure.lang.ExceptionInfo _
      false)))

(defn fetch-repository-dir
  "Returns the clone of the repository at `url` in `cache`, with
  `commit` in it: cloned the first time, fetched again when the commit
  is missing."
  [cache url commit]
  (let [dir (get-cache-dir cache url)]
    (when-not (.isDirectory dir)
      (.mkdirs (.getParentFile dir))
      (source/run-git (.getParentFile dir) "clone" "--bare" "--quiet" url (.getName dir)))
    (when-not (has-commit? dir commit)
      (source/run-git dir "fetch" "--quiet" url "+refs/heads/*:refs/heads/*"))
    (when-not (has-commit? dir commit)
      (throw (ex-info (str "commit " commit " is not in " url)
                      {:url url :commit commit})))
    dir))

(defn fetch-entry-files
  "Returns the files of the experiment of registry `entry`: the folder
  of a local entry as it is on disk, or the experiment's folder in its
  repository at the entry's commit, from the clone in `cache`. With
  `pinned-only`, as release builds ask, local entries are refused."
  [cache {:keys [repository path commit local]} pinned-only]
  (cond
    (and (some? local) (some? repository))
    (throw (ex-info "an entry names either a local folder or a repository, not both" {}))

    (some? local)
    (if pinned-only
      (throw (ex-info (str "local entries are for development; this build reads only "
                           "experiments pinned to a commit of a repository")
                      {:local (str local)}))
      (source/get-disk-files local))

    (nil? repository)
    (throw (ex-info "an entry needs a repository or a local folder" {}))

    (nil? commit)
    (throw (ex-info "an entry with a repository needs a commit" {:url repository}))

    (= commit source/working-tree)
    (throw (ex-info (str "working-tree is not a commit; to work on an experiment, "
                         "point its entry to a local folder")
                    {:url repository}))

    :else
    (source/get-folder-files (fetch-repository-dir cache repository commit) commit path)))
