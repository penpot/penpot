;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.blob
  "A generic blob storage encoding. Mainly used for page data, page
  options and txlog payload storage."
  (:require
   [app.common.exceptions :as ex]
   [app.common.fressian :as fres]
   [app.common.transit :as t]
   [app.config :as cf])
  (:import
   com.github.luben.zstd.Zstd
   com.github.luben.zstd.ZstdDecompressCtx
   com.github.luben.zstd.ZstdOutputStreamNoFinalizer
   java.io.BufferedOutputStream
   java.io.ByteArrayInputStream
   java.io.ByteArrayOutputStream
   java.io.DataInputStream
   java.io.DataOutputStream
   java.io.InputStream
   java.io.OutputStream
   java.lang.foreign.MemorySegment
   java.nio.ByteBuffer
   java.util.Base64
   net.jpountz.lz4.LZ4Compressor
   net.jpountz.lz4.LZ4Factory
   net.jpountz.lz4.LZ4FastDecompressor
   net.jpountz.lz4.LZ4FrameInputStream
   net.jpountz.lz4.LZ4FrameOutputStream
   org.fressian.impl.ByteBufferInputStream))

(set! *warn-on-reflection* true)

(def lz4-factory (LZ4Factory/fastestInstance))

(def buffer-miss (Object.))

(def ^:dynamic *decompression-buffer-pool*
  "Optional (fn [size decode]) for v4 output scratch. Invoke decode with an
  exclusive byte array or memory segment, or return buffer-miss."
  nil)

(declare decode-v1)
(declare decode-v3)
(declare decode-v4)
(declare decode-v5)
(declare encode-v1)
(declare encode-v3)
(declare encode-v4)
(declare encode-v4-stream)
(declare encode-v5)

(defn get-encoding-version
  ([] (get-encoding-version nil))
  ([{:keys [version]}]
   (or version (cf/get :default-blob-version 5))))

(defn encode
  "Encode data as a blob. :stream true is supported only for v4 and avoids
  buffering the full uncompressed Fressian payload."
  ([data] (encode data nil))
  ([data {:keys [stream] :as opts}]
   (let [version (get-encoding-version opts)
         stream? (true? stream)]
     (when (and stream? (not= 4 (long version)))
       (throw (ex-info "Streaming requires blob version 4" {:version version})))
     (case (long version)
       1 (encode-v1 data)
       3 (encode-v3 data)
       4 (if stream? (encode-v4-stream data) (encode-v4 data))
       5 (encode-v5 data)
       (throw (ex-info "unsupported version" {:version version}))))))

(defn encode-str
  "Encode data to a blob and return it as a URL-safe base64 string
  (no padding). Accepts the same options as `encode`."
  (^String [data] (encode-str data nil))
  (^String [data opts]
   (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) ^bytes (encode data opts))))

(defn decode
  "A function used for decode persisted blobs in the database.
   Accepts optional keyword arguments:
     :max-size  — maximum allowed uncompressed size in bytes"
  [^bytes data & {:keys [max-size]}]
  (with-open [bais (ByteArrayInputStream. data)
              dis  (DataInputStream. bais)]
    (let [version (.readShort dis)
          ulen    (.readInt dis)]
      (when (and max-size (> ulen max-size))
        (ex/raise :type :validation
                  :code :blob-too-large
                  :hint "blob uncompressed size exceeds limit"))
      (case version
        1 (decode-v1 data ulen)
        3 (decode-v3 data ulen)
        4 (decode-v4 data ulen)
        5 (decode-v5 data)
        (throw (ex-info "unsupported version" {:version version}))))))

(defn decode-str
  "Decode a URL-safe base64 string produced by `encode-str` back to data.
   Accepts the same optional keyword arguments as `decode`."
  [^String s & {:as opts}]
  (decode (.decode (Base64/getUrlDecoder) s) opts))

;; --- IMPL

(defn- encode-v1
  [data]
  (let [data  (t/encode data {:type :json})
        dlen  (alength ^bytes data)
        cp    (.fastCompressor ^LZ4Factory lz4-factory)
        mlen  (.maxCompressedLength cp dlen)
        cdata (byte-array mlen)
        clen  (.compress ^LZ4Compressor cp ^bytes data 0 dlen cdata 0 mlen)]
    (with-open [^ByteArrayOutputStream baos (ByteArrayOutputStream. (+ (alength cdata) 2 4))
                ^DataOutputStream dos (DataOutputStream. baos)]
      (.writeShort dos (short 1)) ;; version number
      (.writeInt dos (int dlen))
      (.write dos ^bytes cdata (int 0) clen)
      (.toByteArray baos))))

(defn- decode-v1
  [^bytes cdata ^long ulen]
  (let [dcp   (.fastDecompressor ^LZ4Factory lz4-factory)
        udata (byte-array ulen)]
    (.decompress ^LZ4FastDecompressor dcp cdata 6 ^bytes udata 0 ulen)
    (t/decode udata {:type :json})))

(defn- encode-v3
  [data]
  (let [data  (t/encode data {:type :json})
        dlen  (alength ^bytes data)
        mlen  (Zstd/compressBound dlen)
        cdata (byte-array mlen)
        clen  (Zstd/compressByteArray ^bytes cdata 0 mlen
                                      ^bytes data 0 dlen
                                      6)]
    (with-open [^ByteArrayOutputStream baos (ByteArrayOutputStream. (+ (alength cdata) 2 4))
                ^DataOutputStream dos (DataOutputStream. baos)]
      (.writeShort dos (short 3)) ;; version number
      (.writeInt dos (int dlen))
      (.write dos ^bytes cdata (int 0) clen)
      (.toByteArray baos))))

(defn- decode-v3
  [^bytes cdata ^long ulen]
  (let [udata (byte-array ulen)]
    (Zstd/decompressByteArray ^bytes udata 0 ulen
                              ^bytes cdata 6 (- (alength cdata) 6))
    (t/decode udata {:type :json})))

(defn- encode-v4
  [data]
  (let [data  (fres/encode data)
        dlen  (alength ^bytes data)
        mlen  (Zstd/compressBound dlen)
        cdata (byte-array mlen)
        cdlen (alength ^bytes cdata)
        cmlen (Zstd/compressByteArray ^bytes cdata 0 mlen
                                      ^bytes data 0 dlen
                                      0)]

    (with-open [^ByteArrayOutputStream output (ByteArrayOutputStream. (+ cdlen 2 4))]
      (with-open [^DataOutputStream output (DataOutputStream. output)]
        (.writeShort output (short 4)) ;; version number
        (.writeInt output (int dlen))
        (.write output ^bytes cdata (int 0) (int cmlen)))
      (.toByteArray output))))

(def ^:private v4-block-size (* 128 1024))

(defn- write-v4-payload
  [^OutputStream output data]
  ;; Level zero selects Zstd's default compression. Own the native stream
  ;; here and only flush the buffered tail after successful serialization.
  (with-open [compressed (ZstdOutputStreamNoFinalizer. output 0)]
    (let [counter (DataOutputStream. compressed)
          blocks  (BufferedOutputStream. counter v4-block-size)]
      (fres/write! (fres/writer blocks) data)
      (.flush blocks)
      (.size counter))))

(defn- encode-v4-stream
  [data]
  (let [output (ByteArrayOutputStream. v4-block-size)]
    (.write output (byte-array 6))
    (let [size (write-v4-payload output data)]
      ;; DataOutputStream.size saturates: MAX_VALUE is ambiguous.
      (when-not (< 0 size Integer/MAX_VALUE)
        (throw (ex-info "Invalid uncompressed size for v4 blob" {:size size})))
      (let [result (.toByteArray output)]
        (doto (ByteBuffer/wrap result)
          (.putShort (short 4))
          (.putInt (int size)))
        result))))

(defn- check-v4-length
  [expected actual]
  (when-not (= expected actual)
    (throw (ex-info "Invalid uncompressed size for v4 blob"
                    {:code :invalid-blob-length :expected expected :actual actual}))))

(defn- decode-v4-heap
  [^bytes cdata ^long ulen ^bytes scratch]
  (check-v4-length ulen (Zstd/decompressByteArray scratch 0 ulen cdata 6 (- (alength cdata) 6)))
  (with-open [input (ByteArrayInputStream. scratch 0 (int ulen))]
    (fres/read! (fres/reader input))))

(defn- decode-v4-native
  [^bytes cdata ^long ulen ^MemorySegment scratch]
  (let [output (.asByteBuffer (.asSlice scratch 0 ulen))
        actual (with-open [ctx (ZstdDecompressCtx.)]
                 (.decompressByteArrayToDirectByteBuffer ctx output 0 (int ulen)
                                                         cdata 6 (- (alength cdata) 6)))]
    (check-v4-length ulen actual)
    (with-open [input (ByteBufferInputStream. output)]
      (fres/read! (fres/reader input)))))

(defn- decode-v4
  [^bytes cdata ^long ulen]
  (when-not (pos? ulen)
    (throw (ex-info "Invalid uncompressed size for v4 blob"
                    {:code :invalid-blob-length :expected ulen})))
  (let [decoded (if-let [borrow *decompression-buffer-pool*]
                  (borrow ulen (fn [scratch]
                                 (if (bytes? scratch)
                                   (decode-v4-heap cdata ulen scratch)
                                   (decode-v4-native cdata ulen scratch))))
                  buffer-miss)]
    (if (identical? decoded buffer-miss)
      (decode-v4-heap cdata ulen (byte-array ulen))
      decoded)))

(defn- encode-v5
  [data]
  (with-open [^ByteArrayOutputStream output (ByteArrayOutputStream.)]
    (with-open [^DataOutputStream output (DataOutputStream. output)]
      (.writeShort output (short 5)) ;; version number
      (.writeInt output (int -1))
      (with-open [^OutputStream output (LZ4FrameOutputStream. output)]
        (-> (fres/writer output)
            (fres/write! data))))
    (.toByteArray output)))

(defn- decode-v5
  [^bytes cdata]
  (with-open [^InputStream input (ByteArrayInputStream. cdata)]
    (.skip input 6)
    (with-open [^InputStream input (LZ4FrameInputStream. input)]
      (-> input fres/reader fres/read!))))

(defn- check-uncompressed-size
  [size limit]
  (when (> size limit)
    (ex/raise :type :validation
              :code :blob-too-large
              :hint "blob uncompressed size exceeds limit")))

(defn decode-bounded
  "Decode known-good output of `encode`, returning the decoded value and the
  uncompressed byte count. The caller must verify its provenance before
  decoding; byte limits alone do not validate Fressian allocation lengths."
  [^bytes data limit]
  (with-open [input (DataInputStream. (ByteArrayInputStream. data))]
    (let [version (.readShort input)
          size    (.readInt input)]
      (if (= 5 version)
        (with-open [decoded (LZ4FrameInputStream. input)]
          (let [raw  (.readNBytes decoded (int (inc limit)))
                size (alength raw)]
            (check-uncompressed-size size limit)
            {:data (fres/decode raw) :uncompressed-size size}))
        (do
          (check-uncompressed-size size limit)
          {:data (decode data :max-size limit) :uncompressed-size size})))))
