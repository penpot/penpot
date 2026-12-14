;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-prescan-test
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.uuid :as uuid]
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
