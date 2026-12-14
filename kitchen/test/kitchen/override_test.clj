;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.override-test
  (:require
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.helpers :as h]
   [kitchen.override :as override]
   [rewrite-clj.zip :as z]))

(defn- get-definitions
  "Returns `[head name]` for each top-level form of `text`."
  [text]
  (->> (iterate z/right (z/of-string text))
       (take-while some?)
       (map (fn [zloc]
              (let [head     (z/down zloc)
                    name-loc (z/right head)
                    name-loc (if (= :meta (z/tag name-loc)) (z/rightmost (z/down name-loc)) name-loc)]
                [(z/string head) (z/string name-loc)])))))

(def ^:private title-target
  {:name "get-title"
   :kind :function
   :overrides [["board-link" "exp.board-link.viewer/get-title"]]})

(def ^:private header-target
  {:name "header*"
   :kind :component
   :overrides [["board-link" "exp.board-link.viewer/header*"]
               ["other" "exp.other.viewer/header*"]]})

(t/deftest inspect-finds-functions-and-components
  (t/is (= :function (:kind (override/inspect h/viewer-header "get-title"))))
  (t/is (= :component (:kind (override/inspect h/viewer-header "header*")))))

(t/deftest inspect-gives-no-kind-to-other-definitions
  (let [found (override/inspect h/viewer-header "zoom-levels")]
    (t/is (some? found))
    (t/is (nil? (:kind found)))))

(t/deftest inspect-finds-nothing-for-an-unknown-name
  (t/is (nil? (override/inspect h/viewer-header "footer*"))))

(t/deftest inspect-finds-a-name-behind-metadata
  (t/is (= :function (:kind (override/inspect "(ns a)\n\n(defn ^:private f\n  [])\n" "f")))))

(t/deftest hash-changes-with-any-change-to-the-source
  (let [hash    (:hash (override/inspect h/viewer-header "get-title"))
        spaced  (str/replace h/viewer-header "(:name page)" "(:name  page)")
        another (str/replace h/viewer-header "(mf/defc header*" "(mf/defc header* ")]
    (t/is (re-matches #"[0-9a-f]{64}" hash))
    (t/is (not= hash (:hash (override/inspect spaced "get-title"))))
    (t/is (= hash (:hash (override/inspect another "get-title"))))))

(t/deftest core-name-keeps-the-component-star-last
  (t/is (= "header--core*" (override/get-core-name "header*")))
  (t/is (= "get-title--core" (override/get-core-name "get-title"))))

(t/deftest apply-overrides-renames-core-and-adds-a-dispatcher
  (t/is (= [["ns" "app.main.ui.viewer.header"]
            ["declare" "get-title"]
            ["defn-" "get-title--core"]
            ["def" "get-title--overrides"]
            ["defn" "get-title"]
            ["declare" "header*"]
            ["mf/defc" "header--core*"]
            ["def" "header--overrides"]
            ["def" "header*"]
            ["def" "zoom-levels"]]
           (get-definitions (override/apply-overrides h/viewer-header [title-target header-target])))))

(t/deftest apply-overrides-dispatches-functions-through-the-runtime
  (t/is (str/includes? (override/apply-overrides h/viewer-header [title-target])
                       (str "(defn get-title\n"
                            "  [& args]\n"
                            "  (app.kitchen.runtime/call-override get-title--overrides get-title--core args))"))))

(t/deftest apply-overrides-lists-replacements-in-registry-order
  (t/is (str/includes? (override/apply-overrides h/viewer-header [header-target])
                       (str "(def ^:private header--overrides\n"
                            "  [[:board-link exp.board-link.viewer/header*]\n"
                            "   [:other exp.other.viewer/header*]])\n\n"
                            "(def header*\n"
                            "  (app.kitchen.runtime/override-component \"header*\" header--overrides header--core*))"))))

(t/deftest apply-overrides-requires-the-runtime-and-the-replacements-in-order
  (t/is (str/starts-with? (override/apply-overrides h/viewer-header [title-target header-target])
                          (str "(ns app.main.ui.viewer.header\n"
                               "  (:require\n"
                               "   [app.kitchen.runtime]\n"
                               "   [exp.board-link.viewer]\n"
                               "   [exp.other.viewer]\n"
                               "   [rumext.v2 :as mf]))\n"))))

(t/deftest apply-overrides-adds-a-require-clause-when-missing
  (t/is (str/starts-with? (override/apply-overrides "(ns a)\n\n(defn f\n  [])\n"
                                                    [{:name "f" :kind :function
                                                      :overrides [["x" "exp.x.a/f"]]}])
                          "(ns a\n  (:require\n   [app.kitchen.runtime]\n   [exp.x.a]))")))

(t/deftest apply-overrides-keeps-js-requires-first
  (t/is (str/starts-with? (override/apply-overrides (str "(ns a\n"
                                                         "  (:require\n"
                                                         "   [\"react\" :as react]\n"
                                                         "   [app.common.data :as d]\n"
                                                         "   [potok.v2.core :as ptk]))\n\n"
                                                         "(defn f\n  [])\n")
                                                    [{:name "f" :kind :function
                                                      :overrides [["x" "exp.x.a/f"]]}])
                          (str "(ns a\n"
                               "  (:require\n"
                               "   [\"react\" :as react]\n"
                               "   [app.common.data :as d]\n"
                               "   [app.kitchen.runtime]\n"
                               "   [exp.x.a]\n"
                               "   [potok.v2.core :as ptk]))\n"))))
