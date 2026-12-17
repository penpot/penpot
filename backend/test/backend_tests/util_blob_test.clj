;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.util-blob-test
  (:require
   [app.common.fressian :as fres]
   [app.common.types.objects-map :as omap]
   [app.setup.buffer-pool :as pool]
   [app.util.blob :as blob]
   [clojure.string :as str]
   [clojure.test :as t]
   [integrant.core :as ig])
  (:import
   com.github.luben.zstd.Zstd
   java.io.ByteArrayOutputStream
   java.io.IOException
   java.lang.foreign.Arena
   java.nio.ByteBuffer
   java.util.Arrays
   java.util.Random))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; encode-str / decode-str round-trip
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest encode-str-roundtrip-empty-map
  (let [data {}]
    (t/is (= data (blob/decode-str (blob/encode-str data))))))

(t/deftest encode-str-roundtrip-empty-vector
  (let [data []]
    (t/is (= data (blob/decode-str (blob/encode-str data))))))

(t/deftest encode-str-roundtrip-nil
  (let [data nil]
    (t/is (= data (blob/decode-str (blob/encode-str data))))))

(t/deftest encode-str-roundtrip-simple-map
  (let [data {:name "penpot" :version 42}]
    (t/is (= data (blob/decode-str (blob/encode-str data))))))

(t/deftest encode-str-roundtrip-nested-structure
  (let [data {:users [{:name "Alice" :tags #{"admin" "active"}}
                      {:name "Bob" :tags #{"user"}}]
              :config {:debug false :timeout 3000}}]
    (t/is (= data (blob/decode-str (blob/encode-str data))))))

(t/deftest encode-str-roundtrip-vector-of-maps
  (let [data [{:name "navigate" :type "action" :source "telemetry"}
              {:name "create-file" :type "action" :source "telemetry"}]]
    (t/is (= data (blob/decode-str (blob/encode-str data))))))

(t/deftest encode-str-roundtrip-keywords-and-strings
  (let [data {:keyword/value :foo
              :string/value "hello world"
              :boolean/value true
              :nil/value nil}]
    (t/is (= data (blob/decode-str (blob/encode-str data))))))

(t/deftest encode-str-roundtrip-numeric-types
  (let [data {:int 42
              :neg -7
              :zero 0
              :big 9999999999}]
    (t/is (= data (blob/decode-str (blob/encode-str data))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; URL-safe encoding properties
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest encode-str-url-safe-no-unsafe-chars
  ;; URL-safe base64 must not contain +, /, or padding =
  (let [data {:a (apply str (repeat 100 "x"))
              :b (range 200)
              :c {"key" "value with special chars: @#$%^&*()"}}
        encoded (blob/encode-str data)]
    (t/is (not (str/includes? encoded "+")))
    (t/is (not (str/includes? encoded "/")))
    (t/is (not (str/includes? encoded "=")))))

(t/deftest encode-str-url-safe-roundtrip-after-encoding
  ;; Ensure the URL-safe encoding still round-trips correctly
  (let [data {:payload (vec (range 500))
              :nested {:a {:b {:c "deep"}}}}
        encoded (blob/encode-str data)
        decoded (blob/decode-str encoded)]
    (t/is (= data decoded))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; version-specific encoding
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest encode-str-with-version-4
  (let [data {:events [{:name "click"} {:name "scroll"}]}
        encoded (blob/encode-str data {:version 4})
        decoded (blob/decode-str encoded)]
    (t/is (= data decoded))))

(t/deftest encode-str-with-version-5
  (let [data {:events [{:name "click"} {:name "scroll"}]}
        encoded (blob/encode-str data {:version 5})
        decoded (blob/decode-str encoded)]
    (t/is (= data decoded))))

(t/deftest encode-str-with-version-1
  (let [data {:simple "data"}
        encoded (blob/encode-str data {:version 1})
        decoded (blob/decode-str encoded)]
    (t/is (= data decoded))))

(t/deftest encode-str-with-version-3
  (let [data {:simple "data"}
        encoded (blob/encode-str data {:version 3})
        decoded (blob/decode-str encoded)]
    (t/is (= data decoded))))

(t/deftest bounded-decode-counts-the-entire-serialized-value
  (let [data  {:name (apply str (repeat 20000 "x"))}
        blobs (mapv #(blob/encode data {:version %}) [1 3 4 5])]
    (doseq [[version encoded] (map vector [1 3 4 5] blobs)]
      (t/testing (str "blob version " version)
        (let [decode (requiring-resolve 'app.util.blob/decode-bounded)
              result (decode encoded 30000)
              size   (:uncompressed-size result)]
          (t/is (= data (:data result)))
          (t/is (< 20000 size 30000))
          (t/is (= result (decode encoded size)))
          (t/is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"uncompressed size exceeds limit"
                                  (decode encoded (dec size)))))))))

;; Streamed v4 uses the blob header, not the optional Zstd content size.

(defn- error-code
  [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo cause
      (:code (ex-data cause)))))

(defn- change-v4-size
  [data update-size]
  (let [encoded (blob/encode data {:version 4})
        header  (ByteBuffer/wrap encoded)]
    (.putInt header 2 (int (update-size (.getInt header 2))))
    encoded))

(t/deftest v4-rejects-a-declared-size-larger-than-the-payload
  (let [encoded (change-v4-size {:name "page"} inc)]
    (t/is (= :invalid-blob-length
             (error-code #(blob/decode encoded))))
    (t/is (= :invalid-blob-length
             (error-code #(blob/decode-bounded encoded 1024))))))

(t/deftest v4-rejects-a-declared-size-smaller-than-the-payload
  (let [encoded (change-v4-size {:name "page"} dec)]
    (t/is (thrown? com.github.luben.zstd.ZstdException (blob/decode encoded)))))

(t/deftest v4-decodes-from-heap-scratch-without-passing-the-whole-slot
  (let [scratch (byte-array 1024)
        encoded (blob/encode {:components []} {:version 4})]
    (binding [blob/*decompression-buffer-pool* (fn [_ decode] (decode scratch))]
      (t/is (= {:components []} (blob/decode encoded)))
      (t/is (= :invalid-blob-length
               (error-code #(blob/decode (change-v4-size nil inc))))))))

(t/deftest v4-decodes-into-native-scratch-from-the-original-array
  (with-open [arena (Arena/ofShared)]
    (let [scratch (.allocate arena 1024)
          encoded (blob/encode nil {:version 4})]
      (binding [blob/*decompression-buffer-pool* (fn [_ decode] (decode scratch))]
        (t/is (nil? (blob/decode encoded)))
        (t/is (= :invalid-blob-length
                 (error-code #(blob/decode (change-v4-size nil inc)))))))))

(t/deftest v4-scratch-miss-preserves-fresh-decoding-and-the-byte-limit
  (let [encoded (blob/encode {:data (vec (range 100))} {:version 4})]
    (binding [blob/*decompression-buffer-pool* (fn [_ _] blob/buffer-miss)]
      (t/is (= (vec (range 100)) (:data (blob/decode encoded))))
      (t/is (= :invalid-blob-length
               (error-code #(blob/decode (change-v4-size nil inc))))))
    (binding [blob/*decompression-buffer-pool* (fn [_ _]
                                                 (throw (AssertionError. "Limit must precede borrowing")))]
      (t/is (= :blob-too-large
               (error-code #(blob/decode-bounded encoded 1)))))))

(defn- check-pooled-length-errors
  [kind capacity]
  (let [scratch (pool/create {:backend kind :classes [{:capacity capacity :slots 1}] :max-bytes capacity})
        data    {:name "Length check"}
        input   (blob/encode data {:version 4})]
    (try
      (binding [blob/*decompression-buffer-pool* (pool/get-borrower scratch)]
        (t/is (= :invalid-blob-length
                 (error-code #(blob/decode-bounded (change-v4-size data inc) 1024))))
        (t/is (thrown? com.github.luben.zstd.ZstdException
                       (blob/decode-bounded (change-v4-size data dec) 1024)))
        (with-redefs [fres/read! (fn [_] (throw (IOException. "Fressian read failed")))]
          (t/is (thrown-with-msg? IOException #"Fressian read failed" (blob/decode input))))
        (t/is (= data (blob/decode input)))
        (t/is (= :free (pool/try-use scratch capacity (constantly :free)))))
      (finally
        (ig/halt-key! ::pool/pool scratch)))))

(t/deftest bounded-v4-heap-validates-length-and-releases-the-slot
  (check-pooled-length-errors :heap 1024))

(t/deftest bounded-v4-native-validates-length-and-releases-the-slot
  (check-pooled-length-errors :native 1024))

(t/deftest bounded-v4-fallback-checks-both-directions-of-length-mismatch
  (check-pooled-length-errors :native 1))

(defn- check-stream
  [^bytes data]
  (let [raw     (fres/encode data)
        size    (alength ^bytes raw)
        encoded (blob/encode data {:version 4 :stream true})
        header  (ByteBuffer/wrap encoded)
        actual  (byte-array size)
        bounded (blob/decode-bounded encoded size)]
    (t/is (= 4 (.getShort header)))
    (t/is (pos? size))
    (t/is (= size (.getInt header)))
    (t/is (= size (Zstd/decompressByteArray actual 0 size encoded 6 (- (alength ^bytes encoded) 6))))
    (t/is (Arrays/equals ^bytes raw actual))
    (t/is (Arrays/equals data ^bytes (blob/decode encoded :max-size size)))
    (t/is (Arrays/equals data ^bytes (:data bounded)))
    (t/is (= size (:uncompressed-size bounded)))
    (t/is (= :blob-too-large (error-code #(blob/decode encoded :max-size (dec size)))))
    (t/is (= :blob-too-large (error-code #(blob/decode-bounded encoded (dec size)))))
    size))

(t/deftest streamed-v4-flushes-a-short-block
  (t/is (< (check-stream (byte-array 42)) 131072)))

(t/deftest streaming-requires-v4
  (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Streaming requires blob version 4"
                          (blob/encode {} {:version 5 :stream true}))))

(t/deftest streaming-uses-the-resolved-version
  (with-redefs [blob/get-encoding-version (constantly 5)]
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Streaming requires blob version 4"
                            (blob/encode {} {:stream true})))))

(t/deftest streaming-is-opt-in
  (let [data {:name "Page"}
        ordinary (blob/encode data {:version 4})]
    (t/is (Arrays/equals ^bytes ordinary ^bytes (blob/encode data {:version 4 :stream false})))))

(t/deftest streaming-uses-the-general-fressian-writer-without-a-full-raw-buffer
  (let [value   {:name (.repeat "雪" 96000)}
        data    {:objects (omap/wrap {:key value})}
        size    (alength ^bytes (fres/encode data))
        plain   (blob/encode data {:version 4})
        encoded (with-redefs [fres/encode (fn [_] (throw (AssertionError. "Full raw buffer")))]
                  (blob/encode data {:version 4 :stream true}))
        bounded (blob/decode-bounded encoded size)
        inflate (fn [^bytes content]
                  (let [raw (byte-array size)]
                    (t/is (= size (Zstd/decompressByteArray raw 0 size content 6 (- (alength content) 6))))
                    raw))
        lookup  (fres/overwrite-read-handlers
                 {:name "penpot/objects-map/v3" :rfn fres/read-object!})
        raw     (binding [fres/*read-handler-lookup* lookup] (blob/decode encoded))]
    (t/is (Arrays/equals ^bytes (inflate plain) ^bytes (inflate encoded)))
    (t/is (= size (:uncompressed-size bounded)))
    (t/is (= value (get-in bounded [:data :objects :key])))
    (t/is (bytes? (get-in raw [:objects :key])))))

(t/deftest streaming-respects-explicit-fressian-handlers
  (let [objects (omap/wrap {:key :value})
        lookup  (fres/overwrite-write-handlers
                 {:name "test/objects" :class (class objects)
                  :wfn (fn [_ writer _] (fres/write-object! writer "custom"))})]
    (binding [fres/*write-handler-lookup* lookup]
      (t/is (= {:objects "custom"}
               (blob/decode (blob/encode {:objects objects} {:version 4 :stream true})))))))

(t/deftest streamed-v4-fills-an-exact-block
  ;; Two Fressian byte chunks, each with a one-byte tag and three-byte count.
  (t/is (= 131072 (check-stream (byte-array (- 131072 8))))))

(t/deftest streamed-v4-keeps-incompressible-blocks-and-their-tail
  (let [data (byte-array 400000)]
    (.nextBytes (Random. 42) data)
    (t/is (< (* 3 131072) (check-stream data) (* 4 131072)))))

(t/deftest streamed-v4-never-returns-a-partial-write
  (let [closed  (volatile! false)
        calls   (volatile! 0)
        sink    (proxy [ByteArrayOutputStream] []
                  (close [] (vreset! closed true)))
        payload @#'blob/write-v4-payload
        write   fres/write!]
    (with-redefs [blob/write-v4-payload (fn [_ data] (payload sink data))
                  fres/write! (fn [writer data]
                                (vswap! calls inc)
                                (write writer data)
                                (throw (IOException. "Interrupted serialization")))]
      (t/is (thrown-with-msg? IOException #"Interrupted serialization"
                              (blob/encode (byte-array 200000) {:version 4 :stream true}))))
    (t/is (= 1 @calls))
    (t/is @closed)))

(t/deftest streamed-v4-propagates-compressor-finalization-failure
  (let [sink    (proxy [ByteArrayOutputStream] []
                  (close [] (throw (IOException. "Failed to close"))))
        payload @#'blob/write-v4-payload]
    (with-redefs [blob/write-v4-payload (fn [_ data] (payload sink data))]
      (t/is (thrown-with-msg? IOException #"Failed to close"
                              (blob/encode {:name "Page"} {:version 4 :stream true}))))))

(t/deftest streamed-v4-rejects-a-saturated-byte-count
  (with-redefs [blob/write-v4-payload (constantly Integer/MAX_VALUE)]
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid uncompressed size"
                            (blob/encode {} {:version 4 :stream true})))))

(t/deftest streamed-v4-rejects-an-empty-payload
  (with-redefs [fres/write! (constantly nil)]
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid uncompressed size"
                            (blob/encode {} {:version 4 :stream true})))))
