;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.component-index
  "An index of the shapes of a file that are instances of each component
   (mains, copies and the heads nested in them), so a sync finds the copies
   of a component without reading the whole file.

   The index is `{:ids [container-id ...] :instances {container-id
   {component-id [shape-id ...]}}}`, for the containers that hold shapes:
   the pages and the deleted components, in the order of
   `ctf/object-containers-seq`.

   It may list a shape that is gone or that changed its component, because
   each read checks the shapes it finds. It must never miss one: a copy the
   index misses is not synced, and nothing reports it.

   In the browser the part of each container is kept while its shapes don't
   change, and `advance-page` carries it over a commit."
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.types.pages-list :as ctpl]
   [app.common.uuid :as uuid]))

(def ^:private encoded-component-id
  "Start of the component id of a shape in its encoded form, a transit map."
  "\"~:component-id\",\"~u")

(defn- read-component-id
  "The component id of a shape, read from `encoded`, its encoded form,
  without decoding it. Nil when it has none, and `::unknown` when `encoded`
  has not the expected form."
  [encoded]
  (let [found (.indexOf ^String encoded "component-id")]
    (when-not (neg? found)
      (let [start (- found 3)
            from  (+ start (count encoded-component-id))
            end   (+ from 36)]
        (or (when (and (<= 0 start)
                       (<= end (count encoded))
                       (= encoded-component-id (subs encoded start from)))
              (uuid/parse* (subs encoded from end)))
            ::unknown)))))

(defn- get-component-id
  "The component id of the shape `id` of the objects map `objects`, read
  without decoding the shape when it is still encoded."
  [objects id]
  (let [encoded      (omap/get-encoded objects id)
        component-id (if (some? encoded)
                       (read-component-id encoded)
                       ::unknown)]
    (if (= ::unknown component-id)
      (:component-id (get objects id))
      component-id)))

(defn- index-objects
  "The ids of the instances of each component in `objects`, in the order of
  `objects`."
  [objects]
  (let [add-instance (fn [instances shape-id component-id]
                       (cond-> instances
                         (some? component-id)
                         (assoc! component-id (conj (get instances component-id []) shape-id))))]
    (persistent!
     (if (omap/objects-map? objects)
       (reduce #(add-instance %1 %2 (get-component-id objects %2)) (transient {}) (keys objects))
       (reduce-kv #(add-instance %1 %2 (:component-id %3)) (transient {}) objects)))))

;; Instances of each `:objects` map, by identity
#?(:cljs (defonce ^:private cache (js/WeakMap.)))

(defn- get-instances-of-objects
  "As `index-objects`, kept in the browser for each version of `objects`.
  The JVM reads them each time: a weak map there would hash all the shapes."
  [objects]
  #?(:clj  (index-objects objects)
     :cljs (when (some? objects)
             (or (.get cache objects)
                 (let [instances (index-objects objects)]
                   (.set cache objects instances)
                   instances)))))

(defn build-index
  "The index of the file `file-data`."
  [file-data]
  (let [containers (ctf/object-containers-seq file-data)]
    {:ids       (mapv :id containers)
     :instances (into {} (map (juxt :id (comp get-instances-of-objects :objects))) containers)}))

(defn- get-container
  "The page or the deleted component `id`, as a container, or nil when it
  holds no shapes of its own."
  [file-data id]
  (if-let [page (ctpl/get-page file-data id)]
    (ctn/make-container page :page)
    (when-let [component (ctkl/get-deleted-component file-data id)]
      (ctn/make-container component :component))))

(def ^:private neutral-change-types
  "Types of the changes that bring no instance of a component to a
  container."
  #{:del-obj :fix-obj :reg-objects :mov-objects :reorder-children
    :mod-page :del-page :mov-page
    :set-comment-thread-position :set-guide :set-flow :set-default-grid
    :set-plugin-data :validate-shapes
    :add-component :restore-component :purge-component
    :add-color :mod-color :del-color
    :add-media :mod-media :del-media
    :add-typography :mod-typography :del-typography
    :set-tokens-lib :set-token :set-token-set :set-token-theme
    :set-tokens-status :set-own-tokens-status :set-tokens-source
    :rename-token-set-group :move-token-set :move-token-set-group
    :set-base-font-size})

(defn- neutral-change?
  [{:keys [type] :as change}]
  (or (contains? neutral-change-types type)
      (and (= :mod-component type)
           (not (contains? change :objects)))))

(defn- get-new-component-ids
  "The components that a change of one shape makes it an instance of."
  [{:keys [type obj operations]}]
  (case type
    :add-obj (some-> (:component-id obj) list)
    :mod-obj (keep (fn [{:keys [type attr val value]}]
                     (case type
                       :set    (when (= :component-id attr) val)
                       :assign (:component-id value)
                       nil))
                   operations)))

(defn- add-instances
  "Add to `instances`, those of a container, the ones that `change`, of a
  shape of it, brings."
  [instances {:keys [id] :as change}]
  (reduce #(update %1 %2 (fnil conj []) id)
          instances
          (get-new-component-ids change)))

(defn- shape-change?
  [{:keys [type]}]
  (or (= :add-obj type) (= :mod-obj type)))

(defn advance
  "The index of the file after `changes`, from the `index` of the file
  before them. `file-data` is the file after all of them. It reads the file
  again after a change that may bring shapes other than one by one."
  [index file-data changes]
  (reduce (fn [index {:keys [page-id component-id] :as change}]
            (let [container-id (or page-id component-id)]
              (cond
                (neutral-change? change)
                index

                (and (shape-change? change)
                     (contains? (:instances index) container-id))
                (update-in index [:instances container-id] add-instances change)

                ;; `file-data` has the rest of the changes too
                :else
                (reduced (build-index file-data)))))
          index
          changes))

#?(:cljs
   (defn advance-page
     "Carry what is kept of `old-objects`, if anything, over to
     `new-objects`, the shapes of the page `page-id` after `changes`, so the
     page is not read again. After a change that may bring shapes to the
     page other than one by one, the next `build-index` reads it."
     [page-id old-objects new-objects changes]
     (when (and (some? new-objects)
                (not (identical? old-objects new-objects))
                (not (.has cache new-objects)))
       (when-let [instances (some->> old-objects (.get cache))]
         (when-let [instances (reduce (fn [instances change]
                                        (cond
                                          (or (neutral-change? change)
                                              (contains? #{:mod-component :del-component} (:type change)))
                                          instances

                                          (not (shape-change? change))
                                          (reduced nil)

                                          (= page-id (:page-id change))
                                          (add-instances instances change)

                                          :else
                                          instances))
                                      instances
                                      changes)]
           (.set cache new-objects instances))))))

(defn get-instances
  "The instances of the component `component-id` of the library `library-id`
  in the file, as pairs of a container and its shapes. Leaves out the
  containers that have none."
  [index file-data library-id component-id]
  (keep (fn [container-id]
          (when-let [shape-ids (get-in index [:instances container-id component-id])]
            (when-let [container (get-container file-data container-id)]
              (let [objects (:objects container)
                    shapes  (into []
                                  (comp (distinct)
                                        (keep #(get objects %))
                                        (filter #(ctk/instance-of? % library-id component-id)))
                                  shape-ids)]
                (when (seq shapes)
                  [container shapes])))))
        (:ids index)))

(defn- get-dependents
  "The components whose main holds an instance of `component-id`, at any
  depth."
  [index file-data component-id]
  (into #{}
        (mapcat (fn [container-id]
                  (when-let [shape-ids (get-in index [:instances container-id component-id])]
                    (if-let [page (ctpl/get-page file-data container-id)]
                      (let [objects (:objects page)]
                        (eduction (mapcat #(cfh/get-parent-ids objects %))
                                  (keep #(get objects %))
                                  (filter ctk/main-instance?)
                                  (keep :component-id)
                                  shape-ids))
                      ;; The shapes of a deleted component are its main
                      [container-id]))))
        (:ids index)))

(defn sort-by-dependency
  "`component-ids` and every component whose main holds, directly or
  through others, an instance of them, each one before those that hold it.
  Components that hold each other, which only a damaged file has, come in
  any order."
  [index file-data component-ids]
  (loop [stack  (into () (map #(vector :enter %)) component-ids)
         seen   #{}
         sorted ()]
    (if-let [[step component-id] (peek stack)]
      (cond
        (= :exit step)
        (recur (pop stack) seen (conj sorted component-id))

        (contains? seen component-id)
        (recur (pop stack) seen sorted)

        :else
        (let [seen (conj seen component-id)]
          (recur (into (conj (pop stack) [:exit component-id])
                       (comp (remove seen) (map #(vector :enter %)))
                       (get-dependents index file-data component-id))
                 seen
                 sorted)))
      sorted)))
