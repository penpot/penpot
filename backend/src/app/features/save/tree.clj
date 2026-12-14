;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.save.tree
  "Acquire tree facts after strict validation and preserve them across edits."
  (:require
   [app.common.types.component :as ctk]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.features.save.delta :as delta]
   [app.util.pointer-map :as pmap]
   [clojure.core.protocols :as cp]
   [clojure.set :as set]))

(def max-nodes 1024)
(def ^:private max-children 4096)

(defn- charge?
  [budget n]
  (not (neg? (vswap! budget - n))))

(defn- bounded-children?
  [ids]
  (or (nil? ids) (and (vector? ids) (<= (count ids) max-children))))

(defn- root?
  [shape]
  (and (= :frame (:type shape))
       (= uuid/zero (:id shape) (:parent-id shape) (:frame-id shape))))

(defn- get-cached-objects
  [data id]
  (let [page (get-in data [:pages-index id])]
    (when (and (uuid? id) (pmap/pointer-map? page) (pmap/loaded? page)
               (= id (:id page)) (omap/objects-map? (:objects page)))
      (cp/datafy (:objects page)))))

(defn- visit-page
  "Walk only cached values, testing membership against the real entries.
  Each visited key must be unique, so equal counts prove full coverage."
  [budget facts {:keys [data cache]}]
  (when (and data (charge? budget (count data)))
    (loop [pending [[uuid/zero uuid/zero 1]]
           seen    #{}
           facts   facts]
      (if-let [[id parent depth] (peek pending)]
        (let [shape (when (uuid? id) (get cache id))]
          (when (and (cts/shape? shape) (not (contains? seen id)) (contains? data id)
                     (= id (:id shape)) (= parent (:parent-id shape))
                     (or (not= id uuid/zero) (root? shape))
                     (bounded-children? (:shapes shape)) (charge? budget (count (:shapes shape)))
                     (or (empty? (:shapes shape)) (< depth (:depth delta/limits))))
            (recur (into (pop pending) (map #(vector % id (inc depth))) (:shapes shape))
                   (conj seen id)
                   (cond-> facts
                     (or (ctk/is-variant? shape) (ctk/is-variant-container? shape))
                     (assoc :variants true)))))
        (when (= (count data) (count seen)) facts)))))

(defn- valid-main-root?
  "A live component lookup must not start inside an ordinary subtree."
  [data pages [id component]]
  (when-not (pmap/pointer-map? component)
    (let [page-id (:main-instance-page component)]
      (or (:deleted component)
          (not (contains? pages page-id))
          (let [cache (:cache (get-cached-objects data page-id))
                main  (get cache (:main-instance-id component))]
            (and (ctk/main-instance? main) (= id (:component-id main))))))))

(defn- valid-main-roots?
  [budget data pages]
  (let [components (:components data)]
    (and (or (not (pmap/pointer-map? components)) (pmap/loaded? components))
         (charge? budget (count components))
         (every? (partial valid-main-root? data pages) components))))

(defn get-facts
  "Call only after both ordinary checks succeeded on this file and scope.
  Never acquire tree coverage from schema visits or load extra fragments."
  [{:keys [data features]} {:keys [pages schema]}]
  (let [budget (volatile! (:entries delta/limits))]
    (when (and (contains? features "components/v2") (set? pages) (set? schema) (seq schema)
               (not (pmap/pointer-map? (:pages-index data)))
               (charge? budget (count pages)) (set/subset? pages schema))
      (when-let [facts (reduce (fn [facts id]
                                 (or (visit-page budget facts (get-cached-objects data id))
                                     (reduced nil)))
                               {:tree pages :variants false} pages)]
        (when (valid-main-roots? budget data pages) facts)))))

(defn ordinary-name?
  [shape]
  (not-any? #(some? (get shape %))
            [:component-id :main-instance :variant-id :variant-name :is-variant-container]))

(defn slot-free?
  [budget shape]
  (let [groups (:touched shape)]
    (or (nil? groups)
        (and (set? groups) (charge? budget (count groups))
             (every? #(and (keyword? %) (not (ctk/swap-slot? %))) groups)))))

(defn- ordinary-path?
  [budget remaining seen objects start]
  (loop [id start path #{}]
    (and (uuid? id) (< (count path) (:depth delta/limits)) (not (contains? path id))
         (charge? budget 1)
         (or (contains? @seen id)
             (and (charge? remaining 1) (vswap! seen conj id)))
         (let [shape (get objects id)]
           (and (= id (:id shape)) (ordinary-name? shape)
                (bounded-children? (:shapes shape))
                (not-any? #(some? (get shape %)) [:component-file :component-root :shape-ref])
                (slot-free? budget shape)
                (if (= id uuid/zero)
                  (root? shape)
                  (recur (:parent-id shape) (conj path id))))))))

(defn- get-transfers
  "Group changed backlinks by parent. Every such parent must also be
  written. With variants, only ordinary leaves may change parents."
  [old objects nodes variants]
  (reduce (fn [result id]
            (let [a      (get old id)
                  b      (get objects id)
                  parent (:parent-id a)
                  target (:parent-id b)]
              (cond
                (= parent target) result
                (or (and a (not (contains? nodes parent)))
                    (and b (not (contains? nodes target)))
                    (and variants (or (seq (:shapes a)) (seq (:shapes b)))))
                (reduced nil)
                :else
                (cond-> result
                  a (update-in [:lost parent] (fnil conj #{}) id)
                  b (update-in [:gained target] (fnil conj #{}) id)))))
          {} nodes))

(defn- get-child-set
  [ids]
  (reduce (fn [children id]
            (if (and (uuid? id) (not (contains? children id)))
              (conj children id)
              (reduced nil)))
          #{} ids))

(defn- valid-edges?
  [budget nodes transfers variants id a b]
  (let [before (:shapes a)
        after  (:shapes b)]
    (when (charge? budget (+ (count before) (count after)))
      (let [left  (get-child-set before)
            right (get-child-set after)]
        (and left right
             (= (set/difference left right) (get-in transfers [:lost id] #{}))
             (= (set/difference right left) (get-in transfers [:gained id] #{}))
             ;; A non-frame passes its frame to every retained child. All
             ;; must be checked in turn until the next frame boundary.
             (or (= :frame (:type b)) (= (:frame-id a) (:frame-id b))
                 (set/subset? right nodes))
             (or (not variants)
                 (and (charge? budget (+ (count before) (count after)))
                      (= (filter right before) (filter left after)))))))))

(defn valid-changes?
  "Prove reciprocal edges and ordinary context on both sides, without
  decoding intact siblings. The caller checks final frames and geometry.
  Count distinct nodes per page against the whole attempt's allowance."
  [budget remaining old objects nodes variants]
  (let [seen (volatile! #{})]
    (and (<= (count nodes) @remaining)
         (every? (fn [id]
                   (let [before (contains? old id)
                         after  (contains? objects id)]
                     (and (or before after)
                          (or (not= uuid/zero id) (and before after))
                          (or (not before) (ordinary-path? budget remaining seen old id))
                          (or (not after) (ordinary-path? budget remaining seen objects id)))))
                 nodes)
         (when-let [transfers (get-transfers old objects nodes variants)]
           (every? (fn [id]
                     (let [shape (get objects id)]
                       ;; Bound the lookup before the real check-frame runs.
                       (and (or (nil? shape) (contains? @seen (:frame-id shape)))
                            (valid-edges? budget nodes transfers variants id (get old id) shape))))
                   nodes)))))
