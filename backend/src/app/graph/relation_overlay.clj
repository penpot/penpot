;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.graph.relation-overlay
  "Datascript index over a Penpot document: identity, type, and topology.

  The overlay is an index over what Penpot's helpers read, never a
  reimplementation of them. `app.common.types.component/instance-head?`,
  `app.common.types.container/get-parent-heads`,
  `app.common.types.file/find-ref-shape` and their relatives stay the
  correctness oracle; the overlay's job is to make the questions those
  helpers answer by scanning cheap to reach at scale.

  Entity identity is the (container, shape) pair, never the shape id
  alone. Shape ids are stable but repeat across containers: `uuid/zero`
  keys the root frame of every page, duplicated pages share non-root ids,
  and a deleted component keeps its own copy of the main-instance subtree
  under the same ids (`app.common.types.file/load-component-objects`).
  The builder therefore mints one entity per (container, shape) pair, and
  parent links are datascript entity references, so topology is interned
  by construction.

  Three choices shape the index:

  - **Subtle helpers run in the builder, never in a query.**
    `ctf/find-ref-shape` is called once per copy shape at build time and
    its answer becomes the plain `:shape/refers-to` reference; a query
    never touches the helper. Unresolvable references (libraries not
    loaded) simply produce no edge.
  - **Containment carries a second form**: one global Euler-tour
    numbering, one DFS per container drawing from a single global
    counter, so `inside subtree X` is two interval comparisons. The
    counter is global because per-container counters overlap numerically
    and silently match other pages.
  - **Token applications fold the property into the attribute name**:
    `{:token/fill \"layerTwo.background\"}` on the shape itself, over the
    closed vocabulary of `app.common.types.token/all-keys`. The
    `uses-token` rule in `app.graph.relation-overlay.queries` hides the encoding,
    so the choice stays reversible.

  The namespace is deliberately JVM-free (no imports, no interop), so the
  same code can run in the browser."
  (:require
   [app.common.files.tokens :as cfo]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.text :as txt]
   [app.common.types.token :as cto]
   [app.common.types.tokens-lib :as ctob]
   [datascript.core :as d]))

(def schema-version
  "penpot-relation-overlay-4")

(def token-attr
  "The overlay attribute carrying one applied-token property:
  `:fill` -> `:token/fill`."
  (into {} (map (fn [k] [k (keyword "token" (name k))])) cto/all-keys))

(def token-attrs
  "The closed folded-token vocabulary, one attribute per applied-token
  property of `app.common.types.token/all-keys`."
  (into #{} (vals token-attr)))

(defn token-attr->prop
  "`:token/fill` -> `:fill`."
  [attr]
  (keyword (name attr)))

(def schema
  "Only identity, type, topology, and the attributes a standing query has
  asked for. Heavy attributes (geometry, style payloads) stay in the
  document, which the holder of the overlay already has.

  Color references are stored per source (`asset-sources`) rather than as
  one union, because the sync path receives `:set` ops one
  attribute at a time and must be able to rebuild each contribution
  independently. The `uses-color` rule in `app.graph.relation-overlay.queries`
  reunites them. Each source also keeps the raw id it resolved from, as a
  value rather than a ref: the id joins nothing until
  `build-asset-maps` finds the asset, and an asset the library does not
  hold yet leaves the id stored and the reference absent, which is the
  state `app.graph.relation-overlay.sync/apply-add-asset` repairs. Folded token
  attributes (`:token/fill`, ...) are plain string values and need no
  declaration."
  {;; document
   :document/id        {:db/unique :db.unique/identity}
   ;; containers: pages, and components that carry their own :objects
   :container/id       {:db/unique :db.unique/identity}
   :container/document {:db/valueType :db.type/ref}
   ;; shapes: identity is the (container, shape) pair
   :shape/id           {:db/index true}
   ;; a plain value attribute datascript needs no declaration for, declared
   ;; so that the test suite's attribute-vocabulary comparison has one set
   ;; to compare the writers against (every other attribute a shape carries
   ;; is declared here or is part of the folded token vocabulary)
   :shape/type         {}
   :shape/container    {:db/valueType :db.type/ref}
   :shape/parent       {:db/valueType :db.type/ref}
   :shape/name         {:db/index true}
   :shape/component-id   {:db/index true}
   :shape/component-file {:db/index true}
   :shape/shape-ref    {:db/index true}
   ;; the builder-resolved reference edge: ctf/find-ref-shape's answer
   :shape/refers-to    {:db/valueType :db.type/ref}
   ;; the sibling ordinal: each shape's position in its parent's `:shapes`
   ;; vector, which is the document's own child order. An authored
   ;; attribute a consumer reads, unlike the intervals below, which are
   ;; derived from the walk and answer containment
   :shape/order        {:db/index true}
   ;; global Euler-tour containment intervals
   :shape/enter        {:db/index true}
   :shape/exit         {:db/index true}
   ;; asset links: the library assets a shape uses
   :shape/fill-color   {:db/valueType :db.type/ref
                        :db/cardinality :db.cardinality/many}
   :shape/stroke-color {:db/valueType :db.type/ref
                        :db/cardinality :db.cardinality/many}
   :shape/text-color   {:db/valueType :db.type/ref
                        :db/cardinality :db.cardinality/many}
   :shape/shadow-color {:db/valueType :db.type/ref
                        :db/cardinality :db.cardinality/many}
   :shape/grid-color   {:db/valueType :db.type/ref
                        :db/cardinality :db.cardinality/many}
   :shape/uses-typography {:db/valueType :db.type/ref
                           :db/cardinality :db.cardinality/many}
   ;; the raw ids those six resolved from, one attribute per source,
   ;; indexed because `app.graph.relation-overlay.sync/apply-add-asset` reads the
   ;; shapes waiting on an id
   :shape/fill-color-ref-id   {:db/index true
                               :db/cardinality :db.cardinality/many}
   :shape/stroke-color-ref-id {:db/index true
                               :db/cardinality :db.cardinality/many}
   :shape/text-color-ref-id   {:db/index true
                               :db/cardinality :db.cardinality/many}
   :shape/shadow-color-ref-id {:db/index true
                               :db/cardinality :db.cardinality/many}
   :shape/grid-color-ref-id   {:db/index true
                               :db/cardinality :db.cardinality/many}
   :shape/typography-ref-id   {:db/index true
                               :db/cardinality :db.cardinality/many}
   ;; components (the record, distinct from any container it may carry)
   :component/id       {:db/unique :db.unique/identity}
   :component/document {:db/valueType :db.type/ref}
   ;; library assets
   :color/id           {:db/unique :db.unique/identity}
   :color/document     {:db/valueType :db.type/ref}
   :typography/id      {:db/unique :db.unique/identity}
   :typography/document {:db/valueType :db.type/ref}
   :token-set/id       {:db/unique :db.unique/identity}
   :token-set/document {:db/valueType :db.type/ref}
   :token/id           {:db/unique :db.unique/identity}
   :token/name         {:db/index true}
   :token/set          {:db/valueType :db.type/ref}})

(def shape-type->table
  "The label of a shape type in the console: the name of its node table in
  the export (`app.graph.schema.nodes/table-for-type`)."
  {:frame   "Frame"
   :group   "Group"
   :bool    "Boolean"
   :svg-raw "SVGRaw"
   :rect    "Rectangle"
   :circle  "Circle"
   :path    "Path"
   :text    "Text"
   :image   "Image"})

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; tempids
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def doc-tempid "doc")

(defn container-tempid
  [container-id]
  (str "c/" container-id))

(defn shape-tempid
  [container-id shape-id]
  (str "s/" container-id "/" shape-id))

(defn color-tempid [id] (str "col/" id))
(defn typography-tempid [id] (str "typ/" id))
(defn token-set-tempid [id] (str "ts/" id))
(defn token-tempid [id] (str "tk/" id))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; reference extraction
;;
;; The color sources are the ones `app.common.types.shape/get-all-colors`
;; walks, and typography refs come from text content nodes as in
;; `app.common.types.typography`. The one difference is a grid color: see
;; `grid-color-ref-ids`.
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn fill-color-ref-ids
  "Library color ids referenced by a `:fills` vector."
  [fills]
  (into #{} (keep :fill-color-ref-id) fills))

(defn stroke-color-ref-ids
  "Library color ids referenced by a `:strokes` vector."
  [strokes]
  (into #{} (keep :stroke-color-ref-id) strokes))

(defn content-color-ref-ids
  "Library color ids referenced by the fills and strokes of text `content`
  nodes."
  [content]
  (into #{}
        (mapcat (fn [{:keys [fills strokes]}]
                  (concat (fill-color-ref-ids fills)
                          (stroke-color-ref-ids strokes))))
        (some-> content txt/node-seq)))

(defn shadow-color-ref-ids
  "Library color ids referenced by a `:shadow` vector."
  [shadows]
  (into #{} (keep (comp :ref-id :color)) shadows))

(defn grid-color-ref-ids
  "Library color ids referenced by a board's `:grids` vector.

  The editor writes the id as `:ref-id`. Older files hold it as `:id`,
  which no migration renames and which is the only key
  `app.common.types.color/grid->color` reads."
  [grids]
  (into #{}
        (keep (fn [grid]
                (let [color (-> grid :params :color)]
                  (or (:ref-id color) (:id color)))))
        grids))

(defn content-typography-ref-ids
  "Typography ids referenced by text `content` nodes."
  [content]
  (into #{} (keep :typography-ref-id) (some-> content txt/node-seq)))

(def asset-sources
  "Every shape attribute that can name a library asset. The builder, the
  sync path, the `uses-color` rule and the graph view all read this table.

  `:ref-ids` extracts the asset ids from the value of the shape attribute
  `:attr`. `:raw-attr` stores those ids, and `:ref-attr` stores references
  to the assets that the library `:asset` of the file holds."
  [{:attr     :fills
    :asset    :colors
    :raw-attr :shape/fill-color-ref-id
    :ref-attr :shape/fill-color
    :ref-ids  fill-color-ref-ids}
   {:attr     :strokes
    :asset    :colors
    :raw-attr :shape/stroke-color-ref-id
    :ref-attr :shape/stroke-color
    :ref-ids  stroke-color-ref-ids}
   {:attr     :content
    :asset    :colors
    :raw-attr :shape/text-color-ref-id
    :ref-attr :shape/text-color
    :ref-ids  content-color-ref-ids}
   {:attr     :shadow
    :asset    :colors
    :raw-attr :shape/shadow-color-ref-id
    :ref-attr :shape/shadow-color
    :ref-ids  shadow-color-ref-ids}
   {:attr     :grids
    :asset    :colors
    :raw-attr :shape/grid-color-ref-id
    :ref-attr :shape/grid-color
    :ref-ids  grid-color-ref-ids}
   {:attr     :content
    :asset    :typographies
    :raw-attr :shape/typography-ref-id
    :ref-attr :shape/uses-typography
    :ref-ids  content-typography-ref-ids}])

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Euler-tour numbering
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- resolvable-parent?
  [objects shape]
  (let [parent-id (:parent-id shape)]
    (and (some? parent-id)
         (not= parent-id (:id shape))
         (contains? objects parent-id))))

(defn euler-numbering
  "Euler-tour intervals for one container's `:objects`, drawn from the
  global `counter`: a DFS from the container roots in stored child order,
  then a degenerate interval for any shape the tree cannot reach, so the
  whole map stays indexed. Returns [{shape-id [enter exit]} counter'].

  The counter is global across containers on purpose: per-container
  counters produce numerically overlapping ranges, and an interval query
  would silently match shapes of other pages."
  [objects counter]
  (let [roots (into []
                    (comp (filter #(not (resolvable-parent? objects %)))
                          (map :id))
                    (vals objects))]
    (loop [events  (into [] (map (fn [id] [:enter id])) roots)
           counter (long counter)
           acc     (transient {})]
      (if-let [[kind id] (peek events)]
        (let [events (pop events)]
          (case kind
            :enter
            (let [children (into []
                                 (filter #(contains? objects %))
                                 (get-in objects [id :shapes]))]
              (recur (-> events
                         (conj [:exit id])
                         (into (map (fn [c] [:enter c])) (rseq children)))
                     (inc counter)
                     (assoc! acc id [counter nil])))

            :exit
            (recur events
                   (inc counter)
                   (assoc! acc id (assoc (get acc id) 1 counter)))))
        (let [walked (persistent! acc)
              ;; degenerate intervals for orphans the tree cannot reach
              [walked counter]
              (reduce (fn [[m c] id]
                        (if (contains? m id)
                          [m c]
                          [(assoc m id [c (inc c)]) (+ c 2)]))
                      [walked counter]
                      (keys objects))]
          [walked counter])))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; sibling order
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn sibling-order
  "The ordinal of each shape among its siblings, for one container's
  `:objects`: the index the shape holds in its parent's `:shapes` vector.
  That vector is the document's own child order, and the ordinal is the
  index's copy of it, so a consumer holding an overlay and no document can
  still say that a shape is its parent's third child rather than its
  fourth.

  A shape no vector names has no ordinal, which is the container's root
  frame: nothing lists the root frame among children. Returns
  {shape-id index}."
  [objects]
  (into {}
        (mapcat (fn [[_ shape]]
                  (map-indexed (fn [i id] [id i]) (:shapes shape))))
        objects))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; entity construction
;;
;; `build-ctx` carries the resolution state of one build: `:colors` and
;; `:typographies` map locally defined asset ids to entity references
;; (string tempids at build time, resolved eids on the sync path);
;; `:resolve-ref` answers a shape's `:shape-ref` with the reference of
;; the shape `ctf/find-ref-shape` names, or nil; `:numbering` maps a
;; shape id to its Euler interval within the current container, and
;; `:order` maps it to its position in its parent's `:shapes` vector.
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn shape-asset-attrs
  "The asset-edge attributes of one shape: for each source, the raw ids the
  document names and the reference the ctx resolved from them.

  The raw id is written whether or not the ctx resolves it. A shape that
  names an asset the library does not hold keeps the id and carries no
  reference, which is what `app.graph.relation-overlay.sync/apply-add-asset` reads
  when the asset finally arrives; a reference is written only for an id
  the ctx resolves."
  [shape ctx]
  (let [text? (= :text (:type shape))]
    (reduce (fn [acc {:keys [attr asset raw-attr ref-attr ref-ids]}]
              ;; the `:content` of a path is its geometry
              (let [ids  (when (or text? (not= :content attr))
                           (ref-ids (get shape attr)))
                    refs (into [] (keep (get ctx asset)) ids)]
                (cond-> acc
                  (seq ids)  (assoc raw-attr ids)
                  (seq refs) (assoc ref-attr refs))))
            {}
            asset-sources)))

(defn shape-token-attrs
  "The folded applied-token attributes of one shape: one datom per applied
  property, value the applied token name, attribute from the closed
  vocabulary. Unresolvable names are stored too; the `uses-token` rule
  joins on `:token/name`, so they surface only when the token exists."
  [applied-tokens]
  (reduce-kv (fn [acc k v]
               (if-let [attr (token-attr k)]
                 (assoc acc attr v)
                 acc))
             {}
             (or applied-tokens {})))

(defn shape-attrs
  "The plain indexed attributes of one shape (no identity, no topology)."
  [shape]
  (cond-> (merge {:shape/type (:type shape)}
                 (shape-token-attrs (:applied-tokens shape)))
    (some? (:name shape))           (assoc :shape/name (:name shape))
    (some? (:component-id shape))   (assoc :shape/component-id (:component-id shape))
    (some? (:component-file shape)) (assoc :shape/component-file (:component-file shape))
    (some? (:shape-ref shape))      (assoc :shape/shape-ref (:shape-ref shape))))

(defn shape-entity
  "Entity map for one shape of one container.

  `container-ref` is the container entity reference: the container tempid
  at build time, the resolved eid on the sync path. The parent reference
  falls back to it when the parent is absent from `objects` or
  self-referential, which covers the page root frame (its `:parent-id` is
  itself) and the root copy of a component container (its parent lives on
  a page)."
  [container-ref container-id objects shape {:keys [resolve-ref numbering order] :as ctx}]
  (let [[enter exit] (get numbering (:id shape))
        position     (get order (:id shape))
        ref          (when resolve-ref (resolve-ref shape))]
    (merge (cond-> {:db/id           (shape-tempid container-id (:id shape))
                    :shape/id        (:id shape)
                    :shape/container container-ref
                    :shape/parent    (if (resolvable-parent? objects shape)
                                       (shape-tempid container-id (:parent-id shape))
                                       container-ref)}
             (some? enter)    (assoc :shape/enter enter :shape/exit exit)
             (some? position) (assoc :shape/order position)
             (some? ref)      (assoc :shape/refers-to ref))
           (shape-attrs shape)
           (shape-asset-attrs shape ctx))))

(defn container-entities
  "Entities for every shape of one container's `:objects` map.

  The whole map is indexed, not the tree walk from the root: a shape the
  tree cannot reach is a document defect the index should expose to
  queries rather than hide (the export walks the tree and drops such
  shapes with a warning; this is a recorded divergence)."
  [container-ref container-id objects ctx]
  (into []
        (map (fn [shape]
               (shape-entity container-ref container-id objects shape ctx)))
        (vals objects)))

(defn component-entity
  [component]
  (cond-> {:db/id              (container-tempid (:id component))
           :component/id       (:id component)
           :component/document doc-tempid}
    (some? (:name component))
    (assoc :component/name (:name component))
    (:deleted component)
    (assoc :component/deleted true)
    (some? (:main-instance-id component))
    (assoc :component/main-instance-id (:main-instance-id component))
    (some? (:main-instance-page component))
    (assoc :component/main-instance-page (:main-instance-page component))))

(defn- component-tx
  "The component record entity, plus a container over its own `:objects`
  when it carries one (deleted components keep the main-instance subtree,
  `app.common.types.file/load-component-objects`)."
  [component ctx]
  (let [objects (:objects component)]
    (cond-> [(component-entity component)]
      (seq objects)
      (-> (conj {:db/id              (container-tempid (:id component))
                 :container/id       (:id component)
                 :container/kind     :component
                 :container/document doc-tempid})
          (into (container-entities (container-tempid (:id component))
                                    (:id component) objects ctx))))))

(defn- page-tx
  [page ctx]
  (into [(cond-> {:db/id              (container-tempid (:id page))
                  :container/id       (:id page)
                  :container/kind     :page
                  :container/document doc-tempid}
           (some? (:name page)) (assoc :container/name (:name page)))]
        (container-entities (container-tempid (:id page))
                            (:id page) (:objects page) ctx)))

(defn- tokens-tx
  "Token set and token entities from the file's tokens lib.

  Only identity, type and set membership: values, resolution and themes
  stay in the lib, which `app.common.types.tokens-lib` already answers."
  [tokens-lib]
  (into []
        (mapcat (fn [set*]
                  (let [set-id   (ctob/get-id set*)
                        set-name (ctob/get-name set*)]
                    (cons {:db/id              (token-set-tempid set-id)
                           :token-set/id       set-id
                           :token-set/name     set-name
                           :token-set/document doc-tempid}
                          (for [token (vals (ctob/get-tokens- set*))]
                            {:db/id      (token-tempid (:id token))
                             :token/id   (:id token)
                             :token/name (:name token)
                             :token/type (:type token)
                             :token/set  (token-set-tempid set-id)})))))
        (some-> tokens-lib ctob/get-sets)))

(defn- ref-resolver
  "The build-time `:resolve-ref`: `ctf/find-ref-shape` once per copy
  shape, against one ctn container, its answer minted as the target's
  build tempid. The subtle helper runs here, in the builder, never in a
  query; its fostered-children and swap fallbacks stay its own."
  [data file-id ctn-container]
  (let [file {:id file-id :data data}]
    (fn [shape]
      (when (:shape-ref shape)
        (when-let [ref (ctf/find-ref-shape file ctn-container {} shape
                                           :include-deleted? true
                                           :with-context? true)]
          (when-let [target-container-id (:id (:container (meta ref)))]
            (shape-tempid target-container-id (:id ref))))))))

(defn- build-asset-maps
  [data]
  {:colors       (into {} (map (fn [[id _]] [id (color-tempid id)]))
                       (:colors data))
   :typographies (into {} (map (fn [[id _]] [id (typography-tempid id)]))
                       (:typographies data))})

(defn build-tx
  "The full transaction that projects file `data` into an empty overlay.

  `file` supplies `:id` and `:name` when `data` does not carry them. The
  Euler counter threads globally across containers, components first,
  pages after, so every interval in the file is disjoint."
  [data file]
  (let [doc-id (or (:id data) (:id file))
        source (cfo/get-tokens-source data)
        assets (build-asset-maps data)
        head   (-> [(cond-> {:db/id doc-tempid :document/id doc-id}
                      (some? (:name file)) (assoc :document/name (:name file))
                      (and (some? source) (not= source doc-id))
                      (assoc :document/tokens-source source))]
                   (into (map (fn [[id color]]
                                (cond-> {:db/id (color-tempid id)
                                         :color/id id
                                         :color/document doc-tempid}
                                  (some? (:name color)) (assoc :color/name (:name color)))))
                         (:colors data))
                   (into (map (fn [[id typ]]
                                (cond-> {:db/id (typography-tempid id)
                                         :typography/id id
                                         :typography/document doc-tempid}
                                  (some? (:name typ)) (assoc :typography/name (:name typ)))))
                         (:typographies data))
                   (into (tokens-tx (:tokens-lib data))))
        [tx _counter]
        (as-> [head 0] state
          (reduce (fn [[tx counter] component]
                    (let [objects (:objects component)
                          [numbering counter]
                          (if (seq objects)
                            (euler-numbering objects counter)
                            [{} counter])
                          ctx (assoc assets
                                     :numbering numbering
                                     :order (sibling-order objects)
                                     :resolve-ref
                                     (ref-resolver data doc-id
                                                   (ctn/make-container component :component)))]
                      [(into tx (component-tx component ctx)) counter]))
                  state
                  (vals (:components data)))
          (reduce (fn [[tx counter] page-id]
                    (if-let [page (get-in data [:pages-index page-id])]
                      (let [[numbering counter]
                            (euler-numbering (:objects page) counter)
                            ctx (assoc assets
                                       :numbering numbering
                                       :order (sibling-order (:objects page))
                                       :resolve-ref
                                       (ref-resolver data doc-id
                                                     (ctn/make-container page :page)))]
                        [(into tx (page-tx page ctx)) counter])
                      [tx counter]))
                  state
                  (:pages data)))]
    tx))

(def ^:private card-many-attrs
  "The attributes `schema` declares `:db.cardinality/many`, so that the
  flattener knows which values are collections rather than scalars."
  (into #{}
        (keep (fn [[attr decl]]
                (when (= :db.cardinality/many (:db/cardinality decl)) attr)))
        schema))

(def ^:private ref-attrs
  "The attributes `schema` declares `:db.type/ref`, so that the flattener
  knows which values are tempids to resolve."
  (into #{}
        (keep (fn [[attr decl]]
                (when (= :db.type/ref (:db/valueType decl)) attr)))
        schema))

(defn- intern-tempid
  [eids tempid]
  (if (contains? eids tempid)
    eids
    (assoc eids tempid (inc (count eids)))))

(defn tx->datoms
  "Flatten a `build-tx` transaction into datoms whose entity ids are already
  assigned, which is what `datascript.core/init-db` takes.

  Interning the tempid strings in first-appearance order is the whole of
  the id assignment, and it is sound only because every entity is emitted
  once and takes its identity from the document rather than from an upsert.
  A build transform that read the index instead would break that property
  and force the build back onto the transact path, which is what the rule
  in this project's entry set exists to prevent.

  A reference naming a tempid the transaction never defines is refused
  rather than resolved, which is what `d/db-with` does with the same
  transaction (`:error :transact/syntax`, \"Tempids used only as value\").
  The case is reachable, because `ref-resolver` answers with the tempid of
  whatever shape `ctf/find-ref-shape` names and that shape may sit in a
  container the builder skipped, and it is a projection defect rather than a
  document one. Resolving it to `nil` would put a nil-valued reference in
  the index and allocating an entity for it would index an edge to nothing,
  and neither would say so.

  The entity ids are an artefact of this assignment and carry no meaning.
  They are comparable between two builds of one document and not between
  builds of two documents, because inserting one entity shifts every later
  first appearance."
  [tx]
  (let [eids (reduce (fn [eids entity] (intern-tempid eids (:db/id entity))) {} tx)
        ref! (fn [tempid]
               (or (get eids tempid)
                   (throw (ex-info (str "reference to a tempid the transaction never defines: "
                                        tempid)
                                   {:error :projection/dangling-reference
                                    :tempid tempid}))))]
    (persistent!
     (reduce (fn [acc entity]
               (let [eid (get eids (:db/id entity))]
                 (reduce-kv
                  (fn [acc attr value]
                    (if (= :db/id attr)
                      acc
                      (let [ref? (contains? ref-attrs attr)
                            emit (fn [acc value]
                                   (conj! acc (d/datom eid attr
                                                       (if ref? (ref! value) value))))]
                        (if (contains? card-many-attrs attr)
                          (reduce emit acc value)
                          (emit acc value)))))
                  acc
                  entity)))
             (transient [])
             tx))))

(defn build-datoms
  "The projection of `build-tx`, flattened by `tx->datoms`."
  [data file]
  (tx->datoms (build-tx data file)))

(defn build
  "Project file `data` into a fresh overlay. Pure: returns a datascript
  database value.

  The index is built bottom-up from datoms rather than transacted, which on
  a 21,218-shape file is 500 ms warm and 800 ms on the first call, against
  2,150 ms for the same 217,598 datoms, measured on a fresh JVM with the
  passes reported separately. The walk in `build-tx` is 315 ms of that, so
  the remaining cost is the document rather than the index.

  The two paths produce the same graph. Entity ids differ and carry no
  meaning, and the datom set is identical once every id is read back
  through the tempid that minted it, which
  `backend-tests.relation-overlay-test` asserts."
  ([data] (build data nil))
  ([data file]
   (d/init-db (build-datoms data file) schema)))
