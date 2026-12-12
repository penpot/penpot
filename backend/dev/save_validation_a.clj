;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-a
  "Replace only the parent/child checks in the isolated validation experiment."
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as val]))

(def variants [:a1 :a2-4 :a2-8 :a2-16 :a3])

(defn- small-unique?
  "Bounded by the threshold. No second set for short child vectors."
  [children]
  (loop [i 1]
    (or (>= i (count children))
        (and (= i (.indexOf ^java.util.List children (nth children i)))
             (recur (inc i))))))

(defn- build-index
  [objects limit count-visits]
  (let [index (reduce-kv
               (fn [index id shape]
                 (let [kids (:shapes shape)]
                   (cond
                     (or (not= id (:id shape)) (and kids (not (vector? kids))))
                     (reduced nil)

                     (empty? kids) index
                     (<= (count kids) limit) (assoc! index id kids)
                     :else (assoc! index id (set kids)))))
               (transient {}) objects)]
    (when index
      (with-meta (persistent! index)
        {::indexed true ::visited (when count-visits (volatile! 0))}))))

(defn- consistent-children?
  [objects shape index]
  (let [id       (:id shape)
        children (:shapes shape)
        indexed  (get index id)]
    (and (if (vector? indexed)
           (small-unique? indexed)
           (= (count children) (count indexed)))
         (every? (fn [child-id]
                   (when-let [child (get objects child-id)]
                     (= id (:parent-id child))))
                 children))))

(defn- observe-index
  [work index]
  (let [sets (filter set? (vals index))]
    (vswap! work update :sets (fnil + 0) (count sets))
    (vswap! work update :entries (fnil + 0) (reduce + (map count sets)))
    (vswap! work update :short-vectors (fnil + 0) (- (count index) (count sets)))))

(defn hooks
  "Return scoped replacements. Never use a substituted Var as its own fallback."
  [variant work]
  (let [limit     (case variant :a1 0 :a2-4 4 :a2-8 8 :a2-16 16 :a3 0)
        original  @#'val/build-children-sets
        listed    @#'val/listed-in-parent?
        check     @#'val/check-parent-children
        orphans   @#'val/get-orphan-shapes
        build     (fn [objects]
                    (let [index (or (build-index objects limit (= variant :a3))
                                    (original objects))]
                      (when work (observe-index work index))
                      index))
        member    (fn [parent id]
                    (let [index @#'val/*children-sets*
                          kids  (get index (:id parent))]
                      (cond
                        (nil? index) (listed parent id)
                        (vector? kids) (.contains ^java.util.List kids id)
                        :else (contains? kids id))))
        validate  (fn [shape file page]
                    (let [index   @#'val/*children-sets*
                          visited (::visited (meta index))
                          objects (:objects page)]
                      ;; The root walk only descends after checking every outgoing
                      ;; edge. A clean descent therefore already proved membership.
                      (if (and (::indexed (meta index))
                               (or (and visited (pos? @visited))
                                   (when-let [parent (get objects (:parent-id shape))]
                                     (or (cfh/root? shape)
                                         (#'val/listed-in-parent? parent (:id shape)))))
                               (consistent-children? objects shape index))
                        (when (and visited (not (neg? @visited)))
                          (vswap! visited inc))
                        (do
                          ;; Let the original report all errors in its own order.
                          (when visited (vreset! visited -1))
                          (when work (vswap! work update :fallbacks (fnil inc 0)))
                          (check shape file page)))))
        remaining (fn [page]
                    (let [visited (::visited (meta @#'val/*children-sets*))]
                      ;; Matching IDs, unique siblings and reciprocal links mean
                      ;; no reachable node can be counted under two parents.
                      (if (and visited (= @visited (count (:objects page))))
                        (do
                          (when work (vswap! work update :skipped-scans (fnil inc 0)))
                          [])
                        (do
                          (when visited (vreset! visited -1))
                          (orphans page)))))]
    (cond-> {#'val/build-children-sets build
             #'val/listed-in-parent? member
             #'val/check-parent-children validate}
      (= variant :a3) (assoc #'val/get-orphan-shapes remaining))))
