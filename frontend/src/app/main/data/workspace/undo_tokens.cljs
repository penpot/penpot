;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.undo-tokens
  "Set identity evidence for replay after a skipped library replacement."
  (:require
   [app.common.types.tokens-lib :as tokens]
   [clojure.datafy :refer [datafy]]))

(def path-change-types
  #{:move-token-set :move-token-set-group :rename-token-set-group})

(defn get-paths
  [{:keys [type from-path to-path set-group-path set-group-fname]}]
  (if (= :rename-token-set-group type)
    [set-group-path (tokens/replace-last-path-name set-group-path set-group-fname)]
    [from-path to-path]))

(defn- library-view [lib]
  {:lib lib :slots {}})

(defn- get-slot
  [{:keys [lib slots]} name]
  (if-some [entry (find slots name)]
    (val entry)
    (some-> lib (tokens/get-set-by-name name))))

(defn- get-id [definition]
  (if (map? definition) (:id definition) (some-> definition tokens/get-id)))

(defn- get-name-for-id
  [{:keys [lib slots] :as view} id hints]
  (or (some (fn [[name definition]] (when (= id (get-id definition)) name)) slots)
      (some #(when (= id (get-id (get-slot view %))) %) hints)
      (when-let [name (some-> (when (and lib (nil? hints)) (tokens/get-set lib id)) tokens/get-name)]
        (when-not (contains? slots name) name))))

(defn- under-path?
  [path name]
  (let [full (tokens/split-set-name name)
        size (count path)]
    (and (< size (count full)) (= path (subvec full 0 size)))))

(defn- get-members
  [{:keys [lib slots]} path]
  (let [original (if lib
                   (into {} (map (juxt tokens/get-name identity)) (tokens/get-sets-at-path lib path))
                   {})]
    (reduce-kv (fn [members name definition]
                 (if (under-path? path name)
                   (if definition (assoc members name definition) (dissoc members name))
                   members))
               original slots)))

(defn- get-path-slots
  [view group? path]
  (if group?
    (get-members view path)
    (let [name (tokens/join-set-path path)]
      {name (get-slot view name)})))

(defn- ids-by-name [slots]
  (update-vals slots get-id))

(defn- path-step
  [view {:keys [type before-path before-group] :as change}]
  (let [[from to] (get-paths change)
        group? (not= type :move-token-set)
        source (get-path-slots view group? from)
        moved  (into {} (keep (fn [[name definition]]
                                (when definition
                                  (let [suffix (subvec (tokens/split-set-name name) (count from))]
                                    [(tokens/join-set-path (into to suffix)) definition]))))
                     source)
        target (if group?
                 (get-members view to)
                 (into {} (map (fn [name] [name (get-slot view name)])) (keys moved)))
        vacated (if (= type :move-token-set-group) (concat (keys source) (keys target)) (keys source))
        anchor (when before-path (get-path-slots view before-group before-path))
        writes (when (and (not= from to) (seq moved))
                 (into (zipmap vacated (repeat nil)) moved))]
    {:reads [(ids-by-name source) (ids-by-name target) (ids-by-name anchor)]
     :writes writes}))

(defn- set-step
  [view {:keys [id attrs]} hints]
  (let [from   (get-name-for-id view id hints)
        to     (some-> (:name attrs) tokens/normalize-set-name)
        rename (and from to (not= from to))]
    {:reads [from (when to (get-id (get-slot view to)))]
     :rename rename
     :writes (cond-> {}
               (and from (not= from to)) (assoc from nil)
               to (assoc to attrs))}))

(defn- apply-step
  [view {:keys [type tokens-lib id set-id token-id]} {:keys [writes token-slots unproved]}]
  (case type
    :set-tokens-lib (library-view tokens-lib)
    :set-token (cond-> (update view :uncertain-content (fnil conj #{}) set-id)
                 (seq token-slots) (update-in [:token-slots set-id] (fnil into {}) token-slots)
                 unproved (update-in [:uncertain-tokens set-id] (fnil conj #{}) token-id))
    :set-token-set (-> view
                       (update :slots into writes)
                       (update :token-slots dissoc id)
                       (update :uncertain-tokens dissoc id)
                       (update :uncertain-content disj id))
    (update view :slots into writes)))

(defn- theme-reads
  [view attrs]
  (into {} (map (fn [name] [name (get-id (get-slot view name))]))
        (map tokens/normalize-set-name (:sets attrs))))

(defn- describe-step
  [view {:keys [type attrs] :as change} names]
  (cond
    (path-change-types type) (path-step view change)
    (= type :set-token-set) (set-step view change names)
    (= type :set-token-theme) {:reads (theme-reads view attrs)}
    :else {}))

(defn- record-steps
  [initial steps names]
  (reduce (fn [[view recorded] {:keys [id] :as change}]
            (let [step (describe-step view change (get names id))]
              [(apply-step view change step)
               (conj recorded (assoc (dissoc step :writes) :change change))]))
          [initial []] steps))

(def ^:private evidence-types
  (into path-change-types #{:set-tokens-lib :set-token-set :set-token-theme :set-token}))

(defn- get-names-by-id
  [changes]
  (reduce (fn [names {:keys [type id attrs]}]
            (if (= type :set-token-set)
              (update names id (fnil into #{}) (some-> (:name attrs) tokens/normalize-set-name vector))
              names))
          {} changes))

(defn capture
  "Record directional reads at their original point of execution. Undo
  starts at the installed commit; its steps recover the redo predecessor."
  [scope lib redo undo]
  (let [redo (filter #(evidence-types (:type %)) redo)
        undo (filter #(evidence-types (:type %)) undo)]
    (when (or (seq redo) (seq undo))
      (let [names (get-names-by-id (concat undo redo))
            [before undo] (record-steps (library-view lib) undo names)
            [_ redo] (record-steps before redo names)]
        {:undo-changes {:token-steps (mapv #(assoc % :scope scope) undo)}
         :redo-changes {:token-steps (mapv #(assoc % :scope scope) redo)}}))))

(defn- get-content
  [definition]
  (when definition
    (let [{:keys [description tokens]} (datafy definition)]
      [(or description "") (keys tokens) tokens])))

(defn- get-tokens
  [definition]
  (if (map? definition)
    (:tokens definition)
    (some-> definition tokens/get-tokens-)))

(defn- get-token-at-id
  [base slots id name]
  (let [at-name (fn [name] (get slots name (get base name)))
        hint    (at-name name)]
    (or (when (= id (:id hint)) hint)
        (some #(when (= id (:id %)) %) (vals slots))
        (some (fn [[name token]]
                (when (and (= id (:id token)) (not (contains? slots name)))
                  token))
              base))))

(defn- token-step
  [view {:keys [set-id token-id attrs]}]
  (let [name      (get-name-for-id view set-id nil)
        base      (some->> name (get-slot view) get-tokens)
        slots     (get-in view [:token-slots set-id])
        previous  (get-token-at-id base slots token-id (:name attrs))
        next      (when attrs (merge previous attrs))
        to        (:name next)
        occupant  (when to (get slots to (get base to)))
        from      (:name previous)
        unproved  (or (contains? (get-in view [:uncertain-tokens set-id]) token-id)
                      (and next (or (not= token-id (:id next))
                                    (nil? to)
                                    (and occupant (not= token-id (:id occupant))))))]
    {:reads [(some? name) (some-> previous (dissoc :modified-at)) (:id occupant)]
     ;; Do not infer a definition from a write with an unresolved identity.
     :unproved unproved
     :token-slots (when name
                    (cond-> {}
                      (and from (not= from to)) (assoc from nil)
                      to (assoc to (if unproved ::unknown next))))}))

(defn- describe-replay-step
  [view {:keys [type] :as change}]
  (if (= type :set-token)
    (token-step view change)
    (describe-step view change nil)))

(defn- safe-step?
  [view {:keys [type id attrs]} expected actual]
  (and (not (:unproved expected))
       (not (:unproved actual))
       (= (:reads expected) (:reads actual))
       (or (not (and (= type :set-token-set) (:rename expected)))
           (and (not (contains? (:uncertain-content view) id))
                (= (get-content attrs) (get-content (get-slot view (first (:reads actual)))))))))

(defn get-library-patch
  "A map entry distinguishes a replacement with nil from no library write."
  [{:keys [type remove remove-nil] assigned :set}]
  (when (= :patch-data type)
    (or (find assigned :tokens-lib)
        (when (or (some #{:tokens-lib} remove) (some #{:tokens-lib} remove-nil))
          [:tokens-lib nil]))))

(defn cursor-view
  "Start at the incoming file and account for pending token changes, without
  applying file changes or installing this view in workspace state."
  [lib pending]
  (reduce (fn [view {:keys [type] :as change}]
            (if (evidence-types type)
              (apply-step view change (describe-replay-step view change))
              (if-let [[_ lib] (get-library-patch change)]
                (library-view lib)
                view)))
          (library-view lib) (mapcat :redo-changes pending)))

(defn- advance
  [{:keys [original remaining]} {:keys [change] :as expected} skip?]
  (let [type  (:type change)
        swap? (= :set-tokens-lib type)
        step  (when original (describe-replay-step original change))]
    (if skip?
      {:original (cond
                   swap? (library-view (:tokens-lib change))
                   original (apply-step original change step))
       :remaining remaining}
      (let [actual (describe-replay-step remaining change)
            ;; A group inverse can include members that were already at the
            ;; destination. Prefer the exact lineage from the skipped swap.
            reads  (if (and original (or (path-change-types type) (= type :set-token))) step expected)]
        (when (or (not original)
                  swap?
                  (and (or (not (:unknown remaining)) (empty? (:reads reads)))
                       (safe-step? remaining change reads actual)))
          {:original (when (and original (not swap?)) (apply-step original change step))
           :remaining (apply-step remaining change actual)})))))

(defn- get-unsafe-return-scope
  "Check the full theme definition when a deferred read selects a return
  step. Project only binding changes and never publish that projection."
  [views steps deferred]
  (loop [views views
         steps (seq steps)]
    (when-let [{:keys [scope change reads]} (first steps)]
      (let [view  (get-in views [scope :remaining])
            names (get deferred scope)
            type  (:type change)]
        (cond
          (not (seq names)) (recur views (next steps))

          (= type :set-token-theme)
          (if (and (some names (keys reads))
                   (or (nil? view) (:unknown view)
                       (some (fn [[name id]]
                               (not= id (get-id (get-slot view name))))
                             reads)))
            scope
            (recur views (next steps)))

          (or (path-change-types type) (#{:set-tokens-lib :set-token-set} type))
          (recur (assoc-in views [scope :remaining] (apply-step view change (describe-step view change nil)))
                 (next steps))

          :else (recur views (next steps)))))))

(defn first-unsafe
  "Find the first entry that needs evidence lost to an earlier omission.
  The original reads are recorded per operation, including those after
  actions that will not run. Commit the sparse view only for a kept entry."
  [entries indices direction removed get-cursor return-reads]
  (let [opposite (if (= direction :redo-changes) :undo-changes :redo-changes)
        steps (fn [i] (get-in (entries i) [:effects direction :token-steps]))
        scopes (into #{}
                     (comp (filter #(= :set-tokens-lib (get-in % [:change :type]))) (map :scope))
                     (mapcat steps (filter removed indices)))]
    (when (seq scopes)
      (let [views (reduce
                   (fn [views i]
                     (let [skip? (contains? removed i)
                           next  (reduce
                                  (fn [views {:keys [scope] :as step}]
                                    (if (scopes scope)
                                      (if-let [next (advance (get views scope) step skip?)]
                                        (assoc views scope next)
                                        (reduced [i direction scope]))
                                      views))
                                  views (steps i))]
                       (if (vector? next)
                         (reduced next)
                         ;; A history jump can land on any surviving entry.
                         ;; Stacked contributions share a single return vector.
                         (if-let [scope (when-let [deferred (get return-reads i)]
                                          (get-unsafe-return-scope next
                                                                   (get-in (entries i) [:effects opposite :token-steps])
                                                                   deferred))]
                           (reduced [i direction scope])
                           next))))
                   (into {} (map (fn [scope]
                                   [scope {:remaining (or (get-cursor scope)
                                                          (assoc (library-view nil) :unknown true))}])) scopes)
                   indices)]
        (when (vector? views) views)))))
