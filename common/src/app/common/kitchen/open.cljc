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
       :token-types  {:exp.notes/duration {:dtcg \"duration\"
                                           :resolve (fn [value] ...)}}
       :token-attrs  {:exp.notes/delay {:token-types #{:exp.notes/duration}
                                        :shape-types #{:rect :frame}}}
       :rpc-params   {:create-comment-thread {:exp.notes/label [:enum :question :to-do]}}}

  A change type with `:library-change true` reaches the files that use
  the file it changes as a library, as core's changes to shapes and
  library assets do: an experiment whose data follows components, such
  as a main's animation, needs its users to hear of it.

  A token type has its `:dtcg` name, used in DTCG files and by the
  token resolver, and `:resolve`, a pure function from a token's
  resolved value (a string, number, vector or map) to the value Penpot
  uses, or nil when the value isn't valid for the type. A token
  attribute is a shape attribute a token can be applied to: it lists
  the `:token-types` that apply to it and the `:shape-types` that have
  it. Both resolvers (tokenscript and Style Dictionary) use
  `:resolve`, and core's token sets take the attributes in (see
  `kitchen.open-sets`).

  A prototype action (`:interaction-actions`) gives the `:schema` of
  its own attributes, a `[:map ...]` without `:action-type` and
  `:event-type`, which Kitchen adds; `:init`, a function that fills an
  interaction switched to the action with its defaults; and
  `:animation?`, whether it takes an animation. A prototype animation
  (`:interaction-animations`) gives the `:schema` of its attributes
  without `:animation-type`, its `:defaults`, and the `:actions` it is
  allowed on, all when left out. The viewer plays them through the
  experiment's overrides of the viewer's functions.

  Experiment data that refers to media objects (uploaded images or
  sounds) declares it under `:media-refs`, by a key of its own:
  `:collect` returns the ids of the media objects the file data uses,
  and `:relink` returns the file data with each of those ids replaced
  by `(lookup id)`. Kitchen adds them to core's `collect-used-media`,
  so export carries the media and the garbage collector keeps it, and
  to core's `relink-refs` on file data, so import points them at the
  new media objects.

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
   :shape-types :asset-types :token-types :token-attrs :interaction-actions
   :interaction-animations :media-refs])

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

(defn get-token-types
  "Returns the token types experiments add: type to `{:dtcg :resolve}`."
  ([] (get-token-types (get-contributions)))
  ([contributions] (get-section contributions :token-types)))

(defn get-token-attrs
  "Returns the shape attributes experiments let tokens apply to:
  attribute to `{:token-types :shape-types}`."
  ([] (get-token-attrs (get-contributions)))
  ([contributions] (get-section contributions :token-attrs)))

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

;; ---- Prototype interactions

(defn get-interaction-actions
  "Returns the prototype actions experiments add: type to `{:schema
  :init :animation?}`."
  ([] (get-interaction-actions (get-contributions)))
  ([contributions] (get-section contributions :interaction-actions)))

(defn get-interaction-animations
  "Returns the prototype animations experiments add: type to `{:schema
  :defaults :actions}`."
  ([] (get-interaction-animations (get-contributions)))
  ([contributions] (get-section contributions :interaction-animations)))

(defn- get-map-entries
  "Returns the entries of the `[:map ...]` schema `schema`, without its
  properties."
  [schema]
  (let [[_ & children] schema]
    (if (map? (first children)) (rest children) children)))

(defn- with-entries
  [title entries schema]
  (into [:map {:title title}] (concat entries (get-map-entries schema))))

(defn extend-action-types
  "Extends core's set of prototype action types."
  ([core] (extend-action-types core (get-interaction-actions)))
  ([core actions] (into core (keys actions))))

(defn extend-animation-types
  "Extends core's set of prototype animation types."
  ([core] (extend-animation-types core (get-interaction-animations)))
  ([core animations] (into core (keys animations))))

(defn extend-animation-schema
  "Extends core's `:multi` schema of prototype animations with a branch
  per experiment animation."
  ([core] (extend-animation-schema core (get-interaction-animations)))
  ([core animations]
   (into core
         (map (fn [[type {:keys [schema]}]]
                [type (with-entries (str type) [[:animation-type [:= type]]] (or schema [:map]))]))
         animations)))

(defn extend-interaction-schema
  "Extends core's interaction schema, `[:schema props [:and generic
  [:multi ...]]]`, with a branch per experiment action in its `:multi`.
  `event-types` is core's set of event types."
  ([core event-types] (extend-interaction-schema core event-types (get-interaction-actions)))
  ([core event-types actions]
   (if (empty? actions)
     core
     (let [branches (for [[type {:keys [schema]}] actions]
                      [type (with-entries (str type)
                              [[:action-type [:= type]]
                               [:event-type [:app.common.schema/one-of event-types]]]
                              (or schema [:map]))])]
       (update core 2 (fn [and-schema]
                        (mapv (fn [child]
                                (cond
                                  (and (vector? child) (= :multi (first child)))
                                  (into child branches)

                                  ;; the generic attributes check the action type
                                  ;; against the set they were built with
                                  (and (vector? child) (= :map (first child)))
                                  (mapv (fn [entry]
                                          (if (and (vector? entry) (= :action-type (first entry)))
                                            (let [[key props [one-of types]] entry]
                                              [key props [one-of (into types (keys actions))]])
                                            entry))
                                        child)

                                  :else
                                  child))
                              and-schema)))))))

(defn extend-set-action-type
  "Extends core's `set-action-type`: an experiment action takes its
  type, then its `:init`, and drops an animation it doesn't take or
  isn't allowed. `allowed-animation?` is core's check."
  ([core allowed-animation?] (extend-set-action-type core allowed-animation? (get-interaction-actions)))
  ([core allowed-animation? actions]
   (fn [interaction action-type]
     (if-let [{:keys [init animation?]} (get actions action-type)]
       (let [interaction (cond-> (assoc interaction :action-type action-type)
                           (some? init) init)]
         (cond-> interaction
           (or (not animation?)
               (not (allowed-animation? action-type (get-in interaction [:animation :animation-type]))))
           (dissoc :animation-type :animation)))
       (core interaction action-type)))))

(defn extend-has-animation
  "Extends core's `has-animation?` with the experiment actions that take
  an animation."
  ([core] (extend-has-animation core (get-interaction-actions)))
  ([core actions]
   (fn [interaction]
     (or (core interaction)
         (when (get-in actions [(:action-type interaction) :animation?])
           (:action-type interaction))))))

(defn extend-allowed-animation
  "Extends core's `allowed-animation?`: an experiment animation that
  names its `:actions` is allowed on those only."
  ([core] (extend-allowed-animation core (get-interaction-animations)))
  ([core animations]
   (fn [action-type animation-type]
     (and (core action-type animation-type)
          (if-let [allowed (get-in animations [animation-type :actions])]
            (contains? (set allowed) action-type)
            true)))))

(defn extend-set-animation-type
  "Extends core's `set-animation-type`: an experiment animation takes
  its type and the `:defaults` the interaction's animation lacks."
  ([core] (extend-set-animation-type core (get-interaction-animations)))
  ([core animations]
   (fn [interaction animation-type]
     (if-let [{:keys [defaults]} (get animations animation-type)]
       (if (= (get-in interaction [:animation :animation-type]) animation-type)
         interaction
         (update interaction :animation
                 (fn [animation]
                   (merge defaults (assoc animation :animation-type animation-type)))))
       (core interaction animation-type)))))

;; ---- Media references

(defn get-media-refs
  "Returns the media references experiments declare: key to `{:collect
  :relink}`."
  ([] (get-media-refs (get-contributions)))
  ([contributions] (get-section contributions :media-refs)))

(defn extend-collect-used-media
  "Extends core's `collect-used-media` with the media objects experiment
  data uses."
  ([core] (extend-collect-used-media core (get-media-refs)))
  ([core media-refs]
   (fn [data]
     (into (core data)
           (mapcat (fn [{:keys [collect]}] (collect data)))
           (vals media-refs)))))

(defn extend-relink-refs
  "Extends core's `relink-refs`: on file data (a map with
  `:pages-index`), the experiments' `:relink` run after core's. Core
  also relinks single shapes, which experiment data doesn't live in."
  ([core] (extend-relink-refs core (get-media-refs)))
  ([core media-refs]
   (fn [data lookup-index]
     (let [data (core data lookup-index)]
       (if (contains? data :pages-index)
         (reduce (fn [data {:keys [relink]}] (relink data lookup-index))
                 data
                 (vals media-refs))
         data)))))

;; ---- Tokens

(defn extend-token-types
  "Extends core's map of token types to their DTCG names with the token
  types experiments add."
  ([core] (extend-token-types core (get-token-types)))
  ([core token-types]
   (into core (map (fn [[type {:keys [dtcg]}]] [type dtcg])) token-types)))

(defn extend-token-attr-keys
  "Extends core's set of the attributes tokens apply to."
  ([core] (extend-token-attr-keys core (get-token-attrs)))
  ([core token-attrs]
   (into core (keys token-attrs))))

(defn extend-applied-tokens-schema
  "Extends the `:merge` schema of a shape's applied tokens with the
  attributes experiments add, each holding a token name."
  ([core token-name] (extend-applied-tokens-schema core token-name (get-token-attrs)))
  ([core token-name token-attrs]
   (if (empty? token-attrs)
     core
     (conj core (into [:map {:title "ExperimentTokenAttrs"}]
                      (map (fn [attr] [attr {:optional true} token-name]))
                      (keys token-attrs))))))

(defn extend-shape-attr->token-attrs
  "Extends core's function from a changed shape attribute to the token
  attributes it affects: an attribute experiments add affects itself."
  ([core] (extend-shape-attr->token-attrs core (get-token-attrs)))
  ([core token-attrs]
   (fn
     ([shape-attr]
      (or (core shape-attr)
          (when (contains? token-attrs shape-attr) #{shape-attr})))
     ([shape-attr changed-sub-attr]
      (or (core shape-attr changed-sub-attr)
          (when (contains? token-attrs shape-attr) #{shape-attr}))))))

(defn extend-shape-type->attributes
  "Extends core's function from a shape type to the token attributes
  its shapes take with the attributes experiments add for that type."
  ([core] (extend-shape-type->attributes core (get-token-attrs)))
  ([core token-attrs]
   (fn [type is-layout]
     (let [attributes (core type is-layout)
           added      (for [[attr {:keys [shape-types]}] token-attrs
                            :when (contains? (set shape-types) type)]
                        attr)]
       (if (seq added)
         (into (set attributes) added)
         attributes)))))

(defn extend-tokens-by-input
  "Extends core's map of inputs to the token types they take with the
  attributes experiments add."
  ([core] (extend-tokens-by-input core (get-token-attrs)))
  ([core token-attrs]
   (into core
         (keep (fn [[attr {:keys [token-types]}]]
                 (when (seq token-types) [attr (vec token-types)])))
         token-attrs)))

(defn resolve-token-value
  "Returns `{:value v}`, the value Penpot uses for the resolved `value`
  of a token of an experiment's `type`; `{:invalid true}` when the type
  rejects it; nil when no experiment adds the type."
  ([type value] (resolve-token-value type value (get-token-types)))
  ([type value token-types]
   (when-let [resolve (get-in token-types [type :resolve])]
     (let [resolved (resolve value)]
       (if (some? resolved)
         {:value resolved}
         {:invalid true})))))

(defn extend-token-convert
  "Extends tokenscript's `convert-value`, which turns a resolved symbol
  into a token's value: an experiment's token type goes through its
  `:resolve`, and a value it rejects throws, which makes the token
  invalid. `symbol->value` turns the symbol into a value."
  ([core symbol->value] (extend-token-convert core symbol->value (get-token-types)))
  ([core symbol->value token-types]
   (fn convert
     ([type s] (convert type s nil))
     ([type s options]
      (if-let [{:keys [value invalid]} (resolve-token-value type (symbol->value s) token-types)]
        (if invalid
          (throw (ex-info "the token's value isn't valid for its type" {:type type}))
          {:value value})
        (core type s options))))))

(defn extend-token-parse
  "Extends Style Dictionary's first parse of a resolved token value
  (`parse-atomic-typography-value`, which returns nil for the types it
  doesn't parse): an experiment's token type goes through its
  `:resolve`, with JS values turned into Clojure ones with keyword keys,
  and a value it rejects gives `{:errors [(invalid-error value)]}`."
  ([core invalid-error] (extend-token-parse core invalid-error (get-token-types)))
  ([core invalid-error token-types]
   (fn [type value]
     (let [value' #?(:cljs (if (or (array? value) (object? value))
                             (js->clj value :keywordize-keys true)
                             value)
                     :clj value)]
       (if-let [{resolved :value :keys [invalid]} (resolve-token-value type value' token-types)]
         (if invalid
           {:errors [(invalid-error value)]}
           {:value resolved})
         (core type value))))))
