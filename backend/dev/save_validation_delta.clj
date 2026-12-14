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
                  (every? (fn [[k v]] (same-value? v (get b k absent))) a))
    (vector? a) (and (= (count a) (count b))
                     (every? true? (map same-value? a b)))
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
