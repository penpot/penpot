;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-delta
  "Development-only comparison of two file data maps from the same attempt.
  A delta describes effects. It does not certify either version as valid."
  (:require
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.util.pointer-map :as pmap]
   [clojure.core.protocols :as cp])
  (:import
   clojure.lang.PersistentArrayMap
   clojure.lang.PersistentHashMap))

(def ^:private absent (Object.))

(defn- plain-map?
  [v]
  (or (instance? PersistentArrayMap v) (instance? PersistentHashMap v)))

(defn- shared-except?
  "Do not compare or realize any values outside the one permitted branch."
  [a b branch]
  (and (plain-map? a) (plain-map? b)
       (= (count a) (count b))
       (contains? a branch) (contains? b branch)
       (reduce-kv (fn [_ k v]
                    (if (or (= k branch) (identical? v (get b k absent)))
                      true
                      (reduced false)))
                  true a)))

(defn- get-branch
  [file-id left right]
  (cond
    (and (plain-map? left) (plain-map? right))
    [left right]

    ;; Never load a pointer or rely on equality of its fragment ID.
    (and (pmap/pointer-map? left) (pmap/pointer-map? right)
         (pmap/loaded? left) (pmap/loaded? right)
         (uuid? file-id)
         (= file-id (:file-id (meta left)) (:file-id (meta right)))
         (shared-except? (meta left) (meta right) :created-at)
         (or (identical? left right) (pmap/modified? right)))
    [@left @right]))

(defn component-touch?
  "Only the timestamp of the declared live main may differ. The container
  schema checks this field with ct/inst?; no other component may be rebuilt."
  [before after page-id main-id component-id]
  (when-let [[left right] (get-branch (:id before) (:components before) (:components after))]
    (let [old (get left component-id)
          new (get right component-id)]
      (and (uuid? component-id) (= component-id (:id old))
           (not (:deleted old)) (= main-id (:main-instance-id old))
           (= page-id (:main-instance-page old))
           (shared-except? left right component-id)
           (ct/inst? (:modified-at new))
           (shared-except? (assoc old :modified-at nil) new :modified-at)))))

(defn- get-pages
  [before after page-id]
  (when (and (uuid? page-id)
             (shared-except? before after :pages-index)
             (shared-except? (:pages-index before) (:pages-index after) page-id))
    (get-branch (:id before) (get-in before [:pages-index page-id]) (get-in after [:pages-index page-id]))))

(defn- get-shape
  "Decode a cold candidate directly. Looking it up through ObjectsMap would
  warm the caller's cache. Pending entries have no encoded fallback."
  [{:keys [data cache]} id]
  (let [shape (or (get cache id)
                  (when-let [raw (get data id)]
                    (try
                      (transit/decode-str raw)
                      (catch RuntimeException _ nil))))]
    (when (and (cts/shape? shape) (= id (:id shape)))
      shape)))

(defn- same-value?
  "Clojure equality alone can hide a vector replaced by a list inside an
  attribute. Only descend into non-shared candidate values."
  [a b]
  (cond
    (identical? a b) true
    (not= (class a) (class b)) false
    (or (pmap/pointer-map? a) (omap/objects-map? a)) false
    (map? a) (and (= (count a) (count b))
                  (every? (fn [[k v]] (and (not (coll? k)) (same-value? v (get b k absent)))) a))
    (vector? a) (and (= (count a) (count b))
                     (every? true? (map same-value? a b)))
    (set? a) (and (every? keyword? a) (= a b))
    (coll? a) false
    :else (= a b)))

(defn- changed-attrs
  [left right]
  (into #{}
        (comp (distinct)
              (remove #(same-value? (get left % absent) (get right % absent))))
        (concat (keys left) (keys right))))

(defn- candidate
  [result limit id left right]
  (if (>= (:candidates result) limit)
    (reduced {:mode :full :reason :candidate-limit})
    (let [a      (when left (get-shape left id))
          b      (when right (get-shape right id))
          result (update result :candidates inc)]
      (cond
        (or (and left (nil? a)) (and right (nil? b)))
        (reduced {:mode :full :reason :invalid-shape})

        (nil? left)  (update result :added conj id)
        (nil? right) (update result :removed conj id)
        :else
        (let [attrs (changed-attrs a b)]
          (if (seq attrs)
            (assoc-in result [:modified id] attrs)
            (update result :unchanged (fnil conj #{}) id)))))))

(defn- same-entry?
  [left right id raw current]
  ;; On this JVM, assoc clears the string and compact allocates a new one
  ;; (transit/bytes->str). A newly cached value with the original string
  ;; object therefore came from a read. Equal text alone is not enough.
  (and (some? raw) (= raw current)
       (let [old (get (:cache left) id)
             new (get (:cache right) id)]
         (and (or (identical? old new)
                  (and (nil? old) (identical? raw current)))
              (or (nil? new)
                  (and (cts/shape? new) (= id (:id new))))))))

(defn- scan
  [left right n limit]
  (let [a       (:data left)
        b       (:data right)
        initial {:mode :delta :inspected n :candidates 0 :added #{} :removed #{} :modified {}}
        invalid {:mode :full :reason :representation}]
    (letfn [(compare-old [result id raw]
              (let [current (get b id absent)]
                (cond
                  (not (and (uuid? id) (or (nil? raw) (string? raw)))) (reduced invalid)
                  (identical? current absent) (candidate result limit id left nil)
                  (not (or (nil? current) (string? current))) (reduced invalid)
                  (same-entry? left right id raw current) result
                  :else (candidate result limit id left right))))
            (find-new [result id raw]
              (cond
                (contains? a id) result
                (and (uuid? id) (or (nil? raw) (string? raw))) (candidate result limit id nil right)
                :else (reduced invalid)))]
      (let [result (reduce-kv compare-old initial a)]
        (if (= :full (:mode result))
          result
          (reduce-kv find-new result b))))))

(defn- compare-objects
  [left right max-entries max-candidates]
  (if (and (plain-map? (:data left)) (plain-map? (:data right)))
    (let [n (+ (count (:data left)) (count (:data right)))]
      (if (> n max-entries)
        {:mode :full :reason :entry-limit}
        (scan left right n max-candidates)))
    {:mode :full :reason :representation}))

(defn detect
  "Compare the :data before and after processing, under the same Transit
  handlers. Only the requested loaded page may differ. Count visits to both
  serialized maps. On any unsupported effect return no partial differences."
  [before after page-id & [{:keys [max-entries max-candidates]
                            :or {max-entries 100000 max-candidates 1024}}]]
  (let [[left right] (get-pages before after page-id)]
    (if (and (shared-except? left right :objects)
             (= page-id (:id left))
             (omap/objects-map? (:objects left))
             (omap/objects-map? (:objects right)))
      (compare-objects (cp/datafy (:objects left)) (cp/datafy (:objects right))
                       max-entries max-candidates)
      {:mode :full :reason :scope})))

(defn- replaced
  "Do not descend into file, page or component fields. A fresh value is
  a candidate even if it might be equal."
  [left right]
  (into #{} (remove #(identical? (get left % absent) (get right % absent)))
        (concat (keys left) (keys right))))

(defn- component-delta
  [owner left right]
  (if (identical? left right)
    {:components {} :records 0}
    (when-let [[a b] (get-branch owner left right)]
      (when (and (plain-map? a) (plain-map? b) (= (count a) (count b)))
        (reduce-kv
         (fn [result id old]
           (let [new (get b id absent)]
             (cond
               (identical? old new) result
               (and (uuid? id) (map? old) (map? new) (= id (:id old) (:id new)))
               (assoc-in result [:components id] (replaced old new))
               :else (reduced nil))))
         {:components {} :records (count a)} a)))))

(defn- page-delta
  [owner id left right entries candidates]
  (let [[a b] (get-branch owner left right)]
    (if (and (uuid? id) (= id (:id a) (:id b))
             (plain-map? a) (plain-map? b)
             (omap/objects-map? (:objects a)) (omap/objects-map? (:objects b)))
      (let [diff (compare-objects (cp/datafy (:objects a)) (cp/datafy (:objects b)) entries candidates)]
        (cond-> diff
          (= :delta (:mode diff)) (assoc :fields (disj (replaced a b) :objects))))
      {:mode :full :reason :page})))

(defn detect-batch
  "Compare the whole attempt, including writes outside the declared scope.
  Page and component lifecycle changes still require the ordinary validators."
  [before after & [{:keys [max-entries max-candidates]
                    :or {max-entries 100000 max-candidates 1024}}]]
  (let [owner (:id before)
        left  (:pages-index before)
        right (:pages-index after)
        scope {:mode :full :reason :scope}]
    (if-let [records (and (plain-map? before) (plain-map? after)
                          (uuid? owner) (= owner (:id after))
                          (plain-map? left) (plain-map? right) (= (count left) (count right))
                          (= (contains? before :components) (contains? after :components))
                          (component-delta owner (:components before) (:components after)))]
      (reduce-kv
       (fn [result id old]
         (let [new (get right id absent)]
           (cond
             (identical? new absent) (reduced scope)
             (identical? old new) result
             :else
             (let [diff (page-delta owner id old new
                                    (- max-entries (:inspected result))
                                    (- max-candidates (:candidates result)))]
               (if (= :full (:mode diff))
                 (reduced diff)
                 (-> result
                     (assoc-in [:pages id] diff)
                     (update :inspected + (:inspected diff))
                     (update :candidates + (:candidates diff))))))))
       (assoc records :mode :delta :pages {} :inspected 0 :candidates 0
              :file (disj (replaced before after) :pages-index :components))
       left)
      scope)))
