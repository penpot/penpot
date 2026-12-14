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
   [app.util.blob :as blob])
  (:import
   com.github.luben.zstd.ZstdOutputStreamNoFinalizer
   java.io.BufferedOutputStream
   java.io.ByteArrayOutputStream
   java.io.DataOutputStream
   java.nio.ByteBuffer))

(defn encode-page
  "Keep the v4 header and Fressian payload. Count uncompressed bytes
  between the block buffer and Zstd instead of retaining the raw page."
  [data]
  (let [output  (ByteArrayOutputStream. 131072)
        _       (.write output (byte-array 6))
        counter (DataOutputStream. (ZstdOutputStreamNoFinalizer. output 1))]
    (with-open [blocks (BufferedOutputStream. counter 131072)]
      (fres/write! (fres/writer blocks) data))
    ;; DataOutputStream saturates its byte count at Integer/MAX_VALUE.
    (when (= Integer/MAX_VALUE (.size counter))
      (throw (ex-info "Page exceeds the v4 size field" {})))
    (let [result (.toByteArray output)]
      (doto (ByteBuffer/wrap result)
        (.putShort (short 4))
        (.putInt (.size counter)))
      result)))

(defn hooks
  "Only change page fragments inside persist-file! on this request.
  Main data, revisions, resets and all other blob versions stay stock."
  [bindings stage work variant]
  (let [stock  @#'blob/encode-v4
        thread (Thread/currentThread)
        stream (not= :stock-v4 variant)
        encode (if stream encode-page stock)]
    (assoc bindings #'blob/encode-v4
           (fn [data]
             (if (and (identical? thread (Thread/currentThread))
                      (= :persist @stage) (omap/objects-map? (:objects data)))
               (let [start  (System/nanoTime)
                     result ^bytes (encode data)
                     ms     (/ (- (System/nanoTime) start) 1e6)]
                 (vswap! work #(-> %
                                   (assoc :encoder (if stream :stream :stock))
                                   (update :page-bytes (fnil + 0) (alength result))
                                   (update :raw-bytes (fnil + 0) (.getInt (ByteBuffer/wrap result) 2))
                                   (update :page-ms (fnil + 0) ms)))
                 result)
               (stock data))))))
