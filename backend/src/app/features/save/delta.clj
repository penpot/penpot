;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.save.delta
  "Net effects of one application of the complete redo, not a validity proof."
  (:require
   [app.common.time :as ct]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.util.pointer-map :as pmap])
  (:import
   clojure.lang.ExceptionInfo
   clojure.lang.PersistentArrayMap
   clojure.lang.PersistentHashMap
   clojure.lang.PersistentHashSet))

(def ^:private absent (Object.))

(def limits
  "Limits shared by the detector and the selector for one attempt."
  {:changes 1024 :operations 32 :entries 100000 :candidates 1024 :depth 64})

(defn- delegate
  [reason]
  (throw (ex-info "Cannot establish the complete save delta" {::ordinary reason})))

(defn- charge
  [budget n]
  (when (neg? (vswap! budget - n))
    (delegate :entry-limit)))

(defn- plain-map?
  [v]
  (or (instance? PersistentArrayMap v) (instance? PersistentHashMap v)))

(defn- check-changes
  [changes]
  (when-not (and (vector? changes) (<= 1 (count changes) (:changes limits)))
    (delegate :change-limit))
  (doseq [change changes]
    (when-not (and (plain-map? change) (keyword? (:type change)))
      (delegate :representation))
    (case (:type change)
      :mod-obj
      (let [ops (:operations change)]
        (when-not (and (vector? ops) (<= 1 (count ops) (:operations limits)))
          (delegate :operation-limit)))

      (:add-page :del-page :add-component :del-component :restore-component :purge-component)
      (delegate :lifecycle)

      nil)))

(defn- same-value?
  "Never use collection equality, even inside an attribute. It can hide
  representation changes, force lazy values or bypass the work limit."
  [budget depth a b]
  (cond
    (identical? a b) true
    (not (identical? (class a) (class b))) false
    (or (keyword? a) (uuid? a) (string? a) (boolean? a) (number? a) (ct/inst? a))
    (.equals ^Object a b)

    (or (plain-map? a) (record? a) (vector? a) (instance? PersistentHashSet a))
    (do
      (when (>= depth (:depth limits))
        (delegate :depth-limit))
      (charge budget (+ (count a) (count b)))
      (and (= (count a) (count b))
           (cond
             (vector? a)
             (every? true? (map #(same-value? budget (inc depth) %1 %2) a b))

             (set? a)
             (every? #(and (keyword? %) (contains? b %)) a)

             :else
             (every? (fn [[k v]]
                       (and (or (keyword? k) (string? k) (uuid? k))
                            (same-value? budget (inc depth) v (get b k absent))))
                     a))))

    ;; Unknown values are never evidence of equality.
    :else false))

(defn- changed-fields
  [budget before after excluded]
  (charge budget (+ (count before) (count after)))
  (letfn [(check-key [k]
            (when-not (keyword? k)
              (delegate :representation)))
          (old-field [fields k v]
            (check-key k)
            (if (or (excluded k) (same-value? budget 0 v (get after k absent)))
              fields
              (conj fields k)))
          (new-field [fields k _]
            (check-key k)
            (if (or (excluded k) (contains? before k)) fields (conj fields k)))]
    (reduce-kv new-field (reduce-kv old-field #{} before) after)))

(defn compacted-entries-match?
  "Check persisted Transit entries against the validated values, including
  writes with no net change. When a persisted page was captured, use its cold
  map from the exact blob; otherwise use the compacted map."
  ([data effect]
   (compacted-entries-match? data effect nil))
  ([data {:keys [pages inspected]} encoded-pages]
   (let [budget (volatile! (- (:entries limits) inspected))]
     (try
       (every?
        (fn [[id {:keys [added modified unchanged]}]]
          (let [objects (get-in data [:pages-index id :objects])
                stored  (get encoded-pages id objects)]
            (when-not (identical? objects stored)
              (charge budget (+ (count objects) (count stored)))
              (when-not (= (keys objects) (keys stored))
                (delegate :representation)))
            (every? (fn [id]
                      (and (contains? stored id)
                           (same-value? budget 0 (get objects id)
                                        (omap/get-encoded-entry-value stored id))))
                    (concat added (keys modified) unchanged))))
        pages)
       (catch ExceptionInfo cause
         (if (::ordinary (ex-data cause)) false (throw cause)))))))

(defn- check-owner
  [owner pointer]
  (when-not (and (uuid? (pmap/get-id pointer))
                 (plain-map? (meta pointer))
                 (= owner (:file-id (meta pointer))))
    (delegate :pointer)))

(defn- get-branch
  "Only dereference already loaded replacements. A modified pointer may
  retain its id across several writes, so compare its content regardless."
  [budget owner before after]
  (cond
    (and (plain-map? before) (plain-map? after))
    [before after]

    (and (pmap/pointer-map? before) (pmap/pointer-map? after))
    (do
      (check-owner owner before)
      (check-owner owner after)
      (when-not (and (pmap/loaded? before) (pmap/loaded? after) (pmap/modified? after)
                     (ct/inst? (:created-at (meta before))) (ct/inst? (:created-at (meta after)))
                     (empty? (changed-fields budget (meta before) (meta after) #{:created-at}))
                     (plain-map? @before) (plain-map? @after))
        (delegate :pointer))
      [@before @after])

    :else (delegate :representation)))

(defn- compare-index
  "Equal counts alone do not rule out key replacement."
  [budget before after initial compare-entry]
  (when-not (and (plain-map? before) (plain-map? after))
    (delegate :representation))
  (when-not (= (count before) (count after))
    (delegate :lifecycle))
  (charge budget (+ (count before) (count after)))
  (reduce-kv (fn [result id old]
               (when-not (uuid? id)
                 (delegate :representation))
               (let [new (get after id absent)]
                 (when (identical? absent new)
                   (delegate :lifecycle))
                 (compare-entry result id old new)))
             initial before))

(defn- component-delta
  [budget owner before after]
  (if (identical? before after)
    (do
      (when (pmap/pointer-map? before)
        (check-owner owner before))
      {})
    (let [[a b] (get-branch budget owner before after)]
      (compare-index
       budget a b {}
       (fn [result id old new]
         (when-not (and (plain-map? old) (plain-map? new) (= id (:id old) (:id new)))
           (delegate :component))
         (if (identical? old new)
           result
           (let [fields (changed-fields budget old new #{})]
             (when (contains? fields :deleted)
               (delegate :lifecycle))
             (if (seq fields) (assoc result id fields) result))))))))

(defn- compare-shape
  [budget result id {:keys [before after] :as entry}]
  (when-not (and (or (not (contains? entry :before)) (and (cts/shape? before) (= id (:id before))))
                 (or (not (contains? entry :after)) (and (cts/shape? after) (= id (:id after)))))
    (delegate :shape))
  (if (and before after)
    (let [fields (changed-fields budget before after #{})]
      (if (seq fields)
        (assoc-in result [:modified id] fields)
        (update result :unchanged conj id)))
    (let [shape (or before after)]
      (charge budget (count shape))
      (when-not (every? keyword? (keys shape))
        (delegate :representation))
      (update result (if before :removed :added) conj id))))

(defn- page-delta
  [budget owner id old new remaining]
  (let [[a b] (get-branch budget owner old new)]
    (when-not (and (= id (:id a) (:id b))
                   (omap/objects-map? (:objects a)) (omap/objects-map? (:objects b)))
      (delegate :page))
    (let [fields (changed-fields budget a b #{:objects})
          scan   (omap/get-entry-candidates (:objects a) (:objects b) @budget remaining)]
      (when-let [reason (:reason scan)]
        (delegate reason))
      (charge budget (:inspected scan))
      (reduce-kv (partial compare-shape budget)
                 {:fields fields :added #{} :removed #{} :modified {} :unchanged #{}
                  :candidates (count (:candidates scan))}
                 (:candidates scan)))))

(defn- compare-page
  [budget owner max-candidates result id old new]
  (if (identical? old new)
    (do
      (when (pmap/pointer-map? old)
        (check-owner owner old))
      result)
    (let [diff (page-delta budget owner id old new (- max-candidates (:candidates result)))]
      (-> result
          (assoc-in [:pages id] diff)
          (update :candidates + (:candidates diff))))))

(defn detect-batch
  "Compare file data before and after process-changes and without-nils.
  Changes bound admission, never the set of writes. Both limits apply to
  the whole attempt; :inspected includes nested container entries.
  Return only :ordinary and a reason on delegation. Read errors propagate."
  ([before after changes]
   (detect-batch before after changes {}))
  ([before after changes {:keys [max-entries max-candidates]
                          :or {max-entries (:entries limits) max-candidates (:candidates limits)}}]
   (try
     (check-changes changes)
     (when-not (and (plain-map? before) (plain-map? after)
                    (uuid? (:id before)) (= (:id before) (:id after))
                    (= (contains? before :components) (contains? after :components)))
       (delegate :scope))
     (let [owner      (:id before)
           budget     (volatile! max-entries)
           fields     (changed-fields budget before after #{:pages-index :components})
           components (component-delta budget owner (:components before) (:components after))
           result     (compare-index budget (:pages-index before) (:pages-index after)
                                     {:pages {} :candidates 0}
                                     (partial compare-page budget owner max-candidates))]
       (assoc result :mode :delta :file fields :components components
              :inspected (- max-entries @budget)))
     (catch ExceptionInfo cause
       (if-let [reason (::ordinary (ex-data cause))]
         {:mode :ordinary :reason reason}
         (throw cause))))))
