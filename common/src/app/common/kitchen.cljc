;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.kitchen
  "Kitchen's active set: which installed experiments are on, and with
  which variant, for every runtime.

  `installed` is the list of experiment manifests in build order (see
  `app.common.kitchen.installed`): `{:id :variants :requires
  :incompatible-with}`. `user` is the `:experiments` map of the
  profile props: experiment id to `{:variant <id>}`. `file` is a
  file's Kitchen data: `{:required {<id> {:variant <id>}} :excluded
  #{<id>}}`. A missing or unknown variant means the default one, the
  first."
  (:require
   [app.common.data :as d]
   [app.common.schema :as sm]
   [cuerdas.core :as str]))

(def schema:file-kitchen
  "A file's Kitchen data: the experiments it requires, with the variant
  each was first written with, and the experiments it excludes."
  [:map {:title "FileKitchen"}
   [:required {:optional true}
    [:map-of :keyword [:map [:variant {:optional true} :keyword]]]]
   [:excluded {:optional true} [::sm/set :keyword]]])

(def schema:active-experiments
  "A map from experiment id to variant id."
  [:map-of :keyword :keyword])

(defn get-experiment
  "Returns the manifest of the installed experiment `id`, or nil."
  [installed id]
  (d/seek #(= id (:id %)) installed))

(defn get-default-variant
  "Returns the id of the experiment's default variant: the first one."
  [experiment]
  (-> experiment :variants first :id))

(defn- resolve-variant
  [experiment variant]
  (if (some #(= variant (:id %)) (:variants experiment))
    variant
    (get-default-variant experiment)))

(defn- get-requires
  [by-id id]
  (get-in by-id [id :requires]))

(defn- get-closure
  "Returns the set with `id` and every experiment it requires, directly
  or through others."
  [by-id id]
  (loop [pending [id]
         result  #{}]
    (if-let [current (first pending)]
      (if (contains? result current)
        (recur (rest pending) result)
        (recur (concat (rest pending) (get-requires by-id current))
               (conj result current)))
      result)))

(defn- incompatible?
  "True when either experiment declares the other incompatible."
  [by-id a b]
  (or (contains? (set (get-in by-id [a :incompatible-with])) b)
      (contains? (set (get-in by-id [b :incompatible-with])) a)))

(defn- any-incompatible?
  [by-id ids others]
  (some (fn [id] (some #(incompatible? by-id id %) others)) ids))

(defn get-active-experiments
  "Returns a map from experiment id to variant id with the experiments
  that are on, given the user's experiments and, inside a file, the
  file's Kitchen data. `disabled` is the set of ids the kill switch
  turns off.

  - An experiment is on when the user turned it on or the file
    requires it, and it is installed, not disabled and not excluded by
    the file.
  - What an experiment requires is on with it. When something it
    requires can't be on, it is off too.
  - The user's experiments that are incompatible with the file's are
    off inside that file.
  - The file's variant wins over the user's."
  [installed {:keys [user file disabled]}]
  (let [by-id    (d/index-by :id installed)
        required (:required file)
        excluded (set (:excluded file))

        usable?
        (fn [id]
          (and (contains? by-id id)
               (not (contains? disabled id))
               (not (contains? excluded id))))

        get-usable-closure
        (fn [id]
          (let [closure (get-closure by-id id)]
            (when (every? usable? closure)
              closure)))

        file-ids
        (into #{} (comp (keep get-usable-closure) cat) (keys required))

        user-ids
        (into #{}
              (comp (keep get-usable-closure)
                    (remove #(any-incompatible? by-id % file-ids))
                    cat)
              (keys user))]

    (into {}
          (comp (filter #(or (contains? file-ids %) (contains? user-ids %)))
                (map (fn [id]
                       ;; What the file brings in runs with the file's
                       ;; variant, or the default: never the user's
                       (let [experiment (get by-id id)
                             variant    (if (contains? file-ids id)
                                          (get-in required [id :variant])
                                          (get-in user [id :variant]))]
                         [id (resolve-variant experiment variant)]))))
          (map :id installed))))

;; ---- The active set in requests

(def experiments-header
  "The request header that carries the client's active set to the
  backend, written by `encode-active-experiments`."
  "x-penpot-experiments")

(defn encode-active-experiments
  "Returns `active`, a map from experiment id to variant id, as the
  value of `experiments-header`: `id:variant` pairs separated by commas,
  sorted by id."
  [active]
  (->> (sort-by key active)
       (map (fn [[id variant]] (str (name id) ":" (name variant))))
       (str/join ",")))

(defn decode-active-experiments
  "Returns the map from experiment id to variant id the header `value`
  holds. Malformed pairs are left out."
  [value]
  (into {}
        (keep (fn [pair]
                (when-let [[_ id variant] (re-matches #"([a-z0-9-]+):([a-z0-9-]+)" (str/trim pair))]
                  [(keyword id) (keyword variant)])))
        (str/split (or value "") #",")))

(defn get-blockers
  "Returns the ids of the user's experiments that keep the user from
  turning `id` on, because they are incompatible with it or with
  something it requires. Empty when it can be turned on."
  [installed user id]
  (let [by-id   (d/index-by :id installed)
        closure (get-closure by-id id)
        active  (keys (get-active-experiments installed {:user user}))]
    (into []
          (filter (fn [other]
                    (and (not (contains? closure other))
                         (any-incompatible? by-id closure [other]))))
          active)))

(defn get-turned-off
  "Returns the ids, among `id` and what it requires, that the kill switch
  turns off: those in `disabled`. While any is, `id` can't be on."
  [installed disabled id]
  (let [by-id (d/index-by :id installed)]
    (into [] (filter #(contains? disabled %)) (get-closure by-id id))))

(def renderer-capacity
  "How many installed experiments the renderer's active set holds: a
  bit each, by position in the installed list."
  64)

(defn get-renderer-set
  "Returns the active set as the renderer takes it: `:low` and `:high`,
  the two halves of a bit per installed experiment, by its position in
  `installed`, and `:variants`, `[index variant]` pairs with the
  position of each active experiment's variant in its manifest. The
  default variant is 0. Experiments past `renderer-capacity` are left
  out."
  [installed active]
  (let [[low high variants]
        (reduce (fn [[low high variants] [index {:keys [id] :as manifest}]]
                  (if-let [variant (get active id)]
                    (let [position (or (d/index-of-pred (:variants manifest) #(= variant (:id %))) 0)]
                      (if (< index 32)
                        [(bit-or low (bit-shift-left 1 index)) high (conj variants [index position])]
                        [low (bit-or high (bit-shift-left 1 (- index 32))) (conj variants [index position])]))
                    [low high variants]))
                [0 0 []]
                (map-indexed vector (take renderer-capacity installed)))]
    {:low low :high high :variants variants}))

(defn- consistent-closure?
  "True when everything in the closure is installed and nothing in it is
  incompatible with another part of it."
  [by-id closure]
  (and (every? #(contains? by-id %) closure)
       (not (any-incompatible? by-id closure closure))))

(defn enable
  "Turns the experiment `id` on for the user, with what it requires,
  keeping the variant of any that were on. Returns `user` unchanged
  when `id` or something it requires is not installed, when what it
  requires is incompatible with itself, or when another of the user's
  experiments blocks it (see `get-blockers`)."
  [installed user id]
  (let [by-id   (d/index-by :id installed)
        closure (get-closure by-id id)]
    (if (or (not (consistent-closure? by-id closure))
            (seq (get-blockers installed user id)))
      user
      (reduce (fn [user id]
                (update user id #(or % {})))
              user
              closure))))

(defn disable
  "Turns the experiment `id` off for the user, with every experiment of
  the user that requires it."
  [installed user id]
  (let [by-id (d/index-by :id installed)]
    (reduce-kv (fn [result other _]
                 (if (contains? (get-closure by-id other) id)
                   (dissoc result other)
                   result))
               user
               user)))

(defn select-variant
  "Turns the experiment `id` on for the user with the given variant."
  [installed user id variant]
  (let [user (enable installed user id)]
    (if (contains? user id)
      (assoc user id {:variant variant})
      user)))

;; ---- Experiment data

(def ^:private namespace-prefix
  "exp.")

(defn get-experiment-id
  "Returns the id of the experiment that owns the keyword `k`, as a
  keyword: `:exp.shape-notes/note` belongs to `:shape-notes`. Returns nil
  for any other value."
  [k]
  (when (keyword? k)
    (when-let [ns (namespace k)]
      (when (and (str/starts-with? ns namespace-prefix)
                 (> (count ns) (count namespace-prefix)))
        (keyword (subs ns (count namespace-prefix)))))))

(defn get-experiment-ids
  "Returns the set of experiments that own a keyword anywhere in `data`:
  map keys, values, and the elements of collections, at any depth. It
  needs no experiment code, so it works for experiments that are
  broken, unknown or removed."
  [data]
  (letfn [(walk [result value]
            (cond
              (keyword? value)
              (if-let [id (get-experiment-id value)]
                (conj result id)
                result)

              (map? value)
              (reduce-kv (fn [result k v]
                           (walk (walk result k) v))
                         result
                         value)

              (or (sequential? value) (set? value))
              (reduce walk result value)

              :else
              result))]
    (walk #{} data)))

(defn get-mark-type
  "Returns the change type that marks a file as drawn with the marker
  experiment `id`: `:exp.<id>/mark`."
  [id]
  (keyword (str namespace-prefix (name id)) "mark"))

(defn get-marks
  "Returns the changes that mark a file with the marker experiments in
  `active` (a map from id to variant) the file's Kitchen data `kitchen`
  doesn't require yet. A marker experiment stores no data, so without
  the mark the file wouldn't require it, and pages without the user's
  set (thumbnails, the render page, exports) would draw the file
  without it."
  [installed active kitchen]
  (into []
        (comp (filter :marker)
              (map :id)
              (filter #(contains? active %))
              (remove #(contains? (:required kitchen) %))
              (map (fn [id] {:type (get-mark-type id)})))
        installed))

(defn needs-wasm-renderer?
  "True when an experiment in `active` (a map from id to variant)
  changes how files draw, which only the wasm renderer does."
  [installed active]
  (boolean (some #(and (:renders %) (contains? active (:id %))) installed)))

(defn get-requirement-problems
  "Returns the experiments among `ids` whose data a file can't take, as
  `{:id :reason}` maps: `:unknown` when it is not installed in this
  build (unknown, removed or left out), `:disabled` when the kill switch
  turns it off and `:excluded` when the file excludes it. Empty when the
  file can take them all."
  [installed kitchen ids disabled]
  (let [by-id    (d/index-by :id installed)
        excluded (set (:excluded kitchen))]
    (into []
          (keep (fn [id]
                  (cond
                    (not (contains? by-id id))  {:id id :reason :unknown}
                    (contains? disabled id)     {:id id :reason :disabled}
                    (contains? excluded id)     {:id id :reason :excluded})))
          (sort ids))))

(defn add-requirements
  "Returns the file's Kitchen data requiring the experiments `ids` and
  what they require. A new requirement records the variant `variants`
  (a map from id to variant, the client's active set) gives it, or the
  default one; an existing one keeps its variant."
  [installed kitchen ids variants]
  (let [by-id (d/index-by :id installed)]
    (reduce (fn [kitchen id]
              (if (contains? (:required kitchen) id)
                kitchen
                (let [experiment (get by-id id)
                      variant    (resolve-variant experiment (get variants id))]
                  (assoc-in kitchen [:required id] {:variant variant}))))
            (or kitchen {})
            (into (sorted-set)
                  (comp (filter #(contains? by-id %))
                        (mapcat #(get-closure by-id %)))
                  ids))))

;; ---- Opening a file

(def blocking-states
  "The states of a required experiment that keep a file from opening."
  #{:broken :disabled :unknown})

(defn get-file-states
  "Returns the state of each experiment the file's Kitchen data
  `kitchen` requires, as `{:id :state}` maps sorted by id:

  - `:active`: installed in this build and not disabled;
  - `:disabled`: installed, but the kill switch, the set `disabled`,
    turns it off;
  - `:broken`: the registry lists it (`registered`) but the build left
    it out, or something it requires is in one of these states;
  - `:removed`: the instance knew it and the registry dropped it, as
    the set `removed` says;
  - `:unknown`: none of the above, as for a file from another instance.

  An experiment the file also excludes is left out: it is off."
  [installed registered kitchen disabled removed]
  (let [by-id    (d/index-by :id installed)
        excluded (set (:excluded kitchen))
        disabled (set disabled)
        removed  (set removed)
        get-own  (fn [id]
                   (cond
                     (contains? disabled id)    :disabled
                     (contains? by-id id)       :active
                     (contains? registered id)  :broken
                     (contains? removed id)     :removed
                     :else                      :unknown))
        get-state
        (fn [id]
          (let [state (get-own id)]
            (if (and (= :active state)
                     (some #(not= :active (get-own %))
                           (get-closure by-id id)))
              :broken
              state)))]
    (into []
          (comp (remove #(contains? excluded %))
                (map (fn [id] {:id id :state (get-state id)})))
          (sort (keys (:required kitchen))))))

(defn get-blocking-states
  "Returns the states of `states` that keep the file from opening."
  [states]
  (filterv #(contains? blocking-states (:state %)) states))

;; ---- Removing an experiment from a file

(defn get-removal-ids
  "Returns the experiments a removal of `ids` from a file takes out:
  `ids`, and every experiment the file's Kitchen data `kitchen`
  requires that requires one of them, directly or through others."
  [installed kitchen ids]
  (let [by-id (d/index-by :id installed)
        ids   (set ids)]
    (into ids
          (filter (fn [required]
                    (some ids (get-closure by-id required))))
          (keys (:required kitchen)))))

(defn- owned-type?
  [ids shape]
  (contains? ids (get-experiment-id (:type shape))))

(defn- remove-shape-keeping-children
  "Returns `objects` without the shape `id`. Its children take its place
  among its parent's children, and the shapes it was the frame of take
  its frame."
  [objects id]
  (let [{:keys [parent-id frame-id shapes]} (get objects id)
        objects (reduce-kv (fn [result child-id child]
                             (cond-> result
                               (= id (:parent-id child))
                               (assoc-in [child-id :parent-id] parent-id)

                               (= id (:frame-id child))
                               (assoc-in [child-id :frame-id] frame-id)))
                           objects
                           objects)]
    (-> objects
        (d/update-in-when [parent-id :shapes]
                          (fn [siblings]
                            (into [] (mapcat #(if (= % id) shapes [%])) siblings)))
        (dissoc id))))

(defn remove-experiment-shapes
  "Returns `objects`, a map from shape id to shape, without the shapes
  whose type belongs to one of the experiments `ids`. The children of
  each take its place in its parent, so the tree stays whole. Shapes
  whose parent isn't in `objects`, such as the top of a copied
  selection, are fine. Needs no experiment code."
  [objects ids]
  (let [ids (set ids)]
    (reduce remove-shape-keeping-children
            objects
            (into []
                  (comp (filter #(owned-type? ids (val %)))
                        (map key))
                  objects))))

(defn- get-removed-shape-ids
  [objects ids]
  (into #{}
        (comp (filter #(owned-type? ids (val %)))
              (map key))
        objects))

(defn- remove-experiment-containers
  "Returns the file data `data` without the shapes of the experiments'
  types, in every page and every deleted component, and without the
  components whose main shape was one of them."
  [data ids]
  (let [removed (into #{}
                      (mapcat #(get-removed-shape-ids (:objects %) ids))
                      (vals (:pages-index data)))
        removed-root?
        (fn [{:keys [main-instance-id objects]}]
          (or (contains? removed main-instance-id)
              (owned-type? ids (get objects main-instance-id))))]
    (-> data
        (d/update-when :pages-index d/update-vals
                       #(d/update-when % :objects remove-experiment-shapes ids))
        (d/update-when :components
                       (fn [components]
                         (reduce-kv (fn [result id component]
                                      (if (removed-root? component)
                                        (dissoc result id)
                                        (assoc result id
                                               (d/update-when component :objects
                                                              remove-experiment-shapes ids))))
                                    components
                                    components))))))

(defn apply-fallbacks
  "Returns the file data `data` with every shape of a type of the
  experiments `ids` that has a fallback in `fallbacks` (type to function
  of the shape and its objects) replaced by what the fallback returns,
  in every page and every deleted component. Shapes the fallback
  returns keep their id and place; run it before
  `remove-experiment-data`, which removes the shapes of types without
  one."
  [data fallbacks ids]
  (let [ids      (set ids)
        replace  (fn [objects]
                   (reduce-kv (fn [result id shape]
                                (if-let [fallback (and (owned-type? ids shape)
                                                       (get fallbacks (:type shape)))]
                                  (assoc result id (fallback shape objects))
                                  result))
                              objects
                              objects))
        replace* #(d/update-when % :objects replace)]
    (-> data
        (d/update-when :pages-index d/update-vals replace*)
        (d/update-when :components d/update-vals replace*))))

(defn remove-experiment-data
  "Returns `data` without any data of the experiments `ids`: every map
  entry whose key, or whose value, is a keyword of theirs, and every
  keyword of theirs in a vector or a set (such as a shape's touched
  groups), at any depth. Records, ordered maps and sets keep their type.
  When `data` is file data, shapes of the experiments' types go first,
  as `remove-experiment-shapes` removes them, with the components whose
  main shape is one of them. Needs no experiment code."
  [data ids]
  (let [ids    (set ids)
        data   (cond-> data
                 (map? data) (remove-experiment-containers ids))
        owned? (fn [value]
                 (contains? ids (get-experiment-id value)))]
    (letfn [(walk [value]
              (cond
                (map? value)
                (reduce-kv (fn [result k v]
                             (if (or (owned? k) (owned? v))
                               (dissoc result k)
                               (let [v' (walk v)]
                                 (if (identical? v v')
                                   result
                                   (assoc result k v')))))
                           value
                           value)

                (or (vector? value) (set? value))
                (let [value' (into (empty value)
                                   (comp (remove owned?) (map walk))
                                   value)]
                  (if (= value value') value value'))

                :else
                value))]
      (walk data))))

(defn exclude-experiments
  "Returns the file's Kitchen data after removing `ids` from the file:
  the file no longer requires them and, with `exclude`, it excludes
  them, so pastes and library syncs don't bring their data back."
  [kitchen ids exclude]
  (let [kitchen (apply update (or kitchen {}) :required dissoc ids)]
    (cond-> kitchen
      exclude (update :excluded (fnil into #{}) ids))))

(defn include-experiment
  "Returns the file's Kitchen data without the exclusion of `id`."
  [kitchen id]
  (update (or kitchen {}) :excluded (fnil disj #{}) id))

;; ---- Keeping data out of a file

(defn- remove-experiment-shape-changes
  "Returns `changes` without the shapes of the experiments' types: their
  `:add-obj` goes, every later change to them goes, and shapes added
  inside one of them are added to its parent instead."
  [changes ids]
  (let [ids (set ids)]
    (loop [changes (seq changes)
           removed {}
           result  []]
      (if-let [{:keys [type id obj] :as change} (first changes)]
        (cond
          (and (= :add-obj type) (owned-type? ids obj))
          (recur (rest changes)
                 (assoc removed id (let [{:keys [parent-id frame-id]} change]
                                     {:parent-id (or (get-in removed [parent-id :parent-id]) parent-id)
                                      :frame-id  (or (get-in removed [frame-id :frame-id]) frame-id)}))
                 result)

          (contains? removed id)
          (recur (rest changes) removed result)

          (= :add-obj type)
          (let [{:keys [parent-id frame-id]} change
                change (cond-> change
                         (contains? removed parent-id)
                         (-> (assoc :parent-id (get-in removed [parent-id :parent-id]))
                             (assoc-in [:obj :parent-id] (get-in removed [parent-id :parent-id])))

                         (contains? removed frame-id)
                         (-> (assoc :frame-id (get-in removed [frame-id :frame-id]))
                             (assoc-in [:obj :frame-id] (get-in removed [frame-id :frame-id]))))]
            (recur (rest changes) removed (conj result change)))

          (= :mov-objects type)
          (let [shapes (into [] (remove #(contains? removed %)) (:shapes change))]
            (recur (rest changes)
                   removed
                   (if (or (empty? shapes) (contains? removed (:parent-id change)))
                     result
                     (conj result (assoc change :shapes shapes)))))

          :else
          (recur (rest changes) removed (conj result change)))
        result))))

(defn remove-experiment-changes
  "Returns `changes` without data of the experiments `ids`: shapes of
  their types go, as `remove-experiment-shape-changes` removes them,
  changes of their types go, `:set` operations on their attributes, or
  that set one of their keywords, go, and their data inside the other
  changes is removed as `remove-experiment-data` removes it."
  [changes ids]
  (let [ids    (set ids)
        owned? (fn [value]
                 (contains? ids (get-experiment-id value)))]
    (into []
          (comp (remove (comp owned? :type))
                (map (fn [change]
                       (cond-> change
                         (contains? change :operations)
                         (update :operations
                                 (fn [operations]
                                   (into []
                                         (remove #(and (= :set (:type %))
                                                       (or (owned? (:attr %))
                                                           (owned? (:val %)))))
                                         operations))))))
                (map #(remove-experiment-data % ids)))
          (remove-experiment-shape-changes changes ids))))

(defn get-unaccepted-ids
  "Returns the set of experiments whose data in `data` a file with the
  Kitchen data `kitchen` doesn't take: not installed, turned off by the
  set `disabled`, or excluded by the file."
  [installed kitchen data disabled]
  (into #{}
        (map :id)
        (get-requirement-problems installed kitchen (get-experiment-ids data) disabled)))
