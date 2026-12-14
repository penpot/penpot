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
    (t/is (str/includes? (text-of result "frontend/src/app/kitchen/installed.cljs")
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
    (t/is (str/includes? (text-of result "frontend/src/app/kitchen/installed.cljs")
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
