;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.weaver-test
  (:require
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.helpers :as h]
   [kitchen.override :as override]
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
