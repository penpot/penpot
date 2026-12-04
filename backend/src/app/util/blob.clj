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
   com.github.luben.zstd.ZstdException
   java.io.ByteArrayInputStream
   java.io.ByteArrayOutputStream
   java.io.DataInputStream
   java.io.DataOutputStream
   java.io.EOFException
   java.io.InputStream
   java.io.IOException
   java.io.OutputStream
   java.util.Base64
   net.jpountz.lz4.LZ4Compressor
   net.jpountz.lz4.LZ4Factory
   net.jpountz.lz4.LZ4FastDecompressor
   net.jpountz.lz4.LZ4FrameInputStream
   net.jpountz.lz4.LZ4FrameOutputStream))

(set! *warn-on-reflection* true)

(def lz4-factory (LZ4Factory/fastestInstance))

(declare decode-v1)
(declare decode-v3)
(declare decode-v4)
(declare decode-v5)
(declare encode-v1)
(declare encode-v3)
(declare encode-v4)
(declare encode-v5)

(defn encode
  ([data] (encode data nil))
  ([data {:keys [version]}]
   (let [version (or version (cf/get :default-blob-version 5))]
     (case (long version)
       1 (encode-v1 data)
       3 (encode-v3 data)
       4 (encode-v4 data)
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

(defn- raise-truncated-blob
  [cause]
  (ex/raise :type :internal
            :code :truncated-blob
            :hint "persisted blob is truncated"
            :cause cause))

(defn- truncated-zstd-frame?
  [^bytes data ^ZstdException cause]
  (and (= (Zstd/errSrcSizeWrong) (.getErrorCode cause))
       (> (alength data) 6)
       ;; Decompression reports the same code for extra bytes after a
       ;; complete frame. Inspect just the first frame after the blob header.
       (try
         (Zstd/findFrameCompressedSize data 6)
         false
         (catch ZstdException error
           (= (Zstd/errSrcSizeWrong) (.getErrorCode error))))))

(defn decode-for-trash-restore
  "Decode bytes already read from storage, identifying known truncation errors."
  [data]
  (try
    (decode data)
    (catch EOFException cause
      (raise-truncated-blob cause))
    (catch ZstdException cause
      (if (truncated-zstd-frame? data cause)
        (raise-truncated-blob cause)
        (throw cause)))
    (catch IOException cause
      ;; LZ4FrameInputStream uses a plain IOException for a short frame.
      (if (and (= IOException (class cause))
               (= "Stream ended prematurely" (ex-message cause)))
        (raise-truncated-blob cause)
        (throw cause)))))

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

(defn- decode-v4
  [^bytes cdata ^long ulen]
  (let [udata (byte-array ulen)]
    (Zstd/decompressByteArray ^bytes udata 0 ulen
                              ^bytes cdata 6 (- (alength cdata) 6))
    (fres/decode udata)))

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
