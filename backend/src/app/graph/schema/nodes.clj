;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.graph.schema.nodes
  "Single source of truth for the node tables of `app.graph.export`.

  Each registry entry declares Penpot Malli sources plus projection
  options (`:drop`, optional `:extra`). The columns, their types and the
  table of a shape type all follow from that. Every divergence between a
  Penpot key and its column is recorded in `app.graph.schema.contract`."
  (:require
   [app.common.time :as ct]
   [app.common.types.component :as ctk]
   [app.common.types.file :as ctf]
   [app.common.types.page :as ctp]
   [app.graph.schema.contract :as contract]
   [app.graph.schema.projection :as projection]
   [app.graph.schema.types :as types]))

(def schema-version
  "penpot-graph-slice-5")

(def ^:private document-projection
  {:source ctf/schema:file
   :drop   [:data]
   ;; Attributes a file map carries that `ctf/schema:file` does not declare.
   ;;
   ;; They belong here rather than in that schema, even though the graph wants
   ;; them, because `schema:file` is on the *write* path too:
   ;; `app.binfile.common/update-file!` derives its UPDATE columns from a file
   ;; map's keys, so declaring `:backend` there made it try to write a `backend`
   ;; column, which the `file` table does not have — it is synthesized on read.
   ;; A projection `:extra` is local to the graph and cannot reach a write.
   ;;
   ;; `:options` is lifted out of `:data` before the blob is dropped
   ;; (`app.graph.projection.document/document-attrs`); the rest come off the file
   ;; map as `get-file` returns it.
   :extra  [:map
            [:options {:optional true} [:maybe :map]]
            [:backend {:optional true} [:maybe :string]]
            [:comment-thread-seqn {:optional true} [:maybe :int]]
            [:ignore-sync-until {:optional true} [:maybe ::ct/inst]]]})

(def ^:private page-projection
  {:source ctp/schema:page
   :drop   [:objects]})

(def ^:private component-projection
  {:source ctk/schema:component
   :drop   [:objects]
   ;; Soft-delete flag used at runtime; not in schema:component.
   :extra  [:map
            [:deleted {:optional true} :boolean]
            [:annotation {:optional true} :string]]})

(def ^:private shape-projection
  {:drop [:type]})

(def ^:private shape-node-types
  [{:table "Frame"     :penpot-type :frame   :container? true}
   {:table "Group"     :penpot-type :group   :container? true}
   {:table "Boolean"   :penpot-type :bool    :container? true}
   {:table "SVGRaw"    :penpot-type :svg-raw :container? true}
   {:table "Rectangle" :penpot-type :rect}
   {:table "Circle"    :penpot-type :circle}
   {:table "Path"      :penpot-type :path}
   {:table "Text"      :penpot-type :text}
   {:table "Image"     :penpot-type :image}])

(defn- resolve-schema
  [{:keys [schema source drop extra penpot-type]}]
  (or schema
      (when penpot-type
        (projection/project-shape-schema penpot-type
                                         {:drop  drop
                                          :extra extra}))
      (projection/project-schema source
                                 {:drop  drop
                                  :extra extra})))

(defn- shape-node-entry
  [{:keys [table penpot-type container?] :as entry}]
  (let [projection (-> shape-projection
                       (merge (:projection entry))
                       (assoc :penpot-type penpot-type))]
    {:table       table
     :penpot-type penpot-type
     :container?  container?
     :projection  projection
     :schema      (resolve-schema projection)}))

(def node-types
  "Ordered node registry."
  (into [{:table "Document"
          :projection document-projection
          :schema (resolve-schema document-projection)}
         {:table "Page"
          :projection page-projection
          :schema (resolve-schema page-projection)}
         {:table "Component"
          :projection component-projection
          :schema (resolve-schema component-projection)}]
        (map shape-node-entry shape-node-types)))

(def ^:private by-table
  (into {} (map (juxt :table identity) node-types)))

(def ^:private by-penpot-type
  (into {} (keep (fn [{:keys [penpot-type table]}]
                   (when penpot-type [penpot-type table]))
                 node-types)))

(def container-tables
  (into #{} (comp (filter :container?) (map :table)) node-types))

(def shape-tables
  (into [] (comp (filter :penpot-type) (map :table)) node-types))

(defn table-for-type
  "Map a Penpot shape `:type` keyword to a node table name."
  [penpot-type]
  (get by-penpot-type (keyword penpot-type)))

(defn- entry-child-schema
  "Return the value schema from a Malli map entry (`[k s]` or `[k props s]`)."
  [entry]
  (if (> (count entry) 2)
    (nth entry 2)
    (nth entry 1)))

(def get-columns
  "The columns of `table`, in registry order, without the keys the contract
  drops on this table. Each is a map of `:key` (the Penpot key), `:name`,
  `:type` (see `app.graph.parquet`) and `:map-key` (see `contract/map-key-fn`)."
  (memoize
   (fn [table]
     (into []
           (comp (remove #(contract/drop-key? table (first %)))
                 (map (fn [entry]
                        (let [k      (first entry)
                              column (contract/column-name k)]
                          {:key     k
                           :name    column
                           :type    (contract/column-type
                                     column
                                     (types/column-type (entry-child-schema entry)))
                           :map-key (contract/map-key-fn column)}))))
           (projection/schema-map-entries (:schema (get by-table table)))))))

(defn- get-projected-attr
  "The attribute under `k`, keyword or string key.

  `if-some`, not `or`: `false` and `0` are values."
  [attrs k]
  (if-some [v (get attrs k)]
    v
    (get attrs (name k))))

(defn project-attrs
  "Select the projected columns of `table` from `attrs`.

  A key without a value has no entry, whether `attrs` omits the key or holds
  nil under it. The result is therefore a row, not a document of the source
  schema: that schema requires `:x` of a path, and its value there is nil.
  Validate the file, never a row."
  [table attrs]
  (into {}
        (keep (fn [{:keys [key]}]
                (let [v (get-projected-attr attrs key)]
                  ;; `some?`, not truthiness: `false` and `0` are values.
                  (when (some? v) [key v]))))
        (get-columns table)))