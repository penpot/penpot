;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.source
  "Files of a git repository, read at a commit or from its working tree.

  A file is a map entry from its repository-relative path to either its
  bytes or `{:link target}` for a symbolic link."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   java.io.File
   java.nio.file.Files
   java.nio.file.LinkOption
   java.nio.file.Path))

(def working-tree
  "Commit name that reads the working tree: tracked files and untracked
  files git does not ignore, as they are on disk."
  "working-tree")

(defn run-git
  "Runs git in `dir` and returns its standard output as a string."
  [dir & args]
  (let [process (-> (ProcessBuilder. ^java.util.List (into ["git" "-C" (str dir)] args))
                    (.redirectErrorStream false)
                    (.start))
        output  (future (slurp (.getInputStream process)))
        errors  (future (slurp (.getErrorStream process)))
        status  (.waitFor process)]
    (when-not (zero? status)
      (throw (ex-info (str "git " (str/join " " args) " failed: " (str/trim @errors))
                      {:dir (str dir) :args args :status status})))
    @output))

(defn- read-entry
  [^Path path]
  (if (Files/isSymbolicLink path)
    {:link (str (Files/readSymbolicLink path))}
    (Files/readAllBytes path)))

(defn- regular-or-link?
  [^Path path]
  (or (Files/isSymbolicLink path)
      (Files/isRegularFile path (make-array LinkOption 0))))

(defn- list-working-tree
  "Returns the repository-relative paths of the working tree under
  `paths` that exist on disk: tracked files deleted from disk are
  listed by git too."
  [dir paths]
  (let [listed (apply run-git dir "ls-files" "-z" "--cached" "--others" "--exclude-standard" "--" paths)]
    (filterv #(regular-or-link? (.toPath (io/file dir %)))
             (remove str/blank? (str/split listed #"\u0000")))))

(defn- get-working-tree-files
  [dir paths]
  (into (sorted-map)
        (map (fn [relative]
               [relative (read-entry (.toPath (io/file dir relative)))]))
        (list-working-tree dir paths)))

(defn remove-folders
  "Returns `files`, a map from repository-relative path, without the
  paths that are one of `folders` or lie inside one."
  [files folders]
  (into (empty files)
        (remove (fn [[path _]]
                  (some #(or (= path %) (str/starts-with? path (str % "/")))
                        folders)))
        files))

(defn get-stamps
  "Returns a map from path to `[modified-time size]` with the working
  tree files under `paths`, to notice changes without reading them."
  [dir paths]
  (into {}
        (map (fn [relative]
               (let [file (io/file dir relative)]
                 [relative [(.lastModified file) (.length file)]])))
        (list-working-tree dir paths)))

(defn- delete-tree
  [^File dir]
  (doseq [^File file (reverse (file-seq dir))]
    (.delete file)))

(defn- get-commit-files
  [dir commit paths]
  (let [tmp     (.toFile (Files/createTempDirectory "kitchen-archive" (make-array java.nio.file.attribute.FileAttribute 0)))
        archive (io/file tmp "archive.tar")
        out     (io/file tmp "files")]
    (try
      (.mkdirs out)
      (apply run-git dir "archive" "--format=tar" "-o" (str archive) commit "--" paths)
      (let [process (.start (ProcessBuilder. ["tar" "-xf" (str archive) "-C" (str out)]))]
        (when-not (zero? (.waitFor process))
          (throw (ex-info "tar failed" {:archive (str archive)}))))
      (let [root (.toPath out)]
        (into (sorted-map)
              (comp (map #(.toPath ^File %))
                    (filter regular-or-link?)
                    (map (fn [^Path path]
                           [(str/replace (str (.relativize root path)) File/separator "/")
                            (read-entry path)])))
              (file-seq out)))
      (finally
        (delete-tree tmp)))))

(defn get-files
  "Returns a sorted map with the files of the repository at `dir` under
  `paths`, read at `commit`, or from the working tree when `commit` is
  `working-tree`. With no paths, every file."
  [dir commit paths]
  (let [paths (vec paths)]
    (if (= commit working-tree)
      (get-working-tree-files dir paths)
      (get-commit-files dir commit paths))))

(defn- list-disk-files
  "Returns the paths, relative to `dir`, of the files and links under
  `dir`, leaving out `.git` folders."
  [^File dir]
  (let [root (.toPath dir)]
    (into []
          (comp (map #(.toPath ^File %))
                (filter regular-or-link?)
                (map #(str/replace (str (.relativize root ^Path %)) File/separator "/"))
                (remove #(some #{".git"} (str/split % #"/"))))
          (file-seq dir))))

(defn get-disk-files
  "Returns a sorted map with the files under `dir` as they are on disk,
  `dir` being any folder, in a git repository or not. `.git` folders
  are left out."
  [dir]
  (let [dir (io/file dir)]
    (when-not (.isDirectory dir)
      (throw (ex-info (str dir " is not a folder") {:dir (str dir)})))
    (into (sorted-map)
          (map (fn [relative]
                 [relative (read-entry (.toPath (io/file dir relative)))]))
          (list-disk-files dir))))

(defn get-disk-stamps
  "Returns a map from path to `[modified-time size]` with the files
  under `dir`, to notice changes without reading them."
  [dir]
  (let [dir (io/file dir)]
    (if (.isDirectory dir)
      (into {}
            (map (fn [relative]
                   (let [file (io/file dir relative)]
                     [relative [(.lastModified file) (.length file)]])))
            (list-disk-files dir))
      {})))

(defn get-folder-files
  "Returns a sorted map with the files of the repository at `dir` under
  `folder`, read at `commit` or from the working tree, with paths
  relative to `folder`. With a nil `folder`, every file."
  [dir commit folder]
  (if (nil? folder)
    (get-files dir commit [])
    (let [prefix (str folder "/")]
      (into (sorted-map)
            (keep (fn [[path data]]
                    (when (str/starts-with? path prefix)
                      [(subs path (count prefix)) data])))
            (get-files dir commit [folder])))))
