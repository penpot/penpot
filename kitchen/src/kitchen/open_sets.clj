;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.open-sets
  "Kitchen's own overrides: the core definitions that hold sets core
  keeps closed, which the weaver opens for the experiments' data
  contributions (see `app.common.kitchen.open`).

  They are woven only when an experiment in the build contributes data,
  or feeds shape attributes to the renderer, so a build without such
  experiments keeps core's files as they are."
  (:require
   [kitchen.override :as override]))

(def ^:private open-namespace
  "app.common.kitchen.open")

(def files
  "Core files Kitchen extends: their definitions, where `%` in `extend`
  stands for the core value, and forms appended at the end. A file
  whose extensions live outside `app.common.kitchen.open` names their
  namespaces."
  {"common/src/app/common/files/changes.cljc"
   {:definitions [{:name "schema:change"
                   :extend "app.common.kitchen.open/extend-change-schema %"}
                  {:name "token-values-kept-attrs"
                   :extend "app.common.kitchen.open/extend-token-kept-attrs %"}]
    :forms ["(defmethod process-change :default\n  [data change _libraries]\n  (app.common.kitchen.open/process-change data change))"]}

   "common/src/app/common/types/path/shape_to_path.cljc"
   {:definitions [{:name "dissoc-attrs"
                   :extend "app.common.kitchen.open/extend-geometry-attrs %"}]}

   "frontend/src/app/main/data/workspace/path/shapes_to_path.cljs"
   {:definitions [{:name "dissoc-attrs"
                   :extend "app.common.kitchen.open/extend-geometry-attrs %"}]}

   "frontend/src/app/main/data/workspace/modifiers.cljs"
   {:definitions [{:name "transform-attrs"
                   :extend "app.common.kitchen.open/extend-geometry-attrs %"}]}

   "common/src/app/common/types/component.cljc"
   {:definitions [{:name "sync-attrs"
                   :extend "app.common.kitchen.open/extend-sync-attrs %"}]}

   "common/src/app/common/types/shape.cljc"
   {:definitions [{:name "shape-types"
                   :extend "app.common.kitchen.open/extend-shape-types %"}
                  {:name "schema:type-attrs"
                   :extend "app.common.kitchen.open/extend-type-attrs %"}
                  {:name "schema:shape-attrs"
                   :extend "app.common.kitchen.open/extend-shape-schema % [ctsl/schema:layout-child-attrs schema:shape-generic-attrs schema:shape-geom-attrs schema:shape-base-attrs]"}]}

   "common/src/app/common/types/fills.cljc"
   {:definitions [{:name "schema:fill-attrs"
                   :extend "app.common.kitchen.open/extend-fill-schema %"}]}

   "common/src/app/common/types/fills/impl.cljc"
   {:definitions [{:name "fill-flag-attrs"
                   :extend "app.common.kitchen.open/extend-fill-flag-attrs %"}]}

   "frontend/src/app/main/data/workspace/colors.cljs"
   {:definitions [{:name "assoc-shape-fill"
                   :extend "app.common.kitchen.open/extend-assoc-shape-fill %"}]}

   "common/src/app/common/types/shape/attrs.cljc"
   {:definitions [{:name "editable-attrs"
                   :extend "app.common.kitchen.open/extend-type-table % :editable-attrs"}]}

   "frontend/src/app/main/ui/workspace/sidebar/options/shapes/multiple.cljs"
   {:definitions [{:name "type->read-mode"
                   :extend "app.common.kitchen.open/extend-type-table % :read-mode"}]}

   "backend/src/app/binfile/v3.clj"
   {:namespaces ["app.binfile.kitchen"]
    :definitions [{:name "get-file"
                   :extend "app.binfile.kitchen/extend-get-file %"}
                  {:name "export-file"
                   :extend "app.binfile.kitchen/extend-export-file % write-entry!"}
                  {:name "read-file-data"
                   :extend "app.binfile.kitchen/extend-read-file-data % get-zip-entry* read-entry"}]}

   "common/src/app/common/types/file.cljc"
   {:namespaces ["app.common.kitchen.assets"]
    :definitions [{:name "used-assets-changed-since"
                   :extend "app.common.kitchen.assets/extend-used-assets-changed-since %"}
                  {:name "absorb-assets"
                   :extend "app.common.kitchen.assets/extend-absorb-assets %"}
                  {:name "detach-external-references"
                   :extend "app.common.kitchen.assets/extend-detach-external-references %"}]}

   "common/src/app/common/logic/libraries.cljc"
   {:namespaces ["app.common.kitchen.asset-sync"]
    :definitions [{:name "generate-sync-file-changes"
                   :extend "app.common.kitchen.asset-sync/extend-sync-file-changes %"}]}

   "backend/src/app/rpc/commands/files_update.clj"
   {:namespaces ["app.common.kitchen.assets"]
    :definitions [{:name "library-change?"
                   :extend "app.common.kitchen.assets/extend-library-change %"}]}

   "frontend/src/app/main/data/workspace/libraries.cljs"
   {:namespaces ["app.common.kitchen.assets"]
    :definitions [{:name "valid-asset-types"
                   :extend "app.common.kitchen.assets/extend-asset-type-keys %"}]}

   "common/src/app/common/files/helpers.cljc"
   {:definitions [{:name "collect-used-media"
                   :extend "app.common.kitchen.open/extend-collect-used-media %"}
                  {:name "relink-refs"
                   :extend "app.common.kitchen.open/extend-relink-refs %"}]}

   "common/src/app/common/types/shape/interactions.cljc"
   {:definitions [{:name "action-types"
                   :extend "app.common.kitchen.open/extend-action-types %"}
                  {:name "animation-types"
                   :extend "app.common.kitchen.open/extend-animation-types %"}
                  {:name "schema:animation"
                   :extend "app.common.kitchen.open/extend-animation-schema %"}
                  {:name "schema:interaction"
                   :extend "app.common.kitchen.open/extend-interaction-schema % event-types"}
                  {:name "set-action-type"
                   ;; `allowed-animation?` is only declared yet: look it up on each call
                   :extend "app.common.kitchen.open/extend-set-action-type % (fn [action-type animation-type] (allowed-animation? action-type animation-type))"}
                  {:name "has-animation?"
                   :extend "app.common.kitchen.open/extend-has-animation %"}
                  {:name "allowed-animation?"
                   :extend "app.common.kitchen.open/extend-allowed-animation %"}
                  {:name "set-animation-type"
                   :extend "app.common.kitchen.open/extend-set-animation-type %"}]}

   "common/src/app/common/types/token.cljc"
   {:definitions [{:name "token-type->dtcg-token-type"
                   :extend "app.common.kitchen.open/extend-token-types %"}
                  {:name "all-keys"
                   :extend "app.common.kitchen.open/extend-token-attr-keys %"}
                  {:name "schema:applied-tokens"
                   :extend "app.common.kitchen.open/extend-applied-tokens-schema % schema:token-name"}
                  {:name "shape-attr->token-attrs*"
                   :extend "app.common.kitchen.open/extend-shape-attr->token-attrs %"}
                  {:name "shape-type->attributes"
                   :extend "app.common.kitchen.open/extend-shape-type->attributes %"}
                  {:name "tokens-by-input"
                   :extend "app.common.kitchen.open/extend-tokens-by-input %"}]}

   "frontend/src/app/main/data/tokenscript.cljs"
   {:definitions [{:name "convert-value"
                   :extend "app.common.kitchen.open/extend-token-convert % symbol->value"}]}

   "frontend/src/app/main/data/style_dictionary.cljs"
   {:definitions [{:name "parse-atomic-typography-value"
                   :extend "app.common.kitchen.open/extend-token-parse % (fn [value] (wte/error-with-value :error.style-dictionary/invalid-token-value value))"}]}

   "common/src/app/common/types/text.cljc"
   {:definitions [{:name "root-attrs"
                   :extend "app.common.kitchen.open/extend-text-attrs :root %"}
                  {:name "paragraph-attrs"
                   :extend "app.common.kitchen.open/extend-text-attrs :paragraph %"}
                  {:name "text-node-attrs"
                   :extend "app.common.kitchen.open/extend-text-attrs :span %"}]}})

;; ---- The RPC layer

(def rpc-files
  "Core files Kitchen extends so the RPC layer serves the experiments'
  commands, binds each request's active set and keeps the params
  experiments add to core's commands."
  {"backend/src/app/rpc.clj"
   {:namespaces ["app.common.kitchen.data" "app.kitchen.backend" "app.kitchen.rpc"]
    :definitions [{:name "wrap-params-validation"
                   :extend "app.kitchen.rpc/extend-params-validation % app.common.kitchen.data/contributions"}
                  {:name "wrap"
                   :extend "app.kitchen.rpc/extend-wrap %"}
                  {:name "resolve-methods"
                   :extend "app.kitchen.rpc/extend-resolve-methods % app.kitchen.backend/commands process-method wrap"}]}})

(defn open-rpc
  "Returns the files of `core-files` (path to text) Kitchen extends in
  the RPC layer, rewritten. Throws when core no longer has one of the
  definitions."
  [core-files]
  (into {}
        (map (fn [[path {:keys [definitions namespaces]}]]
               [path (override/extend-definitions (get core-files path) definitions [] namespaces)]))
        rpc-files))

;; ---- The plugin API

(def plugin-files
  "Core files Kitchen extends so plugins reach the experiments' APIs on
  `penpot.experiments` and `shape.experiments`."
  {"frontend/src/app/plugins/api.cljs"
   {:namespaces ["app.kitchen.plugins" "app.kitchen.registry.plugins"]
    :definitions [{:name "create-context"
                   :extend "app.kitchen.plugins/extend-create-context % app.kitchen.registry.plugins/contributions"}]}
   "frontend/src/app/plugins/shape.cljs"
   {:namespaces ["app.kitchen.plugins" "app.kitchen.registry.plugins"]
    :definitions [{:name "shape-proxy"
                   :extend "app.kitchen.plugins/extend-shape-proxy % app.kitchen.registry.plugins/contributions"}]}})

(defn open-plugins
  "Returns the files of `core-files` (path to text) Kitchen extends in
  the plugin API, rewritten. Throws when core no longer has one of the
  definitions."
  [core-files]
  (into {}
        (map (fn [[path {:keys [definitions namespaces]}]]
               [path (override/extend-definitions (get core-files path) definitions [] namespaces)]))
        plugin-files))

;; ---- Feeding experiment attributes to the renderer

(def ^:private feed-namespace
  "app.common.render-wasm.kitchen")

(def wasm-files
  "Core files whose shape uploads Kitchen extends, so experiment
  attributes reach the renderer: the full upload of a shape and the
  incremental one of a changed attribute."
  {"common/src/app/common/render_wasm/serialize_shape.cljs"
   {:definitions [{:name "needs-shape-tail?"
                   :extend "app.common.render-wasm.kitchen/extend-needs-shape-tail %"}
                  {:name "write-shape-tail!"
                   :extend "app.common.render-wasm.kitchen/extend-write-shape-tail %"}]}

   "frontend/src/app/render_wasm/shape.cljs"
   {:definitions [{:name "set-wasm-attr!"
                   :extend "app.common.render-wasm.kitchen/extend-set-wasm-attr %"}]}})

(defn open-wasm
  "Returns the files of `core-files` (path to text) whose shape uploads
  Kitchen extends, rewritten. Throws when core no longer has one of the
  functions."
  [core-files]
  (into {}
        (map (fn [[path {:keys [definitions]}]]
               [path (override/extend-definitions (get core-files path)
                                                  definitions
                                                  []
                                                  [feed-namespace])]))
        wasm-files))

(defn open
  "Returns the files of `core-files` (path to text) that Kitchen
  extends, rewritten. `core-files` holds the current text of each, which
  may already carry overrides. Throws when core no longer has one of
  the definitions."
  [core-files]
  (into {}
        (map (fn [[path {:keys [definitions forms namespaces]}]]
               [path (override/extend-definitions (get core-files path)
                                                  definitions
                                                  forms
                                                  (or namespaces [open-namespace]))]))
        files))
