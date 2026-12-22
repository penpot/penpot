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

(t/deftest prescan-caches-accepted-metadata-for-duplicate-files
  (let [file-id (uuid/next)
        media-id (uuid/next)
        object-id (uuid/next)
        cfg {::v3/manifest {:files [{:id file-id} {:id file-id}]}
             ::v3/entries-index {:media {(str file-id)
                                         [{:id media-id :entry :accepted}]}}}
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
           (t/is (= [:accepted] @reads))
           (t/is (= 1 (count (get-in @bfc/*state* [:input-cache file-id :media])))))))))

(t/deftest prescan-rejects-media-path-id-mismatch
  (let [file-id (uuid/next)
        entry (java.util.zip.ZipEntry. "media.json")
        cfg {::v3/manifest {:files [{:id file-id}]}
             ::v3/entries-index {:media {(str file-id) [{:id (uuid/next) :entry entry}]}}}]
    (binding [bfc/*state* (volatile! {})]
      (with-redefs-fn {#'v3/read-entry (fn [& _] {:id (uuid/next)})
                       #'v3/decode-media identity
                       #'v3/validate-media identity}
        #(t/is (= :inconsistent-penpot-file
                  (try (@#'v3/read-storage-references cfg)
                       (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))))

(t/deftest prescan-preserves-cross-file-media-storage-reference
  (let [file-id (uuid/next)
        source-id (uuid/next)
        media-id (uuid/next)
        object-id (uuid/next)
        cfg {::v3/manifest {:files [{:id file-id}]}
             ::v3/entries-index {:media {(str file-id) [{:id media-id :entry :media}]}}}]
    (binding [bfc/*state* (volatile! {})]
      (with-redefs-fn {#'v3/read-entry (fn [& _] {:id media-id :file-id source-id :media-id object-id})
                       #'v3/decode-media identity
                       #'v3/validate-media identity}
        #(do
           (t/is (= {object-id #{"file-media-object"}} (@#'v3/read-storage-references cfg)))
           (t/is (= file-id (:file-id (first (@#'v3/read-file-media cfg file-id))))))))))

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
    (with-redefs-fn {#'v3/read-page-entry (fn [& _] {:id page-id :chunks 1})
                     #'v3/read-page-chunks (fn [& _] objects)
                     #'v3/decode-page identity
                     #'v3/decode-shape identity
                     #'cleaner/clean-shape-pre-decode identity
                     #'cleaner/clean-v3-shape-post-decode identity
                     #'compact/expand-page identity}
      #(get (@#'v3/read-file-pages cfg file-id false) page-id))))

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

(defn- read-legacy-compact-page
  [inline?]
  (let [file-id (uuid/next)
        page-id (uuid/next)
        shape-id (uuid/next)
        objects {shape-id {:id shape-id :type "bool" :bool-content [{:command "close-path"}]}}
        cfg {::v3/compact? true
             ::v3/entries-index {:pages {(str file-id) [{:id page-id :entry :page}]}}}]
    (with-redefs-fn {#'v3/read-page-entry (fn [& _] (cond-> {:id page-id}
                                                      inline? (assoc :objects objects)
                                                      (not inline?) (assoc :chunks 1)))
                     #'v3/read-page-chunks (fn [& _] objects)
                     #'v3/decode-page (fn [page]
                                        (update page :objects
                                                (fn [shapes]
                                                  (update-in shapes [shape-id :type] keyword))))
                     #'v3/decode-shape identity
                     #'cleaner/clean-v3-shape-post-decode identity
                     #'compact/expand-page identity}
      #(get-in (@#'v3/read-file-pages cfg file-id false) [page-id :objects shape-id]))))

(t/deftest compact-chunk-cleans-legacy-shape-before-decode
  (let [shape (read-legacy-compact-page false)]
    (t/is (= [{:command "close-path"}] (:content shape)))
    (t/is (not (contains? shape :bool-content)))))

(t/deftest compact-inline-cleans-legacy-shape-before-decode
  (let [shape (read-legacy-compact-page true)]
    (t/is (= [{:command "close-path"}] (:content shape)))
    (t/is (not (contains? shape :bool-content)))))

(t/deftest compact-page-rejects-per-shape-entries
  (let [file-id (uuid/next)
        page-id (uuid/next)
        entry (java.util.zip.ZipEntry. "page.json")
        cfg {::v3/compact? true
             ::v3/entries-index {:pages {(str file-id) [{:id page-id :entry entry}]}
                                 :shapes {(str file-id) {(str page-id) [{:entry :shape}]}}}}]
    (with-redefs-fn {#'v3/read-page-entry (fn [& _] {:id page-id})
                     #'v3/decode-page identity
                     #'compact/expand-page identity}
      #(t/is (= :inconsistent-penpot-file
                (try (@#'v3/read-file-pages cfg file-id false)
                     (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))))

(t/deftest compact-page-ignores-shapes-for-another-page
  (let [file-id (uuid/next)
        page-id (uuid/next)
        other-id (uuid/next)
        cfg {::v3/compact? true
             ::v3/entries-index {:pages {(str file-id) [{:id page-id :entry :page}]}
                                 :shapes {(str file-id) {(str other-id) [{:entry :shape}]}}}}]
    (with-redefs-fn {#'v3/read-page-entry (fn [& _] {:id page-id :objects {}})
                     #'v3/decode-page identity
                     #'compact/expand-page identity}
      #(t/is (contains? (@#'v3/read-file-pages cfg file-id false) page-id)))))
