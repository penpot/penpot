;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.graph.parquet
  "A writer for the part of Apache Parquet that a file export needs.

  The format is specified at https://parquet.apache.org/docs/file-format/.
  `encode-table` writes this subset:

  - **Layout**: format version 1. One row group, one column chunk per leaf
    column, one data page (`DATA_PAGE`, version 1) per chunk. A table without
    rows has no row group. The whole file is built in memory, and a page is
    limited to 2 GiB.
  - **Encodings**: `PLAIN` for values, with no dictionary. `RLE` for the
    repetition and definition levels, run-length runs only, with no
    bit-packed run.
  - **Compression**: `UNCOMPRESSED`. The export puts its tables in a zip.
  - **Nesting**: every column, list element, map value and struct field is
    `OPTIONAL`, and a map key is `REQUIRED`. Lists use the three-level `LIST`
    layout (`list.element`), and maps the `MAP` layout (`key_value.key`,
    `key_value.value`). Lists, maps and structs nest to any depth.
  - **Not written**: statistics, page indexes, bloom filters, checksums,
    column orders, encryption.

  A column type is one of:

  | Type | Value | Physical type | Logical type |
  |---|---|---|---|
  | `:string`, `:uuid`, `:json` | string | `BYTE_ARRAY` | `STRING` |
  | `:int64` | integer | `INT64` | |
  | `:uint32` | integer | `INT32` | `INT(32, false)` |
  | `:double` | number | `DOUBLE` | |
  | `:boolean` | boolean | `BOOLEAN` | |
  | `:timestamp` | `Instant` | `INT64` | `TIMESTAMP(UTC, MICROS)` |
  | `[:list type]` | sequential | group | `LIST` |
  | `[:map key-type type]` | map | group | `MAP` |
  | `[:struct [[name type] ...]]` | map keyed by name | group | |

  Ids and JSON are plain strings because readers disagree on the `UUID` and
  `JSON` logical types: polars returns both as raw bytes, and pandas cannot
  read a list of `UUID`."
  (:import
   java.io.ByteArrayOutputStream
   java.nio.charset.StandardCharsets
   java.time.Instant))

(set! *warn-on-reflection* true)

;; --- Thrift compact protocol
;;
;; A struct is a sequence of `[field-id type value]` in ascending id order. A
;; nil value is an absent field.

(def ^:private thrift-type-ids
  {:bool 1 :byte 3 :i32 5 :i64 6 :binary 8 :list 9 :struct 12})

(defn- write-varint
  [^ByteArrayOutputStream out ^long n]
  (loop [n n]
    (if (zero? (bit-and n -128))
      (.write out (unchecked-int n))
      (do
        (.write out (unchecked-int (bit-or (bit-and n 127) 128)))
        (recur (unsigned-bit-shift-right n 7))))))

(declare write-struct)

(defn- write-value
  [^ByteArrayOutputStream out type value]
  (case type
    (:i32 :i64)
    (let [n (long value)]
      (write-varint out (bit-xor (bit-shift-left n 1) (bit-shift-right n 63))))

    :byte
    (.write out (int value))

    :binary
    (let [data (.getBytes ^String value StandardCharsets/UTF_8)]
      (write-varint out (alength data))
      (.writeBytes out data))

    :struct
    (write-struct out value)

    :list
    (let [[item-type items] value
          type-id           (long (thrift-type-ids item-type))
          size              (count items)]
      (if (< size 15)
        (.write out (int (bit-or (bit-shift-left size 4) type-id)))
        (do
          (.write out (int (bit-or 0xF0 type-id)))
          (write-varint out size)))
      (run! #(write-value out item-type %) items))))

(defn- write-struct
  [^ByteArrayOutputStream out fields]
  (reduce (fn [previous-id [id type value]]
            (if (nil? value)
              previous-id
              ;; A boolean field has no body: its type id is the value.
              (let [type-id (if (= type :bool) (if value 1 2) (thrift-type-ids type))]
                (.write out (int (bit-or (bit-shift-left (- (long id) (long previous-id)) 4)
                                         (long type-id))))
                (when-not (= type :bool)
                  (write-value out type value))
                id)))
          0
          fields)
  (.write out 0))

;; --- Schema

(def ^:private string-type
  {:physical 6 :converted 0 :logical [[1 :struct []]]})

(def ^:private scalar-types
  "Ids of the `Type`, `ConvertedType` and `LogicalType` of each scalar."
  {:string    string-type
   :uuid      string-type
   :json      string-type
   :boolean   {:physical 0}
   :int64     {:physical 2}
   :double    {:physical 5}
   :uint32    {:physical 1 :converted 13
               :logical [[10 :struct [[1 :byte 32] [2 :bool false]]]]}
   :timestamp {:physical 2 :converted 10
               :logical [[8 :struct [[1 :bool true]
                                     [2 :struct [[2 :struct []]]]]]]}})

(def ^:private repetitions
  {:required 0 :optional 1 :repeated 2})

(defn- group-element
  [name repetition size & {:keys [converted logical]}]
  [[3 :i32 (repetitions repetition)]
   [4 :binary name]
   [5 :i32 size]
   [6 :i32 converted]
   [10 :struct logical]])

(defn- schema-elements
  "The `SchemaElement` structs of one field, depth first."
  [name repetition type]
  (if (keyword? type)
    (let [{:keys [physical converted logical]} (scalar-types type)]
      [[[1 :i32 physical]
        [3 :i32 (repetitions repetition)]
        [4 :binary name]
        [6 :i32 converted]
        [10 :struct logical]]])
    (let [[kind a b] type]
      (case kind
        :list   (into [(group-element name repetition 1 :converted 3 :logical [[3 :struct []]])
                       (group-element "list" :repeated 1)]
                      (schema-elements "element" :optional a))
        :map    (-> [(group-element name repetition 1 :converted 1 :logical [[2 :struct []]])
                     (group-element "key_value" :repeated 2)]
                    (into (schema-elements "key" :required a))
                    (into (schema-elements "value" :optional b)))
        :struct (into [(group-element name repetition (count a))]
                      (mapcat (fn [[field type]] (schema-elements field :optional type)))
                      a)))))

;; --- Records to columns
;;
;; A column is a tree with the shape of its type. Each leaf collects the levels
;; and the encoded values of one Parquet column. `:definition` is the level at
;; which the node itself has a value, so the level of a null is one less.

(defn- column-node
  [type path definition repetition]
  (if (keyword? type)
    (let [leaf {:kind       :leaf
                :type       type
                :path       path
                :definition definition
                :repetition repetition
                :levels     (ByteArrayOutputStream.)
                :repeats    (ByteArrayOutputStream.)
                :values     (ByteArrayOutputStream.)}]
      (assoc leaf :leaves [leaf]))
    (let [[kind a b] type
          definition (long definition)
          repetition (long repetition)
          children   (case kind
                       :list   [(column-node a (conj path "list" "element")
                                             (+ definition 2) (inc repetition))]
                       :map    [(column-node a (conj path "key_value" "key")
                                             (inc definition) (inc repetition))
                                (column-node b (conj path "key_value" "value")
                                             (+ definition 2) (inc repetition))]
                       :struct (mapv (fn [[field type]]
                                       (column-node type (conj path field)
                                                    (inc definition) repetition))
                                     a))]
      {:kind       kind
       :fields     (when (= kind :struct) (mapv first a))
       :definition definition
       :repetition repetition
       :children   children
       :leaves     (into [] (mapcat :leaves) children)})))

(defn- write-little-endian
  [^ByteArrayOutputStream out ^long n ^long size]
  (loop [n n size size]
    (when (pos? size)
      (.write out (unchecked-int n))
      (recur (unsigned-bit-shift-right n 8) (dec size)))))

(defn- write-scalar
  [^ByteArrayOutputStream out type value]
  (case type
    (:string :uuid :json)
    (let [data (.getBytes ^String value StandardCharsets/UTF_8)]
      (write-little-endian out (alength data) 4)
      (.writeBytes out data))

    :int64     (write-little-endian out (long value) 8)
    :uint32    (write-little-endian out (long value) 4)
    :double    (write-little-endian out (Double/doubleToLongBits (double value)) 8)
    ;; One byte per value here; `encode-page` packs the bits.
    :boolean   (.write out (if value 1 0))
    :timestamp (write-little-endian out
                                    (+ (* (.getEpochSecond ^Instant value) 1000000)
                                       (quot (.getNano ^Instant value) 1000))
                                    8)))

(defn- write-levels
  [{:keys [levels repeats]} repeat-level definition]
  (.write ^ByteArrayOutputStream repeats (int repeat-level))
  (.write ^ByteArrayOutputStream levels (int definition)))

(defn- write-empty
  "Record in every leaf that the record ends at level `definition`."
  [{:keys [leaves]} repeat-level definition]
  (run! #(write-levels % repeat-level definition) leaves))

(defn- write-node
  [{:keys [kind definition children] :as node} value repeat-level]
  (if (nil? value)
    (write-empty node repeat-level (dec (long definition)))
    (case kind
      :leaf
      (do
        (write-levels node repeat-level definition)
        (write-scalar (:values node) (:type node) value))

      :struct
      (run! (fn [[field child]] (write-node child (get value field) repeat-level))
            (map vector (:fields node) children))

      (:list :map)
      (if (empty? value)
        (write-empty node repeat-level definition)
        (reduce (fn [repeat-level item]
                  (if (= kind :list)
                    (write-node (nth children 0) item repeat-level)
                    (do
                      (write-node (nth children 0) (key item) repeat-level)
                      (write-node (nth children 1) (val item) repeat-level)))
                  (inc (long (:repetition node))))
                repeat-level
                value)))))

;; --- Pages and file

(defn- write-runs
  "Run-length encode one byte per level, behind the 4-byte length of the runs."
  [^ByteArrayOutputStream out ^ByteArrayOutputStream levels]
  (let [levels (.toByteArray levels)
        size   (alength levels)
        runs   (ByteArrayOutputStream.)]
    (loop [start 0 end 0]
      (cond
        (and (< end size) (= (aget levels start) (aget levels end)))
        (recur start (inc end))

        (< start end)
        (do
          (write-varint runs (bit-shift-left (- end start) 1))
          (.write runs (int (aget levels start)))
          (recur end end))))
    (write-little-endian out (.size runs) 4)
    (.writeTo runs out)))

(defn- write-bits
  [^ByteArrayOutputStream out ^ByteArrayOutputStream values]
  (doseq [bits (partition-all 8 (.toByteArray values))]
    (.write out (int (reduce (fn [acc bit] (+ (* 2 (long acc)) (long bit)))
                             0
                             (reverse bits))))))

(defn- encode-page
  ^ByteArrayOutputStream [{:keys [type repetition levels repeats values]}]
  (let [page (ByteArrayOutputStream.)]
    (when (pos? (long repetition))
      (write-runs page repeats))
    (write-runs page levels)
    (if (= type :boolean)
      (write-bits page values)
      (.writeTo ^ByteArrayOutputStream values page))
    page))

(defn- write-chunk
  "Append the page of `leaf` to `out` and return its `ColumnChunk`."
  [^ByteArrayOutputStream out {:keys [type path levels] :as leaf}]
  (let [offset (.size out)
        page   (encode-page leaf)
        size   (.size ^ByteArrayOutputStream levels)]
    (write-struct out [[1 :i32 0]
                       [2 :i32 (.size page)]
                       [3 :i32 (.size page)]
                       [5 :struct [[1 :i32 size] [2 :i32 0] [3 :i32 3] [4 :i32 3]]]])
    (.writeTo page out)
    (let [chunk-size (- (.size out) offset)]
      [[2 :i64 0]
       [3 :struct [[1 :i32 (:physical (scalar-types type))]
                   [2 :list [:i32 [0 3]]]
                   [3 :list [:binary path]]
                   [4 :i32 0]
                   [5 :i64 size]
                   [6 :i64 chunk-size]
                   [7 :i64 chunk-size]
                   [9 :i64 offset]]]])))

(defn encode-table
  "The bytes of a Parquet file that holds `rows`.

  `columns` is a sequence of `[name type]`, with the types of the namespace
  docstring. A row is a map from column name to value, and an absent column is
  null. `metadata` is a map of strings for the key-value metadata of the file."
  ^bytes [columns rows metadata]
  (let [out    (ByteArrayOutputStream.)
        magic  (.getBytes "PAR1" StandardCharsets/US_ASCII)
        nodes  (mapv (fn [[name type]] [name (column-node type [name] 1 0)]) columns)]

    (doseq [row rows
            [name node] nodes]
      (write-node node (get row name) 0))

    (.writeBytes out magic)
    (let [chunks (when (seq rows)
                   (into []
                         (comp (mapcat (comp :leaves peek))
                               (map (partial write-chunk out)))
                         nodes))
          size   (count rows)
          start  (.size out)]
      (write-struct out
                    [[1 :i32 1]
                     [2 :list [:struct (into [[[4 :binary "table"] [5 :i32 (count columns)]]]
                                             (mapcat (fn [[name type]]
                                                       (schema-elements name :optional type)))
                                             columns)]]
                     [3 :i64 size]
                     [4 :list [:struct (if chunks
                                         [[[1 :list [:struct chunks]]
                                           [2 :i64 (- start (alength magic))]
                                           [3 :i64 size]]]
                                         [])]]
                     [5 :list (when (seq metadata)
                                [:struct (mapv (fn [[k v]] [[1 :binary k] [2 :binary v]])
                                               metadata)])]
                     [6 :binary "penpot"]])
      (write-little-endian out (- (.size out) start) 4)
      (.writeBytes out magic)
      (.toByteArray out))))
