;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.manifest
  "Reads and checks an experiment's `experiment.yaml`.

  A manifest names the experiment, its variants in order (the first is
  the default), the experiments it `requires` and those it is
  `incompatible-with`, for each lazy frontend module it adds code to the
  namespace that holds its contribution, the npm packages its frontend
  needs (`frontend.npm`, by exact version), the scripts bundled from
  them that it loads on its own (`frontend.bundles`, each served at
  `get-bundle-path`), the lazy modules of its own (`frontend.modules`,
  see `kitchen.modules`), and the core forms it
  overrides: each `target` (a qualified name in core), the `with` that
  replaces it, and the SHA-256 `hash` of the target's source.
  `core-commit` names the core commit the hashes were taken on, so
  `kitchen.main refresh` can show how a stale target changed since.

  The backend section names the namespaces that hold the experiment's
  RPC commands and the folder of its SQL migrations. `core-prerequisites`
  lists what the experiment needs from core, each with a check on
  core's sources. `plugin.entry` names the namespace whose
  `contribution` holds its plugin API objects, `plugin.types` a `.d.ts`
  fragment with their types, and `mcp.tools` a folder of MCP tools."
  (:require
   [clj-yaml.core :as yaml]
   [clojure.string :as str]
   [kitchen.rust :as rust]))

(def areas
  "Lazy frontend modules an experiment can add code to."
  #{:dashboard :workspace :viewer :settings})

(def ^:private id-pattern
  #"[a-z][a-z0-9]*(-[a-z0-9]+)*")

(defn valid-id?
  [id]
  (and (string? id) (some? (re-matches id-pattern id))))

(defn get-namespace-prefix
  "Returns the prefix every namespace of the experiment must start with."
  [id]
  (str "exp." id "."))

(defn get-source-dir
  "Returns the folder, relative to a source root, that holds the
  experiment's namespaces."
  [id]
  (str "exp/" (str/replace id "-" "_") "/"))

(defn get-translation-prefix
  "Returns the prefix every translation key of the experiment must
  start with."
  [id]
  (str "exp." id "."))

(def source-roots
  "Source folders of core an experiment adds code to, mirrored by the
  experiment's own folders."
  ["frontend/src" "common/src" "backend/src"])

(def test-roots
  "Test folders of core an experiment adds its own tests to, mirrored by
  the experiment's own folders. The JVM runners of common and the
  backend find tests by folder; the weaver lists the frontend's in its
  runner (see `kitchen.runner`)."
  ["common/test" "frontend/test" "backend/test"])

(defn get-migrations-prefix
  "Returns the folder the experiment's migrations folder must be in."
  [id]
  (str "backend/src/" (get-source-dir id)))

(defn get-namespace-paths
  "Returns the source paths, relative to a source root, where the
  namespace `ns-name` can live."
  [ns-name]
  (let [base (-> ns-name (str/replace "-" "_") (str/replace "." "/"))]
    [(str base ".cljs") (str base ".cljc") (str base ".clj")]))

(defn find-namespace-path
  "Returns the path, under one of the `source-roots`, of the file in
  `files` (a map keyed by path) that holds `ns-name`, or nil."
  [files ns-name]
  (first (for [root   source-roots
               path   (get-namespace-paths ns-name)
               :let   [full (str root "/" path)]
               :when  (contains? files full)]
           full)))

(defn parse-qualified-name
  "Returns `{:ns :name}` for a qualified name such as
  `app.main.ui.viewer.header/header*`, or nil."
  [value]
  (when-let [[_ ns-name var-name] (and (string? value)
                                       (re-matches #"([a-z][a-z0-9.-]*)/([^/\s]+)" value))]
    {:ns ns-name :name var-name}))

(defn parse
  "Parses the text of an `experiment.yaml` into a manifest map."
  [text]
  (let [data (yaml/parse-string text)]
    {:id          (some-> (:id data) str)
     :name        (:name data)
     :description (:description data)
     :variants    (mapv (fn [variant]
                          {:id   (some-> (:id variant) str)
                           :name (:name variant)})
                        (:variants data))
     :requires          (mapv str (:requires data))
     :incompatible-with (mapv str (:incompatible-with data))
     :data              (some-> (get-in data [:common :data]) str)
     :fallbacks         (mapv (fn [fallback]
                                {:type (some-> (:type fallback) str)
                                 :with (some-> (:with fallback) str)})
                              (get-in data [:common :fallbacks]))
     :marker            (get data :marker false)
     :renders           (get data :renders false)
     :entries     (into (sorted-map)
                        (map (fn [[area ns-name]]
                               [(keyword (name area)) (str ns-name)]))
                        (get-in data [:frontend :entries]))
     :npm         (into (sorted-map)
                        (map (fn [[package version]]
                               [(str (if (keyword? package) (subs (str package) 1) package))
                                (some-> version str)]))
                        (get-in data [:frontend :npm]))
     :modules     (mapv (fn [module]
                          {:name       (some-> (:name module) str)
                           :entries    (mapv str (:entries module))
                           :depends-on (mapv str (:depends-on module))})
                        (get-in data [:frontend :modules]))
     :bundles     (mapv (fn [bundle]
                          {:name  (some-> (:name bundle) str)
                           :entry (some-> (:entry bundle) str)})
                        (get-in data [:frontend :bundles]))
     :feeds       (mapv (fn [feed]
                          {:attr (some-> (:attr feed) str)
                           :with (some-> (:with feed) str)})
                        (get-in data [:wasm :feeds]))
     :opens       (mapv str (get-in data [:wasm :opens]))
     :extends     (mapv str (get-in data [:wasm :extends]))
     :shape-types (mapv (fn [shape-type]
                          {:type (some-> (:type shape-type) str)
                           :data (some-> (:data shape-type) str)})
                        (get-in data [:wasm :shape-types]))
     :backend-entries (mapv str (get-in data [:backend :entries]))
     :migrations  (some-> (get-in data [:backend :migrations]) str)
     :core-prerequisites (mapv (fn [prerequisite]
                                 {:name    (:name prerequisite)
                                  :version (some-> (:version prerequisite) str)
                                  :defined (some-> (get-in prerequisite [:check :defined]) str)
                                  :holds   (some-> (get-in prerequisite [:check :holds]) str)})
                               (:core-prerequisites data))
     :plugin-entry (some-> (get-in data [:plugin :entry]) str)
     :plugin-types (some-> (get-in data [:plugin :types]) str)
     :mcp-tools   (some-> (get-in data [:mcp :tools]) str)
     :mcp-instructions (some-> (get-in data [:mcp :instructions]) str)
     :mcp-api-types (some-> (get-in data [:mcp :api-types]) str)
     :core-commit (some-> (:core-commit data) str)
     :overrides   (mapv (fn [override]
                          {:target (some-> (:target override) str)
                           :with   (some-> (:with override) str)
                           :hash   (some-> (:hash override) str)})
                        (:overrides data))}))

(def ^:private npm-name-pattern
  #"(@[a-z0-9][a-z0-9._~-]*/)?[a-z0-9][a-z0-9._~-]*")

(def ^:private exact-version-pattern
  "An exact semantic version: no ranges, tags or URLs, so what the
  experiment runs with doesn't move under it."
  #"[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?")

(defn get-entry-package
  "Returns the npm package an entry such as
  `lottie-web/build/player/lottie.js` or `@scope/name/index.js` is a
  file of, or nil."
  [entry]
  (when (string? entry)
    (second (re-matches #"((?:@[^/]+/)?[^/@][^/]*)(?:/.*)?" entry))))

(defn get-bundle-path
  "Returns the path, under the frontend's public folder, where the
  bundle `bundle-name` of the experiment `id` is served."
  [id bundle-name]
  (str "js/exp/" id "/" bundle-name ".js"))

(defn- blank?
  [value]
  (or (not (string? value)) (str/blank? value)))

(defn- get-hash-problems
  [target hash]
  (when-not (and (string? hash) (re-matches #"[0-9a-f]{64}" hash))
    [(str "override of " target ": hash must be 64 hexadecimal digits, quoted")]))

(defn- get-rust-override-problems
  [id {:keys [target with hash]}]
  (let [prefix (rust/get-version-prefix id)
        ;; a fragment's function, in the target file's own module
        local  (some-> (rust/parse-target target) :file rust/get-file-module (str "::"))]
    (cond-> []
      (not (and (string? with)
                (re-matches #"[A-Za-z_][A-Za-z0-9_]*(::[A-Za-z_][A-Za-z0-9_]*)*" with)
                (or (str/starts-with? with prefix)
                    (and (some? local) (str/starts-with? with local)
                         (not (str/includes? (subs with (count local)) "::"))))))
      (conj (str "override of " target ": with must be a Rust path starting with " prefix
                 ", or a fragment's function in " (or local "the target's module")))

      :always
      (into (get-hash-problems target hash)))))

(defn- get-clojure-override-problems
  [id {:keys [target with hash]}]
  (cond-> []
    (nil? (parse-qualified-name target))
    (conj (str "override target " (pr-str target) " must be a qualified name, like app.main.ui.viewer.header/header*, or a Rust item, like render.rs::RenderState::render_shape"))

    (nil? (parse-qualified-name with))
    (conj (str "override of " target ": with " (pr-str with) " must be a qualified name"))

    ;; a fragment's definition lives in the target's own namespace
    (and (some? (parse-qualified-name with))
         (not (str/starts-with? with (get-namespace-prefix id)))
         (not= (:ns (parse-qualified-name with)) (:ns (parse-qualified-name target))))
    (conj (str "override of " target ": with must start with " (get-namespace-prefix id)
               ", or be a fragment's definition in " (:ns (parse-qualified-name target))))

    :always
    (into (get-hash-problems target hash))))

(defn- get-override-problems
  [id {:keys [target] :as override}]
  (if (rust/parse-target target)
    (get-rust-override-problems id override)
    (get-clojure-override-problems id override)))

(defn- get-feed-problems
  [id {:keys [attr with]}]
  (let [attr-ns (some-> attr parse-qualified-name :ns)]
    (cond-> []
      (not= attr-ns (str "exp." id))
      (conj (str "feed of " (pr-str attr) ": attr must be a shape attribute of the experiment, like exp." id "/name"))

      (not (and (some? (parse-qualified-name with))
                (str/starts-with? with (get-namespace-prefix id))))
      (conj (str "feed of " attr ": with must be a function of the experiment, starting with " (get-namespace-prefix id))))))

(defn- get-fallback-problems
  [id {:keys [type with]}]
  (cond-> []
    (not= (some-> type parse-qualified-name :ns) (str "exp." id))
    (conj (str "fallback of " (pr-str type) ": type must be a shape type of the experiment, like exp." id "/name"))

    (not (and (some? (parse-qualified-name with))
              (str/starts-with? with (get-namespace-prefix id))))
    (conj (str "fallback of " type ": with must be a function of the experiment, starting with "
               (get-namespace-prefix id)))))

(defn- get-shape-type-problems
  [id {:keys [type data]}]
  (cond-> []
    (not (and (= (some-> type parse-qualified-name :ns) (str "exp." id))
              (valid-id? (some-> type parse-qualified-name :name))))
    (conj (str "shape type " (pr-str type) " must be a keyword of the experiment, like exp." id "/name"))

    (not (and (string? data) (str/starts-with? data (rust/get-version-prefix id))))
    (conj (str "shape type " type ": data must be a struct of the experiment's Rust, starting with "
               (rust/get-version-prefix id)))))

(defn- get-prerequisite-problems
  [{:keys [name version defined holds]}]
  (let [label (if (blank? name) "a core prerequisite" (str "core prerequisite " (pr-str name)))]
    (cond-> []
      (blank? name)
      (conj "every core prerequisite needs a name")

      (blank? version)
      (conj (str label " needs the core version that brings it"))

      (nil? (parse-qualified-name defined))
      (conj (str label ": check.defined must be a qualified name in core, like app.common.media/image-types"))

      (and (some? holds) (str/blank? holds))
      (conj (str label ": check.holds can't be blank")))))

(defn- get-backend-problems
  [id {:keys [backend-entries migrations]}]
  (cond-> []
    (some #(not (str/starts-with? % (get-namespace-prefix id))) backend-entries)
    (conj (str "backend entry namespaces must start with " (get-namespace-prefix id)))

    (not= (count backend-entries) (count (distinct backend-entries)))
    (conj "backend entry namespaces must be unique")

    (and (some? migrations)
         (not (and (str/starts-with? migrations (get-migrations-prefix id))
                   (not (str/includes? migrations "..")))))
    (conj (str "backend.migrations must be a folder in " (get-migrations-prefix id)))))

(defn- get-plugin-problems
  [id {:keys [plugin-entry plugin-types mcp-tools mcp-instructions mcp-api-types]}]
  (cond-> []
    (and (some? plugin-entry)
         (not (str/starts-with? plugin-entry (get-namespace-prefix id))))
    (conj (str "plugin.entry must start with " (get-namespace-prefix id)))

    (and (some? plugin-types)
         (not (and (str/starts-with? plugin-types "plugin/")
                   (str/ends-with? plugin-types ".d.ts")
                   (not (str/includes? plugin-types "..")))))
    (conj "plugin.types must be a .d.ts file in plugin/")

    (and (some? mcp-tools)
         (not (and (str/starts-with? mcp-tools "mcp/")
                   (not (str/includes? mcp-tools "..")))))
    (conj "mcp.tools must be a folder in mcp/")

    (and (some? mcp-instructions)
         (not (and (str/starts-with? mcp-instructions "mcp/")
                   (not (str/includes? mcp-instructions "..")))))
    (conj "mcp.instructions must be a file in mcp/")

    (and (some? mcp-api-types)
         (not (and (str/starts-with? mcp-api-types "mcp/")
                   (not (str/includes? mcp-api-types "..")))))
    (conj "mcp.api-types must be a file in mcp/")))

(defn get-problems
  "Returns the problems that keep the experiment out of the build, as
  sentences; empty when the manifest is valid. `expected-id` is the id
  the registry gives the experiment."
  [{:keys [id name description variants requires incompatible-with data fallbacks entries overrides feeds opens shape-types marker renders core-prerequisites core-commit npm bundles modules extends] :as manifest} expected-id]
  (let [variant-ids (map :id variants)
        targets     (map :target overrides)]
    (cond-> []
      (some (fn [[package _]] (not (re-matches npm-name-pattern package))) npm)
      (conj "every frontend.npm package must be an npm package name")

      (some (fn [[_ version]] (not (and (string? version) (re-matches exact-version-pattern version)))) npm)
      (conj "every frontend.npm version must be exact, like \"1.2.3\", quoted")

      (some (comp (complement valid-id?) :name) modules)
      (conj "every frontend.modules name must be lowercase words separated by hyphens")

      (some (comp (complement valid-id?) :name) bundles)
      (conj "every frontend.bundles name must be lowercase words separated by hyphens")

      (not= (count bundles) (count (distinct (map :name bundles))))
      (conj "frontend.bundles names must be unique")

      (some (fn [{:keys [entry]}] (not (contains? npm (get-entry-package entry)))) bundles)
      (conj "every frontend.bundles entry must be a file of one of the frontend.npm packages, like lottie-web/build/player/lottie.js")

      (and (some? core-commit) (not (re-matches #"[0-9a-f]{7,40}" core-commit)))
      (conj (str "core-commit " (pr-str core-commit) " must be a commit id, 7 to 40 hexadecimal digits, quoted"))

      (not (valid-id? id))
      (conj (str "id " (pr-str id) " must be lowercase words separated by hyphens"))

      (and (valid-id? id) (not= id expected-id))
      (conj (str "id " (pr-str id) " differs from the registry id " (pr-str expected-id)))

      (blank? name)
      (conj "name is missing")

      (blank? description)
      (conj "description is missing")

      (empty? variants)
      (conj "it needs at least one variant")

      (some (complement valid-id?) variant-ids)
      (conj "every variant id must be lowercase words separated by hyphens")

      (not= (count variant-ids) (count (distinct variant-ids)))
      (conj "variant ids must be unique")

      (some (comp blank? :name) variants)
      (conj "every variant needs a name")

      (some (complement valid-id?) (concat requires incompatible-with))
      (conj "requires and incompatible-with must list experiment ids")

      (some #{id} (concat requires incompatible-with))
      (conj "an experiment can't require itself or be incompatible with itself")

      (some (set requires) incompatible-with)
      (conj "an experiment can't require one it is incompatible with")

      (not (boolean? marker))
      (conj "marker must be true or false")

      (not (boolean? renders))
      (conj "renders must be true or false")

      (some (complement areas) (keys entries))
      (conj (str "entries can only use the areas "
                 (str/join ", " (map clojure.core/name (sort areas)))))

      (and (valid-id? id)
           (some #(not (str/starts-with? % (get-namespace-prefix id))) (vals entries)))
      (conj (str "entry namespaces must start with " (get-namespace-prefix id)))

      (and (valid-id? id) (some? data)
           (not (str/starts-with? data (get-namespace-prefix id))))
      (conj (str "the data namespace must start with " (get-namespace-prefix id)))

      (not= (count targets) (count (distinct targets)))
      (conj "each core form can be overridden only once")

      (not= (count (map :attr feeds)) (count (distinct (map :attr feeds))))
      (conj "each attribute can have only one feed")

      (valid-id? id)
      (into (mapcat #(get-override-problems id %)) overrides)

      (valid-id? id)
      (into (mapcat #(get-feed-problems id %)) feeds)

      (valid-id? id)
      (into (mapcat #(get-shape-type-problems id %)) shape-types)

      (valid-id? id)
      (into (mapcat #(get-fallback-problems id %)) fallbacks)

      (valid-id? id)
      (into (get-backend-problems id manifest))

      :always
      (into (mapcat get-prerequisite-problems) core-prerequisites)

      :always
      (into (get-plugin-problems id manifest))

      :always
      (into (comp (remove rust/parse-target)
                  (map #(str "wasm.opens: " % " isn't a Rust item as file.rs::path")))
            opens)

      :always
      (into (comp (remove #(some->> (rust/parse-target %) :item (re-matches #"[A-Za-z_][A-Za-z0-9_]*")))
                  (map #(str "wasm.extends: " % " isn't a Rust struct as file.rs::Name")))
            extends))))
