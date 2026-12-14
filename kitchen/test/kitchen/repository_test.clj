;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.repository-test
  "Finding an experiment's repository by URL: the weaver's own clone,
  fetched when a commit is missing, or a local checkout."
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

(defn- get-sources
  ([]
   (get-sources {}))
  ([checkouts]
   {:cache (io/file *dir* "cache") :checkouts checkouts}))

(t/deftest fetch-repository-dir-clones-the-repository-once
  (let [origin (io/file *dir* "origin")
        commit (h/init-repo origin {"a/experiment.yaml" "id: a\n" "b/experiment.yaml" "id: b\n"})
        url    (get-url origin)
        dir    (repository/fetch-repository-dir (get-sources) url commit)]
    (t/is (= {"experiment.yaml" "id: a\n"}
             (read-texts (source/get-folder-files dir commit "a"))))
    (t/is (= [dir] (vec (.listFiles (io/file *dir* "cache")))))
    (t/is (= dir (repository/fetch-repository-dir (get-sources) url commit)))))

(t/deftest fetch-repository-dir-fetches-a-commit-made-after-the-clone
  (let [origin (io/file *dir* "origin")
        first  (h/init-repo origin {"a/experiment.yaml" "id: a\n"})
        url    (get-url origin)
        _      (repository/fetch-repository-dir (get-sources) url first)
        _      (spit (io/file origin "a/experiment.yaml") "id: changed\n")
        _      (h/git origin "commit" "-q" "-am" "Change")
        second (h/git origin "rev-parse" "HEAD")
        dir    (repository/fetch-repository-dir (get-sources) url second)]
    (t/is (= {"experiment.yaml" "id: changed\n"}
             (read-texts (source/get-folder-files dir second "a"))))))

(t/deftest fetch-repository-dir-fails-for-a-commit-the-repository-lacks
  (let [origin (io/file *dir* "origin")
        _      (h/init-repo origin {"a/experiment.yaml" "id: a\n"})]
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"is not in"
                            (repository/fetch-repository-dir
                             (get-sources) (get-url origin) "0123456789abcdef0123456789abcdef01234567")))))

(t/deftest fetch-repository-dir-reads-a-pinned-commit-from-the-checkout
  (let [origin (io/file *dir* "origin")
        commit (h/init-repo origin {"a/experiment.yaml" "id: a\n"})
        url    "https://example.invalid/experiments.git"]
    (t/is (= origin (repository/fetch-repository-dir (get-sources {url origin}) url commit)))
    (t/is (not (.exists (io/file *dir* "cache"))))))

(t/deftest fetch-repository-dir-reads-the-working-tree-from-the-checkout
  (let [checkout (io/file *dir* "checkout")
        url      "https://example.invalid/experiments.git"]
    (h/init-repo checkout {"a/experiment.yaml" "id: a\n"})
    (spit (io/file checkout "a/experiment.yaml") "id: edited\n")
    (let [dir (repository/fetch-repository-dir (get-sources {url checkout}) url source/working-tree)]
      (t/is (= {"experiment.yaml" "id: edited\n"}
               (read-texts (source/get-folder-files dir source/working-tree "a")))))))

(t/deftest fetch-repository-dir-needs-a-checkout-for-the-working-tree
  (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a local checkout"
                          (repository/fetch-repository-dir
                           (get-sources) "https://example.invalid/experiments.git" source/working-tree))))

(t/deftest get-checkouts-resolves-checkouts-against-the-file
  (let [file (io/file *dir* "kitchen" "checkouts.yaml")]
    (io/make-parents file)
    (spit file "https://example.invalid/experiments.git: ../experiments\n")
    (t/is (= {"https://example.invalid/experiments.git" (io/file *dir* "kitchen" "../experiments")}
             (repository/get-checkouts file)))
    (t/is (= {} (repository/get-checkouts (io/file *dir* "missing.yaml"))))))
