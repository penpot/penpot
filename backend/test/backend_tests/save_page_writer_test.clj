;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-page-writer-test
  (:require
   [app.common.data :as d]
   [app.common.fressian :as fres]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.common.uuid :as uuid]
   [app.features.save.page-writer :as page-writer]
   [app.util.blob :as blob]
   [clojure.core.protocols :as cp]
   [clojure.java.io :as io]
   [clojure.test :as t]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop])
  (:import
   com.github.luben.zstd.ZstdOutputStreamNoFinalizer
   java.io.BufferedOutputStream
   java.io.ByteArrayOutputStream
   java.io.DataOutputStream
   java.io.IOException
   java.io.OutputStream
   java.util.Arrays
   java.util.Properties
   org.fressian.impl.Codes))

(defn- encode
  "Fressian 0.6.8 uses write(int) and write(bytes, offset, length).
  Observe the page writer's write(bytes) calls separately."
  [page on-direct]
  (let [out    (ByteArrayOutputStream.)
        stream (proxy [OutputStream] []
                 (write
                   ([v]
                    (if (bytes? v)
                      (do
                        (on-direct v)
                        (.write out ^bytes v))
                      (.write out (int v))))
                   ([data offset length]
                    (.write out ^bytes data (int offset) (int length)))))]
    (page-writer/write-page stream page)
    (.toByteArray out)))

(defn- check-page
  "Build fresh maps for both writers: get-data compacts pending changes."
  [make-page]
  (let [direct   (volatile! [])
        expected (fres/encode (make-page))
        page     (make-page)
        actual   (with-redefs [transit/decode-str (fn [& _] (throw (AssertionError. "Decoded a cold shape")))]
                   (encode page #(vswap! direct conj (alength ^bytes %))))]
    (t/is (Arrays/equals ^bytes expected ^bytes actual))
    @direct))

(defn- make-page
  [values]
  (let [data (into {} (map-indexed (fn [i v] [(uuid/custom i) v])) values)]
    (array-map :before {uuid/zero :first}
               :objects (omap/from-data data)
               :after {uuid/zero :last (uuid/custom 1) :again})))

(t/deftest fressian-protocol-requires-review-on-upgrade
  (with-open [in (io/input-stream (io/resource "META-INF/maven/org.fressian/fressian/pom.properties"))]
    (let [props (doto (Properties.) (.load in))]
      (t/is (= "0.6.8" (.getProperty props "version")))))
  (t/is (= [218 226 226 227]
           [Codes/STRING_PACKED_LENGTH_START Codes/STRING_PACKED_LENGTH_END Codes/STRING_CHUNK Codes/STRING])))

(t/deftest only-single-unpacked-ascii-strings-use-direct-writes
  (let [values (mapv #(.repeat "x" %) [0 1 7 8 63 64 65535 65536 65537 131073])]
    (t/is (= [8 63 64 65535 65536] (sort (check-page #(make-page values)))))))

(t/deftest ascii-check-rejects-unicode-and-unpaired-surrogates
  (let [values ["inside\u0000nul" "accent \u00e9" "lambda \u03bb" "paired \ud83d\ude00"
                "unpaired \ud83d" "unpaired \ude00" "literal ?" nil 42]]
    (t/is (= [9 10] (sort (check-page #(make-page values)))))))

(t/deftest pending-edits-preserve-hash-map-order-and-cache-references
  (let [ids   (mapv #(uuid/custom 42 %) (range 512))
        data  (into {} (map (fn [id] [id (transit/encode-str {:id id :name "Original"})])) ids)
        build (fn []
                (let [objects (-> (omap/from-data data)
                                  (dissoc (ids 3))
                                  (assoc (ids 7) {:id (ids 7) :name "Changed"})
                                  (assoc uuid/zero {:id uuid/zero :name "Added"}))]
                  (array-map :before {(ids 7) 1} :objects objects :after {(ids 7) 2})))]
    (t/is (= 512 (count (check-page build))))))

(t/deftest colliding-uuids-and-a-null-key-keep-the-ordinary-map-order
  (let [keys (mapv #(uuid/custom % %) (range 24))
        data (into {nil "null key"} (map #(vector % "collision")) keys)]
    (t/is (apply = (map hash keys)))
    (t/is (= 25 (count (check-page #(hash-map :objects (omap/from-data data))))))))

(t/deftest only-the-target-objects-map-uses-direct-writes
  (let [lookup   fres/*write-handler-lookup*
        handlers @fres/write-handlers
        build    #(array-map :other (omap/from-data {uuid/zero "other entry"})
                             :objects (omap/from-data {uuid/zero "target entry"}))]
    (t/is (= [12] (check-page build)))
    (t/is (identical? lookup fres/*write-handler-lookup*))
    (t/is (identical? handlers @fres/write-handlers))))

(t/deftest ordinary-page-maps-use-the-standard-writer
  (t/is (empty? (check-page #(hash-map :objects {uuid/zero "ordinary entry"})))))

(t/deftest ordered-backing-map-keeps-its-own-tag
  (t/is (empty? (check-page #(hash-map :objects (omap/from-data (d/ordered-map uuid/zero "ordered entry")))))))

(t/deftest local-handlers-take-precedence-before-compaction
  (let [objects (assoc (omap/create) uuid/zero {:name "Pending"})
        page    {:objects objects}
        lookup  (fres/overwrite-write-handlers
                 {:name "test/objects" :class (class objects)
                  :wfn (fn [_ w _] (fres/write-object! w "custom"))})]
    (binding [fres/*write-handler-lookup* lookup]
      (t/is (= {:objects "custom"} (fres/decode (encode page identity))))
      (t/is (:modified (cp/datafy objects))))))

(t/deftest partial-write-failure-propagates-without-retrying
  (let [calls (volatile! 0)
        fail  (fn [_]
                (vswap! calls inc)
                (throw (IOException. "Partial write")))]
    (t/is (thrown-with-msg? IOException #"Partial write" (encode (make-page ["ascii entry"]) fail)))
    (t/is (= 1 @calls))))

(t/deftest generated-pages-match-the-complete-fressian-stream
  (let [values (gen/vector (gen/one-of [gen/string-ascii gen/string]) 0 48)
        check  (prop/for-all [entries values]
                             (Arrays/equals ^bytes (fres/encode (make-page entries))
                                            ^bytes (encode (make-page entries) identity)))
        result (tc/quick-check 100 check :seed 20261214)]
    (t/is (:pass? result) (pr-str (select-keys result [:seed :shrunk :result])))))

(defn- reference-v4
  "Use the ordinary writer and a known size instead of patching the header."
  [page]
  (let [size   (alength ^bytes (fres/encode page))
        out    (ByteArrayOutputStream.)
        header (DataOutputStream. out)]
    (.writeShort header 4)
    (.writeInt header size)
    (with-open [blocks (BufferedOutputStream. (ZstdOutputStreamNoFinalizer. out 0) 131072)]
      (fres/write! (fres/writer blocks) page))
    [size (.toByteArray out)]))

(defn- make-large-page
  []
  (let [objects (omap/wrap {uuid/zero {:name (.repeat "a" 64000)}
                            (uuid/custom 1) {:name (.repeat "b" 64000)}
                            (uuid/custom 2) {:name (.repeat "\u03bb" 32000)}})]
    {:name "Page" :objects (assoc objects (uuid/custom 3) {:name "Added"})}))

(t/deftest streamed-page-matches-ordinary-fressian-without-a-full-raw-buffer
  (let [[size expected] (reference-v4 (make-large-page))
        page            (make-large-page)
        actual          (with-redefs [fres/encode (fn [_] (throw (AssertionError. "Full raw buffer")))
                                      fres/writer (fn [_] (throw (AssertionError. "Skipped the page writer")))]
                          (page-writer/encode-v4 page))
        decoded         (blob/decode actual :max-size size)
        bounded         (blob/decode-bounded actual size)]
    (t/is (Arrays/equals ^bytes expected ^bytes actual))
    (t/is (omap/objects-map? (:objects decoded)))
    (t/is (= size (:uncompressed-size bounded)))
    (t/is (= (omap/get-data (:objects page))
             (omap/get-data (:objects decoded))
             (omap/get-data (get-in bounded [:data :objects]))))
    (t/is (= "Added" (get-in decoded [:objects (uuid/custom 3) :name])))))
