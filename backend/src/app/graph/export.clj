;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.graph.export
  "The relations of one Penpot file, as a zip of Parquet tables.

  The zip holds a fixed set of entries, so a reader finds the same tables and
  the same columns for every file, with no row where the file has nothing:

  - `nodes/<Type>.parquet`, one per node type of `app.graph.schema.nodes`. A
    row is one document, page, live component or page shape, and a column is
    one of its attributes.
  - `relations/IsChildOf.parquet`: page or component to document, shape to
    page or parent shape. `position` is the place among the siblings.
  - `relations/IsInstanceOf.parquet`: instance head to component.
  - `relations/RefersTo.parquet`: shape of a copy to the shape it follows, as
    `app.common.types.file/find-ref-shape` resolves it.

  A shape id repeats across pages when a page is duplicated. The key of a shape
  is the pair `(page_id, id)`, and a relation names both for each end. Every
  end of a relation has a row in its node table, so a relation into a library
  or into a deleted component is absent.

  Each table carries the file id, the revision and the schema version in the
  key-value metadata of the Parquet file."
  (:require
   [app.binfile.common :as bfc]
   [app.common.json :as json]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.config :as cf]
   [app.graph.parquet :as parquet]
   [app.graph.projection.document :as projection.document]
   [app.graph.relation-overlay :as overlay]
   [app.graph.relation-overlay.queries :as queries]
   [app.graph.schema.nodes :as nodes]
   [app.graph.schema.values :as values]
   [cuerdas.core :as str]
   [datascript.core :as d])
  (:import
   java.io.OutputStream
   java.util.zip.ZipEntry
   java.util.zip.ZipOutputStream))

(set! *warn-on-reflection* true)

;; --- Node tables

(defn- column-type
  "The `app.graph.parquet` type of a column type of the registry."
  [type]
  (if-let [element (values/list-element type)]
    [:list (column-type element)]
    (if-let [[key-type value-type] (values/map-types type)]
      [:map (column-type key-type) (column-type value-type)]
      (if-let [fields (seq (values/struct-fields type))]
        [:struct (mapv (fn [[name type]] [name (column-type type)]) fields)]
        (keyword (str/lower type))))))

(defn- column-value
  "A value shaped by `values/coerce`, as the Parquet writer takes it."
  [type v]
  (when (some? v)
    (if (keyword? type)
      (case type
        :json      (json/encode v)
        :string    (if (keyword? v) (name v) (str v))
        :uuid      (str v)
        :timestamp (ct/inst v)
        v)
      (let [[kind a b] type]
        (case kind
          :list   (mapv (partial column-value a) v)
          :map    (into {}
                        (map (fn [[k v]] [(column-value a k) (column-value b v)]))
                        v)
          :struct (into {}
                        (map (fn [[name type]] [name (column-value type (get v name))]))
                        a))))))

(defn- get-node-table
  [table attrs]
  (let [columns (mapv (fn [k]
                        (let [type (nodes/column-ladybug-type table k)]
                          {:key     k
                           :name    (nodes/column-name table k)
                           :source  type
                           :type    (column-type type)
                           :map-key (nodes/column-map-key-fn table k)}))
                      (nodes/column-keys table))]
    {:path    (str "nodes/" table)
     :columns (mapv (juxt :name :type) columns)
     :rows    (mapv (fn [attrs]
                      (into {}
                            (map (fn [{:keys [key name source type map-key]}]
                                   (let [v (get attrs key)
                                         v (if (and v map-key) (update-keys v map-key) v)]
                                     [name (column-value type (values/coerce source v))])))
                            columns))
                    attrs)}))

;; --- Relation tables

(def ^:private relation-columns
  [["from_type" :string]
   ["from_page_id" :uuid]
   ["from_id" :uuid]
   ["to_type" :string]
   ["to_page_id" :uuid]
   ["to_id" :uuid]])

(defn- get-relation-table
  "The table of `relation` for pairs of `[type page-id id]`. The rows are
  sorted, because a query returns a set and an export must be reproducible."
  [relation pairs]
  {:path    (str "relations/" relation)
   :columns relation-columns
   :rows    (->> pairs
                 (map (fn [ends]
                        (zipmap (map first relation-columns)
                                (map #(some-> % str) (flatten ends)))))
                 (sort-by (juxt #(get % "from_page_id") #(get % "from_id")
                                #(get % "to_page_id") #(get % "to_id"))))})

(defn- get-child-table
  [edges]
  {:path    "relations/IsChildOf"
   :columns (conj relation-columns ["position" :int64])
   :rows    (mapv (fn [{:keys [from-table from-page-id from-id to-table to-page-id to-id position]}]
                    {"from_type"    from-table
                     "from_page_id" (some-> from-page-id str)
                     "from_id"      (str from-id)
                     "to_type"      to-table
                     "to_page_id"   (some-> to-page-id str)
                     "to_id"        (str to-id)
                     "position"     position})
                  edges)})

(def ^:private instances-query
  '[:find ?page-id ?id ?component-id
    :in $ %
    :where
    (on-page ?s)
    (instance-of ?s ?c)
    [?s :shape/container ?page]
    [?page :container/id ?page-id]
    [?s :shape/id ?id]
    [?c :component/id ?component-id]])

(defn get-tables
  "Every table of the export of a realized `file`, in a fixed order: `:path`
  is the zip entry without its extension, and `:columns` and `:rows` are what
  `app.graph.parquet/encode-table` takes."
  [{:keys [data] :as file}]
  (let [{:keys [nodes edges]} (projection.document/projection-data data file)

        db     (overlay/build data file)
        shapes (into {}
                     (for [table                nodes/shape-tables
                           {:keys [page-id id]} (get nodes table)]
                       [[page-id id] [table page-id id]]))]

    (-> (mapv (fn [{:keys [table]}] (get-node-table table (get nodes table)))
              nodes/node-types)
        (conj (get-child-table edges))
        (conj (get-relation-table
               "IsInstanceOf"
               (for [[page-id id component-id] (d/q instances-query db queries/rules)
                     :let  [shape (get shapes [page-id id])]
                     :when (some? shape)]
                 [shape ["Component" nil component-id]])))
        (conj (get-relation-table
               "RefersTo"
               (for [[page-id id ref-page-id ref-id] (queries/refers-to-pairs db)
                     :let  [shape (get shapes [page-id id])
                            ref   (get shapes [ref-page-id ref-id])]
                     :when (and (some? shape) (some? ref))]
                 [shape ref]))))))

;; --- Export

(defn write-tables
  "Write the relations of a realized `file` to `output` as a zip of Parquet
  tables, and close `output`. Returns the number of rows per table."
  [file ^OutputStream output]
  (ctf/check-file-data (:data file))
  (let [metadata {"producer"       (str "penpot " (:full cf/version))
                  "schema_version" nodes/schema-version
                  "file_id"        (str (:id file))
                  "revision"       (str (:revn file))}]
    (with-open [zip (ZipOutputStream. output)]
      (reduce (fn [result {:keys [path columns rows]}]
                (.putNextEntry zip (ZipEntry. (str path ".parquet")))
                (.write zip (parquet/encode-table columns rows metadata))
                (.closeEntry zip)
                (assoc result path (count rows)))
              (sorted-map)
              (get-tables file)))))

(defn export-file
  "Write the relations of the stored file `file-id` to `output`, as
  `write-tables` does. The read applies pending migrations in memory only, so
  an export leaves the stored file as it is."
  [cfg file-id output]
  (write-tables (bfc/get-file cfg file-id :realize? true :read-only? true) output))
