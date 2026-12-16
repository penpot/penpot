;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.storage.artifacts
  "Managed renderer builds and output homes for benchmark runs and comparisons.

  Here, 'managed' means that the runner owns the build directory and its
  contents, which can be deleted by means of the `purge` command."
  (:require
   ["fs" :as fs]
   ["path" :as path]
   [app.common.schema :as sm]
   [app.common.transit :as transit]
   [benches.render-wasm.codec :as codec]
   [benches.render-wasm.errors :as errors]
   [benches.render-wasm.font-fixtures :as fixtures]
   [benches.render-wasm.node.files :as files]
   [benches.render-wasm.node.storage.font-files :as font-files]
   [benches.render-wasm.node.time :as time]
   [clojure.string :as str]))

(def schema:build
  "Stored renderer build identity, lifecycle and provenance."
  [:map
   [:type [:= :renderer-build]]
   [:id [:string {:min 1}]]
   [:status [:enum :building :ready :failed]]
   [:created-at :string]
   [:updated-at :string]
   [:environment {:optional true} [:map-of :string :string]]
   [:failure {:optional true} errors/schema:diagnostic]
   [:functional :map]
   [:provenance [:map
                 [:font-digests {:optional true} [:map-of [:fn fixtures/filename?] [:fn fixtures/digest?]]]]]])

(defn executable-dir
  "Returns the directory of the Node entry point.

  ESM boots expose the absolute script path in process.argv[1]; CommonJS
  boots can use __dirname. Neither uses the caller's cwd."
  []
  (if (exists? js/__dirname)
    js/__dirname
    (let [script (aget js/process.argv 1)]
      (when (and (string? script) (path/isAbsolute script))
        (try
          (path/dirname (fs/realpathSync script))
          (catch :default _
            (path/dirname script)))))))

(defn frontend-root
  "Finds the frontend checkout by walking up from the Node entry point.

  Supports target/performance/render-wasm/runner.js and the ESM
  target/{performance-tests,tests}/test.js boots, independent of caller cwd."
  []
  (let [directory (executable-dir)]
    (when-not directory
      (throw (ex-info "cannot locate the Node executable directory"
                      {:type ::missing-executable-dir
                       :argv (aget js/process.argv 1)
                       :path (aget js/process.argv 1)})))
    (loop [dir (path/resolve directory)]
      (let [deps   (path/join dir "deps.edn")
            scenes (path/join dir "performance" "benches" "render_wasm")
            parent (path/dirname dir)]
        (cond
          (and (fs/existsSync deps) (.isFile ^js (fs/statSync deps))
               (fs/existsSync scenes) (.isDirectory ^js (fs/statSync scenes)))
          dir

          (= parent dir)
          (throw (ex-info "cannot locate the frontend checkout"
                          {:type ::missing-frontend-root
                           :executable-dir directory
                           :path directory}))

          :else
          (recur parent))))))

(defn valid-id?
  "True for IDs of up to 128 letters, digits, underscores or hyphens,
  starting with a letter or digit."
  [id]
  (and (string? id)
       (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9_-]{0,127}" id))))

(defn- check-id
  [id]
  (when-not (valid-id? id)
    (throw (ex-info "invalid renderer build id" {:type ::invalid-id :id id})))
  id)

(defn invalid-home
  "Throws an ::invalid-home exception with `data` and an optional cause."
  ([message data]
   (throw (ex-info message (assoc data :type ::invalid-home))))
  ([message data cause]
   (throw (ex-info message (assoc data :type ::invalid-home) cause))))

(defn check-home-id
  "Returns `id` when it is valid, or throws ::invalid-home with `message`."
  [id message]
  (when-not (valid-id? id)
    (invalid-home message {:id id}))
  id)

(defn check-output-dir
  "Resolves an explicit user directory from the caller's cwd and checks that it
  does not exist. Returns nil for nil. Does not create anything."
  [dir]
  (when (some? dir)
    (when (str/blank? dir)
      (invalid-home "output directory requires a nonempty path" {}))
    (let [resolved (path/resolve dir)
          exists?  (try
                     (fs/lstatSync resolved #js {:throwIfNoEntry false})
                     (catch :default cause
                       (let [detail (errors/message-of cause)]
                         (invalid-home (str "cannot inspect output directory: " detail)
                                       {:path resolved :cause detail}
                                       cause))))]
      (when exists?
        (invalid-home "output directory already exists" {:path resolved}))
      resolved)))

(defn- create-home*
  [dir stem]
  (let [log-path (path/join dir (str stem ".log"))]
    (fs/mkdirSync dir #js {:recursive true})
    (fs/writeFileSync log-path "" #js {:encoding "utf8" :flag "wx"})
    {:dir dir
     :log-path log-path
     :record-path (path/join dir (str stem ".transit"))}))

(defn create-home
  "Creates `dir` and its parents, reserves an empty log.

  A filesystem failure throws ::invalid-home with `message` and `:path`, and
  keeps the original cause.

  Args:
      dir: path to create.
      stem: names the .log and .transit files.
      message: used for errors

  Returns:
      Directory created, log path and record path."
  [dir stem message]
  (try
    (create-home* dir stem)
    (catch :default cause
      (invalid-home message
                    {:path dir :cause (errors/message-of cause)}
                    cause))))

(defn- checked-path
  [root file]
  (let [resolved (fs/realpathSync file)]
    (when-not (files/contained? root resolved)
      (throw (ex-info "renderer artifact path escapes its managed directory"
                      {:type ::unsafe-path :path file})))
    resolved))

(defn managed-root
  "Returns the managed path under an existing frontend checkout.

  Checks its nearest existing ancestor before creating or removing paths,
  so a managed-root or ancestor symlink cannot escape the frontend root."
  [root]
  (let [frontend (fs/realpathSync root)
        managed  (path/resolve root "target" "performance" "render-wasm")]
    (loop [existing managed]
      (if (fs/existsSync existing)
        (checked-path frontend existing)
        (recur (path/dirname existing))))
    managed))

(defn inside-builds?
  "Checks the whole builds tree, resolving symlink ancestors of both paths."
  [frontend-root output-path]
  (files/contained? (files/get-real-path (path/join (managed-root frontend-root) "builds"))
                    (files/get-real-path output-path)))

(defn- build-reference
  [root id manifest]
  (let [dir (path/join (managed-root root) "builds" id)]
    {:id id
     :dir dir
     :manifest-path (path/join dir "build.transit")
     :log-path (path/join dir "build.log")
     :cases-path (path/join dir "cases.js")
     :browser-dir (path/join dir "browser")
     :renderer-dir (path/join dir "renderer")
     :index-path (path/join dir "index.html")
     :manifest manifest}))

(defn create-build
  "Allocates a UUID build and saves its :building build.transit and empty log.

  - root: the frontend checkout.
  - selection: {:default-features? boolean :features vector}
  - provenance: {:git {:sha string-or-nil :dirty boolean-or-nil}}.

  Returns a build reference.
  "
  [root selection provenance]
  (let [id       (str (random-uuid))
        now      (time/now)
        manifest {:type :renderer-build
                  :id id
                  :status :building
                  :created-at now
                  :updated-at now
                  :functional {:mode :release
                               :default-features? (:default-features? selection)
                               :features (:features selection)
                               :cljs-profile-marks false}
                  :provenance provenance}
        build    (build-reference root id manifest)]
    (fs/mkdirSync (path/dirname (:dir build)) #js {:recursive true})
    (checked-path (fs/realpathSync (managed-root root)) (path/dirname (:dir build)))
    (fs/mkdirSync (:dir build))
    (fs/mkdirSync (:browser-dir build))
    (fs/mkdirSync (:renderer-dir build))
    (fs/writeFileSync (:log-path build) "" "utf8")
    (files/atomic-write (:manifest-path build) (codec/encode-str manifest))
    build))

(defn write-manifest
  "Atomically replaces a manifest and returns the updated build reference.

  Only :building builds can change. An unchanged terminal manifest is a
  no-op; :ready and :failed builds cannot otherwise change.
  Read the saved status so an old build reference cannot reopen a build."
  [build manifest]
  (let [current (transit/decode-str (fs/readFileSync (:manifest-path build) "utf8"))]
    (when-not (and (= (:id build) (:id current) (:id manifest))
                   (sm/validate schema:build current)
                   (sm/validate schema:build manifest))
      (throw (ex-info "invalid schema:build"
                      {:type ::invalid-manifest :id (:id build)})))
    (if (contains? #{:ready :failed} (:status current))
      (if (= current manifest)
        (assoc build :manifest current)
        (throw (ex-info "renderer build is already terminal"
                        {:type ::terminal-build
                         :id (:id build)
                         :status (:status current)})))
      (let [manifest (assoc manifest :updated-at (time/now))]
        (files/atomic-write (:manifest-path build) (codec/encode-str manifest))
        (assoc build :manifest manifest)))))

(defn- require-file
  [root file]
  (let [resolved (checked-path root file)]
    (when-not (.isFile ^js (fs/statSync resolved))
      (throw (ex-info "renderer artifact is not a file"
                      {:type ::missing-artifact :path file})))
    resolved))

(defn check-files
  "Checks required files, font digests and directory containment; returns build.

  build is a reference from create-build or load-build. This check neither
  reads nor changes manifest status. The build helper must also check catalog
  and browser identities before writing its terminal :ready manifest."
  [build]
  ;; Build directories use <frontend>/target/performance/render-wasm/builds/<id>.
  (let [root       (path/resolve (:dir build) ".." ".." ".." ".." "..")
        managed    (fs/realpathSync (managed-root root))
        dir        (checked-path managed (:dir build))
        provenance (get-in build [:manifest :provenance])]
    (require-file dir (:cases-path build))
    (require-file dir (path/join (:browser-dir build) "browser.js"))
    (require-file dir (path/join (:renderer-dir build) "render-wasm.js"))
    (require-file dir (path/join (:renderer-dir build) "render-wasm.wasm"))
    (require-file dir (path/join (:renderer-dir build) "shared.js"))
    (require-file dir (:index-path build))
    (doseq [file (font-files/get-output-paths dir provenance)]
      (let [resolved (require-file dir file)]
        (when-some [expected (get (:font-digests provenance) (path/basename file))]
          (font-files/check-digest resolved expected))))
    build))

(defn load-build
  "Loads a ready schema:build and checks every required artifact.

  IDs cannot contain path segments. The build, manifest and artifact paths
  must remain inside the managed root and the selected build after resolving
  symlinks. Building, failed, incomplete and unsupported builds are rejected."
  [root id]
  (check-id id)
  (let [managed  (fs/realpathSync (managed-root root))
        build    (build-reference root id nil)
        dir      (checked-path managed (:dir build))
        file     (require-file dir (:manifest-path build))
        manifest (transit/decode-str (fs/readFileSync file "utf8"))]
    (when-not (and (sm/validate schema:build manifest)
                   (= id (:id manifest)))
      (throw (ex-info "invalid schema:build"
                      {:type ::unsupported-manifest :id id})))
    (when-not (= :ready (:status manifest))
      (throw (ex-info "renderer build is not ready"
                      {:type ::not-ready :id id :status (:status manifest)})))
    (check-files (assoc build :manifest manifest))))

(def ^:private build-outputs
  ["build.transit" "build.log" "cases.js" "index.html"
   "browser/browser.js" "renderer/render-wasm.js" "renderer/render-wasm.wasm"
   "renderer/render-wasm.wasm.map" "renderer/shared.js" "renderer/cargo-build.json"
   "renderer/worker/render.js"])

(defn- directory?
  [file]
  (and (fs/existsSync file) (.isDirectory (fs/statSync file))))

(defn- unlink-if-present
  [file]
  (when-not (directory? file)
    (try
      (fs/unlinkSync file)
      (catch :default error
        (when-not (contains? #{"ENOENT" "ENOTDIR"} (.-code error))
          (throw error))))))

(defn- get-owned-font-paths
  [dir]
  (let [fonts (path/join dir "fonts")
        saved (path/join dir "build.transit")
        stat  #(fs/lstatSync % #js {:throwIfNoEntry false})]
    (when (and (some-> ^js (stat fonts) .isDirectory)
               (some-> ^js (stat saved) .isFile))
      (let [encoded  (fs/readFileSync saved "utf8")
            manifest (try (transit/decode-str encoded) (catch :default _ nil))]
        (when (and (= (:id manifest) (path/basename dir))
                   (sm/validate schema:build manifest))
          (font-files/get-output-paths dir (:provenance manifest)))))))

(defn- clean-build
  [dir]
  (when (directory? dir)
    (doseq [file (get-owned-font-paths dir)]
      (unlink-if-present file))
    (doseq [file build-outputs]
      (unlink-if-present (path/join dir file)))))

(defn- purge-builds
  [root]
  (when (directory? root)
    (doseq [id (array-seq (fs/readdirSync root))]
      (clean-build (path/join root id)))))

(defn- purge-runs
  [root]
  (loop [pending [root]
         visited #{}]
    (when-let [dir (peek pending)]
      (let [pending (pop pending)
            real    (when (directory? dir) (fs/realpathSync dir))]
        (if (or (nil? real) (contains? visited real))
          (recur pending visited)
          (do
            (unlink-if-present (path/join dir "run.log"))
            (let [names (array-seq (fs/readdirSync dir))]
              (doseq [file names
                      :when (str/ends-with? (str/lower-case file) ".png")]
                (unlink-if-present (path/join dir file)))
              (unlink-if-present (path/join dir "run.transit"))
              (recur (into pending (map #(path/join dir %) names))
                     (conj visited real)))))))))

(defn- purge-feature-comparisons
  "Unlinks feature-comparison records and logs, configuration run evidence and
  edge reports from the output directory.

  Keeps directories, builds and unrelated files."
  [root]
  (loop [pending [root]
         visited #{}]
    (when-let [dir (peek pending)]
      (let [pending (pop pending)
            real    (when (directory? dir) (fs/realpathSync dir))]
        (if (or (nil? real) (contains? visited real))
          (recur pending visited)
          (let [parent (path/basename (path/dirname dir))
                base   (path/basename dir)
                names  (array-seq (fs/readdirSync dir))]
            (when (or (= "feature-comparisons" parent) (contains? #{"chromium" "firefox"} base))
              (unlink-if-present (path/join dir "feature-comparison.log"))
              (unlink-if-present (path/join dir "feature-comparison.transit")))
            (when (= "configs" parent)
              (unlink-if-present (path/join dir "run.log"))
              (unlink-if-present (path/join dir "run.transit")))
            (when (= "comparisons" base)
              (doseq [file names
                      :when (str/ends-with? (str/lower-case file) ".transit")]
                (unlink-if-present (path/join dir file))))
            (doseq [file names
                    :when (str/ends-with? (str/lower-case file) ".png")]
              (unlink-if-present (path/join dir file)))
            (recur (into pending (map #(path/join dir %) names))
                   (conj visited real))))))))

(defn purge
  "Unlinks known outputs from :builds, :runs, :comparisons or all of them (:all).

  The caller must be idle: no build, server, run or comparison may still own
  these paths. Follows directory symlinks; keeps directories and unrelated
  files."
  [root category]
  (let [managed (managed-root root)]
    (case category
      :builds (purge-builds (path/join managed "builds"))
      :runs (purge-runs (path/join managed "runs"))
      :comparisons (purge-feature-comparisons
                    (path/join managed "feature-comparisons"))
      :all (do
             (purge-builds (path/join managed "builds"))
             (purge-runs (path/join managed "runs"))
             (purge-feature-comparisons
              (path/join managed "feature-comparisons")))
      (throw (ex-info "invalid renderer artifact category"
                      {:type ::invalid-category :category category})))))

(defn remove-builds
  "Unlinks known outputs of selected build IDs. The caller must be idle."
  [root ids]
  (let [ids     (mapv check-id ids)
        managed (managed-root root)
        builds  (path/join managed "builds")]
    (doseq [id ids]
      (clean-build (path/join builds id)))))
