;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.repository-test
  "Reading a registry entry's experiment: a local folder, or a folder of
  a repository by URL, from the weaver's own clone, fetched when a
  commit is missing."
  (:require
   [clojure.java.io :as io]
   [clojure.test :as t]
   [kitchen.helpers :as h]
   [kitchen.repository :as repository]
   [kitchen.source :as source]))

(def ^:dynamic *dir* nil)

(t/use-fixtures :each
  (fn [test]
    (let [dir (h/temp-dir)]
      (try
        (binding [*dir* dir]
          (test))
        (finally
          (h/delete-dir dir))))))

(defn- get-url
  [dir]
  (str "file://" (.getCanonicalPath (io/file dir))))

(defn- read-texts
  [files]
  (into {} (map (fn [[path data]] [path (h/to-text data)])) files))

(defn- get-cache
  []
  (io/file *dir* "cache"))

(t/deftest fetch-repository-dir-clones-the-repository-once
  (let [origin (io/file *dir* "origin")
        commit (h/init-repo origin {"a/experiment.yaml" "id: a\n" "b/experiment.yaml" "id: b\n"})
        url    (get-url origin)
        dir    (repository/fetch-repository-dir (get-cache) url commit)]
    (t/is (= {"experiment.yaml" "id: a\n"}
             (read-texts (source/get-folder-files dir commit "a"))))
    (t/is (= [dir] (vec (.listFiles (get-cache)))))
    (t/is (= dir (repository/fetch-repository-dir (get-cache) url commit)))))

(t/deftest fetch-repository-dir-fetches-a-commit-made-after-the-clone
  (let [origin (io/file *dir* "origin")
        first  (h/init-repo origin {"a/experiment.yaml" "id: a\n"})
        url    (get-url origin)
        _      (repository/fetch-repository-dir (get-cache) url first)
        _      (spit (io/file origin "a/experiment.yaml") "id: changed\n")
        _      (h/git origin "commit" "-q" "-am" "Change")
        second (h/git origin "rev-parse" "HEAD")
        dir    (repository/fetch-repository-dir (get-cache) url second)]
    (t/is (= {"experiment.yaml" "id: changed\n"}
             (read-texts (source/get-folder-files dir second "a"))))))

(t/deftest fetch-repository-dir-fails-for-a-commit-the-repository-lacks
  (let [origin (io/file *dir* "origin")
        _      (h/init-repo origin {"a/experiment.yaml" "id: a\n"})]
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"is not in"
                            (repository/fetch-repository-dir
                             (get-cache) (get-url origin) "0123456789abcdef0123456789abcdef01234567")))))

(t/deftest fetch-entry-files-reads-a-local-folder-as-it-is
  (let [dir (io/file *dir* "work" "a")]
    (h/write-files dir {"experiment.yaml" "id: a\n"})
    (t/is (= {"experiment.yaml" "id: a\n"}
             (read-texts (repository/fetch-entry-files (get-cache) {:id "a" :local dir} false))))))

(t/deftest fetch-entry-files-reads-a-repository-folder-at-the-commit
  (let [origin (io/file *dir* "origin")
        commit (h/init-repo origin {"a/experiment.yaml" "id: a\n"})
        entry  {:id "a" :repository (get-url origin) :path "a" :commit commit}]
    (t/is (= {"experiment.yaml" "id: a\n"}
             (read-texts (repository/fetch-entry-files (get-cache) entry true))))))

(t/deftest fetch-entry-files-pinned-only-refuses-local-entries
  (let [dir (io/file *dir* "work" "a")]
    (h/write-files dir {"experiment.yaml" "id: a\n"})
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"local entries are for development"
                            (repository/fetch-entry-files (get-cache) {:id "a" :local dir} true)))))

(t/deftest fetch-entry-files-refuses-working-tree-as-a-commit
  (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"working-tree is not a commit"
                          (repository/fetch-entry-files
                           (get-cache)
                           {:id "a" :repository "https://example.invalid/a.git" :commit source/working-tree}
                           false))))

(t/deftest fetch-entry-files-refuses-an-entry-with-both-sources-or-none
  (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"not both"
                          (repository/fetch-entry-files
                           (get-cache) {:id "a" :local (io/file *dir*) :repository "https://example.invalid/a.git"} false)))
  (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a repository or a local folder"
                          (repository/fetch-entry-files (get-cache) {:id "a"} false))))
