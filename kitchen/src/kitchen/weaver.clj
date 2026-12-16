;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.weaver
  "Builds the woven tree in memory: core's files plus every installed
  experiment that passes its checks, core's files rewritten for their
  overrides and, when an experiment contributes data, for Kitchen's open
  sets, the generated Kitchen namespaces and the merged translations.

  An experiment that fails a check is left out and reported; the
  others are woven as if it were not in the registry."
  (:require
   [clj-yaml.core :as yaml]
   [clojure.data.json :as json]
   [clojure.string :as str]
   [kitchen.codegen :as codegen]
   [kitchen.conformance :as conformance]
   [kitchen.fragment :as fragment]
   [kitchen.manifest :as manifest]
   [kitchen.modules :as modules]
   [kitchen.open-sets :as open-sets]
   [kitchen.override :as override]
   [kitchen.po :as po]
   [kitchen.runner :as runner]
   [kitchen.rust :as rust]
   [kitchen.sql :as sql])
  (:import
   java.io.PushbackReader
   java.io.StringReader))

(def core-paths
  "Folders of the core repository that go into the woven tree."
  ["frontend" "common" "backend" "exporter" "render-wasm"])

(def ^:private manifest-path
  "experiment.yaml")

(defn- to-text
  [^bytes data]
  (String. data "UTF-8"))

(defn- to-bytes
  [^String text]
  (.getBytes text "UTF-8"))

(defn- get-static-dir
  "Returns the folder of the experiment's static files: copied as they
  are, and served under `images/exp/<id>/`."
  [id]
  (str "frontend/resources/images/exp/" id "/"))

(defn- get-source-prefixes
  "Returns the folders, one per source and test root, that may hold the
  experiment's namespaces, and the folder of its static files."
  [id]
  (conj (mapv #(str % "/" (manifest/get-source-dir id))
              (concat manifest/source-roots manifest/test-roots))
        (rust/get-module-dir id)
        (get-static-dir id)))

(defn- in-module?
  [path]
  (some #(str/starts-with? path (str % "/")) core-paths))

(defn- translation?
  [path]
  (some? (re-matches #"frontend/translations/[A-Za-z_-]+\.po" path)))

(defn- get-file-problems
  [id files core-files]
  (let [prefixes (get-source-prefixes id)]
    (reduce-kv (fn [problems path _]
                 (cond
                   (not (in-module? path))
                   problems

                   (some #(str/starts-with? path %) prefixes)
                   problems

                   (translation? path)
                   (if (contains? core-files path)
                     problems
                     (conj problems (str path " has no core catalog to join")))

                   :else
                   (conj problems (str path " is outside " (str/join ", " prefixes)))))
               []
               files)))

(defn- get-translation-problems
  [id files]
  (let [prefix (manifest/get-translation-prefix id)]
    (for [[path data] files
          :when (translation? path)
          key   (po/get-keys (to-text data))
          :when (not (str/starts-with? key prefix))]
      (str path ": key " (pr-str key) " must start with " prefix))))

(def ^:private contribution-pattern
  "A top level `(def contribution`, with metadata or not. The weaver
  reads sources as text: entry namespaces hold reader forms, as `#js`
  and `::alias/key`, that it can't read without loading them."
  #"(?m)^\(def\s+(?:\^\S+\s+)*contribution\b")

(defn- defines-contribution?
  [text]
  (some? (re-find contribution-pattern text)))

(defn- get-entry-problems
  "Each entry namespace must exist and define `contribution`, which
  the generated registry of its module lists."
  [{:keys [entries]} files]
  (for [[area ns-name] entries
        :let [path (->> (manifest/get-namespace-paths ns-name)
                        (map #(str "frontend/src/" %))
                        (filter #(contains? files %))
                        (first))
              problem (cond
                        (nil? path)
                        "has no source file"

                        (not (defines-contribution? (to-text (get files path))))
                        "doesn't define contribution (an empty map when it adds nothing)")]
        :when problem]
    (str "the " (name area) " entry namespace " ns-name " " problem)))

(def ^:private command-pattern
  "A command a namespace defines, `(sv/defmethod ::name`."
  #"\(sv/defmethod\s+::([^\s)]+)")

(defn- get-backend-entry-problems
  "Each backend entry namespace must exist in the experiment's backend
  sources, and the name of each command it defines must start with the
  experiment's id."
  [id {:keys [backend-entries]} files]
  (let [prefix (str id "-")]
    (mapcat (fn [ns-name]
              (let [path (str "backend/src/" (last (manifest/get-namespace-paths ns-name)))
                    text (some-> (get files path) to-text)]
                (if (nil? text)
                  [(str "the backend entry namespace " ns-name " has no " path)]
                  (for [[_ command] (re-seq command-pattern text)
                        :when (not (str/starts-with? command prefix))]
                    (str "command " command " in " ns-name " must start with " prefix)))))
            backend-entries)))

;; ---- The plugin API

(defn- get-plugin-problems
  "The plugin entry namespace must exist in the experiment's frontend
  sources and define `contribution`; the types fragment must exist."
  [{:keys [plugin-entry plugin-types]} files]
  (let [path (when plugin-entry
               (->> (manifest/get-namespace-paths plugin-entry)
                    (map #(str "frontend/src/" %))
                    (filter #(contains? files %))
                    (first)))]
    (cond-> []
      (and (some? plugin-entry) (nil? path))
      (conj (str "the plugin entry namespace " plugin-entry " has no source file in frontend/src"))

      (and (some? path) (not (defines-contribution? (to-text (get files path)))))
      (conj (str "the plugin entry namespace " plugin-entry " doesn't define contribution"))

      (and (some? plugin-types) (not (contains? files plugin-types)))
      (conj (str "plugin.types: " plugin-types " is missing")))))

(defn- get-plugins
  "Returns the files Kitchen extends in the plugin API, rewritten over
  `files`, or nothing when no experiment in `included` has a plugin
  entry."
  [files included]
  (if (some (comp :plugin-entry :manifest) included)
    (into {}
          (map (fn [[path text]] [path (to-bytes text)]))
          (open-sets/open-plugins (into {}
                                        (map (fn [path] [path (to-text (get files path))]))
                                        (keys open-sets/plugin-files))))
    {}))

(defn- get-plugin-types
  "Returns `experiments.d.ts` with the types fragments of `included`, or
  nothing when none has one."
  [included]
  (let [fragments (keep (fn [{:keys [id files manifest]}]
                          (when-let [path (:plugin-types manifest)]
                            [id (to-text (get files path))]))
                        included)]
    (if (seq fragments)
      {codegen/plugin-types-path (to-bytes (codegen/generate-plugin-types fragments))}
      {})))

;; ---- MCP tools

(def mcp-tools-path
  "The folder of the woven tree that holds the experiments' MCP tools,
  for the MCP server's `PENPOT_MCP_EXTRA_TOOLS_DIR`."
  "mcp/extra-tools")

(defn- get-mcp-tools
  "Returns the `[path name]` of the experiment's MCP tools: the `.yaml`
  files directly in its `mcp.tools` folder, in path order, with the
  `name` each gives, nil when it can't be read."
  [{:keys [mcp-tools]} files]
  (when mcp-tools
    (let [folder (str (str/replace mcp-tools #"/$" "") "/")]
      (->> (keys files)
           (filter #(and (str/starts-with? % folder)
                         (not (str/includes? (subs % (count folder)) "/"))
                         (str/ends-with? % ".yaml")))
           (sort)
           (mapv (fn [path]
                   [path (try
                           (let [name (:name (yaml/parse-string (to-text (get files path))))]
                             (when (string? name) name))
                           (catch Exception _ nil))]))))))

(defn- get-mcp-problems
  "Each MCP tool must give a name that starts with the experiment's id,
  once."
  [id {:keys [mcp-tools] :as manifest} files]
  (when mcp-tools
    (let [tools  (get-mcp-tools manifest files)
          prefix (str id "-")]
      (if (empty? tools)
        [(str "mcp.tools: " mcp-tools " holds no .yaml file")]
        (concat
         (for [[path name] tools
               :when (not (and name (str/starts-with? name prefix)))]
           (str path " must give a name that starts with " prefix))
         (for [[name n] (frequencies (keep second tools))
               :when (> n 1)]
           (str "the MCP tool " name " is defined twice")))))))

(defn- get-mcp-files
  "Returns the MCP tools of `included`, each at `<mcp-tools-path>/<name>.yaml`."
  [included]
  (into {}
        (for [{:keys [manifest files]} included
              [path name] (get-mcp-tools manifest files)]
          [(str mcp-tools-path "/" name ".yaml") (get files path)])))

;; ---- MCP documentation

(def mcp-docs-path
  "The folder of the woven tree that holds the experiments' MCP
  instructions and API types, for the MCP server's
  `PENPOT_MCP_EXTRA_DOCS_DIR`."
  "mcp/extra-docs")

(defn- get-mcp-docs-problems
  "The instructions must be a Markdown file of the experiment, and the
  API types a YAML map of type names to `{:overview :members}`, as the
  server's `api_types.yml`."
  [{:keys [mcp-instructions mcp-api-types]} files]
  (concat
   (when mcp-instructions
     (cond
       (not (str/ends-with? mcp-instructions ".md"))
       [(str "mcp.instructions: " mcp-instructions " must be a .md file")]

       (not (contains? files mcp-instructions))
       [(str "mcp.instructions: " mcp-instructions " is missing")]))
   (when mcp-api-types
     (cond
       (not (str/ends-with? mcp-api-types ".yml"))
       [(str "mcp.api-types: " mcp-api-types " must be a .yml file")]

       (not (contains? files mcp-api-types))
       [(str "mcp.api-types: " mcp-api-types " is missing")]

       :else
       (let [data (try
                    (yaml/parse-string (to-text (get files mcp-api-types)))
                    (catch Exception _ ::invalid))]
         (when-not (and (map? data)
                        (every? (fn [[_ value]] (and (map? value) (string? (:overview value)))) data))
           [(str "mcp.api-types: " mcp-api-types " must map type names to an overview and members")]))))))

(defn- get-mcp-docs-files
  "Returns the MCP instructions and API types of `included`, each at
  `<mcp-docs-path>/<id>.md` or `.yml`."
  [included]
  (into {}
        (for [{:keys [id files] {:keys [mcp-instructions mcp-api-types]} :manifest} included
              [path extension] [[mcp-instructions ".md"] [mcp-api-types ".yml"]]
              :when (some? path)]
          [(str mcp-docs-path "/" id extension) (get files path)])))

;; ---- npm packages

(def npm-path
  "The `package.json` of the experiments' npm packages, at the root of
  the woven tree. The developer tool and the build install it there, in
  `node_modules`: every resolver walks up to it after core's
  `frontend/node_modules`. Its `kitchen.bundles` lists the scripts they
  bundle from those packages, each with its `entry` and `outfile`,
  relative to the woven tree (see `kitchen/scripts/npm.mjs`)."
  "package.json")

(defn- get-core-packages
  "Returns the names of the packages core's frontend depends on."
  [core-files]
  (let [data (some-> (get core-files "frontend/package.json") (to-text) (json/read-str))]
    (into #{} (mapcat keys) [(get data "dependencies") (get data "devDependencies")])))

(defn- get-npm-problems
  "An experiment can't bring a package core has: core's would win."
  [{:keys [npm]} core-files]
  (let [core (get-core-packages core-files)]
    (for [[package _] npm
          :when (contains? core package)]
      (str "frontend.npm: " package " is one of core's packages"))))

(defn- leave-out-npm-conflicts
  "Leaves out an experiment that needs another version of a package an
  experiment before it in the build needs."
  [checked]
  (first
   (reduce (fn [[result versions] {:keys [problems manifest] :as experiment}]
             (let [conflicts (for [[package version] (:npm manifest)
                                   :let [taken (get versions package)]
                                   :when (and taken (not= version (:version taken)))]
                               (str "frontend.npm: it needs " package " " version
                                    ", but " (:id taken) " needs " (:version taken)))]
               (cond
                 (seq problems)  [(conj result experiment) versions]
                 (seq conflicts) [(conj result (assoc experiment :problems (vec conflicts))) versions]
                 :else           [(conj result experiment)
                                  (into versions (map (fn [[package version]]
                                                        [package {:id (:id experiment) :version version}]))
                                        (:npm manifest))])))
           [[] {}]
           checked)))

(defn- get-npm-files
  "Returns the root `package.json` with the npm packages of `included`,
  or nothing when none needs one."
  [included]
  (let [packages (into (sorted-map) (mapcat (comp :npm :manifest)) included)
        bundles  (vec (for [{{:keys [id bundles]} :manifest} included
                            {:keys [name entry]}             bundles]
                        (array-map "entry"   entry
                                   "outfile" (str "frontend/resources/public/" (manifest/get-bundle-path id name)))))]
    (when (seq packages)
      {npm-path (to-bytes (str (json/write-str (array-map "name" "penpot-kitchen-experiments"
                                                          "private" true
                                                          "description" "The npm packages of the woven experiments. Generated by the weaver."
                                                          "dependencies" packages
                                                          "kitchen" {"bundles" bundles})
                                               :escape-slash false)
                               "\n"))})))

;; ---- Icons

(def icon-path
  "Core's icon namespace: its `^:icon-id` defs make the list of icons
  `icon*` accepts."
  "frontend/src/app/main/ui/ds/foundations/assets/icon.cljs")

(def ^:private icon-list-pattern
  #"(?m)^\(def icon-list\b")

(defn- get-icons
  "Returns the `[path icon-id]` of the experiment's icons: the `.svg`
  files directly in the `icons` folder of its static files, each named
  `exp-<id>-<file name>`."
  [id files]
  (let [folder (str (get-static-dir id) "icons/")]
    (->> (keys files)
         (keep (fn [path]
                 (when-let [[_ file-name] (and (str/starts-with? path folder)
                                               (re-matches #"([^/]+)\.svg" (subs path (count folder))))]
                   [path (str "exp-" id "-" file-name)])))
         (sort))))

(defn- get-icon-problems
  [id files core-files]
  (let [icons (get-icons id files)]
    (concat
     (for [[path icon-id] icons
           :when (not (manifest/valid-id? icon-id))]
       (str path ": an icon's file name must be lowercase words separated by hyphens"))
     (when (and (seq icons)
                (not (some->> (get core-files icon-path) to-text (re-find icon-list-pattern))))
       [(str "core's " icon-path " has no icon-list for the experiment's icons to join")]))))

(defn- get-icon-files
  "Returns the icons of `included` in core's icon folder, and the woven
  icon namespace with an `^:icon-id` def for each, before `icon-list`."
  [woven included]
  (let [icons (for [{:keys [id files]} included
                    [path icon-id]     (get-icons id files)]
                [path icon-id (get files path)])]
    (when (seq icons)
      (let [text  (to-text (get woven icon-path))
            index (.start (doto (re-matcher icon-list-pattern text) (.find)))
            defs  (apply str (for [[_ icon-id _] icons]
                               (str "(def ^:icon-id " icon-id " " (pr-str icon-id) ")\n")))]
        (into {icon-path (to-bytes (str (subs text 0 index)
                                        ";; Icons of the woven experiments\n" defs "\n"
                                        (subs text index)))}
              (for [[_ icon-id data] icons]
                [(str "frontend/resources/images/icons/" icon-id ".svg") data]))))))

;; ---- Lazy modules

(defn- get-module-problems
  [id {:keys [modules]} files core-files]
  (when (seq modules)
    (modules/get-problems id modules
                          (some-> (get core-files modules/shadow-path) to-text modules/get-core-modules)
                          #(some? (manifest/find-namespace-path files %)))))

(defn- get-modules-files
  "Returns the woven `shadow-cljs.edn`, with the lazy modules of
  `included`, or nothing when none brings one."
  [core-files included]
  (let [experiments (for [{{:keys [id modules]} :manifest} included
                          :when (seq modules)]
                      [id modules])]
    (when (seq experiments)
      {modules/shadow-path (to-bytes (modules/add-modules (to-text (get core-files modules/shadow-path))
                                                          experiments))})))

;; ---- Migrations

(defn- get-migration-files
  "Returns the `[path file-name]` of the SQL files directly in the
  experiment's migrations folder, sorted by name."
  [{:keys [migrations]} files]
  (let [folder (str (str/replace migrations #"/$" "") "/")]
    (->> (keys files)
         (keep (fn [path]
                 (when (str/starts-with? path folder)
                   (let [file-name (subs path (count folder))]
                     (when (and (not (str/includes? file-name "/"))
                                (str/ends-with? file-name ".sql"))
                       [path file-name])))))
         (sort-by second))))

(defn- get-migration-problems
  [id {:keys [migrations] :as manifest} files]
  (when migrations
    (let [steps (get-migration-files manifest files)]
      (if (empty? steps)
        [(str "backend.migrations: " migrations " holds no .sql file")]
        (sql/get-problems id (mapv (fn [[path file-name]] [file-name (to-text (get files path))]) steps))))))

(defn- get-migrations
  "Returns the migrations of the `included` experiments that have them,
  as `{:id :steps}`, each step `{:name :resource}` with the classpath
  resource of its file."
  [included]
  (into []
        (keep (fn [{:keys [id manifest files]}]
                (when (:migrations manifest)
                  {:id id
                   :steps (mapv (fn [[path file-name]]
                                  {:name     (sql/get-step-name file-name)
                                   :resource (subs path (count "backend/src/"))})
                                (get-migration-files manifest files))})))
        included))

;; ---- Data namespaces

(def ^:private data-allowed-requires
  "Namespaces a data namespace may require, besides the experiment's
  own: core namespaces that hold open sets load it, so it can't
  require anything that loads them back."
  #{"app.common.data" "app.common.data.macros" "app.common.exceptions"
    "app.common.math" "app.common.schema" "app.common.schema.generators"
    "app.common.uuid" "clojure.set" "clojure.string" "cuerdas.core"})

(defn- read-ns-form
  [text feature]
  (let [reader (PushbackReader. (StringReader. text))]
    (binding [*read-eval* false]
      (read {:read-cond :allow :features #{feature} :eof nil} reader))))

(defn- get-required-namespaces
  "Returns the namespaces the `ns` form of `text` requires, for both
  the JVM and JS."
  [text]
  (into #{}
        (comp (mapcat #(rest (read-ns-form text %)))
              (filter #(and (seq? %) (= :require (first %))))
              (mapcat rest)
              (keep (fn [entry]
                      (let [name (if (sequential? entry) (first entry) entry)]
                        (when (symbol? name) (str name))))))
        [:clj :cljs]))

(defn- get-data-problems
  "Checks the data namespace and the experiment namespaces it loads:
  they must be `.cljc` files under the experiment's common folder that
  require only allowed namespaces."
  [id {:keys [data]} files]
  (when data
    (let [prefix (manifest/get-namespace-prefix id)]
      (loop [pending  [data]
             seen     #{}
             problems []]
        (if-let [ns-name (first pending)]
          (if (contains? seen ns-name)
            (recur (rest pending) seen problems)
            (let [path (str "common/src/" (second (manifest/get-namespace-paths ns-name)))
                  text (some-> (get files path) to-text)]
              (if (nil? text)
                (recur (rest pending)
                       (conj seen ns-name)
                       (conj problems (str "data namespace " ns-name " has no " path)))
                (let [required (try
                                 (get-required-namespaces text)
                                 (catch Exception cause
                                   (ex-message cause)))]
                  (if (string? required)
                    (recur (rest pending)
                           (conj seen ns-name)
                           (conj problems (str "data namespace " ns-name " can't be read: " required)))
                    (let [own (filter #(str/starts-with? % prefix) required)
                          bad (remove #(or (contains? data-allowed-requires %)
                                           (str/starts-with? % prefix))
                                      required)]
                      (recur (concat (rest pending) own)
                             (conj seen ns-name)
                             (into problems
                                   (map #(str "data namespace " ns-name " can't require " %))
                                   (sort bad)))))))))
          problems)))))

(defn- get-data-contribution-problems
  "The data namespace must define `contribution`, which the generated
  data registry lists."
  [{:keys [data]} files]
  (let [text (when data
               (some-> (get files (str "common/src/" (second (manifest/get-namespace-paths data))))
                       (to-text)))]
    (when (and (some? text) (not (defines-contribution? text)))
      [(str "data namespace " data " doesn't define contribution")])))

;; ---- Overrides

(defn- get-target-path
  [core-files target]
  (let [{ns-name :ns} (manifest/parse-qualified-name target)]
    (manifest/find-namespace-path core-files ns-name)))

(defn- get-rust-override-problem
  [rust-hashes hashes {:keys [target hash]}]
  (let [{found :hash problem :problem} (get rust-hashes target)]
    (cond
      (some? problem)
      (str "override target " target ": " problem)

      (and (= hashes :strict) (not= hash found))
      (str "override target " target " changed in core; its hash is now " found))))

(defn- get-override-problem
  [files core-files hashes {:keys [target with hash]}]
  (let [path      (get-target-path core-files target)
        core-text (some-> path core-files to-text)
        found     (some-> core-text (override/inspect (:name (manifest/parse-qualified-name target))))
        with-ns   (:ns (manifest/parse-qualified-name with))]
    (cond
      (nil? core-text)
      (str "override target " target ": core has no namespace " (:ns (manifest/parse-qualified-name target)))

      (nil? found)
      (str "override target " target " is not defined in core")

      (nil? (:kind found))
      (str "override target " target " is not a defn, defn- or mf/defc")

      (and (= :component (:kind found)) (not (str/ends-with? path ".cljs")))
      (str "override target " target ": only components in .cljs files can be overridden")

      (and (= hashes :strict) (not= hash (:hash found)))
      (str "override target " target " changed in core; its hash is now " (:hash found))

      (and (nil? (manifest/find-namespace-path files with-ns))
           (not (fragment/defines? (fragment/get-fragments files) with-ns
                  (:name (manifest/parse-qualified-name with)))))
      (str "override of " target ": namespace " with-ns " has no source file"))))

(defn- rust-override?
  [{:keys [target]}]
  (some? (rust/parse-target target)))

;; ---- Sensitive namespaces

(def sensitive-namespaces
  "Namespaces of core an experiment can't override, with those under
  them: authentication, permissions, sessions and tokens, upload
  validation, HTTP handling and headers, the database layer, the RPC
  layer's own checks, and config. Kitchen's own extensions of `app.rpc`
  are woven by the weaver and aren't overrides."
  #{;; Backend
    "app.auth" "app.config" "app.db" "app.http" "app.media" "app.rpc"
    "app.rpc.climit" "app.rpc.commands.access-token" "app.rpc.commands.auth"
    "app.rpc.commands.ldap" "app.rpc.commands.verify-token" "app.rpc.helpers"
    "app.rpc.permissions" "app.rpc.quotes" "app.rpc.rlimit" "app.setup"
    "app.storage" "app.tokens" "app.util.services"
    ;; Frontend
    "app.main.data.auth" "app.main.repo" "app.util.http"})

(defn- sensitive?
  [ns-name]
  (some (fn [sensitive]
          (or (= ns-name sensitive)
              ;; `app.rpc` holds the commands, which experiments override
              (and (not= sensitive "app.rpc")
                   (str/starts-with? ns-name (str sensitive ".")))))
        sensitive-namespaces))

(defn- get-sensitive-problems
  [{:keys [overrides]}]
  (for [{:keys [target] :as override} overrides
        :when (not (rust-override? override))
        :let [ns-name (:ns (manifest/parse-qualified-name target))]
        :when (sensitive? ns-name)]
    (str "override target " target " is in " ns-name ", which experiments can't override: "
         "it handles authentication, permissions, validation, HTTP or config")))

;; ---- Fragments

(defn- get-fragment-problems
  [files core-files]
  (mapcat (fn [[path text]]
            (let [core (some-> (get core-files path) to-text)]
              (cond
                (nil? core)
                [(str fragment/prefix path ": core has no " path)]

                (fragment/rust? path)
                []

                (sensitive? (fragment/get-name core))
                [(str fragment/prefix path " adds to " (fragment/get-name core)
                      ", which experiments can't change: "
                      "it handles authentication, permissions, validation, HTTP or config")]

                :else
                (fragment/get-problems path core text))))
          (fragment/get-fragments files)))

(defn- get-fragmented
  "Returns the woven files the fragments of the `included` experiments
  add to, in registry order."
  [woven included]
  (reduce (fn [result {:keys [id files]}]
            (reduce (fn [result [path text]]
                      (let [core (to-text (or (get result path) (get woven path)))]
                        (assoc result path (to-bytes (fragment/apply-fragment path core text id)))))
                    result
                    (fragment/get-fragments files)))
          {}
          included))

;; ---- Core prerequisites

(defn- get-prerequisite-problems
  "Each core prerequisite's check must pass on core's sources: the var
  it names must be defined and, with `holds`, its definition must hold
  that string."
  [{:keys [core-prerequisites]} core-files]
  (for [{:keys [name version defined holds]} core-prerequisites
        :let [{ns-name :ns var-name :name} (manifest/parse-qualified-name defined)
              source (some-> (manifest/find-namespace-path core-files ns-name)
                             (core-files)
                             (to-text)
                             (override/get-source var-name))]
        :when (or (nil? source)
                  (and (some? holds) (not (str/includes? source (pr-str holds)))))]
    (str "it needs " name " from core " version ", which this core lacks: "
         (if (nil? source)
           (str defined " is not defined")
           (str defined " doesn't hold " (pr-str holds))))))

(defn- get-override-problems
  [{:keys [overrides]} files core-files hashes rust-hashes]
  (keep (fn [override]
          (if (rust-override? override)
            (get-rust-override-problem rust-hashes hashes override)
            (get-override-problem files core-files hashes override)))
        overrides))

(defn- get-stale-hash-warnings
  [{:keys [overrides]} core-files rust-hashes]
  (for [{:keys [target hash] :as override} overrides
        :let [found (if (rust-override? override)
                      (get-in rust-hashes [target :hash])
                      (some-> (get-target-path core-files target)
                              (core-files)
                              (to-text)
                              (override/inspect (:name (manifest/parse-qualified-name target)))
                              (:hash)))]
        :when (not= hash found)]
    (str "override target " target " changed in core; its hash is now " found)))

(defn- has-rust?
  "Whether the experiment brings Rust: its own module or overrides of
  the renderer."
  [{:keys [id files manifest]}]
  (or (some rust-override? (:overrides manifest))
      (some #(str/starts-with? % (rust/get-module-dir id)) (keys files))))

(defn- has-module?
  "Whether the experiment has a Rust module of its own: files in it, or
  versions there. One whose versions all live in fragments has none."
  [{:keys [id files manifest]}]
  (or (some #(str/starts-with? % (rust/get-module-dir id)) (keys files))
      (some #(and (rust-override? %) (str/starts-with? (:with %) (rust/get-version-prefix id)))
            (:overrides manifest))))

(defn- get-feed-problems
  "A feed's function must be in the experiment's common code, which the
  frontend and the exporter both load, and sends to the experiment's
  Rust, which must exist."
  [{:keys [id files manifest]}]
  (let [feeds (:feeds manifest)]
    (cond-> (vec (for [{:keys [attr with]} feeds
                       :let [ns-name (:ns (manifest/parse-qualified-name with))]
                       :when (not-any? #(contains? files (str "common/src/" %))
                                       (take 2 (manifest/get-namespace-paths ns-name)))]
                   (str "feed of " attr ": namespace " ns-name " has no .cljs or .cljc file in common/src")))
      (and (seq feeds) (not (contains? files (rust/get-module-path id))))
      (conj (str "feeds send to the experiment's Rust, but " (rust/get-module-path id) " is missing")))))

(defn- get-rust-problems
  [{:keys [id files] :as experiment}]
  (when (has-rust? experiment)
    (cond-> (vec (rust/get-export-problems id (into {}
                                                    (keep (fn [[path data]]
                                                            (when (str/starts-with? path rust/src-root)
                                                              [path (to-text data)])))
                                                    files)))
      (and (has-module? experiment) (not (contains? files (rust/get-module-path id))))
      (conj (str (rust/get-module-path id) " is missing: it declares the experiment's Rust module")))))

(defn- parse-manifest
  [files]
  (when-let [data (get files manifest-path)]
    (try
      (manifest/parse (to-text data))
      (catch Exception cause
        {::error (ex-message cause)}))))

(defn get-manifests
  "Returns the manifests of `experiments` (`{:id :files}` maps) that
  can be read, in their order, without checking them against core."
  [experiments]
  (into []
        (keep (fn [{:keys [files]}]
                (let [parsed (parse-manifest files)]
                  (when (and (some? parsed) (not (::error parsed)))
                    parsed))))
        experiments))

(defn- check-experiment
  "Adds `:manifest`, `:problems` and `:warnings` to the experiment; any
  problem keeps it out of the build."
  [{:keys [id files problems] :as experiment} core-files included-ids hashes rust-hashes]
  (let [parsed  (parse-manifest files)
        checked (assoc experiment
                       :manifest parsed
                       :problems
                       (cond
                         (seq problems)                problems
                         (not (manifest/valid-id? id)) [(str "registry id " (pr-str id) " must be lowercase words separated by hyphens")]
                         (contains? included-ids id)   [(str "registry id " id " is listed twice")]
                         (nil? parsed)                 [(str manifest-path " is missing")]
                         (::error parsed)              [(str manifest-path " can't be read: " (::error parsed))]
                         :else
                         (let [manifest-problems (manifest/get-problems parsed id)]
                           (if (seq manifest-problems)
                             manifest-problems
                             (vec (concat (get-file-problems id files core-files)
                                          (get-translation-problems id files)
                                          (get-entry-problems parsed files)
                                          (get-backend-entry-problems id parsed files)
                                          (get-plugin-problems parsed files)
                                          (get-mcp-problems id parsed files)
                                          (get-mcp-docs-problems parsed files)
                                          (get-npm-problems parsed core-files)
                                          (get-module-problems id parsed files core-files)
                                          (get-icon-problems id files core-files)
                                          (get-migration-problems id parsed files)
                                          (get-data-problems id parsed files)
                                          (get-data-contribution-problems parsed files)
                                          (get-rust-problems (assoc experiment :manifest parsed))
                                          (get-feed-problems (assoc experiment :manifest parsed))
                                          (get-sensitive-problems parsed)
                                          (get-fragment-problems files core-files)
                                          (get-prerequisite-problems parsed core-files)
                                          (get-override-problems parsed files core-files hashes rust-hashes)))))))]
    (cond-> checked
      (and (= hashes :warn) (empty? (:problems checked)))
      (assoc :warnings (vec (get-stale-hash-warnings parsed core-files rust-hashes))))))

(defn- leave-out-unmet-requires
  "Leaves out every experiment that requires one that is not in the
  build, until none is left to leave out."
  [checked]
  (let [included-ids (into #{} (comp (filter (comp empty? :problems)) (map :id)) checked)
        next         (mapv (fn [{:keys [problems manifest] :as experiment}]
                             (let [missing (remove included-ids (:requires manifest))]
                               (if (or (seq problems) (empty? missing))
                                 experiment
                                 (assoc experiment :problems
                                        (mapv #(str "it requires " % ", which is not in the build") missing)))))
                           checked)]
    (if (= next checked)
      checked
      (recur next))))

(defn- get-rust-sources
  [core-files]
  (rust/get-sources (into {}
                          (keep (fn [[path data]]
                                  (when (str/starts-with? path rust/src-root)
                                    [path (to-text data)])))
                          core-files)))

(defn- get-rust-hashes
  "Hashes every Rust target the experiments' manifests name, in one run
  of the Rust helper."
  [experiments core-files]
  (let [targets (into (sorted-set)
                      (comp (keep (comp parse-manifest :files))
                            (remove ::error)
                            (mapcat :overrides)
                            (filter rust-override?)
                            (map :target))
                      experiments)]
    (if (empty? targets)
      {}
      (rust/get-hashes (get-rust-sources core-files) (vec targets)))))

(defn- check-experiments
  [experiments core-files hashes]
  (let [rust-hashes (get-rust-hashes experiments core-files)]
    (->> experiments
         (reduce (fn [checked experiment]
                   (let [included-ids (into #{} (comp (filter (comp empty? :problems)) (map :id)) checked)]
                     (conj checked (check-experiment experiment core-files included-ids hashes rust-hashes))))
                 [])
         (leave-out-npm-conflicts)
         (leave-out-unmet-requires))))

(defn- get-translations
  [core-files experiments]
  (let [paths (into (sorted-set)
                    (comp (mapcat (comp keys :files)) (filter translation?))
                    experiments)]
    (into {}
          (map (fn [path]
                 [path (->> experiments
                            (keep #(get-in % [:files path]))
                            (map to-text)
                            (reduce po/append-entries (to-text (get core-files path)))
                            (to-bytes))]))
          paths)))

(defn- get-overridden
  "Returns core's files rewritten for the overrides of the `included`
  experiments, chained in registry order."
  [core-files included]
  (let [targets (reduce (fn [targets {:keys [id manifest]}]
                          (reduce (fn [targets {:keys [target with]}]
                                    (update-in targets
                                               [(get-target-path core-files target)
                                                (:name (manifest/parse-qualified-name target))]
                                               (fnil conj [])
                                               [id with]))
                                  targets
                                  (remove rust-override? (:overrides manifest))))
                        {}
                        included)]
    (into {}
          (map (fn [[path by-name]]
                 (let [text (to-text (get core-files path))]
                   [path (->> (sort-by key by-name)
                              (mapv (fn [[var-name overrides]]
                                      {:name      var-name
                                       :kind      (:kind (override/inspect text var-name))
                                       :overrides overrides}))
                              ((fn [targets]
                                 (override/apply-overrides text targets (override/get-runtime path))))
                              (to-bytes))])))
          targets)))

(def ^:private extended-structs
  "The renderer's structs that keep experiment data, in a `kitchen`
  field the Rust weave adds. An experiment adds others with
  `wasm.extends`."
  [{:file "shapes.rs" :name "Shape"}
   {:file "shapes/text.rs" :name "TextContent"}])

(defn- get-extended-structs
  "Returns `extended-structs` and the structs the experiments of
  `with-rust` name in `wasm.extends`, each once."
  [with-rust]
  (into extended-structs
        (comp (mapcat (comp :extends :manifest))
              (map rust/parse-target)
              (map (fn [{:keys [file item]}] {:file file :name item}))
              (distinct)
              (remove (set extended-structs)))
        with-rust))

(def ^:private main-path
  (str rust/src-root "main.rs"))

(defn- declare-exp-module
  [text]
  (let [anchor "mod kitchen;\n"]
    (when-not (str/includes? text anchor)
      (throw (ex-info (str main-path " has no `mod kitchen;` to declare `mod exp;` after") {})))
    (str/replace-first text anchor (str anchor "mod exp;\n"))))

(defn- get-rust-overrides
  "Groups the Rust overrides of `included` by target, with the
  versions in registry order."
  [included index-of]
  (->> included
       (mapcat (fn [{:keys [id manifest]}]
                 (for [{:keys [target with] :as override} (:overrides manifest)
                       :when (rust-override? override)]
                   [target {:index (index-of id) :path with}])))
       (reduce (fn [targets [target version]]
                 (update targets target (fnil conj []) version))
               (sorted-map))
       (mapv (fn [[target versions]]
               {:target target :versions versions}))))

(def ^:private shared-paths
  "The constants the renderer's build generates for the frontend and
  the exporter, which core's sources hold. They gain the raw values of
  the shape types experiments add."
  ["frontend/src/app/render_wasm/api/shared.js"
   "exporter/src/app/wasm/shared.js"])

(defn- get-rust-woven
  "Returns the renderer's files the weave writes: the index of each
  installed experiment always, and when an experiment brings Rust, its
  modules, the overridden files, the `kitchen` field, and the shape
  types experiments add, in the renderer and in the constants it shares
  with the frontend."
  [core-files included]
  (let [ids       (mapv :id included)
        index-of  (zipmap ids (range))
        installed {rust/installed-path (to-bytes (rust/generate-installed ids))}
        with-rust (filterv has-rust? included)]
    (if (empty? with-rust)
      installed
      (let [too-far (filter #(>= (index-of (:id %)) 64) with-rust)
            _       (when (seq too-far)
                      (throw (ex-info (str "the renderer's active set holds 64 experiments; "
                                           (str/join ", " (map :id too-far)) " come after")
                                      {})))
            sources (get-rust-sources core-files)
            opens   (into [] (comp (mapcat (comp :opens :manifest)) (distinct)) with-rust)
            structs (get-extended-structs with-rust)
            variants (into []
                           (comp (mapcat (comp :shape-types :manifest))
                                 (map (fn [{:keys [type data]}]
                                        {:name (rust/get-variant-name type) :data data})))
                           with-rust)
            {:keys [files problems values]}
            (rust/weave sources (get-rust-overrides with-rust index-of) structs opens variants)]
        (when (seq problems)
          (throw (ex-info (str "the Rust weave failed: " (str/join "; " problems)) {})))
        (-> installed
            (into (keep (fn [path]
                          (when (and (seq values) (contains? core-files path))
                            [path (-> (to-text (get core-files path))
                                      (rust/add-shared-values (update-keys values rust/get-shared-key))
                                      (to-bytes))])))
                  shared-paths)
            (into (map (fn [[path text]] [(str rust/src-root path) (to-bytes text)])) files)
            (assoc main-path (-> (or (get files "main.rs") (get sources "main.rs"))
                                 (declare-exp-module)
                                 (to-bytes)))
            (assoc rust/mod-path (to-bytes (rust/generate-mod (mapv :id (filter has-module? with-rust))))))))))

(defn- get-opened
  "Returns the files Kitchen extends for the open sets, rewritten over
  `files` (the woven files so far), or nothing when no experiment in
  `included` contributes data or marks files."
  [files included]
  (if (some (comp (some-fn :data :marker) :manifest) included)
    (into {}
          (map (fn [[path text]] [path (to-bytes text)]))
          (open-sets/open (into {}
                                (map (fn [path] [path (to-text (get files path))]))
                                (keys open-sets/files))))
    {}))

(defn- get-fed
  "Returns the files Kitchen extends so experiment attributes reach the
  renderer, rewritten over `files`, or nothing when no experiment in
  `included` feeds any."
  [files included]
  (if (some (comp seq :feeds :manifest) included)
    (into {}
          (map (fn [[path text]] [path (to-bytes text)]))
          (open-sets/open-wasm (into {}
                                     (map (fn [path] [path (to-text (get files path))]))
                                     (keys open-sets/wasm-files))))
    {}))

(defn- has-backend?
  "Whether the experiment has commands or overrides a backend form,
  which needs the request's active set."
  [files {:keys [manifest]}]
  (or (seq (:backend-entries manifest))
      (some (fn [{:keys [target] :as override}]
              (and (not (rust-override? override))
                   (some-> (get-target-path files target) (str/starts-with? "backend/"))))
            (:overrides manifest))))

(defn- get-rpc
  "Returns the files Kitchen extends in the RPC layer, rewritten over
  `files`, or nothing when no experiment in `included` has commands or
  overrides a backend form."
  [files included]
  (if (some #(has-backend? files %) included)
    (into {}
          (map (fn [[path text]] [path (to-bytes text)]))
          (open-sets/open-rpc (into {}
                                    (map (fn [path] [path (to-text (get files path))]))
                                    (keys open-sets/rpc-files))))
    {}))

(defn- get-runner
  "Returns the frontend's test runner running the experiments' frontend
  tests and their generated plugin suites among `files`, or nothing
  when there are none."
  [files]
  (let [namespaces (into (sorted-set) (keep runner/get-test-namespace) (keys files))]
    (if (and (seq namespaces) (contains? files runner/runner-path))
      {runner/runner-path (to-bytes (runner/add-test-namespaces
                                     (to-text (get files runner/runner-path))
                                     namespaces))}
      {})))

(defn- get-generated
  [manifests registered left-out migrations]
  (-> {codegen/installed-path (to-bytes (codegen/generate-installed manifests registered left-out))
       codegen/data-path      (to-bytes (codegen/generate-data manifests))
       codegen/feeds-path     (to-bytes (codegen/generate-feeds manifests))
       codegen/fallbacks-path (to-bytes (codegen/generate-fallbacks manifests))
       codegen/backend-path   (to-bytes (codegen/generate-backend manifests migrations))
       codegen/plugins-path   (to-bytes (codegen/generate-plugins manifests))}
      (into (map (fn [area]
                   [(codegen/get-registry-path area)
                    (to-bytes (codegen/generate-registry area manifests))]))
            manifest/areas)
      (into (map (fn [[path text]] [path (to-bytes text)]))
            (conformance/generate-tests manifests))
      (into (map (fn [[path text]] [path (to-bytes text)]))
            (conformance/generate-backend-tests manifests))
      (into (map (fn [[path text]] [path (to-bytes text)]))
            (conformance/generate-plugin-tests manifests))))

(defn- weave*
  [core-files experiments hashes]
  (let [checked   (check-experiments experiments core-files hashes)
        included  (filterv (comp empty? :problems) checked)
        excluded  (filterv (comp seq :problems) checked)
        sources   (for [{:keys [id files]} included
                        :let [prefixes (get-source-prefixes id)]
                        [path data]       files
                        :when (some #(str/starts-with? path %) prefixes)]
                    [path data])
        woven     (-> (into (sorted-map) core-files)
                      (into sources)
                      (merge (get-overridden core-files included)
                             (get-translations core-files included)
                             (get-generated (mapv :manifest included)
                                            (mapv :id checked)
                                            (into [] (keep :manifest) excluded)
                                            (get-migrations included))
                             (get-rust-woven core-files included)
                             (get-plugin-types included)
                             (get-mcp-files included)
                             (get-mcp-docs-files included)
                             (get-npm-files included)
                             (get-modules-files core-files included)))
        woven     (merge woven (get-fragmented woven included))]
    {:files    (merge woven
                      (get-opened woven included)
                      (get-icon-files woven included)
                      (get-fed woven included)
                      (get-rpc woven included)
                      (get-plugins woven included)
                      (get-runner woven))
     :included (mapv :id included)
     :excluded (mapv #(select-keys % [:id :problems]) excluded)
     :warnings (into []
                     (keep (fn [{:keys [id warnings]}]
                             (when (seq warnings)
                               {:id id :warnings warnings})))
                     included)}))

(defn weave
  "Returns the woven tree as `{:files :included :excluded :warnings}`.

  `core-files` maps core's paths under `core-paths` to their content;
  `experiments` are `{:id :files}` maps in registry order, with paths
  relative to each experiment's repository, and may carry `:problems`
  found while reading them. `:files` is a sorted map of the woven
  files, `:included` the ids woven in, and `:excluded` the
  `{:id :problems}` of those left out.

  With `:hashes :warn` in `options`, an override whose core form
  changed is still woven and reported in `:warnings` as
  `{:id :warnings}`: the developer tool uses it so editing core doesn't
  drop the experiments being developed. Builds keep `:strict`, the
  default."
  ([core-files experiments]
   (weave core-files experiments {}))
  ([core-files experiments {:keys [hashes] :or {hashes :strict}}]
   (weave* core-files experiments hashes)))
