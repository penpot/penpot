;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter.utils.system
  "Async-aware Integrant-style system lifecycle for the new tree.

  The shape mirrors `integrant.core`, trimmed down: a config map of
  qualified keys to values, `ref`s between them, and two multimethods,
  `init-key` and `halt-key`, that turn values into running components
  and back. The dependency graph rides `weavejester.dependency`, the
  same library Integrant uses.

  The difference is async: `init` and `halt` are `^:async`, every step
  is awaited, and an `init-key` method may return a plain value or a
  promise. `init` never throws synchronously; every failure, including
  invalid config, surfaces as a rejected promise.

  Deliberately left out from Integrant: refsets, profiles, vars,
  expand/converge, suspend/resume, composite keys, EDN reading and
  namespace loading."
  (:require
   [app.common.logging :as l]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.walk :as walk]
   [weavejester.dependency :as dep]))

(defrecord Ref [key])

(defn make-pool-state
  "Track pool resources and acquisitions that shutdown can cancel."
  [limit]
  {:closing (atom false) :resources (atom #{}) :waiters (atom #{})
   :limit limit :used (atom 0) :queue (atom []) :leases (js/Map.)})

(defn- pump-pool
  [state]
  (loop []
    (when (and (not @(:closing state))
               (< @(:used state) (:limit state))
               (seq @(:queue state)))
      (let [start (first @(:queue state))]
        (swap! (:queue state) #(subvec % 1))
        (start)
        (recur)))))

(defn- release-pool-slot
  [state]
  (swap! (:used state) dec)
  (pump-pool state))

(defn return-pool-resource
  "Release or destroy a leased resource and free its acquisition slot."
  [pool state resource destroy]
  (let [retired (and state @(:closing state)
                     (not (.isBorrowedResource ^js pool resource)))]
    (try
      (if retired
        (js/Promise.resolve nil)
        (if destroy
          (.destroy ^js pool resource)
          (.release ^js pool resource)))
      (finally
        (when (and state (.has ^js (:leases state) resource))
          (.delete ^js (:leases state) resource)
          (release-pool-slot state))))))

(defn guard-pool-acquire
  "Reject and retire resources delivered by the pool after shutdown starts."
  [pool state]
  (let [acquire (.bind (.-acquire ^js pool) pool)]
    (set! (.-acquire ^js pool)
          (fn [& args]
            (.then (.apply acquire pool (to-array args))
                   (fn [resource]
                     (if @(:closing state)
                       (do
                         (try
                           (when (.isBorrowedResource ^js pool resource)
                             (.catch (js/Promise.resolve (.destroy ^js pool resource))
                                     (fn [_] nil)))
                           (catch :default _ nil))
                         (throw (ex-info "pool is closing" {})))
                       resource)))))
    pool))

(defn retire-pool-leases
  "Retire wrapper leases, including resources already destroyed externally."
  [pool state]
  (doseq [resource (array-seq (js/Array.from (.keys ^js (:leases state))))]
    (try
      (.catch (js/Promise.resolve (return-pool-resource pool state resource true))
              (fn [_] nil))
      (catch :default _ nil))))

(defn cancel-pool-acquires
  [state]
  (doseq [cancel @(:waiters state)]
    (cancel)))

(defn acquire-pool
  "Acquire with a cancellable wait. A resource delivered after the wait
  ends is returned, or destroyed if the pool is closing."
  [pool state timeout-ms timeout-error]
  (if-not state
    (.acquire ^js pool)
    (js/Promise.
     (fn [resolve reject]
       (let [settled (atom false)
             timer   (atom nil)
             cancel  (atom nil)
             start   (atom nil)
             finish  (fn [f value]
                       (when (compare-and-set! settled false true)
                         (js/clearTimeout @timer)
                         (swap! (:waiters state) disj @cancel)
                         (swap! (:queue state) #(into [] (remove (fn [item] (identical? item @start))) %))
                         (f value)))]
         (reset! cancel #(finish reject (ex-info "pool is closing" {})))
         (reset! start
                 (fn []
                   (swap! (:used state) inc)
                   (try
                     (-> (.acquire ^js pool)
                         (.then (fn [resource]
                                  (if (or @settled @(:closing state))
                                    (do
                                      (try
                                        (let [cleanup (if (and @(:closing state)
                                                               (not (.isBorrowedResource ^js pool resource)))
                                                        (js/Promise.resolve nil)
                                                        (if @(:closing state)
                                                          (.destroy ^js pool resource)
                                                          (.release ^js pool resource)))]
                                          (.catch (js/Promise.resolve cleanup) (fn [_] nil)))
                                        (catch :default _ nil))
                                      (release-pool-slot state)
                                      (@cancel))
                                    (do
                                      (.set ^js (:leases state) resource true)
                                      (finish resolve resource))))
                                (fn [cause]
                                  (release-pool-slot state)
                                  (finish reject cause))))
                     (catch :default cause
                       (release-pool-slot state)
                       (finish reject cause)))))
         (swap! (:waiters state) conj @cancel)
         (when timeout-ms
           (reset! timer (js/setTimeout #(finish reject (timeout-error)) timeout-ms)))
         (if @(:closing state)
           (@cancel)
           (do
             (swap! (:queue state) conj @start)
             (pump-pool state))))))))

(defn ref
  "Create a reference to a top-level key in a config map. The ref
  resolves to the running instance, once its target has started."
  [key]
  (when-not (qualified-keyword? key)
    (throw (ex-info (str "Invalid reference: " key ". Must be a qualified keyword.")
                    {:reason ::invalid-ref
                     :ref    key})))
  (->Ref key))

(defn ref?
  "Return true if its argument is a ref."
  [x]
  (instance? Ref x))

(defn- derived-from?
  [key candidate]
  (or (= key candidate) (isa? key candidate)))

(defn find-derived
  "Return a seq of all entries in a map, m, where the key is the
  candidate key or derived from it. If there are no matching keys, nil
  is returned."
  [m k]
  (seq (filter #(or (= (key %) k) (derived-from? (key %) k)) m)))

(defn- find-derived-1
  [m k]
  (let [kvs (find-derived m k)]
    (when (next kvs)
      (throw (ex-info (str "Ambiguous key: " k ". Found multiple candidates: "
                           (str/join ", " (map key kvs)))
                      {:reason   ::ambiguous-key
                       :key      k
                       :matching (mapv key kvs)})))
    (first kvs)))

(defn- depth-search
  [pred? coll]
  (filter pred? (tree-seq coll? seq coll)))

(defn- find-derived-refs
  [config v]
  (->> (depth-search ref? v)
       (map :key)
       (mapcat #(map key (find-derived config %)))))

(defn- dependency-graph
  [config]
  (reduce-kv (fn [g k v]
               (reduce #(dep/depend %1 k %2) g (find-derived-refs config v)))
             (dep/graph)
             config))

(defn- key-comparator
  [graph]
  (dep/topo-comparator #(compare (str %1) (str %2)) graph))

(defn- config-keyset
  [config ks]
  (set (mapcat #(map key (find-derived config %)) ks)))

(defn- validate-init
  "Check the config and the requested keys, and return the relevant
  keys in init order: requested, plus their transitive dependencies.
  A circular dependency surfaces the `weavejester.dependency` ex-info."
  [config ks]
  (doseq [k (keys config)]
    (when-not (qualified-keyword? k)
      (throw (ex-info (str "Invalid config key: " k ". Keys must be qualified keywords.")
                      {:reason ::invalid-config
                       :key    k}))))
  (doseq [k ks]
    (when-not (seq (find-derived config k))
      (throw (ex-info (str "Unknown key: " k ". It matches nothing in the config.")
                      {:reason ::unknown-key
                       :key    k}))))
  (let [graph    (dependency-graph config)
        keyset   (config-keyset config ks)
        relevant (select-keys config (set/union keyset
                                                (dep/transitive-dependencies-set graph keyset)))
        ref-keys (distinct (map :key (depth-search ref? (vals relevant))))
        missing  (filterv #(nil? (find-derived relevant %)) ref-keys)]
    (when (seq missing)
      (throw (ex-info (str "Missing definitions for refs: " (str/join ", " missing))
                      {:reason      ::missing-refs
                       :config      config
                       :missing-refs missing})))
    (doseq [k ref-keys]
      (find-derived-1 relevant k))
    (let [comparator (key-comparator graph)]
      (vec (sort comparator (keys relevant))))))

(defn- resolve-refs
  [sys v]
  (walk/postwalk #(if (ref? %) (val (find-derived-1 sys (:key %))) %) v))

(defmulti init-key
  "Turn a config value associated with a key into a running component.
  May return a plain value or a promise; the system awaits it either way."
  {:arglists '([key config])}
  (fn [key _config] key))

(defmethod init-key :default
  [k _config]
  (throw (ex-info (str "No init-key method for " k)
                  {:reason ::missing-init-key
                   :key    k})))

(defmulti halt-key
  "Stop the running component associated with a key. Receives the
  running instance returned by `init-key`, so anything halt needs must
  travel inside it. May return a plain value or a promise; the system
  awaits it either way. Must be idempotent."
  {:arglists '([key instance])}
  (fn [key _instance] key))

(defmethod halt-key :default
  [_instance-key _instance]
  nil)

(defmulti force-halt-key
  "Request immediate cleanup of an instance without waiting. Components
  with resources that need forced cleanup must implement this method."
  {:arglists '([key instance])}
  (fn [key _instance] key))

(defmethod force-halt-key :default
  [_ _]
  nil)

(defn- abort-wait
  [signal]
  (let [listener (atom nil)
        promise  (js/Promise.
                  (fn [resolve]
                    (reset! listener #(resolve ::cancelled))
                    (if (.-aborted ^js signal)
                      (@listener)
                      (.addEventListener ^js signal "abort" @listener #js {:once true}))))]
    {:promise promise
     :dispose #(.removeEventListener ^js signal "abort" @listener)}))

(defn- dispose-late
  [k instance on-late]
  (let [halt (try
               (js/Promise.resolve (halt-key k instance))
               (catch :default cause (js/Promise.reject cause)))]
    (if on-late
      (try
        (on-late k instance halt)
        (catch :default cause
          (l/warn :hint "late component cleanup observer failed" :key k :cause cause)
          (.catch halt (fn [_] nil))))
      (.catch halt (fn [cause]
                     (l/warn :hint "late component halt failed" :key k :cause cause))))))

(defn- cancelled-init
  [sys]
  (ex-info "system initialization cancelled" {:reason ::init-cancelled :system sys}))

(defn ^:private ^:async build-key
  [sys k v signal on-late]
  (try
    (when (and signal (.-aborted ^js signal))
      (throw (cancelled-init sys)))
    (let [operation (js/Promise.resolve (init-key k (resolve-refs sys v)))]
      (if-not signal
        (assoc sys k (await operation))
        (let [{:keys [promise dispose]} (abort-wait signal)]
          (try
            (let [result (await (js/Promise.race
                                 #js [(.then operation (fn [value] {:value value}))
                                      promise]))]
              (if (= ::cancelled result)
                (do
                  (.then operation #(dispose-late k % on-late) (fn [_] nil))
                  (throw (cancelled-init sys)))
                (let [instance (:value result)]
                  (if (.-aborted ^js signal)
                    (do
                      (dispose-late k instance on-late)
                      (throw (cancelled-init sys)))
                    (assoc sys k instance)))))
            (finally
              (dispose))))))
    (catch :default cause
      (if (= ::init-cancelled (:reason (ex-data cause)))
        (throw cause)
        (throw (ex-info (str "Error on key " k " when building system")
                        {:reason ::init-failed
                         :key    k
                         :value  v
                         :system sys}
                        cause))))))

(defn- halt-order
  [sys ks]
  (let [config     (or (::origin (meta sys)) {})
        graph      (dependency-graph config)
        keyset     (config-keyset config ks)
        comparator (key-comparator graph)]
    (->> (set/union keyset (dep/transitive-dependents-set graph keyset))
         (filter #(contains? sys %))
         (sort comparator)
         (reverse)
         (vec))))

(defn ^:private ^:async halt-keys
  "Halt every key in ks, collecting failures instead of stopping at the
  first one. Returns a vector of `{:key :cause}` maps."
  [sys ks]
  (loop [failures []
         ks       ks]
    (if (seq ks)
      (let [k        (first ks)
            failures (try
                       (await (halt-key k (sys k)))
                       failures
                       (catch :default cause
                         (conj failures {:key k :cause cause})))]
        (recur failures (rest ks)))
      failures)))

(defn ^:private ^:async halt-silently
  [sys]
  (if (map? sys)
    (await (halt-keys sys (halt-order sys (keys sys))))
    []))

(defn ^:async init
  "Turn a config map into a running system map. Keys start in
  dependency order, each one awaited, with refs resolved to the running
  instances. With two args, only those keys start, plus whatever they
  depend on.

  Returns a promise of the system map. If a component fails to start,
  what already started is halted in reverse order, and the promise
  rejects with the original failure carrying `:reason ::init-failed`,
  the offending `:key`, and the partial `:system`. The optional third
  argument accepts `:signal` to cancel initialization, `:on-partial` to
  observe acquired components, and `:cleanup-signal` to stop awaiting
   partial cleanup. `:on-init-failure` receives the error before partial
   cleanup starts; its result is observed but not awaited.
   `:on-cleanup-failure` receives the partial system
  and failures; `:on-late` receives the key, instance and halt promise
  of a component that finishes after cancellation."
  ([config]
   (init config (keys config)))
  ([config ks]
   (init config ks nil))
  ([config ks {:keys [signal on-partial cleanup-signal on-init-failure on-cleanup-failure on-late]}]
   (assert (map? config) "init needs a config map")
   (let [order (validate-init config ks)]
     (try
       (loop [sys (with-meta {} {::origin config})
              ks  order]
         (when on-partial (on-partial sys))
         (when (and signal (.-aborted ^js signal))
           (throw (cancelled-init sys)))
         (if (seq ks)
           (recur (await (build-key sys (first ks) (config (first ks)) signal on-late))
                  (rest ks))
           sys))
       (catch :default cause
         (when (and on-init-failure
                    (not= ::init-cancelled (:reason (ex-data cause))))
           (try
             (.catch (js/Promise.resolve (on-init-failure cause))
                     (fn [error]
                       (l/warn :hint "init failure observer failed" :cause error)))
             (catch :default error
               (l/warn :hint "init failure observer failed" :cause error))))
         (let [partial (:system (ex-data cause))
               cleanup (.then (halt-silently partial)
                              (fn [failures]
                                (when (and (seq failures) on-cleanup-failure)
                                  (try
                                    (on-cleanup-failure partial failures)
                                    (catch :default error
                                      (l/warn :hint "partial cleanup observer failed" :cause error))))
                                failures))]
           (if cleanup-signal
             (let [{:keys [promise dispose]} (abort-wait cleanup-signal)]
               (try
                 (await (js/Promise.race #js [cleanup promise]))
                 (finally (dispose))))
             (await cleanup)))
         (throw cause))))))

(defn ^:async halt
  "Halt a running system map in reverse dependency order, awaiting each
  component. With two args, halt those keys plus whatever depends on them.

  Returns a promise of nil. Every component is given its chance to stop:
  failures are collected, and once everything ran, the promise rejects
  with `:reason ::halt-failed` and the `:failures` vector."
  ([sys]
   (halt sys (keys sys)))
  ([sys ks]
   (when-not (and (map? sys) (::origin (meta sys)))
     (throw (ex-info "halt needs a system map built by init."
                     {:reason ::not-a-system})))
   (let [failures (await (halt-keys sys (halt-order sys ks)))]
     (when (seq failures)
       (throw (ex-info (str "Failed to halt " (count failures) " component(s): "
                            (str/join ", " (map :key failures)))
                       {:reason   ::halt-failed
                        :failures failures}))))))
