;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.repository
  "Where the weaver reads an experiment's repository from, given its
  URL: a local checkout the developer named for that URL, or a bare
  clone the weaver keeps in its cache, fetched again when a pinned
  commit isn't in it yet.

  The checkouts file maps repository URLs to local checkouts, relative
  to the file:

      https://github.com/Alotor/penpot-experiments.git: penpot-experiments"
  (:require
   [clj-yaml.core :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [kitchen.source :as source])
  (:import
   java.io.File))

(defn get-checkouts
  "Returns a map from repository URL to local checkout, read from the
  checkouts file at `path`, with each checkout resolved against the
  file's folder. A missing file names no checkouts."
  [path]
  (let [file (io/file path)]
    (if (.isFile file)
      (let [base (.getParentFile (.getAbsoluteFile file))]
        (into {}
              (map (fn [[url dir]]
                     [(str url) (io/file base (str dir))]))
              (yaml/parse-string (slurp file) :keywords false)))
      {})))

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

(defn- fetch-clone
  "Returns the clone of `url` in `cache` with `commit` in it: cloned
  the first time, fetched again when the commit is missing."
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

(defn fetch-repository-dir
  "Returns the local repository to read `commit` of the repository at
  `url` from. The working tree comes from the checkout named for `url`
  in `checkouts`; a pinned commit comes from that checkout when it has
  the commit, and otherwise from the clone in `cache`."
  [{:keys [cache checkouts]} url commit]
  (let [checkout (get checkouts url)]
    (cond
      (= commit source/working-tree)
      (or checkout
          (throw (ex-info (str "working-tree needs a local checkout of " url
                               " in the checkouts file")
                          {:url url})))

      (and (some? checkout) (has-commit? checkout commit))
      checkout

      :else
      (fetch-clone cache url commit))))
