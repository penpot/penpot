;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.main
  "Command line of the Kitchen weaver.

      clojure -M -m kitchen.main weave [options]
      clojure -M -m kitchen.main watch [options]
      clojure -M -m kitchen.main hash [options] TARGET...
      clojure -M -m kitchen.main pairs [options]
      clojure -M -m kitchen.main survey [options] FROM TO
      clojure -M -m kitchen.main refresh [options] EXPERIMENT-DIR

  `watch` weaves, then weaves again each time core's working tree, the
  registry or a local experiment changes. It
  keeps experiments whose override hashes are stale, with a warning,
  so editing core doesn't drop them while developing.

  `pairs` prints the pairs of the registry's experiments whose
  conformance suites run together, a line each: the two ids, a tab,
  the ids to install, a tab, and why they pair.

  `survey` compares two commits of a branch made on core (`--repo`),
  such as a fork and its merge base, and prints a Markdown report of
  what porting it to an experiment takes; `--edn` also writes the data.

  `refresh` checks the hashes of the experiment in EXPERIMENT-DIR
  against core's working tree (`--core`) and shows how each stale
  target changed since the manifest's `core-commit`; `--accept` writes
  the new hashes and sets `core-commit` to core's HEAD.

  `hash` prints, for each core form named as a target (such as
  app.main.ui.viewer.header/header-options), the override entry an
  experiment's manifest needs, with the hash of core's current
  working tree."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.tools.cli :as cli]
   [kitchen.conformance :as conformance]
   [kitchen.manifest :as manifest]
   [kitchen.override :as override]
   [kitchen.refresh :as refresh]
   [kitchen.registry :as registry]
   [kitchen.repository :as repository]
   [kitchen.rust :as rust]
   [kitchen.source :as source]
   [kitchen.survey :as survey]
   [kitchen.tree :as tree]
   [kitchen.weaver :as weaver])
  (:gen-class))

(def ^:private cli-options
  [[nil "--core DIR" "Core repository"
    :default ".."]
   [nil "--core-commit COMMIT" "Core commit to weave, or working-tree"
    :default source/working-tree]
   [nil "--registry FILE" "Registry file"
    :default "../tmp/kitchen/penpot-kitchen-registry/registry.yaml"]
   [nil "--cache DIR" "Folder of the weaver's clones of experiment repositories"
    :default "../tmp/kitchen/repositories"]
   [nil "--out DIR" "Folder of the woven tree"
    :default "../tmp/kitchen/woven"]
   [nil "--own-public" "Give the woven frontend its own resources/public instead of linking core's (release builds)"]
   [nil "--pinned-only" "Leave out local entries: weave only experiments pinned to a commit (release builds)"]
   [nil "--only IDS" "Weave only these experiments of the registry, comma-separated (pair runs)"
    :parse-fn #(set (str/split % #","))]
   [nil "--repo DIR" "Repository of the branch to survey"
    :default ".."]
   [nil "--edn FILE" "Also write the survey's data to this file"]
   [nil "--accept" "Refresh: write the new hashes and core-commit to the manifest"]
   ["-h" "--help"]])

(defn- get-entries
  "Returns the registry's entries, only those `only` names when given."
  [{:keys [registry only]}]
  (cond->> (registry/get-entries registry)
    (some? only) (filterv #(contains? only (:id %)))))

(defn- get-entry-source
  "Returns where `entry` reads from, for reports."
  [{:keys [repository path commit local]}]
  (if (some? local)
    (str local)
    (str repository (when path (str " " path)) " at " commit)))

(defn- read-experiment
  [cache pinned-only {:keys [id] :as entry}]
  (try
    {:id id :files (repository/fetch-entry-files cache entry pinned-only)}
    (catch Exception cause
      {:id id :files {} :problems [(str "can't read " (get-entry-source entry) ": "
                                        (ex-message cause))]})))

(def ^:private linked-folders
  "Folders of the woven tree that link to core's: the packages, so the
  woven tree builds without installing them again."
  ["frontend/node_modules"
   "common/node_modules"
   "exporter/node_modules"])

(def ^:private public-folder
  "The frontend's public folder. By default it links to core's, so the
  development build writes where the devenv's nginx serves from; a
  release build needs its own."
  "frontend/resources/public")

(defn- get-links
  [core out own-public?]
  (let [core-root (.toPath (.getCanonicalFile (io/file core)))
        out-root  (.toPath (.getCanonicalFile (io/file out)))]
    (into {}
          (map (fn [folder]
                 (let [target (.resolve core-root ^String folder)
                       from   (.getParent (.resolve out-root ^String folder))]
                   [folder {:link (str (.relativize from target))}])))
          (cond-> linked-folders
            (not own-public?) (conj public-folder)))))

(def ^:private render-wasm-outputs
  "Files `render-wasm/build frontend` and `render-wasm/build exporter`
  write into core's sources. Git ignores them, so the woven tree takes
  them from core's last builds. The frontend build's other outputs
  live in `resources/public`, which the woven tree links."
  ["frontend/src/app/render_wasm/api/shared.js"
   "exporter/src/app/wasm/shared.js"])

(defn- get-render-wasm-outputs
  [core]
  (into {}
        (keep (fn [path]
                (let [file (io/file core path)]
                  (if (.isFile file)
                    [path (java.nio.file.Files/readAllBytes (.toPath file))]
                    (println "Warning: missing" path "- run render-wasm/build frontend and exporter in core")))))
        render-wasm-outputs))

(defn- print-report
  [{:keys [included excluded warnings]} counts]
  (println "Woven:" (if (seq included) (str/join ", " included) "no experiments"))
  (doseq [{:keys [id problems]} excluded]
    (println "Left out:" id)
    (doseq [problem problems]
      (println "  -" problem)))
  (doseq [{:keys [id warnings]} warnings]
    (println "Warning:" id)
    (doseq [warning warnings]
      (println "  -" warning)))
  (println (format "Files: %d written, %d deleted, %d unchanged"
                   (:written counts) (:deleted counts) (:unchanged counts))))

(defn- weave-tree
  [{:keys [core core-commit cache out own-public pinned-only] :as options} hashes]
  (let [entries     (get-entries options)
        ;; The woven tree links these folders or builds into them, so
        ;; core's content there, a link included, never comes along.
        ;; The renderer's outputs in core's sources join them, so the
        ;; weave can add to them.
        core-files  (-> (source/get-files core core-commit weaver/core-paths)
                        (source/remove-folders (conj linked-folders public-folder))
                        (merge (get-render-wasm-outputs core)))
        experiments (mapv #(read-experiment (io/file cache) pinned-only %) entries)
        result      (weaver/weave core-files experiments {:hashes hashes})
        counts      (tree/sync-tree out
                                    (merge (:files result)
                                           (get-links core out own-public))
                                    #(.canExecute (io/file core %)))]
    (print-report result counts)))

(defn- run-weave
  ([options]
   (run-weave options :strict))
  ([options hashes]
   (weave-tree options hashes)))

(defn- get-stamps
  "Returns what the watch compares to notice a change: modification
  times and sizes of core's working tree, of the registry, and of each
  local experiment."
  [{:keys [core registry]}]
  (let [entries (registry/get-entries registry)]
    {:registry    (.lastModified (io/file registry))
     :core        (source/get-stamps core weaver/core-paths)
     :experiments (into {}
                        (keep (fn [{:keys [id local]}]
                                (when (some? local)
                                  [id (source/get-disk-stamps local)])))
                        entries)}))

(defn- get-settled-stamps
  "Returns the stamps once they stop changing, so an editor or a git
  command that writes several files triggers one weave."
  [options]
  (loop [stamps (get-stamps options)]
    (Thread/sleep 200)
    (let [next-stamps (get-stamps options)]
      (if (= stamps next-stamps)
        stamps
        (recur next-stamps)))))

(defn- weave-and-report
  [options]
  (println (str "\n[" (.format (java.time.LocalTime/now)
                               (java.time.format.DateTimeFormatter/ofPattern "HH:mm:ss"))
                "] weaving"))
  (try
    (run-weave options :warn)
    (catch Exception cause
      (println "Weave failed:" (ex-message cause))))
  (flush))

(defn- run-watch
  [options]
  (loop [previous nil]
    (let [stamps (try
                   (get-stamps options)
                   (catch Exception cause
                     (println "Can't read the sources:" (ex-message cause))
                     previous))]
      (if (= stamps previous)
        (do (Thread/sleep 500)
            (recur previous))
        (let [settled (get-settled-stamps options)]
          (weave-and-report options)
          (recur settled))))))

(defn- get-target-hash
  [core target]
  (when-let [{ns-name :ns var-name :name} (manifest/parse-qualified-name target)]
    (when-let [file (first (for [root manifest/source-roots
                                 path (manifest/get-namespace-paths ns-name)
                                 :let [file (io/file core root path)]
                                 :when (.isFile file)]
                             file))]
      (override/inspect (slurp file) var-name))))

(defn- get-rust-hash
  "Returns `{:hash}` or `{:problem}` for the renderer item `target`."
  [core target]
  (let [file (io/file core rust/src-root (:file (rust/parse-target target)))]
    (if (.isFile file)
      (get (rust/get-hashes {(:file (rust/parse-target target)) (slurp file)} [target]) target)
      {:problem (str (.getPath file) " doesn't exist")})))

(defn- run-rust-hash
  [core target]
  (let [{:keys [hash problem]} (get-rust-hash core target)]
    (if (some? problem)
      (println "#" target problem)
      (println (str "  - target: " target "\n"
                    "    with: crate::exp::<id>::" (last (str/split target #"::")) "\n"
                    "    hash: \"" hash "\"")))))

(defn- run-clojure-hash
  [core target]
  (let [{:keys [kind hash]} (get-target-hash core target)]
    (cond
      (nil? hash)
      (println "#" target "is not defined in core")

      (nil? kind)
      (println "#" target "is not a defn, defn- or mf/defc")

      :else
      (println (str "  - target: " target "\n"
                    "    with: exp.<id>.<module>/" (:name (manifest/parse-qualified-name target)) "\n"
                    "    hash: \"" hash "\"")))))

(defn- run-hash
  [{:keys [core]} targets]
  (doseq [target targets]
    (if (rust/parse-target target)
      (run-rust-hash core target)
      (run-clojure-hash core target))))

(defn- run-pairs
  "Prints the pairs of the registry's experiments whose conformance
  suites run together, as `kitchen.conformance/format-pairs` formats
  them."
  [{:keys [cache pinned-only] :as options}]
  (let [experiments (mapv #(read-experiment (io/file cache) pinned-only %)
                          (get-entries options))]
    (print (conformance/format-pairs
            (conformance/get-pairs (weaver/get-manifests experiments))))
    (flush)))

(defn- run-survey
  [{:keys [repo edn]} from to]
  (let [result (survey/survey (io/file repo) from to)]
    (when edn
      (spit edn (pr-str result)))
    (print (survey/format-report result))
    (flush)))

(defn- run-refresh
  [{:keys [core accept]} dir]
  (let [file     (io/file dir "experiment.yaml")
        text     (slurp file)
        manifest (manifest/parse text)
        commit   (:core-commit manifest)
        results  (refresh/check manifest
                                #(refresh/read-core-file core source/working-tree %)
                                (when commit #(refresh/read-core-file core commit %)))]
    (print (refresh/format-report results commit))
    (when accept
      (let [head (str/trim (source/run-git core "rev-parse" "HEAD"))]
        (spit file (refresh/accept text results head))
        (println "Accepted: core-commit is now" head)))
    (flush)))

(defn -main
  [& args]
  (let [{:keys [options arguments errors summary]} (cli/parse-opts args cli-options)
        command (first arguments)]
    (cond
      (seq errors)
      (do (run! println errors)
          (System/exit 2))

      (= command "weave")
      (run-weave options)

      (= command "watch")
      (run-watch options)

      (= command "pairs")
      (run-pairs options)

      (and (= command "refresh") (= 2 (count arguments)))
      (run-refresh options (second arguments))

      (and (= command "survey") (= 3 (count arguments)))
      (run-survey options (second arguments) (nth arguments 2))

      (and (= command "hash") (seq (rest arguments)))
      (run-hash options (rest arguments))

      :else
      (do (println "Usage: kitchen weave [options]")
          (println "       kitchen watch [options]")
          (println "       kitchen pairs [options]")
          (println "       kitchen hash [options] TARGET...")
          (println "       kitchen survey [options] FROM TO")
          (println "       kitchen refresh [options] EXPERIMENT-DIR")
          (println summary)))
    (shutdown-agents)))
