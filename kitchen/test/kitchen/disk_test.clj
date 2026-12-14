;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.disk-test
  "Reading experiments from git and writing the woven tree."
  (:require
   [clojure.java.io :as io]
   [clojure.test :as t]
   [kitchen.helpers :as h]
   [kitchen.source :as source]
   [kitchen.tree :as tree]))

(def ^:dynamic *dir* nil)

(t/use-fixtures :each
  (fn [test]
    (let [dir (h/temp-dir)]
      (try
        (binding [*dir* dir]
          (test))
        (finally
          (h/delete-dir dir))))))

(defn- read-texts
  [files]
  (into {} (map (fn [[path data]] [path (h/to-text data)])) files))

(t/deftest get-files-reads-the-pinned-commit
  (let [repo   (io/file *dir* "repo")
        commit (h/init-repo repo {"experiment.yaml" "id: a\n" "frontend/src/exp/a/core.cljs" "(ns exp.a.core)\n"})]
    (spit (io/file repo "experiment.yaml") "id: changed\n")
    (t/is (= {"experiment.yaml" "id: a\n" "frontend/src/exp/a/core.cljs" "(ns exp.a.core)\n"}
             (read-texts (source/get-files repo commit []))))))

(t/deftest get-files-reads-the-working-tree
  (let [repo (io/file *dir* "repo")]
    (h/init-repo repo {"experiment.yaml" "id: a\n" ".gitignore" "ignored.txt\n"})
    (spit (io/file repo "experiment.yaml") "id: changed\n")
    (spit (io/file repo "new.txt") "untracked\n")
    (spit (io/file repo "ignored.txt") "ignored\n")
    (t/is (= {".gitignore" "ignored.txt\n" "experiment.yaml" "id: changed\n" "new.txt" "untracked\n"}
             (read-texts (source/get-files repo source/working-tree []))))))

(t/deftest get-files-limits-to-the-given-paths
  (let [repo (io/file *dir* "repo")]
    (h/init-repo repo {"frontend/a.cljs" "a" "backend/b.clj" "b"})
    (t/is (= ["frontend/a.cljs"]
             (keys (source/get-files repo source/working-tree ["frontend"]))))))

(t/deftest sync-tree-writes-the-files
  (let [out (io/file *dir* "out")]
    (t/is (= {:written 2 :deleted 0 :unchanged 0}
             (tree/sync-tree out (h/text-files {"a.txt" "a" "sub/b.txt" "b"}))))
    (t/is (= "b" (slurp (io/file out "sub/b.txt"))))))

(t/deftest sync-tree-twice-writes-nothing-the-second-time
  (let [out   (io/file *dir* "out")
        files (h/text-files {"a.txt" "a" "sub/b.txt" "b"})]
    (tree/sync-tree out files)
    (t/is (= {:written 0 :deleted 0 :unchanged 2} (tree/sync-tree out files)))))

(t/deftest sync-tree-deletes-files-it-wrote-before-only
  (let [out (io/file *dir* "out")]
    (tree/sync-tree out (h/text-files {"a.txt" "a" "b.txt" "b"}))
    (spit (io/file out "build-output.js") "built")
    (t/is (= {:written 0 :deleted 1 :unchanged 1}
             (tree/sync-tree out (h/text-files {"a.txt" "a"}))))
    (t/is (not (.exists (io/file out "b.txt"))))
    (t/is (.exists (io/file out "build-output.js")))))

(t/deftest sync-tree-writes-links
  (let [out (io/file *dir* "out")]
    (tree/sync-tree out {"node_modules" {:link "../elsewhere/node_modules"}})
    (t/is (= "../elsewhere/node_modules"
             (str (java.nio.file.Files/readSymbolicLink (.toPath (io/file out "node_modules"))))))))
