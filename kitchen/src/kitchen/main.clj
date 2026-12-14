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

  `watch` weaves, then weaves again each time core's working tree, the
  registry, the checkouts file or an experiment read from its working
  tree changes. It
  keeps experiments whose override hashes are stale, with a warning,
  so editing core doesn't drop them while developing.

  `hash` prints, for each core form named as a target (such as
  app.main.ui.viewer.header/header-options), the override entry an
  experiment's manifest needs, with the hash of core's current
  working tree."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.tools.cli :as cli]
   [kitchen.manifest :as manifest]
   [kitchen.override :as override]
   [kitchen.registry :as registry]
   [kitchen.repository :as repository]
   [kitchen.source :as source]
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
   [nil "--checkouts FILE" "Local checkouts of experiment repositories, by URL (optional)"
    :default "../tmp/kitchen/checkouts.yaml"]
   [nil "--cache DIR" "Folder of the weaver's clones of experiment repositories"
    :default "../tmp/kitchen/repositories"]
   [nil "--out DIR" "Folder of the woven tree"
    :default "../tmp/kitchen/woven"]
   [nil "--own-public" "Give the woven frontend its own resources/public instead of linking core's (release builds)"]
   ["-h" "--help"]])

(defn- read-experiment
  [sources {:keys [id repository path commit]}]
  (try
    (let [dir (repository/fetch-repository-dir sources repository commit)]
      {:id id :files (source/get-folder-files dir commit path)})
    (catch Exception cause
      {:id id :files {} :problems [(str "can't read " repository (when path (str " " path))
                                        " at " commit ": " (ex-message cause))]})))

(defn- get-sources
  [{:keys [cache checkouts]}]
  {:cache     (io/file cache)
   :checkouts (repository/get-checkouts checkouts)})

(def ^:private linked-folders
  "Folders of the woven tree that link to core's: the packages, so the
  woven tree builds without installing them again."
  ["frontend/node_modules"
   "common/node_modules"])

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
  "Files `render-wasm/build frontend` writes into core's sources. Git
  ignores them, so the woven tree takes them from core's last build:
  v0 weaves no Rust code. Its other outputs live in
  `resources/public`, which the woven tree links."
  ["frontend/src/app/render_wasm/api/shared.js"])

(defn- get-render-wasm-outputs
  [core]
  (into {}
        (keep (fn [path]
                (let [file (io/file core path)]
                  (if (.isFile file)
                    [path (java.nio.file.Files/readAllBytes (.toPath file))]
                    (println "Warning: missing" path "- run render-wasm/build frontend in core")))))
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
  [{:keys [core core-commit registry out own-public] :as options} hashes]
  (let [entries     (registry/get-entries registry)
        sources     (get-sources options)
        ;; The woven tree links these folders or builds into them, so
        ;; core's content there, a link included, never comes along.
        core-files  (-> (source/get-files core core-commit weaver/core-paths)
                        (source/remove-folders (conj linked-folders public-folder)))
        experiments (mapv #(read-experiment sources %) entries)
        result      (weaver/weave core-files experiments {:hashes hashes})
        counts      (tree/sync-tree out (merge (:files result)
                                               (get-render-wasm-outputs core)
                                               (get-links core out own-public)))]
    (print-report result counts)))

(defn- run-weave
  ([options]
   (run-weave options :strict))
  ([options hashes]
   (weave-tree options hashes)))

(defn- get-stamps
  "Returns what the watch compares to notice a change: modification
  times and sizes of core's working tree, of the registry, of the
  checkouts file, and of each experiment read from its working tree."
  [{:keys [core registry checkouts]}]
  (let [entries       (registry/get-entries registry)
        checkout-dirs (repository/get-checkouts checkouts)]
    {:registry    (.lastModified (io/file registry))
     :checkouts   (.lastModified (io/file checkouts))
     :core        (source/get-stamps core weaver/core-paths)
     :experiments (into {}
                        (keep (fn [{:keys [id repository path commit]}]
                                (when-let [dir (and (= commit source/working-tree)
                                                    (get checkout-dirs repository))]
                                  [id (source/get-stamps dir (if path [path] []))])))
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
    (let [file (io/file core "frontend/src" (first (manifest/get-namespace-paths ns-name)))]
      (when (.isFile file)
        (override/inspect (slurp file) var-name)))))

(defn- run-hash
  [{:keys [core]} targets]
  (doseq [target targets]
    (let [{:keys [kind hash]} (get-target-hash core target)]
      (cond
        (nil? hash)
        (println "#" target "is not defined in core")

        (nil? kind)
        (println "#" target "is not a defn, defn- or mf/defc")

        :else
        (println (str "  - target: " target "\n"
                      "    with: exp.<id>.<module>/" (:name (manifest/parse-qualified-name target)) "\n"
                      "    hash: \"" hash "\""))))))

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

      (and (= command "hash") (seq (rest arguments)))
      (run-hash options (rest arguments))

      :else
      (do (println "Usage: kitchen weave [options]")
          (println "       kitchen watch [options]")
          (println "       kitchen hash [options] TARGET...")
          (println summary)))
    (shutdown-agents)))
