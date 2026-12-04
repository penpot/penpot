;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.catalog.checkout
  "Collects benchmark listings from the current checkout."
  (:require
   ["node:fs" :as fs]
   ["node:path" :as path]
   [benches.render-wasm.errors :as errors]
   [benches.render-wasm.node.catalog.loader :as catalog]
   [benches.render-wasm.node.log :as log]
   [benches.render-wasm.node.process :as process]
   [benches.render-wasm.node.settings :as settings]
   [clojure.string :as str]))

(defn- compiler-diagnostic
  [cause]
  (let [{:keys [stdout stderr]} (ex-data cause)]
    (when-let [output (or (some-> stderr str/trim not-empty)
                          (some-> stdout str/trim not-empty))]
      (->> (str/replace output #"\u001b\[[0-9;]*m" "")
           str/split-lines
           (map str/trim)
           (remove str/blank?)
           (str/join " | ")))))

(defn- ^:async compile-catalogue
  [root directory signal]
  (log/info "Compiling case catalogue")
  (try
    (await (process/run
            {:command "clojure"
             :args ["-M:dev:renderer-bench" "compile" "bench-render-wasm-catalog"]
             :cwd root
             :deadline (process/deadline settings/default-build-timeout-ms)
             :signal signal
             :on-line (fn [line _] (log/debug line))
             :env {"RENDER_BENCH_CASES_DIR" directory}}))
    (catch :default cause
      (throw (if-let [diagnostic (compiler-diagnostic cause)]
               (errors/with-data cause {:reason diagnostic})
               cause)))))

(defn ^:async get-listing
  "Compiles and collects the benchmark catalogue from a frontend directory.
  Returns a Promise of the validated scene and case listing."
  [root signal]
  (let [target     (path/join root "target")
        _          (fs/mkdirSync target #js {:recursive true})
        directory  (fs/mkdtempSync (path/join target "render-bench-catalog-"))
        cases-path (path/join directory "cases.js")
        listing    (errors/attempt :catch-fatal
                                   (await (compile-catalogue root directory signal))
                                   (await (catalog/get-listing cases-path)))
        cleanup    (errors/attempt :catch-fatal
                                   (fs/rmSync directory #js {:recursive true :force true}))]
    (when-let [failure (errors/combine [{:error listing}
                                        {:error cleanup :operation :remove-directory :path directory}])]
      (throw failure))
    listing))
