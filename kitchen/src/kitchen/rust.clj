;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.rust
  "The renderer's Rust in the weave. Rust targets look like
  `render.rs::RenderState::render_shape_enter`: a file under
  `render-wasm/src`, then the item's path in it. The weaver can't
  parse Rust, so `kitchen/rust`, a small Rust program, finds, hashes
  and rewrites the targets; this namespace runs it."
  (:require
   [clojure.data.json :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]))

(def src-root
  "The renderer's sources, as a path of the woven tree."
  "render-wasm/src/")

(def ^:private target-pattern
  #"([a-z0-9_]+(?:/[a-z0-9_]+)*\.rs)::([A-Za-z_][A-Za-z0-9_]*(?:::[A-Za-z_][A-Za-z0-9_]*)*)")

(defn parse-target
  "Returns `{:file :item}` for a Rust target, or nil when `value` isn't
  one."
  [value]
  (when-let [[_ file item] (and (string? value) (re-matches target-pattern value))]
    {:file file :item item}))

(defn get-module-name
  "The name of the experiment's Rust module: `mask-modes` is
  `mask_modes`."
  [id]
  (str/replace id "-" "_"))

(defn get-version-prefix
  "Every Rust version an experiment declares must start with this."
  [id]
  (str "crate::exp::" (get-module-name id) "::"))

(defn get-module-dir
  [id]
  (str src-root "exp/" (get-module-name id) "/"))

(defn get-module-path
  "The file that declares the experiment's Rust module."
  [id]
  (str (get-module-dir id) "mod.rs"))

(defn get-file-module
  "The crate path of the module a file under `render-wasm/src` holds:
  `render.rs` and `render/mod.rs` are `crate::render`, `main.rs` is
  `crate`."
  [file]
  (let [path (-> file (str/replace #"\.rs$" "") (str/replace #"/mod$" ""))]
    (if (contains? #{"main" "lib"} path)
      "crate"
      (str "crate::" (str/replace path "/" "::")))))

(defn get-index-name
  "The constant that holds the experiment's index in
  `crate::kitchen::installed`: `mask-modes` is `MASK_MODES`."
  [id]
  (str/upper-case (get-module-name id)))

;; ---- The helper

(def ^:private helper-manifest
  (delay (str (.getCanonicalFile (io/file "rust/Cargo.toml")))))

(defn- run-helper
  [command input]
  (let [process (.start (ProcessBuilder. ["cargo" "run" "--quiet" "--release"
                                          "--manifest-path" @helper-manifest
                                          "--" command]))
        output  (future (slurp (.getInputStream process)))
        errors  (future (slurp (.getErrorStream process)))]
    (with-open [writer (io/writer (.getOutputStream process))]
      (json/write input writer))
    (if (zero? (.waitFor process))
      (json/read-str @output)
      (throw (ex-info (str "kitchen-rust " command " failed: " @errors) {})))))

(defn get-sources
  "Returns the renderer's `.rs` files in `files` (a map from path to
  text), by path under `render-wasm/src`."
  [files]
  (into (sorted-map)
        (keep (fn [[path text]]
                (when (and (str/starts-with? path src-root) (str/ends-with? path ".rs"))
                  [(subs path (count src-root)) text])))
        files))

(defn get-hashes
  "Returns, for each target, `{:hash}` or `{:problem}`, keyed by the
  target as written."
  [sources targets]
  (if (empty? targets)
    {}
    (let [parsed (mapv parse-target targets)
          result (run-helper "hash" {"files" sources
                                     "targets" (mapv (fn [{:keys [file item]}]
                                                       {"file" file "item" item})
                                                     parsed)})]
      (into {}
            (map (fn [target]
                   (let [lookup (get result target)]
                     [target (if-let [hash (get lookup "hash")]
                               {:hash hash}
                               {:problem (get lookup "problem")})])))
            targets))))

(defn get-replacement
  "Returns `{:code}`, the item `item` of the file `file`, whose text is
  `text`, written as the version an override takes and named `name`,
  or `{:problem}` when it can't be."
  [file text item name]
  (let [result (run-helper "replacement" {"file" file "text" text "item" item "name" name})]
    (if-let [code (get result "Ok")]
      {:code code}
      {:problem (get result "Err")})))

(defn get-items
  "Returns, for each of `sources` (a map from path under
  `render-wasm/src` to text), `{:items}` with the file's items in file
  order, or `{:problem}` when it doesn't parse. Each item is a map with
  `:item` (its path, as a target names it), `:kind` (a string such as
  `fn`, `method` or `struct`), `:start` and `:end` lines and `:source`."
  [sources]
  (if (empty? sources)
    {}
    (into {}
          (map (fn [[path result]]
                 [path (if-let [listed (get result "Ok")]
                         {:items (mapv (fn [item]
                                         {:item   (get item "item")
                                          :kind   (get item "kind")
                                          :start  (get item "start")
                                          :end    (get item "end")
                                          :source (get item "source")})
                                       listed)}
                         {:problem (get result "Err")})]))
          (run-helper "items" {"files" sources}))))

(def type-enum
  "The renderer's shape type enum, which gets a variant per shape type
  experiments add."
  {"file" "shapes.rs" "item" "Type"})

(def raw-enum
  "The enum the frontend sends a shape's type with, which gets a value
  per shape type experiments add."
  {"file" "wasm/shapes/mod.rs" "item" "RawShapeType"})

(defn- capitalize
  [part]
  (str (str/upper-case (subs part 0 1)) (subs part 1)))

(defn get-variant-name
  "The variant of the renderer's shape type enum for the experiment
  shape type `type`: `exp.star/star` is `ExpStarStar`."
  [type]
  (let [[ns-name type-name] (str/split type #"/")]
    (->> (concat (str/split ns-name #"[.-]") (str/split type-name #"-"))
         (map capitalize)
         (apply str))))

(defn get-shared-key
  "The key the renderer's generated JavaScript gives the variant `name`:
  `ExpStarStar` is `exp-star-star`."
  [name]
  (-> name
      (str/replace #"([a-z0-9])([A-Z])" "$1-$2")
      (str/lower-case)))

(defn add-shared-values
  "Returns the text of the renderer's generated `shared.js` with the raw
  shape type `values` (key to number) added to `RawShapeType`. Throws
  when the text has no `RawShapeType`."
  [text values]
  (let [pattern #"(?s)(export const RawShapeType = \{.*?)(\n\};)"]
    (when-not (re-find pattern text)
      (throw (ex-info "shared.js has no RawShapeType" {})))
    (str/replace-first text pattern
                       (fn [[_ body close]]
                         (str body
                              (apply str (map (fn [[key value]] (str "\n  \"" key "\": " value ","))
                                              (sort-by val values)))
                              close)))))

(defn weave
  "Weaves `overrides` (`{:target :versions}`, with versions as
  `{:index :path}` in registry order) into `sources`, and the `kitchen`
  field into the structs in `extensions` (`{:file :name}`), and opens
  the items of `opens` (targets) to the crate. Returns
  `{:files :problems}`, with the changed files by path under
  `render-wasm/src`."
  ([sources overrides extensions opens]
   (weave sources overrides extensions opens []))
  ([sources overrides extensions opens variants]
   (let [result (run-helper "weave"
                            {"files" sources
                             "variants" (mapv (fn [{:keys [name data]}]
                                                {"name" name "data" data})
                                              variants)
                             "type_enum" type-enum
                             "raw_enum" raw-enum
                             "overrides" (mapv (fn [{:keys [target versions]}]
                                                 (let [{:keys [file item]} (parse-target target)]
                                                   {"target" {"file" file "item" item}
                                                    "versions" (mapv (fn [{:keys [index path]}]
                                                                       {"index" index "path" path})
                                                                     versions)}))
                                               overrides)
                             "extensions" (mapv (fn [{:keys [file name]}]
                                                  {"file" file "name" name})
                                                extensions)
                             "opens" (mapv (fn [open]
                                             (let [{:keys [file item]} (parse-target open)]
                                               {"file" file "item" item}))
                                           opens)})]
     {:files    (into (sorted-map) (get result "files"))
      :problems (vec (get result "problems"))
      :values   (into (sorted-map) (get result "values"))})))

;; ---- Checks on an experiment's own Rust

(def ^:private export-pattern
  #"#\[no_mangle\][^;{]*?\bfn\s+([A-Za-z_][A-Za-z0-9_]*)")

(defn get-export-problems
  "Every function an experiment exports to JavaScript must start with
  `exp_<module>_`, so experiments' exports never clash with core's or
  each other's."
  [id files]
  (let [prefix (str "exp_" (get-module-name id) "_")]
    (for [[path text] (sort-by key files)
          :when (and (str/starts-with? path src-root) (str/ends-with? path ".rs"))
          [_ export] (re-seq export-pattern text)
          :when (not (str/starts-with? export prefix))]
      (str path ": export " export " must start with " prefix))))

;; ---- Generated sources

(def mod-path
  (str src-root "exp/mod.rs"))

(def installed-path
  (str src-root "kitchen/installed.rs"))

(def ^:private header
  "// Generated by the Kitchen weaver from the registry. Do not edit.\n\n")

(def ^:private clear-shape
  (str "\n"
       "/// Drops the experiment data of the current shape, before a full\n"
       "/// upload feeds it again: the renderer reuses a shape uploaded twice.\n"
       "#[no_mangle]\n"
       "#[macros::wasm_error]\n"
       "pub extern \"C\" fn kitchen_clear_shape() -> crate::error::Result<()> {\n"
       "    crate::with_current_shape_mut!(state, |shape: &mut Shape| {\n"
       "        shape.kitchen = crate::kitchen::Extension::default();\n"
       "    });\n"
       "    Ok(())\n"
       "}\n"))

(defn generate-mod
  "Declares the Rust modules of the experiments `ids`, sorted as
  rustfmt keeps them, and Kitchen's export that clears a shape's
  experiment data."
  [ids]
  (str header
       (str/join (map #(str "pub(crate) mod " % ";\n") (sort (map get-module-name ids))))
       clear-shape))

(defn generate-installed
  "The index of each installed experiment, in registry order: the bit
  the active set gives it."
  [ids]
  (str header
       "//! The index of each installed experiment in the active set.\n\n"
       (str/join (map-indexed (fn [index id]
                                (str "pub const " (get-index-name id) ": u32 = " index ";\n"))
                              ids))))
