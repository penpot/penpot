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
  the folder, such as build output, is left alone."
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

(defn- same-entry?
  [^Path path entry]
  (if (map? entry)
    (and (Files/isSymbolicLink path)
         (= (:link entry) (str (Files/readSymbolicLink path))))
    (and (not (Files/isSymbolicLink path))
         (Files/isRegularFile path no-options)
         (Arrays/equals ^bytes entry (Files/readAllBytes path)))))

(defn- write-entry
  [^Path path entry]
  (Files/createDirectories (.getParent path) (make-array FileAttribute 0))
  (Files/deleteIfExists path)
  (if (map? entry)
    (Files/createSymbolicLink path (Path/of ^String (:link entry) (make-array String 0)) (make-array FileAttribute 0))
    (Files/write path ^bytes entry ^"[Ljava.nio.file.OpenOption;" (make-array OpenOption 0))))

(defn- get-previous-paths
  [out-dir]
  (let [file (io/file out-dir state-file)]
    (if (.exists file)
      (set (edn/read-string (slurp file)))
      #{})))

(defn sync-tree
  "Makes `out-dir` hold `files`, a map from relative path to bytes or
  `{:link target}`. Returns the counts of written, deleted and
  unchanged files."
  [out-dir files]
  (let [root     (.toPath (io/file out-dir))
        previous (get-previous-paths out-dir)
        stale    (remove #(contains? files %) previous)
        written  (reduce-kv (fn [written relative entry]
                              (let [path (.resolve root ^String relative)]
                                (if (same-entry? path entry)
                                  written
                                  (do (write-entry path entry)
                                      (inc written)))))
                            0
                            files)]
    (doseq [relative stale]
      (Files/deleteIfExists (.resolve root ^String relative)))
    (spit (io/file out-dir state-file) (pr-str (vec (sort (keys files)))))
    {:written   written
     :deleted   (count stale)
     :unchanged (- (count files) written)}))
