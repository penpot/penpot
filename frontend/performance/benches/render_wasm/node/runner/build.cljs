;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.runner.build
  "These functions build the renderer and package it with the code that runs
  benchmarks in Node and the browser.

  Each build gets its own directory under
  frontend/target/performance/render-wasm/builds/. It contains the renderer
  compiled to WebAssembly, a list of benchmarks that Node can load, and the
  page and JavaScript that run them in a browser.

  Run `prepare` from Node in a checkout with the project's build tools and
  dependencies installed. Stop other builds and any processes that rebuild the
  renderer on file changes until it finishes."
  (:require
   ["fs" :as fs]
   ["path" :as path]
   ["url" :as url]
   [app.common.transit :as transit]
   [benches.render-wasm.errors :as errors :refer [attempt failure?]]
   [benches.render-wasm.features.selection :as selection]
   [benches.render-wasm.identity :as identity]
   [benches.render-wasm.node.catalog.loader :as catalog]
   [benches.render-wasm.node.log :as log]
   [benches.render-wasm.node.process :as process]
   [benches.render-wasm.node.settings :as settings]
   [benches.render-wasm.node.storage.artifacts :as artifacts]
   [benches.render-wasm.node.storage.font-files :as font-files]
   [clojure.string :as str]))

(defn ^:async git-provenance
  "Read the Git commit ID and whether the checkout containing `root` has local
  changes, including staged changes and untracked files.

  `bounds` supplies :deadline, an absolute time in milliseconds since the Unix
  epoch, and an optional :signal AbortSignal to cancel the work.

  Return a promise of a map containing :sha, the commit ID, and :dirty, which
  is true when the checkout has local changes. If Git information is
  unavailable, log a warning and return nil for both values. Fatal process
  failures, timeouts and cancellation reject the promise."
  [root bounds]
  (try
    (let [options (merge bounds {:command "git" :cwd root})
          sha     (await (process/run (assoc options :args ["rev-parse" "HEAD"])))
          status  (await (process/run (assoc options :args ["status" "--porcelain"])))]
      {:sha (str/trim (:stdout sha)) :dirty (not (str/blank? (:stdout status)))})
    (catch :default cause
      (if (or (errors/fatal? cause)
              (contains? #{:process-timeout :process-cancelled} (:type (ex-data cause))))
        (throw cause)
        (do
          (log/warn (str "Git provenance unavailable: " (errors/message-of cause)))
          {:sha nil :dirty nil})))))

(defn- check-profile-marks
  "Require :cljs-profile-marks to be false in the map describing the compiled
  code. This flag indicates whether extra calls record timings for profiling;
  those calls can affect benchmark measurements. Return the map or throw."
  [compiled]
  (when-not (false? (:cljs-profile-marks compiled))
    (throw (ex-info "compiled benchmark enables profiling marks or omits its setting"
                    {:type ::profile-marks :compiled compiled})))
  compiled)

(defn- ^:async validate-browser
  "Checks that the JavaScript compiled for the browser belongs to the requested
  build and has profiling disabled.

    build: supplies the expected :id and :browser-dir, the directory containing
        browser.js.
    root: the frontend directory.
    bounds: supplies :deadline, an absolute time in milliseconds since the Unix
        epoch, and an optional :signal AbortSignal for cancellation.

  Returns a promise of the code's build information, including :build-id and
  :cljs-profile-marks. Rejects the promise if loading or checking the code fails."
  [build root bounds]
  (let [module-url (.-href (url/pathToFileURL (path/join (:browser-dir build) "browser.js")))
        script     "const {default: bridge} = await import(process.env.RENDER_BENCH_MODULE_URL); process.stdout.write(bridge.buildIdentity());"
        result     (await (process/run (merge bounds
                                              {:command (.-execPath js/process) :cwd root
                                               :args ["--input-type=module" "-e" script]
                                               :env {"RENDER_BENCH_MODULE_URL" module-url}})))]
    (check-profile-marks (identity/check (:id build) (transit/decode-str (:stdout result))))))

(defn- ^:async save-git-provenance
  [build root bounds]
  (let [git (await (git-provenance root bounds))]
    (artifacts/write-manifest build (assoc-in (:manifest build) [:provenance :git] git))))

(defn- run-compiler
  [bounds command]
  (process/run (merge bounds command
                      {:capture-output? false
                       :on-line (fn [line _] (log/debug line))})))

(defn- renderer-command
  [root {:keys [id renderer-dir]} {:keys [default-features? features]} facts-path]
  (let [cwd  (path/resolve root ".." "render-wasm")
        args (cond-> ["frontend"]
               (not default-features?) (conj "--no-default-features")
               (seq features) (into ["--features" (str/join "," features)]))]
    {:command (path/join cwd "build")
     :args args
     :cwd cwd
     :env {"PENPOT_WASM_PREPARED" "1"
           "NODE_ENV" "production"
           "BUILD_MODE" "release"
           "VERSION_TAG" id
           "FRONTEND_DEST" renderer-dir
           "FRONTEND_SHARED_DEST" (path/join root "src" "app" "render_wasm" "api" "shared.js")
           "RENDER_WASM_SHARED_ARTIFACT" (path/join renderer-dir "shared.js")
           "RENDER_WASM_BUILD_INFO" facts-path}}))

(defn- with-cargo-facts
  [manifest selection ^js facts]
  (let [profile  (js->clj (.-profile facts) :keywordize-keys true)
        resolved (:features (selection/feature-selection
                             {:features (js->clj (.-features facts))
                              :default-features? (:default-features? selection)}))]
    (when-not (and (= "3" (:opt_level profile))
                   (false? (:debug_assertions profile)))
      (throw (ex-info "Cargo did not produce an optimized renderer"
                      {:type ::renderer-profile :profile profile})))
    (cond-> (-> manifest
                (update :functional assoc
                        :features resolved
                        :default-features? (boolean (some #{"default"} resolved)))
                (assoc-in [:provenance :cargo-profile] profile))
      (js/Object.hasOwn facts "environment")
      (assoc :environment (js->clj (.-environment facts))))))

(defn- ^:async compile-renderer
  [build root selection bounds]
  (log/info "Renderer compiling")
  (let [facts-path (path/join (:renderer-dir build) "cargo-build.json")
        command    (renderer-command root build selection facts-path)]
    (await (run-compiler bounds command))
    (let [facts    (js/JSON.parse (fs/readFileSync facts-path "utf8"))
          manifest (with-cargo-facts (:manifest build) selection facts)]
      (artifacts/write-manifest build manifest))))

(defn- ^:async compile-modules
  [{:keys [id dir browser-dir index-path]} root bounds]
  (log/info "Modules compiling")
  (await (run-compiler bounds
                       {:command "clojure"
                        :cwd root
                        :args ["-M:dev:renderer-bench" "release"
                               "bench-render-wasm-catalog" "bench-render-wasm-browser"]
                        :env {"RENDER_BENCH_BUILD_ID" id
                              "RENDER_BENCH_CASES_DIR" dir
                              "RENDER_BENCH_BROWSER_DIR" browser-dir}}))
  (fs/copyFileSync (path/join root "performance" "benches" "render_wasm" "browser" "index.html")
                   index-path))

(defn- ^:async get-case-definitions
  [build]
  (log/info "Validating")
  (check-profile-marks (await (catalog/build-identity build)))
  (await (catalog/collect build {:master-seed 42})))

(defn- retain-font-assets
  [build root font-dirs definitions]
  (let [assets (font-files/get-assets root font-dirs definitions)]
    (if (seq (:fonts assets))
      (let [provenance (font-files/get-provenance assets)
            manifest   (update (:manifest build) :provenance merge provenance)]
        (font-files/write-assets (:dir build) assets #(artifacts/write-manifest build manifest)))
      build)))

(defn- ^:async finish-build
  [build root bounds]
  (await (validate-browser build root bounds))
  (artifacts/check-files build)
  (when (zero? (process/remaining (:deadline bounds)))
    (throw (ex-info "preparation deadline expired" {:type :process-timeout})))
  (log/info "  ready")
  (artifacts/write-manifest build (assoc (:manifest build) :status :ready)))

(defn- fail-preparation
  [phase {:keys [id manifest manifest-path log-path] :as build} cause]
  (let [cause-data     (ex-data cause)
        context        (errors/project-context cause-data)
        failure        (errors/evidence phase cause)
        saved          (when (= :building (:status manifest))
                         (attempt :catch-fatal
                                  (artifacts/write-manifest
                                   build (assoc manifest :status :failed :failure failure))))
        manifest-error (when (failure? saved) (errors/message-of saved))
        message        "renderer build preparation failed"
        data           (cond-> (merge context
                                      {:type ::preparation-failed
                                       :build-id id
                                       :phase phase
                                       :log-path (or (:log-path cause-data) log-path)
                                       :reason (str/join " -> " (keep :message (:cause failure)))})
                         manifest-error (assoc :manifest-error manifest-error))]
    (throw (if manifest-error
             (errors/fatal-error
              message data
              (errors/combine [{:error cause}
                               {:phase "storage" :operation :write-manifest
                                :path manifest-path :error saved}]))
             (ex-info message data cause)))))

(defn- ^:async run-phase
  "Returns the phase result or reports its failure against the supplied build."
  [phase build run & args]
  (try
    (await (apply run build args))
    (catch :default cause
      (fail-preparation phase build cause))))

(defn ^:async prepare
  "Build the renderer and the programs that run benchmarks, and save the files
  for later benchmark runs.

  Pass an options map with :root set to the frontend directory. If omitted,
  the function locates that directory from the Node program's location.

  Cargo features choose which optional parts of the renderer to compile. Use
  :selection {:default-features? true :features []} to enable Cargo's defaults.
  Put additional feature names from render-wasm/Cargo.toml in the vector, and
  set :default-features? to false to disable the declared defaults. The
  :features option accepts the same map when :selection is absent. Omit both
  options to use Cargo's defaults.

  :build-timeout-ms sets the time allowed for building, in milliseconds
  (300000 by default). An optional `:signal AbortSignal` cancels the work.
  An optional :on-created function receives a map with the build's ID and
  paths after its directory, log and initial metadata file exist. This callback
  runs before compilation. Await the promise from `prepare` before using the
  compiled files.

  Optional `:font-dirs` supplies additional font directories in search order.

  The promise resolves to a map with :id, the build's unique identifier;
  :dir, its output directory; :log-path, its compiler log; and :manifest,
  metadata describing the build and its settings. :cases-path points to the
  JavaScript module that lists the benchmarks for Node. :browser-dir and
  :renderer-dir contain the compiled programs, and :index-path points to the
  HTML page.

  A failure rejects the promise and keeps any files already written for
  inspection. Error data includes :build-id and :log-path when available."
  [{:keys [root features selection build-timeout-ms signal on-created font-dirs]
    :or {build-timeout-ms settings/default-build-timeout-ms}}]
  (when-not (and (js/Number.isSafeInteger build-timeout-ms) (pos? build-timeout-ms))
    (throw (ex-info "build timeout must be a positive integer" {:type ::invalid-timeout})))
  (let [root      (or root (artifacts/frontend-root))
        selection (selection/feature-selection (or selection features))
        bounds    {:deadline (process/deadline build-timeout-ms) :signal signal}
        initial   (artifacts/create-build root selection {:git {:sha nil :dirty nil}
                                                          :feature-selection selection})]
    (binding [log/*log-path* (:log-path initial)]
      (when on-created
        (try
          (on-created initial)
          (catch :default cause
            (fail-preparation :storage initial cause))))
      (let [build       (await (run-phase :provenance initial save-git-provenance root bounds))
            build       (await (run-phase :renderer build compile-renderer root selection bounds))
            _           (await (run-phase :cljs build compile-modules root bounds))
            definitions (await (run-phase :identity build get-case-definitions))
            build       (await (run-phase :font-fixtures build retain-font-assets root font-dirs definitions))]
        (await (run-phase :identity build finish-build root bounds))))))
