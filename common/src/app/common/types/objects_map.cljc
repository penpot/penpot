;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.objects-map
  "Implements a specialized map-like data structure for store an UUID =>
  OBJECT mappings. The main purpose of this data structure is be able
  to serialize it on fressian as byte-array and have the ability to
  decode each field separately without the need to decode the whole
  map from the byte-array.

  The JVM can retain Transit strings or owned UTF-8 bytes. Transit
  always sees strings, and individual values decode on lookup."

  (:require
   #?(:clj [app.common.fressian :as fres])
   #?(:clj [clojure.data.json :as json])
   [app.common.transit :as t]
   [clojure.core :as c]
   [clojure.core.protocols :as cp])
  #?(:clj
     (:import
      clojure.lang.Murmur3
      clojure.lang.RT
      java.nio.CharBuffer
      java.nio.charset.StandardCharsets
      java.util.Iterator
      linked.map.LinkedMap
      org.fressian.FressianWriter)))

#?(:clj (set! *warn-on-reflection* true))

(declare create)
(declare ^:private do-compact)

(defprotocol IObjectsMap
  (^:no-doc compact [this])
  (^:no-doc get-data [this] "Compact and return the encoded entries as Transit strings.")
  (^:no-doc -hash-for-key [this key] "retrieve a hash for a key"))

#?(:clj
   (do
     (defprotocol IEntryComparison
       (get-entry-candidates [before after max-entries max-candidates]
         "Compare a base ObjectsMap and its derivative in one thread under
         unchanged Transit handlers. Not an equality test across reloads.
         Return :inspected (both counts) and :candidates keyed by UUID.
         Each candidate includes :before and :after only where present.
         On unsupported data or exhausted limits return only :reason.
         Decode cold candidates without populating either cache. Transit
          errors propagate to the caller."))

     (defprotocol IByteObjectsMap
       (^:no-doc -cold-copy [objects])
       (get-cache [objects]
         "Return the cached logical values, including missed lookups. Use the
         ObjectsMap itself to check which keys are present.")
       (get-encoded-entry-value [objects id]
         "Decode an encoded entry without consulting or warming the cache.
         The caller must supply a present, compacted entry.")
       (^:no-doc -write-byte-data [objects writer]))

     (def ^:private byte-tag "penpot/objects-map/v3")

     (defn- get-utf8-string
       [^bytes data]
       (String. data StandardCharsets/UTF_8))

     (defn- get-utf8-bytes
       [^String text]
       ;; Do not silently replace unpaired surrogates from legacy strings.
       (let [buffer (.encode (.newEncoder StandardCharsets/UTF_8) (CharBuffer/wrap text))
             result (byte-array (.remaining buffer))]
         (.get buffer result)
         result))

     (defn- decode-entry
       [entry]
       (if (bytes? entry)
         (t/decode entry)
         (t/decode-str entry)))

     (defn- update-byte-entries
       [data f]
       (reduce-kv (fn [result id entry]
                    (if (bytes? entry)
                      (assoc result id (f entry))
                      result))
                  data
                  data))

     (defn- plain-map?
       [m]
       (or (instance? clojure.lang.PersistentArrayMap m)
           (instance? clojure.lang.PersistentHashMap m)))

     (defn- get-entry-value
       [data cache id]
       (if (contains? cache id)
         (get cache id)
         (decode-entry (get data id))))

     (defn- scan-entries
       [before old-cache after new-cache max-candidates]
       (letfn [(candidate [ids id]
                 (if (< (count ids) max-candidates)
                   (conj ids id)
                   (reduced :candidate-limit)))
               (valid? [id raw cache]
                 (and (uuid? id)
                      (or (string? raw)
                          (and (bytes? raw) (pos? (alength ^bytes raw)))
                          (and (nil? raw) (contains? cache id)))))
               (shared? [id raw]
                 ;; assoc clears the encoding and compact allocates a new
                 ;; one. Only the original entry can prove a cache fill on
                 ;; the derivative was a read, even for equal bytes or text.
                 (and (some? raw) (identical? raw (get after id))
                      (or (not (contains? old-cache id))
                          (and (contains? new-cache id)
                               (identical? (get old-cache id) (get new-cache id))))))
               (compare-old [ids id raw]
                 (cond
                   (not (valid? id raw old-cache)) (reduced :representation)
                   (shared? id raw) ids
                   :else (candidate ids id)))
               (find-new [ids id raw]
                 (cond
                   (not (valid? id raw new-cache)) (reduced :representation)
                   (contains? before id) ids
                   :else (candidate ids id)))
               (entry [id]
                 [id (cond-> {}
                       (contains? before id) (assoc :before (get-entry-value before old-cache id))
                       (contains? after id) (assoc :after (get-entry-value after new-cache id)))])]
         ;; Finish both bounded passes before decoding any candidate.
         (let [ids (reduce-kv compare-old [] before)
               ids (if (keyword? ids) ids (reduce-kv find-new ids after))]
           (if (keyword? ids)
             {:reason ids}
             {:inspected (+ (count before) (count after))
              :candidates (into {} (map entry) ids)}))))

     (defn- write-byte-entries
       [^FressianWriter writer data]
       (fres/write-tag! writer byte-tag)
       (fres/write-tag! writer (if (instance? LinkedMap data) "linked/map" "clj/map"))
       (fres/begin-closed-list! writer)
       (reduce-kv (fn [^bytes scratch id entry]
                    (let [retained (bytes? entry)
                          ^bytes encoded (if retained entry (get-utf8-bytes entry))
                          length   (alength encoded)]
                      (when (zero? length)
                        (throw (ex-info "Expected nonempty ObjectsMap Transit bytes" {})))
                      (fres/write-object! writer id true)
                      (if retained
                        ;; Do not hand an owned entry to an external writer.
                        (let [scratch (if (<= length (alength scratch)) scratch (byte-array length))]
                          (System/arraycopy encoded 0 scratch 0 length)
                          (.writeBytes writer scratch 0 length)
                          scratch)
                        (do
                          (.writeBytes writer encoded 0 length)
                          scratch))))
                  (byte-array 0) data)
       (fres/end-list! writer)
       nil)))

#?(:cljs
   (deftype ObjectsMapEntry [key omap]
     c/IMapEntry
     (-key [_] key)
     (-val [_] (get omap key))

     c/IHash
     (-hash [_]
       (-hash-for-key omap key))

     c/IEquiv
     (-equiv [this other]
       (and (c/map-entry? other)
            (= (key this)
               (key other))
            (= (val this)
               (val other))))

     c/ISequential
     c/ISeqable
     (-seq [this]
       (cons key (lazy-seq (cons (c/-val this) nil))))

     c/ICounted
     (-count [_] 2)

     c/IIndexed
     (-nth [node n]
       (cond (== n 0) key
             (== n 1) (c/-val node)
             :else    (throw (js/Error. "Index out of bounds"))))

     (-nth [node n not-found]
       (cond (== n 0) key
             (== n 1) (c/-val node)
             :else    not-found))

     c/ILookup
     (-lookup [node k]
       (c/-nth node k nil))
     (-lookup [node k not-found]
       (c/-nth node k not-found))

     c/IFn
     (-invoke [node k]
       (c/-nth node k))

     (-invoke [node k not-found]
       (c/-nth node k not-found))

     c/IPrintWithWriter
     (-pr-writer [this writer opts]
       (c/pr-sequential-writer
        writer
        (fn [item w _]
          (c/-write w (pr-str item)))
        "[" ", " "]"
        opts
        this)))

   :clj
   (deftype ObjectsMapEntry [key omap]
     clojure.lang.IMapEntry
     (key [_] key)
     (getKey [_] key)

     (val [_]
       (get omap key))
     (getValue [_]
       (get omap key))

     clojure.lang.Indexed
     (nth [node n]
       (cond
         (== n 0) key
         (== n 1) (val node)
         :else    (throw (IllegalArgumentException. "Index out of bounds"))))

     (nth [node n not-found]
       (cond
         (== n 0) key
         (== n 1) (val node)
         :else    not-found))

     clojure.lang.IPersistentCollection
     (empty [_] [])
     (count [_] 2)
     (seq [this]
       (cons key (lazy-seq (cons (val this) nil))))
     (cons [this item]
       (.cons ^clojure.lang.IPersistentCollection (vec this) item))

     clojure.lang.IHashEq
     (hasheq [_]
       (-hash-for-key omap key))))

#?(:cljs
   (deftype ObjectMapIterator [iterator omap]
     Object
     (hasNext [_]
       (.hasNext ^js iterator))

     (next [_]
       (let [entry (.next iterator)]
         (ObjectsMapEntry. (key entry) omap)))

     (remove [_]
       (js/Error. "Unsupported operation")))

   :clj
   (deftype ObjectsMapIterator [^Iterator iterator omap]
     Iterator
     (hasNext [_]
       (.hasNext iterator))

     (next [_]
       (let [entry (.next iterator)]
         (ObjectsMapEntry. (key entry) omap)))))

#?(:cljs
   (deftype ObjectsMap [metadata cache
                        ^:mutable data
                        ^:mutable modified
                        ^:mutable hash]
     Object
     (toString [this]
       (pr-str* this))
     (equiv [this other]
       (c/-equiv this other))
     (keys [this]
       (c/es6-iterator (keys this)))
     (entries [this]
       (c/es6-entries-iterator (seq this)))
     (values [this]
       (es6-iterator (vals this)))
     (has [this k]
       (c/contains? this k))
     (get [this k not-found]
       (c/-lookup this k not-found))
     (forEach [this f]
       (run! (fn [[k v]] (f v k)) this))

     cp/Datafiable
     (datafy [_]
       {:data data
        :cache cache
        :modified modified
        :hash hash})

     IObjectsMap
     (compact [this]
       (when modified
         (set! (.-data this) (do-compact data cache t/encode-str))
         (set! (.-modified this) false))
       this)

     (get-data [this]
       (compact this)
       data)

     (-hash-for-key [this key]
       (if (c/-contains-key? cache key)
         (c/-hash (c/-lookup cache key))
         (c/-hash (c/-lookup this key))))

     c/IWithMeta
     (-with-meta [this new-meta]
       (if (identical? new-meta metadata)
         this
         (ObjectsMap. new-meta
                      cache
                      data
                      modified
                      hash)))

     c/IMeta
     (-meta [_] metadata)

     c/ICloneable
     (-clone [this]
       (compact this)
       (ObjectsMap. metadata {} data false nil))

     c/IIterable
     (-iterator [this]
       (c/seq-iter this))

     c/ICollection
     (-conj [this entry]
       (cond
         (map-entry? entry)
         (c/-assoc this (c/-key entry) (c/-val entry))

         (vector? entry)
         (c/-assoc this (c/-nth entry 0) (c/-nth entry 1))

         :else
         (loop [ret this es (seq entry)]
           (if (nil? es)
             ret
             (let [e (first es)]
               (if (vector? e)
                 (recur (c/-assoc ret (c/-nth e 0) (c/-nth e 1))
                        (next es))
                 (throw (js/Error. "conj on a map takes map entries or seqables of map entries"))))))))

     c/IEmptyableCollection
     (-empty [_]
       (create))

     c/IEquiv
     (-equiv [this other]
       (equiv-map this other))

     c/IHash
     (-hash [this]
       (when-not hash
         (set! hash (hash-unordered-coll this)))
       hash)

     c/ISeqable
     (-seq [this]
       (->> (keys data)
            (map (fn [id] (new ObjectsMapEntry id this)))
            (seq)))

     c/ICounted
     (-count [_]
       (c/-count data))

     c/ILookup
     (-lookup [this k]
       (or (c/-lookup cache k)
           (if (c/-contains-key? data k)
             (let [v (c/-lookup data k)
                   v (t/decode-str v)]
               (set! (.-cache this) (c/-assoc cache k v))
               v)
             (do
               (set! (.-cache this) (assoc cache k nil))
               nil))))

     (-lookup [this k not-found]
       (if (c/-contains-key? data k)
         (c/-lookup this k)
         not-found))

     c/IAssociative
     (-assoc [_ k v]
       (ObjectsMap. metadata
                    (c/-assoc cache k v)
                    (c/-assoc data k nil)
                    true
                    nil))

     (-contains-key? [_ k]
       (c/-contains-key? data k))

     c/IFind
     (-find [this k]
       (when (c/-contains-key? data k)
         (new ObjectsMapEntry k this)))

     c/IMap
     (-dissoc [_ k]
       (ObjectsMap. metadata
                    (c/-dissoc cache k)
                    (c/-dissoc data k)
                    true
                    nil))

     c/IKVReduce
     (-kv-reduce [this f init]
       (c/-kv-reduce data
                     (fn [init k _]
                       (f init k (c/-lookup this k)))
                     init))

     c/IFn
     (-invoke [this k]
       (c/-lookup this k))
     (-invoke [this k not-found]
       (c/-lookup this k not-found))

     c/IPrintWithWriter
     (-pr-writer [this writer opts]
       (c/pr-sequential-writer
        writer
        (fn [item w _]
          (c/-write w (pr-str (c/-key item)))
          (c/-write w \space)
          (c/-write w (pr-str (c/-val item))))
        "#penpot/objects-map {" ", " "}"
        opts
        (seq this))))

   :clj
   (deftype ObjectsMap [metadata cache utf8
                        ^:unsynchronized-mutable data
                        ^:unsynchronized-mutable modified
                        ^:unsynchronized-mutable hash]

     Object
     (hashCode [this]
       (.hasheq ^clojure.lang.IHashEq this))

     IEntryComparison
     (get-entry-candidates [_ other max-entries max-candidates]
       (if (instance? ObjectsMap other)
         (let [other-data (.-data ^ObjectsMap other)]
           (cond
             (not (and (plain-map? data) (plain-map? other-data))) {:reason :representation}
             (> (+ (count data) (count other-data)) max-entries) {:reason :entry-limit}
             :else (scan-entries data cache other-data (.-cache ^ObjectsMap other) max-candidates)))
         {:reason :representation}))

     IByteObjectsMap
     (-cold-copy [this]
       (locking this
         ;; Encoded entries are owned by ObjectsMap and never mutated.
         (let [entries (if modified
                         (do-compact data cache (if utf8 t/encode t/encode-str))
                         data)]
           (ObjectsMap. {} {} utf8 entries false nil))))

     (get-cache [_]
       cache)

     (get-encoded-entry-value [_ id]
       (decode-entry (get data id)))

     (-write-byte-data [this writer]
       (compact this)
       (write-byte-entries writer data))

     cp/Datafiable
     (datafy [_]
       {:data (if utf8 (update-byte-entries data get-utf8-string) data)
        :cache cache
        :modified modified
        :hash hash})

     IObjectsMap
     (compact [this]
       (locking this
         (when modified
           (set! (.-data this) (do-compact data cache (if utf8 t/encode t/encode-str)))
           (set! (.-modified this) false)))
       this)

     (get-data [this]
       (compact this)
       (if utf8 (update-byte-entries data get-utf8-string) data))

     (-hash-for-key [this key]
       (if (contains? cache key)
         (c/hash (get cache key))
         (c/hash (get this key))))

     json/JSONWriter
     (-write [this writter options]
       (json/-write (into {} this) writter options))

     clojure.lang.IHashEq
     (hasheq [this]
       (when-not hash
         (set! hash (Murmur3/hashUnordered this)))
       hash)

     clojure.lang.Seqable
     (seq [this]
       (RT/chunkIteratorSeq (.iterator ^Iterable this)))

     java.lang.Iterable
     (iterator [this]
       (ObjectsMapIterator. (.iterator ^Iterable data) this))

     clojure.lang.IPersistentCollection
     (equiv [this other]
       (and (instance? ObjectsMap other)
            (= (count this) (count other))
            (reduce-kv (fn [_ id _]
                         (let [this-val  (get this id)
                               other-val (get other id)
                               result    (= this-val other-val)]
                           (or result
                               (reduced false))))
                       true
                       data)))

     clojure.lang.IPersistentMap
     (cons [this o]
       (if (map-entry? o)
         (assoc this (key o) (val o))
         (if (vector? o)
           (assoc this (nth o 0) (nth o 1))
           (throw (UnsupportedOperationException. "invalid arguments to cons")))))

     (empty [_]
       (create))

     (containsKey [_ key]
       (.containsKey ^clojure.lang.IPersistentMap data key))

     (entryAt [this key]
       (ObjectsMapEntry. this key))

     (valAt [this key]
       (if-let [entry (find cache key)]
         (val entry)
         (locking this
           (let [value (when (contains? data key)
                         (decode-entry (get data key)))]
             (set! (.-cache this) (assoc cache key value))
             value))))

     (valAt [this key not-found]
       (if (.containsKey ^clojure.lang.IPersistentMap data key)
         (.valAt this key)
         not-found))

     (assoc [_ key val]
       (ObjectsMap. metadata
                    (assoc cache key val)
                    utf8
                    (assoc data key nil)
                    true
                    nil))


     (assocEx [_ _ _]
       (throw (UnsupportedOperationException. "method not implemented")))

     (without [_ key]
       (ObjectsMap. metadata
                    (dissoc cache key)
                    utf8
                    (dissoc data key)
                    true
                    nil))

     clojure.lang.Counted
     (count [_]
       (count data))))

#?(:cljs (es6-iterable ObjectsMap))


(defn- do-compact
  [data cache encode]
  (if #?(:clj (instance? clojure.lang.IEditableCollection data) :cljs true)
    (persistent!
     (reduce-kv (fn [result id entry]
                  (if (nil? entry)
                    (assoc! result id (encode (get cache id)))
                    result))
                (transient data)
                data))
    (reduce-kv (fn [result id entry]
                 (if (nil? entry)
                   (assoc result id (encode (get cache id)))
                   result))
               data
               data)))

(defn from-data
  "Create a cold map from encoded Transit entries. On the JVM, copy any
  byte arrays supplied by the caller."
  [data]
  #?(:cljs (ObjectsMap. {} {} data false nil)
     :clj (let [owned (update-byte-entries data #(aclone ^bytes %))]
            (ObjectsMap. {} {} (not (identical? owned data)) owned false nil))))

(defn objects-map?
  [o]
  (instance? ObjectsMap o))

(defn create
  "Create an empty ObjectsMap or copy its entries without retaining its cache."
  ([] (from-data {}))
  ([other]
   (cond
     (objects-map? other)
     #?(:clj  (-cold-copy other)
        :cljs (-> other get-data from-data))

     :else
     (throw #?(:clj (UnsupportedOperationException. "invalid arguments")
               :cljs (js/Error. "invalid arguments"))))))

(defn wrap
  [objects]
  (if (instance? ObjectsMap objects)
    objects
    (->> objects
         (into (create))
         (compact))))

#?(:cljs
   (defn ->js-map
     "Builds a `js/Map` from the entries of an `ObjectsMap`."
     [objects]
     (reduce-kv (fn [^js result id shape]
                  (.set result (str id) shape))
                (js/Map.)
                (get-data objects))))

#?(:cljs
   (defn from-js-map
     "Builds an `ObjectsMap` from a `js/Map`."
     [^js entries]
     (from-data (into {}
                      (map (fn [[id shape]] [(uuid id) shape]))
                      (js/Array.from entries)))))

#?(:clj
   (do
     (defn- from-string-data
       [data]
       (when-not (and (map? data)
                      (reduce-kv (fn [_ _ entry]
                                   (if (string? entry) true (reduced false)))
                                 true
                                 data))
         (throw (ex-info "Expected a map of ObjectsMap Transit strings" {})))
       (ObjectsMap. {} {} false data false nil))

     (defn- read-byte-data
       [reader]
       (let [data (fres/read-object! reader)]
         (when-not (map? data)
           (throw (ex-info "Expected a map of ObjectsMap Transit bytes" {})))
         (let [copy-entry (fn [entry]
                            (when-not (and (bytes? entry) (pos? (alength ^bytes entry)))
                              (throw (ex-info "Expected nonempty ObjectsMap Transit bytes" {})))
                            ;; Fressian can share references within the graph.
                            (aclone ^bytes entry))
               owned      (if (instance? clojure.lang.IEditableCollection data)
                            (persistent!
                             (reduce-kv (fn [result id entry]
                                          (assoc! result id (copy-entry entry)))
                                        (transient data) data))
                            (reduce-kv (fn [result id entry]
                                         (assoc result id (copy-entry entry)))
                                       data data))]
           (ObjectsMap. {} {} true owned false nil))))

     (fres/add-handlers!
      {:name "penpot/objects-map/v2"
       :rfn (comp from-string-data fres/read-object!)}

      {:name byte-tag
       :class ObjectsMap
       :components 1
       :wfn (fn [_ writer objects] (-write-byte-data objects writer))
       :rfn read-byte-data})))

(t/add-handlers!
 {:id "penpot/objects-map/v2"
  :class ObjectsMap
  :wfn get-data
  :rfn #?(:clj from-string-data :cljs from-data)})
