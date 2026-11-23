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
   net.jpountz.lz4.LZ4FrameInputStream
   net.jpountz.lz4.LZ4FrameOutputStream))

(set! *warn-on-reflection* true)

(declare decode-v4)
(declare decode-v5)
(declare encode-v4)
(declare encode-v5)

(defn- raise-unsupported-version
  [version]
  (ex/raise :type :internal
            :code :unsupported-blob-version
            :hint "unsupported blob version"
            :version version))

(defn encode
  ([data] (encode data nil))
  ([data {:keys [version]}]
   (let [version (or version (cf/get :default-blob-version (:default-blob-version cf/default)))]
     (case version
       4 (encode-v4 data)
       5 (encode-v5 data)
       (raise-unsupported-version version)))))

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
        4 (decode-v4 data ulen)
        5 (decode-v5 data)
        (raise-unsupported-version version)))))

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
