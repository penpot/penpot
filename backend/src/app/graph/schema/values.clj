;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.graph.schema.values
  "Shape a Penpot value into the plain data its column type wants.

  `app.graph.schema.types` maps Penpot's Malli schemas onto types as tight as it
  can: a matrix is six numbers, a rect four, a colour one integer, a closed map
  a `:struct`. A tight column is only worth having if the value has that shape,
  which is what this namespace does. The bytes belong to `app.graph.parquet`."
  (:require
   [app.common.json :as json]
   [app.common.types.color :as clr]
   [clojure.string :as str]))

(def ^:private struct-field-keys
  "Field name -> the Penpot keys that may hold it.

  A struct field name is the snake_case of the Penpot key, but a value arrives
  with its original key, and some arrive from JSON with the string form. Both
  are tried before giving up."
  (memoize
   (fn [field]
     [(keyword (str/replace field "_" "-"))
      (keyword field)
      field
      (str/replace field "_" "-")])))

(defn- get-struct-field
  [value field]
  (some (fn [k] (when (contains? value k) (get value k)))
        (struct-field-keys field)))

(defn- fixed-vector
  "The numbers of a rect, a point or a matrix, held as a record or as the plain
  map a JSON round-trip leaves behind."
  [v]
  (cond
    ;; A rect: four of the eight fields, the rest being derivable.
    (and (contains? v :width) (contains? v :height))
    [(:x v) (:y v) (:width v) (:height v)]

    (and (contains? v :x) (contains? v :y))
    [(:x v) (:y v)]

    (and (contains? v :a) (contains? v :f))
    [(:a v) (:b v) (:c v) (:d v) (:e v) (:f v)]))

(defn- packed-color
  "`#RRGGBB` as the packed integer `0xRRGGBBAA`.

  Alpha defaults to opaque: the column holds a colour, and any opacity Penpot
  keeps alongside it is a separate attribute."
  [v]
  (cond
    (integer? v)
    v

    (and (string? v) (clr/valid-hex-color? v))
    (let [rgb (Long/parseLong (subs v 1) 16)]
      (bit-or (bit-shift-left rgb 8) 0xFF))))

(defn coerce
  "`v` as the plain data a column of `type` holds.

  Returns nil when the value cannot be shaped that way, and the column is then
  null in that row."
  [type v]
  (cond
    (nil? v)
    nil

    (keyword? type)
    (case type
      :string (if (keyword? v) (name v) (str v))
      :uuid   (str v)
      :json   (json/encode v)
      :uint32 (packed-color v)
      v)

    :else
    (let [[kind a b] type]
      (case kind
        :list
        (cond
          ;; A set has no order, so its column would otherwise vary between
          ;; exports of the same file. A sequential value keeps its order: for
          ;; `shapes` and `points`, the order *is* the content.
          (set? v)
          (vec (sort-by str (map #(coerce a %) v)))

          (sequential? v)
          (mapv #(coerce a %) v)

          (and (map? v) (= a :double))
          (fixed-vector v))

        :map
        (when (map? v)
          (into {} (map (fn [[k v]] [(coerce a k) (coerce b v)])) v))

        :struct
        (when (map? v)
          (into {}
                (map (fn [[field type]] [field (coerce type (get-struct-field v field))]))
                a))))))
