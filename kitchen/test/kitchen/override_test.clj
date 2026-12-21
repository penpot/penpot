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

(t/deftest a-function-and-its-starred-sibling-dispatch-apart
  (let [text    "(ns app.main.data.viewer)\n\n(defn- open* [x] x)\n\n(defn open [x] (open* x))\n"
        target  (fn [var-name] {:name var-name
                                :kind :function
                                :overrides [["motion" (str "exp.motion.viewer/" var-name)]]})
        defs    (get-definitions (override/apply-overrides text [(target "open*") (target "open")]))]
    (t/is (= (count defs) (count (distinct defs))))
    (t/is (some #{["def" "open--overrides*"]} defs))
    (t/is (some #{["def" "open--overrides"]} defs))))

(t/deftest apply-overrides-renames-core-and-adds-a-dispatcher
  (t/is (= [["ns" "app.main.ui.viewer.header"]
            ["declare" "get-title"]
            ["defn-" "get-title--core"]
            ["def" "get-title--overrides"]
            ["defn" "get-title"]
            ["declare" "header*"]
            ["mf/defc" "header--core*"]
            ["def" "header--overrides*"]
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
                       (str "(def ^:private header--overrides*\n"
                            "  [[:board-link exp.board-link.viewer/header*]\n"
                            "   [:other exp.other.viewer/header*]])\n\n"
                            "(def header*\n"
                            "  (app.kitchen.runtime/override-component \"header*\" header--overrides* header--core*))"))))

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

;; ---- Definitions Kitchen extends

(def ^:private sets
  (str "(ns app.common.sets\n"
       "  (:require\n"
       "   [app.common.data :as d]))\n"
       "\n"
       "(def ^:private kept\n"
       "  #{:name})\n"
       "\n"
       "(def groups {:name :name-group})\n"))

(t/deftest extend-definitions-renames-core-and-defines-the-extension
  (let [text (override/extend-definitions sets [{:name "groups" :extend "ext/groups %"}] [] ["ext"])]
    (t/is (str/includes? text "(def groups--core {:name :name-group})"))
    (t/is (str/includes? text "(def groups\n  (ext/groups groups--core))"))
    (t/is (str/includes? text "[ext]"))))

(t/deftest extend-definitions-keeps-a-private-definition-private
  (let [text (override/extend-definitions sets [{:name "kept" :extend "ext/kept %"}] [] ["ext"])]
    (t/is (str/includes? text "(def ^:private kept--core\n  #{:name})"))
    (t/is (str/includes? text "(def ^:private kept\n  (ext/kept kept--core))"))))

(t/deftest extend-definitions-declares-a-function-that-calls-itself
  (let [text (str "(ns app.common.sync)\n\n"
                  "(defn sync-all\n  ([a] (sync-all a false))\n  ([a b] b))\n")
        text (override/extend-definitions text [{:name "sync-all" :extend "ext/sync-all %"}] [] ["ext"])]
    (t/is (str/includes? text "(declare sync-all)\n\n(defn sync-all--core\n  ([a] (sync-all a false))"))
    (t/is (str/includes? text "(def sync-all\n  (ext/sync-all sync-all--core))"))))

(t/deftest extend-definitions-declares-nothing-for-a-value
  (let [text (override/extend-definitions sets [{:name "groups" :extend "ext/groups %"}] [] ["ext"])]
    (t/is (not (str/includes? text "(declare")))))

(t/deftest extend-definitions-extends-an-overridden-function-under-another-name
  ;; An experiment overrides it and another extends it as an open set:
  ;; the overrides come first, so the open set extends the dispatcher,
  ;; and core's form keeps `--core`.
  (let [text (str "(ns app.common.media)\n\n"
                  "(defn collect [data] (:media data))\n")
        text (override/apply-overrides text [{:name "collect" :kind :function
                                              :overrides [["motion" "app.common.media/collect--motion"]]}])
        text (override/extend-definitions text [{:name "collect" :extend "ext/collect %"}] [] ["ext"])]
    (t/is (= 1 (count (re-seq #"\(defn collect--core\b" text))))
    (t/is (str/includes? text "(defn collect--base\n"))
    (t/is (str/includes? text "(def collect\n  (ext/collect collect--base))"))))

(t/deftest extend-definitions-appends-forms
  (let [text (override/extend-definitions sets [] ["(defmethod m :default [x] x)"] ["ext"])]
    (t/is (str/ends-with? text "(def groups {:name :name-group})\n\n(defmethod m :default [x] x)\n"))))

(def ^:private upload
  (str "(ns app.common.upload)\n"
       "\n"
       "(defn- write-tail!\n"
       "  [shape]\n"
       "  (send shape))\n"
       "\n"
       "(defn needs-tail?\n"
       "  [shape]\n"
       "  (some? shape))\n"))

(t/deftest extend-definitions-wraps-a-function
  (let [text (override/extend-definitions upload [{:name "needs-tail?" :extend "ext/needs-tail %"}] [] ["ext"])]
    (t/is (str/includes? text "(defn needs-tail?--core\n  [shape]"))
    (t/is (str/includes? text "(def needs-tail?\n  (ext/needs-tail needs-tail?--core))"))))

(t/deftest extend-definitions-keeps-a-private-function-private
  (let [text (override/extend-definitions upload [{:name "write-tail!" :extend "ext/write-tail %"}] [] ["ext"])]
    (t/is (str/includes? text "(defn- write-tail!--core\n"))
    (t/is (str/includes? text "(def ^:private write-tail!\n  (ext/write-tail write-tail!--core))"))))

(t/deftest extend-definitions-throws-when-core-lacks-the-definition
  (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"core has no \(def missing"
                          (override/extend-definitions sets [{:name "missing" :extend "ext/x %"}] [] ["ext"]))))

(def ^:private changes
  (str "(ns app.common.files.changes)\n"
       "\n"
       "(defmulti process-change (fn [_ change _] (:type change)))\n"))

(t/deftest extend-definitions-appends-a-method-that-matches-its-defmulti
  (let [text (override/extend-definitions changes [] ["(defmethod process-change :default [data change _libraries] data)"] ["ext"])]
    (t/is (str/includes? text "(defmethod process-change :default [data change _libraries] data)"))))

(t/deftest extend-definitions-throws-when-core-changed-a-defmulti-s-arguments
  ;; Core's process-change took two arguments, then three
  (t/is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"core's process-change dispatches on 3 arguments, but the method Kitchen appends to it takes 2"
                          (override/extend-definitions changes [] ["(defmethod process-change :default [data change] data)"] ["ext"]))))

(t/deftest added-requires-keep-the-indentation-of-the-file
  (let [text (override/extend-definitions (str " (ns a\n"
                                               "   (:require\n"
                                               "    [app.common.data :as d]\n"
                                               "    [app.common.math :as mth]))\n"
                                               "\n"
                                               "(def groups {})\n")
                                          [] [] ["app.common.kitchen.open"])]
    (t/is (str/includes? text (str "    [app.common.data :as d]\n"
                                   "    [app.common.kitchen.open]\n"
                                   "    [app.common.math :as mth]))")))))

(t/deftest only-the-frontend-cljs-files-use-the-frontend-runtime
  (t/is (= override/frontend-runtime
           (override/get-runtime "frontend/src/app/main/ui/workspace.cljs")))
  ;; Common's .cljs files load in the exporter too, which has no
  ;; frontend runtime
  (t/is (= override/common-runtime
           (override/get-runtime "common/src/app/common/render_wasm/serializers.cljs")))
  (t/is (= override/common-runtime
           (override/get-runtime "common/src/app/common/files/helpers.cljc")))
  (t/is (= override/common-runtime
           (override/get-runtime "exporter/src/app/wasm/render.cljs"))))
