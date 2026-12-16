;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.survey-test
  (:require
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.helpers :as h]
   [kitchen.survey :as survey]))

(def ^:private clojure-source
  (str "(ns app.main.ui.viewer\n  (:require [app.common.data :as d]))\n\n"
       "(def ^:private limit 3)\n\n"
       "(defn- get-title\n  [file]\n  (:name file))\n\n"
       "(mf/defc viewer*\n  []\n  [:div])\n\n"
       "(defmethod ptk/resolve ::open [_ params] params)\n\n"
       "(sm/register! ::viewer [:map])\n\n"
       "(comment\n  (get-title {}))\n\n"
       "(comment\n  :again)\n\n"
       "(dm/export cfh/get-parent)\n"))

(t/deftest forms-are-named-by-what-they-define
  (t/is (= [["ns" nil 1 2]
            ["limit" nil 4 4]
            ["get-title" :function 6 8]
            ["viewer*" :component 10 12]
            ["ptk/resolve ::open" nil 14 14]
            ["sm/register! ::viewer" nil 16 16]
            ["comment#1" nil 18 19]
            ["comment#2" nil 21 22]
            ["dm/export cfh/get-parent" nil 24 24]]
           (mapv (juxt :name :kind :start :end) (survey/get-forms clojure-source)))))

(t/deftest a-form-keeps-its-source-as-written
  (t/is (= "(defn- get-title\n  [file]\n  (:name file))"
           (:source (nth (survey/get-forms clojure-source) 2)))))

(t/deftest repeated-definitions-are-told-apart
  (t/is (= ["f" "f#2"]
           (mapv :name (survey/get-forms "(defn f [] 1)\n(defn f [] 2)\n")))))

(t/deftest changed-lines-count-additions-and-deletions
  (t/is (= 0 (survey/count-changed-lines "a\nb\nc" "a\nb\nc")))
  (t/is (= 1 (survey/count-changed-lines "a\nb\nc" "a\nb\nc\nd")))
  (t/is (= 2 (survey/count-changed-lines "a\nb\nc" "a\nx\nc")))
  (t/is (= 4 (survey/count-changed-lines "a\nb" "x\ny\nz\nb"))))

(t/deftest definitions-are-compared-by-name
  (let [before [{:name "f" :kind "defn" :overridable true :source "(defn f []\n  1)"}
                {:name "x" :kind "def" :overridable false :source "(def x 1)"}
                {:name "same" :kind "defn" :overridable true :source "(defn same [])"}
                {:name "gone" :kind "defn" :overridable true :source "(defn gone [])"}]
        after  [{:name "f" :kind "defn" :overridable true :source "(defn f []\n  2)"}
                {:name "x" :kind "def" :overridable false :source "(def x 2)"}
                {:name "same" :kind "defn" :overridable true :source "(defn same [])"}
                {:name "new" :kind "defn" :overridable true :source "(defn new []\n  3)"}]]
    (t/is (= [{:name "f" :kind "defn" :status :changed :verdict :override :changed-lines 2 :lines 2}
              {:name "x" :kind "def" :status :changed :verdict :not-overridable :changed-lines 2 :lines 1}
              {:name "new" :kind "defn" :status :added :verdict :added :changed-lines 2 :lines 2}
              {:name "gone" :kind "defn" :status :removed :verdict :removed :changed-lines 1 :lines 1}]
             (survey/compare-definitions before after)))))

(def ^:private rust-before
  "pub struct Shape {\n    pub a: f32,\n}\n\nimpl Shape {\n    pub fn area(&self) -> f32 {\n        self.a\n    }\n}\n")

(def ^:private rust-after
  "pub struct Shape {\n    pub a: f32,\n    pub tilt: f32,\n}\n\nimpl Shape {\n    pub fn area(&self) -> f32 {\n        self.a * 2.0\n    }\n}\n")

(t/deftest a-survey-compares-two-commits
  (let [dir (h/temp-dir)]
    (try
      (let [from (h/init-repo dir {"common/src/app/common/a.cljc" "(ns app.common.a)\n\n(defn f []\n  1)\n\n(def x 1)\n"
                                   "common/src/app/common/b.cljc" "(ns app.common.b)\n"
                                   "render-wasm/src/shapes.rs"    rust-before
                                   "docs/old.md"                  "old\n"})
            _    (h/write-files dir {"common/src/app/common/a.cljc" "(ns app.common.a)\n\n(defn f []\n  2)\n\n(def x 2)\n\n(defn g [] 3)\n"
                                     "common/src/app/common/b.cljc" "(ns app.common.b\n  (:require [app.common.a]))\n"
                                     "render-wasm/src/shapes.rs"    rust-after
                                     "frontend/src/app/main/motion.cljs" "(ns app.main.motion)\n"})
            _    (h/git dir "rm" "-q" "docs/old.md")
            _    (h/git dir "add" "-A")
            _    (h/git dir "commit" "-q" "-m" "Change")
            to   (h/git dir "rev-parse" "HEAD")
            {:keys [files] :as result} (survey/survey dir from to)
            by-path (into {} (map (juxt :path identity)) files)]
        (t/is (= [["ns" :requires]]
                 (mapv (juxt :name :verdict) (get-in by-path ["common/src/app/common/b.cljc" :definitions]))))
        (t/is (= {"common/src/app/common/a.cljc"      :modified
                  "common/src/app/common/b.cljc"      :modified
                  "docs/old.md"                       :deleted
                  "frontend/src/app/main/motion.cljs" :added
                  "render-wasm/src/shapes.rs"         :modified}
                 (update-vals by-path :status)))
        (t/is (= [["f" :override] ["x" :not-overridable] ["g" :added]]
                 (mapv (juxt :name :verdict) (get-in by-path ["common/src/app/common/a.cljc" :definitions]))))
        (t/is (= [["Shape" "struct" :not-overridable] ["Shape::area" "method" :override]]
                 (mapv (juxt :name :kind :verdict) (get-in by-path ["render-wasm/src/shapes.rs" :definitions]))))
        (t/is (= {:files       {:added 1 :deleted 1 :modified 3}
                  :definitions {:added 1 :not-overridable 2 :override 2 :requires 1}
                  :small       4
                  :large       0
                  :problems    0}
                 (survey/get-totals result)))
        (let [report (survey/format-report result)]
          (t/is (str/includes? report "| `Shape::area` | method | changed | 2 | 3 | override |"))
          (t/is (str/includes? report "- `frontend/src/app/main/motion.cljs` (1)"))))
      (finally
        (h/delete-dir dir)))))

(t/deftest a-file-that-doesnt-parse-is-reported
  (let [dir (h/temp-dir)]
    (try
      (let [from (h/init-repo dir {"common/src/a.cljc" "(ns a)\n"})
            _    (h/write-files dir {"common/src/a.cljc" "(ns a\n"})
            _    (h/git dir "commit" "-q" "-am" "Break")
            to   (h/git dir "rev-parse" "HEAD")
            file (first (:files (survey/survey dir from to)))]
        (t/is (str/starts-with? (:problem file) "common/src/a.cljc doesn't parse")))
      (finally
        (h/delete-dir dir)))))
