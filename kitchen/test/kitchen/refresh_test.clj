;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.refresh-test
  (:require
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.helpers :as h]
   [kitchen.manifest :as manifest]
   [kitchen.override :as override]
   [kitchen.refresh :as refresh]
   [kitchen.source :as source]))

(def ^:private viewer-path "frontend/src/app/main/ui/viewer.cljs")
(def ^:private render-path "render-wasm/src/render.rs")

(def ^:private viewer-before
  "(ns app.main.ui.viewer)\n\n(defn get-title\n  [file]\n  (:name file))\n\n(defn kept [] 1)\n")

(def ^:private viewer-after
  "(ns app.main.ui.viewer)\n\n(defn get-title\n  [file]\n  (str (:name file) \"!\"))\n\n(defn kept [] 1)\n")

(def ^:private render-before
  "fn sort_z_index(ids: Vec<u32>) -> Vec<u32> {\n    ids\n}\n")

(def ^:private render-after
  "fn sort_z_index(mut ids: Vec<u32>) -> Vec<u32> {\n    ids.sort();\n    ids\n}\n")

(defn- hash-of
  [text]
  (override/get-source-hash text))

(defn- manifest-text
  [commit]
  (str "id: tilt\n"
       "name: Tilt\n"
       "core-commit: \"" commit "\"\n"
       "overrides:\n"
       "  - target: app.main.ui.viewer/get-title\n"
       "    with: exp.tilt.viewer/get-title\n"
       "    hash: \"" (hash-of "(defn get-title\n  [file]\n  (:name file))") "\"\n"
       "  - target: app.main.ui.viewer/kept\n"
       "    with: exp.tilt.viewer/kept\n"
       "    hash: \"" (hash-of "(defn kept [] 1)") "\"\n"
       "  - target: render.rs::sort_z_index\n"
       "    with: crate::exp::tilt::sort_z_index\n"
       "    hash: \"" (hash-of "fn sort_z_index(ids: Vec<u32>) -> Vec<u32> {\n    ids\n}") "\"\n"))

(defn- with-core
  "Calls `f` with a core repository whose first commit holds the
  `before` files and whose working tree holds the `after` ones, and the
  first commit's id."
  [f]
  (let [dir (h/temp-dir)]
    (try
      (let [commit (h/init-repo dir {viewer-path viewer-before render-path render-before})]
        (h/write-files dir {viewer-path viewer-after render-path render-after})
        (f dir commit))
      (finally
        (h/delete-dir dir)))))

(defn- check
  [dir commit]
  (let [manifest (manifest/parse (manifest-text commit))]
    (refresh/check manifest
                   #(refresh/read-core-file dir source/working-tree %)
                   #(refresh/read-core-file dir commit %))))

(t/deftest changed-targets-are-stale
  (with-core
    (fn [dir commit]
      (t/is (= [["app.main.ui.viewer/get-title" :stale]
                ["app.main.ui.viewer/kept" :fresh]
                ["render.rs::sort_z_index" :stale]]
               (mapv (juxt :target :status) (check dir commit)))))))

(t/deftest a-missing-target-is-reported
  (with-core
    (fn [dir commit]
      (h/write-files dir {viewer-path "(ns app.main.ui.viewer)\n"})
      (t/is (= :missing (:status (first (check dir commit))))))))

(t/deftest the-report-shows-how-a-target-changed
  (with-core
    (fn [dir commit]
      (let [report (refresh/format-report (check dir commit) commit)]
        (t/is (str/includes? report "3 overrides: 1 fresh, 2 stale, 0 missing in core."))
        (t/is (str/includes? report (str "Changes since " commit ":\n (defn get-title\n   [file]\n-  (:name file))\n+  (str (:name file) \"!\"))")))
        (t/is (str/includes? report "+    ids.sort();"))))))

(t/deftest a-line-diff-keeps-common-lines
  (t/is (= [" a" "-b" "+x" " c" "+d"] (refresh/get-line-diff "a\nb\nc" "a\nx\nc\nd"))))

(t/deftest accepting-rewrites-only-stale-hashes-and-the-commit
  (with-core
    (fn [dir commit]
      (let [text     (manifest-text commit)
            results  (check dir commit)
            accepted (refresh/accept text results "fedcba9")
            parsed   (manifest/parse accepted)]
        (t/is (= "fedcba9" (:core-commit parsed)))
        (t/is (= [(hash-of "(defn get-title\n  [file]\n  (str (:name file) \"!\"))")
                  (hash-of "(defn kept [] 1)")
                  (hash-of "fn sort_z_index(mut ids: Vec<u32>) -> Vec<u32> {\n    ids.sort();\n    ids\n}")]
                 (mapv :hash (:overrides parsed))))
        (t/is (= (count (str/split-lines text)) (count (str/split-lines accepted))))
        (t/is (every? #(= :fresh (:status %))
                      (refresh/check parsed
                                     #(refresh/read-core-file dir source/working-tree %)
                                     nil)))))))

(t/deftest accepting-adds-a-missing-core-commit-after-the-id
  (let [text "id: tilt\nname: Tilt\noverrides: []\n"]
    (t/is (= "id: tilt\ncore-commit: \"abc1234\"\nname: Tilt\noverrides: []\n"
             (refresh/accept text [] "abc1234")))))
