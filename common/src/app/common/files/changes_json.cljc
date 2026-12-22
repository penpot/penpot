;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.changes-json
  "The JSON projection of Change vectors. This codec does not grant permission
  to submit a Change, or prove that it can be applied to a given base."
  (:require
   [app.common.data :as d]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.json :as json]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.file.change :as changes]
   [app.common.types.fills :as fills]
   [app.common.types.objects-map :as omap]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [clojure.datafy :refer [datafy]]))

(def ^:private max-value-depth 128)

(defn- invalid
  [reason]
  (throw (ex-info "Invalid Change JSON"
                  {:type :validation :code :params-validation :reason reason})))

(def ^:private json-transformer (sm/json-transformer))
(def ^:private encode-id (sm/encoder ::sm/uuid json-transformer))
(def ^:private decode-id (sm/decoder ::sm/uuid json-transformer))
(def ^:private encode-rect (sm/encoder grc/schema:rect json-transformer))
(def ^:private decode-rect (sm/decoder grc/schema:rect json-transformer))
(def ^:private encode-point (sm/encoder ::gpt/point json-transformer))
(def ^:private decode-point (sm/decoder ::gpt/point json-transformer))
(def ^:private encode-matrix (sm/encoder ::gmt/matrix json-transformer))
(def ^:private decode-matrix (sm/decoder ::gmt/matrix json-transformer))

(defn- parse-id
  [value]
  (let [id (when (string? value) (decode-id value))]
    (if (uuid? id) id (invalid :uuid))))

(defn- plain-object-key?
  [key]
  (and (keyword? key)
       (nil? (namespace key))
       (not (#{:value-kind :constructor :prototype} key))
       (re-matches #"[a-z][a-z0-9-]*" (name key))
       (= key (-> key json/write-camel-key json/read-kebab-key))))

(defn- json-number?
  [value]
  (and (mth/finite? value)
       (<= -9007199254740991 value 9007199254740991)
       #?(:clj (or (int? value) (float? value)) :cljs true)))

(defn- scalar?
  [value]
  (or (nil? value) (string? value) (boolean? value) (json-number? value)))

(defn- entry-key?
  [value]
  (or (scalar? value) (keyword? value) (uuid? value)))

(defn- value-kind
  [kind data]
  {:value-kind kind :data data})

(declare encode-value decode-value)

(defn- encode-instant
  [value]
  #?(:clj (str value)
     :cljs (if (mth/finite? (inst-ms value))
             (.toISOString ^js value)
             (invalid :instant))))

(defn- decode-instant
  [value]
  (if (and (string? value)
           (re-matches #"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z" value))
    (let [instant (ct/inst value)]
      (if (mth/finite? (inst-ms instant)) instant (invalid :instant)))
    (invalid :instant)))

(defn- encode-entries
  [value depth]
  (mapv (fn [[k v]]
          (when-not (entry-key? k) (invalid :map-key))
          [(encode-value k depth) (encode-value v depth)])
        value))

(defn- encode-map
  [value depth]
  (if (every? plain-object-key? (keys value))
    (reduce-kv (fn [acc k v]
                 (assoc acc k (encode-value v depth)))
               {} value)
    (value-kind "map" (encode-entries value depth))))

(defn- encode-value
  [value depth]
  (when (> depth max-value-depth)
    (invalid :value-depth))
  (let [depth (inc depth)]
    (cond
      (scalar? value) value
      (uuid? value) (value-kind "uuid" (encode-id value))
      (keyword? value) (value-kind "keyword" [(namespace value) (name value)])
      (ct/inst? value) (value-kind "instant" (encode-instant value))
      (cts/shape? value) (value-kind "shape" (encode-value (into {} value) depth))
      (grc/rect? value) (value-kind "rect" (encode-value (encode-rect value) depth))
      (gpt/point? value) (value-kind "point" (encode-value (encode-point value) depth))
      (gmt/matrix? value) (value-kind "matrix" (encode-value (encode-matrix value) depth))
      (path/content? value) (value-kind "path" (encode-value (vec value) depth))
      (fills/fills? value) (value-kind "fills" (encode-value (vec value) depth))
      (ctob/tokens-lib? value) (value-kind "tokens-lib" (encode-value (datafy value) depth))
      (ctos/tokens-status? value) (value-kind "tokens-status" (encode-value (datafy value) depth))
      (ctob/token? value) (value-kind "token" (encode-value (datafy value) depth))
      (ctob/token-set? value) (value-kind "token-set" (encode-value (datafy value) depth))
      (ctob/token-theme? value) (value-kind "token-theme" (encode-value (datafy value) depth))
      (omap/objects-map? value) (value-kind "objects-map" (encode-entries value depth))
      (record? value) (invalid :value)
      (d/ordered-map? value) (value-kind "ordered-map" (encode-entries value depth))
      (d/ordered-set? value) (value-kind "ordered-set" (mapv #(encode-value % depth) value))
      (map? value) (encode-map value depth)
      (vector? value) (mapv #(encode-value % depth) value)
      (set? value) (value-kind "set" (mapv #(encode-value % depth) value))
      (sequential? value) (value-kind "list" (mapv #(encode-value % depth) value))
      :else (invalid :value))))

(defn- decode-entries
  ([data depth]
   (decode-entries {} data depth))
  ([initial data depth]
   (when-not (vector? data) (invalid :map-entries))
   (reduce (fn [acc entry]
             (when-not (and (vector? entry) (= 2 (count entry)))
               (invalid :map-entry))
             (let [wire-key (nth entry 0)
                   k        (cond
                              (scalar? wire-key) wire-key
                              (and (map? wire-key) (#{"uuid" "keyword"} (:value-kind wire-key)))
                              (decode-value wire-key depth)
                              :else (invalid :map-key))]
               (when (contains? acc k) (invalid :duplicate-map-key))
               (assoc acc k (decode-value (nth entry 1) depth))))
           initial data)))

(defn- decode-set
  [initial data depth]
  (when-not (vector? data) (invalid :set))
  (let [result (into initial (map #(decode-value % depth)) data)]
    (if (= (count data) (count result)) result (invalid :duplicate-set-value))))

(defn- decode-keyword
  [data]
  (if (and (vector? data) (= 2 (count data))
           (or (nil? (nth data 0)) (string? (nth data 0)))
           (string? (nth data 1)))
    (keyword (nth data 0) (nth data 1))
    (invalid :keyword)))

(defn- decode-record-fields
  [data depth]
  (let [fields (decode-value data depth)]
    (if (and (map? fields)
             (not (or (record? fields) (cts/shape? fields))))
      fields
      (invalid :record-fields))))

(defn- decode-geometry
  [decoder keys data depth]
  (let [fields (decode-record-fields data depth)]
    (if (every? #(json-number? (get fields %)) keys)
      (decoder fields)
      (invalid :geometry))))

(def ^:private valid-path-segments? (sm/lazy-validator path/schema:segments))
(def ^:private valid-fill? (sm/lazy-validator fills/schema:fill))
(def ^:private valid-token? (sm/lazy-validator ctob/schema:token))
(def ^:private valid-token-set-fields? (sm/lazy-validator ctob/schema:token-set))
(def ^:private valid-token-theme? (sm/lazy-validator ctob/schema:token-theme))
(def ^:private valid-tokens-status? (sm/lazy-validator (sm/required-keys ctos/schema:tokens-status-attrs)))

(defn- decode-token-record
  [constructor valid? data depth]
  (let [record (constructor (decode-record-fields data depth))]
    (if (valid? record) record (invalid :token-record))))

(defn- decode-token-set
  [data depth]
  (let [fields (decode-record-fields data depth)]
    (if (valid-token-set-fields? fields)
      (ctob/map->token-set fields)
      (invalid :token-set))))

(defn- decode-tokens-status
  [data depth]
  (let [fields (decode-record-fields data depth)]
    (if (valid-tokens-status? fields)
      (ctos/map->TokensStatus fields)
      (invalid :tokens-status))))

(defn- decode-path
  [data depth]
  (let [segments (decode-value data depth)]
    (if (valid-path-segments? segments)
      (path/from-plain segments)
      (invalid :path))))

(defn- decode-fills
  [data depth]
  (let [values (decode-value data depth)]
    (if (and (vector? values)
             (<= (count values) fills/MAX-FILLS)
             (every? (fn [fill]
                       (and (valid-fill? fill)
                            (<= (count (get-in fill [:fill-color-gradient :stops])) fills/MAX-GRADIENT-STOPS)))
                     values))
      (fills/from-plain values)
      (invalid :fills))))

(defn- decode-objects-map
  [data depth]
  (let [objects (decode-entries data depth)]
    (if (every? (fn [[id object]]
                  (and (or (nil? id) (uuid? id))
                       (or (nil? object) (map? object))))
                objects)
      (into (omap/create) objects)
      (invalid :objects-map))))

(defn- decode-kind
  [{:keys [value-kind data] :as value} depth]
  (when-not (and (= 2 (count value)) (contains? value :data))
    (invalid :value-kind))
  (case value-kind
    "uuid" (parse-id data)
    "keyword" (decode-keyword data)
    "instant" (decode-instant data)
    "map" (decode-entries data depth)
    "ordered-map" (decode-entries (d/ordered-map) data depth)
    "objects-map" (decode-objects-map data depth)
    "shape" (let [fields (decode-record-fields data depth)]
              (when-not (and (contains? fields :id)
                             (or (nil? (:id fields)) (uuid? (:id fields)))
                             (contains? fields :type)
                             (or (nil? (:type fields)) (keyword? (:type fields))))
                (invalid :shape))
              (cts/create-shape fields))
    "rect" (decode-geometry decode-rect [:x :y :width :height :x1 :y1 :x2 :y2] data depth)
    "point" (decode-geometry decode-point [:x :y] data depth)
    "matrix" (decode-geometry decode-matrix [:a :b :c :d :e :f] data depth)
    "path" (decode-path data depth)
    "fills" (decode-fills data depth)
    "tokens-lib" (decode-token-record ctob/map->tokens-lib ctob/valid-tokens-lib? data depth)
    "tokens-status" (decode-tokens-status data depth)
    "token" (decode-token-record ctob/map->Token valid-token? data depth)
    "token-set" (decode-token-set data depth)
    "token-theme" (decode-token-record ctob/map->TokenTheme valid-token-theme? data depth)
    "set" (decode-set #{} data depth)
    "ordered-set" (decode-set (d/ordered-set) data depth)
    "list" (if (vector? data) (into () (map #(decode-value % depth)) (rseq data)) (invalid :list))
    (invalid :value-kind)))

(defn- decode-value
  [value depth]
  (when (> depth max-value-depth)
    (invalid :value-depth))
  (let [depth (inc depth)]
    (cond
      (scalar? value) value
      (vector? value) (mapv #(decode-value % depth) value)
      (map? value) (if (contains? value :value-kind)
                     (decode-kind value depth)
                     (reduce-kv (fn [acc k v]
                                  (when-not (plain-object-key? k) (invalid :object-key))
                                  (assoc acc k (decode-value v depth)))
                                {} value))
      :else (invalid :value))))

(def ^:private change-types
  (into {} (map (fn [[type]] [(name type) type])) (drop 2 changes/schema:change)))

(def ^:private operation-types
  (into {} (map (fn [[type]] [(name type) type])) (drop 2 changes/schema:operation)))

(def ^:private decode-legacy
  (sm/lazy-decoder changes/schema:editor-change sm/json-transformer))

(def ^:private id-fields
  #{:id :page-id :component-id :frame-id :parent-id :object-id :comment-thread-id
    :main-instance-id :main-instance-page :variant-id :set-id :token-id :file-id :library-id})

(def ^:private enum-fields
  #{:op :section :objects-state :attr :grid-type :object-type :fix :namespace :empty})

(def ^:private shape-id-attrs
  #{:id :page-id :component-id :component-file :frame-id :parent-id :shape-ref :variant-id})

(def ^:private literal-fields #{:value-format :literal-fields})

(defn- get-type
  [types item]
  (or (and (map? item) (get types (:type item)))
      (invalid :type)))

(defn- enum-name
  [value]
  (if (keyword? value) (subs (str value) 1) (invalid :enum)))

(defn- parse-enum
  [value]
  (if (string? value) (keyword value) (invalid :enum)))

(defn- transform-vector
  [f value]
  (if (vector? value) (mapv f value) (invalid :vector)))

(defn- uuid-string?
  [value]
  (and (string? value) (uuid? (decode-id value))))

(defn- encode-shape-attr
  [attr value]
  (if (shape-id-attrs attr)
    (cond
      (uuid? value) (encode-id value)
      (uuid-string? value) (value-kind "literal-string" value)
      :else (encode-value value 0))
    (encode-value value 0)))

(defn- decode-shape-attr
  [attr value]
  (if (shape-id-attrs attr)
    (cond
      (uuid-string? value) (parse-id value)
      (and (map? value) (= "literal-string" (:value-kind value)))
      (if (and (= 2 (count value)) (string? (:data value))) (:data value) (invalid :value))
      :else (decode-value value 0))
    (decode-value value 0)))

(defn- shape-attrs-object?
  [value]
  (and (map? value)
       (not (or (record? value) (cts/shape? value) (d/ordered-map? value) (omap/objects-map? value)))
       (every? plain-object-key? (keys value))))

(defn- encode-shape-attrs
  [value]
  (if (shape-attrs-object? value)
    (reduce-kv #(assoc %1 %2 (encode-shape-attr %2 %3)) {} value)
    (encode-value value 0)))

(defn- decode-shape-attrs
  [value]
  (if (shape-attrs-object? value)
    (reduce-kv #(assoc %1 %2 (decode-shape-attr %2 %3)) {} value)
    (decode-value value 0)))

(declare encode-fields decode-fields)

(defn- encode-field
  [{:keys [type attr]} key value]
  (cond
    (= :type key) (name value)
    (and (= :mod-obj type) (= :operations key)) (transform-vector encode-fields value)
    (and (= :set type) (= :val key)) (encode-shape-attr attr value)
    (and (= :assign type) (= :value key)) (encode-shape-attrs value)
    (or (and (= :reg-objects type) (= :shapes key))
        (and (= :validate-shapes type) (= :shape-ids key)))
    (transform-vector encode-id value)

    (id-fields key) (some-> value encode-id)
    (enum-fields key) (enum-name value)
    (= :remove key) (transform-vector enum-name value)
    :else (encode-value value 0)))

(defn- decode-field
  [type {:keys [attr]} key value]
  (cond
    (= :type key) type
    (and (= :mod-obj type) (= :operations key)) (transform-vector #(decode-fields operation-types %) value)
    (and (= :set type) (= :val key)) (decode-shape-attr (parse-enum attr) value)
    (and (= :assign type) (= :value key)) (decode-shape-attrs value)
    (or (and (= :reg-objects type) (= :shapes key))
        (and (= :validate-shapes type) (= :shape-ids key)))
    (transform-vector parse-id value)

    (id-fields key) (some-> value parse-id)
    (enum-fields key) (parse-enum value)
    (= :remove key) (transform-vector parse-enum value)
    :else (decode-value value 0)))

(defn- encode-fields
  [item]
  (reduce-kv (fn [acc k v]
               (if (and (plain-object-key? k) (not (literal-fields k)))
                 (assoc acc k (encode-field item k v))
                 (do
                   (when-not (entry-key? k) (invalid :map-key))
                   (update acc :literal-fields (fnil conj []) [(encode-value k 0) (encode-value v 0)]))))
             {} item))

(defn- decode-fields
  [types item]
  (let [type   (get-type types item)
        fields (reduce-kv (fn [acc k v]
                            (when-not (plain-object-key? k) (invalid :object-key))
                            (assoc acc k (decode-field type item k v)))
                          {} (dissoc item :literal-fields))]
    (if (contains? item :literal-fields)
      (reduce-kv (fn [acc k v]
                   (when (contains? acc k) (invalid :duplicate-map-key))
                   (assoc acc k v))
                 fields (decode-entries (:literal-fields item) 0))
      fields)))

(defn- decode-legacy-token-keys
  [{:keys [type] :as operation}]
  ;; The stock :map-of decoder turns keys of ::sm/one-of back into strings.
  (cond-> operation
    (and (= :patch-applied-tokens type) (map? (:set operation)))
    (update :set update-keys #(if (string? %) (keyword %) %))))

(defn- check-legacy-json
  [value depth]
  ;; No typed values or tagged data are inferred from a legacy open field.
  (when (> depth max-value-depth) (invalid :value-depth))
  (cond
    (scalar? value) nil
    (vector? value) (run! #(check-legacy-json % (inc depth)) value)
    (map? value) (run! (fn [[k v]]
                         (when-not (or (keyword? k) (string? k)) (invalid :object-key))
                         (check-legacy-json v (inc depth)))
                       value)
    :else (invalid :value)))

(defn- decode-legacy-change
  [type item]
  (check-legacy-json item 0)
  (when (= :mod-obj type)
    (transform-vector #(get-type operation-types %) (:operations item)))
  (let [decoded (decode-legacy item)]
    (cond-> decoded
      (= :mod-obj type)
      (update :operations #(mapv decode-legacy-token-keys %)))))

(defn- encode-change
  [change]
  (when-not (and (map? change) (changes/valid-change? change))
    (invalid :change))
  (cond-> (encode-fields change)
    (not (changes/resolved-change? change))
    (assoc :value-format "change-data")))

(defn- decode-change
  [item]
  (let [type    (get-type change-types item)
        change  (try
                  (cond
                    (changes/resolved-change? {:type type})
                    (decode-fields change-types item)

                    (= "change-data" (:value-format item))
                    (decode-fields change-types (dissoc item :value-format))

                    (contains? item :value-format)
                    (invalid :value-format)

                    :else
                    (decode-legacy-change type item))
                  (catch #?(:clj Exception :cljs :default) cause
                    (if (= :params-validation (:code (ex-data cause)))
                      (throw cause)
                      (invalid :value)))
                  #?(:clj (catch AssertionError _ (invalid :value))))]
    (if (changes/valid-change? change) change (invalid :change))))

(defn encode-changes
  "Encode a vector of native Changes into JSON-shaped data, not JSON text.
  Use app.common.json/write-camel-key when serializing the result."
  [changes]
  (when-not (vector? changes) (invalid :changes))
  (mapv encode-change changes))

(defn decode-changes
  "Decode a Change vector parsed with app.common.json/read-kebab-key.
  An editor Change without valueFormat uses the existing schema decoder; a
  valueFormat of \"change-data\" selects the lossless form for its open fields.
  Rejects an invalid wire value with :validation / :params-validation."
  [changes]
  (when-not (vector? changes) (invalid :changes))
  (mapv decode-change changes))
