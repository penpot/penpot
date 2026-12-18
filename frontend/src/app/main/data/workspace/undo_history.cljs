;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.undo-history
  "Local history evidence shared by undo and remote installation. Never
  change queued commits when translating a cursor or replacing an inverse."
  (:require
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as cpc]
   [app.common.types.component :as ctk]
   [app.common.types.token :as cto]
   [app.common.types.tokens-lib :as tokens]
   [app.main.data.workspace.undo-tokens :as undo-tokens]
   [clojure.datafy :refer [datafy]]
   [clojure.set :as set]))

(defn boundary
  [{:keys [history-generation items]} index]
  {:generation history-generation
   :applied (into #{} (map :history-id) (take (inc index) items))
   :entries (into #{} (map :history-id) items)})

(defn resolve-boundary
  [{:keys [history-generation generation items]} cursor]
  (cond
    (map? cursor)
    (let [{:keys [applied entries generation]} cursor
          ids    (mapv :history-id items)
          prefix (count (take-while applied ids))]
      (when (and (= generation history-generation)
                 (or (empty? items) (some entries ids))
                 (not-any? applied (subvec ids prefix)))
        (dec prefix)))

    (vector? cursor)
    ;; Compatibility for an optional :undo-boundary from the positional
    ;; schema. New entries do not stamp positions or a second generation.
    (let [[original position] cursor]
      (when (and position (= original generation))
        (dec (count (take-while #(<= (:position %) position) items)))))

    :else cursor))

(defn get-entry-groups
  [{:keys [undo-group undo-groups]}]
  (cond-> (or undo-groups #{}) undo-group (conj undo-group)))

(defn get-provenance-groups
  [entry]
  (into (get-entry-groups entry) (map #(nth % 2)) (:origins entry)))

(defn invalidate-groups
  [undo groups]
  (cond-> undo
    (seq groups)
    (-> (update :actions #(set/difference % groups))
        (update :late-actions #(set/difference % groups))
        (update :invalidated-groups (fnil into #{}) groups))))

(def empty-tx
  {:undo-changes [] :redo-changes [] :translation true})

(defn remove-entries
  "Removes whole actions without replaying them or changing the generation."
  [{:keys [items index transaction] :as undo} entries removed]
  (if (seq removed)
    (let [end    (count items)
          index  (or index (dec end))
          groups (into #{} (comp (map entries) (mapcat get-provenance-groups)) removed)
          keep?  (complement removed)
          tx?    (removed end)
          group  (or (:undo-group transaction) (:commit-group transaction))
          groups (cond-> groups
                   (and tx? (:commit-group transaction)) (conj (:commit-group transaction))
                   (and tx? group) (conj group))]
      (cond-> (-> undo
                  (assoc :items (into [] (keep-indexed #(when (keep? %1) %2)) items)
                         :index (dec (count (filter keep? (range (inc index))))))
                  (invalidate-groups groups))
        tx? (assoc :transaction (assoc empty-tx :commit-group group :invalidated true))))
    undo))

(defn- group-of
  [shape attr]
  (or (ctk/resolve-sync-group (:type shape) attr) attr))

(defn- token-groups
  [shape attrs]
  (into #{}
        (mapcat (fn [attr]
                  (cond-> [(group-of shape (cto/token-attr->shape-attr attr))]
                    (and (= :text (:type shape)) (cto/attrs-in-text-content attr))
                    (conj :content-group)
                    (cto/typography-keys attr)
                    (conj ::typography))))
        attrs))

(defn- operation-groups
  [shape {:keys [type attr value values] :as op}]
  (case type
    :patch-applied-tokens (token-groups shape (concat (keys (:set op)) (:remove op)))
    :set #{(group-of shape attr)}
    :assign (into #{} (map #(group-of shape %)) (keys value))
    :set-token-values (token-groups shape (keys values))
    :set-touched #{:touched}
    :set-remote-synced #{:remote-synced}
    #{::object}))

(defn- object-path
  [{:keys [component-id page-id id]}]
  (if page-id
    [:pages-index page-id :objects id]
    [:components component-id :objects id]))

(defn- move-parents
  [changes]
  (into {}
        (mapcat (fn [{:keys [type parent-id shapes] :as change}]
                  (when (= :mov-objects type)
                    (map (fn [id] [(object-path (assoc change :id id))
                                   (object-path (assoc change :id parent-id))])
                         shapes))))
        changes))

(defn- ancestor-paths
  [data parents path]
  (loop [path path seen #{}]
    (let [parent (or (get parents path)
                     (when-let [id (:parent-id (get-in data path))]
                       (conj (pop path) id)))]
      (if (or (nil? parent) (= parent path) (contains? seen parent))
        seen
        (recur parent (conj seen parent))))))

(defn- tree-effects
  "Record the ancestors a move leaves before a later delete.
  Use the inverse parents to recover the source, not the live order."
  [data file-id vern redo undo]
  (let [redo-parents (move-parents redo)
        undo-parents (move-parents undo)
        target       (fn [path] [file-id vern path])
        scan         (fn [changes from to]
                       {:vacates (into #{}
                                       (comp (filter from)
                                             (mapcat #(set/difference (ancestor-paths data from %)
                                                                      (ancestor-paths data to %)))
                                             (map target))
                                       (keys to))
                        :deletes (into #{}
                                       (comp (filter #(= :del-obj (:type %)))
                                             (map (comp target object-path)))
                                       changes)})]
    {:redo-changes (scan redo undo-parents redo-parents)
     :undo-changes (scan undo redo-parents undo-parents)}))

(defn- add-target
  [targets file-id vern path groups]
  (update targets [file-id vern path] (fnil into #{}) groups))

(defn- plugin-path
  [{:keys [object-type object-id page-id]}]
  (case object-type
    :file []
    :page [:pages-index object-id]
    :shape [:pages-index page-id :objects object-id]
    :color [:colors object-id]
    :typography [:typographies object-id]
    :component [:components object-id]))

(defn- registration-targets
  "Registration recomputes group geometry from the live children."
  [targets file-id vern data path shapes]
  (loop [todo (vec shapes) seen #{} acc targets]
    (if-let [id (peek todo)]
      (let [target (conj (pop path) id)
            shape  (get-in data target)
            parent (:parent-id shape)]
        (recur (cond-> (pop todo) (and parent (not (seen parent))) (conj parent))
               (conj seen id)
               (add-target acc file-id vern target
                           (if (#{:group :bool} (:type shape)) #{:geometry-group} #{::exists}))))
      acc)))

(defn- definition-path
  [{:keys [type id set-id token-id]}]
  (case type
    :set-token-set [:tokens-lib :set id]
    :set-token-theme [:tokens-lib :theme id]
    :set-token [:tokens-lib :token set-id token-id]))

(defn- theme-set-names
  [attrs]
  (into #{} (map tokens/normalize-set-name) (:sets attrs)))

(defn- set-path-changes
  "The group can be at either path when history captures the edit."
  [lib {:keys [type] :as change}]
  (let [[from to] (undo-tokens/get-paths change)]
    (when (not= from to)
      (if (= :move-token-set type)
        [(mapv tokens/join-set-path [from to])]
        (when lib
          (let [names (fn [path]
                        (map #(drop (count path) (tokens/get-set-path %))
                             (tokens/get-sets-at-path lib path)))]
            (into #{}
                  (map (fn [suffix] [(tokens/join-set-path (into from suffix))
                                     (tokens/join-set-path (into to suffix))]))
                  (concat (names from) (names to)))))))))

(defn- add-set-slot
  [targets file-id vern name]
  (-> targets
      (add-target file-id vern [:tokens-lib :set-name name] #{::value})
      (add-target file-id vern [:tokens-lib :orphan-set-references name] #{::value})))

(defn- definition-attrs
  [type changes]
  (into {} (keep (fn [change]
                   (when (= type (:type change))
                     [(:id change) (:attrs change)])))
        changes))

(defn- get-set-id
  [lib name]
  (some-> lib (tokens/get-set-by-name name) tokens/get-id))

(defn- token-effects
  "A discarded theme edit can leave a reference behind. A discarded
  set creation or rename can leave a name bound to the wrong set."
  [lib file-id vern changes inverse]
  (let [sets       (definition-attrs :set-token-set changes)
        old-sets   (definition-attrs :set-token-set inverse)
        themes     (definition-attrs :set-token-theme changes)
        old-themes (definition-attrs :set-token-theme inverse)
        target     (fn [kind value] [file-id vern [:tokens-lib kind value]])
        slot       (partial target :set-name)
        link       (partial target :set-references)
        path-names (comp (filter #(undo-tokens/path-change-types (:type %)))
                         (mapcat #(set-path-changes lib %))
                         cat)
        set-names  (mapcat (fn [[id attrs]]
                             (let [old (:name (get old-sets id))
                                   new (:name attrs)]
                               (when (and (contains? old-sets id) (not= old new))
                                 (remove nil? [old new])))))]
    {:vacates (into #{}
                    (comp (mapcat (fn [[id attrs]]
                                    (when (or (nil? attrs) (contains? attrs :sets))
                                      (set/difference (theme-set-names (get old-themes id))
                                                      (theme-set-names attrs)))))
                          (keep #(some-> lib (tokens/get-set-by-name %) tokens/get-id link)))
                    themes)
     :deletes (into #{} (keep (fn [[id attrs]] (when-not attrs (link id)))) sets)
     :creates-sets (into #{}
                         (mapcat (fn [[id attrs]]
                                   (when (and attrs (contains? old-sets id) (nil? (get old-sets id)))
                                     [(target :set id)
                                      (slot (:name attrs))
                                      (target :orphan-set-references (:name attrs))])))
                         sets)
     :set-slots (into (into #{} (comp path-names (map slot)) changes)
                      (comp set-names (map slot)) sets)}))

(defn- track-change
  [data file-id vern targets {:keys [type operations id page page-id parent-id shapes after-shape] :as change}]
  (let [add    (partial add-target targets file-id vern)
        path   (object-path change)
        object (fn [id] (conj (pop path) id))
        value  (fn [path] (add path #{::value}))]
    (case type
      :validate-shapes
      targets

      :mod-obj
      (let [shape (get-in data path)]
        (add path (into #{} (mapcat #(operation-groups shape %)) operations)))

      (:add-obj :del-obj)
      (let [parent (or parent-id (:frame-id change))]
        (cond-> (add path #{::tree})
          parent (add-target file-id vern (object parent)
                             (if (:index change)
                               #{(group-of (get-in data (object parent)) :shapes)}
                               #{::exists}))))

      (:mov-objects :reorder-children)
      (let [parent (object parent-id)]
        (reduce (fn [acc child]
                  (add-target acc file-id vern (object child) #{::exists}))
                (add parent #{(group-of (get-in data parent) :shapes)})
                (cond-> (vec shapes) (uuid? after-shape) (conj after-shape))))

      :fix-obj
      (add path #{(group-of (get-in data path) :shapes)})

      :reg-objects
      (registration-targets targets file-id vern data path shapes)

      (:add-page :del-page)
      (add [:pages-index (or id (:id page))] #{::entity})

      :mod-page
      (add [:pages-index id] (set (keys (dissoc change :id :type))))

      :mov-page
      (add [:pages] #{::order})

      (:set-guide :set-flow :set-default-grid :set-comment-thread-position)
      (let [[section key] (case type
                            :set-guide [:guides id]
                            :set-flow [:flows id]
                            :set-default-grid [:default-grids (:grid-type change)]
                            :set-comment-thread-position [:comment-thread-positions (:comment-thread-id change)])]
        (-> (value [:pages-index page-id section key])
            (add-target file-id vern [:pages-index page-id] #{::exists})))

      :set-plugin-data
      (let [owner (plugin-path change)]
        (cond-> (value (into owner [:plugin-data (:namespace change) (:key change)]))
          (seq owner) (add-target file-id vern owner #{::exists})))

      (:add-color :mod-color :del-color)
      (add [:colors (or (get-in change [:color :id]) id)] #{::entity})

      (:add-media :mod-media :del-media)
      (let [record (:object change)]
        (add [:media (or (:id record) id)] (if (= type :mod-media) (set (keys record)) #{::entity})))

      (:add-typography :mod-typography :del-typography)
      (let [record (:typography change)]
        (add [:typographies (or (:id record) id)] (if (= type :mod-typography) (set (keys record)) #{::entity})))

      :mod-component
      ;; The applier clears these three fields even when omitted. In
      ;; contrast, only an explicit :objects can replace stored shapes.
      (add [:components id] (into #{:annotation :variant-id :variant-properties :deleted}
                                  (keys (dissoc change :type :id))))

      (:add-component :del-component :restore-component :purge-component)
      (let [record (get-in data [:components id])
            main   (or (:main-instance-id change) (:main-instance-id record))
            page   (or page-id (:main-instance-page change) (:main-instance-page record))]
        (cond-> (add [:components id] #{::entity})
          (and main page) (add-target file-id vern [:pages-index page :objects main] #{::tree})))

      :set-base-font-size (value [:options :base-font-size])
      :set-tokens-source (value [:tokens-source])
      (:set-tokens-status :set-own-tokens-status)
      (let [key (if (= type :set-tokens-status) :tokens-status :own-tokens-status)]
        (reduce (fn [acc path] (add-target acc file-id vern path #{::exists}))
                (value [key])
                (concat (map #(vector :tokens-lib :set-present %) (:set-ids change))
                        (map #(vector :tokens-lib :theme-present %) (:theme-ids change)))))

      :set-tokens-lib (value [:tokens-lib])
      (:set-token :set-token-set :set-token-theme)
      ;; Tokens are addressed by ID but stored under names. A peer can
      ;; occupy the old name without touching the renamed/deleted ID.
      (let [{:keys [set-id attrs]} change
            path (definition-path change)
            acc  (value path)
            name (:name attrs)]
        (case type
          :set-token (cond-> (add-target acc file-id vern [:tokens-lib :set-present set-id] #{::exists})
                       name (add-target file-id vern [:tokens-lib :token-name set-id name] #{::value}))
          :set-token-set (if name
                           (add-set-slot acc file-id vern name)
                           (add-target acc file-id vern [:tokens-lib :set-references id] #{::value}))
          :set-token-theme (reduce (fn [acc name]
                                     (add-target acc file-id vern [:tokens-lib :set-name name] #{::exists}))
                                   (cond-> acc
                                     name (add-target file-id vern [:tokens-lib :theme-name (:group attrs "") name] #{::value}))
                                   (theme-set-names attrs))))

      (:move-token-set :move-token-set-group :rename-token-set-group)
      (reduce #(add-set-slot %1 file-id vern %2)
              (value [:tokens-lib :order])
              (into #{} cat (set-path-changes (:tokens-lib data) change)))

      ;; A new editor operation needs a policy before it can survive
      ;; an intervening change. Never infer independence from an empty map.
      (add [] #{::unknown}))))

(defn track
  "Capture per-contribution targets before stacking can mix files or groups."
  [{:keys [contributions] :as entry} state]
  (if-let [{:keys [file-id file-vern redo-changes undo-changes]}
           (when (= 1 (count contributions)) (first contributions))]
    (let [vern           file-vern
          data           (get-in state [:files file-id :data])
          targets        (reduce (partial track-change data file-id vern)
                                 {} (concat redo-changes undo-changes))
          tree-ops       (tree-effects data file-id vern redo-changes undo-changes)
          lib            (:tokens-lib data)
          token-steps    (undo-tokens/capture [file-id vern] lib redo-changes undo-changes)
          effects        (merge-with (partial merge-with into) tree-ops
                                     {:redo-changes (token-effects lib file-id vern redo-changes undo-changes)
                                      :undo-changes (token-effects lib file-id vern undo-changes redo-changes)}
                                     token-steps)]
      (cond-> entry
        (seq targets) (assoc :targets targets)
        (some seq (mapcat vals (vals effects))) (assoc :effects effects)))
    entry))

(defn combine
  [entry part]
  (cond-> entry
    (:targets part) (update :targets #(merge-with into % (:targets part)))
    (:effects part) (update :effects
                            (fn [effects]
                              (let [next (:effects part)]
                                {:redo-changes (merge-with into (:redo-changes effects) (:redo-changes next))
                                 :undo-changes (merge-with into (:undo-changes next) (:undo-changes effects))})))))

(defn- changed-keys
  [before after]
  (into #{} (filter #(not= (find before %) (find after %))) (concat (keys before) (keys after))))

(defn- changed-groups
  "Compare only objects named by history. Include derived copy overrides,
  but keep unrelated touched groups independent."
  [before after]
  (when-not (or (identical? before after) (= before after))
    (let [attrs (changed-keys before after)]
      (if (or (nil? before) (nil? after)
              (some attrs [:parent-id :frame-id :type :shape-ref :component-id :component-file]))
        #{::object}
        (cond-> (into #{} (map #(group-of after %)) attrs)
          (:applied-tokens attrs)
          (into (token-groups after (changed-keys (:applied-tokens before) (:applied-tokens after))))
          (:token-values attrs)
          (into (token-groups after (changed-keys (:token-values before) (:token-values after))))
          (:touched attrs)
          (into (changed-keys (zipmap (:touched before) (repeat true))
                              (zipmap (:touched after) (repeat true)))))))))

(defn- changed-tree?
  "A delete follows child links, not just the root's own attributes.
  Compare the live trees, stopping at the first difference or repeated ID."
  [before after id]
  (when-not (identical? before after)
    (loop [todo [id] seen #{}]
      (when-let [id (peek todo)]
        (if (contains? seen id)
          (recur (pop todo) seen)
          (let [old (get before id)]
            (if (not= old (get after id))
              true
              (recur (into (pop todo) (:shapes old)) (conj seen id)))))))))

(defn- token-value
  [lib [_ kind id token]]
  (when lib
    (case kind
      :order (mapv (juxt tokens/get-id tokens/get-name) (tokens/get-sets lib))
      :set (tokens/get-set lib id)
      :theme (tokens/get-theme lib id)
      :set-present (some? (tokens/get-set lib id))
      :theme-present (some? (tokens/get-theme lib id))
      :set-name (get-set-id lib id)
      :theme-name (tokens/get-id (tokens/get-theme-by-name lib id token))
      :token-name (some-> (tokens/get-set lib id) (tokens/get-token-by-name- token) tokens/get-id)
      :token (tokens/get-token lib id token))))

(defn- index-theme-references
  [lib]
  (when lib
    (reduce (fn [index {:keys [id sets]}]
              (reduce #(update %1 %2 (fnil conj #{}) id) index sets))
            {} (tokens/get-themes lib))))

(defn- token-target
  [lib references [_ kind key :as path]]
  (case kind
    :set-references (when-let [name (some-> lib (tokens/get-set key) tokens/get-name)]
                      (get @references name))
    :orphan-set-references (when-not (some-> lib (tokens/get-set-by-name key))
                             (get @references key))
    (token-value lib path)))

(defn- dated-record-path
  [{:keys [type id color typography]}]
  (case type
    (:add-component :mod-component :del-component :restore-component) [:components id]
    (:add-color :mod-color) [:colors (:id color)]
    (:add-typography :mod-typography) [:typographies (:id typography)]
    nil))

(def ^:private set-clock-budget 1024)

(defn- renames-or-deletes-set?
  [name attrs]
  (or (nil? attrs)
      (and (string? (:name attrs))
           (not= name (tokens/normalize-set-name (:name attrs))))))

(defn make-set-clock-capture
  "Observe the actual candidate just before each redo. Keep only IDs and
  the old name, with one scan budget for the whole commit."
  [context changes]
  (when (and context (some #(= :set-token-set (:type %)) changes))
    (let [budget  (volatile! set-clock-budget)
          ordinal (volatile! -1)
          edits   (volatile! [])]
      {:observe
       (fn [{:keys [tokens-lib]} {:keys [type id attrs]}]
         (when (and (= type :set-token-set) (pos? @budget))
           (vswap! ordinal inc)
           (vswap! budget dec)
           (when-let [name (some-> tokens-lib (tokens/get-set id) tokens/get-name)]
             (when (renames-or-deletes-set? name attrs)
               (let [themes (into [] (take (inc @budget)) (tokens/get-themes tokens-lib))]
                 (if (<= (count themes) @budget)
                   (let [theme-ids (into #{}
                                         (comp (filter #(contains? (:sets %) name)) (map :id))
                                         themes)]
                     (vswap! budget - (count themes))
                     (when (seq theme-ids)
                       (vswap! edits conj {:ordinal @ordinal :id id :name name :theme-ids theme-ids})))
                   (vreset! budget 0))))))
         true)
       :get-evidence
       (fn []
         (when (seq @edits)
           (assoc context :edits @edits)))})))

(defn get-captured-theme-ids
  "Read only bounded evidence tied to its original set operations."
  [edits changes]
  (when (and (vector? edits) (<= 1 (count edits) set-clock-budget))
    (let [sets   (into [] (comp (filter #(= :set-token-set (:type %))) (take set-clock-budget)) changes)
          valid? (fn [edit]
                   (when (map? edit)
                     (let [{:keys [ordinal id name theme-ids]} edit]
                       (when (and (nat-int? ordinal) (uuid? id) (string? name) (seq name)
                                  (set? theme-ids) (<= 1 (count theme-ids) set-clock-budget)
                                  (every? uuid? theme-ids))
                         (let [change (get sets ordinal)]
                           (and (= id (:id change))
                                (renames-or-deletes-set? name (:attrs change))))))))]
      (when (and (every? valid? edits)
                 (apply < -1 (map :ordinal edits))
                 (<= (transduce (map (comp count :theme-ids)) + 0 edits) set-clock-budget))
        (into #{} (mapcat :theme-ids) edits)))))

(defn set-clock-interference?
  "A library write may change the old set name or its theme memberships.
  Treat a whole-library projection, or a change we cannot classify, as
  interference rather than deriving membership from the optimistic model."
  [changes]
  (or (not (vector? changes))
      (not-every? cpc/valid-change? changes)
      (cpc/tokens-lib-changed? changes)))

(defn get-resource-clock-paths
  "Identify writes that date a resource without having to infer a deferred
  component touch or compare the state before applying a component edit."
  [commits]
  (into #{}
        (comp (mapcat :redo-changes)
              (keep (fn [{:keys [type modified-at skip-undelete?] :as change}]
                      (case type
                        :mod-component (when (some? modified-at) (dated-record-path change))
                        :del-component (when-not skip-undelete? (dated-record-path change))
                        (dated-record-path change)))))
        commits))

(defn received-token-clocks
  "Scope the reception time to token definitions affected by the accepted
  edit. The full read must still match every other field of each record."
  [commits theme-paths date]
  (into (zipmap theme-paths (repeat date))
        (mapcat (fn [{:keys [type set-id] :as change}]
                  (when (#{:set-token-set :set-token-theme :set-token} type)
                    (cond-> [[(definition-path change) date]]
                      set-id (conj [[:tokens-lib :set set-id] date])))))
        (mapcat :redo-changes commits)))

(defn confirmed-clocks
  "Keep only the generated dates for definitions addressed by the
  confirmed commits. A resolved effect can also contain unrelated repairs."
  [commits theme-paths changes]
  (let [dates (reduce (fn [dates {:keys [type section id op value remove] assigned :set}]
                        (let [path [section id]]
                          (if (and (= :patch-entry type) (#{:components :colors :typographies} section))
                            (case op
                              (:create :replace) (assoc dates path (:modified-at value))
                              :delete (dissoc dates path)
                              :modify (cond
                                        (contains? assigned :modified-at) (assoc dates path (:modified-at assigned))
                                        (some #{:modified-at} remove) (dissoc dates path)
                                        :else dates)
                              dates)
                            dates)))
                      {} changes)
        lib   (some-> (some undo-tokens/get-library-patch (rseq changes)) second)]
    (reduce
     (fn [result {:keys [type set-id] :as change}]
       (if (#{:set-token-set :set-token-theme :set-token} type)
         (if (tokens/tokens-lib? lib)
           (let [path        (definition-path change)
                 date        (tokens/get-modified-at (token-value lib path))
                 parent-date (when set-id (tokens/get-modified-at (tokens/get-set lib set-id)))]
             (cond-> result
               date (assoc path date)
               parent-date (assoc [:tokens-lib :set set-id] parent-date)))
           result)
         (let [path (dated-record-path change)]
           (if-let [date (get dates path)]
             (assoc result path date)
             result))))
     (if (tokens/tokens-lib? lib)
       (into {} (keep (fn [path]
                        (when-let [date (tokens/get-modified-at (token-value lib path))]
                          [path date])))
             theme-paths)
       {})
     (mapcat :redo-changes commits))))

(defn- same-except-clock?
  [clocks path old new]
  (when-let [date (get clocks path)]
    (when (and old new)
      (let [old (assoc (datafy old) :modified-at date)
            new (datafy new)]
        (if (= :set (second path))
          ;; One save can change both the set and its tokens.
          (and (= (dissoc old :tokens) (dissoc new :tokens))
               (= (keys (:tokens old)) (keys (:tokens new)))
               (every? (fn [[name token]]
                         (let [next-token (get-in new [:tokens name])]
                           (or (= token next-token)
                               (same-except-clock? clocks [:tokens-lib :token (:id old) (:id token)]
                                                   token next-token))))
                       (:tokens old)))
          (= old new))))))

(defn- changed-target
  [before after path groups clocks [old-references new-references]]
  (let [old (get-in before path)
        new (get-in after path)]
    (cond
      (::unknown groups) (when-not (patches/same-data? before after) #{::unknown})

      (and (= :tokens-lib (first path)) (next path))
      (when-not (identical? (:tokens-lib before) (:tokens-lib after))
        (let [old (token-target (:tokens-lib before) old-references path)
              new (token-target (:tokens-lib after) new-references path)]
          (when-not (or (= old new) (same-except-clock? clocks path old new))
            groups)))

      (and (= 4 (count path)) (= :objects (nth path 2)))
      (cond-> (changed-groups old new)
        (and (::tree groups)
             (changed-tree? (get-in before (pop path)) (get-in after (pop path)) (peek path)))
        ((fnil conj #{}) ::tree))

      (identical? old new) nil
      (same-except-clock? clocks path old new) nil
      (::value groups)
      (when-not (if (= 1 (count path))
                  (patches/same-data? (select-keys before path) (select-keys after path))
                  (= old new))
        #{::value})
      (= path [:pages]) (when (not= old new) #{::order})
      (or (nil? old) (nil? new)) #{::object}
      :else (when-let [fields (not-empty (changed-keys old new))]
              (conj fields ::entity)))))

(defn- overlap?
  [a b]
  (and (seq a) (seq b)
       (or (::object a) (::object b) (some a b))))

(defn- dependent?
  [targets affected]
  (some (fn [[[file-id vern path :as target] groups]]
          (or (overlap? groups (get affected target))
              (and (> (count path) 2)
                   (::object (get affected [file-id vern (subvec path 0 2)])))))
        targets))

(defn- get-creation-targets
  [contributions direction]
  (into #{}
        (mapcat (fn [{:keys [file-id file-vern] :as contribution}]
                  (keep (fn [{:keys [type id page] :as change}]
                          (when-let [path (case type
                                            :add-page [:pages-index (or id (:id page))]
                                            :add-obj (object-path change)
                                            nil)]
                            [file-id file-vern path]))
                        (direction contribution))))
        contributions))

(defn- dependent-entries
  "Visit entries in execution order. A skipped creation can leave a
  required target missing. A skipped move or unlink can leave content
  behind that a subsequent deletion must not remove."
  [entries indices direction removed groups cursor token-omissions]
  (reduce
   (fn [{:keys [affected vacates projected-names] :as acc} i]
     (let [{:keys [targets effects contributions] :as entry} (entries i)
           effect    (get effects direction)
           executes? (or (= direction :undo-changes) (> i cursor))
           upcoming  (when executes? effect)
           projected (when (seq projected-names) (into {} (filter (comp projected-names key)) targets))]
       (if (or (removed i) (some groups (get-provenance-groups entry)) (dependent? targets affected)
               (some #(not (and executes? (= % #{::exists}))) (vals projected))
               (some vacates (:deletes upcoming)))
         (let [creates (when executes? (get-creation-targets contributions direction))]
           (reduce-kv (fn [acc [id vern path :as target] fields]
                        (let [omitted? (= [direction [id vern]] (get token-omissions i))
                              set-slot (contains? (:set-slots upcoming) target)]
                          (cond
                            ;; Exact route and anchor bindings replace this order check.
                            (and omitted? (= path [:tokens-lib :order])) acc

                            ;; Leave pure theme reads to the directional binding check.
                            (and omitted? set-slot) (update acc :projected-names conj target)

                            (or (contains? creates target) set-slot)
                            (update-in acc [:affected target] (fnil conj #{}) ::object)

                            ;; The set still exists if only its undo was lost.
                            (and (not executes?) (contains? (:creates-sets effect) target)) acc

                            :else (if-let [writes (not-empty (disj fields ::exists))]
                                    (update-in acc [:affected target] (fnil into #{}) writes)
                                    acc))))
                      (-> acc
                          (update :removed conj i)
                          (update :vacates into (:vacates upcoming)))
                      targets))
         (cond-> acc
           (seq projected)
           (assoc-in [:return-reads i]
                     (reduce (fn [result [file-id vern [_ _ name]]]
                               (update result [file-id vern] (fnil conj #{}) name))
                             {} (keys projected)))))))
   {:removed removed :affected {} :vacates #{} :projected-names #{}} indices))

(defn- dependencies
  "An undo group connects both sides of the cursor, even across files."
  [entries unsafe cursor size get-cursor]
  (let [undo (cond->> (range cursor -1 -1) (< size (count entries)) (cons size))
        redo (range (inc cursor) size)]
    (loop [removed unsafe
           token-omissions {}]
      (let [groups (into #{} (mapcat get-provenance-groups) (map entries removed))
            undos  (dependent-entries entries undo :undo-changes removed groups cursor token-omissions)
            redos  (dependent-entries entries (range size) :redo-changes (:removed undos) groups cursor token-omissions)]
        (if (not= removed (:removed redos))
          (recur (:removed redos) token-omissions)
          ;; Do not test token reads against a prefix that group propagation
          ;; still has to change. Restart after finding the first new omission.
          (if-some [[i direction scope] (or (undo-tokens/first-unsafe entries undo :undo-changes removed get-cursor
                                                                      (:return-reads undos))
                                            (undo-tokens/first-unsafe entries redo :redo-changes removed get-cursor
                                                                      (:return-reads redos)))]
            (recur (conj removed i) (assoc token-omissions i [direction scope]))
            removed))))))

(defn- repair-inverse
  "Only an exact, single pending leaf write can take its old value from
  the newly installed predecessor. Never rewrite a saved action or copy."
  [{:keys [contributions] :as entry} file-id vern pending before after]
  (let [{:keys [undo-changes redo-changes undo-group] :as contribution} (first contributions)
        change (first undo-changes)
        op     (first (:operations change))
        attr   (:attr op)
        old    (get-in before (object-path change))
        shape  (get-in after (object-path change))
        field  [(:page-id change) (:id change) attr]]
    (when (and (= 1 (count contributions) (count undo-changes) (count (:operations change)))
               (= file-id (:file-id contribution)) (= vern (:file-vern contribution))
               (= undo-changes (:undo-changes entry))
               (= redo-changes (:redo-changes entry))
               (= :set (:type op)) (contains? #{:strokes :fills :opacity :name} attr)
               (= #{attr} (changed-keys old shape))
               (some? (get shape attr)) (not (:shape-ref shape))
               (= 1 (count pending))
               (let [commit (first pending)]
                 ;; The queue entry can store the scope outside the commit.
                 (and (= file-id (get commit :file-id file-id))
                      (= vern (get commit :file-vern vern))
                      (= undo-group (:undo-group commit))
                      (= redo-changes (:redo-changes commit))
                      (= undo-changes (:undo-changes commit))
                      (= {field (:val op)} (get-in commit [:replay-proof :before])))))
      (let [inverse (assoc-in undo-changes [0 :operations 0 :val] (get shape attr))]
        (-> entry
            (assoc :undo-changes inverse)
            (assoc-in [:contributions 0 :undo-changes] inverse))))))

(defn reconcile
  "Review both sides of the cursor and the open transaction. Publish the
  filtered history only with a successful installation of the same vern."
  [{:keys [items index transaction] :as undo} file-id vern before after pending & [{:keys [clocks unproved files]}]]
  (let [entries    (cond-> (vec items) transaction (conj transaction))
        references [(delay (index-theme-references (:tokens-lib before)))
                    (delay (index-theme-references (:tokens-lib after)))]
        unknown    (reduce (partial track-change before file-id vern) {} unproved)
        changes    (into {}
                         (keep (fn [[[id version path :as target] fields]]
                                 (when (and (= id file-id) (= version vern))
                                   (when-let [groups (not-empty
                                                      (into (disj (get unknown target #{}) ::exists)
                                                            (changed-target before after path fields clocks references)))]
                                     [target groups]))))
                         (reduce #(merge-with into %1 (:targets %2)) {} entries))
        unsafe     (into #{} (filter #(dependent? (:targets (entries %)) changes))
                         (range (count entries)))]
    (if (empty? unsafe)
      undo
      (let [cursor   (or index (dec (count items)))
            fixed    (into {}
                           (keep (fn [i]
                                   (when (or (<= i cursor) (= i (count items)))
                                     (when-let [entry (repair-inverse (entries i) file-id vern pending before after)]
                                       [i entry]))))
                           unsafe)
            current  (delay (undo-tokens/cursor-view (:tokens-lib after) pending))
            get-cursor (fn [[id version :as scope]]
                         (if (= scope [file-id vern])
                           @current
                           (when-let [file (get files id)]
                             (when (= version (:vern file))
                               (undo-tokens/cursor-view (get-in file [:data :tokens-lib]) [])))))
            removed  (dependencies entries (set/difference unsafe (set (keys fixed)))
                                   cursor (count items) get-cursor)
            undo     (cond-> undo
                       (seq fixed)
                       (assoc :items (reduce-kv (fn [items i entry]
                                                  (cond-> items (< i (count items)) (assoc i entry)))
                                                (vec items) fixed))
                       (get fixed (count items))
                       (assoc :transaction (get fixed (count items))))]
        (remove-entries undo entries removed)))))
