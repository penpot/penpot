;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.manifest-test
  (:require
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.manifest :as manifest]
   [kitchen.rust :as rust]))

(def ^:private valid
  {:id "viewer-board-link"
   :name "Viewer board link"
   :description "Copy a link to the current board."
   :variants [{:id "default" :name "Default"}]
   :requires ["shape-notes"]
   :incompatible-with ["file-sort"]
   :data nil
   :marker false
   :renders false
   :entries {:viewer "exp.viewer-board-link.viewer"}
   :feeds []
   :opens []
   :extends []
   :shape-types []
   :fallbacks []
   :backend-entries []
   :migrations nil
   :core-prerequisites []
   :plugin-entry nil
   :plugin-types nil
   :mcp-tools nil
   :mcp-instructions nil
   :mcp-api-types nil
   :core-commit nil
   :npm {}
   :bundles []
   :modules []
   :overrides [{:target "app.main.ui.viewer.header/header-options"
                :with "exp.viewer-board-link.viewer/header-options"
                :hash (apply str (repeat 64 "a"))}]})

(defn- problems-mention?
  [manifest text]
  (some #(str/includes? % text) (manifest/get-problems manifest "viewer-board-link")))

(t/deftest parse-reads-every-field
  (t/is (= valid
           (manifest/parse (str "id: viewer-board-link\n"
                                "name: Viewer board link\n"
                                "description: Copy a link to the current board.\n"
                                "variants:\n"
                                "  - id: default\n"
                                "    name: Default\n"
                                "requires: [shape-notes]\n"
                                "incompatible-with: [file-sort]\n"
                                "frontend:\n"
                                "  entries:\n"
                                "    viewer: exp.viewer-board-link.viewer\n"
                                "overrides:\n"
                                "  - target: app.main.ui.viewer.header/header-options\n"
                                "    with: exp.viewer-board-link.viewer/header-options\n"
                                "    hash: \"" (apply str (repeat 64 "a")) "\"\n")))))

(t/deftest valid-manifest-has-no-problems
  (t/is (empty? (manifest/get-problems valid "viewer-board-link"))))

(t/deftest id-must-be-hyphenated-lowercase
  (t/is (problems-mention? (assoc valid :id "Viewer_Board") "lowercase")))

(t/deftest id-must-match-the-registry
  (t/is (problems-mention? (assoc valid :id "other-id") "registry id")))

(t/deftest name-is-required
  (t/is (problems-mention? (dissoc valid :name) "name is missing")))

(t/deftest at-least-one-variant-is-required
  (t/is (problems-mention? (assoc valid :variants []) "at least one variant")))

(t/deftest variant-ids-are-unique
  (t/is (problems-mention? (assoc valid :variants [{:id "a" :name "A"} {:id "a" :name "B"}])
                           "unique")))

(t/deftest entries-use-known-areas
  (t/is (problems-mention? (assoc valid :entries {:render "exp.viewer-board-link.render"})
                           "areas")))

(t/deftest entry-namespaces-belong-to-the-experiment
  (t/is (problems-mention? (assoc valid :entries {:viewer "app.main.ui.viewer"})
                           "exp.viewer-board-link.")))

(t/deftest source-dir-replaces-hyphens
  (t/is (= "exp/viewer_board_link/" (manifest/get-source-dir "viewer-board-link"))))

(t/deftest namespace-paths-cover-cljs-cljc-and-clj
  (t/is (= ["exp/viewer_board_link/viewer.cljs" "exp/viewer_board_link/viewer.cljc" "exp/viewer_board_link/viewer.clj"]
           (manifest/get-namespace-paths "exp.viewer-board-link.viewer"))))

(t/deftest find-namespace-path-looks-in-every-source-root
  (t/is (= "backend/src/app/rpc.clj"
           (manifest/find-namespace-path {"backend/src/app/rpc.clj" ""} "app.rpc"))))

(t/deftest override-target-must-be-qualified
  (t/is (problems-mention? (assoc-in valid [:overrides 0 :target] "header-options")
                           "qualified name")))

(t/deftest override-replacement-belongs-to-the-experiment
  (t/is (problems-mention? (assoc-in valid [:overrides 0 :with] "app.main.ui.other/header-options")
                           "with must start with exp.viewer-board-link.")))

(t/deftest override-replacement-can-be-a-fragment-definition-in-the-target-namespace
  (t/is (empty? (manifest/get-problems
                 (assoc-in valid [:overrides 0 :with] "app.main.ui.viewer.header/header-options--motion")
                 "viewer-board-link"))))

(t/deftest override-hash-is-a-sha-256
  (t/is (problems-mention? (assoc-in valid [:overrides 0 :hash] "123")
                           "64 hexadecimal digits")))

(def ^:private rust-override
  {:target "render.rs::RenderState::render_shape_enter"
   :with "crate::exp::viewer_board_link::render_shape_enter"
   :hash (apply str (repeat 64 "b"))})

(t/deftest a-rust-item-is-a-target
  (t/is (empty? (manifest/get-problems (update valid :overrides conj rust-override) "viewer-board-link"))))

(t/deftest a-rust-version-belongs-to-the-experiment-module
  (t/is (problems-mention? (assoc valid :overrides [(assoc rust-override :with "crate::shapes::other")])
                           "with must be a Rust path starting with crate::exp::viewer_board_link::")))

(t/deftest a-rust-version-can-be-a-fragment-function-in-the-target-module
  (t/is (empty? (manifest/get-problems
                 (assoc valid :overrides [(assoc rust-override :with "crate::render::render_shape_enter_motion")])
                 "viewer-board-link")))
  (t/is (problems-mention? (assoc valid :overrides [(assoc rust-override :with "crate::render::inner::f")])
                           "or a fragment's function in crate::render::")))

(t/deftest a-file-names-its-module
  (t/is (= "crate::render" (rust/get-file-module "render.rs")))
  (t/is (= "crate::render::strokes" (rust/get-file-module "render/strokes.rs")))
  (t/is (= "crate::shapes" (rust/get-file-module "shapes/mod.rs")))
  (t/is (= "crate" (rust/get-file-module "main.rs"))))

(t/deftest a-rust-version-is-a-rust-path
  (t/is (problems-mention? (assoc valid :overrides [(assoc rust-override :with "crate::exp::viewer_board_link::a-b")])
                           "with must be a Rust path")))

(t/deftest a-rust-override-hash-is-a-sha-256
  (t/is (problems-mention? (assoc valid :overrides [(assoc rust-override :hash "123")])
                           "64 hexadecimal digits")))

(t/deftest parse-reads-the-wasm-feeds
  (t/is (= [{:attr "exp.skew/skew" :with "exp.skew.wasm/feed-skew"}]
           (:feeds (manifest/parse (str "id: skew\n"
                                        "wasm:\n"
                                        "  feeds:\n"
                                        "    - attr: exp.skew/skew\n"
                                        "      with: exp.skew.wasm/feed-skew\n"))))))

(def ^:private feed
  {:attr "exp.viewer-board-link/link" :with "exp.viewer-board-link.wasm/feed-link"})

(t/deftest a-feed-of-the-experiment-attribute-is-valid
  (t/is (empty? (manifest/get-problems (assoc valid :feeds [feed]) "viewer-board-link"))))

(t/deftest a-feed-attribute-belongs-to-the-experiment
  (t/is (problems-mention? (assoc valid :feeds [(assoc feed :attr "exp.other/link")])
                           "attr must be a shape attribute of the experiment")))

(t/deftest a-feed-function-belongs-to-the-experiment
  (t/is (problems-mention? (assoc valid :feeds [(assoc feed :with "app.main/feed")])
                           "with must be a function of the experiment")))

(t/deftest an-attribute-has-one-feed
  (t/is (problems-mention? (assoc valid :feeds [feed feed]) "only one feed")))

(t/deftest parse-reads-the-wasm-shape-types
  (t/is (= [{:type "exp.star/star" :data "crate::exp::star::Star"}]
           (:shape-types (manifest/parse (str "id: star\n"
                                              "wasm:\n"
                                              "  shape-types:\n"
                                              "    - type: exp.star/star\n"
                                              "      data: crate::exp::star::Star\n"))))))

(def ^:private shape-type
  {:type "exp.viewer-board-link/sticker" :data "crate::exp::viewer_board_link::Sticker"})

(t/deftest a-shape-type-of-the-experiment-is-valid
  (t/is (empty? (manifest/get-problems (assoc valid :shape-types [shape-type]) "viewer-board-link"))))

(t/deftest a-shape-type-belongs-to-the-experiment
  (t/is (problems-mention? (assoc valid :shape-types [(assoc shape-type :type "exp.other/sticker")])
                           "must be a keyword of the experiment")))

(t/deftest a-shape-type-holds-a-struct-of-the-experiment
  (t/is (problems-mention? (assoc valid :shape-types [(assoc shape-type :data "crate::shapes::Rect")])
                           "data must be a struct of the experiment's Rust")))

(t/deftest parse-reads-the-fallbacks
  (t/is (= [{:type "exp.star/star" :with "exp.star.fallback/to-path"}]
           (:fallbacks (manifest/parse (str "id: star\n"
                                            "common:\n"
                                            "  fallbacks:\n"
                                            "    - type: exp.star/star\n"
                                            "      with: exp.star.fallback/to-path\n"))))))

(t/deftest a-fallback-belongs-to-the-experiment
  (t/is (problems-mention? (assoc valid :fallbacks [{:type "exp.other/sticker"
                                                     :with "exp.viewer-board-link.data/f"}])
                           "type must be a shape type of the experiment"))
  (t/is (problems-mention? (assoc valid :fallbacks [{:type "exp.viewer-board-link/sticker"
                                                     :with "app.main/f"}])
                           "with must be a function of the experiment")))

(t/deftest a-form-is-overridden-once
  (t/is (problems-mention? (update valid :overrides conj (first (:overrides valid)))
                           "only once")))

(t/deftest requires-and-incompatible-default-to-empty
  (let [parsed (manifest/parse "id: a\nname: A\ndescription: D\nvariants:\n  - id: default\n    name: Default\n")]
    (t/is (= [] (:requires parsed)))
    (t/is (= [] (:incompatible-with parsed)))))

(t/deftest requires-must-list-experiment-ids
  (t/is (problems-mention? (assoc valid :requires ["Shape Notes"]) "must list experiment ids")))

(t/deftest an-experiment-cannot-require-itself
  (t/is (problems-mention? (assoc valid :requires ["viewer-board-link"]) "require itself")))

(t/deftest an-experiment-cannot-be-incompatible-with-itself
  (t/is (problems-mention? (assoc valid :incompatible-with ["viewer-board-link"]) "incompatible with itself")))

(t/deftest an-experiment-cannot-require-one-it-is-incompatible-with
  (t/is (problems-mention? (assoc valid :requires ["file-sort"]) "require one it is incompatible with")))

(t/deftest parse-reads-the-data-namespace
  (t/is (= "exp.a.data"
           (:data (manifest/parse "id: a\nname: A\ndescription: D\nvariants:\n  - id: default\n    name: Default\ncommon:\n  data: exp.a.data\n")))))

(t/deftest data-namespace-must-be-the-experiment-s
  (t/is (problems-mention? (assoc valid :data "exp.other.data") "data namespace must start with")))

(t/deftest parse-reads-marker-and-renders
  (let [manifest (manifest/parse "id: joins\nmarker: true\nrenders: true\n")]
    (t/is (true? (:marker manifest)))
    (t/is (true? (:renders manifest)))))

(t/deftest marker-and-renders-are-off-by-default
  (let [manifest (manifest/parse "id: joins\n")]
    (t/is (false? (:marker manifest)))
    (t/is (false? (:renders manifest)))))

(t/deftest marker-and-renders-are-true-or-false
  (t/is (problems-mention? (assoc valid :marker "yes") "marker must be true or false"))
  (t/is (problems-mention? (assoc valid :renders 1) "renders must be true or false")))

(t/deftest parse-reads-the-wasm-opens
  (t/is (= ["shapes/text.rs::TextContent"]
           (:opens (manifest/parse (str "id: text-on-path\n"
                                        "wasm:\n"
                                        "  opens:\n"
                                        "    - shapes/text.rs::TextContent\n"))))))

(t/deftest an-open-names-a-rust-item
  (t/is (problems-mention? (assoc valid :opens ["app.main/thing"]) "isn't a Rust item")))

(t/deftest parse-reads-the-backend-section
  (let [manifest (manifest/parse (str "id: comment-reactions\n"
                                      "backend:\n"
                                      "  entries: [exp.comment-reactions.rpc]\n"
                                      "  migrations: backend/src/exp/comment_reactions/migrations\n"))]
    (t/is (= ["exp.comment-reactions.rpc"] (:backend-entries manifest)))
    (t/is (= "backend/src/exp/comment_reactions/migrations" (:migrations manifest)))))

(t/deftest backend-entry-namespaces-belong-to-the-experiment
  (t/is (empty? (manifest/get-problems (assoc valid :backend-entries ["exp.viewer-board-link.rpc"])
                                       "viewer-board-link")))
  (t/is (problems-mention? (assoc valid :backend-entries ["app.rpc.commands.other"])
                           "backend entry namespaces must start with exp.viewer-board-link.")))

(t/deftest migrations-live-in-the-experiment-s-backend-folder
  (t/is (empty? (manifest/get-problems (assoc valid :migrations "backend/src/exp/viewer_board_link/migrations")
                                       "viewer-board-link")))
  (t/is (problems-mention? (assoc valid :migrations "backend/src/app/migrations")
                           "backend.migrations must be a folder in backend/src/exp/viewer_board_link/"))
  (t/is (problems-mention? (assoc valid :migrations "backend/src/exp/viewer_board_link/../../app")
                           "backend.migrations must be a folder")))

(t/deftest parse-reads-the-core-prerequisites
  (t/is (= [{:name "AVIF uploads"
             :version "2.21"
             :defined "app.common.media/image-types"
             :holds "image/avif"}]
           (:core-prerequisites
            (manifest/parse (str "id: avif-import\n"
                                 "core-prerequisites:\n"
                                 "  - name: AVIF uploads\n"
                                 "    version: \"2.21\"\n"
                                 "    check:\n"
                                 "      defined: app.common.media/image-types\n"
                                 "      holds: image/avif\n"))))))

(def ^:private prerequisite
  {:name "AVIF uploads" :version "2.21" :defined "app.common.media/image-types" :holds "image/avif"})

(t/deftest a-core-prerequisite-names-a-version-and-a-core-var
  (t/is (empty? (manifest/get-problems (assoc valid :core-prerequisites [prerequisite]) "viewer-board-link")))
  (t/is (empty? (manifest/get-problems (assoc valid :core-prerequisites [(dissoc prerequisite :holds)])
                                       "viewer-board-link")))
  (t/is (problems-mention? (assoc valid :core-prerequisites [(dissoc prerequisite :name)]) "needs a name"))
  (t/is (problems-mention? (assoc valid :core-prerequisites [(dissoc prerequisite :version)])
                           "needs the core version"))
  (t/is (problems-mention? (assoc valid :core-prerequisites [(assoc prerequisite :defined "image-types")])
                           "check.defined must be a qualified name")))

(t/deftest parse-reads-the-plugin-types-and-mcp-tools
  (let [manifest (manifest/parse (str "id: notes-in-plugins\n"
                                      "plugin:\n"
                                      "  entry: exp.notes-in-plugins.plugin\n"
                                      "  types: plugin/notes.d.ts\n"
                                      "mcp:\n"
                                      "  tools: mcp/tools\n"))]
    (t/is (= "exp.notes-in-plugins.plugin" (:plugin-entry manifest)))
    (t/is (= "plugin/notes.d.ts" (:plugin-types manifest)))
    (t/is (= "mcp/tools" (:mcp-tools manifest)))))

(t/deftest plugin-types-and-mcp-tools-live-in-their-folders
  (t/is (empty? (manifest/get-problems (assoc valid :plugin-types "plugin/a.d.ts" :mcp-tools "mcp/tools")
                                       "viewer-board-link")))
  (t/is (problems-mention? (assoc valid :plugin-types "plugin/a.ts") "plugin.types must be a .d.ts file"))
  (t/is (problems-mention? (assoc valid :mcp-tools "tools") "mcp.tools must be a folder in mcp/"))
  (t/is (empty? (manifest/get-problems (assoc valid :plugin-entry "exp.viewer-board-link.plugin")
                                       "viewer-board-link")))
  (t/is (problems-mention? (assoc valid :plugin-entry "exp.other.plugin")
                           "plugin.entry must start with exp.viewer-board-link.")))

(t/deftest core-commit-is-read
  (t/is (= "0123abc" (:core-commit (manifest/parse "id: x\ncore-commit: \"0123abc\"\n")))))

(t/deftest core-commit-must-be-a-commit-id
  (t/is (empty? (manifest/get-problems (assoc valid :core-commit "0123abc") "viewer-board-link")))
  (t/is (problems-mention? (assoc valid :core-commit "main") "core-commit")))

(t/deftest npm-packages-and-bundles-are-read
  (let [parsed (manifest/parse (str "id: x\nfrontend:\n  npm:\n    lottie-web: \"5.12.2\"\n    \"@scope/pkg\": \"1.0.0\"\n"
                                    "  bundles:\n    - name: lottie\n      entry: lottie-web/build/player/lottie.js\n"))]
    (t/is (= {"@scope/pkg" "1.0.0" "lottie-web" "5.12.2"} (:npm parsed)))
    (t/is (= [{:name "lottie" :entry "lottie-web/build/player/lottie.js"}] (:bundles parsed)))))

(t/deftest an-entry-names-its-package
  (t/is (= "lottie-web" (manifest/get-entry-package "lottie-web/build/player/lottie.js")))
  (t/is (= "@scope/pkg" (manifest/get-entry-package "@scope/pkg/index.js")))
  (t/is (= "uqr" (manifest/get-entry-package "uqr")))
  (t/is (nil? (manifest/get-entry-package nil))))

(t/deftest a-bundle-comes-from-a-listed-package
  (let [with-npm (assoc valid :npm {"lottie-web" "5.12.2"})]
    (t/is (empty? (manifest/get-problems (assoc with-npm :bundles [{:name "lottie" :entry "lottie-web/build/player/lottie.js"}])
                                         "viewer-board-link")))
    (t/is (problems-mention? (assoc with-npm :bundles [{:name "gif" :entry "gifenc/index.js"}]) "frontend.bundles entry"))
    (t/is (problems-mention? (assoc with-npm :bundles [{:name "Lottie" :entry "lottie-web"}]) "frontend.bundles name"))
    (t/is (problems-mention? (assoc with-npm :bundles [{:name "a" :entry "lottie-web"} {:name "a" :entry "lottie-web"}])
                             "must be unique"))))
