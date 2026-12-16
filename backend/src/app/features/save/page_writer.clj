;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.save.page-writer
  "Footer-free Fressian serialization and v4 encoding of a single page."
  (:require
   [app.common.fressian :as fres]
   [app.common.types.objects-map :as omap]
   [app.util.blob :as blob])
  (:import
   clojure.lang.PersistentArrayMap
   clojure.lang.PersistentHashMap
   java.io.OutputStream
   java.nio.charset.StandardCharsets
   org.fressian.FressianWriter
   org.fressian.impl.Codes))

(set! *warn-on-reflection* true)

(defn- write-entry
  "Fressian 0.6.8 packs shorter strings and splits longer ones into
  chunks. Only a single ASCII string can take this shortcut."
  [^FressianWriter writer ^OutputStream output value]
  (let [^bytes raw (when (and (string? value) (<= 8 (.length ^String value) 65536))
                     (.getBytes ^String value StandardCharsets/UTF_8))]
    ;; Equal lengths alone miss unpaired surrogates: the JDK replaces
    ;; each with a single '?'. Check the original code units as well.
    (if (and raw (= (alength raw) (.length ^String value))
             (.equals ^String value (String. raw StandardCharsets/ISO_8859_1)))
      (do
        (.writeCode writer Codes/STRING)
        (.writeCount writer (alength raw))
        (.write output raw))
      (fres/write-object! writer value))))

(defn- write-entries
  [writer output data]
  ;; Match fres/write-map-like, including traversal order and key caching.
  (fres/write-tag! writer "clj/map")
  (fres/begin-closed-list! writer)
  (reduce-kv (fn [_ id value]
               (fres/write-object! writer id true)
               (write-entry writer output value))
             nil data)
  (fres/end-list! writer))

(defn- page-writer
  [^OutputStream output objects]
  ;; overwrite-write-handlers extends the global registry, not a local binding.
  (if (or (thread-bound? #'fres/*write-handler-lookup*) (not (omap/objects-map? objects)))
    (fres/writer output)
    (let [write  (fn [tag writer item]
                   (fres/write-tag! writer tag)
                   (let [data (omap/get-data item)]
                     (if (and (identical? objects item)
                              (or (instance? PersistentHashMap data)
                                  (instance? PersistentArrayMap data)))
                       (write-entries writer output data)
                       (fres/write-object! writer data))))
          lookup (fres/overwrite-write-handlers
                  {:name "penpot/objects-map/v2" :class (class objects) :wfn write})]
      (FressianWriter. output lookup))))

(defn write-page
  "Write one page without a footer. Direct bytes bypass Fressian's byte
  count and checksum, so tags and bytes must use the same output stream.
  The caller owns buffering, flushing and closing. Discard partial output
  on failure; never retry on the same stream."
  [output page]
  (fres/write! (page-writer output (:objects page)) page)
  nil)

(defn encode-v4
  [page]
  (blob/encode-v4-stream write-page page))
