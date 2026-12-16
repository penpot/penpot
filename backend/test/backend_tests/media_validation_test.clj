;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.media-validation-test
  (:require
   [app.common.media :as cm]
   [app.config :as cf]
   [app.media.validation :as media.v]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.fs :as fs]
   [datoteka.io :as io])
  (:import
   java.nio.file.attribute.FileAttribute
   java.nio.file.Files))

(t/deftest check-media-type
  (t/testing "matching png passes through"
    (let [path   (th/tempfile "backend_tests/test_files/sample.png")
          upload {:filename "sample.png" :size 1234 :path path :mtype "image/png"}]
      (t/is (= upload (media.v/check-media-type upload)))))
  (t/testing "matching jpeg passes through"
    (let [path   (th/tempfile "backend_tests/test_files/sample.jpg")
          upload {:filename "sample.jpg" :size 7923 :path path :mtype "image/jpeg"}]
      (t/is (= upload (media.v/check-media-type upload)))))
  (t/testing "svg with prolog passes through"
    (let [path   (th/tempfile "backend_tests/test_files/sample2.svg")
          upload {:filename "sample.svg" :size 1234 :path path :mtype "image/svg+xml"}]
      (t/is (= upload (media.v/check-media-type upload)))))
  (t/testing "svg with comment and doctype passes through"
    (let [path   (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "penpot-test-svg-")
          _      (spit (str path) (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                                       "<!-- a comment -->\n"
                                       "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" "
                                       "\"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\">\n"
                                       (slurp (io/resource "backend_tests/test_files/sample1.svg"))))
          upload {:filename "sample.svg" :size 1234 :path path :mtype "image/svg+xml"}]
      (t/is (= upload (media.v/check-media-type upload)))))
  (t/testing "svg with utf-8 comment passes through"
    (let [path   (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "penpot-test-usvg-")
          _      (spit (str path) (str "<!-- café con ñ y emojis \uD83D\uDE00 -->\n"
                                       (slurp (io/resource "backend_tests/test_files/sample1.svg"))))
          upload {:filename "sample.svg" :size 1234 :path path :mtype "image/svg+xml"}]
      (t/is (= upload (media.v/check-media-type upload)))))
  (t/testing "matching bom svg with prolog passes through"
    (let [path   (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "penpot-test-bom-svg-")
          _      (spit (str path) (str "\uFEFF<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                                       "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect width=\"10\" height=\"10\"/></svg>"))
          upload {:filename "bom.svg" :size 1234 :path path :mtype "image/svg+xml"}]
      (t/is (= upload (media.v/check-media-type upload)))))
  (t/testing "matching bom svg without prolog passes through"
    (let [path   (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "penpot-test-bom-svg2-")
          _      (spit (str path) (str "\uFEFF<svg xmlns=\"http://www.w3.org/2000/svg\"><rect width=\"10\" height=\"10\"/></svg>"))
          upload {:filename "bom2.svg" :size 1234 :path path :mtype "image/svg+xml"}]
      (t/is (= upload (media.v/check-media-type upload)))))
  (t/testing "bom plain text declared as svg is rejected"
    (let [path   (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "penpot-test-bom-txt-")
          _      (spit (str path) "\uFEFFjust some text, no markup at all")
          upload {:filename "evil.svg" :size 1234 :path path :mtype "image/svg+xml"}
          error  (try (media.v/check-media-type upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :media-type-mismatch))))
  (t/testing "plain text declared as svg is rejected"
    (let [path   (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "penpot-test-txt-")
          _      (spit (str path) "just some text, no markup at all")
          upload {:filename "evil.svg" :size 1234 :path path :mtype "image/svg+xml"}
          error  (try (media.v/check-media-type upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :media-type-mismatch))))
  (t/testing "uppercase svg root is rejected"
    (let [path   (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "penpot-test-usvg-")
          _      (spit (str path) "<SVG xmlns=\"http://www.w3.org/2000/svg\"></SVG>")
          upload {:filename "upper.svg" :size 1234 :path path :mtype "image/svg+xml"}
          error  (try (media.v/check-media-type upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :media-type-mismatch))))
  (t/testing "matching font passes through"
    (let [path   (th/tempfile "backend_tests/test_files/font-1.ttf")
          upload {:filename "font.ttf" :size 1234 :path path :mtype "font/ttf"}]
      (t/is (= upload (media.v/check-media-type upload cm/font-types)))))
  (t/testing "matching woff passes through"
    (let [path   (th/tempfile "backend_tests/test_files/font-1.woff")
          upload {:filename "font.woff" :size 1234 :path path :mtype "font/woff"}]
      (t/is (= upload (media.v/check-media-type upload cm/font-types)))))
  (t/testing "matching woff2 passes through"
    (let [path   (th/tempfile "backend_tests/test_files/font-1.woff2")
          upload {:filename "font.woff2" :size 1234 :path path :mtype "font/woff2"}]
      (t/is (= upload (media.v/check-media-type upload cm/font-types)))))
  (t/testing "matching otf passes through"
    (let [path   (th/tempfile "backend_tests/test_files/font-1.otf")
          upload {:filename "font.otf" :size 1234 :path path :mtype "font/otf"}]
      (t/is (= upload (media.v/check-media-type upload cm/font-types)))))
  (t/testing "matching webp passes through"
    (let [path   (th/tempfile "backend_tests/test_files/sample.webp")
          upload {:filename "sample.webp" :size 1234 :path path :mtype "image/webp"}]
      (t/is (= upload (media.v/check-media-type upload)))))
  (t/testing "png bytes declared as jpeg are rejected"
    (let [path   (th/tempfile "backend_tests/test_files/sample.png")
          upload {:filename "sample.png" :size 1234 :path path :mtype "image/jpeg"}
          error  (try (media.v/check-media-type upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :media-type-mismatch))))
  (t/testing "octet-stream declared for png is rejected"
    (let [path   (th/tempfile "backend_tests/test_files/sample.png")
          upload {:filename "sample.png" :size 1234 :path path :mtype "application/octet-stream"}
          error  (try (media.v/check-media-type upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :media-type-not-allowed))))
  (t/testing "png bytes declared as svg are rejected"
    (let [path   (th/tempfile "backend_tests/test_files/sample.png")
          upload {:filename "sample.png" :size 1234 :path path :mtype "image/svg+xml"}
          error  (try (media.v/check-media-type upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :media-type-mismatch))))
  (t/testing "disallowed real type is rejected"
    (let [path   (th/tempfile "backend_tests/test_files/file-with-library.penpot")
          upload {:filename "bundle.penpot" :size 1234 :path path :mtype "application/zip"}
          error  (try (media.v/check-media-type upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :media-type-not-allowed)))))

(defn- sparse-file!
  "Grow the file at `path` to `size` bytes without writing them. The
  file stays sparse so no disk is used, while `fs/size` still reports
  the full length."
  [path size]
  (with-open [raf (java.io.RandomAccessFile. (str path) "rw")]
    (.setLength raf size))
  path)

(t/deftest check-media-size
  (t/testing "small file passes even when the declared size lies upwards"
    (let [path   (th/tempfile "backend_tests/test_files/sample.jpg")
          upload {:filename "sample.jpg" :size (* 1024 1024 31) :path path :mtype "image/jpeg"}]
      (t/is (= upload (media.v/check-media-size upload)))))
  (t/testing "file over the limit is rejected even when declared size lies downwards"
    (let [path   (sparse-file! (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "penpot-test-big-")
                               (* 1024 1024 31))
          upload {:filename "big.jpg" :size 1 :path path :mtype "image/jpeg"}
          error  (try (media.v/check-media-size upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :restriction))
      (t/is (th/ex-of-code? error :media-max-file-size-reached))))
  (t/testing "missing file fails closed with the path code"
    (let [upload {:filename "gone.jpg" :size 1 :path (fs/path (th/get-test-tmp-dir) "no-such-file-12345.jpg")
                  :mtype "image/jpeg"}
          error  (try (media.v/check-media-size upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :params-validation)))))

(t/deftest check-font-size
  (t/testing "small font passes even when the declared size lies upwards"
    (let [path   (th/tempfile "backend_tests/test_files/font-1.ttf")
          upload {:filename "font.ttf" :size (* 1024 1024 31) :path path :mtype "font/ttf"}]
      (t/is (= upload (media.v/check-font-size upload)))))
  (t/testing "font over the limit is rejected even when declared size lies downwards"
    (let [path   (sparse-file! (fs/create-tempfile :dir (th/get-test-tmp-dir) :prefix "penpot-test-big-font-")
                               (* 1024 1024 31))
          upload {:filename "big.ttf" :size 1 :path path :mtype "font/ttf"}
          error  (try (media.v/check-font-size upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :restriction))
      (t/is (th/ex-of-code? error :font-max-file-size-reached)))))

(t/deftest check-upload-path
  (t/testing "tempfile under /tmp/penpot passes through"
    (let [path   (th/tempfile "backend_tests/test_files/sample.jpg")
          upload {:filename "sample.jpg" :size 7923 :path path :mtype "image/jpeg"}]
      (t/is (= upload (media.v/check-upload-path upload)))))
  (t/testing "system file outside temp is rejected"
    (let [upload {:filename "x.png" :size 1 :path (fs/path "/etc/passwd") :mtype "image/png"}
          error  (try (media.v/check-upload-path upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :params-validation))))
  (t/testing "missing file is rejected"
    (let [upload {:filename "x.png" :size 1 :path (fs/path (th/get-test-tmp-dir) "no-such-file-12345.png") :mtype "image/png"}
          error  (try (media.v/check-upload-path upload) nil
                      (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :params-validation)))))

(t/deftest upload-path-rejects-symlink-escape
  (fs/create-dir (th/get-test-tmp-dir))
  (let [outside (fs/create-tempfile :prefix "penpot-outside-")
        link    (fs/path (th/get-test-tmp-dir) (str "escape-" (random-uuid)))]
    (try
      (Files/createSymbolicLink link outside (make-array FileAttribute 0))
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (media.v/check-upload-path {:path link})))
      (finally
        (fs/delete link)
        (fs/delete outside)))))

(t/deftest upload-path-rejects-real-sibling-and-traversal
  (fs/create-dir "/tmp/penpot")
  (let [outside (fs/create-tempfile :dir "/tmp" :prefix "penpot-sibling-")
        sibling {:path outside}
        traversal {:path (fs/path "/tmp/penpot" ".." (str (.getFileName outside)))}]
    (try
      (t/is (thrown? clojure.lang.ExceptionInfo (media.v/check-upload-path sibling)))
      (t/is (thrown? clojure.lang.ExceptionInfo (media.v/check-upload-path traversal)))
      (finally
        (fs/delete outside)))))

(t/deftest avif-is-sniffed-from-its-ftyp-box
  (let [path (th/tempfile "backend_tests/test_files/sample.avif")]
    (t/is (= "image/avif" (media.v/detect-mtype path)))))

(t/deftest avif-uploads-need-the-flag
  (let [path   (th/tempfile "backend_tests/test_files/sample.avif")
        upload {:filename "sample.avif" :size 353 :path path :mtype "image/avif"}]
    (t/is (= upload (media.v/check-media-type upload (cm/get-upload-image-types #{:avif-uploads}))))
    (let [cause (try
                  (media.v/check-media-type upload (cm/get-upload-image-types #{}))
                  nil
                  (catch clojure.lang.ExceptionInfo cause cause))]
      (t/is (= :media-type-not-allowed (:code (ex-data cause)))))))

(t/deftest a-png-declared-as-avif-is-rejected
  (let [path   (th/tempfile "backend_tests/test_files/sample.png")
        upload {:filename "sample.avif" :size 1234 :path path :mtype "image/avif"}
        cause  (try
                 (media.v/check-media-type upload (cm/get-upload-image-types #{:avif-uploads}))
                 nil
                 (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= :media-type-mismatch (:code (ex-data cause))))))

;; --- Audio

(defn- audio-upload
  [file mtype]
  (let [path (th/tempfile (str "backend_tests/test_files/" file))]
    {:filename file :size 1 :path path :mtype mtype}))

(t/deftest audio-types-are-sniffed-from-their-bytes
  (doseq [[file mtype] [["sample.mp3" "audio/mpeg"]
                        ["sample.wav" "audio/wav"]
                        ["sample.ogg" "audio/ogg"]
                        ["sample.m4a" "audio/mp4"]]]
    (t/is (= mtype (media.v/get-audio-type (media.v/read-audio-head (:path (audio-upload file mtype)))))
          file))
  (t/is (nil? (media.v/get-audio-type (media.v/read-audio-head (:path (audio-upload "fake.mp3" "audio/mpeg")))))))

(t/deftest an-audio-upload-gets-its-canonical-type
  (t/is (= "audio/mpeg" (:mtype (media.v/check-audio (audio-upload "sample.mp3" "audio/mp3")))))
  (t/is (= "audio/wav" (:mtype (media.v/check-audio (audio-upload "sample.wav" "audio/x-wav"))))))

(t/deftest an-audio-upload-of-other-bytes-is-rejected
  (let [error (try (media.v/check-audio (audio-upload "fake.mp3" "audio/mpeg")) nil
                   (catch Exception cause (ex-data cause)))]
    (t/is (= [:validation :media-type-mismatch] ((juxt :type :code) error)))))

(t/deftest an-upload-of-no-audio-type-is-rejected
  (let [error (try (media.v/check-audio (audio-upload "sample.mp3" "audio/midi")) nil
                   (catch Exception cause (ex-data cause)))]
    (t/is (= [:validation :media-type-not-allowed] ((juxt :type :code) error)))))

(t/deftest an-audio-upload-over-the-limit-is-rejected
  (with-redefs [cf/config (assoc cf/config :audio-max-file-size 10)]
    (let [error (try (media.v/check-audio (audio-upload "sample.mp3" "audio/mpeg")) nil
                     (catch Exception cause (ex-data cause)))]
      (t/is (= [:restriction :media-max-file-size-reached] ((juxt :type :code) error))))))
