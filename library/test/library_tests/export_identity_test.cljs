;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns library-tests.export-identity-test
  (:require
   ["node:assert/strict" :as assert]
   ["node:test" :refer [test]]
   [app.common.files.builder :as fb]
   [app.common.uuid :as uuid]
   [lib.builder :as builder]
   [lib.export :as export]
   [promesa.core :as p]))

(defn- invalid-context
  []
  (let [^js context (builder/create-build-context nil)
        file-id     (uuid/parse (.addFile context #js {:name "File"}))
        page-id     (uuid/parse (.addPage context #js {:name "Page"}))
        shape-id    (uuid/parse (.addRect context #js {:x 0 :y 0 :width 10 :height 10}))]
    (atom (assoc-in @context [::fb/files file-id :data :pages-index page-id
                              :objects shape-id :id]
                    (uuid/next)))))

(defn- shape-identity-error?
  [^js error]
  (and (instance? builder/BuilderError error)
       (= "validation" (.-type error))
       (= "binfile-invalid-shape-identity" (.-code error))
       (= :shape-id-mismatch (:reason (ex-data (.-cause error))))))

(defn- assert-invalid-export
  [export-fn]
  (let [progress (atom [])
        options  {:on-progress #(swap! progress conj %)}
        result   (export-fn (invalid-context) options)]
    (-> (assert/rejects result shape-identity-error?)
        (p/then (fn [_] (assert/strictEqual (count @progress) 0))))))

(defn register-tests
  []
  (test "exportAsBytes rejects invalid shape identity without progress"
        #(assert-invalid-export export/export-bytes))
  (test "exportAsBlob rejects invalid shape identity without progress"
        #(assert-invalid-export export/export-blob))
  (test "exportStream rejects invalid shape identity before writing or locking the stream"
        (fn []
          (let [progress (atom [])
                bytes    (atom 0)
                stream   (js/WritableStream.
                          #js {:write (fn [^js chunk]
                                        (swap! bytes + (.-byteLength chunk)))})
                result   (export/export-stream (invalid-context) stream
                                               {:on-progress #(swap! progress conj %)})]
            (-> (assert/rejects result shape-identity-error?)
                (p/then (fn [_]
                          (assert/strictEqual (count @progress) 0)
                          (assert/strictEqual @bytes 0)
                          (assert/strictEqual (.-locked stream) false))))))))
