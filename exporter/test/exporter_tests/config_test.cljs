;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.config-test
  (:require
   ["node:fs" :as fs]
   ["node:os" :as os]
   ["node:path" :as path]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]
   [exporter.config :as cf]))

(defn- with-temp-dir
  [f]
  (let [dir (fs/mkdtempSync (path/join (os/tmpdir) "penpot-exporter-key-"))]
    (try
      (f dir)
      (finally (fs/rmSync dir #js {:recursive true :force true})))))

(defn- write-key!
  [dir content]
  (let [file (path/join dir "key")]
    (fs/writeFileSync file content)
    file))

(defn- error-of
  [f]
  (try
    (f)
    nil
    (catch :default e e)))

(defn- message
  [err]
  (.-message err))

(t/deftest explicit-shared-key-without-master-is-valid
  (let [cfg (cf/prepare-config {:exporter-shared-key "explicit"})]
    (t/is (= "explicit" (:exporter-shared-key cfg)))
    (t/is (nil? (:secret-key cfg)))
    (t/is (= "explicit" (cf/get-management-key cfg)))))

(t/deftest key-file-is-read-trimmed-and-unwrapped
  (with-temp-dir
    (fn [dir]
      (let [file (write-key! dir "from-\n file \tkey")
            cfg  (cf/prepare-config {:exporter-shared-key-file file})]
        (t/is (= "from-filekey" (:exporter-shared-key cfg)))
        (t/is (= "from-filekey" (cf/get-management-key cfg)))))))

(t/deftest key-file-beats-derivation
  (with-temp-dir
    (fn [dir]
      (let [file (write-key! dir "from-file")
            cfg  (cf/prepare-config {:secret-key "master"
                                     :exporter-shared-key-file file})]
        (t/is (= "from-file" (:exporter-shared-key cfg)))))))

(t/deftest direct-env-key-wins-over-file
  (with-temp-dir
    (fn [dir]
      (let [cfg (cf/prepare-config {:exporter-shared-key "direct"
                                    :exporter-shared-key-file
                                    (path/join dir "missing")})]
        (t/is (= "direct" (:exporter-shared-key cfg)))))))

(t/deftest missing-key-file-names-the-variable
  (with-temp-dir
    (fn [dir]
      (let [err (error-of #(cf/prepare-config {:exporter-shared-key-file
                                               (path/join dir "missing")}))]
        (t/is (some? err))
        (t/is (str/includes? (message err) "PENPOT_EXPORTER_SHARED_KEY_FILE"))
        (t/is (str/includes? (message err) "missing or empty"))))))

(t/deftest invalid-service-key-file-never-falls-back-to-master
  (with-temp-dir
    (fn [dir]
      (let [err (error-of #(cf/prepare-config {:exporter-shared-key-file (path/join dir "missing")
                                               :secret-key "master"}))]
        (t/is (some? err))
        (t/is (str/includes? (message err) "PENPOT_EXPORTER_SHARED_KEY_FILE"))))))

(t/deftest empty-key-file-is-rejected
  (with-temp-dir
    (fn [dir]
      (let [err (error-of #(cf/prepare-config {:exporter-shared-key-file
                                               (write-key! dir "  \n\t")}))]
        (t/is (some? err))
        (t/is (str/includes? (message err) "PENPOT_EXPORTER_SHARED_KEY_FILE"))
        (t/is (str/includes? (message err) "missing or empty"))))))

(t/deftest directory-as-key-file-is-rejected
  (with-temp-dir
    (fn [dir]
      (let [err (error-of #(cf/prepare-config {:exporter-shared-key-file dir}))]
        (t/is (some? err))
        (t/is (str/includes? (message err) "missing or empty"))))))

(t/deftest oversized-key-file-is-rejected
  (with-temp-dir
    (fn [dir]
      (let [err (error-of #(cf/prepare-config {:exporter-shared-key-file
                                               (write-key! dir (apply str (repeat 5000 "a")))}))]
        (t/is (some? err))
        (t/is (str/includes? (message err) "too large"))))))

(t/deftest blank-explicit-key-disables-the-exporter
  (let [err (error-of #(cf/prepare-config {:exporter-shared-key ""}))]
    (t/is (some? err))
    (t/is (str/includes? (message err) "Either PENPOT_EXPORTER_SHARED_KEY"))))

(t/deftest get-management-key-without-a-source-is-rejected
  (let [err (error-of #(cf/get-management-key {}))]
    (t/is (some? err))
    (t/is (str/includes? (message err) "PENPOT_SECRET_KEY"))))

(t/deftest blank-explicit-key-never-falls-back
  (with-temp-dir
    (fn [dir]
      (let [file (write-key! dir "file-key")
            missing (path/join dir "missing")]
        (doseq [key ["" "  \t"]
                env [{:secret-key "master"}
                     {:exporter-shared-key-file file}
                     {:secret-key "master" :exporter-shared-key-file file}
                     {:secret-key "master" :exporter-shared-key-file missing}]]
          (let [err (error-of #(cf/prepare-config (assoc env :exporter-shared-key key)))]
            (t/is (some? err))
            (when err
              (t/is (str/includes? (message err) "PENPOT_EXPORTER_SHARED_KEY")))))
        (t/is (some? (error-of #(cf/get-management-key {:exporter-shared-key ""
                                                        :secret-key "master"}))))))))

(t/deftest master-key-file-derives-exporter-key
  (with-temp-dir
    (fn [dir]
      (let [cfg (cf/prepare-config {:secret-key-file (write-key! dir " mas\n ter \t")})]
        (t/is (= "master" (:secret-key cfg)))
        ;; app.setup.keys/derive with secret "master" and salt "exporter".
        (t/is (= "GIFntVZnqcaOnDmD-Ii09n8wkajiOfVXI-RTJGyjKxg"
                 (cf/get-management-key cfg)))))))

(t/deftest master-key-file-precedence
  (with-temp-dir
    (fn [dir]
      (let [missing (path/join dir "missing")
            file (write-key! dir "service-key")]
        (t/is (= "direct" (:exporter-shared-key
                           (cf/prepare-config {:exporter-shared-key "direct"
                                               :secret-key-file missing}))))
        (t/is (= "service-key" (:exporter-shared-key
                                (cf/prepare-config {:exporter-shared-key-file file
                                                    :secret-key-file missing}))))
        (t/is (= "master" (:secret-key
                           (cf/prepare-config {:secret-key "master" :secret-key-file missing}))))
        (t/is (some? (error-of #(cf/prepare-config {:secret-key "" :secret-key-file file}))))))))

(t/deftest invalid-master-key-files
  (with-temp-dir
    (fn [dir]
      (let [missing (path/join dir "missing")]
        (doseq [file [missing dir (write-key! dir " \n\t")]]
          (let [err (error-of #(cf/prepare-config {:secret-key-file file}))]
            (t/is (some? err))
            (when err
              (t/is (str/includes? (message err) "PENPOT_SECRET_KEY_FILE")))))
        (let [file (write-key! dir (apply str (repeat 4096 "a")))]
          (t/is (= 4096 (count (:secret-key (cf/prepare-config {:secret-key-file file}))))))
        (let [file (write-key! dir (apply str (repeat 4097 "a")))
              err (error-of #(cf/prepare-config {:secret-key-file file}))]
          (t/is (some? err))
          (when err
            (t/is (str/includes? (message err) "PENPOT_SECRET_KEY_FILE"))
            (t/is (str/includes? (message err) "too large"))))))))

(t/deftest empty-master-file-path-is-rejected-only-when-selected
  (with-temp-dir
    (fn [dir]
      (let [err (error-of #(cf/prepare-config {:secret-key-file ""}))
            file (write-key! dir "service")]
        (t/is (and err (str/includes? (message err) "PENPOT_SECRET_KEY_FILE")))
        (t/is (= "direct" (:exporter-shared-key
                           (cf/prepare-config {:exporter-shared-key "direct" :secret-key-file ""}))))
        (t/is (= "service" (:exporter-shared-key
                            (cf/prepare-config {:exporter-shared-key-file file :secret-key-file ""}))))
        (t/is (= "master" (:secret-key
                           (cf/prepare-config {:secret-key "master" :secret-key-file ""}))))
        (doseq [env [{:secret-key "" :secret-key-file ""}
                     {:exporter-shared-key "" :secret-key-file ""}
                     {}]]
          (let [err (error-of #(cf/prepare-config env))]
            (t/is (and err (not (str/includes? (message err) "PENPOT_SECRET_KEY_FILE"))))))))))

(t/deftest key-file-normalization-contract
  (with-temp-dir
    (fn [dir]
      (let [points (concat (range 0x09 0x0e) [0x20 0x85 0xa0 0x1680]
                           (range 0x2000 0x200b) [0x2028 0x2029 0x202f 0x205f 0x3000 0xfeff])]
        (doseq [point points]
          (let [ch (js/String.fromCodePoint point)
                file (write-key! dir (str ch "mas" ch "ter" ch))
                cfg (cf/prepare-config {:exporter-shared-key-file file})]
            (t/is (= "master" (:exporter-shared-key cfg)) (str "code point " point))))
        (let [whitespace (apply str (map js/String.fromCodePoint points))
              file (write-key! dir whitespace)
              err (error-of #(cf/prepare-config {:exporter-shared-key-file file}))]
          (t/is (and err (str/includes? (message err) "missing or empty"))))
        (let [file (write-key! dir "\u0085mas\u00a0ter\ufeff")
              cfg (cf/prepare-config {:secret-key-file file})]
          (t/is (= "master" (:secret-key cfg)))
          (t/is (= "GIFntVZnqcaOnDmD-Ii09n8wkajiOfVXI-RTJGyjKxg" (cf/get-management-key cfg))))
        (let [value "\u200b café\u180e"
              file (write-key! dir value)
              cfg (cf/prepare-config {:exporter-shared-key-file file})]
          (t/is (= "\u200bcafé\u180e" (:exporter-shared-key cfg))))
        (let [file (write-key! dir (str "a" (apply str (repeat 2048 "\u00a0"))))
              err (error-of #(cf/prepare-config {:exporter-shared-key-file file}))]
          (t/is (and err (str/includes? (message err) "too large"))))))))
