;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.tree
  "Writes a woven tree to disk.

  Only files that differ are written, so build caches and file watchers
  in the woven tree see real changes only. Files the tree no longer
  holds are deleted when an earlier sync wrote them; anything else in
  the folder, such as build output, is left alone.

  The tree can hold links to folders outside it (core's
  `node_modules` and `resources/public`). Nothing is ever written or
  deleted through one: a path whose folder resolves outside the tree
  is refused when writing and skipped when deleting."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io])
  (:import
   java.nio.file.attribute.FileAttribute
   java.nio.file.Files
   java.nio.file.LinkOption
   java.nio.file.OpenOption
   java.nio.file.Path
   java.util.Arrays))

(def ^:private state-file
  "Lists the paths the last sync wrote."
  ".kitchen-files")

(def ^:private no-options
  (make-array LinkOption 0))

(def ^:private no-follow
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- get-real-folder
  "Returns the real path of the nearest existing folder that holds
  `path`, following links."
  [^Path path]
  (loop [folder (.getParent path)]
    (if (Files/exists folder no-options)
      (.toRealPath folder no-options)
      (recur (.getParent folder)))))

(defn- inside-root?
  [^Path root ^Path path]
  (.startsWith ^Path (get-real-folder path) (.toRealPath root no-options)))

(defn- delete-tree
  "Deletes `path`; a folder with everything in it. Links are deleted,
  never followed."
  [^Path path]
  (when (Files/isDirectory path no-follow)
    (with-open [children (Files/list path)]
      (doseq [child (iterator-seq (.iterator children))]
        (delete-tree child))))
  (Files/deleteIfExists path))

(defn- same-entry?
  [^Path path entry]
  (if (map? entry)
    (and (Files/isSymbolicLink path)
         (= (:link entry) (str (Files/readSymbolicLink path))))
    (and (not (Files/isSymbolicLink path))
         (Files/isRegularFile path no-options)
         (Arrays/equals ^bytes entry (Files/readAllBytes path)))))

(defn- write-entry
  [^Path root ^Path path entry]
  (when-not (inside-root? root path)
    (throw (ex-info (str "refusing to write " path " through a link out of the woven tree")
                    {:path (str path)})))
  (Files/createDirectories (.getParent path) (make-array FileAttribute 0))
  (delete-tree path)
  (if (map? entry)
    (Files/createSymbolicLink path (Path/of ^String (:link entry) (make-array String 0)) (make-array FileAttribute 0))
    (Files/write path ^bytes entry ^"[Ljava.nio.file.OpenOption;" (make-array OpenOption 0))))

(defn- get-previous-paths
  [out-dir]
  (let [file (io/file out-dir state-file)]
    (if (.exists file)
      (set (edn/read-string (slurp file)))
      #{})))

(defn- mark-executable
  "Makes the files of `files` that `executable?` takes, by relative
  path, executable, unless they are already."
  [^Path root files executable?]
  (doseq [[relative entry] files
          :when (and (bytes? entry) (executable? relative))
          :let [path (.resolve root ^String relative)]
          :when (not (Files/isExecutable path))]
    (.setExecutable (.toFile path) true false)))

(defn sync-tree
  "Makes `out-dir` hold `files`, a map from relative path to bytes or
  `{:link target}`. `executable?` takes a relative path and tells
  whether that file is executable, as its core copy is: bytes carry no
  mode. Returns the counts of written, deleted and unchanged files."
  ([out-dir files]
   (sync-tree out-dir files (constantly false)))
  ([out-dir files executable?]
   (.mkdirs (io/file out-dir))
   (let [root     (.toPath (io/file out-dir))
         previous (get-previous-paths out-dir)
         stale    (remove #(contains? files %) previous)
         written  (reduce-kv (fn [written relative entry]
                               (let [path (.resolve root ^String relative)]
                                 (if (same-entry? path entry)
                                   written
                                   (do (write-entry root path entry)
                                       (inc written)))))
                             0
                             files)
         ;; Runs after the writes, so a folder that became a link is
         ;; already one and its old files are left alone. The weaver
         ;; wrote files and links only: a stale path that is a folder now
         ;; holds something else, a build's output for one, and stays.
         deleted  (->> stale
                       (map #(.resolve root ^String %))
                       (filter #(inside-root? root %))
                       (remove #(Files/isDirectory % no-follow))
                       (filter #(Files/deleteIfExists %))
                       (count))]
     (mark-executable root files executable?)
     (spit (io/file out-dir state-file) (pr-str (vec (sort (keys files)))))
     {:written   written
      :deleted   deleted
      :unchanged (- (count files) written)})))
