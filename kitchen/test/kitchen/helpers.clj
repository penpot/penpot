;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.helpers
  "Fixtures for the weaver tests: in-memory file maps, temporary folders
  and git repositories."
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.string :as str])
  (:import
   java.io.File
   java.nio.file.attribute.FileAttribute
   java.nio.file.Files))

(defn to-bytes
  [^String text]
  (.getBytes text "UTF-8"))

(defn to-text
  [^bytes data]
  (String. data "UTF-8"))

(defn text-files
  "Turns a map from path to text into a file map."
  [files]
  (into (sorted-map) (map (fn [[path text]] [path (to-bytes text)])) files))

(defn read-dir
  "Returns the files under `dir` as a file map with relative paths."
  [dir]
  (let [root (.toPath (io/file dir))]
    (into (sorted-map)
          (comp (filter #(.isFile ^File %))
                (map (fn [^File file]
                       [(str/replace (str (.relativize root (.toPath file))) File/separator "/")
                        (Files/readAllBytes (.toPath file))])))
          (file-seq (io/file dir)))))

(def hello-kitchen-dir
  "test/fixtures/experiments/hello-kitchen")

(defn hello-kitchen
  "The hello-kitchen fixture experiment, as the weaver receives it."
  []
  {:id "hello-kitchen" :files (read-dir hello-kitchen-dir)})

(def frontend-runner
  "The frontend's test runner, which lists its namespaces."
  (str "(ns frontend-tests.runner\n"
       "  (:require\n"
       "   [cljs.test :as t]\n"
       "   [frontend-tests.basic-test]))\n"
       "\n"
       "(def test-namespaces\n"
       "  ['frontend-tests.basic-test])\n"))

(def viewer-header
  "A core namespace with a function and a component to override."
  (str "(ns app.main.ui.viewer.header\n"
       "  (:require\n"
       "   [rumext.v2 :as mf]))\n"
       "\n"
       "(defn- get-title\n"
       "  [page]\n"
       "  (:name page))\n"
       "\n"
       "(mf/defc header*\n"
       "  {::mf/private true}\n"
       "  [{:keys [page]}]\n"
       "  [:header (get-title page)])\n"
       "\n"
       "(def zoom-levels [1 2])\n"))

(def changes
  "A fake core changes namespace with the definitions Kitchen opens."
  (str "(ns app.common.files.changes\n"
       "  (:require\n"
       "   [app.common.data :as d]))\n"
       "\n"
       "(def schema:change\n"
       "  [:multi {:dispatch :type}\n"
       "   [:add-obj [:map]]])\n"
       "\n"
       "(def ^:private token-values-kept-attrs\n"
       "  \"Kept.\"\n"
       "  #{:name})\n"
       "\n"
       "(defmulti process-change (fn [_ change _] (:type change)))\n"))

(def common-helpers
  "A fake core common namespace with a function to override."
  (str "(ns app.common.files.helpers)\n"
       "\n"
       "(defn get-name\n"
       "  [shape]\n"
       "  (:name shape))\n"
       "\n"
       "(defn collect-used-media\n"
       "  [data]\n"
       "  (set (keys (:media data))))\n"
       "\n"
       "(defn relink-refs\n"
       "  [data lookup-index]\n"
       "  data)\n"))

(def render-rs
  "The renderer's file with a function to override."
  (str "pub struct RenderState {\n"
       "    pub scale: f32,\n"
       "    cache: u32,\n"
       "}\n"
       "\n"
       "fn sort_z_index(ids: Vec<u32>) -> Vec<u32> {\n"
       "    ids\n"
       "}\n"))

(def serialize-shape
  "The shape upload, with the tail Kitchen extends to feed attributes."
  (str "(ns app.common.render-wasm.serialize-shape)\n"
       "\n"
       "(defn needs-shape-tail?\n"
       "  [shape]\n"
       "  (some? (:svg-attrs shape)))\n"
       "\n"
       "(defn- write-shape-tail!\n"
       "  [shape]\n"
       "  (send shape))\n"))

(def wasm-shape
  "The frontend's upload of a changed attribute."
  (str "(ns app.render-wasm.shape)\n"
       "\n"
       "(defn- set-wasm-attr!\n"
       "  [shape k]\n"
       "  (send shape k))\n"))

(def core-files
  "A minimal core: the Kitchen namespaces core ships empty, an English
  catalog, namespaces to override, the namespaces Kitchen opens, a
  small renderer and an unrelated source file."
  (text-files
   {"common/src/app/common/files/changes.cljc" changes
    "common/src/app/common/files/helpers.cljc" common-helpers
    "common/src/app/common/types/component.cljc" "(ns app.common.types.component)\n\n(def sync-attrs\n  {:name :name-group})\n"
    "common/src/app/common/types/path/shape_to_path.cljc" "(ns app.common.types.path.shape-to-path)\n\n(def ^:private dissoc-attrs\n  [:x :y])\n"
    "frontend/src/app/main/data/workspace/path/shapes_to_path.cljs" "(ns app.main.data.workspace.path.shapes-to-path)\n\n(def ^:private dissoc-attrs\n  [:x :y])\n"
    "common/src/app/common/types/shape/attrs.cljc" "(ns app.common.types.shape.attrs)\n\n(def editable-attrs\n  {:rect #{:x}})\n"
    "frontend/src/app/main/ui/workspace/sidebar/options/shapes/multiple.cljs" "(ns app.main.ui.workspace.sidebar.options.shapes.multiple)\n\n(def type->read-mode\n  {:rect {}})\n"
    "frontend/src/app/main/data/workspace/modifiers.cljs" "(ns app.main.data.workspace.modifiers)\n\n(def ^:private transform-attrs\n  #{:selrect})\n"
    "common/src/app/common/types/shape.cljc" "(ns app.common.types.shape)\n\n(def shape-types\n  #{:rect})\n\n(def ^:private schema:type-attrs\n  {:rect [:map]})\n\n(def schema:shape-attrs\n  [:multi {:dispatch :type}])\n"
    "common/src/app/common/types/fills.cljc" "(ns app.common.types.fills)\n\n(def schema:fill-attrs\n  [:map {:closed true}])\n"
    "common/src/app/common/types/fills/impl.cljc" "(ns app.common.types.fills.impl)\n\n(def fill-flag-attrs\n  {})\n"
    "frontend/src/app/main/data/workspace/colors.cljs" "(ns app.main.data.workspace.colors)\n\n(defn assoc-shape-fill\n  [shape position fill]\n  shape)\n"
    "common/src/app/common/types/text.cljc" "(ns app.common.types.text)\n\n(def root-attrs [:vertical-align])\n\n(def paragraph-attrs [:text-align])\n\n(def text-node-attrs [:font-id])\n"
    "backend/src/app/main.clj" "(ns app.main)\n"
    "frontend/src/app/plugins/api.cljs" "(ns app.plugins.api)\n\n(defn create-context\n  [plugin-id]\n  #js {})\n"
    "frontend/src/app/plugins/shape.cljs" (str "(ns app.plugins.shape)\n\n"
                                               "(defn shape-proxy\n  ([plugin-id id] (shape-proxy plugin-id nil nil id))\n"
                                               "  ([plugin-id file-id page-id id] #js {}))\n")
    "backend/src/app/rpc.clj" (str "(ns app.rpc\n  (:require\n   [app.db :as db]))\n\n"
                                   "(defn- wrap-params-validation [_ f mdata] f)\n\n"
                                   "(defn- wrap [cfg f mdata] f)\n\n"
                                   "(defn- process-method [cfg wrap-fn [f mdata]])\n\n"
                                   "(defn- resolve-methods\n  [cfg]\n  {})\n")
    "common/src/app/common/types/file.cljc" (str "(ns app.common.types.file)\n\n"
                                                 "(defn used-assets-changed-since [file-data library since-date])\n\n"
                                                 "(defn absorb-assets [file-data library-data])\n\n"
                                                 "(defn detach-external-references [file file-id])\n")
    "common/src/app/common/logic/libraries.cljc" "(ns app.common.logic.libraries)\n\n(defn generate-sync-file-changes\n  ([a] a)\n  ([a b] b))\n"
    "backend/src/app/rpc/commands/files_update.clj" "(ns app.rpc.commands.files-update)\n\n(defn- library-change?\n  [change]\n  false)\n"
    "frontend/src/app/main/data/workspace/libraries.cljs" "(ns app.main.data.workspace.libraries)\n\n(def valid-asset-types\n  #{:colors})\n"
    "backend/src/app/binfile/v3.clj" (str "(ns app.binfile.v3\n  (:require\n   [app.db :as db]))\n\n"
                                          "(defn- write-entry! [output path data])\n\n"
                                          "(defn- get-zip-entry* [input path])\n\n"
                                          "(defn- read-entry [cfg input entry])\n\n"
                                          "(defn- get-file [cfg file-id])\n\n"
                                          "(defn- export-file [cfg])\n\n"
                                          "(defn- read-file-data [cfg file-id tokens-source])\n")
    "common/src/app/common/kitchen/installed.cljc" "(ns app.common.kitchen.installed)\n\n(def experiments [])\n"
    "common/src/app/common/types/shape/interactions.cljc" (str "(ns app.common.types.shape.interactions)\n\n"
                                                               "(def event-types #{:click})\n\n"
                                                               "(def action-types #{:navigate})\n\n"
                                                               "(def animation-types #{:dissolve})\n\n"
                                                               "(def schema:animation\n  [:multi {:dispatch :animation-type}\n   [:dissolve [:map]]])\n\n"
                                                               "(def schema:interaction\n  [:schema {}\n   [:and [:map] [:multi {:dispatch :action-type}\n                 [:navigate [:map]]]]])\n\n"
                                                               "(declare allowed-animation?)\n\n"
                                                               "(defn set-action-type\n  [interaction action-type]\n  (assoc interaction :action-type action-type))\n\n"
                                                               "(defn has-animation?\n  [interaction]\n  (= :navigate (:action-type interaction)))\n\n"
                                                               "(defn allowed-animation?\n  [action-type animation-type]\n  true)\n\n"
                                                               "(defn set-animation-type\n  [interaction animation-type]\n  (assoc-in interaction [:animation :animation-type] animation-type))\n")
    "common/src/app/common/types/token.cljc" (str "(ns app.common.types.token)\n\n"
                                                  "(def token-type->dtcg-token-type\n  {:color \"color\"})\n\n"
                                                  "(def token-types\n  (into #{} (keys token-type->dtcg-token-type)))\n\n"
                                                  "(def schema:token-name :string)\n\n"
                                                  "(def all-keys #{:fill})\n\n"
                                                  "(def schema:applied-tokens\n  [:merge [:map [:fill {:optional true} schema:token-name]]])\n\n"
                                                  "(defn- shape-attr->token-attrs*\n  ([shape-attr] (shape-attr->token-attrs* shape-attr nil))\n  ([shape-attr _] (when (= :fills shape-attr) #{:fill})))\n\n"
                                                  "(defn shape-type->attributes\n  [type _]\n  (case type :rect #{:fill} nil))\n\n"
                                                  "(def tokens-by-input\n  {:fill [:color]})\n")
    "frontend/src/app/main/data/tokenscript.cljs" (str "(ns app.main.data.tokenscript)\n\n"
                                                       "(defn- symbol->value [s] s)\n\n"
                                                       "(defn- convert-value\n  ([type s] (convert-value type s nil))\n  ([_ s _] {:value (symbol->value s)}))\n")
    "frontend/src/app/main/data/style_dictionary.cljs" (str "(ns app.main.data.style-dictionary\n  (:require\n   [app.main.data.workspace.tokens.errors :as wte]))\n\n"
                                                            "(defn parse-atomic-typography-value [token-type token-value]\n  nil)\n")
    "frontend/src/app/kitchen/registry/settings.cljs" "(ns app.kitchen.registry.settings)\n\n(def contributions [])\n"
    "frontend/src/app/main.cljs" "(ns app.main)\n"
    "frontend/test/frontend_tests/runner.cljs" frontend-runner
    "frontend/translations/en.po" "msgid \"\"\nmsgstr \"\"\n\"Language: en\\n\"\n\nmsgid \"labels.ok\"\nmsgstr \"OK\"\n"
    "frontend/src/app/main/ui/viewer/header.cljs" viewer-header
    "common/src/app/common/data.cljc" "(ns app.common.data)\n"
    "common/src/app/common/render_wasm/serialize_shape.cljs" serialize-shape
    "common/src/app/common/render_wasm/kitchen/feeds.cljs" "(ns app.common.render-wasm.kitchen.feeds)\n\n(def feeds\n  [])\n"
    "frontend/src/app/render_wasm/shape.cljs" wasm-shape
    "render-wasm/src/main.rs" "mod kitchen;\nmod render;\nmod shapes;\n"
    "render-wasm/src/kitchen.rs" "pub mod installed;\n"
    "render-wasm/src/kitchen/installed.rs" "//! Empty in core.\n"
    "render-wasm/src/render.rs" render-rs
    "render-wasm/src/shapes.rs" "pub mod text;\n\npub struct Shape {\n    pub id: u32,\n}\n\nimpl Shape {\n    pub fn new(id: u32) -> Self {\n        Self { id }\n    }\n}\n"
    "render-wasm/src/shapes/text.rs" "pub struct TextContent {\n    pub size: f32,\n}\n"}))

(defn temp-dir
  []
  (.toFile (Files/createTempDirectory "kitchen-test" (make-array FileAttribute 0))))

(defn delete-dir
  [^File dir]
  (doseq [^File file (reverse (file-seq dir))]
    (.delete file)))

(defn write-files
  "Writes a text file map under `dir`."
  [dir files]
  (doseq [[path text] files]
    (let [file (io/file dir path)]
      (io/make-parents file)
      (spit file text))))

(defn git
  "Runs git in `dir` and returns its trimmed output; throws on failure."
  [dir & args]
  (let [{:keys [exit out err]} (apply shell/sh "git" "-C" (str dir)
                                      "-c" "user.name=Kitchen Test"
                                      "-c" "user.email=kitchen@example.invalid"
                                      "-c" "commit.gpgsign=false"
                                      args)]
    (when-not (zero? exit)
      (throw (ex-info (str "git failed: " err) {:args args})))
    (str/trim out)))

(defn init-repo
  "Creates a git repository in `dir` with `files` committed and returns
  the commit id."
  [dir files]
  (write-files dir files)
  (git dir "init" "-q")
  (git dir "add" "-A")
  (git dir "commit" "-q" "-m" "Initial commit")
  (git dir "rev-parse" "HEAD"))

(def shadow-cljs
  "A small `shadow-cljs.edn`, with a reader tag and a comment."
  (str "{:http {:port #shadow/env [\"HTTP_PORT\" :as :int :default 3448]}\n"
       " :builds\n"
       " {:main\n"
       "  {:target :esm\n"
       "   :modules\n"
       "   {:shared\n"
       "    {:entries []}\n"
       "\n"
       "    ;; the workspace\n"
       "    :main-workspace\n"
       "    {:entries [app.main.ui.workspace]\n"
       "     :depends-on #{:shared}}}}\n"
       "  :worker\n"
       "  {:modules {:worker {:entries [app.worker]}}}}}\n"))
