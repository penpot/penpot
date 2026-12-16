;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.kitchen.open
  "Open sets: sets core keeps closed that Kitchen experiments extend.

  In the woven tree, the weaver renames each of these core definitions
  to `<name>--core` and defines the original name as the value one of
  the `extend-*` functions returns for it. Core never calls this
  namespace: it only exists for the woven tree.

  Each experiment's data namespace defines a `contribution`:

      {:shape-attrs  {:exp.notes/note {:schema [:maybe :string]
                                       :sync-group :exp.notes/note-group}
                      :exp.notes/pin  {:schema ...
                                       :geometry true}}
       :page-attrs   {:exp.notes/pinned {:schema ...}}
       :file-attrs   {:exp.notes/settings {:schema ...}}
       :text-attrs   {:exp.notes/role {:level :span      ; :root, :paragraph
                                       :kind :style      ; or :content
                                       :schema ...}}
       :fill-attrs   {:exp.notes/faded {:schema :boolean
                                        :fill-bit 0}}
       :change-types {:exp.notes/add-note {:schema [:map ...]
                                           :process (fn [data change] ...)
                                           :library-change true}}
       :shape-types  {:exp.notes/sticker {:schema [:map ...]
                                          :editable-attrs #{:x :y ...}
                                          :read-mode {:measure :shape ...}}}
       :asset-types  {:exp.notes/styles {:schema [:map-of ::sm/uuid ...]
                                         :ref :exp.notes/style
                                         :sync (fn [shape style] ...)
                                         :change-types #{:exp.notes/set-style}}}
       :rpc-params   {:create-comment-thread {:exp.notes/label [:enum :question :to-do]}}}

  A change type with `:library-change true` reaches the files that use
  the file it changes as a library, as core's changes to shapes and
  library assets do: an experiment whose data follows components, such
  as a main's animation, needs its users to hear of it.

  `:rpc-params` adds keys to the params of core's RPC commands, by
  command: each key is optional and must be in the experiment's
  namespace. The backend keeps a key only while its experiment is
  active for the request (see `app.kitchen.rpc`).

  A shape type has box geometry, as a rect: x, y, width, height and a
  transform. Its schema holds its own attributes; Kitchen merges it with
  the attributes every shape of that geometry has. Its other keys are
  its rows in core's tables by type: `:editable-attrs` (what the
  sidebar edits and whether it rotates) and `:read-mode` (how a
  multiple selection reads each group of attributes). A row is a value,
  or a function that receives core's table and returns it.

  An asset type is a file data attribute, its key, that holds assets by
  id, each with an `:id` and a `:modified-at`. A shape uses one with its
  `:ref` attribute, `{:id <asset id> :file-id <file that holds it>}`,
  and keeps a copy of what the asset gives it: `:sync` returns the shape
  with the asset's values. `:change-types` are the experiment's change
  types that edit its assets, which a library's users hear about. With
  these Kitchen syncs, absorbs and detaches the assets as core does its
  own (see `app.common.kitchen.assets`), and binfile carries them as a
  file data attribute. Core's binfile import already gives a `:file-id`
  the new id of its file.

  An asset type whose uses live in page data, not in shapes, declares
  `:page-refs` instead of, or besides, `:ref` and `:sync`. Kitchen calls
  each function once per page:

      {:uses   (fn [page] [{:asset-id :file-id :shape-id} ...])
       :sync   (fn [changes page library-data asset-id] changes)
       :relink (fn [page library-id file-id asset-ids] page)
       :detach (fn [page file-id] page)}

  `:uses` lists the page's references, which tell a file it needs to
  sync; `:sync` adds the experiment's own changes that sync the page
  with the library's assets (all of them, or only `asset-id` when it
  is given); `:relink` points the uses of `asset-ids` of the library at
  the file that absorbed them; `:detach` drops the references to files
  other than `file-id`.

  A fill attribute lives in a fill map, next to its color, gradient or
  image. Core's fill schema accepts it, and a fill edit that replaces
  the fill, such as a new color, keeps it. A boolean fill attribute the
  renderer needs declares a `:fill-bit`, 0 to 7: the bit of the fill's
  flags byte that carries it to the renderer (see
  `app.common.types.fills.impl`). The renderer finds the byte with the
  shape's fills. Two experiments can't share a bit: the first in the
  registry keeps it.

  A shape attribute with `:geometry true` holds coordinates that follow
  the shape: modifiers keep its transformed value, and a shape turned
  into a path drops it. The experiment moves and transforms it itself,
  by overriding core's `move` and `apply-transform`.

  Every key must be in the experiment's namespace, `exp.<id>`; others
  are ignored. A data namespace may only require low-level namespaces
  (the weaver checks it), because core namespaces that hold open sets
  load it.

  Kitchen adds a contribution of its own for each installed marker
  experiment: the change type `:exp.<id>/mark`, which leaves the file
  data as it is. The backend sees the experiment's keyword in it and
  records that the file requires the experiment."
  (:require
   [app.common.exceptions :as ex]
   [app.common.kitchen.data :as data]
   [app.common.kitchen.installed :as installed]))

(def ^:private sections
  [:shape-attrs :page-attrs :file-attrs :text-attrs :fill-attrs :change-types
   :shape-types :asset-types])

(defn- own-key?
  [experiment key]
  (and (keyword? key)
       (= (namespace key) (str "exp." (name experiment)))))

(defn- clean-contribution
  [{:keys [experiment data]}]
  (reduce (fn [result section]
            (assoc result section
                   (into {}
                         (filter #(own-key? experiment (key %)))
                         (get data section))))
          {:experiment experiment}
          sections))

(defn- get-mark-contribution
  [{:keys [id]}]
  (let [type (keyword (str "exp." (name id)) "mark")]
    {:experiment id
     :data {:change-types {type {:schema [:map [:type [:= type]]]
                                 :process (fn [data _] data)}}}}))

(defn get-mark-contributions
  "Returns Kitchen's own contribution for each marker experiment of
  `installed`: its mark change type."
  [installed]
  (into [] (comp (filter :marker) (map get-mark-contribution)) installed))

(defn get-contributions
  "Returns the contributions of the installed experiments, in registry
  order, as `{:experiment <id> <section> {...}}` maps without the keys
  that are outside each experiment's namespace, then the marks of the
  marker experiments."
  ([]
   (get-contributions (into data/contributions
                            (get-mark-contributions installed/experiments))))
  ([contributions]
   (mapv clean-contribution contributions)))

(defn- get-section
  [contributions section]
  (into {} (mapcat section) contributions))

(defn get-change-types
  "Returns the change types experiments add: type to `{:schema
  :process :library-change}`."
  ([] (get-change-types (get-contributions)))
  ([contributions] (get-section contributions :change-types)))

(defn get-shape-attrs
  "Returns the shape attributes experiments add: attribute to `{:schema
  :sync-group}`."
  ([] (get-shape-attrs (get-contributions)))
  ([contributions] (get-section contributions :shape-attrs)))

(defn get-shape-types
  "Returns the shape types experiments add: type to `{:schema}`."
  ([] (get-shape-types (get-contributions)))
  ([contributions] (get-section contributions :shape-types)))

(defn get-asset-types
  "Returns the asset types experiments add: the file data attribute that
  holds them to `{:schema :ref :sync :page-refs :change-types}`."
  ([] (get-asset-types (get-contributions)))
  ([contributions] (get-section contributions :asset-types)))

(defn get-file-attrs
  "Returns the file data attributes experiments add, their asset types
  included: attribute to `{:schema}`."
  ([] (get-file-attrs (get-contributions)))
  ([contributions]
   (merge (get-section contributions :file-attrs)
          (update-vals (get-asset-types contributions) #(select-keys % [:schema])))))

(defn get-text-attrs
  "Returns the text content attributes experiments add: attribute to
  `{:level :kind :schema}`."
  ([] (get-text-attrs (get-contributions)))
  ([contributions] (get-section contributions :text-attrs)))

(defn get-fill-attrs
  "Returns the fill attributes experiments add: attribute to
  `{:schema}`."
  ([] (get-fill-attrs (get-contributions)))
  ([contributions] (get-section contributions :fill-attrs)))

;; ---- Extensions of core definitions

(defn extend-change-schema
  "Returns core's change `:multi` schema with an entry for each change
  type experiments add."
  ([core] (extend-change-schema core (get-contributions)))
  ([core contributions]
   (into core
         (map (fn [[type {:keys [schema]}]] [type schema]))
         (get-change-types contributions))))

(defn process-change
  "Applies a change of a type an experiment adds to the file `data`.
  The weaver makes it the `:default` method of core's
  `process-change`, so it raises for a type nobody adds."
  ([data change] (process-change data change (get-contributions)))
  ([data {:keys [type] :as change} contributions]
   (if-let [process (get-in (get-change-types contributions) [type :process])]
     (process data change)
     (ex/raise :type :internal
               :code :unknown-change-type
               :hint (str "no method for change type " type)))))

(defn extend-sync-attrs
  "Returns core's `sync-attrs` with the shape attributes experiments add
  in a sync group."
  ([core] (extend-sync-attrs core (get-contributions)))
  ([core contributions]
   (into core
         (keep (fn [[attr {:keys [sync-group]}]]
                 (when sync-group [attr sync-group])))
         (get-shape-attrs contributions))))

(defn extend-token-kept-attrs
  "Returns core's set of shape attributes whose writes keep token
  values, with every shape attribute experiments add: none of them is
  one a token sets."
  ([core] (extend-token-kept-attrs core (get-contributions)))
  ([core contributions]
   (into core (keys (get-shape-attrs contributions)))))

(defn extend-geometry-attrs
  "Returns core's collection of shape attributes that follow the
  shape's geometry with the shape attributes experiments add with
  `:geometry true`. It extends the attributes modifiers keep and the
  ones a shape turned into a path drops."
  ([core] (extend-geometry-attrs core (get-contributions)))
  ([core contributions]
   (into core
         (keep (fn [[attr {:keys [geometry]}]]
                 (when (true? geometry) attr)))
         (get-shape-attrs contributions))))

(defn extend-text-attrs
  "Returns core's list of text style attributes for `level` (`:root`,
  `:paragraph` or `:span`) with the style attributes experiments add at
  that level. Content attributes stay out, so they stay with the
  characters they annotate."
  ([level core] (extend-text-attrs level core (get-contributions)))
  ([level core contributions]
   (into core
         (keep (fn [[attr {attr-level :level kind :kind}]]
                 (when (and (= level attr-level) (= :style kind))
                   attr)))
         (get-text-attrs contributions))))

(defn extend-shape-types
  "Returns core's set of shape types with the types experiments add."
  ([core] (extend-shape-types core (get-contributions)))
  ([core contributions]
   (into core (keys (get-shape-types contributions)))))

(defn extend-type-attrs
  "Returns core's map from shape type to the attributes of its own with
  the schema of each shape type experiments add, so core's shape
  generator makes shapes of them too."
  ([core] (extend-type-attrs core (get-contributions)))
  ([core contributions]
   (into core
         (map (fn [[type {:keys [schema]}]] [type schema]))
         (get-shape-types contributions))))

(defn extend-type-table
  "Returns core's table by shape type `core` with the row `key` of each
  shape type experiments add that gives one."
  ([core key] (extend-type-table core key (get-contributions)))
  ([core key contributions]
   (into core
         (keep (fn [[type entry]]
                 (when (contains? entry key)
                   (let [row (get entry key)]
                     [type (if (fn? row) (row core) row)]))))
         (get-shape-types contributions))))

(defn extend-shape-schema
  "Returns core's shape `:multi` schema with a branch for each shape
  type experiments add: the type's own schema merged with `parts`, the
  schemas every shape with box geometry has."
  ([core parts] (extend-shape-schema core parts (get-contributions)))
  ([core parts contributions]
   (into core
         (map (fn [[type {:keys [schema]}]]
                [type (into [:merge {:title (str (namespace type) "/" (name type))}]
                            (conj (vec parts) schema))]))
         (get-shape-types contributions))))

(defn extend-fill-schema
  "Returns core's closed fill `:map` schema with an optional entry for
  each fill attribute experiments add."
  ([core] (extend-fill-schema core (get-contributions)))
  ([core contributions]
   (into core
         (map (fn [[attr {:keys [schema]}]] [attr {:optional true} schema]))
         (get-fill-attrs contributions))))

(defn extend-assoc-shape-fill
  "Returns a version of core's `assoc-shape-fill`, which replaces the
  fill at `position` of `shape` with `fill`, that keeps the fill
  attributes experiments add from the fill it replaces. Core builds the
  new fill from a color, which knows nothing of them."
  ([core] (extend-assoc-shape-fill core (get-contributions)))
  ([core contributions]
   (let [attrs (vec (keys (get-fill-attrs contributions)))]
     (if (empty? attrs)
       core
       (fn [shape position fill]
         (let [kept (-> (vec (:fills shape))
                        (get position)
                        (select-keys attrs))]
           (core shape position (merge kept fill))))))))

(defn extend-fill-flag-attrs
  "Returns core's map from fill attribute to bit of the fill's flags
  byte with the fill attributes experiments add with a `:fill-bit`. A
  bit outside 0 to 7, or one already taken, is left out."
  ([core] (extend-fill-flag-attrs core (get-contributions)))
  ([core contributions]
   (reduce (fn [result [attr {:keys [fill-bit]}]]
             (if (and (int? fill-bit)
                      (<= 0 fill-bit 7)
                      (not (some #{fill-bit} (vals result))))
               (assoc result attr fill-bit)
               result))
           core
           ;; Registry order, which a merged section loses
           (mapcat (comp sort :fill-attrs) contributions))))
