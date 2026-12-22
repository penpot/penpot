;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.graph-sync-parity-test
  "Cold projection and incremental sync are two implementations of one mapping,
  and this namespace holds them to it.

  `app.graph.projection.document/projection-data` reads a whole file and produces
  the whole graph. `app.graph.sync/apply-changes!` takes the change vocabulary
  the editor emits and mutates an already open graph. A graph the second one
  maintained must equal a graph the first one would build from the same file,
  or the console shows a graph no rebuild reproduces.

  The round trip: project a file cold into A, apply a change list to A and the
  same list to the file data, project the resulting data cold into B, and diff
  A against B. Two `:memory:` databases, no Postgres, no session."
  (:require
   [app.common.features :as ffeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cfc]
   [app.common.files.migrations :as migrations]
   [app.common.files.revision-replay :as replay]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.graph.arrow :as arrow]
   [app.graph.ingest :as ingest]
   [app.graph.ladybug :as ladybug]
   [app.graph.projection.document :as projection.document]
   [app.graph.projection.transforms :as projection.transforms]
   [app.graph.schema.nodes :as nodes]
   [app.graph.sync :as sync]
   [clojure.string :as str]
   [clojure.test :as t]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; the fixture file
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Fixed ids: a failure should read the same on every run.
(def ^:private file-id  #uuid "00000000-0000-0000-0000-00000000f11e")
(def ^:private page-id  #uuid "00000000-0000-0000-0000-0000000000a1")
(def ^:private page2-id #uuid "00000000-0000-0000-0000-0000000000a2")
(def ^:private frame-id #uuid "00000000-0000-0000-0000-0000000000f1")
(def ^:private rect-id  #uuid "00000000-0000-0000-0000-0000000000b1")
(def ^:private circ-id  #uuid "00000000-0000-0000-0000-0000000000b2")
(def ^:private text-id  #uuid "00000000-0000-0000-0000-0000000000b3")
(def ^:private rect2-id #uuid "00000000-0000-0000-0000-0000000000b4")

(def ^:private base-revn 1)

(defn- file-row
  "The `file` map the projection reads, as `bfc/get-file` returns it minus the
  data blob."
  [revn]
  {:id          file-id
   :name        "graph sync parity fixture"
   :revn        revn
   :version     70
   :features    #{"components/v2"}
   :created-at  (ct/inst "2026-01-01T00:00:00Z")
   :modified-at (ct/inst "2026-01-02T00:00:00Z")})

(defn- base-data
  []
  (binding [ffeat/*current* #{"components/v2"}]
    (ctf/make-file-data file-id page-id)))

(defn- shape
  [id type attrs]
  (cts/setup-shape (merge {:id        id
                           :type      type
                           :frame-id  uuid/zero
                           :parent-id uuid/zero}
                          attrs)))

(def ^:private changes
  "One change of every kind the sync path claims to support that this fixture
  can exercise, in the order an editing session would emit them.

  Four siblings in one container, then a reorder, a reparent, and a delete:
  sibling order is where the two paths are easiest to get wrong, because the
  stored `:shapes` list and `IsChildOf.position` run opposite ways."
  [{:type :add-obj :page-id page-id :id frame-id
    :parent-id uuid/zero :frame-id uuid/zero
    :obj (shape frame-id :frame {:name "Board" :width 400 :height 300})}

   {:type :add-obj :page-id page-id :id rect-id
    :parent-id frame-id :frame-id frame-id
    :obj (shape rect-id :rect {:name "Rect" :parent-id frame-id :frame-id frame-id
                               :width 100 :height 50})}

   {:type :add-obj :page-id page-id :id circ-id
    :parent-id frame-id :frame-id frame-id
    :obj (shape circ-id :circle {:name "Circle" :parent-id frame-id :frame-id frame-id
                                 :width 40 :height 40})}

   {:type :add-obj :page-id page-id :id text-id
    :parent-id frame-id :frame-id frame-id
    :obj (shape text-id :text {:name "Label" :parent-id frame-id :frame-id frame-id})}

   {:type :add-obj :page-id page-id :id rect2-id
    :parent-id frame-id :frame-id frame-id
    :obj (shape rect2-id :rect {:name "Rect two" :parent-id frame-id :frame-id frame-id
                                :width 20 :height 20})}

   ;; A rename, and two attributes whose values are falsy: `blocked false` and
   ;; `opacity 0` are values, not absences, on both paths.
   {:type :mod-obj :page-id page-id :id rect-id
    :operations [{:type :set :attr :name :val "Renamed rect"}
                 {:type :set :attr :blocked :val false}
                 {:type :set :attr :opacity :val 0}]}

   ;; Reorder inside the same container: the edge keeps its endpoints and
   ;; every sibling it passes has to move.
   {:type :mov-objects :page-id page-id :parent-id frame-id :index 0 :shapes [circ-id]}

   ;; Reparent to the page's root frame: the edge moves, and so do the
   ;; shape's own `parent_id` and `frame_id`.
   {:type :mov-objects :page-id page-id :parent-id uuid/zero :index 0 :shapes [text-id]}

   ;; Delete with survivors: the gap in the sibling numbering has to close.
   {:type :del-obj :page-id page-id :id rect-id}

   {:type :add-page :id page2-id :name "Page two"}
   {:type :mod-page :id page-id :name "Page one, renamed"}])

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; projecting and reading back
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn load-graph!
  "Create the schema on `conn`, project `data` into it, run the transforms.

  `allocator` must outlive `conn` — see `app.graph.arrow/with-allocator!` —
  so the caller nests the allocator outside its connections and passes it in.
  Returns the projection, which is also what the sync index is built from."
  [conn allocator data file]
  (let [projection (projection.document/projection-data data file)]
    (ladybug/exec-on-connection! conn (nodes/ddl-statements))
    (arrow/load-projection! conn projection allocator)
    (projection.transforms/apply-transforms! nil conn data file)
    projection))

(defn- rel-tables
  [conn]
  (mapv first (:rows (ladybug/query-on-connection!
                      conn "CALL show_tables() WHERE type = 'REL' RETURN name;"
                      :max-rows 1000))))

(defn- rel-properties
  "Property names on rel table `rel`, in catalog order."
  [conn rel]
  (mapv (comp str second)
        (:rows (ladybug/query-on-connection!
                conn (str "CALL table_info('" rel "') RETURN *;")
                :max-rows 1000))))

(defn- all-rows
  [conn query]
  (let [{:keys [rows truncated?]} (ladybug/query-on-connection! conn query :max-rows 100000)]
    (t/is (not truncated?))
    rows))

(defn- node-rows
  [conn table]
  (all-rows conn (str "MATCH (n:" (nodes/match-label table) ") RETURN n.* ORDER BY n.id;")))

(defn- edge-rows
  [conn rel props]
  (let [returns (into ["a.id" "b.id"] (map #(str "r.`" % "`")) props)]
    (all-rows conn (str "MATCH (a)-[r:`" rel "`]->(b) "
                        "RETURN " (clojure.string/join ", " returns) " "
                        "ORDER BY a.id, b.id;"))))

(defn- keyed-rows
  "Rows as `{key {column value}}`, so a difference names a row and a column.

  Values are stringified: both connections hand a value back through the same
  reader, so any difference in the strings is a difference in the graph."
  [columns key-columns rows]
  (let [keyed (into {}
                    (map (fn [row]
                           (t/is (= (count columns) (count row)))
                           (let [cells (zipmap columns (map #(some-> % str) row))]
                             [(mapv cells key-columns) cells])))
                    rows)]
    (t/is (= (count rows) (count keyed)) "duplicate graph row")
    keyed))

(defn snapshot
  "Every node row and every edge row in the database, keyed by table."
  [conn]
  {:nodes (into {}
                (map (fn [{:keys [table]}]
                       (let [columns (nodes/columns table)]
                         [table (keyed-rows columns ["id"] (node-rows conn table))])))
                nodes/node-types)
   :edges (into {}
                (map (fn [rel]
                       (let [columns (into ["from" "to"] (rel-properties conn rel))]
                         [rel (keyed-rows columns ["from" "to"]
                                          (edge-rows conn rel (rel-properties conn rel)))])))
                (rel-tables conn))})

(defn- row-diff
  [rows-a rows-b]
  (into {}
        (for [k     (sort (into #{} (concat (keys rows-a) (keys rows-b))))
              :let  [a (get rows-a k)
                     b (get rows-b k)]
              :when (not= a b)]
          [k (cond
               (nil? a) {:only-in :rebuilt}
               (nil? b) {:only-in :synced}
               :else    (into {}
                              (for [c     (sort (into #{} (concat (keys a) (keys b))))
                                    :when (not= (get a c) (get b c))]
                                [c {:synced (get a c) :rebuilt (get b c)}])))])))

(defn diff
  "Where the two snapshots disagree, down to the row and the column."
  [a b]
  (into {}
        (for [kind  [:nodes :edges]
              table (sort (into #{} (concat (keys (get a kind)) (keys (get b kind)))))
              :let  [d (row-diff (get-in a [kind table]) (get-in b [kind table]))]
              :when (seq d)]
          [[kind table] d])))

(defn- with-two-connections
  "Open two `:memory:` databases under one Arrow allocator.

  The allocator stays outer to both connections: Ladybug keeps the staged
  buffers until connection close, so an allocator closed first leaks —
  see `app.graph.arrow/with-allocator!`."
  [f]
  (arrow/with-allocator!
    (fn [allocator]
      (ladybug/with-connection! ":memory:"
        (fn [conn-a]
          (ladybug/with-connection! ":memory:"
            (fn [conn-b]
              (f conn-a conn-b allocator))))))))

(defn- round-trip-with
  "Keep one live graph. Rebuild a separate database after every revision."
  [apply-effect data batches]
  (arrow/with-allocator!
    (fn [allocator]
      (ladybug/with-connection! ":memory:"
        (fn [conn]
          (let [base       (assoc (file-row base-revn) :data data)
                projection (load-graph! conn allocator data base)]
            (reduce
             (fn [[file index] batch]
               (let [effect (if (fn? batch) (batch file) batch)
                     after  (-> (cfc/process-file-changes file effect) (update :revn inc))
                     result (apply-effect conn index effect (:revn after))]
                 (t/is (= (mapv :type effect) (:applied result)))
                 (t/is (empty? (:skipped result)))
                 (t/is (= (:revn after) (:revn result) (:revn (:index result))))
                 (ladybug/with-connection! ":memory:"
                   (fn [fresh]
                     (let [cold    (load-graph! fresh allocator (:data after) after)
                           rebuilt (sync/build-index after cold)]
                       (t/is (= {} (diff (snapshot conn) (snapshot fresh)))
                             (str "revision " (:revn after)))
                       (t/is (= (:document rebuilt) (:document (:index result))))
                       (doseq [[table rows] (:nodes cold)
                               :when (some? (:penpot-type (nodes/node-entry table)))
                               {:keys [page-id id]} rows]
                         (let [path [:seed :pages-index page-id :objects id]]
                           (t/is (= (get-in rebuilt path) (get-in (:index result) path))
                                 (str "source fields at revision " (:revn after))))))))
                 [after (:index result)]))
             [base (sync/build-index base projection)]
             batches)))))))

(defn- round-trip
  [data batches]
  (round-trip-with sync/apply-changes! data batches))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; the tests
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest synced-graph-equals-rebuilt-graph
  (round-trip (base-data) [(subvec changes 0 5) (subvec changes 5)
                           [{:type :del-page :id page-id}]]))

(defn- edit
  [id & ops]
  {:type :mod-obj :page-id page-id :id id :operations (vec ops)})

(defn- patch
  [id fields]
  {:type :patch-entry :page-id page-id :id id :op :modify :set fields})

(defn- replacement-fixture
  []
  (let [[frame rect circle] changes
        old-fields         {:opacity 0 :blocked false}]
    (cfc/process-changes (base-data)
                         [frame
                          (update rect :obj merge old-fields)
                          (update circle :obj merge old-fields)])))

(defn- replacement-page
  [data]
  (-> (get-in data [:pages-index page-id])
      (update-in [:objects rect-id] dissoc :opacity :blocked)
      (update-in [:objects circ-id] dissoc :opacity :blocked)))

(t/deftest adding-a-complete-page-replaces-its-shapes
  (let [data (replacement-fixture)]
    (round-trip data [[{:type :mod-page :id page-id :name "Only metadata changed"}]
                      [{:type :add-page :page (replacement-page data)}]])))

(t/deftest recreating-a-page-replaces-its-shapes
  (let [data (replacement-fixture)]
    (round-trip data [[{:type :del-page :id page-id}
                       {:type :add-page :page (replacement-page data)}]])))

(t/deftest applying-a-resolved-page-replacement-clears-omitted-shape-fields
  (let [data (replacement-fixture)]
    (round-trip data [[{:type :patch-entry :section :pages-index :id page-id :op :replace
                        :value (replacement-page data)}]])))

(t/deftest replacing-a-shape-clears-omitted-columns
  (let [replacement (-> (second changes)
                        (update :obj dissoc :opacity :blocked))]
    (round-trip
     (replacement-fixture)
     [[(edit rect-id {:type :set :attr :name :val "Renamed without replacing"})]
      [{:type :del-obj :page-id page-id :id rect-id}
       replacement]])))

(t/deftest replacing-a-child-deleted-with-its-parent-clears-omitted-columns
  (let [[frame rect] changes
        replacement  (update rect :obj dissoc :opacity :blocked)]
    (round-trip
     (replacement-fixture)
     [[{:type :del-obj :page-id page-id :id frame-id}
       frame
       replacement]])))

(t/deftest resolved-replacement-clears-omitted-columns
  (let [replacement (dissoc (:obj (second changes)) :opacity :blocked)]
    (round-trip
     (replacement-fixture)
     [[{:type :patch-entry :page-id page-id :id rect-id :op :replace :value replacement}]])))

(t/deftest relinking-a-replacement-does-not-revive-omitted-columns
  (let [replacement (dissoc (:obj (second changes)) :opacity :blocked)]
    (round-trip
     (replacement-fixture)
     [[(patch frame-id {:shapes [circ-id]})
       {:type :patch-entry :page-id page-id :id rect-id :op :replace :value replacement}]
      [(patch frame-id {:shapes [rect-id circ-id]})]])))

(defn- add-shape
  [id type parent attrs]
  {:type :add-obj :page-id page-id :id id :parent-id parent
   :frame-id (get attrs :frame-id uuid/zero)
   :obj (shape id type (merge {:x 0 :y 0 :width 0.01 :height 0.01 :parent-id parent} attrs))})

(defn- register
  [& ids]
  {:type :reg-objects :page-id page-id :shapes (vec ids)})

(defn- bool-fixture
  []
  (cfc/process-changes
   (base-data)
   [(add-shape frame-id :bool uuid/zero {:bool-type :union})
    (add-shape rect-id :rect frame-id
               {:width 50 :height 40 :r1 8 :r2 9 :r3 10 :r4 11})
    (add-shape circ-id :circle frame-id
               {:x 90 :width 20 :height 20 :hidden true})]))

(defn- recording-reads
  [reads]
  (let [query ladybug/query-on-connection!]
    (fn [conn index effect revn]
      (with-redefs [ladybug/query-on-connection!
                    (fn [conn stmt & args]
                      (let [result (apply query conn stmt args)]
                        (swap! reads conj {:stmt stmt :row-sizes (mapv count (:rows result))})
                        result))]
        (sync/apply-changes! conn index effect revn)))))

(t/deftest registering-a-boolean-uses-visibility-and-rounded-corners
  (round-trip (bool-fixture) [[(register frame-id)]]))

(t/deftest unrelated-shapes-and-repeated-registration-do-not-add-reads
  (let [data    (bool-fixture)
        effect  (register frame-id)
        single  (atom [])
        repeats (atom [])
        larger  (cfc/process-changes
                 data (mapv #(add-shape (uuid/custom 190 %)
                                        :rect uuid/zero {:width 25 :height 25})
                            (range 12)))]
    (round-trip-with (recording-reads single) data [[effect]])
    (round-trip-with (recording-reads repeats) larger [[effect effect]])
    (t/is (seq @single))
    (t/is (< (count @single) 12))
    (t/is (every? #(= 1 (count (:row-sizes %))) @single))
    (t/is (= (frequencies @single) (frequencies @repeats)))))

(t/deftest registering-a-boolean-after-moves-and-edits-uses-the-candidate
  (let [data (cfc/process-changes
              (bool-fixture)
              [(add-shape rect2-id :rect uuid/zero
                          {:name "Moved and edited" :x 150 :width 30 :height 40
                           :hidden true :r1 6 :r2 7 :r3 8 :r4 9})])]
    (round-trip data [[(edit rect2-id {:type :set :attr :name :val "Moved"})
                       {:type :mov-objects :page-id page-id :parent-id frame-id :shapes [rect2-id]}
                       (assoc (patch rect2-id {}) :remove [:hidden])
                       (edit rect2-id {:type :set :attr :r4 :val 3})
                       (register rect2-id)]])))

(t/deftest a-later-registration-only-reads-new-columns-for-shared-inputs
  (let [data  (cfc/process-changes
               (bool-fixture)
               [(add-shape text-id :group uuid/zero {})
                (add-shape rect2-id :rect text-id
                           {:x 200 :width 30 :height 40 :r1 7 :r2 7 :r3 7 :r4 7})])
        reads (atom [])]
    (round-trip-with (recording-reads reads)
                     data [[(register text-id)
                            {:type :mov-objects :page-id page-id :parent-id frame-id :shapes [rect2-id]}
                            (register frame-id)]])
    (let [stmts  (map :stmt @reads)
          target (filter #(str/includes? % (str rect2-id)) stmts)]
      (t/is (= 1 (count (filter #(str/includes? % "points") target))))
      (t/is (= 1 (count (filter #(str/includes? % "r1") target)))))))

(t/deftest registering-shapes-supplied-by-a-full-page-never-reads-old-rows
  (let [data        (bool-fixture)
        replacement (-> (get-in data [:pages-index page-id])
                        (update-in [:objects rect-id] dissoc :r1 :r2 :r3 :r4)
                        (update-in [:objects circ-id] dissoc :hidden))
        reads       (atom [])]
    (round-trip-with (recording-reads reads)
                     data [[{:type :add-page :page replacement} (register frame-id)]])
    (t/is (empty? @reads))))

(t/deftest registering-an-imported-group-updates-its-viewbox-and-ancestors
  (let [data (cfc/process-changes
              (base-data)
              [(add-shape frame-id :group uuid/zero {:width 100 :height 100})
               (add-shape rect2-id :group frame-id
                          {:width 100 :height 100
                           :svg-viewbox {:x 5 :y 5 :width 100 :height 100}})
               (add-shape rect-id :rect rect2-id
                          {:x 20 :y 20 :width 40 :height 45})])]
    (round-trip data [[(register frame-id rect-id)]])))

(t/deftest registering-a-boolean-descends-into-frames-groups-and-nested-booleans
  (let [data (cfc/process-changes
              (bool-fixture)
              [(add-shape rect2-id :frame frame-id {:x 130 :width 60 :height 60})
               (add-shape text-id :group rect2-id {:frame-id rect2-id})
               (add-shape (uuid/custom 190 20) :bool text-id {:frame-id rect2-id :bool-type :union})
               (add-shape (uuid/custom 190 21) :rect (uuid/custom 190 20)
                          {:frame-id rect2-id :x 130 :width 40 :height 50
                           :hidden true :r1 5 :r2 5 :r3 5 :r4 5})])]
    ;; Only the top-level boolean filters hidden operands. Nested conversion
    ;; of the frame and its descendants still consumes this rectangle.
    (round-trip data [[(register frame-id)]])))

(t/deftest registering-a-mask-only-reads-the-first-child
  (let [data  (cfc/process-changes
               (base-data)
               [(add-shape frame-id :group uuid/zero {:masked-group true})
                (add-shape rect-id :rect frame-id
                           {:x 20 :y 20 :width 40 :height 45 :flip-x true})
                (add-shape circ-id :circle frame-id {:width 10 :height 20})])
        reads (atom [])]
    (round-trip-with (recording-reads reads) data [[(register frame-id)]])
    (t/is (not-any? #(str/includes? (:stmt %) (str circ-id)) @reads))))

(t/deftest registering-before-and-after-replacing-an-operand
  (let [data        (cfc/process-changes
                     (bool-fixture)
                     [(add-shape rect2-id :bool uuid/zero {:bool-type :union})])
        replacement (add-shape rect-id :rect rect2-id
                               {:x 145 :width 50 :height 50})
        reads       (atom [])]
    ;; Keep the first calculation visible after replacing one of its
    ;; operands; the second calculation must use the replacement.
    (round-trip-with (recording-reads reads)
                     data [[(register frame-id)
                            {:type :del-obj :page-id page-id :id rect-id}
                            replacement
                            (register rect2-id)]])
    (let [rect-reads (filter #(str/includes? (:stmt %) (str rect-id)) @reads)]
      (t/is (= 1 (count (filter #(str/includes? (:stmt %) "r1") rect-reads)))))))

(t/deftest registering-a-detached-boolean-uses-its-stored-columns
  (round-trip (bool-fixture) [[(patch uuid/zero {:shapes []})]
                              [(register frame-id)
                               (patch uuid/zero {:shapes [frame-id]})]]))

(defn- masked-group-fixture
  []
  (cfc/process-changes
   (base-data)
   [(add-shape frame-id :group uuid/zero
               {:masked-group true :flip-x true :flip-y true :opacity 0})
    (add-shape rect-id :rect frame-id
               {:x 20 :y 20 :width 40 :height 45 :flip-x true :flip-y true})]))

(def ^:private detach-mask (patch uuid/zero {:shapes []}))
(def ^:private relink-mask (patch uuid/zero {:shapes [frame-id]}))
(def ^:private change-mask-flips (assoc (patch rect-id {:flip-y false}) :remove [:flip-x]))

(defn- check-relinked-mask
  [batches expected-flips]
  (let [[file _] (round-trip (masked-group-fixture) batches)
        group    (get-in file [:data :pages-index page-id :objects frame-id])]
    (t/is (= expected-flips [(:flip-x group) (:flip-y group)]))
    (t/is (zero? (:opacity group)))))

(t/deftest registering-and-relinking-a-detached-mask-clears-the-old-flip
  (check-relinked-mask [[detach-mask]
                        [change-mask-flips (register frame-id) relink-mask]]
                       [nil false]))

(t/deftest registering-a-detached-mask-clears-the-old-flip-until-a-later-relink
  (check-relinked-mask [[detach-mask]
                        [change-mask-flips (register frame-id)]
                        [relink-mask]]
                       [nil false]))

(t/deftest detaching-and-registering-a-mask-clears-the-old-flip-until-a-later-relink
  (check-relinked-mask [[detach-mask change-mask-flips (register frame-id)]
                        [relink-mask]]
                       [nil false]))

(t/deftest relinking-a-mask-keeps-a-flip-written-after-registration
  (check-relinked-mask [[detach-mask]
                        [(assoc (patch rect-id {}) :remove [:flip-x :flip-y])
                         (register frame-id)
                         (patch frame-id {:flip-x false})
                         relink-mask]]
                       [false nil]))

(t/deftest missing-registration-input-leaves-the-revision-unwritten
  (arrow/with-allocator!
    (fn [allocator]
      (ladybug/with-connection! ":memory:"
        (fn [conn]
          (let [data       (bool-fixture)
                file       (assoc (file-row base-revn) :data data)
                projection (load-graph! conn allocator data file)
                index      (sync/build-index file projection)]
            (ladybug/exec-on-connection!
             conn [(str "MATCH (n:" (nodes/match-label "Rectangle")
                        " {id: " (ladybug/format-uuid rect-id) "}) DETACH DELETE n;")])
            (let [before (snapshot conn)]
              (t/is (thrown-with-msg?
                     clojure.lang.ExceptionInfo #"missing graph shape"
                     (sync/apply-changes! conn index
                                          [{:type :mod-page :id page-id :name "Unwritten"}
                                           (register frame-id)]
                                          (inc base-revn))))
              (t/is (= {} (diff before (snapshot conn))))
              (t/is (= base-revn (:revn index))))))))))

(def ^:private span-path [:children 0 :children 0 :children 0])

(def ^:private content
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph"
                           :children [{:text "Hello" :font-size "22" :typography-ref-id rect-id
                                       :fills [{:fill-color "#001122" :fill-opacity 0}]}]}]}]})

(defn- text-copy
  [opacity]
  (let [text (assoc-in (nth changes 3) [:obj :content] content)]
    (cfc/process-changes
     (base-data)
     [(first changes)
      (-> text (assoc :id rect-id) (assoc-in [:obj :id] rect-id))
      (update text :obj assoc :shape-ref rect-id :remote-synced true
              :opacity opacity :blocked false :grow-type :auto-height)])))

(defn- check-copy
  [data batches expected]
  (let [[_ index] (round-trip data batches)
        copy      (get-in index [:seed :pages-index page-id :objects text-id])]
    (t/is (= expected (select-keys copy [:touched :remote-synced])))
    (t/is (not (contains? copy :content)))))

(t/deftest text-copy-identical-content-and-consecutive-edits
  (let [changed (assoc-in content (conj span-path :text) "World")]
    (check-copy (text-copy 0)
                [[(edit text-id {:type :set :attr :content :val content})]
                 [(edit text-id {:type :set :attr :opacity :val 0})
                  (edit text-id {:type :assign :value {:content changed :blocked false}})]
                 [(edit text-id {:type :set :attr :content :val changed})]]
                {:touched #{:content-group :text-content-text}})))

(t/deftest text-copy-attribute-only
  (let [synced (assoc-in content (conj span-path :text) "Updated by sync")]
    (check-copy (text-copy 0.5)
                [[(edit text-id {:type :set :attr :content :val synced :ignore-touched true})]
                 [(edit text-id {:type :set :attr :content
                                 :val (assoc-in synced (conj span-path :font-size) "26")})]]
                {:touched #{:content-group :text-content-size}})))

(t/deftest text-copy-structure-only
  ;; An empty run in a paragraph with letters changes neither letters nor styles.
  (check-copy (text-copy 0.5)
              [[(edit text-id {:type :assign
                               :value {:content (update-in content (pop span-path) conj {:text ""})}})]]
              {:remote-synced true}))

(t/deftest identical-copy-attributes-keep-remote-sync
  (check-copy (text-copy 0.5)
              [[(edit text-id {:type :set :attr :opacity :val 0.5}
                      {:type :assign :value {:grow-type :auto-height :blocked false}})
                (edit text-id {:type :set :attr :hidden :val nil})]]
              {:remote-synced true}))

(t/deftest identical-copy-fills-keep-list-order-and-reference-types
  (let [fills [{:fill-color "#001122" :fill-color-ref-id rect-id :fill-opacity 0}
               {:fill-color "#ffffff" :fill-opacity 0.75}]
        data  (cfc/process-changes (text-copy 0)
                                   [(edit text-id {:type :set :attr :fills :val fills
                                                   :ignore-touched true})])]
    (check-copy data
                [[(edit text-id {:type :set :attr :fills :val fills})]
                 [(edit text-id {:type :assign :value {:fills fills}})]]
                {:remote-synced true})))

(t/deftest changed-copy-opacity-and-removal
  (check-copy (text-copy 0)
              [[(edit text-id {:type :assign :value {:opacity 0}})]
               [(edit text-id {:type :set :attr :opacity :val 0.25})]
               [(edit text-id {:type :assign :value {:opacity nil}})]]
              {:touched #{:layer-effects-group}}))

(t/deftest later-operations-compare-against-the-edit-not-the-session
  (check-copy (text-copy 0.5)
              [[(edit text-id {:type :set :attr :opacity :val 0 :ignore-touched true})
                (edit text-id {:type :assign :value {:opacity 0}})]]
              {:remote-synced true}))

(t/deftest identical-copy-attributes-with-lossy-or-missing-columns
  (let [attrs {:layout-item-margin {:m1 3 :m2 0.5} :font-size "24"}
        data  (cfc/process-changes (text-copy 0)
                                   [(edit text-id {:type :assign :value attrs :ignore-touched true})])]
    (check-copy data
                [[(edit text-id {:type :assign :value attrs})]]
                {:remote-synced true})))

(t/deftest detached-copy-edits-use-the-saved-columns
  (let [changed (assoc-in content (conj span-path :text) "Detached")]
    (check-copy (text-copy 0)
                [[(patch uuid/zero {:shapes []})]
                 [(edit text-id {:type :set :attr :content :val changed})]
                 [(edit text-id {:type :assign :value {:opacity 0 :content changed}})]
                 [(patch uuid/zero {:shapes [frame-id]})]]
                {:touched #{:content-group :text-content-text}})))

(t/deftest nested-token-operations
  (round-trip
   (base-data)
   [[(first changes) (assoc-in (second changes) [:obj :applied-tokens] {:opacity "dim"})]
    [(edit rect-id {:type :set :attr :name :val "Tokenized"}
           {:type :patch-applied-tokens :set {:fill "brand"}}
           {:type :patch-applied-tokens :set {:stroke-width-top "wide"}}
           {:type :patch-applied-tokens :remove [:fill]})]
    [(edit rect-id {:type :set :attr :applied-tokens :val {:fill "red"}}
           {:type :patch-applied-tokens :remove [:fill] :empty :map})]
    [(assoc (patch rect-id {:blocked false :opacity 0}) :tokens {:empty :absent})]
    [(assoc (patch rect-id {:blocked true}) :remove [:opacity])]
    [{:type :patch-data :set {:plugin-data {}}}]]))

(defn- migrate
  [migration]
  (fn [file]
    (replay/derive-resolved file (update file :data migrations/migrate-data migration))))

(t/deftest migrate-legacy-token-and-document-context
  (let [data (-> (base-data)
                 (cfc/process-changes (subvec changes 0 2))
                 (assoc-in [:pages-index page-id :objects rect-id :applied-tokens]
                           {:stroke-width "wide" :stroke-width-top "thin" :fill "primary"}))]
    (round-trip
     data
     [(migrate "0031-migrate-stroke-width-token-attr")
      [(edit rect-id {:type :patch-applied-tokens :remove [:stroke-width-left]})
       {:type :patch-file-context :version 71 :add-features ["fdata/objects-map"]
        :migrations ["second" "first"]}]
      [{:type :patch-file-context :migrations ["first" "second"]}
       {:type :patch-data :remove [:options]}]])))

(t/deftest reconnect-unlisted-descendants-and-recompute-inheritance
  (let [a       (uuid/next)
        b       (uuid/next)
        group   (shape rect2-id :group {:name "Boundary" :parent-id frame-id :frame-id frame-id
                                        :component-id a :shapes [rect-id]})
        leaf    (shape rect-id :rect {:name "Hidden" :parent-id rect2-id :frame-id frame-id
                                      :applied-tokens {:fill "a"} :opacity 0 :blocked false})
        data    (-> (base-data)
                    (cfc/process-changes [(update (first changes) :obj assoc
                                                  :component-id a :component-file file-id)])
                    (update-in [:pages-index page-id :objects] assoc rect2-id group rect-id leaf))]
    (round-trip
     data
     [(migrate "0032-fix-children-not-in-parent")
      [(patch frame-id {:component-id b})]
      [(assoc (patch rect2-id {}) :remove [:component-id])]
      [(patch rect2-id {:component-id b})]
      [(assoc (patch rect2-id {}) :remove [:component-id])]
      [(patch frame-id {:shapes []})]
      [(assoc (patch rect-id {}) :remove [:opacity] :tokens {:remove [:fill] :empty :absent})]
      [(patch frame-id {:component-id a :shapes [rect2-id]})]
      [{:type :mov-objects :page-id page-id :parent-id uuid/zero :shapes [rect2-id]}]
      [(patch uuid/zero {:shapes [frame-id]})]
      [(edit rect-id {:type :set :attr :name :val "Still hidden"}
             {:type :patch-applied-tokens :set {:opacity "dark"}})]
      [(patch uuid/zero {:shapes [frame-id rect2-id]})]
      [{:type :del-obj :page-id page-id :id rect2-id}]])))

(t/deftest resolved-move-and-reorder
  (let [data (cfc/process-changes (base-data) (subvec changes 0 4))]
    (round-trip
     data
     [(fn [{:keys [data]}]
        (patches/derive-data data (cfc/process-changes data (subvec changes 6 8))))
      [(patch uuid/zero {:shapes [frame-id text-id]})
       (patch frame-id {:shapes [circ-id rect-id]})]])))

(t/deftest correct-data-id-and-relink-pages
  (round-trip (assoc (base-data) :id (uuid/next))
              [[{:type :patch-data :set {:id file-id}}]]))

(t/deftest resolved-object-lifetime
  (let [create {:type :patch-entry :page-id page-id :id rect-id :op :create
                :value (shape rect-id :rect {:name "Stored" :applied-tokens {:opacity "dim"}})}]
    (round-trip
     (base-data)
     [[create]
      [(patch uuid/zero {:shapes [rect-id]})]
      [(edit rect-id {:type :patch-applied-tokens :set {:fill "blue"}})
       (assoc (patch rect-id {:name "Final"}) :tokens {:remove [:opacity]})]
      [(patch uuid/zero {:shapes []})
       {:type :patch-entry :page-id page-id :id rect-id :op :delete}]])))

(t/deftest graph-walk-ignores-cycles-and-duplicate-links
  (let [data (-> (base-data)
                 (cfc/process-changes (subvec changes 0 2))
                 (assoc-in [:pages-index page-id :objects frame-id :shapes]
                           [frame-id uuid/zero rect-id rect-id]))
        cold (projection.document/projection-data data (file-row base-revn))]
    (t/is (= 2 (get-in cold [:stats :shapes])))
    (t/is (= [page-id frame-id rect-id] (mapv :from-id (:edges cold))))))

(t/deftest visible-shape-seed-does-not-own-the-projection
  (let [data       (cfc/process-changes (base-data) (subvec changes 0 4))
        file       (assoc (file-row base-revn) :data data)
        projection (projection.document/projection-data data file)
        index      (sync/build-index file projection)
        objects    (get-in index [:seed :pages-index page-id :objects])]
    (t/is (= #{:document :file-id :revn :seed} (set (keys index))))
    (t/is (= [frame-id] (:shapes (get objects uuid/zero))))
    (t/is (= [rect-id circ-id text-id] (:shapes (get objects frame-id))))
    (t/is (not (contains? (get objects text-id) :content)))
    (t/is (not (contains? (get objects rect-id) :points)))
    (t/is (not (contains? (get objects rect-id) :component-id)))))

(t/deftest resolved-components-and-derived-relationships
  (let [cid  (uuid/next)
        data (cfc/process-changes (base-data) (subvec changes 0 3))
        comp {:id cid :name "Component" :path "" :main-instance-id frame-id
              :main-instance-page page-id}]
    (round-trip data
                [(fn [file]
                   (patches/derive-data
                    (:data file)
                    (-> (:data file)
                        (assoc :components {cid comp})
                        (update-in [:pages-index page-id :objects frame-id]
                                   assoc :component-id cid :component-file file-id)
                        (update-in [:pages-index page-id :objects circ-id]
                                   assoc :shape-ref rect-id :touched #{:swap-group}))))
                 [(patch frame-id {:shapes [circ-id rect-id]})
                  (assoc (patch circ-id {}) :remove [:shape-ref :touched])
                  {:type :patch-entry :section :components :op :modify :id cid
                   :set {:deleted true}}]
                 [{:type :patch-entry :section :components :op :modify :id cid
                   :remove [:deleted]}]])))

(t/deftest unknown-operation-rejects-the-whole-row
  (arrow/with-allocator!
    (fn [allocator]
      (ladybug/with-connection! ":memory:"
        (fn [conn]
          (let [projection (load-graph! conn allocator (base-data) (file-row base-revn))
                index      (sync/build-index (assoc (file-row base-revn) :data (base-data)) projection)
                before     (snapshot conn)]
            (t/is (thrown? Exception
                           (sync/apply-changes! conn index [(first changes) {:type :future}] 2)))
            (t/is (thrown? Exception
                           (sync/apply-changes! conn index
                                                [(first changes)
                                                 (edit frame-id {:type :set :attr :name :val "Discard"}
                                                       {:type :future})] 2)))
            (t/is (= {} (diff before (snapshot conn))))))))))

(defn- check-component-edit
  [attrs expected]
  (let [component-id (uuid/next)
        add          {:type :add-component
                      :id component-id
                      :name "Component"
                      :path ""
                      :main-instance-id frame-id
                      :main-instance-page page-id
                      :annotation "Current"}
        ;; Create the base once: :add-component assigns a timestamp.
        data         (cfc/process-changes (base-data) (conj changes add))
        modified-at  (ct/inst "2026-01-03T00:00:00Z")
        change       (assoc attrs :type :mod-component :id component-id :modified-at modified-at)
        [_ index]    (round-trip data [[change]])
        component    (get-in index [:seed :components component-id])]
    (t/is (= (assoc expected :modified-at modified-at)
             (select-keys component [:annotation :modified-at])))))

(t/deftest mod-component-only-modified-at-ignores-the-other-fields
  (check-component-edit {:only-modified-at true :annotation "Outdated"}
                        {:annotation "Current"}))

(t/deftest mod-component-removes-the-listed-attrs
  (check-component-edit {:removed-attrs [:annotation]} {}))

(t/deftest mod-component-without-removed-attrs-removes-absent-attrs
  (check-component-edit {} {}))

(t/deftest mod-component-with-empty-removed-attrs-keeps-absent-attrs
  (check-component-edit {:removed-attrs []} {:annotation "Current"}))

(t/deftest ingest-on-connection-requires-allocator
  ;; The allocator must outlive the connection, so ingest cannot make its own
  ;; inside the call — see `app.graph.arrow/with-allocator!`.
  (try
    (ingest/ingest-on-connection! nil nil file-id)
    (t/is false "expected :missing-arrow-allocator")
    (catch clojure.lang.ExceptionInfo e
      (t/is (= :missing-arrow-allocator (:code (ex-data e)))))))

(t/deftest the-diff-catches-an-injected-sync-bug
  ;; The round trip is only worth running if it fails when sync is wrong.
  ;; `apply-mov-objects` maintains `IsChildOf`; drop the change from the list
  ;; sync sees, keep it in the list the file sees, and the edge must differ.
  (let [data0   (base-data)
        data1   (cfc/process-changes data0 changes)
        crippled (remove #(= :mov-objects (:type %)) changes)
        revn1   (inc base-revn)
        result  (with-two-connections
                  (fn [conn-a conn-b allocator]
                    (let [projection (load-graph! conn-a allocator data0 (file-row base-revn))
                          index      (sync/build-index (assoc (file-row base-revn) :data data0) projection)]
                      (sync/apply-changes! conn-a index crippled revn1)
                      (load-graph! conn-b allocator data1 (file-row revn1))
                      (diff (snapshot conn-a) (snapshot conn-b)))))]
    (t/is (contains? result [:edges "IsChildOf"])
          "a sync that skips a reparent must show up as an IsChildOf difference")))
