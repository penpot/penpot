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
   [kitchen.registry :as registry]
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

(t/deftest get-folder-files-reads-one-folder-at-the-commit
  (let [repo   (io/file *dir* "repo")
        commit (h/init-repo repo {"a/experiment.yaml" "id: a\n"
                                  "a/frontend/src/exp/a/core.cljs" "(ns exp.a.core)\n"
                                  "ab/experiment.yaml" "id: ab\n"
                                  "README.md" "experiments\n"})]
    (spit (io/file repo "a/experiment.yaml") "id: changed\n")
    (t/is (= {"experiment.yaml" "id: a\n" "frontend/src/exp/a/core.cljs" "(ns exp.a.core)\n"}
             (read-texts (source/get-folder-files repo commit "a"))))))

(t/deftest get-folder-files-reads-one-folder-of-the-working-tree
  (let [repo (io/file *dir* "repo")]
    (h/init-repo repo {"a/experiment.yaml" "id: a\n" "b/experiment.yaml" "id: b\n"})
    (spit (io/file repo "a/new.txt") "untracked\n")
    (t/is (= {"experiment.yaml" "id: a\n" "new.txt" "untracked\n"}
             (read-texts (source/get-folder-files repo source/working-tree "a"))))))

(t/deftest get-folder-files-without-a-folder-reads-the-whole-repository
  (let [repo   (io/file *dir* "repo")
        commit (h/init-repo repo {"experiment.yaml" "id: a\n"})]
    (t/is (= {"experiment.yaml" "id: a\n"}
             (read-texts (source/get-folder-files repo commit nil))))))

(t/deftest get-entries-reads-the-repository-the-path-and-the-commit
  (let [file (io/file *dir* "registry.yaml")]
    (spit file (str "experiments:\n"
                    "  - id: a\n"
                    "    repository: https://example.com/experiments.git\n"
                    "    path: a/\n"
                    "    commit: abc123\n"
                    "  - id: b\n"
                    "    repository: https://example.com/b.git\n"
                    "    commit: def456\n"))
    (t/is (= [{:id "a" :repository "https://example.com/experiments.git" :path "a" :commit "abc123" :local nil}
              {:id "b" :repository "https://example.com/b.git" :path nil :commit "def456" :local nil}]
             (registry/get-entries file)))))

(t/deftest get-entries-resolves-a-local-folder-against-the-registry
  (let [file (io/file *dir* "registry" "registry.yaml")]
    (io/make-parents file)
    (spit file "experiments:\n  - id: a\n    local: ../work/a\n")
    (let [[entry] (registry/get-entries file)]
      (t/is (= {:id "a" :repository nil :path nil :commit nil} (dissoc entry :local)))
      (t/is (= (.getCanonicalFile (io/file *dir* "work" "a"))
               (.getCanonicalFile ^java.io.File (:local entry)))))))

(t/deftest get-disk-files-reads-a-folder-outside-git
  (let [dir (io/file *dir* "work" "a")]
    (h/write-files dir {"experiment.yaml" "id: a\n"
                        "frontend/src/exp/a/core.cljs" "(ns exp.a.core)\n"
                        ".git/HEAD" "ref: refs/heads/main\n"})
    (t/is (= {"experiment.yaml" "id: a\n" "frontend/src/exp/a/core.cljs" "(ns exp.a.core)\n"}
             (read-texts (source/get-disk-files dir))))))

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

(t/deftest get-stamps-change-when-a-file-changes
  (let [repo (io/file *dir* "repo")]
    (h/init-repo repo {"a.txt" "a"})
    (let [before (source/get-stamps repo [])]
      (spit (io/file repo "a.txt") "longer")
      (spit (io/file repo "new.txt") "new")
      (let [after (source/get-stamps repo [])]
        (t/is (= ["a.txt"] (keys before)))
        (t/is (= #{"a.txt" "new.txt"} (set (keys after))))
        (t/is (not= (get before "a.txt") (get after "a.txt")))))))

(t/deftest sync-tree-replaces-a-folder-with-a-link
  (let [out (io/file *dir* "out")]
    (tree/sync-tree out (h/text-files {"public/js/main.js" "built"}))
    (tree/sync-tree out {"public" {:link "../core-public"}})
    (t/is (java.nio.file.Files/isSymbolicLink (.toPath (io/file out "public"))))))

(t/deftest sync-tree-never-deletes-through-a-link
  (let [out  (io/file *dir* "out")
        core (io/file *dir* "core-public")]
    (tree/sync-tree out (h/text-files {"public/js/main.js" "woven"}))
    (h/write-files core {"js/main.js" "core"})
    (t/is (= 0 (:deleted (tree/sync-tree out {"public" {:link "../core-public"}}))))
    (t/is (= "core" (slurp (io/file core "js/main.js"))))))

(t/deftest sync-tree-refuses-to-write-through-a-link
  (let [out  (io/file *dir* "out")
        core (io/file *dir* "core-public")]
    (h/write-files core {"js/main.js" "core"})
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (tree/sync-tree out (into (sorted-map)
                                             (merge {"public" {:link "../core-public"}}
                                                    (h/text-files {"public/js/main.js" "woven"}))))))
    (t/is (= "core" (slurp (io/file core "js/main.js"))))))

(t/deftest sync-tree-leaves-a-stale-path-that-became-a-folder
  ;; The weaver wrote a link at `public`; a build then made it a folder.
  (let [out (io/file *dir* "out")]
    (tree/sync-tree out {"public" {:link "../core-public"}})
    (.delete (io/file out "public"))
    (h/write-files out {"public/js/main.js" "built"})
    (t/is (= 0 (:deleted (tree/sync-tree out (h/text-files {"a.txt" "a"})))))
    (t/is (= "built" (slurp (io/file out "public/js/main.js"))))))

(t/deftest remove-folders-drops-the-folders-and-what-they-hold
  (t/is (= {"frontend/resources/public-api.md" "kept"
            "frontend/src/app/main.cljs"        "kept"}
           (source/remove-folders {"frontend/resources/public"             "link"
                                   "frontend/resources/public/js/main.js"  "built"
                                   "frontend/resources/public-api.md"      "kept"
                                   "frontend/src/app/main.cljs"            "kept"}
                                  ["frontend/resources/public"]))))

(t/deftest sync-tree-keeps-executable-files-executable
  (let [out (io/file *dir* "out")]
    (tree/sync-tree out (h/text-files {"build" "#!/bin/sh" "notes.txt" "a"}) #{"build"})
    (t/is (.canExecute (io/file out "build")))
    (t/is (not (.canExecute (io/file out "notes.txt"))))))

(t/deftest sync-tree-marks-an-unchanged-file-executable
  (let [out   (io/file *dir* "out")
        files (h/text-files {"build" "#!/bin/sh"})]
    (tree/sync-tree out files)
    (t/is (= {:written 0 :deleted 0 :unchanged 1} (tree/sync-tree out files #{"build"})))
    (t/is (.canExecute (io/file out "build")))))
