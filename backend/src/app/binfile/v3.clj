;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.binfile.v3
  "A ZIP based binary file exportation"
  (:refer-clojure :exclude [read])
  (:require
   [app.binfile.cleaner :as bfl]
   [app.binfile.common :as bfc]
   [app.binfile.migrations :as bfm]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.helpers :as cfh]
   [app.common.files.migrations :as fmg]
   [app.common.files.page-chunks :as pc]
   [app.common.files.shape-compact :as fsc]
   [app.common.files.tokens :as cfo]
   [app.common.json :as json]
   [app.common.logging :as l]
   [app.common.media :as cmedia]
   [app.common.schema :as sm]
   [app.common.thumbnails :as cth]
   [app.common.time :as ct]
   [app.common.types.color :as ctcl]
   [app.common.types.component :as ctc]
   [app.common.types.file :as ctf]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.types.typography :as cty]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as-alias sql]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.file-snapshots :as fsnap]
   [app.rpc.permissions :as perms]
   [app.storage :as sto]
   [app.storage.impl :as sto.impl]
   [app.util.events :as events]
   [clojure.java.io :as jio]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [datoteka.io :as io])
  (:import
   com.github.luben.zstd.ZstdCompressCtx
   com.github.luben.zstd.ZstdInputStream
   java.io.File
   java.io.FilterInputStream
   java.io.InputStream
   java.io.OutputStreamWriter
   java.io.StringReader
   java.lang.AutoCloseable
   java.nio.charset.StandardCharsets
   java.util.zip.CRC32
   java.util.zip.ZipEntry
   java.util.zip.ZipFile
   java.util.zip.ZipOutputStream))

;; --- SCHEMA

(def ^:private schema:manifest
  [:map {:title "Manifest"}
   [:version ::sm/int]
   [:type :string]
   [:referer {:optional true} :string]
   [:generated-by {:optional true} :string]

   [:files
    [:vector
     [:map
      [:id ::sm/uuid]
      [:name :string]
      [:features ::cfeat/features]]]]

   [:relations {:optional true}
    [:vector
     [:tuple ::sm/uuid ::sm/uuid]]]

   ;; TODO: rename to :links
   [:external-libraries {:optional true}
    [:vector
     [:map
      [:id   ::sm/uuid]
      [:name :string]
      [:slug :string]
      [:used-by {:optional true} [:vector ::sm/uuid]]]]]])

(def ^:private schema:import-storage-object
  [:map {:title "StorageObject"}
   [:id ::sm/uuid]
   [:size ::sm/int]
   [:content-type bfc/schema:content-type]
   [:hash {:optional true} :string]])

(def ^:private schema:storage-object
  ;; Preserve the bucket label in exports for compatibility. Imports ignore it.
  (conj schema:import-storage-object
        [:bucket [::sm/one-of {:format :string} sto/valid-buckets]]))

(def ^:private schema:file-thumbnail
  [:map {:title "FileThumbnail"}
   [:file-id ::sm/uuid]
   [:page-id ::sm/uuid]
   [:frame-id ::sm/uuid]
   [:tag :string]
   [:media-id ::sm/uuid]])

(def ^:private schema:file
  (sm/merge
   ctf/schema:file
   [:map
    [:options {:optional true} ctf/schema:options]
    [:tokens-source {:optional true} ::sm/uuid]]))

;; --- HELPERS

(defn- default-now
  [o]
  (or o (ct/now)))

;; --- ENCODERS

(def encode-file
  (sm/encoder schema:file sm/json-transformer))

(def encode-page
  (sm/encoder ctp/schema:page sm/json-transformer))

(def encode-shape
  (sm/encoder cts/schema:shape sm/json-transformer))

(def encode-media
  (sm/encoder ctf/schema:media sm/json-transformer))

(def encode-component
  (sm/encoder ctc/schema:component sm/json-transformer))

(def encode-color
  (sm/encoder ctcl/schema:library-color sm/json-transformer))

(def encode-typography
  (sm/encoder cty/schema:typography sm/json-transformer))

(def encode-tokens-lib
  (sm/encoder ctob/schema:tokens-lib sm/json-transformer))

(def encode-tokens-status
  (sm/encoder ctos/schema:tokens-status sm/json-transformer))

(def encode-storage-object
  (sm/encoder schema:storage-object sm/json-transformer))

(def encode-file-thumbnail
  (sm/encoder schema:file-thumbnail sm/json-transformer))

;; --- DECODERS

(def decode-manifest
  (sm/decoder schema:manifest sm/json-transformer))

(def decode-media
  (sm/decoder ctf/schema:media sm/json-transformer))

(def decode-component
  (sm/decoder ctc/schema:component sm/json-transformer))

(def decode-color
  (sm/decoder ctcl/schema:library-color sm/json-transformer))

(def decode-file
  (sm/decoder schema:file sm/json-transformer))

(def decode-page
  (sm/decoder ctp/schema:page sm/json-transformer))

(def decode-shape
  (sm/decoder cts/schema:shape sm/json-transformer))

(def decode-typography
  (sm/decoder cty/schema:typography sm/json-transformer))

(def decode-tokens-lib
  (sm/decoder ctob/schema:tokens-lib sm/json-transformer))

(def decode-tokens-status
  (sm/decoder ctos/schema:tokens-status sm/json-transformer))

(def decode-storage-object
  (sm/decoder schema:import-storage-object sm/json-transformer))

(def decode-file-thumbnail
  (sm/decoder schema:file-thumbnail sm/json-transformer))

;; --- VALIDATORS

(def validate-manifest
  (sm/check-fn schema:manifest))

(def validate-file
  (sm/check-fn ctf/schema:file))

(def validate-media
  (sm/check-fn ctf/schema:media))

(def validate-color
  (sm/check-fn ctcl/schema:library-color))

(def validate-component
  (sm/check-fn ctc/schema:component))

(def validate-typography
  (sm/check-fn cty/schema:typography))

(def validate-tokens-lib
  (sm/check-fn ctob/schema:tokens-lib))

(def validate-tokens-status
  (sm/check-fn ctos/schema:tokens-status))

(def validate-storage-object
  (sm/check-fn schema:import-storage-object))

(def validate-file-thumbnail
  (sm/check-fn schema:file-thumbnail))

;; --- PROGRESS

(defn- tap-progress
  "Emit a progress tap of the core, with the counters of the outer scopes
  in course when the cfg has any.

  The outer counters live in `::outer-counters` of the cfg while a scope
  is being processed (today only `:files`, tomorrow `:teams` and
  `:projects` too), so every tap inside carries them as `:outer-counters`:
  the stages inside do not repeat them, and whoever reads the taps (the
  jobs adapter) builds its report from one tap alone instead of
  remembering the last position it saw. A tap that happens outside any
  scope carries no outer counters, which is the truth about it."
  [cfg data]
  (events/tap :progress
              (cond-> data
                (some? (::outer-counters cfg))
                (assoc :outer-counters (::outer-counters cfg)))))

(defn- with-outer-counter
  "Return cfg with the counter of `scope` set to `position`, keeping the
  counters of the other outer scopes already in course, so entering a
  nested scope never wipes the ones above it."
  [cfg scope position]
  (assoc-in cfg [::outer-counters scope] position))

;; --- EXPORT IMPL

(defn- write-entry!
  [^ZipOutputStream output ^String path data]
  (.putNextEntry output (ZipEntry. path))
  (let [writer (OutputStreamWriter. output "UTF-8")]
    (json/write writer data :indent true :key-fn json/write-camel-key)
    (.flush writer))
  (.closeEntry output))

(defn- write-entry-bytes
  [^ZipOutputStream output ^String path ^bytes bytes]
  (.putNextEntry output (ZipEntry. path))
  (.write output bytes 0 (alength bytes))
  (.closeEntry output))

(defn- write-compact-entry
  [^ZipOutputStream output ^String path data]
  (let [sw (java.io.StringWriter.)]
    (json/write sw data :indent false :key-fn json/write-camel-key)
    (.flush sw)
    (write-entry-bytes output path (.getBytes ^String (str sw) StandardCharsets/UTF_8))))

(defn- serialize-entry
  "The JSONL line of one chunk entry: a `[key value]` pair written by the json
  writer, so the key is escaped by it and never quoted by hand."
  [encode-fn key value]
  (let [sw (java.io.StringWriter.)]
    (json/write sw [(str key) (encode-fn value)]
                :indent false :key-fn json/write-camel-key)
    (.flush sw)
    (str sw)))

(defn- serialize-shape
  "The JSONL line of one shape of a compact page."
  [key shape]
  (serialize-entry encode-shape key shape))

(def ^:private zstd-level
  "Compression level of the `:compact-zstd` variant. Level 12 with the wider
  window compresses the measured page payload to half the deflate size at
  about the same CPU cost."
  12)

(def ^:private zstd-window-log
  "Window log of the `:compact-zstd` variant: 2^25 bytes, 32 MiB, enough to
  cover a compressed chunk. Level 12 alone uses an 8 MiB window and misses the
  head of the chunk."
  25)

(defn- zstd-compress-ctx
  ^ZstdCompressCtx []
  ;; setLevel resets the compression parameters, so the window goes after it.
  (doto (ZstdCompressCtx.)
    (.setLevel (int zstd-level))
    (.setWindowLog (int zstd-window-log))))

(defn- zstd-input-stream
  "Decompresses a zstd frame read from a zip entry. The window is capped to
  the one the writer uses, so a frame that declares a larger window is
  rejected instead of allocating it."
  ^InputStream
  [^InputStream input]
  (doto (ZstdInputStream. input)
    (.setLongMax (int zstd-window-log))))

(def ^:private codecs
  "The codecs a compact layout may use. The key names the variant
  (`:compact-<codec>`) and the entry suffix (`.json.<codec>`); the suffix is
  the name, and `:decompress` wraps an entry stream. Adding a codec is adding
  an entry here and in the writer; the manifest version does not change."
  {:zstd {:decompress zstd-input-stream}})

(defn- codec-suffix
  [codec]
  (str "." (name codec)))

(defn- codec-of-variant
  "The codec of a `:compact-<codec>` variant, or nil when the variant does
  not name one."
  [variant]
  (when (and (keyword? variant) (str/starts-with? (name variant) "compact-"))
    (keyword (subs (name variant) (count "compact-")))))

(defn- raise-unsupported-codec
  "Raises for a codec nobody registered. `context` names where it came from:
  the `:path` of the entry on the read side, the `:variant` on the write side,
  so the operator does not have to search the package for the entry."
  [context codec]
  (ex/raise :type :validation
            :code :unsupported-binfile-codec
            :hint "unknown binfile codec"
            :codec codec
            :path (:path context)
            :variant (:variant context)))

(defn- variant->codec
  "The codec of a variant, nil when it writes plain json. An absent variant
  is the default layout. Raises for a compact variant whose codec is not
  registered."
  [variant]
  (if (contains? #{nil :verbose :compact} variant)
    nil
    (let [codec (codec-of-variant variant)]
      (if (contains? codecs codec)
        codec
        (raise-unsupported-codec {:variant variant} codec)))))

(defn- variant->version
  "The manifest version the variant writes: 1 for verbose or nil, 2 for
  compact with plain json, 3 for a compact layout with a codec."
  [variant]
  (cond
    (contains? #{nil :verbose} variant) 1
    (= variant :compact) 2
    (some? (variant->codec variant)) 3))

(defn- variant->layout
  "What a variant writes: its `:codec` (nil for plain json), whether it packs
  the objects of the file (`:compact?`) and the `:budget` of a chunk. The
  three travel together because the entry the reader accepts is decided by
  them at once."
  [variant]
  (let [codec (variant->codec variant)]
    {:codec    codec
     :compact? (or (= :compact variant) (some? codec))
     :budget   (if codec pc/compressed-chunk-size pc/default-chunk-size)}))

(defn- with-codec-ctx
  "Runs `f` with a zstd compressor when the variant writes a codec, or with
  nil for the plain layouts. The compressor is reused across the entries of
  one file."
  [cfg f]
  (if (variant->codec (::bfc/variant cfg))
    (with-open [ctx (zstd-compress-ctx)]
      (f cfg ctx))
    (f cfg nil)))

(defn- split-json-entry-name
  "Splits a zip entry name into `[base codec]`, where `base` is the path
  without its `.json` suffix. A plain json name answers a nil codec; a name
  that is not json answers nil. A name with a `.json.<codec>` suffix whose
  codec is not registered raises `:unsupported-binfile-codec` instead of
  being ignored, because ignoring it would silently drop the entry."
  [^String name]
  (when name
    (cond
      (str/ends-with? name ".json")
      [(subs name 0 (- (count name) 5)) nil]

      :else
      (when-let [[_ base codec] (re-matches #"(.*)\.json\.([^/]+)$" name)]
        (let [codec (keyword codec)]
          (if (contains? codecs codec)
            [base codec]
            (raise-unsupported-codec {:path name} codec)))))))

(defn- write-zstd-entry
  "Writes one chunk as a zstd frame inside a STORED zip entry. The compressor
  is reused across the chunks of a file; the entry declares the frame size and
  the CRC of the frame, which is what the zip stores."
  [^ZipOutputStream output ^ZstdCompressCtx ctx ^String path ^bytes data]
  (let [payload (.compress ctx data)
        crc     (doto (CRC32.) (.update payload))]
    (.putNextEntry output (doto (ZipEntry. path)
                            (.setMethod ZipEntry/STORED)
                            (.setSize (alength payload))
                            (.setCompressedSize (alength payload))
                            (.setCrc (.getValue crc))))
    (.write output payload 0 (alength payload))
    (.closeEntry output)))

(defn- write-json-bytes
  "Writes the serialized bytes of one json entry, as a zstd frame when the
  codec is not nil and as a deflated entry otherwise."
  [^ZipOutputStream output ^ZstdCompressCtx ctx codec ^String path ^bytes bytes]
  (if codec
    (write-zstd-entry output ctx path bytes)
    (write-entry-bytes output path bytes)))

(defn- write-object-chunks
  "Writes `objects` as chunks of `budget` and returns how many it wrote; zero
  means there is nothing to write.

  Each line is a `[key value]` pair produced by `serialize`, appended to the
  chunk in course with its newline; the chunk is written and a new one started
  when the next line would pass the budget, so the peak is one chunk plus one
  line instead of the whole collection. The budget bounds the whole chunk entry
  and is decided by `pc/chunk-full?` with the line's own UTF-8 size. A line that
  alone passes the budget travels in a chunk of its own, because the writer
  cannot split a value.

  `serialize` receives the key and the value and answers the pair's json.
  `write-chunk!` receives the chunk index, its path and the serialized bytes."
  [objects budget chunk-path write-chunk! serialize]
  (let [finish! (fn [index ^StringBuilder sb]
                  (write-chunk! index
                                (chunk-path index)
                                (.getBytes (.toString sb) StandardCharsets/UTF_8)))]
    (loop [entries (seq objects)
           index   0
           written 0
           size    0
           sb      (StringBuilder.)]
      (if-let [[id value] (first entries)]
        (let [line   (serialize id value)
              nbytes (inc (pc/utf8-byte-size line))]
          (if (and (pos? written) (pc/chunk-full? size nbytes budget))
            (do
              (finish! index sb)
              (recur (next entries) (inc index) 1 nbytes
                     (doto (StringBuilder.) (.append line) (.append "\n"))))
            (recur (next entries) index (inc written) (+ size nbytes)
                   (doto sb (.append line) (.append "\n")))))
        (if (pos? written)
          (do (finish! index sb) (inc index))
          index)))))

(defn- write-page-chunks
  "Writes the objects of a page as JSONL chunks of `budget` and returns how many
  it wrote; zero means the page has no objects. Each line is a `[id, shape]`
  pair, the same format a packed family chunk uses, and each shape is serialized
  once.

  The shape is compacted line by line with `fsc/compact-object`, so the writer
  never materializes a compacted copy of the page: the peak is one shape plus
  the chunk in course."
  [file-id page-id objects budget chunk-path write-chunk!]
  (write-object-chunks objects budget
                       (fn [index] (chunk-path file-id page-id index))
                       write-chunk!
                       (fn [id shape]
                         (serialize-shape id (fsc/compact-object id (dissoc shape :plugin-data))))))

(defn- write-packed-collection
  "Writes a family of objects as a `{:chunks n}` header plus one JSONL chunk per
  part.

  A chunk is a stream of `[key value]` lines, the same format a page chunk uses.
  The header stays plain json because it only carries the count; the chunks take
  the codec suffix of the variant. The header is written at the end, after the
  chunks: the zip order is irrelevant and the count is only known then. A family
  with no objects writes no entry, because the empty family has nothing to
  name.

  `on-chunk` is called with the index of every chunk, for progress reporting.
  Returns the number of chunks."
  [^ZipOutputStream output ^ZstdCompressCtx ctx codec ^String path
   objects budget encode-fn on-chunk]
  (let [chunk-path   (fn [index]
                       (str (subs path 0 (- (count path) 5))
                            "/chunks/" index ".json"
                            (when codec (codec-suffix codec))))
        write-chunk! (fn [index ^String cpath ^bytes bytes]
                       (write-json-bytes output ctx codec cpath bytes)
                       (on-chunk index))
        n            (write-object-chunks objects budget chunk-path write-chunk!
                                          (fn [id value] (serialize-entry encode-fn id value)))]
    (when (pos? n)
      (write-entry! output path {:chunks n}))
    n))

(defn- get-file
  [{:keys [::bfc/export-type] :as cfg} file-id]
  (let [detach? (= export-type :detach-libraries)
        embed?  (= export-type :merge-libraries)
        file    (bfc/get-file cfg file-id
                              :realize? true
                              :include-deleted? true
                              :lock-for-share? true
                              :read-only? true)
        source  (cfo/get-tokens-source (:data file))
        ids     (delay
                  (if-let [links (::library-links cfg)]
                    (bfc/get-reachable-library-ids links file-id)
                    (:file-ids (bfc/get-export-graph cfg #{file-id}))))
        file    (cond-> file
                  detach?
                  (-> (ctf/detach-external-references file-id)
                      (dissoc :libraries))

                  embed?
                  (update :data #(bfc/embed-assets cfg (:team-id file) % file-id @ids))

                  (and (not (or detach? embed?)) source (not= file-id source))
                  (update :data #(bfc/absorb-unlinked-tokens-source cfg (:team-id file) % @ids)))]
    [(bfc/clean-file-features file) ids]))

(defn- storage-object-data
  "The metadata entry of one storage object, the object itself and the
  extension of its binary. The optional second argument overrides the id
  and bucket the package writes: an alias emitted for a reference that
  requires a different bucket travels under its own id and bucket, while
  its binary is read from the source object."
  ([sobject]
   (storage-object-data sobject nil))
  ([sobject {:keys [id bucket]}]
   (let [smeta  (meta sobject)
         ext    (cmedia/mtype->extension (:content-type smeta))
         params (-> smeta
                    (assoc :id (or id (:id sobject)))
                    (assoc :size (:size sobject))
                    (cond-> bucket (assoc :bucket bucket))
                    (encode-storage-object))]
     [sobject params ext])))

(defn- get-storage-object
  "The storage object of `id` from the prefetched map. A file that references
  an object that no longer exists is corrupt, not a reason to write a broken
  entry."
  [objects id]
  (or (get objects id)
      (ex/raise :type :internal
                :code :storage-object-not-found
                :hint "the file references a storage object that can not be read"
                :storage-object-id (str id))))

(def ^:private max-buffered-binary-size
  "Binaries up to this size are read once into memory to write them as STORED
  entries; bigger ones keep streaming as DEFLATED so the export does not hold
  them whole. Mirrors `:media-max-file-size` in `app.config` (30 MiB)."
  (* 30 1024 1024))

(defn- write-stored-entry
  "Writes one zip entry with the STORED method, which needs the size and the
  CRC of the payload before the header."
  [^ZipOutputStream output ^String path ^bytes bytes]
  (let [crc (doto (CRC32.) (.update bytes))]
    (.putNextEntry output (doto (ZipEntry. path)
                            (.setMethod ZipEntry/STORED)
                            (.setSize (alength bytes))
                            (.setCompressedSize (alength bytes))
                            (.setCrc (.getValue crc))))
    (.write output bytes 0 (alength bytes))
    (.closeEntry output)))

(defn- write-storage-binary
  "Writes one storage object binary. A content type that is already compressed
  (png, jpeg, gif, webp, woff) gains nothing from deflate, so it is written as
  STORED; everything else streams as DEFLATED, which is also the fallback for
  a binary over the buffer threshold."
  [^ZipOutputStream output storage id sobject ext]
  (let [path ^String (str "objects/" id ext)]
    (if (and (cmedia/compressed-mtype? (:content-type (meta sobject)))
             (<= (:size sobject) max-buffered-binary-size))
      (let [baos (java.io.ByteArrayOutputStream.)]
        (with-open [input (sto/get-object-data storage sobject {:include-deleted? true})]
          (when-not (= (:size sobject) (io/copy input baos :size (:size sobject)))
            (throw (java.io.EOFException. "Storage object ended before its registered size"))))
        (write-stored-entry output path (.toByteArray baos)))
      (with-open [input (sto/get-object-data storage sobject {:include-deleted? true})]
        (.putNextEntry output (ZipEntry. path))
        (when-not (= (:size sobject) (io/copy input output :size (:size sobject)))
          (throw (java.io.EOFException. "Storage object ended before its registered size")))
        (.closeEntry output)))))

(defn- export-storage-objects*
  [{:keys [::output] :as cfg} ^ZstdCompressCtx ctx]
  (let [{:keys [codec compact? budget]} (variant->layout (::bfc/variant cfg))
        storage  (sto/resolve cfg ::db/reuse-conn true)
        aliases  (-> bfc/*state* deref :storage-aliases)
        ids      (-> bfc/*state* deref :storage-objects not-empty)
        ;; Aliases are copies of an object that is emitted with the bucket
        ;; that a reference requires instead of the bucket that the
        ;; object carries in the database, so the objects are fetched by
        ;; their source id and written under the alias id and bucket.
        sources  (distinct (map #(if-let [alias (get aliases %)]
                                   (:source-id alias)
                                   %)
                                ids))
        objects  (if (seq sources) (sto/get-objects storage sources {:include-deleted? true}) {})
        fetch    (fn [id]
                   (let [alias  (get aliases id)
                         source (or (:source-id alias) id)]
                     (storage-object-data (get-storage-object objects source)
                                          {:id     id
                                           :bucket (:bucket alias)})))
        total    (count ids)]

    (if compact?
      ;; The binaries are streamed while the metadata is collected, and the
      ;; packed entry is written after them: the zip order is irrelevant and
      ;; this keeps one fetch of every storage object. The binaries are the
      ;; units of the stage, so they are the only taps: a tap for a metadata
      ;; chunk would restart the counter of the stage from one without a
      ;; total, and the metadata is small.
      (let [params (reduce (fn [acc id]
                             (let [[sobject params ext] (fetch id)]
                               (write-storage-binary output storage id sobject ext)
                               (tap-progress cfg {:section :storage-object :id id
                                                  :current (inc (count acc)) :total total})
                               (assoc acc id params)))
                           (d/ordered-map)
                           ids)]
        (write-packed-collection output ctx codec "objects.json" params budget
                                 identity
                                 (fn [_index] nil)))
      (doseq [[index id] (d/enumerate ids)]
        (let [[sobject params ext] (fetch id)]
          (write-entry! output (str "objects/" id ".json") params)
          (tap-progress cfg {:section :storage-object :id id
                             :current (inc index) :total total})
          (write-storage-binary output storage id sobject ext))))))

(defn- export-storage-objects
  [cfg]
  (with-codec-ctx cfg export-storage-objects*))

(defn- check-encoded-page-geometry
  [shape {:keys [transform transform-inverse selrect]}]
  ;; Check the output, not the source: the encoder turns valid vectors
  ;; into JSON objects. Do not validate other shape geometry here.
  (let [text? (= :text (:type shape))]
    (when (or (and (or text? (cfh/root? shape))
                   (or (vector? transform) (vector? transform-inverse)))
              (and text?
                   (map? selrect)
                   (or (nil? (:x1 selrect)) (nil? (:y1 selrect))
                       (nil? (:x2 selrect)) (nil? (:y2 selrect)))))
      (ex/raise :type :validation
                :code :binfile-invalid-page-geometry
                :hint "Cannot export a page shape with invalid geometry."))))

(defn- export-page
  "Writes the entry of one page. `ctx` is the zstd compressor reused across
  the entries of the file and is only used by the layouts with a codec."
  [cfg ^ZipOutputStream output ^ZstdCompressCtx ctx file-id pages-index index page-id total]
  (let [{:keys [codec compact? budget]} (variant->layout (::bfc/variant cfg))
        page     (-> (get pages-index page-id)
                     (ctp/check-object-identities :file-id file-id)
                     (dissoc :plugin-data))
        objects  (:objects page)]
    (if compact?
      (let [chunk-path   (fn [file-id page-id index]
                           (pc/codec-chunk-path file-id page-id index codec))
            write-chunk! (fn [_index path bytes]
                           (write-json-bytes output ctx codec path bytes))
            path         (str "files/" file-id "/pages/" page-id ".json")
            chunks       (write-page-chunks file-id page-id objects
                                            budget chunk-path write-chunk!)]
        (tap-progress cfg {:section :page :id page-id :name (:name page) :file-id file-id
                           :current (inc index) :total total})
        (write-compact-entry output path (-> page
                                             (dissoc :objects :options)
                                             (assoc :index index :chunks chunks))))
      (let [path (str "files/" file-id "/pages/" page-id ".json")
            page (-> page
                     (dissoc :objects)
                     (assoc :index index))
            page (encode-page page)]
        (write-entry! output path page)
        (tap-progress cfg {:section :page :id page-id :name (:name page) :file-id file-id
                           :current (inc index) :total total})
        (doseq [[shape-id shape] objects]
          (let [path    (str "files/" file-id "/pages/" page-id "/" shape-id ".json")
                encoded (-> shape
                            (dissoc :plugin-data)
                            (assoc :page-id page-id)
                            (encode-shape))]
            (check-encoded-page-geometry shape encoded)
            (write-entry! output path encoded)))))))

(defn- prepare-color
  "The color as it goes into the package: encoded, without the file id and
  without an empty path."
  [color]
  (let [color (-> (dissoc color :plugin-data)
                  (encode-color)
                  (dissoc :file-id))]
    (cond-> color
      (and (contains? color :path)
           (str/empty? (:path color)))
      (dissoc :path))))

(defn- export-collection
  "Writes one family of objects: packed into a single entry (chunked only
  when it does not fit `budget`) for the compact layouts, or one entry per
  object for the verbose one.

  `objects` is keyed by the id the package writes, `entry-path` builds the
  per-object path from that key, and `on-progress` receives the index, the id
  (nil when packed) and the total (nil when packed)."
  [^ZipOutputStream output ^ZstdCompressCtx ctx codec compact? budget
   ^String packed-path entry-path objects encode-fn on-progress]
  (if compact?
    (write-packed-collection output ctx codec packed-path objects budget encode-fn
                             (fn [index] (on-progress index nil nil)))
    (let [total (count objects)]
      (doseq [[index [id value]] (d/enumerate objects)]
        (write-entry! output (entry-path id) (encode-fn value))
        (on-progress index id total)))))

(defn- parse-thumbnail
  "Return the thumbnail row as the package stores it, or nil when its object id
   is not the `file/page/frame/tag` shape this exporter writes. Rows created
   before the writer validated the id carry any string, and one of those would
   produce an entry path that the importer reads as the packed family."
  [thumbnail]
  (when-let [parsed (cth/parse-object-id-strict (:object-id thumbnail))]
    (assoc parsed :media-id (:media-id thumbnail))))

(defn- export-file*
  [{:keys [::file-id ::output] :as cfg} ^ZstdCompressCtx ctx]
  (let [{:keys [codec compact? budget]} (variant->layout (::bfc/variant cfg))
        progress      (fn [section]
                        (fn [index id total]
                          (tap-progress cfg (cond-> {:section section
                                                     :file-id file-id
                                                     :current (inc index)}
                                              id (assoc :id id)
                                              total (assoc :total total)))))

        storage       (sto/resolve cfg ::db/reuse-conn true)

        [file ids]    (get-file cfg file-id)
        owners        (delay
                        (case (::bfc/export-type cfg)
                          :include-libraries
                          (cond-> @ids
                            (not (contains? (::bfc/file-ids cfg) file-id)) (conj file-id))
                          :merge-libraries (disj @ids file-id)
                          #{}))

        ;; The bucket of every referenced object is decided by the
        ;; reference, so the references are resolved here, before they
        ;; are written, and the objects to emit are collected in the state.
        media         (->> (bfc/get-export-file-media cfg file owners)
                           (map (fn [media]
                                  (dissoc media :file-id)))
                           (bfc/resolve-storage-references storage :media))
        media         (into (d/ordered-map) (map (juxt :id identity)) media)

        data          (:data file)
        typographies  (:typographies data)
        components    (:components data)
        colors        (:colors data)
        tokens-lib    (:tokens-lib data)
        tokens-status (:tokens-status data)
        tokens-source (:tokens-source data)

        pages         (:pages data)
        pages-index   (:pages-index data)

        thumbnails    (->> (bfc/get-file-object-thumbnails cfg file-id)
                           (keep parse-thumbnail)
                           (bfc/resolve-storage-references storage :thumbnail))
        thumbnail-rows (into (d/ordered-map)
                             (map (fn [thumbnail]
                                    (let [key (str (:tag thumbnail) "/" (:page-id thumbnail)
                                                   "/" (:frame-id thumbnail))]
                                      [key (encode-file-thumbnail thumbnail)])))
                             thumbnails)]

    (tap-progress cfg {:section :file :id file-id :name (:name file)})

    (vswap! bfc/*state* update :files assoc file-id
            {:id file-id
             :name (:name file)
             :features (cond-> (:features file)
                         compact? (conj cfeat/binfile-compact-feature))})

    (let [file (cond-> (select-keys file bfc/file-attrs)
                 (:options data)
                 (assoc :options (:options data))

                 (:tokens-source data)
                 (assoc :tokens-source (:tokens-source data)))

          file (-> file
                   (dissoc :data)
                   (dissoc :deleted-at)
                   (encode-file))

          path (str "files/" file-id ".json")]
      (write-entry! output path file))

    (let [total (count pages)]
      (doseq [[index page-id] (d/enumerate pages)]
        (export-page cfg output ctx file-id pages-index index page-id total)))

    (export-collection
     output ctx codec compact? budget
     (str "files/" file-id "/media.json")
     (fn [id] (str "files/" file-id "/media/" id ".json"))
     media
     encode-media
     (progress :media))

    (export-collection
     output ctx codec compact? budget
     (str "files/" file-id "/thumbnails.json")
     (fn [key] (str "files/" file-id "/thumbnails/" key ".json"))
     thumbnail-rows
     identity
     (progress :thumbnails))

    (export-collection
     output ctx codec compact? budget
     (str "files/" file-id "/components.json")
     (fn [id] (str "files/" file-id "/components/" id ".json"))
     components
     (comp encode-component bfl/remove-container-plugin-data)
     (progress :component))

    (export-collection
     output ctx codec compact? budget
     (str "files/" file-id "/colors.json")
     (fn [id] (str "files/" file-id "/colors/" id ".json"))
     colors
     prepare-color
     (progress :color))

    (export-collection
     output ctx codec compact? budget
     (str "files/" file-id "/typographies.json")
     (fn [id] (str "files/" file-id "/typographies/" id ".json"))
     typographies
     (comp encode-typography #(dissoc % :plugin-data))
     (progress :typography))

    (when (and tokens-lib
               (not (ctob/empty-lib? tokens-lib)))
      (let [path           (str "files/" file-id "/tokens.json")
            encoded-tokens (encode-tokens-lib tokens-lib)]
        (tap-progress cfg {:section :tokens-lib :file-id file-id})
        (write-entry! output path encoded-tokens)))

    (when tokens-status
      (let [path                  (str "files/" file-id "/tokens-status.json")
            library               (if (and (some? tokens-source)
                                           (not= tokens-source (:id data)))
                                    (first (get-file cfg tokens-source))
                                    file)

            effective-tokens-lib  (when library
                                    (dm/get-in library [:data :tokens-lib]))

            encoded-status        (-> (encode-tokens-status tokens-status)
                                      (cfo/ids->names effective-tokens-lib))]

        (tap-progress cfg {:section :tokens-status :file-id file-id})
        (write-entry! output path encoded-status)))))

(defn- export-file
  [cfg]
  (with-codec-ctx cfg export-file*))

(defn- export-files
  [{:keys [::bfc/file-ids ::bfc/export-type ::output] :as cfg}]

  (let [original-ids file-ids
        graph        (when (= export-type :include-libraries)
                       (bfc/get-export-graph cfg file-ids))
        links        (when graph
                       (d/group-by :file-id :library-file-id (:relations graph)))
        file-ids     (or (:file-ids graph) file-ids)
        original-rels (when (= export-type :link-later)
                        (bfc/get-export-rels cfg original-ids))
        rels         (cond
                       (= export-type :include-libraries)
                       (mapv (juxt :file-id :library-file-id) (:relations graph))

                       (= export-type :link-later)
                       (->> original-rels
                            (filter #(contains? original-ids (:library-file-id %)))
                            (mapv (juxt :file-id :library-file-id)))
                       :else [])
        version      (variant->version (::bfc/variant cfg))

        ;; Compute external libraries: referenced by original files but
        ;; not included in the export set. Only relevant for :link-later.
        external-libs
        (when (= export-type :link-later)
          (let [original-rels (remove #(contains? original-ids (:library-file-id %))
                                      original-rels)
                lib-ids       (into #{} (map :library-file-id) original-rels)]
            (when (seq lib-ids)
              (let [lib-names (bfc/get-files-names cfg lib-ids)]
                (->> lib-names
                     (mapv (fn [{:keys [id name]}]
                             (let [slug (bfc/slugify-name name)]
                               (when-not (str/blank? slug)
                                 {:id      id
                                  :name    name
                                  :slug    slug
                                  :used-by (->> original-rels
                                                (filter #(= (:library-file-id %) id))
                                                (mapv :file-id))}))))
                     (filterv some?))))))]


    (vswap! bfc/*state* assoc :files (d/ordered-map))

    ;; Write all the exporting files
    (doseq [[index file-id] (d/enumerate file-ids)]
      (-> cfg
          (assoc ::file-id file-id ::library-links links)
          (with-outer-counter :files {:current (inc index)
                                      :total (count file-ids)})
          (export-file)))

    ;; Write manifest file
    (let [files  (:files @bfc/*state*)
          params (cond-> {:type "penpot/export-files"
                          :version version
                          :generated-by (str "penpot/" (:full cf/version))
                          :referer "penpot"
                          :files (vec (vals files))
                          :relations rels}
                   (seq external-libs)
                   (assoc :external-libraries external-libs))]
      (write-entry! output "manifest.json" params))))

;; --- IMPORT IMPL

(defn- read-zip-entries
  [^ZipFile input]
  (into #{} (iterator-seq (.entries input))))

(defn- get-zip-entry*
  [^ZipFile input ^String path]
  (.getEntry input path))

(defn- get-zip-entry
  [input path]
  (let [entry (get-zip-entry* input path)]
    (when-not entry
      (ex/raise :type :validation
                :code :inconsistent-penpot-file
                :hint "the penpot file seems corrupt, missing underlying zip entry"
                :path path))
    entry))

(defn- get-zip-entry-size
  [^ZipEntry entry]
  (.getSize entry))

(defn- zip-entry-name
  [^ZipEntry entry]
  (.getName entry))

(defn- zip-entry-stream
  ^InputStream
  [^ZipFile input ^ZipEntry entry]
  (.getInputStream input entry))

(defn- size-limiting-stream
  "Wraps an InputStream to enforce a maximum number of decompressed bytes.
  Raises a validation error with `code` when the limit is exceeded.
  The optional `counter` shares the cumulative budget across entries.
  `entry-name` identifies the entry being read and is included in the
  raised ex-data for triage."
  ^InputStream
  ([input max-size code entry-name]
   (size-limiting-stream input max-size code entry-name (atom 0)))
  ([^InputStream input max-size code entry-name counter]
   (let [on-read (fn [n]
                   (when (pos? n)
                     (when (> (swap! counter + (long n)) max-size)
                       (ex/raise :type :validation
                                 :code code
                                 :hint (str "stream exceeded max size on entry " entry-name ": " max-size)
                                 :path entry-name
                                 :max max-size)))
                   n)]
     (proxy [FilterInputStream] [input]
       (read
         ([]
          (let [b (.read input)]
            (when (not= -1 b) (on-read 1))
            b))
         ([^bytes buf]
          (on-read (.read input buf 0 (alength buf))))
         ([^bytes buf off]
          (on-read (.read input buf (int off) (- (alength buf) (int off)))))
         ([^bytes buf off len]
          (on-read (.read input buf (int off) (int len)))))
       (skip [n]
         ;; Skipped bytes were already decompressed, so they count against
         ;; the budget like read bytes do.
         (let [skipped (.skip input (long n))]
           (when (pos? skipped)
             (on-read skipped))
           skipped))))))

(defn- setup-limits
  "Resolve the binfile import limits once per job from cfg, falling back
  to the namespace defaults when the keys are absent. Returns cfg with
  `::max-text-entry-size` (per JSON/text entry cap), `::max-text-total-size` (cumulative
  JSON/text budget), `::accumulated-total-text-size` (shared atom holding the cumulative
  bytes read so far), `::max-binary-entry-size` (storage blob cap) and
  `::max-zip-entries` (zip entry count cap)."
  [cfg]
  (assoc cfg
         ::max-text-entry-size (or (::bfc/import-max-text-entry-size cfg) bfc/default-max-text-entry-size)
         ::max-text-total-size (or (::bfc/import-max-text-total-size cfg) bfc/default-max-text-total-size)
         ::accumulated-total-text-size (atom 0)
         ::max-binary-entry-size (or (::bfc/import-max-binary-entry-size cfg) bfc/default-max-binary-entry-size)
         ::max-zip-entries (or (::bfc/import-max-zip-entries cfg) bfc/default-max-zip-entries)))

(defn- zip-entry-reader
  "Opens a UTF-8 reader over a zip entry, enforcing the per-entry
  decompressed-size cap on the actual bytes streamed through it and
  accounting the same bytes against the shared job-wide budget.
  A cheap pre-check on the entry-declared size rejects obvious bombs without
  opening the stream; the streaming counters remain the authoritative guard
  because the declared size is attacker-controlled metadata.

  The codec of the entry comes from its `.json.<codec>` suffix, never from
  the manifest version: a name with a registered codec is decompressed before
  both size limits, so the caps count the decompressed json, and a name with
  an unregistered codec raises instead of being read as json."
  [cfg ^ZipFile input ^ZipEntry entry]
  (let [entry-name (zip-entry-name entry)
        codec      (second (split-json-entry-name entry-name))
        declared   (get-zip-entry-size entry)
        max-size   (::max-text-entry-size cfg)]
    (when (and (not (neg? declared)) (> declared (long max-size)))
      (ex/raise :type :validation
                :code :binfile-text-entry-too-large
                :hint (str "zip entry exceeds maximum size: " entry-name)
                :path entry-name
                :max max-size
                :found declared))
    (-> (cond-> (zip-entry-stream input entry)
          codec ((get-in codecs [codec :decompress])))
        (size-limiting-stream max-size :binfile-text-entry-too-large entry-name)
        (size-limiting-stream (::max-text-total-size cfg) :binfile-text-total-too-large entry-name (::accumulated-total-text-size cfg))
        (io/reader :encoding "UTF-8"))))

(defn- zip-entry-storage-content
  "Wraps a ZipFile and ZipEntry into a penpot storage compatible
  object and avoid creating temporal objects"
  [input entry & {:keys [max-size]}]
  (let [stream-fn (fn []
                    (cond-> (zip-entry-stream input entry)
                      max-size (size-limiting-stream max-size :binfile-binary-entry-too-large (zip-entry-name entry))))
        hash      (delay (->> (stream-fn)
                              (sto.impl/calculate-hash)))]
    (reify
      sto.impl/IContentObject
      (get-size [_]
        (get-zip-entry-size entry))

      sto.impl/IContentHash
      (get-hash [_]
        (deref hash))

      jio/IOFactory
      (make-reader [this opts]
        (jio/make-reader this opts))
      (make-writer [_ _]
        (throw (UnsupportedOperationException. "not implemented")))

      (make-input-stream [_ _]
        (stream-fn))
      (make-output-stream [_ _]
        (throw (UnsupportedOperationException. "not implemented"))))))

(defn- read-manifest
  [cfg ^ZipFile input]
  (let [entry (get-zip-entry input "manifest.json")]
    (with-open [^AutoCloseable reader (zip-entry-reader cfg input entry)]
      (let [manifest (json/read reader :key-fn json/read-kebab-key)]
        (decode-manifest manifest)))))

(def ^:private file-object-entry-categories
  "Zip path segments that hold per-file object entries on the
  `files/<file-id>/<category>/<object-id>.json` shape."
  #{"media" "colors" "components" "typographies"})

(def ^:private collection-categories
  "Zip path segments of a family that the compact layouts pack into one
  entry: `files/<file-id>/<category>.json` plus its chunks."
  #{"media" "colors" "components" "typographies" "thumbnails"})

(defn- packed-collection-key
  [category]
  (keyword (str category "-packed")))

(defn- collection-chunks-key
  [category]
  (keyword (str category "-chunks")))

(defn- index-page-shape
  [index file-path page-path basename entry slash-after-basename?]
  (cond
    ;; A trailing slash could hide a shape that the old indexer found by UUID.
    ;; Leave unrelated nested entries alone.
    (and slash-after-basename? (nil? (parse-uuid basename)))
    index

    :else
    (let [file-id (parse-uuid file-path)
          page-id (parse-uuid page-path)]
      (cond
        (and (some? file-id) (some? page-id)
             (or slash-after-basename?
                 (not= file-path (str file-id))
                 (not= page-path (str page-id))))
        ;; Resolve aliases for diagnostics only, not for content lookups.
        (update index :noncanonical-shape-paths (fnil conj #{}) [file-id page-id])

        slash-after-basename?
        index

        :else
        (update-in index [:shapes file-path page-path] bfc/conj-vec
                   {:entry entry :page-id page-path :id (uuid/parse* basename)})))))

(defn- index-entry-name
  "Classify one zip entry by the raw shape of its path and accumulate it on
  the index. `base` is the entry name without its `.json[.<codec>]` suffix,
  already split by `index-entries`, which also refuses a duplicated base path
  in the same pass.

  The suffix is matched literally: the previous regexes left the dot
  unescaped, so crafted paths like `files/<file-id>/tokensXjson` or
  `objects/x-json` matched by accident; requiring the literal suffix ignores
  them (legitimate exports always write a literal `.json` suffix). The codec,
  when there is one, was taken by the split, so any json entry may carry it,
  not only the page chunks. Unknown paths are ignored."
  [index ^String base entry]
  (let [segs            (str/split base "/")
        seg-n           (count segs)
        seg-1           (nth segs 0 nil)
        seg-2           (nth segs 1 nil)
        seg-3           (nth segs 2 nil)
        seg-4           (nth segs 3 nil)
        seg-5           (nth segs 4 nil)
        page-path?      (and (= seg-1 "files") (= seg-3 "pages"))
        trailing-slash? (str/ends-with? base "/")
        page-shape?     (and page-path?
                             (or (= seg-n 5)
                                 (and (= seg-n 4) trailing-slash?
                                      (not (str/ends-with? base "//")))))
        chunk?          (and page-path? (= seg-n 6) (= seg-5 "chunks"))]

    (if-not (and (pos? seg-n) (every? #(pos? (count %)) segs))
      index
      (cond
        ;; objects.json
        (and (= seg-n 1) (= seg-1 "objects"))
        (assoc index :objects-packed {:entry entry})

        ;; objects/chunks/<n>.json(.zstd)
        (and (= seg-n 3) (= seg-1 "objects") (= seg-2 "chunks"))
        (if-let [n (parse-long seg-3)]
          (update index :objects-chunks bfc/conj-vec {:entry entry :index n})
          index)

        ;; objects/<object-id>.json
        (and (= seg-n 2) (= seg-1 "objects"))
        (update index :objects bfc/conj-vec
                {:entry entry :id (parse-uuid seg-2)})

        ;; files/<file-id>/<category>.json (packed family)
        (and (= seg-n 3) (= seg-1 "files")
             (contains? collection-categories seg-3))
        (assoc-in index [(packed-collection-key seg-3) seg-2] {:entry entry})

        ;; files/<file-id>/<category>/chunks/<n>.json(.zstd)
        (and (= seg-n 5) (= seg-1 "files")
             (contains? collection-categories seg-3)
             (= seg-4 "chunks"))
        (if-let [n (parse-long seg-5)]
          (update-in index [(collection-chunks-key seg-3) seg-2] bfc/conj-vec
                     {:entry entry :index n})
          index)

        ;; files/<file-id>/tokens.json
        (and (= seg-n 3) (= seg-1 "files") (= seg-3 "tokens"))
        (update-in index [:tokens seg-2] bfc/conj-vec {:entry entry})

        ;; files/<file-id>/tokens-status.json
        (and (= seg-n 3) (= seg-1 "files") (= seg-3 "tokens-status"))
        (update-in index [:tokens-status seg-2] bfc/conj-vec {:entry entry})

        ;; files/<file-id>/thumbnails/<tag>/<page-id>/<frame-id>.json
        (and (= seg-n 6) (= seg-1 "files") (= seg-3 "thumbnails"))
        (update-in index [:thumbnails seg-2] bfc/conj-vec
                   {:entry entry
                    :tag (nth segs 3)
                    :page-id (parse-uuid (nth segs 4))
                    :frame-id (parse-uuid (nth segs 5))
                    :file-id seg-2})

        ;; files/<file-id>/pages/<page-id>/<shape-id>.json
        ;; Check for an empty shape basename before page metadata, since split
        ;; discards the trailing segment.
        page-shape?
        (index-page-shape index seg-2 seg-4 (or seg-5 "") entry
                          (and trailing-slash? (= seg-n 5)))

        ;; files/<file-id>/pages/<page-id>.json
        (and page-path? (= seg-n 4))
        (let [file-id (parse-uuid seg-2)
              page-id (parse-uuid seg-4)]
          (if (and file-id
                   (or (not= seg-2 (str file-id))
                       (and page-id (not= seg-4 (str page-id)))))
            (update index :noncanonical-page-paths (fnil conj #{}) file-id)
            (update-in index [:pages seg-2] bfc/conj-vec
                       {:entry entry :id page-id})))

        ;; files/<file-id>/pages/<page-id>/chunks/<n>.json(.zstd)
        chunk?
        (if-let [n (parse-long (nth segs 5))]
          (update-in index [:page-chunks seg-2 (nth segs 3)] bfc/conj-vec
                     {:entry entry :index n})
          index)

        ;; files/<file-id>/<category>/<object-id>.json
        (and (= seg-n 4)
             (= seg-1 "files")
             (contains? file-object-entry-categories seg-3))
        (update-in index [(keyword seg-3) seg-2] bfc/conj-vec
                   {:entry entry :id (parse-uuid (nth segs 3))})

        :else
        index))))

(defn- index-entries
  "Classify all the provided zip entries in a single pass and group
  them by their path shape, so import consumers can lookup their
  entries per file (and per page) instead of rescanning the whole
  entry collection for every file and page.

  A base path may appear only once in the package, in any codec: two
  entries for the same object would make the readers keep an arbitrary one,
  so they fail here instead. The name is split once, and the seen base paths
  live in this same pass."
  [entries]
  (let [seen (volatile! {})]
    (reduce (fn [index entry]
              (let [name (zip-entry-name entry)]
                (if-let [[base _codec] (split-json-entry-name name)]
                  (do
                    (when-let [other (get @seen base)]
                      (ex/raise :type :validation
                                :code :inconsistent-penpot-file
                                :hint "duplicated entry in the package"
                                :paths (vec (sort [other name]))))
                    (vswap! seen assoc base name)
                    (index-entry-name index base entry))
                  index)))
            {}
            entries)))

(defn- read-entry
  ([cfg ^ZipFile input entry]
   (read-entry cfg input entry json/read-kebab-key))
  ([cfg ^ZipFile input entry key-fn]
   (with-open [^AutoCloseable reader (zip-entry-reader cfg input entry)]
     (json/read reader :key-fn key-fn))))

(defn- check-entry-id
  "Fails when the id stored in a per-entry object does not match the one in
  its path. The packed readers refuse the same contradiction; a disagreement
  means the package is corrupt and keeping either side would hide it."
  [expected object entry]
  (when-not (= expected (:id object))
    (ex/raise :type :validation
              :code :inconsistent-penpot-file
              :hint "the id stored in an entry does not match its path"
              :path (zip-entry-name entry)
              :path-id (str expected)
              :id (str (:id object))))
  object)

(defn- read-file
  [{:keys [::bfc/input ::bfc/timestamp] :as cfg} file-id]
  (let [path  (str "files/" file-id ".json")
        entry (get-zip-entry input path)]
    (-> (read-entry cfg input entry)
        (dissoc :plugin-data)
        (decode-file)
        (update :revn d/nilv 1)
        (update :created-at d/nilv timestamp)
        (update :modified-at d/nilv timestamp)
        ;; Packages from older or custom exporters may lack `:version`; the
        ;; migration step replaces this default with the current format version.
        (update :version d/nilv 1)
        (validate-file))))

(defn- read-file-plugin-data
  [{:keys [::bfc/input] :as cfg} file-id]
  (let [path  (str "files/" file-id "/plugin-data.json")
        entry (get-zip-entry* input path)]
    (when entry
      (read-entry cfg input entry))
    nil))

(defn- read-decoded-entry
  "Read, decode and validate a bundle entry."
  [cfg entry decode validate]
  (->> (read-entry cfg (::bfc/input cfg) entry)
       (decode)
       (validate)))

(defn- packed-key-text
  "The text of a packed collection key. The json reader answers a keyword when
  the key has no slash, and the string itself otherwise."
  [k]
  (if (keyword? k) (name k) (str k)))

(defn- packed-key-id
  "The uuid of a packed collection key."
  [k]
  (parse-uuid (packed-key-text k)))

(defn- read-chunk-entries
  "Reads one JSONL chunk into a map of key → value, refusing a line that is not
  a `[key value]` pair or a key repeated inside the chunk. The key goes through
  `json/read-kebab-key`, so the in-memory keys keep the types the map layout
  used: a uuid becomes a keyword and a `tag/page-id/frame-id` stays a string."
  [{:keys [::bfc/input] :as cfg} entry]
  (let [path (zip-entry-name entry)]
    (try
      (with-open [reader (java.io.PushbackReader.
                          ^java.io.Reader (zip-entry-reader cfg input entry)
                          4096)]
        (loop [result {}]
          (let [value (json/read reader
                                 :key-fn json/read-kebab-key
                                 :eof-error? false
                                 :eof-value ::eof)]
            (if (= ::eof value)
              result
              (if (and (vector? value) (= 2 (count value)))
                (let [[k v] value
                      k     (json/read-kebab-key k)]
                  (when (contains? result k)
                    (ex/raise :type :validation
                              :code :inconsistent-penpot-file
                              :hint "a key is repeated inside a chunk"
                              :path path
                              :key (packed-key-text k)))
                  (recur (assoc result k v)))
                (ex/raise :type :validation
                          :code :inconsistent-penpot-file
                          :hint "a chunk line is not a [key value] pair"
                          :path path))))))
      (catch clojure.lang.ExceptionInfo cause
        (throw cause))
      (catch Exception cause
        (ex/raise :type :validation
                  :code :inconsistent-penpot-file
                  :hint "a chunk is not a stream of [key value] lines"
                  :path path
                  :cause cause)))))

(defn- read-indexed-chunks
  "Reads the `n` chunks named by the header at `header-path` and answers their
  maps in index order.

  A package must carry exactly the chunks its header names, once each, inside
  `0..n-1`, and no chunk may be empty: the writer never produces one, so an
  empty chunk means the package lost data."
  [{:as cfg} header-path chunk-entries n]
  (let [by-idx (reduce (fn [acc {:keys [index] :as entry}]
                         (update acc index (fnil conj []) entry))
                       {}
                       chunk-entries)]
    (doseq [[index found] by-idx]
      (when (> (count found) 1)
        (ex/raise :type :validation
                  :code :inconsistent-penpot-file
                  :hint "duplicated chunk on an entry"
                  :path (or (some-> (:entry (first found)) zip-entry-name)
                            header-path)
                  :index index))
      (when-not (<= 0 index (dec n))
        (ex/raise :type :validation
                  :code :inconsistent-penpot-file
                  :hint "a chunk index is outside the count of the entry"
                  :path (or (some-> (:entry (first found)) zip-entry-name)
                            header-path)
                  :index index
                  :chunks n)))
    (when-not (and (= n (count by-idx))
                   (every? #(contains? by-idx %) (range n)))
      (ex/raise :type :validation
                :code :inconsistent-penpot-file
                :hint "some chunks referenced on an entry not found"
                :path header-path
                :chunks n))
    (mapv (fn [index]
            (let [entry (get-in by-idx [index 0])
                  _     (when (::pre-scan cfg)
                          (tap-progress cfg {:section :manifest}))
                  chunk (read-chunk-entries cfg (:entry entry))]
              (when (empty? chunk)
                (ex/raise :type :validation
                          :code :inconsistent-penpot-file
                          :hint "a chunk is empty"
                          :path (zip-entry-name (:entry entry))))
              chunk))
          (range n))))

(defn- check-single-layout
  "Fails when a family arrives both packed and per entry: the two layouts
  would carry different objects under the same ids."
  [label packed per-entry]
  (when (and (some? packed) (seq per-entry))
    (ex/raise :type :validation
              :code :inconsistent-penpot-file
              :hint "the package carries the family packed and per entry"
              :family label)))

(defn- compact-layout-offender
  "The path of one entry that belongs to the compact layouts, or nil when the
  package carries none.

  The manifest declares the layout of the package, so the entry that declares
  a compact structure names its path: the page entry for page chunks, the
  family main entry for a packed family, `objects.json` for the packed storage
  metadata. A page chunk is always an offender: the page is what declares its
  shapes, and a verbose reader would not read them. A family or storage chunk
  whose main entry is missing is not a declaration, though: no reader visits it
  in any layout, so it stays ignored here as it does for versions 2 and 3."
  [{:keys [::entries-index]}]
  (let [index entries-index]
    (or
     (some (fn [[file-id pages]]
             (some (fn [[page-id _]]
                     (str "files/" file-id "/pages/" page-id ".json"))
                   pages))
           (:page-chunks index))

     (when (some? (:objects-packed index))
       "objects.json")

     (some (fn [category]
             (let [packed (get index (packed-collection-key category))]
               (when (seq packed)
                 (str "files/" (first (keys packed)) "/" category ".json"))))
           collection-categories))))

(defn- check-layout-matches-manifest
  "Fails when the manifest declares the verbose layout and the package carries
  the structure of the compact ones. The reader of a verbose package reads one
  entry per shape and never visits a page chunk or a packed family, so it would
  import fewer objects than the package holds."
  [{:keys [::compact?] :as cfg}]
  (when-not compact?
    (when-let [path (compact-layout-offender cfg)]
      (ex/raise :type :validation
                :code :inconsistent-penpot-file
                :hint "the package carries the compact layout but its manifest is version 1"
                :path path))))

(defn- read-packed-collection
  "Reads a packed family from its main entry and its chunks and answers the
  map of objects.

  Chunks present means the main entry is a `{:chunks n}` header; without
  chunks the main entry is the map itself. A family exists because its main
  entry exists: chunk entries without it are ignored, like any other path the
  importer does not manage. A header without its chunks, a missing index or
  an invalid count is a broken package and fails instead of merging what it
  finds, and so does a header that carries members next to the count: the
  reader would drop them."
  [{:keys [::bfc/input ::max-zip-entries] :as cfg} packed chunk-entries]
  (cond
    (and (some? packed) (seq chunk-entries))
    (let [_      (when (::pre-scan cfg)
                   (tap-progress cfg {:section :manifest}))
          path   (zip-entry-name (:entry packed))
          header (read-entry cfg input (:entry packed))]
      (when-not (and (map? header)
                     (int? (:chunks header))
                     (<= 0 (:chunks header) max-zip-entries))
        (ex/raise :type :validation
                  :code :inconsistent-penpot-file
                  :hint "invalid chunk count on a collection entry"
                  :path path
                  :chunks (:chunks header)))
      (let [members (dissoc header :chunks)]
        (when (seq members)
          (ex/raise :type :validation
                    :code :inconsistent-penpot-file
                    :hint "a chunked collection header carries more than its chunk count"
                    :path path
                    :keys (vec (keys members)))))
      (reduce (fn [acc chunk]
                (when-let [dup (first (filter #(contains? acc %) (keys chunk)))]
                  (ex/raise :type :validation
                            :code :inconsistent-penpot-file
                            :hint "an object is repeated across the chunks of a collection"
                            :path path
                            :key (packed-key-text dup)))
                (merge acc chunk))
              {}
              (read-indexed-chunks cfg path chunk-entries (:chunks header))))

    (some? packed)
    (let [_       (when (::pre-scan cfg)
                    (tap-progress cfg {:section :manifest}))
          payload (read-entry cfg input (:entry packed))]
      (when-not (map? payload)
        (ex/raise :type :validation
                  :code :inconsistent-penpot-file
                  :hint "a packed collection is not a map"
                  :path (zip-entry-name (:entry packed))))
      (when (contains? payload :chunks)
        (ex/raise :type :validation
                  :code :inconsistent-penpot-file
                  :hint "a chunked collection declares chunks but carries none"
                  :path (zip-entry-name (:entry packed))
                  :chunks (:chunks payload)))
      payload)

    :else nil))

(defn- read-packed-objects
  "Reads a packed family of objects keyed by id, applies `prepare` to every
  value and answers the map keyed by id.

  The key and the `:id` of the object must agree: the family readers index
  their result by id, so a disagreement means the package is corrupt, and
  dropping either side would hide it."
  [cfg packed chunk-entries prepare]
  (when-let [objects (read-packed-collection cfg packed chunk-entries)]
    (->> objects
         (reduce-kv (fn [acc k value]
                      (let [object (prepare value)
                            id     (packed-key-id k)]
                        (when-not (and (some? id) (= id (:id object)))
                          (ex/raise :type :validation
                                    :code :inconsistent-penpot-file
                                    :hint "the key of a packed object does not match its id"
                                    :key (packed-key-text k)
                                    :id (str (:id object))))
                        (assoc acc id object)))
                    {})
         (not-empty))))

(defn- read-file-media
  [{:keys [::entries-index] :as cfg} file-id]
  ;; The pre-scan already read (and charged) these entries for files in
  ;; the manifest: reuse the cached metadata instead of reading again.
  (if (contains? (get-in @bfc/*state* [:input-cache file-id]) :media)
    (get-in @bfc/*state* [:input-cache file-id :media])
    (let [prepare (fn [object]
                    (-> object
                        (assoc :file-id file-id)
                        (update :created-at default-now)
                        ;; FIXME: this is set default to true for setting a
                        ;; value, this prop is no longer relevant;
                        (assoc :is-local true)))
          packed  (get-in entries-index [:media-packed (str file-id)])
          chunks  (get-in entries-index [:media-chunks (str file-id)])
          entries (get-in entries-index [:media (str file-id)])
          media   (do
                    (check-single-layout :media packed entries)
                    (if packed
                      (let [media (->> (read-packed-objects cfg packed chunks
                                                            (fn [object]
                                                              (-> object
                                                                  (decode-media)
                                                                  (validate-media)
                                                                  (prepare))))
                                       vals
                                       vec
                                       not-empty)]
                        (tap-progress cfg {:section :media :file-id file-id
                                           :current (count media) :total (count media)})
                        media)
                      (->> entries
                           (reduce (fn [result {:keys [id entry]}]
                                     (let [_      (when (::pre-scan cfg)
                                                    (tap-progress cfg {:section :manifest}))
                                           object (-> (read-decoded-entry cfg entry decode-media validate-media)
                                                      (prepare))]
                                       (check-entry-id id object entry)
                                       (conj result object)))
                                   [])
                           (not-empty))))]
      media)))

(defn- read-file-colors
  [{:keys [::bfc/input ::entries-index] :as cfg} file-id]
  (let [prepare (fn [object]
                  (-> object (dissoc :plugin-data) (decode-color) (validate-color)))
        packed  (get-in entries-index [:colors-packed (str file-id)])
        chunks  (get-in entries-index [:colors-chunks (str file-id)])
        entries (get-in entries-index [:colors (str file-id)])]
    (check-single-layout :colors packed entries)
    (if packed
      (let [colors (read-packed-objects cfg packed chunks prepare)]
        (tap-progress cfg {:section :color :file-id file-id
                           :current (count colors) :total (count colors)})
        colors)
      (->> (d/enumerate entries)
           (reduce (fn [result [index {:keys [id entry]}]]
                     (let [object (-> (read-entry cfg input entry) prepare)]
                       (tap-progress cfg {:section :color :id id :file-id file-id
                                          :current (inc index) :total (count entries)})
                       (check-entry-id id object entry)
                       (assoc result id object)))
                   {})
           (not-empty)))))

(defn- read-file-components
  [{:keys [::bfc/input ::entries-index] :as cfg} file-id]
  (let [clean-component-pre-decode
        (fn [component]
          (d/update-when component :objects
                         (fn [objects]
                           (reduce-kv (fn [objects id shape]
                                        (assoc objects id (bfl/clean-shape-pre-decode shape)))
                                      objects
                                      objects))))
        prepare (fn [component]
                  (-> component
                      (bfl/remove-container-plugin-data)
                      (clean-component-pre-decode)
                      (decode-component)
                      (bfl/clean-v3-component-post-decode)
                      (validate-component)))
        packed  (get-in entries-index [:components-packed (str file-id)])
        chunks  (get-in entries-index [:components-chunks (str file-id)])
        entries (get-in entries-index [:components (str file-id)])]

    (check-single-layout :components packed entries)
    (if packed
      (let [components (read-packed-objects cfg packed chunks prepare)]
        (tap-progress cfg {:section :component :file-id file-id
                           :current (count components) :total (count components)})
        components)
      (->> (d/enumerate entries)
           (reduce (fn [result [index {:keys [id entry]}]]
                     (let [object (-> (read-entry cfg input entry) prepare)]
                       (tap-progress cfg {:section :component :id id :file-id file-id
                                          :current (inc index) :total (count entries)})
                       (check-entry-id id object entry)
                       (assoc result id object)))
                   {})
           (not-empty)))))

(defn- read-file-typographies
  [{:keys [::bfc/input ::entries-index] :as cfg} file-id]
  (let [prepare (fn [object]
                  (-> object (dissoc :plugin-data) (decode-typography) (validate-typography)))
        packed  (get-in entries-index [:typographies-packed (str file-id)])
        chunks  (get-in entries-index [:typographies-chunks (str file-id)])
        entries (get-in entries-index [:typographies (str file-id)])]
    (check-single-layout :typographies packed entries)
    (if packed
      (let [typographies (read-packed-objects cfg packed chunks prepare)]
        (tap-progress cfg {:section :typography :file-id file-id
                           :current (count typographies) :total (count typographies)})
        typographies)
      (->> (d/enumerate entries)
           (reduce (fn [result [index {:keys [id entry]}]]
                     (let [object (-> (read-entry cfg input entry) prepare)]
                       (tap-progress cfg {:section :typography :id id :file-id file-id
                                          :current (inc index) :total (count entries)})
                       (check-entry-id id object entry)
                       (assoc result id object)))
                   {})
           (not-empty)))))

(defn- read-file-tokens-lib*
  [{:keys [::bfc/input ::entries-index] :as cfg} file-id]
  (when-let [{:keys [entry]} (first (get-in entries-index [:tokens (str file-id)]))]
    (tap-progress cfg {:section :tokens-lib :file-id file-id})
    (->> (read-entry cfg input entry nil)
         (decode-tokens-lib)
         (validate-tokens-lib))))

(defn- read-file-tokens-lib
  "Read the tokens lib of a file once per import. Decoding generates new
  set ids, so the tokens lib of a library must be the same instance when
  it is imported and when it resolves the tokens status of a file that
  uses it as tokens source."
  [cfg file-id]
  (let [cache (:tokens-libs @bfc/*state*)]
    (if (contains? cache file-id)
      (get cache file-id)
      (let [tokens-lib (read-file-tokens-lib* cfg file-id)]
        (vswap! bfc/*state* assoc-in [:tokens-libs file-id] tokens-lib)
        tokens-lib))))

(defn- read-file-tokens-status
  [{:keys [::bfc/input ::entries-index] :as cfg} file-id tokens-lib]
  (when-let [{:keys [entry]} (first (get-in entries-index [:tokens-status (str file-id)]))]
    (tap-progress cfg {:section :tokens-status :file-id file-id})
    (->> (read-entry cfg input entry nil)
         (cfo/names->ids tokens-lib)
         (decode-tokens-status)
         (validate-tokens-status))))

(defn- raise-invalid-shape-identity
  [file-id page-id reason hint]
  (ex/raise :type :validation
            :code :binfile-invalid-shape-identity
            :reason reason
            :hint hint
            :file-id file-id
            :page-id page-id))

(defn- check-shape-entries
  [entries file-id page-id]
  (reduce (fn [ids {:keys [id]}]
            (cond
              (not (uuid? id))
              (raise-invalid-shape-identity file-id page-id :invalid-entry-id
                                            "Corrupt page shape: the entry name must contain a UUID.")

              (contains? ids id)
              (raise-invalid-shape-identity file-id page-id :duplicate-shape-id
                                            "Corrupt page shape: the same UUID appears more than once.")

              :else
              (conj ids id)))
          #{}
          entries))

(defn- check-shape-entry-id
  [file-id page-id id raw-id]
  (let [shape-id (uuid/coerce raw-id)]
    (cond
      (nil? raw-id)
      (raise-invalid-shape-identity file-id page-id :missing-shape-id
                                    "Corrupt page shape: the shape is missing its ID.")

      (not (uuid? shape-id))
      (raise-invalid-shape-identity file-id page-id :invalid-shape-id
                                    "Corrupt page shape: the shape ID must be a UUID.")

      (not= id shape-id)
      (raise-invalid-shape-identity file-id page-id :shape-id-mismatch
                                    "Corrupt page shape: the shape ID does not match the entry name."))))

(defn- read-file-shapes
  [{:keys [::bfc/input ::entries-index] :as cfg} file-id page-id]
  (let [entries (get-in entries-index [:shapes (str file-id) (str page-id)])]
    (check-shape-entries entries file-id page-id)
    (->> entries
         (reduce (fn [result {:keys [id entry]}]
                   (let [raw-object (read-entry cfg input entry)]
                     (check-shape-entry-id file-id page-id id (:id raw-object))
                     (when (and (= id uuid/zero) (not= "frame" (:type raw-object)))
                       (raise-invalid-shape-identity file-id page-id :invalid-root-type
                                                     "Corrupt page shape: the root must be a frame."))
                     (assoc result id
                            (-> raw-object
                                (dissoc :plugin-data)
                                (bfl/clean-shape-pre-decode)
                                (decode-shape)
                                (bfl/repair-v3-page-text-corners)
                                (bfl/clean-v3-shape-post-decode)))))
                 {})
         (not-empty))))

(defn- get-last-raw-field
  [object field]
  (-> (reduce-kv (fn [[position :as current] key candidate]
                   (if (and (= field (json/read-kebab-key key))
                            (> (first candidate) position))
                     candidate
                     current))
                 [0 nil]
                 object)
      (second)))

(defn- check-raw-page-flow-keys
  [text canonical?]
  (let [position (volatile! 0)
        ;; Retain the original keys and mark source fields in textual order
        ;; so the raw lookup selects the same value as the normal parser.
        page     (json/read (StringReader. text)
                            :value-fn (fn [key value]
                                        (if (#{:flows :options} (json/read-kebab-key key))
                                          [(vswap! position inc) value]
                                          value)))
        source   (if canonical? page (get-last-raw-field page :options))
        flows    (get-last-raw-field source :flows)]
    (if (map? flows)
      ;; Check map identities before the schema decoder can merge UUID aliases.
      (ctp/decode-flow-map
       (map (fn [[id flow]]
              [id (if (map? flow)
                    (do
                      (ctp/check-flow-keys (keys flow))
                      (reduce-kv (fn [result key value]
                                   (let [key (json/read-kebab-key key)]
                                     (if (#{:id :name :starting-frame} key)
                                       (assoc result key value)
                                       result)))
                                 {}
                                 flow))
                    flow)])
            flows))
      (doseq [flow flows
              :when (map? flow)]
        (ctp/check-flow-keys (keys flow))))))

(defn- raise-invalid-page-identity
  [file-id reason hint]
  (ex/raise :type :validation
            :code :binfile-invalid-page-identity
            :reason reason
            :hint hint
            :file-id file-id))

(defn- check-page-entries
  [entries file-id]
  (when-not (seq entries)
    (raise-invalid-page-identity file-id :missing-pages "Corrupt file: no page metadata found."))
  (reduce (fn [ids {:keys [id]}]
            (cond
              (not (uuid? id))
              (raise-invalid-page-identity file-id :invalid-entry-id "Corrupt page: the entry name must contain a UUID.")

              (contains? ids id)
              (raise-invalid-page-identity file-id :duplicate-page-id "Corrupt page: the same UUID appears more than once.")

              :else (conj ids id)))
          #{}
          entries))

(defn- read-page-entry
  [cfg input entry file-id id recover-legacy?]
  (let [text           (with-open [^AutoCloseable reader (zip-entry-reader cfg input entry)]
                         (slurp reader))
        raw            (json/read (StringReader. text) :key-fn json/read-kebab-key)
        raw-id         (:id raw)
        page-id        (uuid/coerce raw-id)
        _              (cond
                         (nil? raw-id)
                         (raise-invalid-page-identity file-id :missing-page-id "Corrupt page: the page is missing its ID.")

                         (not (uuid? page-id))
                         (raise-invalid-page-identity file-id :invalid-page-id "Corrupt page: the page ID must be a UUID.")

                         (not= id page-id)
                         (raise-invalid-page-identity file-id :page-id-mismatch "Corrupt page: the page ID does not match the entry name."))
        canonical?     (contains? raw :flows)
        options        (:options raw)
        legacy-options (when (and recover-legacy? (not canonical?) (map? options))
                         (select-keys options [:flows]))
        flows          (if canonical? (:flows raw) (:flows legacy-options))]
    (when (and (or (vector? flows) (map? flows)) (seq flows))
      (check-raw-page-flow-keys text canonical?))
    (cond-> (dissoc raw :options)
      (seq legacy-options) (assoc :options legacy-options))))

(defn- read-page-chunks
  "Reads the chunked objects of a compact page, in chunk order, and merges them.

  The entry of the page names its chunks by count: a chunk it names but the
  package does not carry, a chunk index outside that count, an empty chunk and
  a shape repeated across chunks are broken packages, and the read fails loudly
  instead of merging nothing."
  [{:keys [::entries-index ::max-zip-entries] :as cfg} file-id page-id chunks]
  (when-not (and (int? chunks) (<= 0 chunks max-zip-entries))
    (ex/raise :type :validation
              :code :inconsistent-penpot-file
              :hint "invalid chunk count on a page entry"
              :file-id file-id
              :page-id page-id
              :chunks chunks))
  (let [header-path (str "files/" file-id "/pages/" page-id ".json")
        entries     (get-in entries-index [:page-chunks (str file-id) (str page-id)])]
    (reduce (fn [objects chunk]
              (when-let [dup (first (filter #(contains? objects %) (keys chunk)))]
                (ex/raise :type :validation
                          :code :inconsistent-penpot-file
                          :hint "a shape is repeated across the chunks of a page"
                          :path header-path
                          :key (packed-key-text dup)))
              (merge objects chunk))
            {}
            (read-indexed-chunks cfg header-path entries chunks))))

(defn- check-page-layout
  [{:keys [::entries-index ::compact?]} file-id page-id entry page]
  (let [chunks      (:chunks page)
        page-chunks (get-in entries-index [:page-chunks (str file-id) (str page-id)])]
    (when (and (not compact?) (some? chunks))
      (ex/raise :type :validation
                :code :inconsistent-penpot-file
                :hint "a verbose page declares chunks"
                :path (zip-entry-name entry)
                :chunks chunks))
    (when (and compact? (some? chunks) (contains? page :objects))
      (ex/raise :type :validation
                :code :inconsistent-penpot-file
                :hint "the page carries its shapes inline and in chunks"
                :path (zip-entry-name entry)
                :chunks chunks))
    (when (and compact? (seq (get-in entries-index [:shapes (str file-id) (str page-id)])))
      (ex/raise :type :validation
                :code :inconsistent-penpot-file
                :hint "a compact page carries individual shape entries"
                :path (zip-entry-name entry)))
    (when (and (nil? chunks) (seq page-chunks))
      (ex/raise :type :validation
                :code :inconsistent-penpot-file
                :hint "the page carries chunks but declares no count"
                :path (zip-entry-name entry)
                :chunks (count page-chunks)))))

(defn- expand-compact-page
  [page file-id page-id]
  (let [objects (:objects page)]
    (when (contains? objects uuid/zero)
      (let [root (get objects uuid/zero)]
        (when-some [id (:id root)]
          (check-shape-entry-id file-id page-id uuid/zero id))
        (when-not (= :frame (:type root))
          (raise-invalid-shape-identity file-id page-id :invalid-root-type
                                        "Corrupt page shape: the root must be a frame."))))
    (-> (fsc/expand-page page)
        (update :objects d/update-vals bfl/clean-v3-shape-post-decode))))

(defn- read-file-page
  [{:keys [::bfc/input ::entries-index ::compact?] :as cfg} file-id {:keys [id entry]} recover-legacy? index total]
  (when (contains? (:noncanonical-shape-paths entries-index) [file-id id])
    (raise-invalid-shape-identity file-id id :noncanonical-shape-path
                                  "Corrupt page shape: the entry path does not match the required format."))
  (let [raw-page (read-page-entry cfg input entry file-id id recover-legacy?)
        chunks   (:chunks raw-page)]
    (check-page-layout cfg file-id id entry raw-page)
    (let [page (cond-> raw-page
                 (and compact? (some? chunks))
                 (assoc :objects (read-page-chunks cfg file-id id chunks))
                 compact?
                 (update :objects d/update-vals bfl/clean-shape-pre-decode))
          page (-> page
                   (bfl/remove-container-plugin-data)
                   (decode-page)
                   (dissoc :chunks))]
      (tap-progress cfg {:section :page :id id :file-id file-id
                         :current (inc index) :total total})
      (let [page (if compact?
                   (expand-compact-page page file-id id)
                   (assoc page :objects (read-file-shapes cfg file-id id)))]
        (update page :objects
                (fn [objects]
                  (if (contains? objects uuid/zero)
                    objects
                    (assoc objects uuid/zero (ctp/make-root-shape objects)))))))))

(defn- read-file-pages
  [{:keys [::entries-index] :as cfg} file-id recover-legacy?]
  (when (contains? (:noncanonical-page-paths entries-index) file-id)
    (raise-invalid-page-identity file-id :noncanonical-page-path
                                 "Corrupt page: the entry path does not match the required format."))
  (let [entries (get-in entries-index [:pages (str file-id)])
        total   (count entries)]
    (check-page-entries entries file-id)
    (->> (d/enumerate entries)
         (map (fn [[index entry]]
                (read-file-page cfg file-id entry recover-legacy? index total)))
         (sort-by :index)
         (reduce (fn [result {:keys [id] :as page}]
                   (assoc result id (dissoc page :index)))
                 (d/ordered-map)))))

(defn- thumbnail-key-parts
  "The `[tag page-id frame-id]` of a packed thumbnail key, failing when the
  key is not that shape: the reader compares the parts against the object, so
  a malformed key must not turn into a silent drop. The tag is the one the
  export accepts (`cth/valid-tag?`), and a trailing separator is refused
  explicitly because `str/split` drops the empty segment at the end on the JVM
  and keeps it on JS."
  [k]
  (let [text (packed-key-text k)
        segs (when-not (str/ends-with? text "/")
               (str/split text "/"))]
    (if (and (= 3 (count segs))
             (cth/valid-tag? (nth segs 0))
             (some? (parse-uuid (nth segs 1)))
             (some? (parse-uuid (nth segs 2))))
      segs
      (ex/raise :type :validation
                :code :inconsistent-penpot-file
                :hint "a packed thumbnail key is not tag/page-id/frame-id"
                :key text))))

(defn- read-file-thumbnails
  [{:keys [::bfc/input ::entries-index] :as cfg} file-id]
  ;; The pre-scan already read (and charged) these entries for files in
  ;; the manifest: reuse the cached metadata instead of reading again.
  (if (contains? (get-in @bfc/*state* [:input-cache file-id]) :thumbnails)
    (get-in @bfc/*state* [:input-cache file-id :thumbnails])
    (let [prepare (fn [object]
                    (-> object
                        (decode-file-thumbnail)
                        (validate-file-thumbnail)))
          packed  (get-in entries-index [:thumbnails-packed (str file-id)])
          chunks  (get-in entries-index [:thumbnails-chunks (str file-id)])
          entries (get-in entries-index [:thumbnails (str file-id)])
          thumbnails
          (do
            (check-single-layout :thumbnails packed entries)
            (if packed
              (let [thumbnails (->> (read-packed-collection cfg packed chunks)
                                    (reduce-kv (fn [result k value]
                                                 (let [object (prepare value)
                                                       [tag page-id frame-id] (thumbnail-key-parts k)]
                                                   (when-not (and (= tag (:tag object))
                                                                  (= (parse-uuid page-id) (:page-id object))
                                                                  (= (parse-uuid frame-id) (:frame-id object)))
                                                     (ex/raise :type :validation
                                                               :code :inconsistent-penpot-file
                                                               :hint "the key of a packed thumbnail does not match the object"
                                                               :key (packed-key-text k)
                                                               :tag (str (:tag object))
                                                               :page-id (str (:page-id object))
                                                               :frame-id (str (:frame-id object))))
                                                   (conj result object)))
                                               [])
                                    (not-empty))]
                (tap-progress cfg {:section :thumbnails :file-id file-id
                                   :current (count thumbnails) :total (count thumbnails)})
                thumbnails)
              (->> entries
                   (reduce (fn [result {:keys [page-id frame-id tag entry]}]
                             (let [_      (when (::pre-scan cfg)
                                            (tap-progress cfg {:section :manifest}))
                                   object (-> (read-entry cfg input entry) prepare)]
                               ;; The tag is the one segment of the key the export
                               ;; writes, and a row with another one would be dropped
                               ;; by the next export.
                               (when-not (cth/valid-tag? tag)
                                 (ex/raise :type :validation
                                           :code :inconsistent-penpot-file
                                           :hint "a per-entry thumbnail carries an invalid tag"
                                           :path (zip-entry-name entry)
                                           :tag (str tag)))
                               (when-not (and (= frame-id (:frame-id object))
                                              (= page-id (:page-id object))
                                              (= tag (:tag object)))
                                 (ex/raise :type :validation
                                           :code :inconsistent-penpot-file
                                           :hint "the key of a per-entry thumbnail does not match the object"
                                           :path (zip-entry-name entry)
                                           :tag (str (:tag object))
                                           :page-id (str (:page-id object))
                                           :frame-id (str (:frame-id object))))
                               (conj result object)))
                           [])
                   (not-empty))))]
      thumbnails)))

(defn- read-file-data
  [cfg file-id tokens-source recover-legacy?]
  (let [colors               (read-file-colors cfg file-id)
        typographies         (read-file-typographies cfg file-id)
        tokens-lib           (read-file-tokens-lib cfg file-id)
        effective-tokens-lib (if (and (some? tokens-source)
                                      (not= tokens-source file-id))
                               (read-file-tokens-lib cfg tokens-source)
                               tokens-lib)
        tokens-status        (read-file-tokens-status cfg file-id effective-tokens-lib)
        components           (read-file-components cfg file-id)
        _                    (read-file-plugin-data cfg file-id)
        pages                (read-file-pages cfg file-id recover-legacy?)]
    {:pages (-> pages keys vec)
     :pages-index (into {} pages)
     :colors colors
     :typographies typographies
     :tokens-lib tokens-lib
     :tokens-status tokens-status
     :components components}))

(defn- read-storage-references
  "Pre-scan the bundle references and return a map that associates every
  storage object id with the set of buckets that its references require.
  The bucket of an object is decided by the reference, so an object shared
  by references of different buckets is stored once per bucket."
  [{:keys [::manifest] :as cfg}]
  ;; Keep accepted metadata for the import: duplicate manifest file IDs must
  ;; reuse it rather than read and charge the same entries again.
  (reduce (fn [references file-id]
            (let [cfg        (assoc cfg ::pre-scan true)
                  media      (read-file-media cfg file-id)
                  thumbnails (read-file-thumbnails cfg file-id)]
              (vswap! bfc/*state* assoc-in [:input-cache file-id]
                      {:media media :thumbnails thumbnails})
              (-> references
                  (bfc/collect-storage-references :media media)
                  (bfc/collect-storage-references :thumbnail thumbnails))))
          {}
          (distinct (map :id (:files manifest)))))

(defn- import-file
  [{:keys [::db/conn ::bfc/project-id ::manifest ::tokens-sources] :as cfg}
   {file-id :id file-name :name}
   position]
  (let [cfg             (with-outer-counter cfg :files position)
        file-id'        (bfc/lookup-index file-id)
        file            (update (read-file cfg file-id) :features disj cfeat/binfile-compact-feature)
        tokens-source   (:tokens-source file)
        source-id       (when (and (some? tokens-source)
                                   (not= tokens-source file-id)
                                   (contains? tokens-sources tokens-source))
                          tokens-source)
        recover-legacy? (fmg/legacy-page-flows-pending? file)
        media           (read-file-media cfg file-id)
        thumbnails      (read-file-thumbnails cfg file-id)]

    (l/dbg :hint "processing file"
           :id (str file-id')
           :prev-id (str file-id)
           :features (str/join "," (:features file))
           :version (:version file)
           ::l/sync? true)

    (tap-progress cfg {:section :file :file-id file-id})

    (vswap! bfc/*state* update :index bfc/update-index media :id)

    (doseq [[index item] (d/enumerate media)]
      (let [params (-> item
                       (update :id bfc/lookup-index)
                       (assoc :file-id file-id')
                       (bfc/resolve-storage-row :media))]

        (tap-progress cfg {:section :media :id (:id params) :file-id file-id
                           :current (inc index) :total (count media)})

        (l/dbg :hint "inserting media object"
               :file-id (str file-id')
               :id (str (:id params))
               :media-id (str (:media-id params))
               :thumbnail-id (str (:thumbnail-id params))
               :old-id (str (:id item))
               ::l/sync? true)

        (db/insert! conn :file-media-object params)))

    (doseq [[index item] (d/enumerate thumbnails)]
      (let [media-id  (:media-id (bfc/resolve-storage-row item :thumbnail))
            object-id (-> (assoc item :file-id file-id')
                          (cth/fmt-object-id))
            params    {:file-id file-id'
                       :object-id object-id
                       :tag (:tag item)
                       :media-id media-id}]

        (l/dbg :hint "inserting object thumbnail"
               :file-id (str file-id')
               :media-id (str media-id)
               ::l/sync? true)

        (tap-progress cfg {:section :thumbnail :file-id file-id :object-id object-id
                           :current (inc index) :total (count thumbnails)})

        (db/insert! conn :file-tagged-object-thumbnail params
                    ::db/on-conflict-do-nothing? true)))

    (let [data (-> (read-file-data cfg file-id source-id recover-legacy?)
                   (d/without-nils)
                   (assoc :id file-id')
                   (cond-> (:options file)
                     (assoc :options (:options file)))
                   (bfc/normalize-imported-tokens-source
                    file-id tokens-source tokens-sources))

          file (-> (select-keys file bfc/file-attrs)
                   (dissoc :deleted-at)
                   (assoc :id file-id')
                   (assoc :data data)
                   (assoc :name file-name)
                   (assoc :project-id project-id)
                   (assoc :metadata (d/without-nils
                                     {:generated-by (get manifest :generated-by)
                                      :referer (or (get manifest :referer) (get manifest :refer))}))
                   (dissoc :options)
                   (dissoc :tokens-source)
                   (bfc/check-components-v2)
                   (bfl/clean-page-flows recover-legacy?))
          file  (bfc/process-imported-file cfg file)
          file  (ctf/check-file file)]

      ;; The file schema checks component objects only as maps.
      (doseq [component (vals (get-in file [:data :components]))
              shape (vals (:objects component))]
        (cts/check-shape-gradients shape))

      (bfm/register-pending-migrations! cfg file)
      (bfc/save-file! cfg file)

      file-id')))

(defn- import-file-relations
  "Import library relations from the manifest, ignoring relations whose
  endpoints are not both part of the package. Of the rest, skip edges that
  would close a dependency cycle or link a file to itself (same check as
  `link-file-to-library`, see `bfc/library-link-status`). Relations are
  processed in sorted manifest order and the first edge wins: an edge
  that would close a cycle with previously imported relations is skipped
  and logged."
  [{:keys [::db/conn ::manifest ::bfc/timestamp] :as cfg}]
  (let [relations (sort-by (fn [[file-id libr-id]] [(str file-id) (str libr-id)])
                           (:relations manifest))
        file-ids  (into #{} (map :id) (:files manifest))]
    (doseq [[index [file-id libr-id]] (d/enumerate relations)]
      (tap-progress cfg {:section :relations
                         :current (inc index)
                         :total (count relations)})

      (if (and (contains? file-ids file-id)
               (contains? file-ids libr-id)
               (true? (:is-shared (db/get* conn :file {:id (bfc/lookup-index libr-id)}))))
        (let [file-id (bfc/lookup-index file-id)
              libr-id (bfc/lookup-index libr-id)]
          (lifecycle/lock-file-library-links conn [file-id libr-id])
          (case (bfc/library-link-status cfg file-id libr-id)
            :self-link
            (l/warn :hint "ignoring self-referencing library link"
                    :file-id (str file-id)
                    :lib-id (str libr-id)
                    ::l/sync? true)

            :circular
            (l/warn :hint "ignoring circular library link"
                    :file-id (str file-id)
                    :lib-id (str libr-id)
                    ::l/sync? true)

            :ok
            (do
              (l/dbg :hint "create file library link"
                     :file-id (str file-id)
                     :lib-id (str libr-id)
                     ::l/sync? true)
              (let [rel-params {:file-id file-id
                                :library-file-id libr-id}]
                (db/insert! conn :file-library-rel rel-params)
                (bfc/write-file-library-sync conn (assoc rel-params :synced-at timestamp))))))
        (l/warn :hint "ignoring invalid file library relation"
                :file-id (str file-id)
                :lib-id (str libr-id))))))

(defn- import-storage-objects
  [{:keys [::bfc/input ::entries-index ::bfc/timestamp] :as cfg}]
  ;; IMPORTANT: we strongly do not reuse the main connection that can
  ;; run inside a transaction because the storage upload process can
  ;; fail in the middle of uploading and leave garbage on the underlying
  ;; backend, if we participate in the main transaction and it aborts
  ;; we will lose all registry of the pending to reconcile blobs
  ;; what the storage subsystem registers in other parallel
  ;; transaction
  (let [storage    (sto/resolve cfg)
        prepare    (fn [object]
                     (-> object
                         (decode-storage-object)
                         (dissoc :bucket)
                         (d/update-when :content-type bfc/normalize-content-type)
                         (validate-storage-object)))
        packed     (:objects-packed entries-index)
        chunks     (:objects-chunks entries-index)
        entries    (:objects entries-index)
        _          (check-single-layout :objects packed entries)
        ;; Without object entries there is nothing to persist and no
        ;; reference to resolve: skip the media/thumbnails pre-scan.
        references (if (or (seq entries) (some? packed))
                     (read-storage-references cfg)
                     {})
        ;; Only the objects that some reference uses are persisted. In
        ;; the per-entry layout the unreferenced entries are not even
        ;; read; in the packed layout the chunks are read whole and the
        ;; result is filtered here.
        objects    (if packed
                     (when-let [all (read-packed-objects cfg packed chunks prepare)]
                       (into (d/ordered-map)
                             (filter (fn [[id _object]]
                                       (contains? references id)))
                             all))
                     (reduce (fn [acc {:keys [id entry]}]
                               (let [object (prepare (read-entry cfg input entry))]
                                 (check-entry-id id object entry)
                                 (assoc acc id object)))
                             (d/ordered-map)
                             (filterv #(contains? references (:id %)) entries)))
        total      (count objects)]

    (doseq [[index [id object]] (d/enumerate objects)
            :let [buckets (get references id)]]
      ;; The bucket of each object is decided by the reference: an object
      ;; shared by references of different buckets is stored once per
      ;; bucket.
      (tap-progress cfg {:section :storage-objects
                         :current (inc index) :total total})
      (let [ext     (cmedia/mtype->extension (:content-type object))
            path    (str "objects/" id ext)
            content (zip-entry-storage-content input
                                               (get-zip-entry input path)
                                               :max-size (::max-binary-entry-size cfg))]

        (when (not= (:size object) (sto/get-size content))
          (ex/raise :type :validation
                    :code :inconsistent-penpot-file
                    :hint "found corrupted storage object: size does not match"
                    :path path
                    :expected-size (:size object)
                    :found-size (sto/get-size content)))

        (let [max (::max-binary-entry-size cfg)]
          (when (> (sto/get-size content) max)
            (ex/raise :type :validation
                      :code :binfile-binary-entry-too-large
                      :hint (str "storage object exceeds maximum size: " (sto/get-size content))
                      :path path
                      :max max
                      :found (sto/get-size content))))

        (when-let [hash (get object :hash)]
          (when (not= hash (sto/get-hash content))
            (ex/raise :type :validation
                      :code :inconsistent-penpot-file
                      :hint "found corrupted storage object: hash does not match"
                      :path path
                      :expected-hash (:hash object)
                      :found-hash (sto/get-hash content))))

        (let [clean   (when (bfc/svg-object? object)
                        (let [limit (::max-binary-entry-size cfg)
                              raw   (with-open [istream (cond-> (zip-entry-stream input (get-zip-entry input path))
                                                          limit (size-limiting-stream limit :binfile-binary-entry-too-large path))]
                                      (io/read istream))]
                          (bfc/sanitize-imported-svg object raw)))
              content (if-let [{:keys [bytes hash]} clean]
                        (-> (sto/content bytes)
                            (sto/wrap-with-hash hash))
                        content)]

          (doseq [bucket buckets]
            (let [params  (-> object
                              (dissoc :id :size)
                              (assoc :bucket bucket)
                              (assoc ::sto/content content)
                              (assoc ::sto/deduplicate? true)
                              (assoc ::sto/touched-at timestamp))
                  sobject (sto/put-object! storage params)]

              (l/dbg :hint "persisted storage object"
                     :id (str (:id sobject))
                     :prev-id (str id)
                     :bucket bucket
                     ::l/sync? true)

              (vswap! bfc/*state* bfc/assoc-storage-id id bucket (:id sobject)))))))))

(defn- add-to-file
  "Add a resolved library entry to a file in the file-grouped resolution.
  `key` is :done (auto-linked) or :pending (needs resolution)."
  [acc file-id file-name key entry]
  (update acc file-id (fn [file]
                        (let [file (or file {:id file-id
                                             :name file-name
                                             :done []
                                             :pending []})]
                          (update file key conj entry)))))

(defn- compute-link-decisions
  "Only a unique editable match can remap references. Keep the original
  candidate IDs for reporting, not their mutable file or project details."
  [{:keys [::db/conn ::manifest ::bfc/team-id ::bfc/profile-id] :as cfg}]
  (let [file-ids     (into #{} (map :id) (:files manifest))
        ;; A busy graph leaves all optional links pending. Once reserved,
        ;; moves and unpublish cannot invalidate the fresh read before commit.
        graph-locked (delay (lifecycle/try-lock-team-library-links conn team-id))]
    (reduce
     (fn [acc ext-lib]
       (let [slug (:slug ext-lib)]
         (if (or (nil? slug)
                 (contains? file-ids (:id ext-lib))
                 (not-any? file-ids (:used-by ext-lib)))
           acc
           (let [ids (mapv :id (bfc/find-shared-files-by-slug cfg team-id slug))
                 id  (first ids)]
             (if (and (= 1 (count ids))
                      (:can-edit (bfc/get-file-permissions conn profile-id id))
                      @graph-locked
                      (seq (bfc/get-pending-library-candidates conn team-id ids slug))
                      (:can-edit (bfc/get-file-permissions conn profile-id id)))
               (assoc acc (:id ext-lib) {:library-id id})
               (assoc acc (:id ext-lib) {:candidate-ids ids}))))))
     {}
     (:external-libraries manifest))))

(defn- resolve-and-link-libraries
  "Persist the links used for remapping under the same team graph lock.
   Refresh only the unresolved choices for the per-file report."

  [{:keys [::db/conn ::manifest ::bfc/team-id ::bfc/timestamp]}
   decisions
   files-info]
  (assert (uuid? team-id) "team-id should be provided")

  (let [file-ids (keys files-info)]
    (reduce
     (fn [acc ext-lib]
       (assert (contains? ext-lib :id) "expected `:id` on ext-lib")
       (assert (contains? ext-lib :name) "expected `:name` on ext-lib")
       (assert (contains? ext-lib :used-by) "expected `:used-by` on ext-lib")
       (assert (contains? ext-lib :slug) "expected `:slug` on ext-lib")

       (let [used-by (into #{} (map bfc/lookup-index) (:used-by ext-lib))]
         (cond
           ;; No slug → skip
           (nil? (:slug ext-lib))
           acc

           ;; Has decision → auto-link (single match + can-edit)
           (:library-id (get decisions (:id ext-lib)))
           (let [{:keys [library-id]} (get decisions (:id ext-lib))
                 used-by (filter used-by file-ids)]
             (doseq [file-id used-by]
               (let [rel-params {:file-id file-id :library-file-id library-id}
                     inserted   (db/insert! conn :file-library-rel rel-params
                                            {::db/on-conflict-do-nothing? true})]
                 ;; Two manifest entries can resolve to the same direct link.
                 (when-not (:file-id inserted)
                   (db/get conn :file-library-rel rel-params))
                 (bfc/write-file-library-sync conn (assoc rel-params :synced-at timestamp))))
             (let [entry {:id (:id ext-lib)
                          :name (:name ext-lib)
                          :linked-to library-id}]
               (reduce (fn [acc file-id]
                         (add-to-file acc file-id (get files-info file-id) :done entry))
                       acc used-by)))

           :else
           (let [ids        (:candidate-ids (get decisions (:id ext-lib)))
                 candidates (bfc/get-pending-library-candidates conn team-id ids (:slug ext-lib))]
             (if (empty? candidates)
               acc
               (let [entry {:id (:id ext-lib)
                            :name (:name ext-lib)
                            :candidates candidates}]
                 (reduce (fn [acc file-id]
                           (add-to-file acc file-id (get files-info file-id) :pending entry))
                         acc used-by)))))))

     {}
     (:external-libraries manifest))))

(defn- import-files*
  [{:keys [::manifest] :as cfg}]
  (bfc/configure-import-transaction cfg)

  (vswap! bfc/*state* update :index bfc/update-index (:files manifest) :id)

  (import-storage-objects cfg)

  ;; Pre-resolve external libraries and add their id mappings to the index
  ;; BEFORE importing files. This allows relink-refs (inside process-file)
  ;; to correctly remap :component-file references to the destination library.
  ;; Only remap when a link will actually be created (single match + can-edit).
  (let [decisions      (compute-link-decisions cfg)
        tokens-sources (into (set (map :id (:files manifest)))
                             (keep (fn [[id decision]] (when (:library-id decision) id)))
                             decisions)]
    (doseq [[old-lib-id {:keys [library-id]}] decisions]
      (when library-id
        (l/trc :hint "pre-resolving external library"
               :old-id (str old-lib-id)
               :new-id (str library-id))
        (vswap! bfc/*state* update :index assoc old-lib-id library-id)))

    (let [cfg        (assoc cfg ::tokens-sources tokens-sources)
          files      (get manifest :files)
          total      (count files)
          file-ids   (reduce (fn [result [index file]]
                               (let [name' (get file :name)
                                     file  (assoc file :name name')]
                                 (conj result (import-file cfg file
                                                           {:current (inc index)
                                                            :total total}))))
                             []
                             (d/enumerate files))
          ;; Build map of file-id to file-name for resolution
          files-info (into {} (map (fn [file-id manifest-file]
                                     [file-id (:name manifest-file)])
                                   file-ids
                                   files))]

      (import-file-relations cfg)

      (let [resolution (resolve-and-link-libraries cfg decisions files-info)]
        (bfc/convert-deferred-files cfg)
        (bfm/apply-pending-migrations! cfg)
        (run! #(fsnap/record-current-base cfg % nil) file-ids)
        {:file-ids   file-ids
         :resolution resolution}))))

(defn- import-files
  [{:keys [::bfc/timestamp ::bfc/input] :or {timestamp (ct/now)} :as cfg}]

  (assert (instance? ZipFile input) "expected zip file")
  (assert (ct/inst? timestamp) "expected valid instant")

  ;; Resolve all import limits once per job (see `setup-limits`); every
  ;; bounded read below accounts its actual decompressed bytes against the
  ;; shared job-wide budget, so many entries each under the per-entry cap
  ;; cannot sum to an unreasonable total.
  (let [cfg      (-> cfg
                     (update ::bfc/features disj cfeat/binfile-compact-feature)
                     (setup-limits))
        manifest (-> (read-manifest cfg input)
                     (validate-manifest))
        version  (:version manifest)
        compact? (case version
                   1 false
                   (2 3) true
                   (ex/raise :type :validation
                             :code :invalid-binfile-v3-manifest
                             :hint "unsupported manifest version"
                             :version version))
        entries  (read-zip-entries input)

        max      (::max-zip-entries cfg)
        _        (when (> (count entries) max)
                   (ex/raise :type :validation
                             :code :too-many-zip-entries
                             :hint (str "zip file has too many entries: " (count entries))
                             :max max
                             :found (count entries)))

        cfg      (-> cfg
                     (assoc ::entries-index (index-entries entries))
                     (assoc ::manifest manifest)
                     (assoc ::compact? compact?)
                     (assoc ::bfc/timestamp timestamp))]

    (check-layout-matches-manifest cfg)

    (when-not (= "penpot/export-files" (:type manifest))
      (ex/raise :type :validation
                :code :invalid-binfile-v3-manifest
                :hint "unexpected type on manifest"
                :manifest manifest))

    ;; Check if all files referenced on manifest are present
    (doseq [{file-id :id features :features} (:files manifest)]
      (let [path (str "files/" file-id ".json")]

        (when-not (get-zip-entry input path)
          (ex/raise :type :validation
                    :code :invalid-binfile-v3
                    :hint "some files referenced on manifest not found"
                    :path path
                    :file-id file-id))

        (cfeat/check-supported-features! (cfeat/migrate-legacy-features features))))

    (tap-progress cfg {:section :manifest})

    (binding [bfc/*state* (volatile! {:media [] :index {}})]
      (db/tx-run! cfg import-files*))))

;; --- PUBLIC API

(defn export-files!
  "Do the exportation of a specified file in custom penpot binary
  format. The cfg carries what `bfc/export-cfg` froze: `::bfc/file-ids`
  (the files to export), `::bfc/export-type` (how linked libraries are
  handled), `::bfc/variant` (the layout of the pages) and
  `::bfc/output` (where the package is written). When
  `::bfc/profile-id` is present, every requested root must be readable by
  that profile in the export snapshot. Callers that omit it are trusted
  internal callers; a present nil profile does not grant access.

  Read the graph and file data in one repeatable-read snapshot. File
  migrations run in memory; storage metadata uses the snapshot connection.
  Shared locks let exports read files in different orders while excluding
  writers. The transaction never locks the job row that heartbeats update.

  `::bfc/export-type` determines how linked libraries are handled.
  Valid values: `:include-libraries` (include linked libraries),
  `:merge-libraries` (embed library assets in the file),
  `:detach-libraries` (treat assets as basic objects),
  `:link-later` (preserve component metadata for relinking on import).

  `::bfc/variant` determines the layout of the package: `:compact`
  embeds every shape of a page in chunked entries, packs the components,
  colors, typographies, media descriptors, thumbnails and storage
  objects of a file into one entry per family, marks the manifest with
  version 2, and is the default set by `bfc/export-cfg`; `:verbose`
  writes one JSON entry per shape and is used when a direct call supplies
  no variant; `:compact-<codec>` (today
  `:compact-zstd`) does the same but writes the chunks and the packed
  families as frames of that codec, and marks the manifest with version
  3. The importer reads all of them and detects the codec of each entry
  by its `.json.<codec>` suffix, so the choice is about the size of the
  package, not about what can be opened."

  [{:keys [::bfc/file-ids ::bfc/output] :as cfg}]

  (assert
   (and (set? file-ids) (every? uuid? file-ids))
   "expected a set of uuid's for `::bfc/file-ids` parameter")

  (assert
   (satisfies? jio/IOFactory output)
   "expected instance of jio/IOFactory for `::bfc/output`")

  (let [id (uuid/next)
        tp (ct/tpoint)
        ab (volatile! false)
        cs (volatile! nil)]

    (try
      (l/info :hint "start exportation" :export-id (str id))
      (binding [bfc/*state* (volatile! (bfc/initial-state))]
        (with-open [^AutoCloseable output (io/output-stream output)]
          (with-open [^AutoCloseable output (ZipOutputStream. output)]
            (db/tx-run! (assoc (db/own-transaction cfg) ::db/isolation :repeatable-read)
                        (fn [cfg]
                          (bfc/set-transaction-idle-timeout cfg)
                          (when (contains? cfg ::bfc/profile-id)
                            (doseq [file-id file-ids]
                              (when-not (and (uuid? (::bfc/profile-id cfg))
                                             (:can-read (perms/get-file-read-permissions
                                                         cfg (::bfc/profile-id cfg) file-id)))
                                (ex/raise :type :not-found
                                          :code :object-not-found
                                          :hint "not found"))))
                          (let [cfg (assoc cfg ::output output ::bfc/export-read-only true)]
                            (export-files cfg)
                            (export-storage-objects cfg)))))))

      (catch java.util.zip.ZipException cause
        (vreset! cs cause)
        (vreset! ab true)
        (throw cause))

      (catch java.io.IOException cause
        (vreset! ab true)
        (vreset! cs cause)
        (throw cause))

      (catch clojure.lang.ExceptionInfo cause
        (vreset! ab true)
        (vreset! cs cause)
        (throw cause))

      (catch Throwable cause
        (vreset! cs cause)
        (vreset! ab true)
        (throw cause))

      (finally
        (l/info :hint "exportation finished" :export-id (str id)
                :elapsed (str (inst-ms (tp)) "ms")
                :aborted @ab
                :cause @cs)))))

(defn import-files!
  [{:keys [::bfc/input] :as cfg}]

  (when (::bfc/file-id cfg)
    (ex/raise :type :validation
              :code :not-supported
              :hint "in-place import is not supported"
              :file-id (::bfc/file-id cfg)))

  (assert
   (and (uuid? (::bfc/profile-id cfg))
        (uuid? (::bfc/project-id cfg)))
   "expected valid profile-id and project-id on `cfg`")

  (assert
   (io/coercible? input)
   "expected instance of jio/IOFactory for `input`")

  (let [id (uuid/next)
        tp (ct/tpoint)
        cs (volatile! nil)]

    (l/info :hint "import: started" :id (str id))
    (try
      (with-open [input (ZipFile. ^File (fs/file input))]
        (import-files (assoc cfg ::bfc/input input)))

      (catch Throwable cause
        (vreset! cs cause)
        (throw cause))

      (finally
        (l/info :hint "import: terminated"
                :id (str id)
                :elapsed (ct/format-duration (tp))
                :error? (some? @cs))))))

(defn get-manifest
  "Reads and validates the manifest of a `.penpot` file at `path`.
  The legacy RPC reads it synchronously; an upload-backed import job reads
  it during preparation. Limits come from `cfg` or namespace defaults when
  its import limit keys are absent. Neither caller adds the configured
  limits from `bfc/import-cfg`, which the subsequent import uses."
  [cfg path]
  (let [cfg (setup-limits cfg)]
    (with-open [^AutoCloseable input (ZipFile. ^File (fs/file path))]
      (-> (read-manifest cfg input)
          (validate-manifest)))))
