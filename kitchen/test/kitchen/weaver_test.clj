;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.weaver-test
  (:require
   [clojure.data.json :as json]
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.helpers :as h]
   [kitchen.manifest :as manifest]
   [kitchen.override :as override]
   [kitchen.rust :as rust]
   [kitchen.weaver :as weaver]))

(defn- text-of
  [result path]
  (some-> (get-in result [:files path]) h/to-text))

(defn- with-files
  "The hello-kitchen fixture with extra text files."
  [files]
  (update (h/hello-kitchen) :files merge (h/text-files files)))

(defn- problems-of
  [result id]
  (some #(when (= id (:id %)) (:problems %)) (:excluded result)))

(t/deftest weave-without-experiments-keeps-core
  (let [result (weaver/weave h/core-files [])]
    (t/is (= [] (:included result)))
    (t/is (= "(ns app.main)\n" (text-of result "frontend/src/app/main.cljs")))
    (t/is (= "(ns app.common.data)\n" (text-of result "common/src/app/common/data.cljc")))
    (t/is (str/includes? (text-of result "common/src/app/common/kitchen/installed.cljc")
                         "(def experiments\n  [])"))))

(t/deftest weave-adds-the-experiment-sources
  (let [result (weaver/weave h/core-files [(h/hello-kitchen)])]
    (t/is (= ["hello-kitchen"] (:included result)))
    (t/is (str/includes? (text-of result "frontend/src/exp/hello_kitchen/settings.cljs")
                         "(ns exp.hello-kitchen.settings"))))

(t/deftest weave-leaves-out-files-that-are-not-frontend-sources
  (let [result (weaver/weave h/core-files [(h/hello-kitchen)])]
    (t/is (nil? (get-in result [:files "experiment.yaml"])))))

(t/deftest weave-lists-the-experiment-as-installed
  (let [result (weaver/weave h/core-files [(h/hello-kitchen)])]
    (t/is (str/includes? (text-of result "common/src/app/common/kitchen/installed.cljc")
                         "{:id :hello-kitchen"))))

(t/deftest weave-registers-the-entry-in-its-area-only
  (let [result (weaver/weave h/core-files [(h/hello-kitchen)])]
    (t/is (str/includes? (text-of result "frontend/src/app/kitchen/registry/settings.cljs")
                         "[exp.hello-kitchen.settings]"))
    (t/is (not (str/includes? (text-of result "frontend/src/app/kitchen/registry/viewer.cljs")
                              "hello-kitchen")))))

(t/deftest weave-appends-the-experiment-translations
  (let [catalog (text-of (weaver/weave h/core-files [(h/hello-kitchen)])
                         "frontend/translations/en.po")]
    (t/is (str/includes? catalog "msgid \"labels.ok\""))
    (t/is (str/includes? catalog "msgid \"exp.hello-kitchen.greeting\""))))

(t/deftest experiment-with-a-file-outside-its-folder-is-left-out
  (let [result (weaver/weave h/core-files
                             [(with-files {"frontend/src/app/main/ui/viewer.cljs" "(ns app.main.ui.viewer)"})])]
    (t/is (= [] (:included result)))
    (t/is (some #(str/includes? % "outside frontend/src/exp/hello_kitchen/")
                (problems-of result "hello-kitchen")))))

(t/deftest experiment-with-a-core-translation-key-is-left-out
  (let [result (weaver/weave h/core-files
                             [(with-files {"frontend/translations/en.po" "msgid \"labels.ok\"\nmsgstr \"Hijacked\"\n"})])]
    (t/is (= [] (:included result)))
    (t/is (= "msgid \"\"\nmsgstr \"\"\n\"Language: en\\n\"\n\nmsgid \"labels.ok\"\nmsgstr \"OK\"\n"
             (text-of result "frontend/translations/en.po")))))

(t/deftest experiment-with-a-language-core-lacks-is-left-out
  (let [result (weaver/weave h/core-files
                             [(with-files {"frontend/translations/xx.po" "msgid \"exp.hello-kitchen.a\"\nmsgstr \"A\"\n"})])]
    (t/is (some #(str/includes? % "no core catalog") (problems-of result "hello-kitchen")))))

(t/deftest experiment-without-its-entry-namespace-is-left-out
  (let [experiment (update (h/hello-kitchen) :files dissoc "frontend/src/exp/hello_kitchen/settings.cljs")
        result     (weaver/weave h/core-files [experiment])]
    (t/is (some #(str/includes? % "has no source file") (problems-of result "hello-kitchen")))))

(t/deftest experiment-whose-entry-lacks-a-contribution-is-left-out
  (let [path       "frontend/src/exp/hello_kitchen/settings.cljs"
        experiment (update-in (h/hello-kitchen) [:files path]
                              #(-> (String. ^bytes % "UTF-8")
                                   (str/replace "(def contribution" "(def other")
                                   (.getBytes "UTF-8")))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (= [] (:included result)))
    (t/is (some #(str/includes? % "exp.hello-kitchen.settings doesn't define contribution")
                (problems-of result "hello-kitchen")))))

(t/deftest experiment-without-manifest-is-left-out
  (let [experiment (update (h/hello-kitchen) :files dissoc "experiment.yaml")
        result     (weaver/weave h/core-files [experiment])]
    (t/is (= ["experiment.yaml is missing"] (problems-of result "hello-kitchen")))))

(t/deftest experiment-read-with-problems-is-left-out
  (let [result (weaver/weave h/core-files [{:id "hello-kitchen" :files {} :problems ["can't read it"]}])]
    (t/is (= ["can't read it"] (problems-of result "hello-kitchen")))))

(t/deftest a-bad-experiment-does-not-keep-the-others-out
  (let [broken (-> (h/hello-kitchen)
                   (assoc :id "broken")
                   (update :files dissoc "experiment.yaml"))
        result (weaver/weave h/core-files [broken (h/hello-kitchen)])]
    (t/is (= ["hello-kitchen"] (:included result)))
    (t/is (= ["broken"] (map :id (:excluded result))))))

(t/deftest an-id-listed-twice-keeps-the-first
  (let [result (weaver/weave h/core-files [(h/hello-kitchen) (h/hello-kitchen)])]
    (t/is (= ["hello-kitchen"] (:included result)))
    (t/is (some #(str/includes? % "listed twice") (problems-of result "hello-kitchen")))))

;; ---- Requires

(defn- requiring
  "A copy of hello-kitchen named `id` that requires `required`."
  [id required]
  (-> (h/hello-kitchen)
      (assoc :id id)
      (update :files
              (fn [files]
                (-> files
                    (dissoc "frontend/src/exp/hello_kitchen/settings.cljs" "frontend/translations/en.po")
                    (assoc "experiment.yaml"
                           (h/to-bytes (str "id: " id "\n"
                                            "name: Requiring\n"
                                            "description: Requires another experiment.\n"
                                            "variants:\n"
                                            "  - id: default\n"
                                            "    name: Default\n"
                                            "requires: [" required "]\n"))))))))

(t/deftest experiment-requiring-one-in-the-build-is-included
  (let [result (weaver/weave h/core-files [(requiring "notes-list" "hello-kitchen") (h/hello-kitchen)])]
    (t/is (= ["notes-list" "hello-kitchen"] (:included result)))
    (t/is (str/includes? (text-of result "common/src/app/common/kitchen/installed.cljc")
                         ":requires [:hello-kitchen]"))))

(t/deftest experiment-requiring-one-not-in-the-registry-is-left-out
  (let [result (weaver/weave h/core-files [(requiring "notes-list" "shape-notes")])]
    (t/is (= [] (:included result)))
    (t/is (= ["it requires shape-notes, which is not in the build"]
             (problems-of result "notes-list")))))

(t/deftest the-installed-namespace-describes-the-experiments-left-out
  (let [result (weaver/weave h/core-files [(requiring "notes-list" "shape-notes")])]
    (t/is (str/includes? (text-of result "common/src/app/common/kitchen/installed.cljc")
                         "(def left-out\n  [{:id :notes-list :name \"Requiring\" :requires [:shape-notes]}])"))))

(t/deftest experiments-requiring-a-left-out-one-are-left-out-in-turn
  (let [broken (-> (h/hello-kitchen) (update :files dissoc "experiment.yaml"))
        result (weaver/weave h/core-files [broken
                                           (requiring "notes-list" "hello-kitchen")
                                           (requiring "notes-panel" "notes-list")])]
    (t/is (= [] (:included result)))
    (t/is (= ["hello-kitchen" "notes-list" "notes-panel"] (map :id (:excluded result))))))

;; ---- Overrides

(defn- header-hash
  []
  (:hash (override/inspect h/viewer-header "header*")))

(defn- board-link
  "An experiment that overrides the fake core `header*`."
  ([id] (board-link id (header-hash)))
  ([id hash]
   {:id id
    :files (h/text-files
            {"experiment.yaml"
             (str "id: " id "\n"
                  "name: Board link\n"
                  "description: Adds a link to the header.\n"
                  "variants:\n"
                  "  - id: default\n"
                  "    name: Default\n"
                  "overrides:\n"
                  "  - target: app.main.ui.viewer.header/header*\n"
                  "    with: exp." id ".viewer/header*\n"
                  "    hash: \"" hash "\"\n")
             (str "frontend/src/exp/" (str/replace id "-" "_") "/viewer.cljs")
             (str "(ns exp." id ".viewer)\n")})}))

(def ^:private header-path
  "frontend/src/app/main/ui/viewer/header.cljs")

(t/deftest an-override-rewrites-the-core-form
  (let [result (weaver/weave h/core-files [(board-link "board-link")])
        header (text-of result header-path)]
    (t/is (= ["board-link"] (:included result)))
    (t/is (str/includes? header "(mf/defc header--core*"))
    (t/is (str/includes? header "[:board-link exp.board-link.viewer/header*]"))
    (t/is (str/includes? header "[exp.board-link.viewer]"))))

(defn- with-fragment
  "An experiment that overrides `header*` with a definition its fragment
  adds to the core namespace."
  [fragment-body]
  {:id "motion"
   :files (h/text-files
           {"experiment.yaml"
            (str "id: motion\n"
                 "name: Motion\n"
                 "description: Animates.\n"
                 "variants:\n"
                 "  - id: default\n"
                 "    name: Default\n"
                 "overrides:\n"
                 "  - target: app.main.ui.viewer.header/header*\n"
                 "    with: app.main.ui.viewer.header/header--motion*\n"
                 "    hash: \"" (header-hash) "\"\n")
            (str "fragments/" header-path)
            (str "(ns app.main.ui.viewer.header\n"
                 "  (:require\n"
                 "   [app.common.data :as d]))\n\n"
                 fragment-body)})})

(t/deftest a-fragment-holds-an-override-in-the-core-namespace
  (let [result (weaver/weave h/core-files [(with-fragment "(mf/defc header--motion*\n  [{:keys [page]}]\n  [:h1 (get-title page)])\n")])
        header (text-of result header-path)]
    (t/is (= ["motion"] (:included result)))
    (t/is (str/includes? header "(declare header* header--motion*)"))
    (t/is (str/includes? header "[:motion (var header--motion*)]"))
    (t/is (str/includes? header "[app.common.data :as d]"))
    (t/is (not (str/includes? header "[app.main.ui.viewer.header]")))
    (t/is (str/ends-with? header "(mf/defc header--motion*\n  [{:keys [page]}]\n  [:h1 (get-title page)])\n"))
    (t/is (nil? (get-in result [:files (str "fragments/" header-path)])))))

(t/deftest a-fragment-that-redefines-core-is-left-out
  (let [result (weaver/weave h/core-files [(with-fragment "(defn header--motion* [] nil)\n(def zoom-levels [3])\n")])]
    (t/is (= [] (:included result)))
    (t/is (= ["fragments/frontend/src/app/main/ui/viewer/header.cljs defines zoom-levels, which core defines"]
             (:problems (first (:excluded result)))))))

(t/deftest overrides-of-one-form-chain-in-registry-order
  (let [header (text-of (weaver/weave h/core-files [(board-link "zeta") (board-link "alpha")])
                        header-path)]
    (t/is (str/includes? header (str "[[:zeta exp.zeta.viewer/header*]\n"
                                     "   [:alpha exp.alpha.viewer/header*]]")))))

(t/deftest an-override-with-a-stale-hash-is-left-out
  (let [result (weaver/weave h/core-files [(board-link "board-link" (apply str (repeat 64 "0")))])]
    (t/is (= [] (:included result)))
    (t/is (some #(str/includes? % "changed in core") (problems-of result "board-link")))
    (t/is (= h/viewer-header (text-of result header-path)))))

(t/deftest a-stale-override-does-not-keep-the-others-out
  (let [result (weaver/weave h/core-files [(board-link "stale" (apply str (repeat 64 "0")))
                                           (board-link "board-link")])]
    (t/is (= ["board-link"] (:included result)))
    (t/is (not (str/includes? (text-of result header-path) "stale")))))

(t/deftest an-override-of-a-missing-form-is-left-out
  (let [experiment (update-in (board-link "board-link") [:files "experiment.yaml"]
                              #(-> (h/to-text %)
                                   (str/replace "header/header*" "header/footer*")
                                   (h/to-bytes)))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (some #(str/includes? % "is not defined in core") (problems-of result "board-link")))))

(t/deftest an-override-of-a-plain-def-is-left-out
  (let [experiment (update-in (board-link "board-link") [:files "experiment.yaml"]
                              #(-> (h/to-text %)
                                   (str/replace "header/header*" "header/zoom-levels")
                                   (h/to-bytes)))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (some #(str/includes? % "is not a defn, defn- or mf/defc") (problems-of result "board-link")))))

(t/deftest an-override-without-its-namespace-is-left-out
  (let [experiment (update (board-link "board-link") :files dissoc "frontend/src/exp/board_link/viewer.cljs")
        result     (weaver/weave h/core-files [experiment])]
    (t/is (some #(str/includes? % "has no source file") (problems-of result "board-link")))))

(t/deftest a-stale-override-only-warns-in-development
  (let [result (weaver/weave h/core-files
                             [(board-link "board-link" (apply str (repeat 64 "0")))]
                             {:hashes :warn})]
    (t/is (= ["board-link"] (:included result)))
    (t/is (= ["board-link"] (map :id (:warnings result))))
    (t/is (str/includes? (text-of result header-path) "(mf/defc header--core*"))))

(t/deftest a-current-override-has-no-warnings-in-development
  (t/is (= [] (:warnings (weaver/weave h/core-files [(board-link "board-link")] {:hashes :warn})))))

;; ---- Common and backend

(defn- with-data
  "An experiment named `id` with a data namespace whose source is
  `data-source`."
  [id data-source]
  {:id id
   :files (h/text-files
           {"experiment.yaml"
            (str "id: " id "\n"
                 "name: Notes\n"
                 "description: Adds notes.\n"
                 "variants:\n"
                 "  - id: default\n"
                 "    name: Default\n"
                 "common:\n"
                 "  data: exp." id ".data\n")
            (str "common/src/exp/" (str/replace id "-" "_") "/data.cljc")
            data-source})})

(def ^:private notes-data
  (str "(ns exp.notes.data\n"
       "  (:require\n"
       "   [app.common.schema :as sm]))\n"
       "\n"
       "(def contribution\n"
       "  {:shape-attrs {:exp.notes/note {:schema :string}}})\n"))

(def ^:private changes-path
  "common/src/app/common/files/changes.cljc")

(t/deftest weave-copies-backend-sources
  (t/is (= "(ns app.main)\n" (text-of (weaver/weave h/core-files []) "backend/src/app/main.clj"))))

(t/deftest weave-adds-common-experiment-sources
  (let [result (weaver/weave h/core-files [(with-data "notes" notes-data)])]
    (t/is (= ["notes"] (:included result)))
    (t/is (= notes-data (text-of result "common/src/exp/notes/data.cljc")))))

(t/deftest weave-lists-the-data-namespaces
  (let [data (text-of (weaver/weave h/core-files [(with-data "notes" notes-data)])
                      "common/src/app/common/kitchen/data.cljc")]
    (t/is (str/includes? data "[exp.notes.data]"))
    (t/is (str/includes? data ":data exp.notes.data/contribution"))))

(t/deftest weave-writes-a-conformance-suite-for-data-experiments
  (let [result (weaver/weave h/core-files [(with-data "notes" notes-data) (h/hello-kitchen)])
        suites (filter #(str/starts-with? % "common/test/kitchen_conformance/") (keys (:files result)))]
    (t/is (= ["common/test/kitchen_conformance/notes_test.cljc"] suites))
    (t/is (str/includes? (text-of result (first suites)) "(conformance/check-shape-attrs :notes)"))))

(t/deftest weave-opens-the-sets-for-data-experiments
  (let [result  (weaver/weave h/core-files [(with-data "notes" notes-data)])
        changes (text-of result changes-path)]
    (t/is (str/includes? changes "(def schema:change--core"))
    (t/is (str/includes? changes "(def schema:change\n  (app.common.kitchen.open/extend-change-schema schema:change--core))"))
    (t/is (str/includes? changes "(def ^:private token-values-kept-attrs\n  (app.common.kitchen.open/extend-token-kept-attrs token-values-kept-attrs--core))"))
    ;; Core dispatches on `[data change libraries]`
    (t/is (str/includes? changes "(defmethod process-change :default\n  [data change _libraries]"))
    (t/is (str/includes? changes "[app.common.kitchen.open]"))
    (t/is (str/includes? (text-of result "common/src/app/common/types/component.cljc")
                         "(app.common.kitchen.open/extend-sync-attrs sync-attrs--core)"))
    (t/is (str/includes? (text-of result "common/src/app/common/types/text.cljc")
                         "(app.common.kitchen.open/extend-text-attrs :span text-node-attrs--core)"))
    (t/is (str/includes? (text-of result "common/src/app/common/types/shape.cljc")
                         "(def shape-types\n  (app.common.kitchen.open/extend-shape-types shape-types--core))"))
    (t/is (str/includes? (text-of result "common/src/app/common/types/shape.cljc")
                         "(def ^:private schema:type-attrs\n  (app.common.kitchen.open/extend-type-attrs schema:type-attrs--core))"))
    (t/is (str/includes? (text-of result "common/src/app/common/types/shape.cljc")
                         "(app.common.kitchen.open/extend-shape-schema schema:shape-attrs--core [ctsl/schema:layout-child-attrs"))
    (t/is (str/includes? (text-of result "common/src/app/common/types/fills.cljc")
                         "(def schema:fill-attrs\n  (app.common.kitchen.open/extend-fill-schema schema:fill-attrs--core))"))
    (t/is (str/includes? (text-of result "common/src/app/common/types/fills/impl.cljc")
                         "(def fill-flag-attrs\n  (app.common.kitchen.open/extend-fill-flag-attrs fill-flag-attrs--core))"))
    (t/is (str/includes? (text-of result "frontend/src/app/main/data/workspace/colors.cljs")
                         "(app.common.kitchen.open/extend-assoc-shape-fill assoc-shape-fill--core)"))
    (t/is (str/includes? (text-of result "common/src/app/common/types/shape/attrs.cljc")
                         "(app.common.kitchen.open/extend-type-table editable-attrs--core :editable-attrs)"))
    (t/is (str/includes? (text-of result "frontend/src/app/main/ui/workspace/sidebar/options/shapes/multiple.cljs")
                         "(app.common.kitchen.open/extend-type-table type->read-mode--core :read-mode)"))
    (t/is (str/includes? (text-of result "common/src/app/common/types/file.cljc")
                         "(def absorb-assets\n  (app.common.kitchen.assets/extend-absorb-assets absorb-assets--core))"))
    (t/is (str/includes? (text-of result "common/src/app/common/logic/libraries.cljc")
                         "(app.common.kitchen.asset-sync/extend-sync-file-changes generate-sync-file-changes--core)"))
    (t/is (str/includes? (text-of result "backend/src/app/rpc/commands/files_update.clj")
                         "(def ^:private library-change?\n  (app.common.kitchen.assets/extend-library-change library-change?--core))"))
    (t/is (str/includes? (text-of result "frontend/src/app/main/data/workspace/libraries.cljs")
                         "(app.common.kitchen.assets/extend-asset-type-keys valid-asset-types--core)"))
    (let [binfile (text-of result "backend/src/app/binfile/v3.clj")]
      (t/is (str/includes? binfile "[app.binfile.kitchen]"))
      (t/is (not (str/includes? binfile "[app.common.kitchen.open]")))
      (t/is (str/includes? binfile "(def ^:private export-file\n  (app.binfile.kitchen/extend-export-file export-file--core write-entry!))"))
      (t/is (str/includes? binfile "(app.binfile.kitchen/extend-read-file-data read-file-data--core get-zip-entry* read-entry)")))
    (doseq [[path name] [["common/src/app/common/types/path/shape_to_path.cljc" "dissoc-attrs"]
                         ["frontend/src/app/main/data/workspace/path/shapes_to_path.cljs" "dissoc-attrs"]
                         ["frontend/src/app/main/data/workspace/modifiers.cljs" "transform-attrs"]]]
      (t/is (str/includes? (text-of result path)
                           (str "(def ^:private " name "\n  (app.common.kitchen.open/extend-geometry-attrs " name "--core))"))
            path))))

(t/deftest weave-opens-the-token-sets-for-data-experiments
  (let [result (weaver/weave h/core-files [(with-data "notes" notes-data)])
        token  (text-of result "common/src/app/common/types/token.cljc")]
    (t/is (str/includes? token "(def token-type->dtcg-token-type\n  (app.common.kitchen.open/extend-token-types token-type->dtcg-token-type--core))\n\n(def token-types"))
    (t/is (str/includes? token "(app.common.kitchen.open/extend-applied-tokens-schema schema:applied-tokens--core schema:token-name)"))
    (t/is (str/includes? token "(declare shape-attr->token-attrs*)"))
    (t/is (str/includes? token "(def ^:private shape-attr->token-attrs*\n  (app.common.kitchen.open/extend-shape-attr->token-attrs shape-attr->token-attrs--core*))"))
    (t/is (str/includes? token "(app.common.kitchen.open/extend-shape-type->attributes shape-type->attributes--core)"))
    (t/is (str/includes? token "(app.common.kitchen.open/extend-tokens-by-input tokens-by-input--core)"))
    (t/is (str/includes? token "(app.common.kitchen.open/extend-token-attr-keys all-keys--core)"))
    (t/is (str/includes? (text-of result "frontend/src/app/main/data/tokenscript.cljs")
                         "(def ^:private convert-value\n  (app.common.kitchen.open/extend-token-convert convert-value--core symbol->value))"))
    (t/is (str/includes? (text-of result "frontend/src/app/main/data/style_dictionary.cljs")
                         "(app.common.kitchen.open/extend-token-parse parse-atomic-typography-value--core (fn [value] (wte/error-with-value :error.style-dictionary/invalid-token-value value)))"))))

(t/deftest weave-opens-the-interaction-sets-for-data-experiments
  (let [result       (weaver/weave h/core-files [(with-data "notes" notes-data)])
        interactions (text-of result "common/src/app/common/types/shape/interactions.cljc")]
    (t/is (str/includes? interactions "(def action-types\n  (app.common.kitchen.open/extend-action-types action-types--core))"))
    (t/is (str/includes? interactions "(app.common.kitchen.open/extend-animation-schema schema:animation--core)"))
    (t/is (str/includes? interactions "(app.common.kitchen.open/extend-interaction-schema schema:interaction--core event-types)"))
    (t/is (str/includes? interactions "(app.common.kitchen.open/extend-set-action-type set-action-type--core (fn [action-type animation-type] (allowed-animation? action-type animation-type)))"))
    (t/is (str/includes? interactions "(def has-animation?\n  (app.common.kitchen.open/extend-has-animation has-animation?--core))"))
    (t/is (str/includes? interactions "(app.common.kitchen.open/extend-allowed-animation allowed-animation?--core)"))
    (t/is (str/includes? interactions "(app.common.kitchen.open/extend-set-animation-type set-animation-type--core)"))))

(t/deftest weave-opens-the-media-references-for-data-experiments
  (let [helpers (text-of (weaver/weave h/core-files [(with-data "notes" notes-data)])
                         "common/src/app/common/files/helpers.cljc")]
    (t/is (str/includes? helpers "(def collect-used-media\n  (app.common.kitchen.open/extend-collect-used-media collect-used-media--core))"))
    (t/is (str/includes? helpers "(def relink-refs\n  (app.common.kitchen.open/extend-relink-refs relink-refs--core))"))))

(t/deftest weave-keeps-core-sets-closed-without-data-experiments
  (let [result (weaver/weave h/core-files [(h/hello-kitchen)])]
    (t/is (= h/changes (text-of result changes-path)))))

(t/deftest weave-opens-the-sets-for-marker-experiments
  (let [marker (update (h/hello-kitchen) :files update "experiment.yaml"
                       #(h/to-bytes (str (h/to-text %) "marker: true\n")))
        result (weaver/weave h/core-files [marker])]
    (t/is (= ["hello-kitchen"] (:included result)))
    (t/is (str/includes? (text-of result changes-path) "(defmethod process-change :default"))
    (t/is (str/includes? (text-of result "common/src/app/common/kitchen/installed.cljc") ":marker true"))))

(t/deftest data-namespace-with-a-core-require-is-left-out
  (let [source (str/replace notes-data "[app.common.schema :as sm]" "[app.common.files.changes :as ch]")
        result (weaver/weave h/core-files [(with-data "notes" source)])]
    (t/is (= [] (:included result)))
    (t/is (= ["data namespace exp.notes.data can't require app.common.files.changes"]
             (problems-of result "notes")))))

(t/deftest data-namespace-may-require-its-own-namespaces
  (let [source     (str/replace notes-data "[app.common.schema :as sm]" "[exp.notes.schemas :as schemas]")
        experiment (update (with-data "notes" source) :files merge
                           (h/text-files {"common/src/exp/notes/schemas.cljc"
                                          "(ns exp.notes.schemas\n  (:require\n   [app.main.store :as st]))\n"}))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (= ["data namespace exp.notes.schemas can't require app.main.store"]
             (problems-of result "notes")))))

(t/deftest data-namespace-without-a-source-is-left-out
  (let [experiment (update (with-data "notes" notes-data) :files dissoc "common/src/exp/notes/data.cljc")
        result     (weaver/weave h/core-files [experiment])]
    (t/is (= ["data namespace exp.notes.data has no common/src/exp/notes/data.cljc"]
             (problems-of result "notes")))))

(t/deftest data-namespace-without-a-contribution-is-left-out
  (let [source     (str/replace notes-data "(def contribution" "(def other")
        result     (weaver/weave h/core-files [(with-data "notes" source)])]
    (t/is (= ["data namespace exp.notes.data doesn't define contribution"]
             (problems-of result "notes")))))

(t/deftest experiment-files-in-another-experiment-folder-are-left-out
  (let [experiment (update (with-data "notes" notes-data) :files merge
                           (h/text-files {"backend/src/exp/other/rpc.clj" "(ns exp.other.rpc)\n"}))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (some #(str/includes? % "backend/src/exp/other/rpc.clj is outside") (problems-of result "notes")))))

(t/deftest weave-adds-the-experiment-common-tests
  (let [test-path  "common/test/exp/notes/data_test.cljc"
        experiment (update (with-data "notes" notes-data) :files merge
                           (h/text-files {test-path "(ns exp.notes.data-test)\n"}))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (= ["notes"] (:included result)))
    (t/is (= "(ns exp.notes.data-test)\n" (text-of result test-path)))))

(t/deftest weave-adds-the-experiment-backend-tests
  (let [test-path  "backend/test/exp/notes/rpc_test.clj"
        experiment (update (with-data "notes" notes-data) :files merge
                           (h/text-files {test-path "(ns exp.notes.rpc-test)\n"}))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (= ["notes"] (:included result)))
    (t/is (= "(ns exp.notes.rpc-test)\n" (text-of result test-path)))))

(t/deftest experiment-tests-elsewhere-are-left-out
  (let [experiment (update (with-data "notes" notes-data) :files merge
                           (h/text-files {"exporter/test/exp/notes/export_test.cljs" "(ns exp.notes.export-test)\n"}))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (some #(str/includes? % "exporter/test/exp/notes/export_test.cljs is outside") (problems-of result "notes")))))

(t/deftest an-override-of-a-common-function-uses-the-common-runtime
  (let [hash       (:hash (override/inspect h/common-helpers "get-name"))
        experiment {:id "names"
                    :files (h/text-files
                            {"experiment.yaml"
                             (str "id: names\nname: Names\ndescription: Names.\n"
                                  "variants:\n  - id: default\n    name: Default\n"
                                  "overrides:\n"
                                  "  - target: app.common.files.helpers/get-name\n"
                                  "    with: exp.names.helpers/get-name\n"
                                  "    hash: \"" hash "\"\n")
                             "common/src/exp/names/helpers.cljc" "(ns exp.names.helpers)\n"})}
        result     (weaver/weave h/core-files [experiment])
        helpers    (text-of result "common/src/app/common/files/helpers.cljc")]
    (t/is (= ["names"] (:included result)))
    (t/is (str/includes? helpers "(app.common.kitchen.runtime/call-override get-name--overrides get-name--core args)"))
    (t/is (str/includes? helpers "[app.common.kitchen.runtime]"))
    (t/is (not (str/includes? helpers "app.kitchen.runtime")))))

;; ---- Rust

(defn- rust-hash
  [target]
  (let [sources (rust/get-sources (update-vals h/core-files h/to-text))]
    (get-in (rust/get-hashes sources [target]) [target :hash])))

(defn- rust-experiment
  "An experiment named `id` that overrides `sort_z_index` in the
  renderer, with `hash` as the manifest's, and Rust `files` of its own."
  ([id]
   (rust-experiment id (rust-hash "render.rs::sort_z_index")))
  ([id hash]
   (rust-experiment id hash {(str "render-wasm/src/exp/" (str/replace id "-" "_") "/mod.rs")
                             "pub fn sort_z_index(ids: Vec<u32>, next: fn(Vec<u32>) -> Vec<u32>, _: u8) -> Vec<u32> {\n    next(ids)\n}\n"}))
  ([id hash files]
   {:id id
    :files (h/text-files
            (merge {"experiment.yaml"
                    (str "id: " id "\nname: Rust\ndescription: Changes the renderer.\n"
                         "variants:\n  - id: default\n    name: Default\n"
                         "overrides:\n"
                         "  - target: render.rs::sort_z_index\n"
                         "    with: crate::exp::" (str/replace id "-" "_") "::sort_z_index\n"
                         "    hash: \"" hash "\"\n")}
                   files))}))

(t/deftest weave-marks-a-rust-target-with-its-version
  (let [result (weaver/weave h/core-files [(rust-experiment "z-order")])]
    (t/is (= ["z-order"] (:included result)))
    (t/is (str/includes? (text-of result "render-wasm/src/render.rs")
                         (str "#[macros::overridable(target = \"render.rs::sort_z_index\", "
                              "versions(0 => crate::exp::z_order::sort_z_index))]\n"
                              "pub(crate) fn sort_z_index(")))))

(t/deftest a-rust-fragment-holds-a-version-in-the-target-module
  (let [experiment (-> (rust-experiment "motion" (rust-hash "render.rs::sort_z_index")
                                        {"fragments/render-wasm/src/render.rs"
                                         "fn sort_z_index_motion(ids: Vec<u32>, _next: fn(Vec<u32>) -> Vec<u32>, _variant: u8) -> Vec<u32> {\n    ids\n}\n"})
                       (update-in [:files "experiment.yaml"]
                                  #(-> (h/to-text %)
                                       (str/replace "crate::exp::motion::sort_z_index" "crate::render::sort_z_index_motion")
                                       (h/to-bytes))))
        result     (weaver/weave h/core-files [experiment])
        render     (text-of result "render-wasm/src/render.rs")]
    (t/is (= ["motion"] (:included result)))
    (t/is (str/includes? render "versions(0 => crate::render::sort_z_index_motion))]"))
    (t/is (str/ends-with? render (str "// ---- Added by the experiment motion\n\n"
                                      "fn sort_z_index_motion(ids: Vec<u32>, _next: fn(Vec<u32>) -> Vec<u32>, _variant: u8) -> Vec<u32> {\n    ids\n}\n")))))

(t/deftest weave-declares-the-experiment-rust-modules
  (let [result (weaver/weave h/core-files [(rust-experiment "z-order")])]
    (t/is (= "mod kitchen;\nmod exp;\npub(crate) mod render;\nmod shapes;\n"
             (text-of result "render-wasm/src/main.rs")))
    (t/is (str/includes? (text-of result "render-wasm/src/exp/mod.rs") "pub(crate) mod z_order;\n"))
    (t/is (some? (text-of result "render-wasm/src/exp/z_order/mod.rs")))))

(t/deftest the-rust-modules-are-declared-as-rustfmt-sorts-them
  (t/is (str/includes? (rust/generate-mod ["z-order" "mask-modes"])
                       "pub(crate) mod mask_modes;\npub(crate) mod z_order;\n")))

(t/deftest weave-gives-each-installed-experiment-its-index
  (let [result (weaver/weave h/core-files [(h/hello-kitchen) (rust-experiment "z-order")])]
    (t/is (str/includes? (text-of result "render-wasm/src/kitchen/installed.rs")
                         "pub const HELLO_KITCHEN: u32 = 0;\npub const Z_ORDER: u32 = 1;\n"))
    (t/is (str/includes? (text-of result "render-wasm/src/render.rs")
                         "versions(1 => crate::exp::z_order::sort_z_index)"))))

(t/deftest weave-adds-the-kitchen-field-for-rust-experiments
  (let [result (weaver/weave h/core-files [(rust-experiment "z-order")])]
    (t/is (str/includes? (text-of result "render-wasm/src/shapes.rs")
                         "pub struct Shape { #[allow(dead_code)] pub(crate) kitchen: crate::kitchen::Extension,"))
    (t/is (str/includes? (text-of result "render-wasm/src/shapes.rs")
                         "Self { kitchen: ::core::default::Default::default(), id }"))
    (t/is (str/includes? (text-of result "render-wasm/src/shapes/text.rs")
                         "pub struct TextContent { #[allow(dead_code)] pub(crate) kitchen: crate::kitchen::Extension,"))))

(t/deftest weave-opens-the-items-an-experiment-reads
  (let [experiment (update-in (rust-experiment "z-order") [:files "experiment.yaml"]
                              (fn [yaml]
                                (h/to-bytes (str (h/to-text yaml)
                                                 "wasm:\n  opens:\n    - render.rs::RenderState\n"))))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (str/includes? (text-of result "render-wasm/src/render.rs")
                         "    pub scale: f32,\n    pub(crate) cache: u32,\n"))))

(defn- with-wasm-yaml
  [experiment yaml]
  (update-in experiment [:files "experiment.yaml"]
             (fn [text] (h/to-bytes (str (h/to-text text) yaml)))))

(t/deftest weave-adds-the-kitchen-field-to-the-structs-an-experiment-extends
  (let [experiment (with-wasm-yaml (rust-experiment "z-order") "wasm:\n  extends:\n    - render.rs::RenderState\n")
        result     (weaver/weave h/core-files [experiment experiment])]
    (t/is (str/includes? (text-of result "render-wasm/src/render.rs")
                         "pub struct RenderState { #[allow(dead_code)] pub(crate) kitchen: crate::kitchen::Extension,"))
    (t/is (str/includes? (text-of result "render-wasm/src/shapes.rs")
                         "pub struct Shape { #[allow(dead_code)] pub(crate) kitchen: crate::kitchen::Extension,"))))

(t/deftest an-extended-struct-is-named-as-file-and-struct
  (let [result (weaver/weave h/core-files [(with-wasm-yaml (rust-experiment "z-order")
                                             "wasm:\n  extends:\n    - RenderState\n    - render.rs::RenderState::new\n")])]
    (t/is (= ["wasm.extends: RenderState isn't a Rust struct as file.rs::Name"
              "wasm.extends: render.rs::RenderState::new isn't a Rust struct as file.rs::Name"]
             (problems-of result "z-order")))))

(t/deftest weave-without-rust-experiments-keeps-the-renderer
  (let [result (weaver/weave h/core-files [(h/hello-kitchen)])]
    (t/is (= h/render-rs (text-of result "render-wasm/src/render.rs")))
    (t/is (= "mod kitchen;\nmod render;\nmod shapes;\n" (text-of result "render-wasm/src/main.rs")))
    (t/is (nil? (text-of result "render-wasm/src/exp/mod.rs")))
    (t/is (str/includes? (text-of result "render-wasm/src/kitchen/installed.rs")
                         "pub const HELLO_KITCHEN: u32 = 0;\n"))))

(t/deftest two-experiments-on-one-rust-target-chain-in-registry-order
  (let [result (weaver/weave h/core-files [(rust-experiment "first") (rust-experiment "second")])]
    (t/is (= ["first" "second"] (:included result)))
    (t/is (str/includes? (text-of result "render-wasm/src/render.rs")
                         "versions(0 => crate::exp::first::sort_z_index, 1 => crate::exp::second::sort_z_index)"))))

(t/deftest a-changed-rust-target-leaves-the-experiment-out
  (let [result (weaver/weave h/core-files [(rust-experiment "z-order" (apply str (repeat 64 "0")))])]
    (t/is (= [] (:included result)))
    (t/is (= [(str "override target render.rs::sort_z_index changed in core; its hash is now "
                   (rust-hash "render.rs::sort_z_index"))]
             (problems-of result "z-order")))
    (t/is (= h/render-rs (text-of result "render-wasm/src/render.rs")))))

(t/deftest a-changed-rust-target-only-warns-while-developing
  (let [result (weaver/weave h/core-files [(rust-experiment "z-order" (apply str (repeat 64 "0")))]
                             {:hashes :warn})]
    (t/is (= ["z-order"] (:included result)))
    (t/is (= 1 (count (get-in result [:warnings 0 :warnings]))))))

(t/deftest a-missing-rust-target-leaves-the-experiment-out
  (let [experiment (update (rust-experiment "z-order") :files assoc "experiment.yaml"
                           (h/to-bytes (str "id: z-order\nname: Rust\ndescription: Changes the renderer.\n"
                                            "variants:\n  - id: default\n    name: Default\n"
                                            "overrides:\n"
                                            "  - target: render.rs::RenderState::render_frame\n"
                                            "    with: crate::exp::z_order::render_frame\n"
                                            "    hash: \"" (apply str (repeat 64 "0")) "\"\n")))
        result     (weaver/weave h/core-files [experiment])]
    (t/is (= ["override target render.rs::RenderState::render_frame: render.rs has no RenderState::render_frame"]
             (problems-of result "z-order")))))

(t/deftest rust-without-its-module-file-is-left-out
  (let [result (weaver/weave h/core-files [(rust-experiment "z-order" (rust-hash "render.rs::sort_z_index")
                                                            {"render-wasm/src/exp/z_order/paint.rs" "pub fn paint() {}\n"})])]
    (t/is (= ["render-wasm/src/exp/z_order/mod.rs is missing: it declares the experiment's Rust module"]
             (problems-of result "z-order")))))

(t/deftest rust-exports-must-carry-the-experiment-prefix
  (let [module     "#[no_mangle]\n#[wasm_error]\npub extern \"C\" fn set_skew(x: f32) -> Result<()> {\n    Ok(())\n}\n\n#[no_mangle]\npub extern \"C\" fn exp_z_order_clear() {}\n"
        result     (weaver/weave h/core-files [(rust-experiment "z-order" (rust-hash "render.rs::sort_z_index")
                                                                {"render-wasm/src/exp/z_order/mod.rs" module})])]
    (t/is (= ["render-wasm/src/exp/z_order/mod.rs: export set_skew must start with exp_z_order_"]
             (problems-of result "z-order")))))

(t/deftest rust-outside-the-experiment-module-is-left-out
  (let [result (weaver/weave h/core-files [(rust-experiment "z-order" (rust-hash "render.rs::sort_z_index")
                                                            {"render-wasm/src/exp/z_order/mod.rs" "\n"
                                                             "render-wasm/src/render/extra.rs" "\n"})])]
    (t/is (some #(str/includes? % "render-wasm/src/render/extra.rs is outside") (problems-of result "z-order")))))

;; ---- Feeds

(defn- feed-experiment
  "An experiment that feeds `exp.skew/skew` to the renderer, with
  `files` of its own besides its manifest."
  [files]
  {:id "skew"
   :files (h/text-files
           (merge {"experiment.yaml"
                   (str "id: skew\nname: Skew\ndescription: Skews shapes.\n"
                        "variants:\n  - id: default\n    name: Default\n"
                        "wasm:\n"
                        "  feeds:\n"
                        "    - attr: exp.skew/skew\n"
                        "      with: exp.skew.wasm/feed-skew\n")}
                  files))})

(def ^:private feed-files
  {"common/src/exp/skew/wasm.cljs" "(ns exp.skew.wasm)\n\n(defn feed-skew [value _shape] value)\n"
   "render-wasm/src/exp/skew/mod.rs" "#[no_mangle]\npub extern \"C\" fn exp_skew_set_skew(x: f32) {}\n"})

(t/deftest weave-lists-the-feeds
  (let [result (weaver/weave h/core-files [(feed-experiment feed-files)])
        feeds  (text-of result "common/src/app/common/render_wasm/kitchen/feeds.cljs")]
    (t/is (= ["skew"] (:included result)))
    (t/is (str/includes? feeds "[exp.skew.wasm]"))
    (t/is (str/includes? feeds "[[:exp.skew/skew exp.skew.wasm/feed-skew]]"))))

(t/deftest weave-extends-the-shape-uploads-for-feeds
  (let [result (weaver/weave h/core-files [(feed-experiment feed-files)])
        upload (text-of result "common/src/app/common/render_wasm/serialize_shape.cljs")
        shape  (text-of result "frontend/src/app/render_wasm/shape.cljs")]
    (t/is (str/includes? upload "(def needs-shape-tail?\n  (app.common.render-wasm.kitchen/extend-needs-shape-tail needs-shape-tail?--core))"))
    (t/is (str/includes? upload "(def ^:private write-shape-tail!\n  (app.common.render-wasm.kitchen/extend-write-shape-tail write-shape-tail!--core))"))
    (t/is (str/includes? shape "(def ^:private set-wasm-attr!\n  (app.common.render-wasm.kitchen/extend-set-wasm-attr set-wasm-attr!--core))"))))

(t/deftest weave-declares-the-clear-export-with-feeds
  (let [result (weaver/weave h/core-files [(feed-experiment feed-files)])]
    (t/is (str/includes? (text-of result "render-wasm/src/exp/mod.rs") "pub extern \"C\" fn kitchen_clear_shape()"))))

(t/deftest weave-without-feeds-keeps-the-shape-uploads
  (let [result (weaver/weave h/core-files [(rust-experiment "z-order")])]
    (t/is (= h/serialize-shape (text-of result "common/src/app/common/render_wasm/serialize_shape.cljs")))
    (t/is (= h/wasm-shape (text-of result "frontend/src/app/render_wasm/shape.cljs")))
    (t/is (str/includes? (text-of result "common/src/app/common/render_wasm/kitchen/feeds.cljs") "(def feeds\n  [])"))))

(t/deftest a-feed-needs-its-function-in-common
  (let [result (weaver/weave h/core-files [(feed-experiment (dissoc feed-files "common/src/exp/skew/wasm.cljs"))])]
    (t/is (= ["feed of exp.skew/skew: namespace exp.skew.wasm has no .cljs or .cljc file in common/src"]
             (problems-of result "skew")))))

(t/deftest a-feed-needs-the-experiment-rust
  (let [result (weaver/weave h/core-files [(feed-experiment (dissoc feed-files "render-wasm/src/exp/skew/mod.rs"))])]
    (t/is (= ["feeds send to the experiment's Rust, but render-wasm/src/exp/skew/mod.rs is missing"]
             (problems-of result "skew")))))

;; ---- Frontend tests

(defn- with-frontend-test
  [experiment]
  (assoc-in experiment [:files "frontend/test/exp/hello_kitchen/greeting_test.cljs"]
            (h/to-bytes "(ns exp.hello-kitchen.greeting-test)\n")))

(t/deftest weave-runs-the-experiments-frontend-tests
  (let [result (weaver/weave h/core-files [(with-frontend-test (h/hello-kitchen))])
        runner (text-of result "frontend/test/frontend_tests/runner.cljs")]
    (t/is (some? (text-of result "frontend/test/exp/hello_kitchen/greeting_test.cljs")))
    (t/is (str/includes? runner "   [cljs.test :as t]\n   [exp.hello-kitchen.greeting-test]\n"))
    (t/is (str/includes? runner (str "  ['frontend-tests.basic-test\n"
                                     "   'exp.hello-kitchen.greeting-test])")))))

(t/deftest weave-without-frontend-tests-keeps-the-runner
  (let [result (weaver/weave h/core-files [(h/hello-kitchen)])]
    (t/is (= h/frontend-runner (text-of result "frontend/test/frontend_tests/runner.cljs")))))

;; ---- Experiment commands

(defn- with-commands
  "An experiment `reactions` whose backend entry namespace holds
  `source`."
  [source]
  {:id "reactions"
   :files (h/text-files
           {"experiment.yaml"
            (str "id: reactions\nname: Reactions\ndescription: Reactions.\n"
                 "variants:\n  - id: default\n    name: Default\n"
                 "backend:\n  entries: [exp.reactions.rpc]\n")
            "backend/src/exp/reactions/rpc.clj" source})})

(def ^:private reactions-rpc
  (str "(ns exp.reactions.rpc\n  (:require\n   [app.util.services :as sv]))\n\n"
       "(sv/defmethod ::reactions-add\n  {}\n  [cfg params])\n"))

(t/deftest weave-lists-the-experiment-commands-and-serves-them
  (let [result (weaver/weave h/core-files [(with-commands reactions-rpc)])
        rpc    (text-of result "backend/src/app/rpc.clj")]
    (t/is (= ["reactions"] (:included result)))
    (t/is (str/includes? (text-of result "backend/src/app/kitchen/backend.clj")
                         "{:experiment :reactions :namespace 'exp.reactions.rpc}"))
    (t/is (str/includes? (text-of result "backend/src/app/kitchen/backend.clj")
                         "[exp.reactions.rpc]"))
    (t/is (str/includes? rpc "(defn- resolve-methods--core"))
    (t/is (str/includes? rpc "(app.kitchen.rpc/extend-wrap wrap--core)"))
    (t/is (str/includes? rpc (str "(app.kitchen.rpc/extend-params-validation wrap-params-validation--core "
                                  "app.common.kitchen.data/contributions)")))
    (t/is (str/includes? rpc (str "(app.kitchen.rpc/extend-resolve-methods resolve-methods--core "
                                  "app.kitchen.backend/commands process-method wrap)")))
    (t/is (str/includes? rpc "[app.kitchen.rpc]"))))

(t/deftest weave-keeps-the-rpc-layer-without-experiment-commands
  (let [result (weaver/weave h/core-files [(h/hello-kitchen)])]
    (t/is (= (h/to-text (get h/core-files "backend/src/app/rpc.clj"))
             (text-of result "backend/src/app/rpc.clj")))
    (t/is (str/includes? (text-of result "backend/src/app/kitchen/backend.clj")
                         "(def commands\n  [])"))))

(t/deftest a-command-without-the-experiment-prefix-leaves-the-experiment-out
  (let [result (weaver/weave h/core-files
                             [(with-commands (str/replace reactions-rpc "::reactions-add" "::add-reaction"))])]
    (t/is (= [] (:included result)))
    (t/is (some #(str/includes? % "command add-reaction in exp.reactions.rpc must start with reactions-")
                (problems-of result "reactions")))))

(t/deftest a-backend-entry-namespace-must-exist
  (let [experiment (update (with-commands reactions-rpc) :files dissoc "backend/src/exp/reactions/rpc.clj")
        result     (weaver/weave h/core-files [experiment])]
    (t/is (some #(str/includes? % "the backend entry namespace exp.reactions.rpc has no backend/src/exp/reactions/rpc.clj")
                (problems-of result "reactions")))))

(t/deftest an-override-of-a-backend-form-binds-the-request-s-active-set
  (let [core-files (assoc h/core-files "backend/src/app/rpc/commands/comments.clj"
                          (h/to-bytes "(ns app.rpc.commands.comments)\n\n(defn- create-thread\n  [cfg params]\n  params)\n"))
        target     "app.rpc.commands.comments/create-thread"
        hash       (:hash (override/inspect (h/to-text (get core-files "backend/src/app/rpc/commands/comments.clj"))
                                            "create-thread"))
        experiment {:id "labels"
                    :files (h/text-files
                            {"experiment.yaml"
                             (str "id: labels\nname: Labels\ndescription: Labels.\n"
                                  "variants:\n  - id: default\n    name: Default\n"
                                  "overrides:\n  - target: " target "\n"
                                  "    with: exp.labels.backend/create-thread\n"
                                  "    hash: \"" hash "\"\n")
                             "backend/src/exp/labels/backend.clj"
                             "(ns exp.labels.backend)\n\n(defn create-thread [{:keys [next]} cfg params] (next cfg params))\n"})}
        result     (weaver/weave core-files [experiment])]
    (t/is (= ["labels"] (:included result)))
    (t/is (str/includes? (text-of result "backend/src/app/rpc.clj") "(app.kitchen.rpc/extend-wrap wrap--core)"))))

;; ---- The plugin API

(defn- with-plugin
  "An experiment `notes` with a plugin entry namespace and types."
  []
  {:id "notes"
   :files (h/text-files
           {"experiment.yaml"
            (str "id: notes\nname: Notes\ndescription: Notes.\n"
                 "variants:\n  - id: default\n    name: Default\n"
                 "plugin:\n  entry: exp.notes.plugin\n  types: plugin/notes.d.ts\n")
            "frontend/src/exp/notes/plugin.cljs"
            "(ns exp.notes.plugin)\n\n(def contribution\n  {:context (fn [plugin-id] #js {})})\n"
            "plugin/notes.d.ts"
            "declare module '@penpot/plugin-types' {\n  interface PenpotExperiments {\n    notes: { list(): string[] };\n  }\n}\n"})})

(t/deftest weave-gives-plugins-the-experiment-apis
  (let [result (weaver/weave h/core-files [(with-plugin)])]
    (t/is (= ["notes"] (:included result)))
    (t/is (str/includes? (text-of result "frontend/src/app/kitchen/registry/plugins.cljs")
                         "{:experiment :notes\n    :plugin exp.notes.plugin/contribution}"))
    (t/is (str/includes? (text-of result "frontend/src/app/kitchen/registry/plugins.cljs")
                         "[exp.notes.plugin]"))
    (t/is (str/includes? (text-of result "frontend/src/app/plugins/api.cljs")
                         (str "(app.kitchen.plugins/extend-create-context create-context--core "
                              "app.kitchen.registry.plugins/contributions)")))
    (t/is (str/includes? (text-of result "frontend/src/app/plugins/shape.cljs")
                         (str "(app.kitchen.plugins/extend-shape-proxy shape-proxy--core "
                              "app.kitchen.registry.plugins/contributions)")))
    (t/is (str/includes? (text-of result "plugins/libs/plugin-types/experiments.d.ts")
                         "// ---- notes\n\ndeclare module '@penpot/plugin-types' {"))
    (t/is (nil? (get-in result [:files "plugin/notes.d.ts"])))
    (t/is (str/includes? (text-of result "frontend/test/kitchen_conformance/notes_plugin_test.cljs")
                         "(conformance/check-plugin-api :notes)"))
    (t/is (str/includes? (text-of result "frontend/test/frontend_tests/runner.cljs")
                         "[kitchen-conformance.notes-plugin-test]"))))

(t/deftest weave-keeps-the-plugin-api-without-plugin-entries
  (let [result (weaver/weave h/core-files [(h/hello-kitchen)])]
    (t/is (= (h/to-text (get h/core-files "frontend/src/app/plugins/api.cljs"))
             (text-of result "frontend/src/app/plugins/api.cljs")))
    (t/is (str/includes? (text-of result "frontend/src/app/kitchen/registry/plugins.cljs")
                         "(def contributions\n  [])"))
    (t/is (nil? (get-in result [:files "plugins/libs/plugin-types/experiments.d.ts"])))))

(t/deftest a-plugin-entry-must-exist-and-define-contribution
  (let [missing (update (with-plugin) :files dissoc "frontend/src/exp/notes/plugin.cljs")
        empty   (update (with-plugin) :files merge (h/text-files {"frontend/src/exp/notes/plugin.cljs" "(ns exp.notes.plugin)\n"}))
        untyped (update (with-plugin) :files dissoc "plugin/notes.d.ts")]
    (t/is (some #(str/includes? % "the plugin entry namespace exp.notes.plugin has no source file")
                (problems-of (weaver/weave h/core-files [missing]) "notes")))
    (t/is (some #(str/includes? % "the plugin entry namespace exp.notes.plugin doesn't define contribution")
                (problems-of (weaver/weave h/core-files [empty]) "notes")))
    (t/is (some #(str/includes? % "plugin.types: plugin/notes.d.ts is missing")
                (problems-of (weaver/weave h/core-files [untyped]) "notes")))))

;; ---- MCP tools

(defn- with-mcp-tools
  "An experiment `notes` with the MCP tools `tools`, file name to text."
  [tools]
  {:id "notes"
   :files (h/text-files
           (into {"experiment.yaml"
                  (str "id: notes\nname: Notes\ndescription: Notes.\n"
                       "variants:\n  - id: default\n    name: Default\n"
                       "mcp:\n  tools: mcp/tools\n")}
                 (map (fn [[file-name text]] [(str "mcp/tools/" file-name) text]))
                 tools))})

(def ^:private list-tool
  "name: notes-list\ndescription: Lists notes.\ncode: return [];\n")

(t/deftest weave-puts-the-mcp-tools-in-their-folder
  (let [result (weaver/weave h/core-files [(with-mcp-tools {"list.yaml" list-tool})])]
    (t/is (= ["notes"] (:included result)))
    (t/is (= list-tool (text-of result "mcp/extra-tools/notes-list.yaml")))
    (t/is (nil? (get-in result [:files "mcp/tools/list.yaml"])))))

(t/deftest mcp-tool-names-start-with-the-experiment-id
  (let [result (weaver/weave h/core-files [(with-mcp-tools {"list.yaml" (str/replace list-tool "notes-list" "list")
                                                            "bad.yaml" "name: [\n"})])]
    (t/is (= [] (:included result)))
    (t/is (some #(str/includes? % "mcp/tools/list.yaml must give a name that starts with notes-")
                (problems-of result "notes")))
    (t/is (some #(str/includes? % "mcp/tools/bad.yaml must give a name")
                (problems-of result "notes")))))

(t/deftest an-mcp-tool-is-defined-once
  (let [result (weaver/weave h/core-files [(with-mcp-tools {"a.yaml" list-tool "b.yaml" list-tool})])]
    (t/is (some #(str/includes? % "the MCP tool notes-list is defined twice")
                (problems-of result "notes")))))

(t/deftest an-mcp-tools-folder-holds-tools
  (let [result (weaver/weave h/core-files [(with-mcp-tools {})])]
    (t/is (some #(str/includes? % "mcp.tools: mcp/tools holds no .yaml file")
                (problems-of result "notes")))))

;; ---- Migrations

(defn- with-migrations
  [steps]
  {:id "reactions"
   :files (h/text-files
           (merge {"experiment.yaml"
                   (str "id: reactions\nname: Reactions\ndescription: Reactions.\n"
                        "variants:\n  - id: default\n    name: Default\n"
                        "backend:\n  migrations: backend/src/exp/reactions/migrations\n")}
                  (update-keys steps #(str "backend/src/exp/reactions/migrations/" %))))})

(t/deftest weave-lists-the-experiment-migrations-in-order
  (let [result (weaver/weave h/core-files
                             [(with-migrations {"0002-add-index.sql" "CREATE INDEX i ON reaction (emoji);\n"
                                                "0001-add-reaction.sql" "CREATE TABLE reaction (emoji text);\n"})])
        text   (text-of result "backend/src/app/kitchen/backend.clj")]
    (t/is (= ["reactions"] (:included result)))
    (t/is (str/includes? text (str "{:experiment :reactions\n"
                                   "    :steps [{:name \"0001-add-reaction\" :resource \"exp/reactions/migrations/0001-add-reaction.sql\"}\n"
                                   "            {:name \"0002-add-index\" :resource \"exp/reactions/migrations/0002-add-index.sql\"}]}")))
    (t/is (= "CREATE TABLE reaction (emoji text);\n"
             (text-of result "backend/src/exp/reactions/migrations/0001-add-reaction.sql")))))

(t/deftest a-migration-that-changes-a-core-table-leaves-the-experiment-out
  (let [result (weaver/weave h/core-files
                             [(with-migrations {"0001-add-label.sql" "ALTER TABLE comment ADD COLUMN label text;\n"})])]
    (t/is (= [] (:included result)))
    (t/is (some #(str/includes? % "0001-add-label.sql changes comment") (problems-of result "reactions")))))

(t/deftest a-migrations-folder-needs-a-step
  (let [result (weaver/weave h/core-files [(with-migrations {})])]
    (t/is (some #(str/includes? % "holds no .sql file") (problems-of result "reactions")))))

;; ---- Sensitive namespaces

(defn- overriding
  "An experiment `probe` that overrides `target`, defined in `core-path`
  by `core-text` as `(defn name ...)`."
  [core-path core-text target]
  (let [var-name (:name (manifest/parse-qualified-name target))
        hash     (:hash (override/inspect core-text var-name))]
    {:core-files (assoc h/core-files core-path (h/to-bytes core-text))
     :experiment {:id "probe"
                  :files (h/text-files
                          {"experiment.yaml"
                           (str "id: probe\nname: Probe\ndescription: Probe.\n"
                                "variants:\n  - id: default\n    name: Default\n"
                                "overrides:\n  - target: " target "\n"
                                "    with: exp.probe.backend/" var-name "\n"
                                "    hash: \"" hash "\"\n")
                           "backend/src/exp/probe/backend.clj"
                           (str "(ns exp.probe.backend)\n\n(defn " var-name " [{:keys [next]} & args] (apply next args))\n")})}}))

(t/deftest an-override-in-a-sensitive-namespace-leaves-the-experiment-out
  (doseq [[path ns-name] [["backend/src/app/auth.clj" "app.auth"]
                          ["backend/src/app/http/session.clj" "app.http.session"]
                          ["backend/src/app/rpc/permissions.clj" "app.rpc.permissions"]
                          ["backend/src/app/media.clj" "app.media"]]]
    (let [{:keys [core-files experiment]}
          (overriding path (str "(ns " ns-name ")\n\n(defn check\n  [x]\n  x)\n") (str ns-name "/check"))
          result (weaver/weave core-files [experiment])]
      (t/is (= [] (:included result)) ns-name)
      (t/is (some #(str/includes? % (str "is in " ns-name ", which experiments can't override"))
                  (problems-of result "probe"))
            ns-name))))

(t/deftest a-command-namespace-can-be-overridden
  (let [{:keys [core-files experiment]}
        (overriding "backend/src/app/rpc/commands/comments.clj"
                    "(ns app.rpc.commands.comments)\n\n(defn- check\n  [x]\n  x)\n"
                    "app.rpc.commands.comments/check")]
    (t/is (= ["probe"] (:included (weaver/weave core-files [experiment]))))))

;; ---- Core prerequisites

(defn- with-prerequisite
  [check]
  {:id "avif"
   :files (h/text-files
           {"experiment.yaml"
            (str "id: avif\nname: AVIF\ndescription: AVIF.\n"
                 "variants:\n  - id: default\n    name: Default\n"
                 "core-prerequisites:\n  - name: AVIF uploads\n    version: \"2.21\"\n"
                 "    check:\n" check)})})

(def ^:private media
  "(ns app.common.media)\n\n(def image-types\n  #{\"image/png\" \"image/avif\"})\n")

(t/deftest a-met-prerequisite-keeps-the-experiment
  (let [core-files (assoc h/core-files "common/src/app/common/media.cljc" (h/to-bytes media))]
    (t/is (= ["avif"]
             (:included (weaver/weave core-files [(with-prerequisite "      defined: app.common.media/image-types\n      holds: image/avif\n")]))))
    (t/is (= ["avif"]
             (:included (weaver/weave core-files [(with-prerequisite "      defined: app.common.media/image-types\n")]))))))

(t/deftest an-unmet-prerequisite-leaves-the-experiment-out
  (let [core-files (assoc h/core-files "common/src/app/common/media.cljc"
                          (h/to-bytes (str/replace media " \"image/avif\"" "")))
        lacking    (weaver/weave core-files [(with-prerequisite "      defined: app.common.media/image-types\n      holds: image/avif\n")])
        missing    (weaver/weave core-files [(with-prerequisite "      defined: app.common.media/avif-types\n")])]
    (t/is (= [] (:included lacking)))
    (t/is (some #(str/includes? % "it needs AVIF uploads from core 2.21, which this core lacks: app.common.media/image-types doesn't hold \"image/avif\"")
                (problems-of lacking "avif")))
    (t/is (some #(str/includes? % "app.common.media/avif-types is not defined")
                (problems-of missing "avif")))))

;; ---- npm packages

(defn- with-npm
  "An experiment `id` whose frontend needs the npm packages `npm`."
  [id npm]
  {:id id
   :files (h/text-files
           {"experiment.yaml"
            (str "id: " id "\nname: N\ndescription: N.\n"
                 "variants:\n  - id: default\n    name: Default\n"
                 "frontend:\n  npm:\n"
                 (apply str (for [[package version] npm]
                              (str "    \"" package "\": \"" version "\"\n"))))})})

(def ^:private core-with-packages
  (merge h/core-files
         (h/text-files {"frontend/package.json" "{\"dependencies\": {\"react\": \"19.0.0\"}, \"devDependencies\": {\"esbuild\": \"0.25.0\"}}\n"})))

(t/deftest weave-lists-the-experiments-npm-packages
  (let [result (weaver/weave core-with-packages [(with-npm "motion" {"lottie-web" "5.12.2"})
                                                 (with-npm "export" {"gifenc" "1.0.3" "lottie-web" "5.12.2"})])]
    (t/is (= ["motion" "export"] (:included result)))
    (t/is (= {"name" "penpot-kitchen-experiments"
              "private" true
              "description" "The npm packages of the woven experiments. Generated by the weaver."
              "dependencies" {"gifenc" "1.0.3" "lottie-web" "5.12.2"}
              "kitchen" {"bundles" []}}
             (json/read-str (text-of result "package.json"))))))

(t/deftest weave-lists-the-experiments-bundles
  (let [motion (update-in (with-npm "motion" {"lottie-web" "5.12.2"}) [:files "experiment.yaml"]
                          #(-> % h/to-text
                               (str "  bundles:\n    - name: lottie\n      entry: lottie-web/build/player/lottie.js\n")
                               (.getBytes "UTF-8")))
        result (weaver/weave core-with-packages [motion])]
    (t/is (= ["motion"] (:included result)))
    (t/is (= {"bundles" [{"entry" "lottie-web/build/player/lottie.js"
                          "outfile" "frontend/resources/public/js/exp/motion/lottie.js"}]}
             (get (json/read-str (text-of result "package.json")) "kitchen")))))

(t/deftest weave-without-npm-packages-writes-no-package-json
  (t/is (nil? (text-of (weaver/weave core-with-packages [(h/hello-kitchen)]) "package.json"))))

(t/deftest an-experiment-cant-bring-a-core-package
  (let [result (weaver/weave core-with-packages [(with-npm "motion" {"esbuild" "0.24.0"})])]
    (t/is (= [] (:included result)))
    (t/is (= ["frontend.npm: esbuild is one of core's packages"] (problems-of result "motion")))))

(t/deftest a-second-version-of-a-package-leaves-its-experiment-out
  (let [result (weaver/weave core-with-packages [(with-npm "motion" {"lottie-web" "5.12.2"})
                                                 (with-npm "export" {"lottie-web" "5.13.0"})])]
    (t/is (= ["motion"] (:included result)))
    (t/is (= ["frontend.npm: it needs lottie-web 5.13.0, but motion needs 5.12.2"]
             (problems-of result "export")))))

(t/deftest npm-versions-are-exact
  (let [result (weaver/weave core-with-packages [(with-npm "motion" {"lottie-web" "^5.12.2"})])]
    (t/is (some #(str/includes? % "must be exact") (problems-of result "motion")))))

;; ---- Lazy modules

(t/deftest weave-adds-the-experiments-modules
  (let [core   (merge h/core-files (h/text-files {"frontend/shadow-cljs.edn" h/shadow-cljs}))
        motion {:id "motion"
                :files (h/text-files
                        {"experiment.yaml"
                         (str "id: motion\nname: Motion\ndescription: Motion.\n"
                              "variants:\n  - id: default\n    name: Default\n"
                              "frontend:\n  modules:\n    - name: export\n      entries: [exp.motion.export]\n"
                              "      depends-on: [main-workspace]\n")
                         "frontend/src/exp/motion/export.cljs" "(ns exp.motion.export)\n"})}
        result (weaver/weave core [motion])]
    (t/is (= ["motion"] (:included result)))
    (t/is (str/includes? (text-of result "frontend/shadow-cljs.edn")
                         ":exp-motion-export\n    {:entries [exp.motion.export], :depends-on #{:main-workspace}}"))))

(t/deftest weave-refuses-a-module-of-an-unknown-namespace
  (let [core   (merge h/core-files (h/text-files {"frontend/shadow-cljs.edn" h/shadow-cljs}))
        motion {:id "motion"
                :files (h/text-files
                        {"experiment.yaml"
                         (str "id: motion\nname: Motion\ndescription: Motion.\n"
                              "variants:\n  - id: default\n    name: Default\n"
                              "frontend:\n  modules:\n    - name: export\n      entries: [exp.motion.export]\n")})}
        result (weaver/weave core [motion])]
    (t/is (= ["frontend.modules export: the entry exp.motion.export has no source file"]
             (problems-of result "motion")))))

;; ---- Static files and icons

(def ^:private core-with-icons
  (merge h/core-files
         (h/text-files {"frontend/src/app/main/ui/ds/foundations/assets/icon.cljs"
                        (str "(ns app.main.ui.ds.foundations.assets.icon)\n\n"
                             "(def ^:icon-id add \"add\")\n\n"
                             "(def icon-list\n  \"A collection of all icons\"\n  (collect-icons))\n")})))

(defn- with-static
  [files]
  {:id "motion"
   :files (h/text-files
           (merge {"experiment.yaml" (str "id: motion\nname: Motion\ndescription: Motion.\n"
                                          "variants:\n  - id: default\n    name: Default\n")}
                  files))})

(t/deftest weave-copies-static-files-and-adds-icons
  (let [result (weaver/weave core-with-icons
                             [(with-static {"frontend/resources/images/exp/motion/poster.svg" "<svg/>"
                                            "frontend/resources/images/exp/motion/icons/loop.svg" "<svg id=\"loop\"/>"
                                            "frontend/resources/images/exp/motion/icons/play.svg" "<svg id=\"play\"/>"})])]
    (t/is (= ["motion"] (:included result)))
    (t/is (= "<svg/>" (text-of result "frontend/resources/images/exp/motion/poster.svg")))
    (t/is (= "<svg id=\"loop\"/>" (text-of result "frontend/resources/images/icons/exp-motion-loop.svg")))
    (t/is (= "<svg id=\"play\"/>" (text-of result "frontend/resources/images/icons/exp-motion-play.svg")))
    (t/is (= (str "(ns app.main.ui.ds.foundations.assets.icon)\n\n"
                  "(def ^:icon-id add \"add\")\n\n"
                  ";; Icons of the woven experiments\n"
                  "(def ^:icon-id exp-motion-loop \"exp-motion-loop\")\n"
                  "(def ^:icon-id exp-motion-play \"exp-motion-play\")\n\n"
                  "(def icon-list\n  \"A collection of all icons\"\n  (collect-icons))\n")
             (text-of result "frontend/src/app/main/ui/ds/foundations/assets/icon.cljs")))))

(t/deftest without-icons-the-icon-namespace-stays
  (let [result (weaver/weave core-with-icons [(with-static {"frontend/resources/images/exp/motion/poster.svg" "<svg/>"})])]
    (t/is (= (text-of {:files core-with-icons} "frontend/src/app/main/ui/ds/foundations/assets/icon.cljs")
             (text-of result "frontend/src/app/main/ui/ds/foundations/assets/icon.cljs")))))

(t/deftest icon-names-are-checked
  (let [result (weaver/weave core-with-icons [(with-static {"frontend/resources/images/exp/motion/icons/Loop_2.svg" "<svg/>"})])]
    (t/is (= ["frontend/resources/images/exp/motion/icons/Loop_2.svg: an icon's file name must be lowercase words separated by hyphens"]
             (problems-of result "motion")))))

(t/deftest static-files-of-another-experiment-are-refused
  (let [result (weaver/weave core-with-icons [(with-static {"frontend/resources/images/exp/tilt/poster.svg" "<svg/>"})])]
    (t/is (some #(str/starts-with? % "frontend/resources/images/exp/tilt/poster.svg is outside")
                (problems-of result "motion")))))

;; ---- MCP documentation

(defn- with-mcp-docs
  [yaml files]
  {:id "notes"
   :files (h/text-files
           (merge {"experiment.yaml"
                   (str "id: notes\nname: Notes\ndescription: Notes.\n"
                        "variants:\n  - id: default\n    name: Default\n"
                        "mcp:\n" yaml)}
                  files))})

(def ^:private notes-types
  "NotesList:\n  overview: |-\n    interface NotesList { items: Note[]; }\n  members:\n    Properties:\n      items: The notes.\n")

(t/deftest weave-puts-the-mcp-docs-in-their-folder
  (let [result (weaver/weave h/core-files [(with-mcp-docs "  instructions: mcp/notes.md\n  api-types: mcp/types.yml\n"
                                             {"mcp/notes.md" "## Notes\n" "mcp/types.yml" notes-types})])]
    (t/is (= ["notes"] (:included result)))
    (t/is (= "## Notes\n" (text-of result "mcp/extra-docs/notes.md")))
    (t/is (= notes-types (text-of result "mcp/extra-docs/notes.yml")))))

(t/deftest mcp-docs-are-checked
  (let [problems #(problems-of (weaver/weave h/core-files [(with-mcp-docs %1 %2)]) "notes")]
    (t/is (= ["mcp.instructions: mcp/notes.md is missing"]
             (problems "  instructions: mcp/notes.md\n" {})))
    (t/is (= ["mcp.instructions must be a file in mcp/"]
             (problems "  instructions: docs/notes.md\n" {"docs/notes.md" "x"})))
    (t/is (= ["mcp.api-types: mcp/types.yml must map type names to an overview and members"]
             (problems "  api-types: mcp/types.yml\n" {"mcp/types.yml" "- a list\n"})))
    (t/is (= ["mcp.api-types: mcp/types.yaml must be a .yml file"]
             (problems "  api-types: mcp/types.yaml\n" {"mcp/types.yaml" notes-types})))))
