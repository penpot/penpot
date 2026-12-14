;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.main
  "Command line of the Kitchen weaver.

      clojure -M -m kitchen.main weave [options]"
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.tools.cli :as cli]
   [kitchen.registry :as registry]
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
    :default "../tmp/kitchen/registry.yaml"]
   [nil "--out DIR" "Folder of the woven tree"
    :default "../tmp/kitchen/woven"]
   ["-h" "--help"]])

(defn- read-experiment
  [{:keys [id dir commit]}]
  (try
    {:id id :files (source/get-files dir commit [])}
    (catch Exception cause
      {:id id :files {} :problems [(str "can't read " dir " at " commit ": " (ex-message cause))]})))

(defn- get-links
  "Returns the woven `node_modules` folders, linked to core's so the
  woven tree builds without installing packages again."
  [core out]
  (let [core-root (.toPath (.getCanonicalFile (io/file core)))
        out-root  (.toPath (.getCanonicalFile (io/file out)))]
    (into {}
          (map (fn [module]
                 (let [target (.resolve core-root (str module "/node_modules"))
                       from   (.resolve out-root module)]
                   [(str module "/node_modules") {:link (str (.relativize from target))}])))
          weaver/core-paths)))

(def ^:private render-wasm-outputs
  "Files `render-wasm/build frontend` writes into core's frontend. Git
  ignores them, so the woven tree takes them from core's last build:
  v0 weaves no Rust code."
  ["frontend/src/app/render_wasm/api/shared.js"
   "frontend/resources/public/js/render-wasm.js"
   "frontend/resources/public/js/render-wasm.wasm"])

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
  [{:keys [included excluded]} counts]
  (println "Woven:" (if (seq included) (str/join ", " included) "no experiments"))
  (doseq [{:keys [id problems]} excluded]
    (println "Left out:" id)
    (doseq [problem problems]
      (println "  -" problem)))
  (println (format "Files: %d written, %d deleted, %d unchanged"
                   (:written counts) (:deleted counts) (:unchanged counts))))

(defn- run-weave
  [{:keys [core core-commit registry out]}]
  (let [entries     (registry/get-entries registry)
        core-files  (source/get-files core core-commit weaver/core-paths)
        experiments (mapv read-experiment entries)
        result      (weaver/weave core-files experiments)
        counts      (tree/sync-tree out (merge (:files result)
                                               (get-render-wasm-outputs core)
                                               (get-links core out)))]
    (print-report result counts)))

(defn -main
  [& args]
  (let [{:keys [options arguments errors summary]} (cli/parse-opts args cli-options)
        command (first arguments)]
    (cond
      (seq errors)
      (do (run! println errors)
          (System/exit 2))

      (or (:help options) (not= command "weave"))
      (do (println "Usage: kitchen weave [options]")
          (println summary))

      :else
      (run-weave options))
    (shutdown-agents)))
