;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-objects
  "Development-only Fressian page writer."
  (:require
   [app.common.fressian :as fres]
   [app.common.types.objects-map :as omap])
  (:import
   java.io.ByteArrayOutputStream
   java.io.OutputStream
   java.nio.charset.StandardCharsets
   org.fressian.FressianWriter
   org.fressian.impl.Codes))

(set! *warn-on-reflection* true)

(defn- write-entry
  "Use the ordinary Fressian writer for packed, chunked or non-ASCII
  strings. Length alone cannot detect an unpaired surrogate replaced
  with a single question mark by the JDK."
  [^FressianWriter writer ^OutputStream out value]
  (let [raw (when (and (string? value) (<= 8 (.length ^String value) 65536))
              (.getBytes ^String value StandardCharsets/UTF_8))]
    (if (and raw (= (alength ^bytes raw) (.length ^String value))
             (.equals ^String value (String. ^bytes raw StandardCharsets/ISO_8859_1)))
      (do
        (.writeCode writer Codes/STRING)
        (.writeCount writer (alength ^bytes raw))
        ;; Use the exact stream passed to the footer-free writer below.
        (.write out ^bytes raw))
      (fres/write-object! writer value))))

(defn- get-capacity
  "Estimate from serialized values and allow space for UUIDs and tags.
  Bound the initial allocation; the stream can still grow."
  [data]
  (let [size (reduce-kv (fn [n _ value]
                          (+ n 32 (if (string? value) (.length ^String value) 0)))
                        4096 data)]
    (min size (* 64 1024 1024))))

(defn write-page
  "Write both the tags and the direct string bytes to the same stream.
  The caller owns any buffering, compression and final flush."
  [^OutputStream output page]
  (let [objects (:objects page)
        data    (omap/get-data objects)
        write   (fn [tag writer item]
                  (fres/write-tag! writer tag)
                  (if (and (identical? objects item)
                           (or (instance? clojure.lang.PersistentHashMap data)
                               (instance? clojure.lang.PersistentArrayMap data)))
                    (do
                      (fres/write-tag! writer "clj/map")
                      (fres/begin-closed-list! writer)
                      (reduce-kv (fn [_ id value]
                                   (fres/write-object! writer id true)
                                   (write-entry writer output value))
                                 nil data)
                      (fres/end-list! writer))
                    (fres/write-object! writer (omap/get-data item))))
        lookup  (fres/overwrite-write-handlers
                 {:name "penpot/objects-map/v2" :class (class objects) :wfn write})]
    (fres/write! (FressianWriter. output lookup) page)))

(defn encode
  [page]
  (let [output (ByteArrayOutputStream. (get-capacity (omap/get-data (:objects page))))]
    (write-page output page)
    (.toByteArray output)))
