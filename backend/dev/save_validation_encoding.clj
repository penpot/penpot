;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-encoding
  "Isolated v4 page encoding experiment."
  (:require
   [app.common.fressian :as fres]
   [app.common.types.objects-map :as omap]
   [app.util.blob :as blob]
   [save-validation-objects :as objects-writer])
  (:import
   com.github.luben.zstd.ZstdOutputStreamNoFinalizer
   java.io.BufferedOutputStream
   java.io.ByteArrayOutputStream
   java.io.DataOutputStream
   java.nio.ByteBuffer
   java.util.Arrays))

(defn- stream-page
  "Keep the v4 header and Fressian payload. Count uncompressed bytes
  between the block buffer and Zstd instead of retaining the raw page."
  [level write-page data]
  (let [output  (ByteArrayOutputStream. 131072)
        _       (.write output (byte-array 6))
        counter (DataOutputStream. (ZstdOutputStreamNoFinalizer. output (int level)))]
    (with-open [blocks (BufferedOutputStream. counter 131072)]
      (write-page blocks data))
    ;; DataOutputStream saturates its byte count at Integer/MAX_VALUE.
    (when (= Integer/MAX_VALUE (.size counter))
      (throw (ex-info "Page exceeds the v4 size field" {})))
    (let [result (.toByteArray output)]
      (doto (ByteBuffer/wrap result)
        (.putShort (short 4))
        (.putInt (.size counter)))
      result)))

(defn encode-page
  [level page]
  (stream-page level #(fres/write! (fres/writer %1) %2) page))

(defn encode-combined
  [page]
  (stream-page 0 objects-writer/write-page page))

(def verification-modes
  {"persist-verify" :stream "stream-default-verify" :stream-default "objects-verify" :objects
   "objects-stream-verify" :objects-stream})

(def modes
  (merge verification-modes
         {"persist-v4" :stream "stream-default" :stream-default "objects-v4" :objects
          "objects-stream" :objects-stream}))

(defn- encode-objects
  "Change only the Fressian step in the stock single-call compressor."
  [stock page]
  (let [original fres/encode]
    (with-redefs [fres/encode (fn [data]
                                (if (identical? data page)
                                  (objects-writer/encode page)
                                  (original data)))]
      (stock page))))

(defn hooks
  "Only change page fragments inside persist-file! on this request.
  Main data, revisions, resets and all other blob versions stay stock."
  [bindings stage work variant candidate]
  (let [stock  @#'blob/encode-v4
        thread (Thread/currentThread)
        kind   (if (= :stock-v4 variant) :stock candidate)
        encode (case kind
                 :stock stock
                 :stream (partial encode-page 1)
                 :stream-default (partial encode-page 0)
                 :objects (partial encode-objects stock)
                 :objects-stream encode-combined)
        ;; Match the ordinary Fressian writer with the same compressor.
        check  (when (= :verify variant)
                 (case kind
                   :objects stock
                   :objects-stream (partial encode-page 0)
                   nil))]
    (assoc bindings #'blob/encode-v4
           (fn [data]
             (if (and (identical? thread (Thread/currentThread))
                      (= :persist @stage) (omap/objects-map? (:objects data)))
               (let [start  (System/nanoTime)
                     result ^bytes (encode data)
                     ms     (/ (- (System/nanoTime) start) 1e6)]
                 (when (and check (not (Arrays/equals result ^bytes (check data))))
                   (throw (ex-info "ObjectsMap writer changed v4 bytes" {:encoder kind})))
                 (vswap! work #(-> %
                                   (assoc :encoder kind)
                                   (update :page-bytes (fnil + 0) (alength result))
                                   (update :raw-bytes (fnil + 0) (.getInt (ByteBuffer/wrap result) 2))
                                   (update :page-ms (fnil + 0) ms)))
                 result)
               (stock data))))))
