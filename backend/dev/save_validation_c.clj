;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-c
  "Guarded component membership lookup, scoped to the validator in an isolated JVM."
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as val]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [clojure.core.protocols :as cp]))

(defn- read-node
  [available id work]
  (when work (vswap! work update :ascent-reads (fnil inc 0)))
  (get available id))

(defn- check-edge
  "A reciprocal edge proves reachability but not that the original traversal
  could read every earlier sibling. Only skip materialized leaves."
  [available parent id work]
  (let [kids (:shapes parent)]
    (if-not (vector? kids)
      :unlisted
      (let [position (.indexOf ^java.util.List kids id)]
        (when work
          (vswap! work update :sibling-comparisons (fnil + 0)
                  (if (neg? position) (count kids) (inc position))))
        (if (neg? position)
          :unlisted
          (loop [i 0]
            (when (< i position)
              (let [sibling  (read-node available (kids i) work)
                    children (:shapes sibling)]
                (if (and sibling (or (nil? children) (and (vector? children) (empty? children))))
                  (recur (inc i))
                  :unverified-prefix)))))))))

(defn- check-path
  [available root target shape work]
  (loop [id target node shape seen #{}]
    (cond
      (nil? node) :unavailable
      (not= id (:id node)) :identity
      (= id root) nil
      (contains? seen id) :cycle
      (>= (count seen) 128) :depth
      (nil? (:parent-id node)) :outside
      :else
      (let [pid    (:parent-id node)
            parent (read-node available pid work)]
        (when work (vswap! work update :parent-links (fnil inc 0)))
        (if-not parent
          :unavailable
          (if-let [reason (check-edge available parent id work)]
            reason
            (recur pid parent (conj seen id))))))))

(defn lookup-child
  [objects root target work]
  ;; Even probing an unrelated ID in a cold ObjectsMap can throw. Never
  ;; decode objects speculatively or retain the cache after this lookup.
  (let [available (if (omap/objects-map? objects) (:cache (cp/datafy objects)) objects)
        shape     (read-node available target work)
        reason    (check-path available root target shape work)]
    (if reason
      (do
        (when work (vswap! work update-in [:ascent-fallbacks reason] (fnil inc 0)))
        (cfh/get-child objects root target))
      (do
        (when work (vswap! work update :ascents (fnil inc 0)))
        shape))))

(defn hooks
  [bindings work]
  (let [lookup (get bindings #'val/find-ref-shape* @#'val/find-ref-shape*)
        fetch  ctf/get-component-shape
        active (volatile! false)]
    (assoc bindings
           #'val/find-ref-shape*
           (fn [file page libraries shape]
             (vreset! active true)
             (try
               (lookup file page libraries shape)
               (finally (vreset! active false))))
           #'ctf/get-component-shape
           (fn [data component id & {:keys [with-context?] :as opts}]
             (if (or (not @active) (:deleted component))
               (fetch data component id opts)
               (when-let [page (ctf/get-component-page data component)]
                 (let [child (lookup-child (:objects page) (:main-instance-id component) id work)]
                   (cond-> child
                     (and child with-context?)
                     (with-meta {:file {:id (:id data) :data data}
                                 :container (ctn/make-container page :page)})))))))))
