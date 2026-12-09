;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.test-tmp-dir-test
  (:require
   [app.storage.tmp :as tmp]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.fs :as fs])
  (:import
   java.nio.file.attribute.PosixFilePermissions
   java.nio.file.Files
   java.nio.file.LinkOption))

(t/deftest isolated-cleanup-preserves-sibling
  (fs/create-dir "/tmp/penpot")
  (let [attrs (PosixFilePermissions/asFileAttribute
               (PosixFilePermissions/fromString "rwx------"))
        a     (Files/createTempDirectory (fs/path "/tmp/penpot") "test-run-" (into-array java.nio.file.attribute.FileAttribute [attrs]))
        b     (Files/createTempDirectory (fs/path "/tmp/penpot") "test-run-" (into-array java.nio.file.attribute.FileAttribute [attrs]))]
    (try
      (spit (str (fs/path a "file")) "a")
      (spit (str (fs/path b "file")) "b")
      (with-redefs [th/get-isolated-test-tmp-dir (constantly (str a))]
        (t/is (thrown? Exception (th/clean-test-tmp-dir b)))
        (th/clean-test-tmp-dir a))
      (t/is (fs/exists? a))
      (t/is (not (fs/exists? (fs/path a "file"))))
      (t/is (= "b" (slurp (str (fs/path b "file")))))
      (finally
        (fs/delete a)
        (fs/delete b)))))

(t/deftest isolated-cleanup-rejects-root-and-outside-paths
  (t/is (thrown? Exception (th/clean-test-tmp-dir (fs/path "/tmp/penpot"))))
  (t/is (thrown? Exception (th/clean-test-tmp-dir (fs/path "/tmp")))))

(t/deftest isolated-cleanup-rejects-symlink
  (fs/create-dir "/tmp/penpot")
  (let [attrs (PosixFilePermissions/asFileAttribute
               (PosixFilePermissions/fromString "rwx------"))
        dir   (Files/createTempDirectory (fs/path "/tmp/penpot") "test-run-" (into-array java.nio.file.attribute.FileAttribute [attrs]))
        link  (fs/path "/tmp/penpot" (str "test-link-" (random-uuid)))]
    (try
      (Files/createSymbolicLink link dir (make-array java.nio.file.attribute.FileAttribute 0))
      (t/is (thrown? Exception (th/clean-test-tmp-dir link)))
      (t/is (Files/exists dir (make-array LinkOption 0)))
      (finally
        (fs/delete link)
        (fs/delete dir)))))

(t/deftest temporary-storage-uses-isolated-directory
  (fs/create-dir "/tmp/penpot")
  (let [attrs (PosixFilePermissions/asFileAttribute
               (PosixFilePermissions/fromString "rwx------"))
        dir   (Files/createTempDirectory (fs/path "/tmp/penpot") "test-run-" (into-array java.nio.file.attribute.FileAttribute [attrs]))]
    (try
      (with-redefs [th/get-isolated-test-tmp-dir (constantly (str dir))]
        (th/with-test-tmp-dir
          (fn []
            (let [file (tmp/tempfile*)
                  path (tmp/temp-path)]
              (t/is (= dir (.getParent file)))
              (t/is (= dir (.getParent path)))))))
      (finally
        (fs/delete dir)))))
