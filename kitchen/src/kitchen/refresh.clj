;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.refresh
  "Finds an experiment's overrides whose core targets changed, and
  shows how each changed since the core commit its hashes were taken on
  (the manifest's `core-commit`), so its author can update the
  replacement and accept the new hash.

  Accepting rewrites the manifest's text in place: the stale hashes and
  `core-commit`, nothing else."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [kitchen.manifest :as manifest]
   [kitchen.override :as override]
   [kitchen.rust :as rust]
   [kitchen.source :as source]))

;; ---- Reading core

(defn read-core-file
  "Returns the text of `path` in the core repository at `dir`, read at
  `commit`, or from the working tree when `commit` is
  `source/working-tree`. Nil when it doesn't exist there."
  [dir commit path]
  (if (= commit source/working-tree)
    (let [file (io/file dir path)]
      (when (.isFile file)
        (slurp file)))
    (try
      (source/run-git dir "show" (str commit ":" path))
      (catch Exception _ nil))))

(defn- get-clojure-form
  [read-file target]
  (let [{ns-name :ns var-name :name} (manifest/parse-qualified-name target)]
    (first (for [root manifest/source-roots
                 path (manifest/get-namespace-paths ns-name)
                 :let [text (read-file (str root "/" path))
                       form (some-> text (override/get-source var-name))]
                 :when (some? form)]
             form))))

(defn- get-rust-form
  [read-file target]
  (let [{:keys [file item]} (rust/parse-target target)
        text                (read-file (str rust/src-root file))]
    (when (some? text)
      (->> (get-in (rust/get-items {file text}) [file :items])
           (filter #(= item (:item %)))
           (first)
           (:source)))))

(defn get-form
  "Returns the source of the core form or Rust item `target`, as
  written, reading files with `read-file` (a path to its text, or nil);
  nil when there is none."
  [read-file target]
  (if (rust/parse-target target)
    (get-rust-form read-file target)
    (get-clojure-form read-file target)))

;; ---- Checking

(defn check
  "Returns, for each override of `manifest`, a map with its `:target`,
  `:with`, recorded `:hash`, `:status` (`:fresh`, `:stale` or
  `:missing`), the target's source now (`:after`) and, when
  `read-before` is given, at the manifest's `core-commit` (`:before`)."
  [{:keys [overrides]} read-now read-before]
  (mapv (fn [{:keys [target with hash]}]
          (let [after (get-form read-now target)]
            {:target target
             :with   with
             :hash   hash
             :found  (some-> after override/get-source-hash)
             :status (cond
                       (nil? after)                                  :missing
                       (= hash (override/get-source-hash after))     :fresh
                       :else                                         :stale)
             :before (when read-before (get-form read-before target))
             :after  after}))
        overrides))

;; ---- Line diffs

(defn get-line-diff
  "Returns the lines of a diff from `before` to `after`: each line of
  either, prefixed with `-` (only in `before`), `+` (only in `after`)
  or a space (in both)."
  [before after]
  (let [a     (vec (str/split-lines before))
        b     (vec (str/split-lines after))
        n     (count a)
        m     (count b)
        width (inc m)
        ;; lengths of the longest common subsequences of the suffixes,
        ;; row by row: (i, j) at i * width + j
        table (int-array (* (inc n) width))
        at    (fn [i j] (aget table (+ (* i width) j)))]
    (doseq [i (range (dec n) -1 -1)
            j (range (dec m) -1 -1)]
      (aset table (+ (* i width) j)
            (int (if (= (a i) (b j))
                   (inc (at (inc i) (inc j)))
                   (max (at (inc i) j) (at i (inc j)))))))
    (loop [i 0 j 0 lines (transient [])]
      (cond
        (and (< i n) (< j m) (= (a i) (b j)))
        (recur (inc i) (inc j) (conj! lines (str " " (a i))))

        (and (< i n) (or (= j m) (>= (at (inc i) j) (at i (inc j)))))
        (recur (inc i) j (conj! lines (str "-" (a i))))

        (< j m)
        (recur i (inc j) (conj! lines (str "+" (b j))))

        :else
        (persistent! lines)))))

;; ---- Report

(defn format-report
  "Returns the text that `kitchen.main refresh` prints for `results`."
  [results core-commit]
  (let [stale   (filter #(= :stale (:status %)) results)
        missing (filter #(= :missing (:status %)) results)]
    (str/join
     "\n"
     (concat
      [(str (count results) " overrides: " (count (filter #(= :fresh (:status %)) results)) " fresh, "
            (count stale) " stale, " (count missing) " missing in core.")]
      (mapcat (fn [{:keys [target]}]
                ["" (str "## " target) "Missing in core: the override can't apply."])
              missing)
      (mapcat (fn [{:keys [target with found before after]}]
                (concat
                 ["" (str "## " target)
                  (str "Replaced by " with "; its hash is now " found ".")]
                 (if (some? before)
                   (cons (str "Changes since " core-commit ":") (get-line-diff before after))
                   ["No core-commit to compare with. The form now:" after])))
              stale)
      [""]))))

;; ---- Accepting

(defn- target-line?
  [line target]
  (some? (re-matches (re-pattern (str "\\s*-?\\s*target:\\s*\"?" (java.util.regex.Pattern/quote target) "\"?\\s*"))
                     line)))

(defn accept
  "Returns the manifest `text` with the new hash of each stale override
  in `results`, and `core-commit` set to `commit`. Other lines stay as
  written."
  [text results commit]
  (let [stale (into {} (comp (filter #(= :stale (:status %)))
                             (map (juxt :target :found)))
                    results)
        lines (str/split-lines text)
        lines (loop [[line & more] lines current nil out []]
                (cond
                  (nil? line)
                  out

                  (re-find #"^\s*-?\s*target:" line)
                  (recur more (some #(when (target-line? line %) %) (keys stale)) (conj out line))

                  (and current (re-find #"^\s*hash:" line))
                  (recur more nil (conj out (str/replace line #"hash:.*$" (str "hash: \"" (get stale current) "\""))))

                  :else
                  (recur more current (conj out line))))
        commit-line (str "core-commit: \"" commit "\"")
        lines (if (some #(str/starts-with? % "core-commit:") lines)
                (mapv #(if (str/starts-with? % "core-commit:") commit-line %) lines)
                (let [[head tail] (split-with #(not (str/starts-with? % "id:")) lines)]
                  (vec (concat head (take 1 tail) [commit-line] (rest tail)))))]
    (str (str/join "\n" lines) "\n")))
