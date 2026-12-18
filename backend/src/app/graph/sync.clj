;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.graph.sync
  "Plan a whole file revision against the current graph, then bind all
  statements before executing any of them. The caller owns the session lock."
  (:require
   [app.common.data :as d]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cfc]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.json :as json]
   [app.common.types.component :as ctk]
   [app.common.types.shape :as cts]
   [app.graph.ladybug :as ladybug]
   [app.graph.projection.document :as document]
   [app.graph.schema.nodes :as nodes]
   [clojure.set :as set]
   [clojure.string :as str]))

(def ^:private columns
  (into {} (map (fn [{:keys [table]}] [table (set (nodes/column-keys table))]))
        nodes/node-types))

;; The common processor needs the original (not inherited) component
;; identity, copy state and token keys. Keep neither projected rows nor
;; ordinary geometry, paint or text for shapes already in Ladybug.
(def ^:private source-keys
  [:id :name :type :parent-id :frame-id :shapes :component-id :component-file
   :component-root :main-instance :shape-ref :variant-id :remote-synced :touched
   :applied-tokens :token-values :plugin-data :masked-group :bool-type])

(def ^:private shape-source-keys
  ;; Unprojected legacy fields have no column. STRUCTs lose absent vs
  ;; null and integer vs double inside maps, where common compares with =.
  (into {}
        (for [table nodes/shape-tables
              :let [type (:penpot-type (nodes/node-entry table))]]
          [table (into (set source-keys)
                       (filter #(and (ctk/resolve-sync-group type %)
                                     (or (not (contains? (columns table) %))
                                         (str/includes? (nodes/column-ladybug-type table %) "STRUCT("))))
                       (keys ctk/sync-attrs))])))

(defn- shape-seed
  [shape]
  (cond-> (with-meta (select-keys shape (shape-source-keys (nodes/table-for-type (:type shape)))) nil)
    ;; Required by common shape validation, not reversible from graph JSON.
    (#{:bool :path} (:type shape)) (assoc :content (:content shape))
    (= :image (:type shape)) (assoc :metadata (:metadata shape))))

(defn- compact-data
  [data visible previous]
  (letfn [(compact-page [{:keys [id objects] :as page}]
            (let [old (get-in previous [:pages-index id :objects])]
              (if (and (identical? old objects) (= (:pages data) (:pages previous)))
                page
                (assoc (with-meta page nil) :objects
                       (reduce-kv
                        (fn [acc id shape]
                          (let [visible? (contains? visible id)
                                changed? (or (cts/shape? shape) (::stored shape)
                                             (not (identical? shape (get old id))))]
                            (assoc acc id (if (and visible? changed?) (shape-seed shape) shape))))
                        {} objects)))))]
    (-> (select-keys data [:id :options :pages :pages-index :components])
        (with-meta nil)
        (update :pages-index update-vals compact-page)
        (update :components update-vals #(dissoc % :objects)))))

(defn build-index
  "Seed from the source while it is still available. An unlisted object
  cannot be reconstructed from any visible row."
  [{:keys [id revn data]} {:keys [nodes edges]}]
  {:file-id id
   :revn revn
   :document (first (get nodes "Document"))
   :seed (compact-data data (into #{} (map :from-id) edges) nil)})

(def ^:private unprojected
  #{:add-color :mod-color :del-color :add-typography :mod-typography :del-typography
    :add-media :mod-media :del-media :set-tokens-lib :set-token :set-token-set
    :set-token-theme :set-tokens-status :set-own-tokens-status :rename-token-set-group
    :move-token-set :move-token-set-group :set-tokens-source})

(defn- projected-change?
  [{:keys [type section component-id object-type] :as change}]
  (case type
    :patch-entry (or (contains? change :page-id) (#{:pages-index :components} section))
    (:mod-obj :add-obj :del-obj :mov-objects :reg-objects :reorder-children :fix-obj)
    (nil? component-id)
    :set-plugin-data (#{:shape :page :component} object-type)
    (not (contains? unprojected type))))

(defn- node-match
  [alias table id]
  (str "(" alias ":" (nodes/match-label table) " {id: " (ladybug/format-uuid id) "})"))

(def ^:private geometry
  #{:x :y :width :height :rotation :flip-x :flip-y
    :points :selrect :transform :transform-inverse})

(defn- read-statement
  [table id ks]
  (str "MATCH " (node-match "n" table id) " RETURN "
       (str/join ", " (map #(str "to_json(n." (nodes/cypher-property-key table %) ")") ks))
       ";"))

(defn- get-columns
  "Read the session's revision. A NULL property is optional; a missing
  target means this revision cannot be applied."
  [conn table id fields]
  (let [ks   (sort fields)
        stmt (read-statement table id ks)
        row  (first (:rows (ladybug/query-on-connection! conn stmt)))]
    (when-not (= (count row) (count ks))
      (throw (ex-info "missing graph shape" {:table table :id id})))
    (zipmap ks (map #(some-> % (json/decode :key-fn keyword)) row))))

(defn- get-cached-columns
  [conn reads table id fields]
  (let [target [table id]
        cached (get @reads target)
        needed (into #{} (remove #(contains? cached %)) fields)
        values (if (seq needed)
                 (get (vswap! reads update target merge (get-columns conn table id needed)) target)
                 cached)]
    (select-keys values fields)))

(defn- decode-columns
  "Restore Penpot values from column encodings. Known NULL stays absent."
  [type row]
  (let [row (into {} (remove (comp nil? val)) row)]
    (reduce-kv
     (fn [attrs k v]
       (case k
         :points (assoc attrs k (mapv #(apply gpt/point %) v))
         :selrect (assoc attrs k (apply grc/make-rect v))
         (:transform :transform-inverse) (assoc attrs k (apply gmt/matrix v))
         :svg-viewbox (assoc attrs k (zipmap [:x :y :width :height] v))
         attrs))
     (-> (dissoc row :points :selrect :transform :transform-inverse :svg-viewbox)
         (assoc :type type)
         (cfc/decode-shape-attrs)
         (dissoc :type))
     row)))

(defn- hydrate-object
  [{:keys [conn seed before reads full-writes overrides]} page-id objects id fields]
  (if-let [shape (get objects id)]
    (let [target   [page-id id]
          base     (get-in seed [:pages-index page-id :objects id])
          old-node (get-in @before [:nodes id])
          stored   (::stored base)
          visible? (= page-id (get-in old-node [:attrs :page-id]))
          table    (if visible? (:table old-node) (nodes/table-for-type (:type base)))
          fields   (when (and (or visible? stored) (not (contains? @full-writes target)))
                     (into #{}
                           (comp (filter (columns table))
                                 (remove (shape-source-keys table))
                                 (remove (get @overrides target #{}))
                                 (remove #(contains? shape %)))
                           fields))]
      (if (seq fields)
        (let [row   (if stored
                      (select-keys stored fields)
                      (get-cached-columns conn reads table id fields))
              attrs (decode-columns (:type base) row)]
          ;; Only the original row can fill the comparison baseline. The
          ;; candidate may already have been edited or recalculated.
          (when visible?
            (vswap! before update-in [:nodes id :attrs] merge attrs))
          (if (seq attrs) (assoc objects id (merge shape attrs)) objects))
        objects))
    objects))

(defn- prepare-shape-for-validation
  [ctx page-id objects id fields]
  (let [objects (hydrate-object ctx page-id objects id (into geometry fields))]
    (d/update-when objects id #(if (cts/shape? %) % (with-meta (cts/create-shape %) (meta %))))))

(defn- explicit-fields
  "An explicit removal must clear even a column absent from the slim seed."
  [{:keys [type operations] :as change}]
  (case type
    :patch-entry (when (contains? change :page-id)
                   (into (set (:remove change)) (keys (:set change))))
    :mod-obj (into #{}
                   (mapcat (fn [{:keys [type attr value]}]
                             (case type
                               :set [attr]
                               :assign (keys value)
                               nil)))
                   operations)
    nil))

(defn- get-full-shape-writes
  "A complete shape, or every shape supplied with a complete page."
  [{:keys [type op section page-id id page value] :as change}]
  (case type
    :patch-entry
    (when (#{:create :replace} op)
      (cond
        (contains? change :page-id) [[page-id id]]
        (= section :pages-index) (map #(vector id %) (keys (:objects value)))))

    :add-obj
    (when page-id [[page-id id]])

    :add-page
    (map #(vector (:id page) %) (keys (:objects page)))

    nil))

(def ^:private path-geometry
  #{:x :y :width :height :selrect :transform :flip-x :flip-y})

(defn- prepare-path-shape
  "Follow shape-to-path/convert-to-path. The group and nested boolean
  conversions descend without filtering hidden shapes. Path content is
  already in the shape seed."
  [ctx page-id objects id]
  (let [{:keys [type shapes]} (get objects id)]
    (case type
      (:group :frame :bool) (reduce (partial prepare-path-shape ctx page-id) objects shapes)
      :circle (hydrate-object ctx page-id objects id path-geometry)
      (:rect :image :text) (hydrate-object ctx page-id objects id
                                           (into path-geometry [:r1 :r2 :r3 :r4]))
      objects)))

(defn- prepare-bool-operand
  [ctx page-id objects id]
  (if (= :svg-raw (get-in objects [id :type]))
    objects
    (let [objects (hydrate-object ctx page-id objects id #{:hidden})]
      (if (get-in objects [id :hidden])
        objects
        (prepare-path-shape ctx page-id objects id)))))

(defn- prepare-registration
  [{:keys [overrides] :as ctx} page-id objects ids]
  (letfn [(prepare-group [objects id]
            (let [{:keys [type shapes masked-group]} (get objects id)
                  viewbox (when (and (= :group type) (seq shapes) (not masked-group)) [:svg-viewbox])
                  objects (prepare-shape-for-validation ctx page-id objects id viewbox)]
              (cond
                (empty? shapes)
                objects

                (= :bool type)
                (reduce (partial prepare-bool-operand ctx page-id) objects shapes)

                masked-group
                (hydrate-object ctx page-id objects (first shapes) #{:selrect :points :flip-x :flip-y})

                :else
                (reduce #(hydrate-object ctx page-id %1 %2 #{:points}) objects shapes))))]
    (let [ids     (cfc/get-reg-object-ids objects ids)
          objects (reduce prepare-group objects ids)]
      ;; Record writes only after loading dependencies for this registration.
      ;; The common processor supplies the flips, including nil.
      (doseq [id ids
              :let [{:keys [type shapes masked-group]} (get objects id)]
              :when (and (= :group type) masked-group (seq shapes))]
        (vswap! overrides update [page-id id] (fnil into #{}) [:flip-x :flip-y]))
      objects)))

(defn- prepare-change
  [{:keys [full-writes overrides] :as ctx} data {:keys [type page-id id shapes] :as item}]
  (let [path   [:pages-index page-id :objects]
        fields (explicit-fields item)
        data   (case type
                 :mod-obj
                 (d/update-in-when data path
                                   (fn [objects]
                                     (let [type (get-in objects [id :type])]
                                       (prepare-shape-for-validation
                                        ctx page-id objects id
                                        (filter #(ctk/resolve-sync-group type %) fields)))))

                 :mov-objects
                 (d/update-in-when data path
                                   #(reduce (fn [objects id]
                                              (prepare-shape-for-validation ctx page-id objects id nil))
                                            % shapes))

                 :reg-objects
                 (d/update-in-when data path #(prepare-registration ctx page-id % shapes))

                 data)]
    ;; Update provenance only after preparing the incoming operation. A
    ;; replacement later in this revision cannot mask dependencies earlier.
    (when (seq fields)
      (vswap! overrides update [page-id id] (fnil into #{}) fields))
    (when-let [targets (seq (get-full-shape-writes item))]
      (vswap! full-writes into targets))
    data))

(defn- node
  [graph edge attrs]
  (-> graph
      (assoc-in [:nodes (:from-id edge)] {:table (:from-table edge) :attrs attrs})
      (update :edges conj (assoc edge :rel "IsChildOf"))))

(defn- add-child
  [graph doc-id table position attrs]
  (node graph {:from-id (:id attrs) :from-table table :position position
               :to-id doc-id :to-table "Document"} attrs))

(defn- derived-edges
  "Mirror the three ingest transforms, including links whose *target*
  has only just become visible. Keep unstripped touched in the seed."
  [graph id {:keys [table attrs]}]
  (let [{:keys [component-id component-file shape-ref touched]} attrs
        link (fn [graph rel target]
               (if-let [label (get-in graph [:nodes target :table])]
                 (update graph :edges conj {:rel rel :from-table table :from-id id
                                            :to-table label :to-id target})
                 graph))
        graph (cond-> graph
                (and (= table "Frame") component-file component-id)
                (link "IsInstanceOf" component-id)
                shape-ref (link "RefersTo" shape-ref))]
    (if (seq touched)
      (reduce (fn [graph group]
                (let [target (ctk/group->swap-slot group)]
                  (if (= id target) graph (link graph "FillsSwapSlot" target))))
              (assoc-in graph [:nodes id :attrs :touched] (ctk/normal-touched-groups attrs))
              (filter ctk/swap-slot? touched))
      graph)))

(defn- layout
  "Transient comparison view. Only changed columns and edges reach Cypher."
  [{:keys [pages pages-index components]} doc-id]
  (let [graph (reduce-kv
               (fn [graph i component]
                 (if (:deleted component)
                   graph
                   (add-child graph doc-id "Component" i (document/component-attrs component))))
               {:nodes {} :edges #{}} (vec (vals components)))
        graph (reduce-kv
               (fn [graph i id]
                 (if-let [page (get pages-index id)]
                   (document/reduce-shapes
                    node (add-child graph doc-id "Page" i (document/page-attrs page i)) page)
                   graph))
               graph pages)]
    (reduce-kv derived-edges graph (:nodes graph))))

(defn- preserve-detached
  "Save missing columns just before a node disappears. They are already
  encoded graph values, not Penpot fields. Explicit changes take precedence."
  [{:keys [conn reads full-writes]} data before after]
  (reduce-kv
   (fn [data id {:keys [table attrs]}]
     (let [page-id (:page-id attrs)
           path    [:pages-index page-id :objects id]]
       (if (and page-id
                (not= table (get-in after [:nodes id :table]))
                (not (contains? @full-writes [page-id id]))
                (get-in data path))
         ;; Never turn an inherited component-id into a source value.
         (let [fields (disj (set/difference (columns table) (shape-source-keys table)) :page-id)]
           (assoc-in data (conj path ::stored) (get-cached-columns conn reads table id fields)))
         data)))
   data (:nodes before)))

(defn- discard-overrides
  "Drop overwritten columns saved on detachment, even when the candidate
  value is nil."
  [data fields]
  (reduce-kv
   (fn [data [page-id id] attrs]
     (d/update-in-when data [:pages-index page-id :objects id ::stored] #(apply dissoc % attrs)))
   data fields))

(defn- create-node-statement
  [table attrs]
  (let [pairs (for [k (nodes/column-keys table)
                    :let [v      (get attrs k)
                          stored (get-in attrs [::stored k])]
                    :when (or (some? v) (some? stored))]
                (str (nodes/cypher-property-key table k) ": "
                     (if (some? v)
                       (nodes/format-column-value table k v)
                       (let [type (nodes/column-ladybug-type table k)]
                         (if (= type "STRING")
                           (ladybug/format-string stored)
                           (str "CAST(" (ladybug/format-json stored) " AS " type ")"))))))]
    (str "CREATE (:" (nodes/match-label table) " {" (str/join ", " pairs) "});")))

(defn- delete-node-statement
  [table id]
  (str "MATCH " (node-match "n" table id) " DETACH DELETE n;"))

(defn- create-edge-statement
  [{:keys [from-table from-id to-table to-id position rel]}]
  (str "MATCH " (node-match "s" from-table from-id) ", " (node-match "p" to-table to-id)
       " CREATE (s)-[:" rel
       (case rel
         "IsChildOf" (str " {position: " (ladybug/format-int position) "}")
         "FillsSwapSlot" (str " {slot_id: " (ladybug/format-uuid to-id) "}")
         "")
       "]->(p);"))

(defn- delete-edge-statement
  [{:keys [from-table from-id to-table to-id rel]}]
  (str "MATCH " (node-match "s" from-table from-id) "-[r:" rel "]->"
       (node-match "p" to-table to-id) " DELETE r;"))

(defn- set-node-attrs-statement
  [table id attrs keys]
  (str "MATCH " (node-match "s" table id) " SET "
       (str/join ", "
                 (for [k keys]
                   (str "s." (nodes/cypher-property-key table k) " = "
                        (nodes/format-column-value table k (get attrs k)))))
       ";"))

(defn- update-node
  [table id before after fields]
  (let [changed (into (set fields)
                      (filter #(not= (get before %) (get after %)))
                      (concat (keys before) (keys after)))
        changed (disj (set/intersection (columns table) changed) :id)]
    (when (seq changed)
      (set-node-attrs-statement table id after changed))))

(defn- statements
  [before after fields full-writes]
  (let [old (:nodes before)
        new (:nodes after)]
    (concat
     (map delete-edge-statement (set/difference (:edges before) (:edges after)))
     (for [[id {:keys [table]}] old :when (not= table (:table (get new id)))]
       (delete-node-statement table id))
     (keep (fn [[id {:keys [table attrs]}]]
             (let [prev (get old id)]
               (if (= table (:table prev))
                 (if (contains? full-writes [(:page-id attrs) id])
                   (set-node-attrs-statement table id attrs (disj (columns table) :id))
                   (update-node table id (:attrs prev) attrs (get fields [(:page-id attrs) id])))
                 (create-node-statement table attrs))))
           new)
     (map create-edge-statement (set/difference (:edges after) (:edges before))))))

(defn- apply-document
  [file revn patch]
  (let [doc (-> (document/document-attrs file (:data file))
                (cond-> (not (get-in file [:data :options])) (dissoc :options))
                (patches/apply-fields patch))]
    (when-not (and (patches/disjoint-keys? patch)
                   (uuid? (:id doc))
                   (= (or (get-in file [:data :id]) (:id file)) (:id doc))
                   (= (:vern file) (:vern doc))
                   (or (not (contains? (:set patch) :revn)) (= revn (:revn doc))))
      (throw (ex-info "invalid document supplement" {:revn revn})))
    (cond-> (assoc doc :revn revn)
      (:migrations doc) (update :migrations vec))))

(defn- plan-statements
  [before after fields full-writes previous doc]
  (let [changes (statements before after fields full-writes)
        id      (:id doc)]
    (if (= id (:id previous))
      (conj (vec changes) (update-node "Document" id previous doc nil))
      ;; A corrected data ID changes the primary key and every incoming
      ;; Page/Component edge. The file-topic identity stays the same.
      (-> [(create-node-statement "Document" (assoc doc :revn (:revn previous)))]
          (into changes)
          (conj (delete-node-statement "Document" (:id previous))
                (set-node-attrs-statement "Document" id doc [:revn]))))))

(defn apply-changes!
  "Apply one contiguous, complete effect. Never combine redo with a
  resolved replacement. Document.revision is the last statement."
  ([conn index changes revn]
   (apply-changes! conn index changes revn nil))
  ([conn {:keys [document seed] :as index} changes revn patch]
   (when-not (= revn (inc (:revn index)))
     (throw (ex-info "graph revision gap" {:revn revn})))
   ;; Validate even items with no projection, including nested operations.
   (cfc/check-changes changes)
   (let [items       (filterv projected-change? changes)
         ctx         {:conn conn :seed seed
                      :before (volatile! (layout seed (:id document)))
                      :reads (volatile! {}) :full-writes (volatile! #{}) :overrides (volatile! {})}
         file        (cfc/process-file-changes (assoc document :id (:file-id index) :data seed)
                                               items :file patches/target-present? nil (partial prepare-change ctx))
         _           (when-not file
                       (throw (ex-info "missing graph revision target" {:revn revn})))
         doc         (apply-document file revn patch)
         before      @(:before ctx)
         after       (layout (:data file) (:id doc))
         updated     (-> (preserve-detached ctx (:data file) before after)
                         (discard-overrides @(:overrides ctx)))
         after       (if (identical? updated (:data file)) after (layout updated (:id doc)))
         seed        (-> (compact-data updated (:nodes after) seed)
                         (dissoc :options)
                         (merge (select-keys doc [:options])))
         stmts       (plan-statements before after @(:overrides ctx) @(:full-writes ctx)
                                      document doc)]
     (ladybug/exec-prepared-on-connection! conn stmts)
     {:index (assoc index :document doc :seed seed :revn revn)
      :revn revn
      :applied (mapv :type changes)
      :skipped []})))
