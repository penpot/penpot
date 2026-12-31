;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.graph.schema.types
  "Map Malli schemas to the column types of `app.graph.parquet`.

  A column has one type for every row, so this mapping is the whole of the
  export's typing, and it is worth being tight: a rect as four numbers is a row
  a consumer reads directly, where the same value as `:json` is text somebody
  has to parse and trust. `:json` is the fallback of last resort, taken only
  where the Malli schema admits shapes no single column can hold.

  Three groups, in the order the mapping tries them:

  1. **Scalars** (`scalar-types`): the leaf Malli types.
  2. **Registered composites** (`custom-types`): Penpot's own value types whose
     *layout* is fixed even though Malli only sees a map or a string. The tight
     encoding is a modelling decision, which the schema does not express.
  3. **Structure**: a collection becomes a `:list`, a `:map-of` a `:map`, and a
     closed map of scalars a `:struct`. Anything that could be more than one
     shape (a `:multi`, an `:or`, a map with optional keys) becomes `:json`.

  `app.graph.schema.values/coerce` gives a value the layout of its type. The
  two must move together."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [clojure.string :as str]
   [malli.core :as m]))

(def ^:private malli-opts sm/default-options)

(def ^:private scalar-types
  {::sm/uuid        :uuid
   ::sm/safe-number :double
   ::sm/safe-double :double
   ::sm/safe-int    :int64
   ::sm/number      :double
   ::sm/boolean     :boolean
   ::sm/int         :int64
   ::ct/inst        :timestamp
   :uuid            :uuid
   :string          :string
   :int             :int64
   :double          :double
   :float           :double
   :boolean         :boolean
   :keyword         :string
   :inst            :timestamp})

(def ^:private custom-types
  "Penpot value types with a fixed layout Malli does not express.

  - `::gmt/matrix`: the affine transform, `[a b c d e f]`.
  - `::gpt/point`: `[x y]`.
  - `::grc/rect`: `[x y width height]`. `x1`/`y1`/`x2`/`y2` are dropped: they
    are derivable from those four.
  - `::clr/hex-color`: `#RRGGBB` packed as `0xRRGGBBAA`, so colours compare and
    group without string handling."
  {:app.common.geom.matrix/matrix     [:list :double]
   :app.common.geom.point/point       [:list :double]
   :app.common.geom.rect/rect         [:list :double]
   :app.common.types.color/hex-color  :uint32})

(def ^:private collection-types
  #{:vector :sequential :set ::sm/vec ::sm/set ::sm/coll})

(def ^:private registered-collection-types
  "Registered collection schemas whose element type is not in `children`."
  {::sm/set-of-strings  [:list :string]
   ::sm/set-of-keywords [:list :string]
   ::sm/set-of-uuid     [:list :uuid]
   ::sm/vec-of-uuid     [:list :uuid]})

(defn- normalize-schema
  "Resolve refs, but stop at a schema this namespace maps explicitly.

  Order matters: `::grc/rect` derefs to an `:and` over a map, and following
  that would lose its fixed layout."
  [schema]
  (let [s (sm/schema schema)]
    (if (and (m/-ref-schema? s)
             (not (contains? custom-types (m/type s)))
             (not (contains? registered-collection-types (m/type s))))
      (recur (m/deref s malli-opts))
      s)))

(declare column-type)

(defn- entry-child
  "The value schema of a Malli map entry (`[k s]` or `[k props s]`)."
  [entry]
  (if (> (count entry) 2) (nth entry 2) (nth entry 1)))

(defn- entry-optional?
  [entry]
  (and (> (count entry) 2)
       (:optional (nth entry 1))))

(defn- flat?
  "Is `type` a scalar, or a list of them at any depth?"
  [type]
  (or (keyword? type)
      (and (= :list (nth type 0))
           (flat? (nth type 1)))))

(defn- struct-type
  "The `:struct` type of a closed map of flat fields, or nil when JSON is the
  honest answer. A field name is snake_case, like a column name.

  A struct is a fixed layout: every field present, every field a single type.
  An optional key would make the layout depend on the row, and a consumer that
  reads a map nested in a struct gains nothing over JSON."
  [s]
  (let [entries (m/entries s malli-opts)]
    (when (and (seq entries) (not-any? entry-optional? entries))
      (let [fields (mapv (fn [entry]
                           [(str/replace (name (key entry)) "-" "_")
                            (column-type (entry-child entry))])
                         entries)]
        (when (every? (fn [[_ type]] (and (not= :json type) (flat? type))) fields)
          [:struct fields])))))

(defn column-type
  "The column type of a Malli child schema."
  [schema]
  (let [s (normalize-schema schema)
        t (m/type s)]
    (or (scalar-types t)
        (custom-types t)
        (registered-collection-types t)
        (when (contains? collection-types t)
          (when-let [child (first (m/children s malli-opts))]
            [:list (column-type child)]))
        (case t
          (:maybe :and) (column-type (first (m/children s malli-opts)))
          ;; `::sm/one-of` is how Penpot spells a closed set of keywords:
          ;; `:blend-mode`, `:grow-type`, every `:layout-*`. One keyword, one
          ;; string.
          (:enum ::sm/one-of) :string
          :map-of (let [[key-schema value-schema] (m/children s malli-opts)]
                    [:map (column-type key-schema) (column-type value-schema)])
          :map (or (struct-type s) :json)
          ;; A schema we do not recognize. If it has no children it is a leaf,
          ;; one of Penpot's registered keyword or enum schemas, and a string
          ;; holds it exactly. If it has children it is a composite whose shape
          ;; we cannot pin down, and JSON is the honest answer.
          (if (empty? (m/children s malli-opts))
            :string
            (do
              (l/wrn :hint "unmapped composite malli type, defaulting to JSON"
                     :malli-type t)
              :json))))))
