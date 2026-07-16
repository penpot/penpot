;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-prescan-test
  (:require
   [app.binfile.cleaner :as cleaner]
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.files.shape-compact :as compact]
   [app.common.uuid :as uuid]
   [app.storage :as sto]
   [clojure.test :as t]))

(t/deftest prescan-ignores-entries-outside-the-manifest
  (let [file-id (uuid/next)
        foreign (uuid/next)
        media-id (uuid/next)
        object-id (uuid/next)
        cfg {::v3/manifest {:files [{:id file-id}]}
             ::v3/entries-index {:media {(str file-id) [{:id media-id :entry :accepted}]
                                         (str foreign) [{:id (uuid/next) :entry :foreign}]}}}
        reads (atom [])]
    (binding [bfc/*state* (volatile! {})]
      (with-redefs-fn {#'v3/read-entry
                       (fn [_ _ entry]
                         (swap! reads conj entry)
                         (if (= entry :foreign)
                           (throw (ex-info "foreign entry must not be read" {}))
                           {:id media-id :media-id object-id}))
                       #'v3/decode-media identity
                       #'v3/validate-media identity}
        #(do
           (t/is (= {object-id #{"file-media-object"}}
                    (@#'v3/read-storage-references cfg)))
           (t/is (= [:accepted] @reads)))))))

(t/deftest prescan-caches-only-accepted-metadata-for-duplicate-files
  (let [file-id (uuid/next)
        media-id (uuid/next)
        object-id (uuid/next)
        cfg {::v3/manifest {:files [{:id file-id} {:id file-id}]}
             ::v3/entries-index {:media {(str file-id)
                                         [{:id media-id :entry :accepted}
                                          {:id (uuid/next) :entry :mismatch}]}}}
        reads (atom [])]
    (binding [bfc/*state* (volatile! {})]
      (with-redefs-fn {#'v3/read-entry
                       (fn [_ _ entry]
                         (swap! reads conj entry)
                         {:id media-id :media-id object-id})
                       #'v3/decode-media identity
                       #'v3/validate-media identity}
        #(do
           (t/is (= {object-id #{"file-media-object"}}
                    (@#'v3/read-storage-references cfg)))
           (t/is (= 1 (count (@#'v3/read-file-media cfg file-id))))
           (t/is (= 1 (count (@#'v3/read-file-media cfg file-id))))
           (t/is (= [:accepted :mismatch] @reads))
           (t/is (= 1 (count (get-in @bfc/*state* [:input-cache file-id :media])))))))))

(t/deftest prescan-validates-thumbnail-before-checking-its-identity
  (let [file-id (uuid/next)
        cfg {::v3/manifest {:files [{:id file-id}]}
             ::v3/entries-index {:thumbnails {(str file-id)
                                              [{:page-id (uuid/next)
                                                :frame-id (uuid/next)
                                                :tag "frame"
                                                :entry :invalid}]}}}]
    (binding [bfc/*state* (volatile! {})]
      (with-redefs-fn {#'v3/read-entry (fn [& _] {})
                       #'v3/decode-file-thumbnail identity
                       #'v3/validate-file-thumbnail
                       (fn [_] (throw (ex-info "invalid thumbnail" {:code :invalid})))}
        #(t/is (= :invalid
                  (try (@#'v3/read-storage-references cfg)
                       (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))))

(t/deftest prescan-checks-cancellation-before-reading-discarded-media
  (let [file-id (uuid/next)
        cfg {::v3/manifest {:files [{:id file-id}]}
             ::v3/entries-index {:media {(str file-id) [{:id (uuid/next) :entry :mismatch}]}}}
        reads (atom [])]
    (binding [bfc/*state* (volatile! {})]
      (with-redefs-fn {#'v3/tap-progress (fn [_ _] (throw (ex-info "cancelled" {})))
                       #'v3/read-entry (fn [& args] (swap! reads conj args))}
        #(do
           (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"cancelled"
                                   (@#'v3/read-storage-references cfg)))
           (t/is (empty? @reads)))))))

(t/deftest prescan-checks-cancellation-before-reading-each-chunk
  (let [reads (atom [])
        entry (java.util.zip.ZipEntry. "media/chunks/0.json")]
    (with-redefs-fn {#'v3/tap-progress (fn [_ _] (throw (ex-info "cancelled" {})))
                     #'v3/read-chunk-entries (fn [& args] (swap! reads conj args))}
      #(do
         (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"cancelled"
                                 (@#'v3/read-indexed-chunks {::v3/pre-scan true}
                                                            "media.json"
                                                            [{:entry entry :index 0}] 1)))
         (t/is (empty? @reads))))))

(defn- assert-short-storage-read
  [content-type]
  (let [object (with-meta {:size 10} {:content-type content-type})]
    (with-open [output (java.util.zip.ZipOutputStream. (java.io.ByteArrayOutputStream.))]
      (with-redefs [sto/get-object-data
                    (fn [& _] (java.io.ByteArrayInputStream. (byte-array 2)))]
        (t/is (thrown? java.io.EOFException
                       (@#'v3/write-storage-binary output nil (uuid/next) object ".bin")))))))

(t/deftest stored-binary-rejects-short-storage-read
  (assert-short-storage-read "image/png"))

(t/deftest deflated-binary-rejects-short-storage-read
  (assert-short-storage-read "application/octet-stream"))

(defn- assert-storage-read-error
  [content-type]
  (let [object (with-meta {:size 10} {:content-type content-type})]
    (with-open [output (java.util.zip.ZipOutputStream. (java.io.ByteArrayOutputStream.))]
      (with-redefs [sto/get-object-data
                    (fn [& _]
                      (proxy [java.io.InputStream] []
                        (read
                          ([] (throw (java.io.IOException. "read failed")))
                          ([_ _ _] (throw (java.io.IOException. "read failed"))))))]
        (t/is (thrown-with-msg? java.io.IOException #"read failed"
                                (@#'v3/write-storage-binary output nil (uuid/next) object ".bin")))))))

(t/deftest stored-binary-propagates-storage-read-error
  (assert-storage-read-error "image/png"))

(t/deftest deflated-binary-propagates-storage-read-error
  (assert-storage-read-error "application/octet-stream"))

(defn- read-compact-page
  [objects]
  (let [file-id (uuid/next)
        page-id (uuid/next)
        cfg {::v3/compact? true
             ::v3/entries-index {:pages {(str file-id) [{:id page-id :entry :page}]}}}]
    (with-redefs-fn {#'v3/read-entry (fn [& _] {:id page-id :chunks 1})
                     #'v3/read-page-chunks (fn [& _] objects)
                     #'v3/decode-page identity
                     #'v3/decode-shape identity
                     #'cleaner/clean-shape-pre-decode identity
                     #'cleaner/clean-shape-post-decode identity
                     #'compact/expand-page identity}
      #(get (@#'v3/read-file-pages cfg file-id) page-id))))

(t/deftest compact-page-repairs-root-and-lists-its-children
  (let [child-id (uuid/next)
        page (read-compact-page {child-id {:id child-id :parent-id uuid/zero}})]
    (t/is (= [child-id] (get-in page [:objects uuid/zero :shapes])))))

(t/deftest compact-page-preserves-valid-root
  (let [a (uuid/next)
        b (uuid/next)
        root {:id uuid/zero :type :frame :name "Kept root" :shapes [b a]}
        page (read-compact-page {uuid/zero root})]
    (t/is (= root (get-in page [:objects uuid/zero])))))
