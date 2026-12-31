;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.graph.relation-overlay.budget
  "A limit on the rows a Datalog query may join.

  Datascript evaluates clauses in the order they are written and builds
  every intermediate relation in full. It has no limit of its own. A
  timeout around `d/q` does not stop a query either: datascript never
  checks the interrupt flag of its thread, so the query keeps running
  after the caller gave up on it.

  A join is the only step that can turn small relations into a large one,
  and `datascript.query` joins in three functions: `prod-rel`,
  `hash-join` and `-collect`. This namespace wraps the three. Inside
  `with-budget`, each one works out how many rows it is about to build,
  and raises before it builds them when the query has too few left.
  Outside `with-budget` they behave as datascript wrote them.

  **What the limit bounds**: the rows all the joins of one query build,
  added up, inside rules and `not` clauses too. A query can hold no more
  rows than that at any moment. The count depends on the query and the
  data alone, so a query that is refused is refused every time.

  **What it does not bound**: the width of a row, the time a query takes,
  what one function call returns (`range` can return any number of
  values), what `pull` builds for each result row, and the total over
  queries that run at the same moment."
  (:require
   [app.common.exceptions :as ex]
   [clojure.string :as str]
   [datascript.query :as dq]))

(set! *warn-on-reflection* true)

(def ^:private ^:dynamic *remaining*
  "The rows the running query may still build and the rows it started
  with, in a two-element array."
  nil)

(defmacro with-budget
  "Run `body`, a `d/q` call, and raise `:graph-query-too-broad` when its
  joins would build more than `max-rows` rows in total."
  [max-rows & body]
  `(binding [*remaining* (long-array 2 ~max-rows)]
     ~@body))

(defn- row-count
  ^long [rel]
  (let [tuples (:tuples rel)]
    (if (counted? tuples)
      (count tuples)
      (reduce (fn [^long n _] (inc n)) 0 tuples))))

(defn- joined-row-count
  "The number of rows `dq/hash-join` builds from the two relations."
  ^long [rel-a rel-b]
  (let [attrs-a (:attrs rel-a)
        attrs-b (:attrs rel-b)
        common  (vec (dq/intersect-keys attrs-a attrs-b))
        key-a   (dq/tuple-key-fn attrs-a common)
        key-b   (dq/tuple-key-fn attrs-b common)
        freqs   (java.util.HashMap.)]
    (run! (fn [tuple]
            (let [k (key-a tuple)]
              (.put freqs k (inc (long (.getOrDefault freqs k 0))))))
          (:tuples rel-a))
    (reduce (fn [^long n tuple]
              (+ n (long (.getOrDefault freqs (key-b tuple) 0))))
            0
            (:tuples rel-b))))

(defn- describe
  "The variables of a relation and its size. The variables a rule
  introduces carry a generated suffix, and the reader never wrote them."
  [rel]
  (let [names (->> (keys (:attrs rel))
                   (map name)
                   (remove #(str/includes? % "__auto__"))
                   (sort))]
    (str (if (seq names) (str/join " " names) "a rule's own variables")
         " (" (row-count rel) " rows)")))

(defn- raise-too-broad
  [rows rels]
  (ex/raise :type :validation
            :code :graph-query-too-broad
            :hint (str "query stopped: its next step combines "
                       (str/join " with " (map describe rels))
                       " into " rows " rows.\n"
                       "One query may build " (aget ^longs *remaining* 1)
                       " rows in total, and this one has "
                       (aget ^longs *remaining* 0) " left.\n"
                       "Add a clause that connects the two sides, or give one"
                       " side fewer values before they meet.")
            :rows rows))

(defn- charge
  [^long rows rels]
  (let [remaining ^longs *remaining*]
    (when (> rows (aget remaining 0))
      (raise-too-broad rows rels))
    (aset remaining 0 (- (aget remaining 0) rows))))

(defn- wrap-prod-rel
  [prod-rel]
  (fn
    ([] (prod-rel))
    ([rel-a rel-b]
     (when *remaining*
       (charge (* (row-count rel-a) (row-count rel-b)) [rel-a rel-b]))
     (prod-rel rel-a rel-b))))

(defn- wrap-hash-join
  [hash-join]
  (fn [rel-a rel-b]
    (when-let [remaining ^longs *remaining*]
      ;; Counting the joined rows costs about as much as joining them, so
      ;; count only when the two sizes leave the answer open.
      (when (> (* (row-count rel-a) (row-count rel-b)) (aget remaining 0))
        (let [rows (joined-row-count rel-a rel-b)]
          (when (> rows (aget remaining 0))
            (raise-too-broad rows [rel-a rel-b])))))
    (let [rel (hash-join rel-a rel-b)]
      (when *remaining*
        (charge (row-count rel) [rel-a rel-b]))
      rel)))

(defn- wrap-collect
  [collect]
  (fn
    ([context symbols]
     (when *remaining*
       (let [rels (filter #(some (:attrs %) symbols) (:rels context))]
         (charge (transduce (map row-count) * 1 rels) rels)))
     (collect context symbols))
    ([acc rels symbols]
     (collect acc rels symbols))))

(defn- install
  "Replace the value of `v` by `(wrap original)`. The original stays in
  the metadata of the var, so loading this namespace again wraps the
  original and never the wrapper."
  [v wrap]
  (let [original (or (::original (meta v)) (deref v))]
    (alter-meta! v assoc ::original original)
    (alter-var-root v (constantly (wrap original)))))

(install #'dq/prod-rel wrap-prod-rel)
(install #'dq/hash-join wrap-hash-join)
(install #'dq/-collect wrap-collect)
