;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.logic.library-swap
  "Replace a library with another one, linked or missing, and attach back the
  copies that lost their component.

  The functions that change a file return the new file. `generate-changes`
  then gives the changes between two files, with their undo."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.repair :as cfr]
   [app.common.files.tokens :as cfo]
   [app.common.files.validate :as cfv]
   [app.common.logic.libraries :as cll]
   [app.common.path-names :as cpn]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.library :as ctl]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.typography :as cty]
   [app.common.uuid :as uuid]
   [clojure.set :as set]
   [cuerdas.core :as str]))

(def ^:private min-similarity
  "Below it, two trees of shapes are too different to suggest one for the other."
  0.6)

;; --- Trees of shapes

(defn- children
  [objects shape]
  (into [] (keep #(get objects %)) (:shapes shape)))

(defn- descendants-seq
  [objects shape]
  (mapcat #(tree-seq (comp seq :shapes) (partial children objects) %)
          (children objects shape)))

(defn- structure
  "The types and names of all the shapes below `shape`. Two trees with equal
  structures can be matched shape by shape."
  [objects shape]
  [(:type shape)
   (mapv (fn [child] [(:name child) (structure objects child)])
         (children objects shape))])

(defn- layer-features
  "The type and name of each shape below `shape`, with its depth."
  ([objects shape] (layer-features objects shape 0))
  ([objects shape depth]
   (mapcat (fn [child]
             (cons [depth (:type child) (:name child)]
                   (layer-features objects child (inc depth))))
           (children objects shape))))

(defn- round
  [value]
  (some-> value (+ 0.5) int))

(defn- look-features
  "What tells apart the variants of a component: sizes and colors."
  [objects shape]
  (into [[:root (round (:width shape)) (round (:height shape))]
         [:root (map :color (cts/get-all-colors shape))]]
        (mapcat (fn [child]
                  [[(:name child) (round (:width child)) (round (:height child))]
                   [(:name child) (map :color (cts/get-all-colors child))]]))
        (descendants-seq objects shape)))

(defn- features
  "The layer and look features of `shape`, counted, to compare it with others."
  [objects shape]
  {:layers (frequencies (layer-features objects shape))
   :look   (frequencies (look-features objects shape))})

(defn- similarity-of
  "How much two collections, counted with `frequencies`, have in common, from
  0 to 1."
  [count-a count-b]
  (let [total  (+ (reduce + (vals count-a)) (reduce + (vals count-b)))
        common (reduce-kv (fn [acc item n] (+ acc (min n (get count-b item 0)))) 0 count-a)]
    (if (zero? total)
      1
      (/ (* 2.0 common) total))))

(defn- similarity
  "How much a shape, given its `looks`, as `features` gives them, looks like
  `main`."
  [looks main]
  (let [main-looks (deref (:features main))]
    (+ (* 0.8 (similarity-of (:layers looks) (:layers main-looks)))
       (* 0.2 (similarity-of (:look looks) (:look main-looks))))))

;; --- Index of the libraries where replacements are searched

(defn- normalize-name
  [name]
  (-> (str/lower (or name ""))
      (str/replace #"\s*/\s*" " / ")
      (str/trim)))

(defn- component-name
  [component]
  (->> (:variant-properties component)
       (map :value)
       (remove str/blank?)
       (str/join ", ")
       (conj [(cpn/merge-path-item (:path component) (:name component))])
       (remove str/blank?)
       (str/join " - ")))

(defn- make-main
  [library component]
  (let [data (:data library)]
    (when-let [root (ctf/get-component-root data component)]
      (let [objects (:objects (ctf/get-component-page data component))]
        {:library-id (:id library)
         :component-id (:id component)
         :component component
         :name (component-name component)
         :root root
         :objects objects
         :size (count (descendants-seq objects root))
         ;; Computed once, and only for the mains that are compared
         :features (delay (features objects root))}))))

(defn- add-main-to-index
  [index {:keys [objects root component library-id] :as main}]
  (let [add-name (fn [names name]
                   (update-in names [(normalize-name name) library-id] (fnil conj #{}) (:component-id main)))]
    (-> index
        (update :mains assoc (:component-id main) main)
        (update :owners into
                (map (fn [shape] [(:id shape) (:component-id main)]))
                (cons root (descendants-seq objects root)))
        (update :full-names add-name (:name main))
        (update :names add-name (:name component))
        (update :names add-name (:name root))
        (update :names add-name (cpn/merge-path-item (:path component) (:name component))))))

(defn make-index
  "Index the components of `candidates`, the libraries where to search the
  replacements. The first ones have priority."
  [candidates]
  (reduce (fn [index library]
            (reduce add-main-to-index
                    index
                    (keep (partial make-main library)
                          (ctkl/components-seq (:data library)))))
          {:mains {} :owners {} :full-names {} :names {} :order (mapv :id candidates)}
          (reverse candidates)))

(defn- ids-by-name
  "The ids of the mains with the name `name` in `names`, `:names` or
  `:full-names`, of the first library that has some."
  [index names name]
  (let [by-library (get-in index [names (normalize-name name)])]
    (some #(not-empty (get by-library %)) (:order index))))

;; --- Copies of a library

(defn- copy-head?
  [shape]
  (and (ctk/instance-head? shape)
       (ctk/in-component-copy? shape)))

(defn- follows-parent?
  "Whether the component of `shape`, a copy head, is the one that the main of
  the copy that contains it has in the same place."
  [objects shape]
  (and (not (ctk/instance-root? shape))
       (nil? (ctk/get-swap-slot shape))
       (ctk/in-component-copy? (get objects (:parent-id shape)))))

(defn- copy-heads
  "All the copy heads of the file, with their page and its objects."
  [file]
  (for [[page-id page] (get-in file [:data :pages-index])
        shape          (vals (:objects page))
        :when          (copy-head? shape)]
    {:shape shape :page-id page-id :objects (:objects page)}))

(defn- missing?
  [file libraries shape]
  (and (not= (:component-file shape) (:id file))
       (nil? (ctf/resolve-component shape file libraries {:include-deleted? true}))))

(defn- map-vals
  "`f` applied to the values of `m`, to use with `->>`."
  [f m]
  (update-vals m f))

(def ^:private typography-attrs
  [:font-id :font-family :font-variant-id :font-size :font-weight :font-style
   :line-height :letter-spacing :text-transform])

(defn- shape-asset-refs
  "The colors and typographies of libraries that `shape` uses, as maps of
  their `:type`, `:library-id`, `:id` and `:value` in the shape."
  [shape]
  (concat
   (for [color (cts/get-all-colors shape)
         :when (and (some? (:ref-id color)) (some? (:ref-file color)))]
     {:type :colors
      :library-id (:ref-file color)
      :id (:ref-id color)
      :value (dissoc color :ref-id :ref-file)})
   (when (and (= :text (:type shape)) (some? (:content shape)))
     (for [node (txt/node-seq (:content shape))
           :when (and (some? (:typography-ref-id node)) (some? (:typography-ref-file node)))]
       {:type :typographies
        :library-id (:typography-ref-file node)
        :id (:typography-ref-id node)
        :value (select-keys node typography-attrs)}))))

(defn- asset-refs
  "The colors and typographies of libraries used in the pages of `file`, each
  with the `:shape` and the `:page-id` that use it."
  [file]
  (for [[page-id page] (get-in file [:data :pages-index])
        shape          (vals (:objects page))
        ref            (shape-asset-refs shape)]
    (assoc ref :shape shape :page-id page-id)))

(defn- missing-asset?
  [file libraries {:keys [type library-id id]}]
  (and (not= library-id (:id file))
       (nil? (get-in libraries [library-id :data type id]))))

(defn get-missing-libraries
  "The libraries used in `file` whose components, colors or typographies are
  missing, either because the library is not linked or because it does not
  have them, and the library that is the tokens source when it is not linked.
  `:copies` counts the copies that do not depend on another one, `:colors`
  and `:typographies` the missing ones, `:tokens?` tells whether the library
  is the tokens source, and `:shapes` gives the `:page-id` and `:id` of the
  copies and of the shapes that use the missing colors and typographies."
  [file libraries]
  (let [shape-ref (fn [{:keys [shape page-id]}] {:page-id page-id :id (:id shape)})

        ;; A copy without library is broken, not missing a library
        copies
        (->> (copy-heads file)
             (filter #(some? (get-in % [:shape :component-file])))
             (filter #(missing? file libraries (:shape %)))
             (group-by #(get-in % [:shape :component-file]))
             (map-vals (fn [heads]
                         (let [heads (remove #(follows-parent? (:objects %) (:shape %)) heads)]
                           {:copies (count heads)
                            :components (count (into #{} (map #(get-in % [:shape :component-id])) heads))
                            :shapes (mapv shape-ref heads)}))))

        assets
        (->> (asset-refs file)
             (filter #(missing-asset? file libraries %))
             (group-by :library-id)
             (map-vals (fn [refs]
                         {:colors (count (into #{} (comp (filter #(= :colors (:type %))) (map :id)) refs))
                          :typographies (count (into #{} (comp (filter #(= :typographies (:type %))) (map :id)) refs))
                          :shapes (into [] (comp (map shape-ref) (distinct)) refs)})))

        tokens-source (get-in file [:data :tokens-source])
        tokens
        (when (and (some? tokens-source)
                   (not= tokens-source (:id file))
                   (not (contains? libraries tokens-source)))
          {tokens-source {:tokens? true}})]

    (->> (merge-with (fn [a b]
                       (-> (merge a b)
                           (assoc :shapes (into [] (distinct) (concat (:shapes a) (:shapes b))))))
                     copies assets tokens)
         (keep (fn [[library-id info]]
                 (let [info (merge {:copies 0 :components 0 :colors 0 :typographies 0 :shapes []} info)]
                   (when (or (pos? (:copies info)) (pos? (:colors info)) (pos? (:typographies info)) (:tokens? info))
                     (assoc info
                            :id library-id
                            :name (get-in libraries [library-id :name]))))))
         (sort-by (juxt (comp - :copies) (comp - count :shapes)))
         (vec))))

;; --- Search of the replacements

(defn- find-by-id
  [index component-id]
  (when-let [main (get-in index [:mains component-id])]
    {:main main :reason :id}))

(defn- find-by-nested-ref
  "A nested copy refers to the copy that the main of its parent contains, which
  tells its component."
  [index library-objects heads]
  (some (fn [{:keys [shape]}]
          (let [ref-shape (some #(get % (:shape-ref shape)) library-objects)]
            (when-let [main (get-in index [:mains (:component-id ref-shape)])]
              {:main main :reason :layers})))
        heads))

(defn- find-by-layers
  "The main that contains most of the shapes that the copies refer to."
  [index heads]
  (let [votes (->> heads
                   (mapcat (fn [{:keys [shape objects]}]
                             (cons shape (descendants-seq objects shape))))
                   (keep #(get-in index [:owners (:shape-ref %)]))
                   (frequencies)
                   (sort-by val >))
        [[component-id votes1] [_ votes2]] votes]
    (when (and (some? component-id) (not= votes1 votes2))
      {:main (get-in index [:mains component-id]) :reason :layers})))

(defn- find-by-name
  [index component heads]
  (let [ids (if (some? component)
              (ids-by-name index :full-names (component-name component))
              (ids-by-name index :names (:name (:shape (first heads)))))]
    (when (= 1 (count ids))
      {:main (get-in index [:mains (first ids)]) :reason :name})))

(defn- find-by-structure
  "The main most similar to the copy. With several mains of the same name, as
  the variants of a component, only those are compared."
  [index component heads]
  (let [{:keys [shape objects]} (first heads)
        size     (count (descendants-seq objects shape))
        ids      (ids-by-name index :names (or (:name component) (:name shape)))
        looks    (features objects shape)
        mains    (if (seq ids)
                   (map (:mains index) ids)
                   (->> (vals (:mains index))
                        (filter (fn [{main-size :size}]
                                  (and (pos? main-size)
                                       (<= (* 0.5 main-size) size (* 2 main-size)))))))
        [score main] (->> mains
                          (map (fn [main] [(similarity looks main) main]))
                          (sort-by first >)
                          (first))]
    (when (and (some? main) (>= score min-similarity))
      {:main main :reason :structure :similarity score})))

(defn- format-match
  [{:keys [main reason similarity]}]
  (d/without-nils
   {:library-id (:library-id main)
    :component-id (:component-id main)
    :name (:name main)
    :reason reason
    :similarity similarity}))

(defn find-replacements
  "For each component of the library `source-id` used in `file`, search its
  replacement in `candidates`. Each result has a `:replacement`, if any, with
  the `:reason` why it was chosen: `:id`, `:layers` or `:name` are safe,
  `:structure` is only a suggestion. A result without `:copies` is only used
  inside other copies. `:sample` gives the `:page-id` and `:id` of one of
  them."
  [file libraries source-id candidates]
  (let [index   (make-index candidates)
        objects (for [library candidates
                      [_ page] (get-in library [:data :pages-index])]
                  (:objects page))]
    (->> (copy-heads file)
         (filter #(= source-id (get-in % [:shape :component-file])))
         (group-by #(get-in % [:shape :component-id]))
         (map (fn [[component-id heads]]
                (let [top-heads (remove #(follows-parent? (:objects %) (:shape %)) heads)
                      component (ctkl/get-component (get-in libraries [source-id :data]) component-id true)
                      match     (or (find-by-id index component-id)
                                    (find-by-nested-ref index objects (remove (set top-heads) heads))
                                    (when (seq top-heads)
                                      (or (find-by-layers index top-heads)
                                          (find-by-name index component top-heads)
                                          (find-by-structure index component top-heads))))]
                  (cond-> {:component-id component-id
                           :name (if (some? component)
                                   (component-name component)
                                   (:name (:shape (first heads))))
                           :copies (count top-heads)
                           ;; A copy to show when the component is missing
                           :sample (let [{:keys [shape page-id]} (or (first top-heads) (first heads))]
                                     {:page-id page-id :id (:id shape)})}
                    (some? match)
                    (assoc :replacement (format-match match))))))
         (sort-by (comp normalize-name :name))
         (vec))))

(defn safe-replacement?
  [{:keys [replacement]}]
  (contains? #{:id :layers :name} (:reason replacement)))

;; --- Search of the replacements of colors and typographies

(defn- asset-name
  [asset]
  (cpn/merge-path-item (:path asset) (:name asset)))

(defn- color-value
  [color]
  [(some-> (:color color) str/lower) (or (:opacity color) 1) (:gradient color) (get-in color [:image :id])])

(defn- typography-value
  [typography]
  (mapv #(some-> (get typography %) str) [:font-id :font-variant-id :font-size :line-height
                                          :letter-spacing :text-transform]))

(def ^:private asset-value
  {:colors color-value
   :typographies typography-value})

(defn- find-asset
  "The only asset of the first library of `candidates` that has one, and only
  one, for which `pred` is true."
  [candidates asset-type pred reason]
  (some (fn [library]
          (let [found (filter pred (vals (get-in library [:data asset-type])))]
            (when (= 1 (count found))
              (let [asset (first found)]
                {:library-id (:id library)
                 :id (:id asset)
                 :name (asset-name asset)
                 :value asset
                 :reason reason}))))
        candidates))

(defn- find-asset-replacement
  "The asset of `candidates` that replaces the asset `id`, searched by id, then
  by name when the old one is known, then by value."
  [candidates asset-type id asset sample]
  (let [value-of (get asset-value asset-type)
        value    (value-of (or asset sample))]
    (or (find-asset candidates asset-type #(= id (:id %)) :id)
        (when (some? asset)
          (let [name (normalize-name (asset-name asset))]
            (find-asset candidates asset-type #(= name (normalize-name (asset-name %))) :name)))
        (find-asset candidates asset-type #(= value (value-of %)) :value))))

(defn find-asset-replacements
  "For each color and typography of the library `source-id` used in `file`,
  search its replacement in `candidates`. Gives a map with the `:colors` and
  the `:typographies`, each one with its `:id`, its `:name` when the library is
  there, the number of shapes that use it as `:uses`, its `:value` and its
  `:replacement`, if any, with the `:reason` why it was chosen: `:id`, `:name`
  or `:value`."
  [file libraries source-id candidates]
  (let [refs (->> (asset-refs file)
                  (filter #(= source-id (:library-id %)))
                  (group-by (juxt :type :id)))]
    (reduce-kv (fn [result [asset-type id] refs]
                 (let [asset (get-in libraries [source-id :data asset-type id])
                       match (find-asset-replacement candidates asset-type id asset (:value (first refs)))]
                   (update result asset-type conj
                           (cond-> {:id id
                                    :name (some-> asset asset-name)
                                    :uses (count (into #{} (map (comp :id :shape)) refs))
                                    :value (or asset (:value (first refs)))}
                             (some? match)
                             (assoc :replacement match)))))
               {:colors [] :typographies []}
               refs)))

;; --- Match of the shapes of a copy with those of a main

(defn- same-kind?
  [shape main-shape]
  (and (= (:type shape) (:type main-shape))
       (= (ctk/instance-head? shape) (ctk/instance-head? main-shape))))

(defn- take-match
  "Match the first free main shape that `pred` accepts for each free shape."
  [[pairs shapes main-shapes] pred]
  (reduce (fn [[pairs pending main-shapes] shape]
            (if-let [main-shape (d/seek #(pred shape %) main-shapes)]
              [(conj pairs [shape main-shape]) pending (into [] (remove #(= (:id %) (:id main-shape))) main-shapes)]
              [pairs (conj pending shape) main-shapes]))
          [pairs [] main-shapes]
          shapes))

(defn- slot-key
  "What a swapped copy that takes the place of `main-shape` has as swap slot."
  [main-shape]
  (or (ctk/get-swap-slot main-shape) (:id main-shape)))

(defn- positions
  [shapes]
  (into {} (map-indexed (fn [index shape] [(:id shape) index])) shapes))

(defn- match-children
  "Pairs of children of a copy and of a main, and the remaining children of
  both: by reference, by swap slot, by name, then by type at the same place.
  `old-shape` gives the shape of the old main that a swap slot names, when
  its library is there."
  [shapes main-shapes old-shape]
  (let [position      (positions shapes)
        main-position (positions main-shapes)]
    (-> [[] shapes main-shapes]
        (take-match (fn [shape main-shape]
                      (and (= (:shape-ref shape) (:id main-shape))
                           (same-kind? shape main-shape))))
        ;; The slot names a shape of the main, of the new library or of the
        ;; old one: then the shape of the new main with the same name
        (take-match (fn [shape main-shape]
                      (when-let [slot (ctk/get-swap-slot shape)]
                        (or (= slot (slot-key main-shape))
                            (let [old (old-shape slot)]
                              (and (some? old)
                                   (= (:name old) (:name main-shape))
                                   (same-kind? old main-shape)))))))
        (take-match (fn [shape main-shape]
                      (and (= (:name shape) (:name main-shape))
                           (same-kind? shape main-shape))))
        ;; Renamed in the new main, or a swapped copy without its old main
        (take-match (fn [shape main-shape]
                      (and (= (position (:id shape)) (main-position (:id main-shape)))
                           (same-kind? shape main-shape)))))))

(defn- link-shape
  [shape main-shape]
  (cond-> (assoc shape :shape-ref (:id main-shape))
    (ctk/instance-head? main-shape)
    (assoc :component-id (:component-id main-shape)
           :component-file (:component-file main-shape))))

(defn- link-children
  "Make the shapes below `shape` refer to those below `main-shape`. The swapped
  copies keep their component, which does not come from the main, and take
  the place of the shape of the new main."
  [objects shape main-objects main-shape old-shape]
  (let [[pairs] (match-children (children objects shape) (children main-objects main-shape) old-shape)]
    (reduce (fn [objects [child main-child]]
              (if (some? (ctk/get-swap-slot child))
                (update objects (:id child)
                        #(-> (ctk/remove-swap-slot %)
                             (ctk/set-swap-slot (slot-key main-child))))
                (-> objects
                    (update (:id child) link-shape main-child)
                    (link-children child main-objects main-child old-shape))))
            objects
            pairs)))

(defn- link-copy
  "Make the shape a copy of `main`, and the shapes below it refer to its shapes."
  [objects shape-id {:keys [library-id component-id root] :as main} old-shape]
  (-> objects
      (update shape-id assoc
              :component-id component-id
              :component-file library-id
              :shape-ref (:id root))
      (link-children (get objects shape-id) (:objects main) root old-shape)))

;; --- Replacement of a library

(defn- get-asset-library
  "The id of the first library of `candidates` that has the asset."
  [candidates asset-type asset-id]
  (:id (d/seek #(some? (get-in % [:data asset-type asset-id])) candidates)))

(defn- replace-assets
  "Make the colors and typographies of `source-id` used in the shape come from
  `candidates`, with the look they have there. `assets` maps the asset types to
  maps of the ids of the old assets to the `:library-id` and `:id` of the new
  ones. Without them, an asset comes from the library of `candidates` that has
  one with the same id, if any."
  [shape source-id candidates assets]
  (let [libraries (d/index-by :id candidates)

        get-replacement
        (fn [asset-type ref-file ref-id]
          (when (= source-id ref-file)
            (if (some? assets)
              (let [{:keys [library-id id] :as replacement} (get-in assets [asset-type ref-id])]
                (when (some? (get-in libraries [library-id :data asset-type id]))
                  replacement))
              (when-let [library-id (get-asset-library candidates asset-type ref-id)]
                {:library-id library-id :id ref-id}))))

        color-libraries (volatile! #{})

        replace-color
        (fn [item position color _ attach-fn _]
          (if-let [{:keys [library-id id]} (get-replacement :colors (:ref-file color) (:ref-id color))]
            (do (vswap! color-libraries conj library-id)
                (attach-fn item position id library-id))
            item))

        replace-typography
        (fn [node]
          (if-let [{:keys [library-id id]} (get-replacement :typographies (:typography-ref-file node) (:typography-ref-id node))]
            (-> node
                (merge (select-keys (get-in libraries [library-id :data :typographies id]) typography-attrs))
                (assoc :typography-ref-id id :typography-ref-file library-id))
            node))

        shape
        (cond-> shape
          (cts/uses-library-colors? shape source-id)
          (cts/process-shape-colors replace-color)

          (and (= :text (:type shape)) (some? (:content shape)))
          (update :content #(txt/transform-nodes replace-typography %)))]

    ;; The new colors give their look to the shape
    (reduce (fn [shape library-id]
              (ctl/sync-colors shape library-id (get-in libraries [library-id :data :colors])))
            shape
            @color-libraries)))

(defn- shape-finder
  "A function that gives the shape of the pages of `library` with an id, if
  the library is there."
  [library]
  (let [pages (vals (get-in library [:data :pages-index]))]
    (fn [id]
      (some #(get-in % [:objects id]) pages))))

(defn- follow-local-mains
  "Make the nested copies of `source-id` that follow a shape of the file take
  its component, when the swap changed it: those in the copies of a local
  component whose main has a replaced copy. Those that follow a library
  stay as they are, as the copy that contains them."
  [file source-id]
  (loop [file  file
         heads (into {}
                     (for [[page-id page] (get-in file [:data :pages-index])
                           shape          (vals (:objects page))
                           :when          (ctk/instance-head? shape)]
                       [(:id shape) [page-id shape]]))]
    ;; A copy can follow another one that follows a main: until none changes
    (let [updates (for [[id [page-id shape]] heads
                        :when (and (copy-head? shape)
                                   (= source-id (:component-file shape))
                                   (follows-parent? (get-in file [:data :pages-index page-id :objects]) shape))
                        :let  [[_ ref] (get heads (:shape-ref shape))]
                        :when (and (some? ref) (not= source-id (:component-file ref)))]
                    [id page-id (assoc shape
                                       :component-id (:component-id ref)
                                       :component-file (:component-file ref))])]
      (if (empty? updates)
        file
        (recur (reduce (fn [file [id page-id shape]]
                         (assoc-in file [:data :pages-index page-id :objects id] shape))
                       file
                       updates)
               (reduce (fn [heads [id page-id shape]]
                         (assoc heads id [page-id shape]))
                       heads
                       updates))))))

(defn replace-library
  "Replace the copies of components of the library `source-id` by copies of the
  components in `replacements`, a map of component ids to maps with the
  `:library-id` and `:component-id` of the new one. The copies keep their look.
  The copies inside them follow, but a swapped one keeps its component, in
  the same place. The colors and typographies that are also in `candidates`
  come from them, or those of `assets`, as `replace-assets` takes them, when
  given. `source` is the library `source-id`, when it is there."
  ([file source-id candidates replacements]
   (replace-library file source-id candidates replacements nil nil))
  ([file source-id candidates replacements assets]
   (replace-library file source-id candidates replacements assets nil))
  ([file source-id candidates replacements assets source]
   (let [index     (make-index candidates)
         old-shape (shape-finder source)
         get-main  (fn [shape]
                     (when (and (copy-head? shape)
                                (= source-id (:component-file shape)))
                       (when-let [{:keys [component-id]} (get replacements (:component-id shape))]
                         (get-in index [:mains component-id]))))

         ;; The nested copies that follow their parent are linked with it
         replace-in-page
         (fn [page]
           (let [objects (:objects page)
                 objects (reduce (fn [objects shape]
                                   (if-let [main (when-not (follows-parent? objects shape)
                                                   (get-main shape))]
                                     (link-copy objects (:id shape) main old-shape)
                                     objects))
                                 objects
                                 (vals objects))]
             (assoc page :objects
                    (reduce-kv (fn [objects id shape]
                                 (let [shape' (replace-assets shape source-id candidates assets)]
                                   (cond-> objects
                                     (not= shape shape')
                                     (assoc id shape'))))
                               objects
                               objects))))]

     (-> (update-in file [:data :pages-index] d/update-vals replace-in-page)
         (follow-local-mains source-id)))))

(defn uses-library?
  "Whether `file` takes its tokens from the library `library-id`, or a shape of
  it, in its pages or its deleted components, uses a component, a color or a
  typography of the library."
  [file library-id]
  (let [data (:data file)]
    (or (= library-id (:tokens-source data))
        (->> (concat (vals (:pages-index data)) (vals (:components data)))
             (mapcat (comp vals :objects))
             (some #(or (ctk/uses-library-components? % library-id)
                        (cts/uses-library-colors? % library-id)
                        (cty/uses-library-typographies? % library-id)))
             (boolean)))))

;; --- Copies that lost their component

(defn replaced-copies
  "The copies that `replace-library` made copies of another library, as maps
  of their `:page-id` and `:id`, but those that follow the copy that contains
  them: syncing a copy syncs them."
  [file file' source-id]
  (for [{:keys [shape page-id]} (copy-heads file)
        :when (= source-id (:component-file shape))
        :let  [objects' (get-in file' [:data :pages-index page-id :objects])
               shape'   (get objects' (:id shape))]
        :when (and (some? shape')
                   (not= source-id (:component-file shape'))
                   (not (follows-parent? objects' shape')))]
    {:page-id page-id :id (:id shape)}))

(defn find-detached-copies
  "Boards of `file` that look like copies detached from a component of
  `candidates`: the shapes below them have the same types and names. With
  several components like that, as the variants of one, choose the one that
  looks the most like the board."
  [file candidates]
  (let [index      (make-index candidates)
        structures (->> (vals (:mains index))
                        (filter #(seq (:shapes (:root %))))
                        (group-by #(structure (:objects %) (:root %))))

        find-match
        (fn [objects shape]
          (when-let [mains (get structures (structure objects shape))]
            (let [looks        (features objects shape)
                  [score main] (->> mains
                                    (map (fn [main] [(similarity looks main) main]))
                                    (sort-by first >)
                                    (first))]
              {:main main :reason :structure :similarity score})))

        find-in-shape
        (fn find-in-shape [page shape]
          (when-not (or (ctk/instance-head? shape)
                        (ctk/in-component-copy? shape)
                        (ctk/is-variant-container? shape))
            (let [objects (:objects page)
                  match   (when (and (= :frame (:type shape)) (seq (:shapes shape)))
                            (find-match objects shape))]
              (if (some? match)
                [{:page-id (:id page)
                  :shape-id (:id shape)
                  :name (:name shape)
                  :replacement (format-match match)}]
                (mapcat #(find-in-shape page %) (children objects shape))))))]

    (into []
          (mapcat (fn [page-id]
                    (let [page (get-in file [:data :pages-index page-id])
                          root (get-in page [:objects uuid/zero])]
                      (mapcat #(find-in-shape page %) (children (:objects page) root)))))
          (get-in file [:data :pages]))))

(defn- close?
  [a b]
  (< (abs (- (or a 0) (or b 0))) 0.5))

(defn- geometry-override?
  [shape root main-shape main-root]
  (let [offset (fn [shape root attr] (- (or (get shape attr) 0) (or (get root attr) 0)))]
    (not (and (close? (:width shape) (:width main-shape))
              (close? (:height shape) (:height main-shape))
              (close? (:rotation shape) (:rotation main-shape))
              (close? (offset shape root :x) (offset main-shape main-root :x))
              (close? (offset shape root :y) (offset main-shape main-root :y))))))

(defn- get-overrides
  "The touched groups of `shape` as a copy of `main-shape`: everything that
  differs is an override, so that updating the component does not change it."
  [shape root main-shape main-root]
  (let [type   (:type shape)
        groups (into #{}
                     (keep (fn [attr]
                             (let [group (ctk/resolve-sync-group type attr)]
                               (when (and (some? group)
                                          (not= group :geometry-group)
                                          (not= (get shape attr) (get main-shape attr)))
                                 group))))
                     (keys ctk/sync-attrs))]
    (cond-> groups
      (and (= :text type) (not= (:content shape) (:content main-shape)))
      (set/union (txt/get-diff-type (:content shape) (:content main-shape)))

      (geometry-override? shape root main-shape main-root)
      (conj :geometry-group))))

(defn- attach-shape
  [objects shape root {main-objects :objects main-root :root :as main} main-shape]
  (let [touched (get-overrides shape root main-shape main-root)]
    (reduce (fn [objects [child main-child]]
              (attach-shape objects child root main main-child))
            (assoc objects (:id shape)
                   (if (seq touched)
                     (assoc (link-shape shape main-shape) :touched touched)
                     (dissoc (link-shape shape main-shape) :touched)))
            (map vector (children objects shape) (children main-objects main-shape)))))

(defn attach-copies
  "Make each board in `items`, as `find-detached-copies` returns them, a copy of
  its component again."
  [file candidates items]
  (let [index (make-index candidates)]
    (reduce (fn [file {:keys [page-id shape-id replacement]}]
              (let [main (get-in index [:mains (:component-id replacement)])]
                (update-in file [:data :pages-index page-id :objects]
                           (fn [objects]
                             (let [root (get objects shape-id)]
                               (-> (attach-shape objects root root main (:root main))
                                   (update shape-id assoc
                                           :component-id (:component-id main)
                                           :component-file (:library-id main)
                                           :component-root true)))))))
            file
            items)))

;; --- Colors and typographies that lost their library

(defn- in-copy?
  "The colors and typographies of a copy come from its component."
  [shape]
  (or (ctk/instance-head? shape) (ctk/in-component-copy? shape)))

(defn- detached-values
  "The plain colors, without gradient or image, and the typographies of the
  texts of `shape` that do not come from a library, as maps of their `:type`
  and their `:key`, the value that a library asset must have to match."
  [shape]
  (concat
   (for [color (cts/get-all-colors shape)
         :when (and (nil? (:ref-id color))
                    (some? (:color color))
                    (nil? (:gradient color))
                    (nil? (:image color)))]
     {:type :colors
      :key (color-value color)
      :value (dissoc color :ref-id :ref-file)})
   (when (and (= :text (:type shape)) (some? (:content shape)))
     (for [node (txt/node-seq txt/is-text-node? (:content shape))
           :when (and (nil? (:typography-ref-id node)) (some? (:font-id node)))]
       {:type :typographies
        :key (typography-value node)
        :value (select-keys node typography-attrs)}))))

(defn- assets-by-value
  "The colors and the typographies of `candidates`, by type and by value."
  [candidates]
  (reduce (fn [result library]
            (reduce (fn [result [asset-type asset]]
                      (update-in result [asset-type ((get asset-value asset-type) asset)]
                                 (fnil conj [])
                                 {:library-id (:id library)
                                  :id (:id asset)
                                  :name (asset-name asset)
                                  :value asset
                                  :reason :value}))
                    result
                    (concat (map vector (repeat :colors) (vals (get-in library [:data :colors])))
                            (map vector (repeat :typographies) (vals (get-in library [:data :typographies]))))))
          {}
          candidates))

(defn find-detached-assets
  "The colors and typographies used in `file` without a library that have
  the same value as one of `candidates`. Gives a map with the `:colors` and
  the `:typographies`, each one with its `:id`, its `:key`, its `:value`, the
  number of shapes that use it as `:uses`, the `:replacement` found in the
  first library that has one and whether it is `:ambiguous?`, because several
  assets have this value."
  [file candidates]
  (let [index (assets-by-value candidates)
        found (for [page  (vals (get-in file [:data :pages-index]))
                    shape (vals (:objects page))
                    :when (not (in-copy? shape))
                    value (detached-values shape)]
                (assoc value :shape-id (:id shape)))]
    (reduce-kv (fn [result [asset-type key] values]
                 (if-let [matches (seq (get-in index [asset-type key]))]
                   (update result asset-type conj
                           ;; The value itself, that two assets cannot share
                           {:id (dm/str (d/name asset-type) "-" (str/replace (str/join "_" key) #"\s" "-"))
                            :key key
                            :value (:value (first values))
                            :uses (count (into #{} (map :shape-id) values))
                            :replacement (first matches)
                            :ambiguous? (> (count matches) 1)})
                   result))
               {:colors [] :typographies []}
               (group-by (juxt :type :key) found))))

(defn attach-assets
  "Make the colors and typographies used in `file` without a library come
  from one. `assets` maps the asset types to maps of their keys, as
  `find-detached-assets` gives them, to the `:library-id` and `:id` of the
  asset. As they have the same value, the shapes keep their look."
  [file assets]
  (let [attach-color
        (fn [item position color _ attach-fn _]
          (if-let [{:keys [library-id id]} (when (nil? (:ref-id color))
                                             (get-in assets [:colors (color-value color)]))]
            (attach-fn item position id library-id)
            item))

        attach-typography
        (fn [node]
          (if-let [{:keys [library-id id]} (when (and (nil? (:typography-ref-id node))
                                                      (some? (:font-id node)))
                                             (get-in assets [:typographies (typography-value node)]))]
            (assoc node :typography-ref-id id :typography-ref-file library-id)
            node))

        attach
        (fn [shape]
          (if (in-copy? shape)
            shape
            (cond-> (cts/process-shape-colors shape attach-color)
              (and (= :text (:type shape)) (some? (:content shape)))
              (update :content #(txt/transform-nodes txt/is-text-node? attach-typography %)))))]

    (update-in file [:data :pages-index] d/update-vals
               (fn [page] (update page :objects d/update-vals attach)))))

;; --- Tokens

(defn- applied-tokens
  "The names of the tokens applied to the shapes of `file`, with the number
  of shapes to which each one is applied."
  [file]
  (frequencies
   (for [page  (vals (get-in file [:data :pages-index]))
         shape (vals (:objects page))
         name  (distinct (vals (:applied-tokens shape)))]
     name)))

(defn- set-entries
  "The sets of `lib` whose names are in `names`, as `[[set-id tokens] ..]` in
  their order, the way the resolvers take them."
  [lib names]
  (into []
        (comp (filter #(contains? names (ctob/get-name %)))
              (map (fn [set] [(ctob/get-id set) (ctob/get-tokens- set)])))
        (ctob/get-sets lib)))

(defn- active-entries
  "The sets of `lib` that are active in `status`, or all of them without one."
  [{:keys [lib status]}]
  (if (some? status)
    (cfo/get-active-token-sets status lib)
    (set-entries lib (into #{} (map ctob/get-name) (ctob/get-sets lib)))))

(defn- theme-entries
  "The sets of each theme of `lib`, by the path of the theme."
  [lib]
  (into {}
        (comp (remove #(= ctob/hidden-theme-id (ctob/get-id %)))
              (map (fn [theme] [(ctob/get-theme-path theme) (set-entries lib (set (:sets theme)))])))
        (ctob/get-themes lib)))

(defn- resolved-values
  "The values of the tokens of `entries`, by their names, as `resolve` gives
  them, as text."
  [resolve entries]
  (into {}
        (map (fn [[name token]] [name (some-> (:resolved-value token) str)]))
        (resolve entries)))

(defn find-token-replacements
  "For each token applied in `file`, the token of the target library that
  replaces it: the one with the same name, or else the only one of the same
  type with the same value. `source` and `target` are maps with the `:lib` of
  tokens of a library and its `:status`, the themes and sets that are active.
  The source is nil when its library is missing. `resolve` gives the values
  of tokens from their sets, as `[[set-id tokens] ..]`, in a `:resolved-value`.

  Each item has the `:name`, the number of shapes that use it as `:uses`,
  its `:type` and its `:value` with the active themes, and the
  `:replacement`, if any, with the `:name`, `:value` and the `:reason`:
  `:name` or `:value`. A match by value is `:ambiguous?` when the two tokens
  do not have the same value in every theme that both libraries have."
  [file source target resolve]
  (let [source-tokens (some-> (:lib source) ctob/get-all-tokens-map)
        target-tokens (or (some-> (:lib target) ctob/get-all-tokens-map) {})
        source-values (if (some? source) (resolved-values resolve (active-entries source)) {})
        target-values (if (some? target) (resolved-values resolve (active-entries target)) {})

        ;; The values in each theme that both libraries have
        themes        (when (and (some? source) (some? target))
                        (let [source-themes (theme-entries (:lib source))
                              target-themes (theme-entries (:lib target))]
                          (for [path (keys source-themes)
                                :when (contains? target-themes path)]
                            [(delay (resolved-values resolve (get source-themes path)))
                             (delay (resolved-values resolve (get target-themes path)))])))

        same-in-themes?
        (fn [old-name new-name]
          (every? (fn [[old-values new-values]]
                    (= (get @old-values old-name) (get @new-values new-name)))
                  themes))

        find-by-value
        (fn [name]
          (let [value (get source-values name)
                type  (get-in source-tokens [name :type])
                found (when (some? value)
                        (filter (fn [[name' token]]
                                  (and (= type (:type token))
                                       (= value (get target-values name'))))
                                target-tokens))]
            (when (= 1 (count found))
              (let [name' (key (first found))]
                {:name name'
                 :value (get target-values name')
                 :reason :value
                 :ambiguous? (not (same-in-themes? name name'))}))))]

    (->> (applied-tokens file)
         (map (fn [[name uses]]
                (let [match (if (contains? target-tokens name)
                              {:name name :value (get target-values name) :reason :name}
                              (find-by-value name))]
                  (cond-> {:id name
                           :name name
                           :uses uses
                           :type (or (get-in source-tokens [name :type])
                                     (get-in target-tokens [name :type]))
                           :value (get source-values name)}
                    (some? match) (assoc :replacement match)))))
         (sort-by (juxt (comp some? :replacement) :name))
         (vec))))

(defn replace-tokens
  "Apply to the shapes of `file` the tokens of `renames`, a map of the names
  of the tokens applied to their new names. The others are no longer applied:
  the shapes keep their values, without a token."
  [file renames]
  (let [rename (fn [applied]
                 (reduce-kv (fn [result attr name]
                              (if-let [name' (get renames name)]
                                (assoc result attr name')
                                result))
                            {}
                            applied))]
    (update-in file [:data :pages-index] d/update-vals
               (fn [page]
                 (update page :objects d/update-vals
                         (fn [shape]
                           (if (seq (:applied-tokens shape))
                             (assoc shape :applied-tokens (rename (:applied-tokens shape)))
                             shape)))))))

;; --- Changes

(defn- changed-ids
  [objects objects']
  (into []
        (keep (fn [[id shape]]
                (when (not= shape (get objects id))
                  id)))
        objects'))

(defn repair
  "`file'`, a change of `file` in which only shapes have changed, with what
  makes it invalid repaired, as the swap slots of the nested copies that are
  not those of the main. Only the errors of the changed shapes and of those
  below them are repaired: the others were there before."
  [file file' libraries]
  (let [pages     (get-in file' [:data :pages-index])
        affected  (into #{}
                        (mapcat (fn [[page-id page]]
                                  (let [objects (:objects page)
                                        ids     (changed-ids (get-in file [:data :pages-index page-id :objects]) objects)]
                                    (concat ids (mapcat #(cfh/get-children-ids objects %) ids)))))
                        pages)
        changes   (into []
                        (keep (fn [[page-id page]]
                                (when (seq (changed-ids (get-in file [:data :pages-index page-id :objects])
                                                        (:objects page)))
                                  {:type :mod-obj :page-id page-id})))
                        pages)
        libraries (dissoc libraries (:id file))]
    (if (empty? affected)
      file'
      (:file (cfr/repair-file-until-valid
              file'
              libraries
              (fn [file _]
                (->> (cfv/validate-file-affected file libraries changes)
                     (filter #(contains? affected (:shape-id %)))
                     (not-empty))))))))

(defn generate-changes
  "The changes, with their undo, that turn `file` into `file'`, in which only
  shapes have changed. `repair` makes `file'` valid first."
  [changes file file']
  (reduce (fn [changes [page-id page']]
            (let [page (get-in file [:data :pages-index page-id])
                  ids  (changed-ids (:objects page) (:objects page'))]
              (if (seq ids)
                (-> changes
                    (pcb/with-page page)
                    (pcb/with-objects (:objects page))
                    (pcb/update-shapes ids
                                       #(get-in page' [:objects (:id %)])
                                       {:ignore-touched true}))
                changes)))
          changes
          (get-in file' [:data :pages-index])))

(defn generate-sync-changes
  "The changes that sync the `copies` of `file`, maps of their `:page-id` and
  `:id`, with their components in `libraries`. What was changed by hand in
  them stays."
  [changes file libraries copies]
  (reduce (fn [changes {:keys [page-id id]}]
            (let [container (ctn/get-container (:data file) :page page-id)]
              (-> changes
                  (pcb/with-container container)
                  (pcb/with-objects (:objects container))
                  (cll/generate-sync-shape-direct file libraries container id false))))
          changes
          copies))
