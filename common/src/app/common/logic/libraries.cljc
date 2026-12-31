;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.logic.libraries
  "Component sync: the changes that bring copies up to date with their mains
   (sync and reset) and mains up to date with a copy (update main), and the
   sync of a file with the libraries it uses (`generate-sync-file-changes`).
   Creating, detaching, swapping and duplicating components live in
   `app.common.logic.instances`, `.swap` and `.duplicate`; colors and
   typographies in `app.common.logic.library-assets`."
  #?(:cljs (:require-macros [app.common.logic.libraries :refer [shape-log container-log]]))
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.component-index :as cfci]
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.modifiers :as gm]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.text :as gst]
   [app.common.logging :as log]
   [app.common.logic.library-assets :as clla]
   [app.common.math :as mth]
   [app.common.path-names :as cpn]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.shape.layout :as ctsl]
   [app.common.types.shape.radius :as ctsr]
   [app.common.types.text :as txt]
   [app.common.types.token :as cto]
   [app.common.types.token-values :as cttv]
   [app.common.types.typography :as cty]
   [app.common.uuid :as uuid]
   [clojure.set :as set]))

;; Change this to :info :debug or :trace to debug this module, or :warn to reset to default
(log/set-level! :warn)

;; Add uuids here to filter logs to only show specific shapes or containers (and all shapes
;; contained in them).
(def log-shape-ids #{})
(def log-container-ids #{})

(defn- with-own-text-size
  "`origin-shape` resized to the size of `dest-shape` on each axis that
  the copy's content sets (see `gst/grows-width?` and `gst/grows-height?`),
  when the copy overrides its content. That size comes from the content,
  so the main's size is not a change to sync, but the copy still follows
  the main's position, rotation and other axis. `dest-shape` must carry
  the grow type the copy ends with after the sync.
  Any touch of :content-group counts, also one that does not change the
  layout, such as a fill."
  [origin-shape dest-shape]
  (let [own? (and (cfh/text-shape? dest-shape)
                  (ctk/touched-group? dest-shape :content-group))
        width  (when (and own? (gst/grows-width? dest-shape)) (:width dest-shape))
        height (when (and own? (gst/grows-height? dest-shape)) (:height dest-shape))]
    (if (or width height)
      (gsh/transform-shape origin-shape (ctm/change-size origin-shape width height))
      origin-shape)))

;; Layout child attrs synced between main and copy (interactions are only kept on swap)
(def ^:private layout-child-attrs
  (disj ctk/swap-keep-attrs :interactions))

;; Attributes that place a shape in its parent
(def ^:private placement-attrs
  (conj layout-child-attrs :constraints-h :constraints-v :fixed-scroll))

;; Touched groups of the placement attributes and of the position
(def placement-groups
  (into #{:geometry-group :flip-group} (map #(ctk/resolve-sync-group :rect %)) placement-attrs))

(defn enabled-shape?
  [id container]
  (or (empty? log-shape-ids)
      (nil? id)
      (let [ids (if container
                  (into #{} (cfh/get-parent-ids-seq-with-self (:objects container) id))
                  #{id})]
        (seq (set/intersection log-shape-ids ids)))))

(defmacro shape-log
  [level id container & params]
  `(when (enabled-shape? ~id ~container)
     (log/log ~level ~@params)))

(defn enabled-container?
  [id]
  (or (empty? log-container-ids)
      (log-container-ids id)))

(defmacro container-log
  [level id & params]
  `(when (enabled-container? ~id)
     (log/log ~level ~@params)))

(declare generate-sync-container)
(declare asset-user?)
(declare find-asset-users)

(declare generate-sync-shape-direct)
(declare framed-root)
(declare constraint-sized-main)
(declare sync-copy-recursive)
(declare update-main-recursive)
(declare mark-local-changes)

(declare compare-children)
(declare reorder-copy-children)
(declare add-shape-to-instance)
(declare add-shape-to-main)
(declare layout-skewed?)
(declare remove-shape)
(declare move-shape)
(declare reorder-main-children)
(declare set-touched)
(declare change-remote-synced)
(declare update-attrs)
(declare update-grid-main-attrs)
(declare update-grid-copy-attrs)
(declare flow-grid-cells)
(declare update-layout-children)
(declare update-swapped-placement)
(declare token-attrs-by-sync-attr)

(defn pretty-file
  [file-id libraries current-file-id]
  (if (= file-id current-file-id)
    "<local>"
    (str "<" (get-in libraries [file-id :name]) ">")))

(defn pretty-uuid
  [uuid]
  (let [uuid-str (str uuid)]
    (subs uuid-str (- (count uuid-str) 6))))

(defn swap-content-root-id
  "The id of the main root a swapped head takes its content from."
  [libraries shape]
  (:main-instance-id (ctf/get-component libraries
                                        (:component-file shape)
                                        (:component-id shape)
                                        :include-deleted? true)))

;; ---- General library synchronization functions ----

(defn- generate-sync-file
  "Generate changes to synchronize all shapes in all pages of the given file,
  that use assets of the given type in the given library.

  If an asset id is given, only shapes linked to this particular asset will
  be synchronized.

  If early-return? is true, stops as soon as the first change is generated."
  [changes file-id asset-type asset-id library-id libraries current-file-id early-return?]
  (assert (contains? #{:colors :components :typographies} asset-type))
  (assert (or (nil? asset-id) (uuid? asset-id)))
  (assert (uuid? file-id))
  (assert (uuid? library-id))

  (container-log :info asset-id
                 :msg "Sync file with library"
                 :asset-type asset-type
                 :asset-id asset-id
                 :file (pretty-file file-id libraries current-file-id)
                 :library (pretty-file library-id libraries current-file-id))

  (let [file        (get-in libraries [file-id :data])
        asset-user? (asset-user? asset-type asset-id library-id)]
    (loop [containers (ctf/object-containers-seq file)
           changes    changes]
      (let [container (first containers)]
        (if (or (nil? container)
                (and early-return? (seq (:redo-changes changes))))
          changes
          (recur (next containers)
                 (pcb/concat-changes
                  changes
                  (generate-sync-container (pcb/empty-changes nil)
                                           asset-type
                                           library-id
                                           container
                                           (find-asset-users container asset-user?)
                                           libraries
                                           current-file-id))))))))

(defn generate-sync-component-changes
  "Generate changes to synchronize the copies, in the file `file-id`, of the
  component `component-id` of the library `library-id`. `index` is the
  component index of the file (`cfci/build-index`). Mark `::component-sync`
  on the changes when there are any."
  [index file-id component-id library-id libraries current-file-id]
  (container-log :info component-id
                 :msg "Sync component"
                 :file (pretty-file file-id libraries current-file-id)
                 :library (pretty-file library-id libraries current-file-id))

  (let [changes (reduce (fn [changes [container shapes]]
                          (pcb/concat-changes
                           changes
                           (generate-sync-container (pcb/empty-changes nil)
                                                    :components
                                                    library-id
                                                    container
                                                    shapes
                                                    libraries
                                                    current-file-id)))
                        (pcb/empty-changes)
                        (cfci/get-instances index (get-in libraries [file-id :data])
                                            library-id component-id))]
    (cond-> changes
      (seq (:redo-changes changes))
      (vary-meta assoc ::component-sync true))))

(defn- find-asset-users
  "The shapes of `container` that `asset-user?` accepts."
  [container asset-user?]
  (persistent!
   (reduce-kv (fn [shapes _ shape]
                (cond-> shapes (asset-user? shape) (conj! shape)))
              (transient [])
              (:objects container))))

(defn- generate-sync-container
  "Generate changes to synchronize `shapes`, the shapes of a container (a
  page or a component) that use assets of the given type in the given
  library."
  [changes asset-type library-id container shapes libraries current-file-id]

  (if (cfh/page? container)
    (container-log :debug (:id container) :msg "Sync page in local file" :page-id (:id container))
    (container-log :debug (:id container) :msg "Sync component in local library" :component-id (:id container)))

  (let [objects       (:objects container)
        ;; Deepest first, so a copy places its swapped children after their own sync
        linked-shapes (sort-by #(- (count (cfh/get-parent-ids objects (:id %)))) shapes)]
    (loop [shapes (seq linked-shapes)
           changes (-> changes
                       (pcb/with-container container)
                       (pcb/with-objects objects))]
      (if-let [shape (first shapes)]
        (recur (next shapes)
               (let [changes  (pcb/apply-changes-local changes)
                     objects' (pcb/get-objects changes)
                     shape'   (get objects' (:id shape))]
                 ;; An earlier change of this loop may have deleted the shape (the
                 ;; sync of a copy removes the nested copies its main removed);
                 ;; then it is skipped.
                 (if shape'
                   (case asset-type
                     :components   (generate-sync-shape-direct changes
                                                               (get libraries current-file-id)
                                                               libraries
                                                               (assoc container :objects objects')
                                                               (:id shape')
                                                               false)
                     :colors       (clla/generate-sync-colors changes library-id shape' libraries)
                     :typographies (clla/generate-sync-typographies changes library-id (assoc container :objects objects')
                                                                    shape' libraries))
                   changes)))
        changes))))

(defn- asset-user?
  "A predicate of the shapes that use the asset `asset-id` of type
  `asset-type` in the library `library-id`, or any asset of that type in it
  when `asset-id` is nil."
  [asset-type asset-id library-id]
  (case asset-type
    :components   (if (nil? asset-id)
                    #(ctk/uses-library-components? % library-id)
                    #(ctk/instance-of? % library-id asset-id))
    :colors       (if (nil? asset-id)
                    #(cts/uses-library-colors? % library-id)
                    #(cts/uses-library-color? % library-id asset-id))
    :typographies (if (nil? asset-id)
                    #(cty/uses-library-typographies? % library-id)
                    #(cty/uses-library-typography? % library-id asset-id))))

;; ---- Component synchronization ----

;; A copy follows its near main: sync and reset write the main's values into
;; the copy (`sync-copy-recursive`), and update main writes the copy's values
;; into the main (`update-main-recursive`). What each operation changes, and
;; which touched groups it sets or clears, is in the component sync contract
;; (`.serena/memories/common/component-sync-contract.md`).

(defn- find-main-container
  "Find the container that has the main shape.

  When walking up through nested component copies, each intermediate component
  may live in a different library/file. We resolve the right file-data for each
  component via `ctf/head-component` so we can locate components that span
  multiple libraries."
  [container-inst shape-inst shape-main library file libraries component]
  (loop [shape-inst' shape-inst
         library'    library
         component'  component]
    (let [container (ctf/get-component-container library' component')]
      (if (some? (ctn/get-shape container (:id shape-main)))
        container
        (let [parent      (ctn/get-shape container-inst (:parent-id shape-inst'))
              shape-inst' (ctn/get-head-shape (:objects container-inst) parent)]
          (when-let [[next-data component'] (when (some? shape-inst')
                                              (ctf/head-component file libraries shape-inst'
                                                                  :include-deleted? true))]
            (recur shape-inst' next-data component')))))))

(defn- follow-parent-modifiers
  "Modifiers that make `child` follow the change of its parent from
  `parent-before` to `parent-after`, through the child constraints."
  [child parent-before parent-after]
  (let [sr-before (:selrect parent-before)
        sr-after  (:selrect parent-after)
        modifiers (-> (ctm/empty)
                      (ctm/resize (gpt/point (/ (:width sr-after) (max 0.01 (:width sr-before)))
                                             (/ (:height sr-after) (max 0.01 (:height sr-before))))
                                  (first (:points parent-before))
                                  (:transform parent-before)
                                  (:transform-inverse parent-before))
                      (ctm/move (gpt/subtract (first (:points parent-after))
                                              (first (:points parent-before)))))]
    ;; A move doesn't need the constraints
    (if (or (ctm/empty? modifiers) (ctm/only-move? modifiers))
      modifiers
      (gsh/calc-child-modifiers parent-before child modifiers false
                                (:points child)
                                (:points parent-before)
                                (delay (:points parent-after))))))

(defn- follow-parent-modif-tree
  "Modifiers that make `child` and its children follow the change of the
  parent of `child` from `parent-before` to `parent-after`, each one through
  its own constraints."
  [objects child parent-before parent-after]
  (let [modifiers (follow-parent-modifiers child parent-before parent-after)]
    (if (ctm/empty? modifiers)
      {}
      (gm/set-objects-modifiers {(:id child) {:modifiers modifiers}}
                                (select-keys objects (cfh/get-children-ids-with-self objects (:id child)))))))

(defn resize-with-parent
  "Resizes `shape` the way its constraints do when its parent changes from
  `parent-before` to `parent-after`, keeping its top-left."
  [shape parent-before parent-after]
  (let [modifiers (follow-parent-modifiers shape parent-before parent-after)]
    (if (ctm/empty? modifiers)
      shape
      (let [shape' (gsh/transform-shape shape modifiers)]
        (gsh/move shape' (gpt/subtract (grc/rect->point (:selrect shape))
                                       (grc/rect->point (:selrect shape'))))))))

(defn- update-geometry-untouched
  "Applies `update-fn` to the shapes without marking them touched."
  [changes ids update-fn container]
  (pcb/concat-changes
   changes
   (-> (pcb/empty-changes)
       (pcb/with-container container)
       (pcb/with-objects (:objects container))
       (pcb/update-shapes ids update-fn {:ignore-touched true}))))

(defn generate-follow-parent
  "Makes `child` and its children follow the change of the parent of `child`
  from `parent-before` to `parent-after`, each one through its own
  constraints, without marking them touched. `delta-fn`, if given, receives
  `child` after that and returns the offset to move the subtree by."
  [changes container child parent-before parent-after delta-fn]
  (let [objects    (:objects container)
        modif-tree (follow-parent-modif-tree objects child parent-before parent-after)
        follow     #(gsh/transform-shape % (dm/get-in modif-tree [(:id %) :modifiers]))
        delta      (if delta-fn (delta-fn (follow child)) (gpt/point 0 0))]
    (cond-> changes
      (or (seq modif-tree) (not (gpt/almost-zero? delta)))
      (update-geometry-untouched (cfh/get-children-ids-with-self objects (:id child))
                                 #(gsh/move (follow %) delta)
                                 container))))

(defn- main-in-parent-orientation
  "Place a content main in the orientation of a swapped head, or compose
   the placement of an ordinary parent that survived detach."
  [main-container shape-main container shape-inst reset?]
  (let [parent (ctn/get-shape container (:parent-id shape-inst))
        main-parent (get-in main-container [:objects (:parent-id shape-main)])
        swapped? (and (not reset?) (ctk/swapped? shape-inst))
        origin (if swapped? shape-main main-parent)
        ;; a head that the layout skews takes the turn it skews
        target (if swapped?
                 (cond-> shape-inst (layout-skewed? (:objects container) shape-inst) (ctk/unskewed))
                 parent)
        ;; the axes only: a tiny shape's transform carries its rounding
        relative (gmt/multiply (ctk/axes-matrix target) (gmt/inverse (ctk/axes-matrix origin)))]
    (if (or (nil? target) (and (:shape-ref parent) (not reset?) (not swapped?))
            (gmt/unit? relative))
      main-container
      (let [transform (gmt/transform-in (gsh/shape->center shape-main) relative)
            ;; a mirror negates the rotation before the turn adds to it
            angle (- (or (:rotation target) 0)
                     (or (some-> origin (gsh/apply-transform transform) :rotation) 0))
            flip (fn [shape key]
                   (cond-> (get shape key)
                     (not= (boolean (get origin key)) (boolean (get target key))) not))
            turn (fn [shape]
                   (-> shape
                       (assoc-in [:modifiers :rotation] angle)
                       (gsh/apply-transform transform)
                       (dissoc :modifiers)
                       (assoc :flip-x (flip shape :flip-x)
                              :flip-y (flip shape :flip-y))))]
        (update main-container :objects
                (fn [objects]
                  (reduce #(update %1 %2 turn) objects
                          (cfh/get-children-ids-with-self objects (:id shape-main)))))))))

(defn reassign-parent-grid-cells
  "`changes` with the cells of the grid that holds the copy head `id`
   assigned again when they take the head in or out of the grid's flow, as
   `flow-grid-cells` gives them."
  [changes file libraries container id]
  (let [before    (:objects container)
        parent-id (:parent-id (get before id))]
    (if (ctsl/grid-layout? before parent-id)
      (let [changes (pcb/apply-changes-local changes)
            after   (pcb/get-objects changes)]
        (if (and (contains? after id)
                 (not= (ctsl/position-absolute? before id) (ctsl/position-absolute? after id)))
          (-> changes
              (pcb/update-shapes [parent-id] (flow-grid-cells file container libraries)
                                 {:with-objects? true :ignore-touched true})
              (pcb/reorder-grid-children [parent-id]))
          changes))
      changes)))

(defn generate-sync-shape-direct
  "Generate changes to synchronize one shape that is the root of a component
  instance, and all its children, from the given component. With
  `subtree-id`, only that shape of the copy and its children are synced."
  ([changes file libraries container shape-id reset?]
   (generate-sync-shape-direct changes file libraries container shape-id reset? nil))
  ([changes file libraries container shape-id reset? subtree-id]
   (shape-log :debug shape-id container
              :msg "Sync shape direct" :shape-inst (str shape-id) :reset? reset?)
   (let [changes    (if (pcb/has-objects? changes)
                      changes
                      (-> changes
                          (pcb/with-container container)
                          (pcb/with-objects (:objects container))))
         shape-inst (ctn/get-shape container shape-id)
         library    (dm/get-in libraries [(:component-file shape-inst) :data])
         component  (ctkl/get-component library (:component-id shape-inst) true)]
     (if (and (ctk/in-component-copy? shape-inst)
              (or (ctf/direct-copy? shape-inst component container nil libraries) reset?)) ; In a normal sync, we don't want to sync remote mains, only direct/near
       (if component
         (let [shape-main (if reset?
                            ;; the reset is against the ref-shape, not against the original shape of the component
                            (ctf/find-ref-shape file container libraries shape-inst :include-deleted? true)
                            (ctf/get-content-ref-shape library component shape-inst))
               main-container (find-main-container container shape-inst shape-main
                                                   library file libraries component)
               main-container (main-in-parent-orientation main-container shape-main container shape-inst reset?)
               shape-main (ctn/get-shape main-container (:id shape-main))]
           (-> (sync-copy-recursive changes
                                    {:container      container
                                     :main-container main-container
                                     :component      component
                                     :library        library
                                     :file           file
                                     :libraries      libraries
                                     ;; Reset also places new children in the main's frame.
                                     :root-inst      (if reset?
                                                       (dissoc shape-inst :touched)
                                                       (framed-root container shape-inst shape-main))
                                     :root-main      shape-main
                                     :reset?         reset?
                                     :subtree        subtree-id
                                     ;; the copy shapes from the root down to the subtree
                                     :path           (when subtree-id
                                                       (into #{subtree-id}
                                                             (cfh/get-parent-ids (:objects container) subtree-id)))}
                                    shape-inst
                                    shape-main)
               (cond-> (nil? subtree-id) (reassign-parent-grid-cells file libraries container shape-id))))

         ;; If the component is not found, because the master component has been
         ;; deleted or the library unlinked, do nothing.
         changes)
       changes))))

(def ^:private placement-geometry-attrs
  #{:x :y :width :height :selrect :points :transform :transform-inverse
    :rotation :flip-x :flip-y :content-scale})

(defn- same-corners?
  "Whether two shapes cover the same corners, in any order: a flip in place
   goes around them the other way."
  [shape other]
  (let [corners (:points other)]
    (and (= (count (:points shape)) (count corners))
         (every? (fn [point] (some #(gpt/close? point %) corners)) (:points shape)))))

(defn- same-placement?
  "Whether two shapes cover the same corners with the same transform, so
   they differ at most in how rotation and flips decompose it."
  [shape other]
  (let [transform (or (:transform shape) (gmt/matrix))
        other-tf  (or (:transform other) (gmt/matrix))]
    (and (same-corners? shape other)
         (every? #(mth/close? (get transform %) (get other-tf %)) [:a :b :c :d]))))

(defn- laid-group
  "The outermost group or bool around `shape` of `objects` that a layout
   places, nil when the groups around it lead to no layout."
  [objects shape]
  (loop [parent (get objects (:parent-id shape)) found nil]
    (if (#{:group :bool} (:type parent))
      (recur (get objects (:parent-id parent))
             (if (and (ctsl/any-layout-immediate-child? objects parent)
                      (not (ctsl/position-absolute? parent)))
               parent
               found))
      found)))

(defn- author-laid-group-arrangement
  "Make authored the geometry of the copy shapes of a group a layout
   places, when a transform changes one of them: the transform changes the
   group's bounds and the layout moves the group back, moving every shape in
   it, so the arrangement only survives sync as their own geometry. The
   groups and bools take their bounds from them. A flip in place moves
   nothing, and leaves the arrangement as it is."
  [changes before ids]
  (let [objects (pcb/get-objects changes)
        changed? (fn [id]
                   (not (gsh/close-attrs? :points (:points (get before id)) (:points (get objects id)))))
        moved?   (fn [id]
                   (not (same-corners? (get before id) (get objects id))))
        groups  (into #{}
                      (keep (fn [id]
                              (let [shape (get objects id)]
                                (when (and (:shape-ref shape) (get before id) (changed? id))
                                  (when-let [group (laid-group objects shape)]
                                    ;; the arrangement changes when some of its shapes move and
                                    ;; others stay; a transform of the whole group, or of the
                                    ;; board that holds it, carries them all, even one that a
                                    ;; flip mirrors in place
                                    (let [shapes (remove #(#{:group :bool} (:type (get objects %)))
                                                         (cfh/get-children-ids objects (:id group)))]
                                      (when (and (some moved? shapes) (not-every? changed? shapes))
                                        (:id group))))))))
                      ids)
        authored (into []
                       (comp (mapcat #(cfh/get-children-ids objects %))
                             (filter #(let [shape (get objects %)]
                                        (and (:shape-ref shape)
                                             (not (#{:group :bool} (:type shape)))
                                             (not (ctk/touched-group? shape :geometry-group))))))
                       groups)]
    (cond-> changes
      (seq authored)
      (pcb/update-shapes authored #(update % :touched ctk/set-touched-group :geometry-group)
                         {:ignore-touched true}))))

(defn- author-resized-swapped-heads
  "Make authored the geometry of the untouched swapped heads below the
   copy shapes `ids` that a transform resized through their constraints:
   sync would give them their own component's size again, which only a
   change of the head itself may do. A layout sizes its children itself."
  [changes before ids]
  (let [objects (pcb/get-objects changes)
        resized? (fn [id]
                   (let [old (get before id) shape (get objects id)]
                     ;; sizes are pixels: a hundredth of one is float noise
                     (and old shape
                          (not (and (mth/close? (-> old :selrect :width) (-> shape :selrect :width) 0.01)
                                    (mth/close? (-> old :selrect :height) (-> shape :selrect :height) 0.01))))))
        heads (into []
                    (comp (filter #(and (:shape-ref (get objects %)) (resized? %)))
                          (mapcat #(cfh/get-children-ids objects %))
                          (distinct)
                          (filter (fn [id]
                                    (let [shape (get objects id)]
                                      (and (ctk/swapped? shape)
                                           (not (ctk/touched-group? shape :geometry-group))
                                           (resized? id)
                                           (not (and (ctsl/any-layout-immediate-child? objects shape)
                                                     (not (ctsl/position-absolute? shape)))))))))
                    ids)]
    (cond-> changes
      (seq heads)
      (pcb/update-shapes heads #(update % :touched ctk/set-touched-group :geometry-group)
                         {:ignore-touched true}))))

(defn generate-sync-transformed-placement
  "Settle copy descendants after a reflection and untouched swapped heads
   after a parent turn, in the transform's change group. Reflection can
   leave descendant flip flags in another decomposition, so it only
   re-decomposes shapes whose corners and transform it keeps; swapped
   content can have a different size from its position frame. Keep this
   correction within existing geometry: transforming a stale library copy
   must not accept pending content, style, size, flip or structural
   changes."
  [changes file libraries page before ids]
  (let [objects     (pcb/get-objects changes)
        orientation (fn [shape]
                      [(select-keys (or (:transform shape) (gmt/matrix)) [:a :b :c :d])
                       (:rotation shape) (boolean (:flip-x shape)) (boolean (:flip-y shape))])
        ;; Each root to settle, and whether its settlement may resize shapes.
        roots       (reduce (fn [roots [id resize?]] (update roots id #(or % resize?)))
                            (d/ordered-map)
                            (keep (fn [id]
                                    (let [shape (get objects id)
                                          root (when (:shape-ref shape) (ctn/get-component-shape objects shape))
                                          old (get before id)
                                          ;; a copy head, or a plain copy shape with children
                                          reflected? (and (some? root)
                                                          (or (:component-id shape) (seq (:shapes shape)))
                                                          (or (not= (boolean (:flip-x old)) (boolean (:flip-x shape)))
                                                              (not= (boolean (:flip-y old)) (boolean (:flip-y shape)))))]
                                      (cond
                                        (and (some? root)
                                             (ctk/swapped? shape)
                                             (not (ctk/touched-group? shape :geometry-group))
                                             (not= (orientation old) (orientation shape)))
                                        [(:id root) true]

                                        reflected?
                                        [(:id root) false])))
                                  ids))]
    (-> (reduce (fn [changes [id resize?]]
                  (let [objects   (pcb/get-objects changes)
                        page      (assoc page :objects objects)
                        file      (assoc-in file [:data :pages-index (:id page) :objects] objects)
                        container (ctn/make-container page :page)
                        changes   (pcb/with-container changes container)
                        proposal  (generate-sync-shape-direct changes file (assoc libraries (:id file) file)
                                                              container id false)
                        placed    (pcb/get-objects proposal)]
                    (pcb/update-shapes
                     changes (cfh/get-children-ids-with-self objects id)
                     (fn [shape]
                       (let [expected (get placed (:id shape))
                             attrs (cond-> placement-geometry-attrs
                                     (= :path (:type shape)) (conj :content))]
                         (if (and (= (:type shape) (:type expected))
                                  (or resize? (same-placement? shape expected)))
                           (merge shape (select-keys expected attrs))
                           shape)))
                     {:ignore-touched true})))
                changes roots)
        (author-laid-group-arrangement before ids)
        (author-resized-swapped-heads before ids))))

(defn- sync-copy-shape
  "Sync the copy shape `shape-inst` from `shape-main`, the main shape it
  pairs with. A reset also clears its overrides and its `:remote-synced`,
  as it follows its near main."
  [changes {:keys [container main-container root-inst root-main reset?]}
   shape-inst shape-main]
  (let [omit-touched? (not reset?)]
    (cond-> (update-attrs changes shape-inst shape-main root-inst root-main container omit-touched?)
      ;; the children refer to the children of `shape-main`, in the
      ;; container of the walk's main shapes
      (ctsl/any-layout? shape-main)
      (update-layout-children container shape-inst shape-main
                              #(ctn/get-shape main-container (:shape-ref %)) omit-touched?)

      reset?
      (-> (set-touched shape-inst container nil)
          (change-remote-synced shape-inst container nil)))))


(defn- mirrored-on-own-axes
  "`shape` mirrored around its center on its own axes: across its vertical
   axis with `x?`, its horizontal one with `y?`. Its corners, size and turn
   stay; its flips and content change."
  [shape x? y?]
  (let [axes   (ctk/axes-matrix shape)
        target (-> shape
                   (assoc :transform (gmt/multiply axes (gmt/scale-matrix (gpt/point (if x? -1 1) (if y? -1 1)))))
                   (cond-> (= :group (:type shape)) (assoc :flip-x (not= x? y?) :flip-y false))
                   (cond-> (not= :group (:type shape))
                     (-> (update :flip-x #(cond-> (boolean %) x? not))
                         (update :flip-y #(cond-> (boolean %) y? not)))))]
    (if-let [turn (ctk/orient-like shape target (gsh/shape->center shape))]
      (assoc (turn shape) :rotation (:rotation shape))
      shape)))

(defn- flip-difference
  "The axes, [x? y?], on which `shape` and `other` show different flips."
  [shape other]
  (let [a (ctk/flips shape) b (ctk/flips other)]
    [(not= (:flip-x a) (:flip-x b)) (not= (:flip-y a) (:flip-y b))]))

(defn- mirror-difference
  "The flip difference `[x? y?]` of a shape that owns its turn: flips apart
   on both axes are a half turn, which is its own."
  [[x? y?]]
  (if (and x? y?) [false false] [x? y?]))

(defn mirrors-placed?
  "Whether `shape` points its axes as `main`, placed from its parent
   `main-parent` into `parent`, does: as it is, or once mirrored on its own
   axes by the flips `[x? y?]`."
  [shape main main-parent parent [x? y?]]
  (let [placed (gmt/multiply (ctk/axes-matrix parent)
                             (gmt/inverse (ctk/axes-matrix main-parent))
                             (ctk/axes-matrix main))
        mirror (gmt/scale-matrix (gpt/point (if x? -1 1) (if y? -1 1)))
        alike? #(gmt/unit? (gmt/multiply (gmt/inverse %) (ctk/axes-matrix shape)))]
    (or (alike? placed) (alike? (gmt/multiply placed mirror)))))

(defn- kept-orientation-groups
  "The override groups that keep the orientation of the copy shape `shape`
   where `like?` tells it apart from its main: none when alike, `:flip-group`
   alone when mirroring it on its own axes by the flips `[x? y?]` it shows
   apart makes it alike, else `:geometry-group`, with `:flip-group` when its
   flips differ."
  [shape [x? y?] like?]
  (cond
    (like? shape) #{}
    (and (or x? y?) (like? (mirrored-on-own-axes shape x? y?))) #{:flip-group}
    (or x? y?) #{:geometry-group :flip-group}
    :else #{:geometry-group}))

(defn- relative-flip-difference
  "The axes, [x? y?], on which the copy shape `shape-inst`, against its root
   `root-inst`, and its main `shape-main`, against `root-main`, show
   different flips."
  [shape-inst root-inst shape-main root-main]
  (let [[cx cy] (flip-difference shape-inst root-inst)
        [mx my] (flip-difference shape-main root-main)]
    [(not= cx mx) (not= cy my)]))

(defn- framed-root
  "The copy root `shape-inst` as sync leaves its turn and flips, which its
   subtree follows: its turn and size come from its own geometry when it
   authors it, else from its main `shape-main`, and its flips come from its
   own flip when it authors it, else from the main, mirroring it on its own
   axes. A root that authors only its flips gets `:geometry-group` here, so
   its subtree follows this frame."
  [container shape-inst shape-main]
  (let [geometry? (boolean (ctk/touched-group? shape-inst :geometry-group))
        flip?     (boolean (ctk/touched-group? shape-inst :flip-group))
        [x? y?]   (flip-difference shape-inst shape-main)]
    (cond
      (= geometry? flip?)
      shape-inst

      geometry?
      (let [[x? y?] (mirror-difference [x? y?])]
        (cond-> shape-inst (or x? y?) (mirrored-on-own-axes x? y?)))

      :else
      (let [main  (or (constraint-sized-main container shape-inst shape-main) shape-main)
            attrs (cond-> placement-geometry-attrs (= :path (:type shape-inst)) (conj :content))
            moved (merge shape-inst
                         (select-keys (ctk/reposition-shape main shape-main shape-inst) attrs))]
        (-> (cond-> moved (or x? y?) (mirrored-on-own-axes x? y?))
            (update :touched ctk/set-touched-group :geometry-group))))))

(defn- in-main-frame
  "The copy shape `shape-inst` expressed in the frame of the main, as
  `reposition-shape` would place it from there: turned back by the roots'
  relative rotation and flips when the copy root has them, and moved by the
  roots' offset."
  [shape-inst root-inst root-main]
  (let [turn  (when (ctk/touched-group? root-inst :geometry-group)
                (ctk/orient-like root-inst root-main (grc/rect->center (:selrect root-inst))))
        shape (cond-> shape-inst (some? turn) turn)
        delta (gpt/subtract (gpt/point (-> root-main :selrect :x) (-> root-main :selrect :y))
                            (gpt/point (-> root-inst :selrect :x) (-> root-inst :selrect :y)))]
    (gsh/move shape delta)))

(defn- close-geometry?
  "Whether `shape` and `other` have the same geometry, within `precision`:
   a bool keeps its corners in one order whatever its flips, so they count
   too."
  ([shape other] (close-geometry? shape other mth/float-equal-precision))
  ([shape other precision]
   (and (gsh/close-attrs? :selrect (:selrect shape) (:selrect other) precision)
        (gsh/close-attrs? :points (:points shape) (:points other) precision)
        (mth/close? (:content-scale shape 1) (:content-scale other 1))
        (or (not (#{:group :bool} (:type shape)))
            (= (ctk/flips shape) (ctk/flips other))))))

(defn- authored-constraints
  "The constraints that the copy shapes `ids` author, by the id of the main
  shape each one pairs with."
  [objects ids]
  (into {}
        (keep (fn [id]
                (let [shape (get objects id)]
                  (when (ctk/touched-group? shape :constraints-group)
                    [(:shape-ref shape) (d/without-nils (select-keys shape [:constraints-h :constraints-v]))]))))
        ids))

(defn- sized-like
  "`shape` resized to the size of `source` about its first corner."
  [shape source]
  (let [width  (-> source :selrect :width)
        height (-> source :selrect :height)]
    (if (and (mth/close? width (-> shape :selrect :width))
             (mth/close? height (-> shape :selrect :height)))
      shape
      (gsh/transform-shape shape (ctm/change-size shape width height)))))

(defn placed-like
  "The main `objects` with the subtree of `shape-main` placed like `placed`,
  a copy shape expressed in the main's frame: resized to its size, its
  children following through their constraints and layouts, then turned
  and moved with it as one piece. A child resizes through the constraints
  its copy authors (`authored`, by main shape id) instead of the main's."
  [objects shape-main placed authored]
  (let [scale   (/ (:content-scale placed 1) (:content-scale shape-main 1))
        width   (-> placed :selrect :width)
        height  (-> placed :selrect :height)
        objects (if (and (mth/close? width (-> shape-main :selrect :width))
                         (mth/close? height (-> shape-main :selrect :height)))
                  objects
                  (let [modif-tree (gm/set-objects-modifiers
                                    {(:id shape-main) {:modifiers (ctm/change-size shape-main width height)}}
                                    ;; the subtree alone, under the root: no layout of the main's
                                    ;; parent owns the copy's size
                                    (-> (reduce-kv #(d/update-when %1 %2 merge %3) objects authored)
                                        (update (:id shape-main) assoc :parent-id uuid/zero)))]
                    (reduce-kv (fn [objects id {:keys [modifiers]}]
                                 (d/update-when objects id gsh/transform-shape modifiers))
                               objects
                               modif-tree)))
        ids     (cfh/get-children-ids-with-self objects (:id shape-main))
        objects (if (mth/close? scale 1)
                  objects
                  (let [modifiers (ctm/scale-content (ctm/empty) scale)]
                    (reduce #(update %1 %2 gsh/transform-shape modifiers) objects ids)))
        resized (get objects (:id shape-main))
        turn    (ctk/orient-like resized placed (grc/rect->center (:selrect resized)))
        objects (cond-> objects
                  (some? turn) (as-> objects (reduce #(update %1 %2 turn) objects ids)))
        delta   (gpt/subtract (grc/rect->center (:selrect placed))
                              (grc/rect->center (:selrect (get objects (:id shape-main)))))]
    (reduce #(update %1 %2 gsh/move delta) objects ids)))

(defn- skewed?
  "Whether the axes of the transform of `shape` are not perpendicular."
  [shape]
  (let [{:keys [a b c d]} (ctk/axes-matrix shape)]
    (not (mth/close? (+ (* a c) (* b d)) 0 0.0001))))

(defn- layout-skewed?
  "Whether the layout of its parent skews the copy shape `shape` of
  `objects`: it fills in a direction, it does not author its geometry, and
  the layout resizes it along the parent's axes."
  [objects shape]
  (and (not (ctk/touched-group? shape :geometry-group))
       (some #(= :fill (get shape %)) [:layout-item-h-sizing :layout-item-v-sizing])
       (ctsl/any-layout-immediate-child? objects shape)
       (not (ctsl/position-absolute? shape))
       (skewed? shape)))

(defn- sync-descendant-orientation
  "A parent turned or moved by sync carries its whole subtree, including
   geometry overrides. Resize remains the job of constraints, not matrix
   scale: a parent turned and resized at once resizes its subtree through
   their constraints first, then turns and moves it as one piece. A swapped
   head the resize gives another size authors that size."
  [changes container before]
  (let [after    (get (pcb/get-objects changes) (:id before))
        resized? (and after
                      (not (and (mth/close? (-> before :selrect :width) (-> after :selrect :width))
                                (mth/close? (-> before :selrect :height) (-> after :selrect :height)))))
        moved?   (and after (not resized?)
                      (not (gpt/close? (gsh/shape->center before) (gsh/shape->center after))))
        changed? (and after
                      (or moved?
                          resized?
                          (not (mth/close? (or (:rotation before) 0) (or (:rotation after) 0) 1e-10))
                          (not= (boolean (:flip-x before)) (boolean (:flip-x after)))
                          (not= (boolean (:flip-y before)) (boolean (:flip-y after)))))
        ids      (when changed? (cfh/get-children-ids (:objects container) (:id before)))]
    (cond
      ;; a group or bool takes its bounds from its children, which sync places
      ;; one by one: a move or resize of its bounds carries nothing, and it
      ;; fits them again
      (and (seq ids)
           (#{:group :bool} (:type before))
           (or (and (or moved? resized?)
                    (mth/close? (or (:rotation before) 0) (or (:rotation after) 0) 1e-10)
                    (= (boolean (:flip-x before)) (boolean (:flip-x after)))
                    (= (boolean (:flip-y before)) (boolean (:flip-y after))))
               ;; a masked group takes all its geometry from its mask
               (:masked-group before)))
      (let [refit {:type :reg-objects :shapes [(:id before)]}]
        (pcb/add-changes changes container [refit] [refit]))

      (seq ids)
      (let [orientation (fn [shape]
                          (let [matrix (ctk/axes-matrix shape)]
                            (assoc shape :transform matrix :transform-inverse (gmt/inverse matrix))))
            turn        (ctk/orient-like (orientation before) (orientation after) (gsh/shape->center before))
            delta       (gpt/subtract (gsh/shape->center after) (gsh/shape->center before))
            ;; the subtree as the sync left it, under the parent placed as
            ;; before the sync, its grid holding the children the sync left
            placed      (when resized?
                          (let [objects (pcb/get-objects changes)
                                parent  (cond-> (merge after (select-keys before placement-geometry-attrs))
                                          (ctsl/grid-layout? after) (ctsl/assign-cells objects))]
                            (placed-like (assoc objects (:id before) parent) before after {})))
            ;; untouched swapped heads the resize gives another size
            scaled      (when resized?
                          (into #{}
                                (filter #(let [shape (get (:objects container) %)
                                               moved (get placed %)]
                                           (and (ctk/swapped? shape)
                                                (not (ctk/touched-group? shape :geometry-group))
                                                (some? moved)
                                                (not (and (mth/close? (:width shape) (:width moved))
                                                          (mth/close? (:height shape) (:height moved)))))))
                                ids))
            ;; the groups around a group or bool fit the children it carries,
            ;; once they are in their place: undone, once they are back
            refit       (when (and (#{:group :bool} (:type before))
                                   (#{:group :bool} (:type (get (:objects container) (:parent-id before)))))
                          [{:type :reg-objects :shapes [(:parent-id before)]}])]
        (cond-> changes
          (some? refit) (pcb/add-changes container [] refit)
          :always       (pcb/update-shapes ids
                                           (if resized?
                                             #(cond-> (get placed (:id %) %)
                                                (contains? scaled (:id %))
                                                (update :touched ctk/set-touched-group :geometry-group))
                                             #(cond-> % (some? turn) turn :always (gsh/move delta)))
                                           {:ignore-touched true})
          (some? refit) (pcb/add-changes container refit [])))

      :else
      changes)))

(defn- constraint-sized-main
  "`shape-main` resized to the dimensions the constraints of `shape-inst`, a
   copy head synced as a root, tie to its plain parent board: they follow the
   board's resizes, which are not overrides, so sync keeps them. Nil when no
   dimension is tied."
  [container shape-inst shape-main]
  (let [parent  (ctn/get-shape container (:parent-id shape-inst))
        width?  (contains? #{:scale :leftright} (:constraints-h shape-inst))
        height? (contains? #{:scale :topbottom} (:constraints-v shape-inst))]
    (when (and (cfh/frame-shape? parent)
               (not (cfh/root? parent))
               (nil? (:shape-ref parent))
               (or width? height?))
      (let [width  (:width (:selrect (if width? shape-inst shape-main)))
            height (:height (:selrect (if height? shape-inst shape-main)))]
        (gsh/transform-shape shape-main (ctm/change-size shape-main width height))))))

(defn- constraint-kept?
  "Whether the copy shape `shape-inst` keeps the geometry it shows at sync:
   its copy authors a constraint that ties one of its dimensions to its copy
   parent. A constraint applies to the resizes after it, so sync does not
   resize the shape through it again. A swap reaching the shape from its
   main (`shape-main` shows another component) brings the new size."
  [container shape-inst shape-main]
  (and (ctk/touched-group? shape-inst :constraints-group)
       (= (:component-id shape-inst) (:component-id shape-main))
       (or (contains? #{:scale :leftright} (:constraints-h shape-inst))
           (contains? #{:scale :topbottom} (:constraints-v shape-inst)))
       (some? (:shape-ref (ctn/get-shape container (:parent-id shape-inst))))))

(defn- sync-copy-recursive
  "Sync the copy shape `shape-inst` from `shape-main`, the main shape it
  pairs with, then pair their children (`compare-children`) and walk each
  pair. A normal sync leaves the copy's overrides (touched groups) as they
  are and only places a swapped child; a reset (`:reset?`) overwrites the
  overrides and clears them. `ctx` holds what stays the same along the
  walk: the copy's `:container`, the `:main-container` of the main shapes,
  the `:component` and its `:library`, the sync's `:file` and
  `:libraries`, the roots `:root-inst` and `:root-main`, and `:reset?`.
  The main shapes of the children of a copy shape that keeps its own
  geometry are placed like it first, so they get their expected geometry.
  The children of a grid copy with its own cells follow the flow of those
  cells instead of the main's order. With a `:subtree` in `ctx`, the shapes
  in `:path` above it are only walked through, towards that subtree."
  [changes {:keys [container main-container component reset? path] :as ctx} shape-inst shape-main]
  (shape-log :debug (:id shape-inst) container
             :msg "Sync shape direct recursive"
             :shape-inst (str (:name shape-inst) " " (pretty-uuid (:id shape-inst)))
             :component (:name component))
  (if (nil? shape-main)
    ;; This should not occur, but protect against it in any case
    changes
    (let [;; a copy shape that keeps its own geometry passes it on to its
          ;; children, which follow it as they follow their main's
          shape-before   shape-inst
          ;; a grid copy with its own cells orders its children as they flow
          own-flow?      (and (not reset?) (ctsl/grid-layout? shape-inst)
                              (ctk/touched-group? shape-inst :layout-grid-cells))
          root?          (= (:id shape-inst) (:id (:root-inst ctx)))
          own-geometry?  (boolean (and (not reset?) (or (ctk/touched-group? shape-inst :geometry-group)
                                                        (constraint-kept? container shape-inst shape-main))))
          own-flip?      (boolean (and (not reset?) (ctk/touched-group? shape-inst :flip-group)))
          ;; a shape that authors one of its geometry and its flips, but not
          ;; both, mirrors on its own axes where its flips against its root
          ;; differ from those of the side that owns them
          [flip-x? flip-y?] (if (and (not root?) (not= own-geometry? own-flip?))
                              (cond-> (relative-flip-difference shape-inst
                                                                (ctn/get-shape container (:id (:root-inst ctx)))
                                                                shape-main
                                                                (ctn/get-shape main-container (:id (:root-main ctx))))
                                own-geometry? (mirror-difference))
                              [false false])
          mirror?        (or flip-x? flip-y?)
          placed         (cond
                           own-geometry?
                           (cond-> (in-main-frame (if root? (:root-inst ctx) shape-inst)
                                                  (:root-inst ctx) (:root-main ctx))
                             mirror? (mirrored-on-own-axes flip-x? flip-y?))

                           (and own-flip? mirror?)
                           (mirrored-on-own-axes shape-main flip-x? flip-y?)

                           (and (not reset?) root?)
                           (constraint-sized-main container shape-inst shape-main))
          main-container (cond-> main-container
                           (and (some? placed) (not (close-geometry? placed shape-main)))
                           (update :objects placed-like shape-main placed
                                   (authored-constraints (:objects container)
                                                         (cfh/get-children-ids (:objects container) (:id shape-inst)))))
          ;; a shape above the synced subtree only passes on its main's context
          passing?       (and (some? path) (not= (:id shape-inst) (:subtree ctx)))
          ctx            (cond-> (assoc ctx :main-container main-container)
                           (not passing?) (dissoc :path :subtree))
          shape-main     (get-in main-container [:objects (:id shape-main)])
          changes        (cond-> changes
                           (not passing?)
                           (-> (sync-copy-shape ctx shape-inst shape-main)
                               (sync-descendant-orientation container shape-inst)))
          container      (assoc container :objects (pcb/get-objects changes))
          ctx            (assoc ctx :container container)
          shape-inst     (ctn/get-shape container (:id shape-inst))
          children-inst  (vec (ctn/get-direct-children container shape-inst))
          children-main  (vec (ctn/get-direct-children main-container shape-main))]
      (if passing?
        (let [child-inst (d/seek #(contains? path (:id %)) children-inst)
              child-main (when child-inst (d/seek #(ctk/is-main-of? % child-inst) children-main))]
          (if (and child-main (not (and (not reset?) (ctk/swapped? child-inst)
                                        (ctk/instance-head? child-main))))
            (sync-copy-recursive changes ctx child-inst child-main)
            changes))
        (cond-> (-> changes
                    (compare-children
                     children-inst
                     children-main
                     {:pair?     ctk/is-main-of?
                      :on-pair   (fn [changes child-inst child-main]
                                   (if (and (not reset?) (ctk/swapped? child-inst)
                                            (ctk/instance-head? child-main))
                                     (update-swapped-placement changes ctx child-inst child-main)
                                     (sync-copy-recursive changes ctx child-inst child-main)))
                      :only-inst (fn [changes child-inst]
                                   (remove-shape changes child-inst container))
                      :only-main (fn [changes child-main]
                                   (add-shape-to-instance changes ctx shape-inst child-main
                                                          (d/index-of children-main child-main)))})
                    (cond-> (not own-flow?) (reorder-copy-children shape-inst children-main container)))

          (ctsl/grid-layout? shape-inst)
          (update-grid-copy-attrs shape-before shape-main (not reset?))

          (and own-flow? (= :page (:type container)))
          (pcb/reorder-grid-children [(:id shape-inst)])

          ;; cells only carry between grids, so a copy that sync leaves
          ;; without one drops its own
          (and (not (ctsl/grid-layout? shape-inst)) (seq (:layout-grid-cells shape-inst)))
          (pcb/update-shapes [(:id shape-inst)]
                             #(-> % (dissoc :layout-grid-cells) (update :touched disj :layout-grid-cells))
                             {:ignore-touched true}))))))

(defn generate-rename-component
  "Generate the changes for rename the component with the given id, in the current file library."
  [changes id new-name library-data]
  (let [[path name]   (cpn/split-group-name new-name)]
    (-> changes
        (pcb/with-library-data library-data)
        (pcb/update-component id #(assoc % :path path :name name)))))

(defn- settle-updated-main-placement
  "Place the swapped heads of the main of `component`, as `changes` leave
   them, by the positions they take, the heads a pushed swap adds included."
  [changes libraries component-file component]
  (let [file      (get libraries component-file)
        container (ctf/get-component-container (:data file) component)
        objects   (:objects container)
        swapped   (fn [objects]
                    (filter #(ctk/swapped? (get objects %))
                            (cfh/get-children-ids objects (:main-instance-id component))))
        redo      (into [] (remove :local-change?) (:redo-changes changes))]
    ;; only a main with swapped heads, or one the push adds shapes to, has any
    (if (or (seq (swapped objects)) (some #(= :add-obj (:type %)) redo))
      (let [file (update file :data cfc/process-changes redo false)
            page (ctf/get-component-container (:data file) component)
            ids  (swapped (:objects page))]
        (if (seq ids)
          (pcb/concat-changes changes
                              (-> (pcb/empty-changes)
                                  (pcb/with-container page)
                                  (pcb/with-objects (:objects page))
                                  (generate-sync-transformed-placement file libraries page objects ids)))
          changes))
      changes)))

(defn update-main-nesting-loop?
  "Whether updating the main of the copy head `shape-id` of `container` from
   the copy would nest its component inside itself: the copy holds a copy of
   its component, or of a component whose main holds one, through every
   level."
  [libraries container shape-id]
  (let [component-id (:component-id (ctn/get-shape container shape-id))]
    (contains? (ctn/held-component-ids (cfh/get-children (:objects container) shape-id) libraries)
               component-id)))

(defn generate-author-constraint-places
  "A copy shape of `ids` whose constraint an update changed, from the shapes
   `before` to those of `changes`, keeps its place as an override where its
   board has another size than its main's along the changed axis: its place
   came through the old constraint, and the new one applies only to the
   resizes after it. A sync would otherwise place it through the new one."
  [changes container libraries before ids]
  (let [after (pcb/get-objects changes)
        authored
        (filter
         (fn [id]
           (let [old   (get before id)
                 shape (get after id)
                 frame (get after (:frame-id shape))
                 h?    (not= (:constraints-h old) (:constraints-h shape))
                 v?    (not= (:constraints-v old) (:constraints-v shape))]
             (when (and (or h? v?)
                        (:shape-ref shape)
                        (:shape-ref frame)
                        (not (ctk/touched-group? shape :geometry-group))
                        (not (and (ctsl/any-layout-immediate-child? after shape)
                                  (not (ctsl/position-absolute? shape)))))
               (when-let [main-frame (ctf/find-ref-shape nil (assoc container :objects after) libraries frame
                                                         :include-deleted? true)]
                 (or (and h? (not (mth/close? (:width frame) (:width main-frame) 0.01)))
                     (and v? (not (mth/close? (:height frame) (:height main-frame) 0.01))))))))
         ids)]
    (cond-> changes
      (seq authored)
      (pcb/update-shapes authored #(update % :touched ctk/set-touched-group :geometry-group)
                         {:ignore-touched true}))))

(defn generate-sync-shape-inverse
  "Generate changes to update the component a shape is linked to, from
  the values in the shape and all its children. An update that would nest
  the component inside itself changes nothing."
  [changes libraries container shape-id]
  (shape-log :debug shape-id container :msg "Sync shape inverse" :shape (str shape-id))
  (let [shape-inst     (ctn/get-shape container shape-id)
        library        (dm/get-in libraries [(:component-file shape-inst) :data])
        component      (when-not (update-main-nesting-loop? libraries container shape-id)
                         (ctkl/get-component library (:component-id shape-inst)))

        ;; a variant takes its name from its set, so the copy keeps its own
        keep-name?     (ctk/is-variant? component)

        ;; The component name is normalized (path separators with one space at
        ;; each side), so the name synced to the main instance root must be
        ;; normalized too. Otherwise the root would not match the component's
        ;; path+name and the file would fail :invalid-main-instance-name.
        rename?        (and (some? component)
                            (not keep-name?)
                            (contains? (:touched shape-inst) :name-group))
        original-name  (:name shape-inst)
        clean-name     (when rename?
                         (cpn/clean-path original-name))
        shape-inst     (cond-> shape-inst
                         (some? clean-name)
                         (assoc :name clean-name))

        ;; When the synced shape is itself the component's main instance root,
        ;; `find-remote-shape` returns nil and the recursive sync never reaches
        ;; it, so it must be renamed explicitly to keep it matching the
        ;; component's path+name.
        main-root?     (and (some? component)
                            (= (:id shape-inst) (:main-instance-id component)))

        changes        (cond-> changes
                         (some? clean-name)
                         (generate-rename-component (:component-id shape-inst) clean-name library)

                         (and (some? clean-name)
                              main-root?
                              (not= clean-name original-name))
                         (pcb/add-changes container
                                          [{:type :mod-obj
                                            :id (:id shape-inst)
                                            :local-change? true
                                            :operations [{:type :set :attr :name :val clean-name}]}]
                                          [{:type :mod-obj
                                            :id (:id shape-inst)
                                            :local-change? true
                                            :operations [{:type :set :attr :name :val original-name}]}]))]

    (if component
      (let [synced-ids     (volatile! #{})
            main-container (ctf/get-component-container library component)
            root-main      (ctf/get-component-root library component)
            center         (grc/rect->center (:selrect shape-inst))]
        (-> (update-main-recursive changes
                                   {:container      container
                                    :main-container main-container
                                    :component      component
                                    :libraries      libraries
                                    :root-inst      shape-inst
                                    :root-main      root-main
                                    :keep-name?     keep-name?
                                    ;; An orientation the copy root inherits places it
                                    ;; and is not pushed into the main. Sync composes a
                                    ;; root with its parent's turn; a top copy root that
                                    ;; does not author its geometry inherits all of it
                                    ;; but the flips it authors.
                                    :inherited-turn (if (and (:component-root shape-inst)
                                                             (not (ctk/touched-group? shape-inst :geometry-group)))
                                                      (let [[x? y?] (when (ctk/touched-group? shape-inst :flip-group)
                                                                      (flip-difference shape-inst root-main))]
                                                        (ctk/orient-like shape-inst
                                                                         (cond-> root-main
                                                                           (or x? y?) (mirrored-on-own-axes x? y?))
                                                                         center))
                                                      (when-let [parent (ctn/get-shape container (:parent-id shape-inst))]
                                                        (ctk/orient-like parent
                                                                         (or (ctn/get-shape main-container (:parent-id root-main)) {})
                                                                         center)))
                                    :remote-synced  (when-not (:component-root shape-inst) true)
                                    :synced-ids     synced-ids}
                                   shape-inst
                                   (ctf/find-remote-shape container libraries shape-inst))
            (mark-local-changes @synced-ids)
            (settle-updated-main-placement libraries (:component-file shape-inst) component)))
      changes)))

(defn split-local-changes
  "`changes` of an update main (`generate-sync-shape-inverse`) as `[local
  main]`: the changes of the copy, in the current file, and those of the
  main, which may live in a library; both without the mark that tells them
  apart."
  [changes]
  (let [part (fn [pred]
               (let [xf (comp (filter pred) (map #(dissoc % :local-change?)))]
                 (-> changes
                     (update :redo-changes #(into [] xf %))
                     (update :undo-changes #(into [] xf %)))))]
    [(part :local-change?) (part (complement :local-change?))]))

(defn- kept-geometry?
  "Whether the copy shape `shape-inst` shows a geometry that sync kept for
   it instead of one it authors: its own constraint keeps its size
   (`constraint-kept?`), or it follows an ancestor that does (`kept?`)."
  [container shape-inst shape-main kept?]
  (and (not (ctk/touched-group? shape-inst :geometry-group))
       (or kept? (constraint-kept? container shape-inst shape-main))))

(defn- pushed-placement
  "The placement that an update main gives to `shape-main`, in the frame of
   the main: what the copy shape `shape-inst` shows, or for a geometry that
   sync kept (`kept?`) the main's own, as `placed` has it, with the flips
   the copy authors. `placed` is `shape-main` where its pushed parent takes
   it."
  [{:keys [root-inst root-main inherited-turn kept?]} shape-inst placed]
  (let [turn  (or inherited-turn identity)
        shown (ctk/reposition-shape (turn shape-inst) (turn root-inst) root-main)]
    (if kept?
      (let [[x? y?] (when (ctk/touched-group? shape-inst :flip-group) (flip-difference shown placed))]
        (cond-> placed (or x? y?) (mirrored-on-own-axes x? y?)))
      shown)))

(defn- set-sizing
  "Set the layout `sizing` of `shape` of `container`, with its undo."
  [changes container shape sizing]
  (let [operations (fn [values]
                     (mapv (fn [attr] {:type :set :attr attr :val (get values attr) :ignore-touched true})
                           (keys sizing)))]
    (pcb/add-changes changes container
                     [{:type :mod-obj :id (:id shape) :operations (operations sizing)}]
                     [{:type :mod-obj :id (:id shape) :operations (operations shape)}])))

(defn- pushed-size-sizing
  "The layout sizing that `shape-main` of `objects` takes when an update main
   pushes the geometry of `source`, the copy shape `shape-inst` of
   `inst-objects`, into it: fixed on each axis that a layout sizes (fill or
   auto) and that the push resizes, or on both when it turns the shape in its
   parent, since a layout resizes a turned child. Only a copy that authors
   its geometry resizes or turns the main, and no copy authors a size its own
   layout gives it; the layout sizes the rest. A shape
   that is not a layout drops the sizing, which leaves it fixed as its copies
   are. A sizing the copy authors is pushed as it is."
  [objects shape-main inst-objects shape-inst source]
  (let [laid?    (and (ctk/touched-group? shape-inst :geometry-group)
                      (or (ctsl/any-layout-immediate-child? objects shape-main)
                          (ctsl/any-layout? shape-main)))
        ;; the axes of a shape relative to its parent's
        in-parent (fn [objects shape]
                    (cond-> (ctk/axes-matrix shape)
                      (cfh/frame-shape? (get objects (:parent-id shape)))
                      (gmt/multiply (gmt/inverse (ctk/axes-matrix (get objects (:parent-id shape)))))))
        turned?  (not (gmt/unit? (gmt/multiply (in-parent inst-objects shape-inst)
                                               (gmt/inverse (in-parent objects shape-main)))))
        ;; whether the copy's own layout gives it its size on an axis
        copy-sized? (fn [sizing]
                      (let [value (get shape-inst sizing)]
                        (or (and (contains? #{:fill :auto} value)
                                 (ctsl/any-layout-immediate-child? inst-objects shape-inst)
                                 (not (ctsl/position-absolute? shape-inst)))
                            (and (= :auto value) (ctsl/any-layout? shape-inst)))))
        fix?     (fn [sizing size]
                   (and laid?
                        (not (ctk/touched-group? shape-inst sizing))
                        (contains? #{:fill :auto} (get shape-main sizing))
                        ;; no layout fills a shape the push leaves absolute
                        (not (and (= :fill (get shape-main sizing))
                                  (ctsl/position-absolute? shape-inst)))
                        (or turned?
                            (and (not (copy-sized? sizing))
                                 (not (mth/close? (get source size) (get shape-main size)))))))
        fixed    (when (ctsl/any-layout? shape-main) :fix)]
    (cond-> {}
      (fix? :layout-item-h-sizing :width) (assoc :layout-item-h-sizing fixed)
      (fix? :layout-item-v-sizing :height) (assoc :layout-item-v-sizing fixed))))

(defn- with-main-values
  "`shape-inst`, a copy shape, with the values of `shape-main`, its main
   shape, in the groups it does not override, other than its placement:
   the copy only shows those, maybe from an older version of the main. A
   text keeps from its content the styles it overrides, and the tokens
   follow their attributes: those of the radius name the corners as the copy
   shows them, which mirrors the main's when their flips differ."
  [shape-inst shape-main]
  (let [touched (or (:touched shape-inst) #{})
        type    (:type shape-inst)
        inherited? (fn [attr]
                     (let [group (ctk/resolve-sync-group type attr)]
                       (and (some? group)
                            (not (contains? touched group))
                            (not (contains? placement-groups group)))))
        attrs   (filter inherited? (keys ctk/sync-attrs))
        tokens  (into #{} (mapcat #(get token-attrs-by-sync-attr %)) attrs)]
    (cond-> (reduce #(assoc %1 %2 (get shape-main %2)) shape-inst attrs)
      (seq tokens)
      (assoc :applied-tokens (merge (apply dissoc (:applied-tokens shape-inst) tokens)
                                    (-> (:applied-tokens shape-main)
                                        (ctsr/tokens-in-orientation shape-main shape-inst)
                                        (select-keys tokens))))

      (and (cfh/text-shape? shape-inst) (contains? touched :content-group))
      (assoc :content (txt/merge-overrides (:content shape-inst) (:content shape-main)
                                           (txt/text-overrides touched))))))

(defn- update-main-shape
  "Push the copy shape `shape-inst` into `shape-main`, the main shape it
  pairs with: the copy's overrides and its placement go into the main, which
  keeps its own values in the other groups (`with-main-values`), and the
  touched groups move there (the copy keeps a swap). A geometry that
  sync kept for the copy (`:kept?`) is not the copy's, so the main keeps
  its own, where its parent takes it (`:pushed`, `pushed-placement`). Only
  a layout parent pushes the layout child attributes of its children; under
  any other parent, the copy keeps those it authored."
  [changes {:keys [container main-container root-inst root-main remote-synced inherited-turn kept? pushed keep-name?]} shape-inst shape-main]
  (let [;; the root of a variant keeps its name, and the copy its override of it
        keep-name? (and keep-name? (= (:id shape-inst) (:id root-inst)))
        inst-touched (cond-> (:touched shape-inst) keep-name? (disj :name-group))
        source (cond-> (with-main-values shape-inst shape-main)
                 keep-name? (assoc :name (:name shape-main))
                 (some? inherited-turn) inherited-turn
                 kept? (merge (select-keys @pushed (cond-> placement-geometry-attrs
                                                     (= :path (:type shape-inst)) (conj :content)))))
        ;; the axes a layout sized that take the pushed size, fixed as a resize fixes them
        fixed (when-not kept? (pushed-size-sizing (:objects main-container) shape-main
                                                  (:objects container) shape-inst source))
        ;; the layout child groups the copy authored that no layout parent pushes
        kept-items (when (and (not= (:id shape-inst) (:id root-inst))
                              (not (ctsl/any-layout? (:objects main-container) (:parent-id shape-main))))
                     (set/intersection inst-touched
                                       (into #{} (map #(ctk/resolve-sync-group (:type shape-inst) %))
                                             layout-child-attrs)))]
    (cond-> (-> changes
                (update-attrs shape-main
                              source
                              root-main
                              ;; the pushed placement is in the main's frame
                              (cond
                                kept?                  root-main
                                (some? inherited-turn) (inherited-turn root-inst)
                                :else                  root-inst)
                              main-container false)
                ;; the copy keeps the sizing it pushed
                (cond-> (seq fixed)
                  (-> (set-sizing main-container shape-main fixed)
                      (set-sizing container shape-inst fixed)))
                ;; the copy keeps its swap and the overrides it does not push,
                ;; and the main takes the others
                (set-touched shape-inst container
                             (not-empty (cond-> (set kept-items)
                                          (ctk/swapped? shape-inst) (conj :swap-group)
                                          (and keep-name? (ctk/touched-group? shape-inst :name-group))
                                          (conj :name-group))))
                ;; A previous update is not a reset of the main's authored
                ;; overrides. Repeating it must retain the groups it pushed,
                ;; and a main that is itself a copy authors the sizing the
                ;; push fixes.
                (set-touched shape-main main-container
                             (cond-> (set/union (:touched shape-main) (set/difference inst-touched kept-items))
                               (:shape-ref shape-main)
                               (into (map #(ctk/resolve-sync-group (:type shape-main) %)) (keys fixed)))))
      (ctsl/any-layout? shape-main)
      (update-layout-children main-container shape-main shape-inst
                              #(ctf/get-shape-in-copy container % shape-inst) false)

      :always
      (change-remote-synced shape-inst container remote-synced))))

(defn- update-main-recursive
  "Push the copy shape `shape-inst` into `shape-main`, the main shape it
  pairs with, then pair their children (`compare-children`) and walk each
  pair: the update main of a copy. A swapped child does not pair, so the
  main child it replaces is removed and the swapped child is added in its
  place. `ctx` is that of `sync-copy-recursive`, with the `:libraries`, the
  `:remote-synced` the copy shapes take (true when it starts below the copy
  root), and `:synced-ids`, which collects the synced copy shapes."
  [changes {:keys [container main-container component synced-ids] :as ctx} shape-inst shape-main]
  (shape-log :debug (:id shape-inst) container
             :msg "Sync shape inverse recursive"
             :shape-inst (str (:name shape-inst) " " (pretty-uuid (:id shape-inst)))
             :component (:name component))
  (if (nil? shape-main)
    ;; This should not occur, but protect against it in any case
    changes
    (let [children-inst (vec (ctn/get-direct-children container shape-inst))
          children-main (vec (ctn/get-direct-children main-container shape-main))
          ;; the main shapes added for copy children, by copy child id
          added         (volatile! {})
          kept?         (kept-geometry? container shape-inst shape-main (:kept? ctx))
          ctx           (assoc ctx :kept? kept?)
          ;; the main shapes where the push takes them: a shape that authors its
          ;; geometry or its flips carries its subtree. Only a kept geometry
          ;; below reads them
          placed        (or (:placed ctx) (delay (:objects main-container)))
          pushed        (delay (pushed-placement ctx shape-inst (get @placed (:id shape-main))))
          ctx           (assoc ctx
                               :pushed pushed
                               :placed (if (or (ctk/touched-group? shape-inst :geometry-group)
                                               (ctk/touched-group? shape-inst :flip-group))
                                         (delay (let [placed-main (get @placed (:id shape-main))]
                                                  (cond-> @placed
                                                    (not (close-geometry? @pushed placed-main))
                                                    (placed-like placed-main @pushed
                                                                 (authored-constraints
                                                                  (:objects container)
                                                                  (cfh/get-children-ids (:objects container) (:id shape-inst)))))))
                                         placed))]
      (vswap! synced-ids conj (:id shape-inst))
      (cond-> (-> changes
                  (update-main-shape ctx shape-inst shape-main)
                  (compare-children
                   children-inst
                   children-main
                   {:pair?     (fn [child-main child-inst]
                                 (and (ctk/is-main-of? child-main child-inst)
                                      (not (ctk/swapped? child-inst))))
                    :on-pair   (fn [changes child-inst child-main]
                                 (update-main-recursive changes ctx child-inst child-main))
                    :only-inst (fn [changes child-inst]
                                 (add-shape-to-main changes (assoc ctx :added added) shape-main child-inst
                                                    (d/index-of children-inst child-inst)))
                    :only-main (fn [changes child-main]
                                 (remove-shape changes child-main main-container))
                    :inverse?  true})
                  (reorder-main-children shape-main shape-inst children-inst @added main-container))

        (ctsl/grid-layout? shape-main)
        (update-grid-main-attrs shape-main shape-inst children-inst @added main-container)))))

(defn- reorder-main-children
  "Order the children of `shape-main` as the copy's `children-inst`, each by
  the main shape it pairs with or the one `added` for it, in one change that
  its undo reverts. A main that is a grid copy with its own cells, once it
  takes the copy's, orders them as they flow in those cells, as sync orders
  such a copy."
  [changes shape-main shape-inst children-inst added main-container]
  (let [own-flow? (and (:shape-ref shape-main) (ctsl/grid-layout? shape-main) (ctsl/grid-layout? shape-inst)
                       (or (ctk/touched-group? shape-main :layout-grid-cells)
                           (ctk/touched-group? shape-inst :layout-grid-cells)))
        children-inst (if own-flow?
                        (let [by-id (d/index-by :id children-inst)]
                          (into [] (keep by-id) (:shapes (ctsl/reorder-grid-children shape-inst))))
                        children-inst)
        order (into [] (keep #(get added (:id %) (:shape-ref %))) children-inst)
        reorder (fn [shapes]
                  {:type :reorder-children
                   :parent-id (:id shape-main)
                   :shapes shapes
                   :allow-altering-copies true})]
    (if (= order (vec (:shapes shape-main)))
      changes
      (pcb/add-changes changes main-container
                       [(reorder order)]
                       [(reorder (vec (:shapes shape-main)))]))))

(defn- mark-local-changes
  "Mark as `:local-change?` the changes of the copy shapes `ids`. The inverse
  sync may update a component of a remote library, so the frontend commits
  the copy's changes and the main's apart."
  [changes ids]
  (let [check-local (fn [change]
                      (cond-> change
                        (contains? ids (:id change))
                        (assoc :local-change? true)))]
    (-> changes
        (update :redo-changes #(mapv check-local %))
        (update :undo-changes #(apply list (map check-local %))))))


;; ---- Operation generation helpers ----

(defn- index-positions
  "A map of each value of `key-fn` among the elements of the vector `v` to
  their positions, in order."
  [key-fn v]
  (reduce-kv (fn [index position x]
               (update index (key-fn x) (fnil conj []) position))
             {}
             v))

(defn- compare-children
  "Pair the children of a copy shape with the children of its main and call
  the callback of each case:
    - `on-pair` for a copy child and the main child it pairs with
      (`(pair? child-main child-inst)`);
    - `only-inst` and `only-main` for a child that pairs with none;
    - `moved` (optional), after `on-pair`, for a pair found out of place.
      The main's order wins, so the copy child is looked up; with
      `inverse?` the copy's order wins, and the main child is looked up.

  The children are walked in order, side by side. A child out of place is
  looked up by its reference (`index-positions`), not searched, so the walk
  takes linear time; a child taken out of order is skipped when the walk
  reaches it."
  [changes children-inst children-main {:keys [pair? on-pair only-inst only-main moved inverse?]}]
  (let [insts        (vec children-inst)
        mains        (vec children-main)
        insts-by-ref (index-positions :shape-ref insts)
        mains-by-id  (index-positions :id mains)

        ;; the first position from `position` on whose child was not taken
        ;; out of order
        next-position
        (fn [v position taken]
          (loop [position position]
            (if (and (< position (count v))
                     (contains? taken (:id (nth v position))))
              (recur (inc position))
              position)))

        ;; the first child from `position` on, with `key` in `index`, not
        ;; taken and accepted by `pred`
        find-child
        (fn [index key v position taken pred]
          (some (fn [p]
                  (let [child (nth v p)]
                    (when (and (>= p position)
                               (not (contains? taken (:id child)))
                               (pred child))
                      child)))
                (get index key)))

        remaining
        (fn [v position taken]
          (remove #(contains? taken (:id %)) (subvec v (min position (count v)))))]

    (loop [i           0
           j           0
           taken-insts #{}
           taken-mains #{}
           changes     changes]
      (let [i          (next-position insts i taken-insts)
            j          (next-position mains j taken-mains)
            child-inst (get insts i)
            child-main (get mains j)]
        (cond
          (and (nil? child-inst) (nil? child-main))
          changes

          (nil? child-inst)
          (reduce only-main changes (remaining mains j taken-mains))

          (nil? child-main)
          (reduce only-inst changes (remaining insts i taken-insts))

          (pair? child-main child-inst)
          (recur (inc i) (inc j) taken-insts taken-mains
                 (on-pair changes child-inst child-main))

          :else
          (let [child-inst' (find-child insts-by-ref (:id child-main) insts i taken-insts
                                        #(pair? child-main %))
                child-main' (find-child mains-by-id (:shape-ref child-inst) mains j taken-mains
                                        #(pair? % child-inst))]
            (cond
              (nil? child-inst')
              (recur i (inc j) taken-insts taken-mains
                     (only-main changes child-main))

              (nil? child-main')
              (recur (inc i) j taken-insts taken-mains
                     (only-inst changes child-inst))

              inverse?
              (recur (inc i) j taken-insts (conj taken-mains (:id child-main'))
                     (cond-> (on-pair changes child-inst child-main')
                       moved (moved child-inst child-main')))

              :else
              (recur i (inc j) (conj taken-insts (:id child-inst')) taken-mains
                     (cond-> (on-pair changes child-inst' child-main)
                       moved (moved child-inst' child-main))))))))))

(defn- shape-label
  "The container and the shape, for the log."
  [shape container]
  (str (if (cfh/page? container) "[P " "[C ")
       (pretty-uuid (:id container)) "] "
       (:name shape)
       " "
       (pretty-uuid (:id shape))))

(defn- add-obj-change
  "The change that adds `shape` at `index` of its parent."
  [shape index]
  (cond-> {:type :add-obj
           :id (:id shape)
           :parent-id (:parent-id shape)
           :index index
           :ignore-touched true
           :obj shape}
    (:frame-id shape)
    (assoc :frame-id (:frame-id shape))))

(defn- del-obj-change
  [id]
  {:type :del-obj
   :id id
   :ignore-touched true})

(defn- add-shape-to-instance
  "Add to the copy shape `parent-inst`, at `index`, a copy of `child-main`,
  a child of the main shape it pairs with."
  [changes {:keys [container main-container root-inst root-main]}
   parent-inst child-main index]
  (shape-log :info (:id child-main) main-container
             :msg (str "ADD " (shape-label child-main container)))
  (let [all-parents      (into [(:id parent-inst)]
                               (cfh/get-parent-ids (:objects container) (:id parent-inst)))

        ;; a new shape is synced with its main shape
        update-new-shape (fn [new-shape original-shape]
                           (-> (ctk/reposition-shape new-shape root-main root-inst)
                               (assoc :shape-ref (:id original-shape))
                               (dissoc :touched)))

        [_ new-shapes _]
        (ctst/clone-shape child-main
                          (:id parent-inst)
                          (:objects main-container)
                          :update-new-shape update-new-shape
                          :dest-objects (:objects container))]

    (pcb/add-changes changes container
                     (conj (mapv #(add-obj-change % index) new-shapes)
                           {:type :reg-objects :shapes all-parents})
                     ;; the parents are recalculated after the shapes are removed
                     (cons {:type :reg-objects :shapes all-parents}
                           (map (comp del-obj-change :id) new-shapes)))))

(defn- author-pushed-constraints
  "A pushed shape keeps the constraints the copy showed, authored when they
   differ from those of its new `reference`."
  [shape reference]
  (cond-> shape
    (and reference
         (not-every? #(ctk/attr-equal? % reference shape) [:constraints-h :constraints-v :fixed-scroll]))
    (update :touched ctk/set-touched-group :constraints-group)))

(defn- author-pushed-items
  "A shape pushed below its head keeps the layout item values the copy
   showed, authored when they differ from those of its new `reference`. Only
   a `parent` with a layout gives them to its children."
  [shape parent reference]
  (cond-> shape
    (and reference (ctsl/any-layout? parent))
    (as-> $ (reduce (fn [shape attr]
                      (cond-> shape
                        (not= (get shape attr) (get reference attr))
                        (update :touched ctk/set-touched-group (ctk/resolve-sync-group (:type shape) attr))))
                    $ layout-child-attrs))))

(defn- rehead-pushed-swap
  "A pushed swap becomes a plain nested copy. Its old position's
   orientation and constraints become authored when they differ from its
   own main."
  [shape main container]
  (let [shape (-> shape
                  (assoc :shape-ref (:id main))
                  (ctk/remove-swap-group))
        main-container (when main
                         (main-in-parent-orientation (:container (meta main)) main
                                                     container shape false))
        expected (get-in main-container [:objects (:id main)])
        ;; a mirrored shape can store another rotation for the same axes
        groups   (when expected
                   (kept-orientation-groups shape (flip-difference shape expected)
                                            #(gmt/unit? (gmt/multiply (ctk/axes-matrix expected)
                                                                      (gmt/inverse (ctk/axes-matrix %))))))]
    (cond-> shape
      (seq groups)
      (update :touched #(reduce ctk/set-touched-group % groups))

      :always
      (author-pushed-constraints main))))

(defn- same-pushed-value?
  "Whether a pushed shape's `value` of `attr` shows as its reference's
   `other`: no fills or strokes and an empty list of them look the same."
  [attr value other]
  (or (= value other)
      (and (#{:fills :strokes} attr) (empty? value) (empty? other))))

(defn- author-pushed-content
  "Taking a new content reference makes the pushed differences authored.
   Placement still follows the position, and existing overrides survive."
  [shape reference]
  (if (or (nil? reference) (ctk/swapped? shape))
    shape
    (let [text? (cfh/text-shape? shape)
          groups (into #{}
                       (keep (fn [attr]
                               (let [group (ctk/resolve-sync-group (:type shape) attr)]
                                 (when (and group
                                            (not (contains? placement-groups group))
                                            (not= attr :position-data)
                                            (not (and text? (= attr :content)))
                                            (not (same-pushed-value? attr (get shape attr) (get reference attr))))
                                   group))))
                       ctk/updatable-attrs)
          text-groups (when text?
                        (cond-> (txt/override-groups (:content reference) (:content shape))
                          (txt/drops-typography? (txt/text-overrides (:touched shape)))
                          (disj :text-content-typography)))
          groups (cond-> (into groups text-groups)
                   (seq text-groups) (conj :content-group))]
      (cond-> shape
        (seq groups) (update :touched (fnil into #{}) groups)))))

(defn- with-touched
  "`shape` with the touched groups `touched`; a shape with none has no
   `:touched`."
  [shape touched]
  (if (seq touched)
    (assoc shape :touched (set touched))
    (dissoc shape :touched)))

(defn- add-shape-to-main
  "Add to the main shape `parent-main`, at `index`, a copy of `child-inst`,
  a child of the copy shape that pairs with it; `child-inst` then refers to
  the new main shape."
  [changes {:keys [container main-container root-inst root-main libraries added synced-ids inherited-turn]}
   parent-main child-inst index]
  (shape-log :info (:id child-inst) container
             :msg (str "ADD " (shape-label child-inst main-container)))
  (let [all-parents  (into [(:id parent-main)]
                           (cfh/get-parent-ids (:objects main-container) (:id parent-main)))

        ;; A swapped head pushed to the main replaces the main child it refers to.
        ;; Inside a copy of the main it takes the position of that child;
        ;; elsewhere it is a plain copy of its own component.
        swap-in-copy?    (and (ctk/swapped? child-inst)
                              (seq (ctn/get-parent-copy-heads (:objects main-container) parent-main)))
        replaced         (when swap-in-copy?
                           (ctn/get-shape main-container (:shape-ref child-inst)))
        content-main     (when (and (ctk/swapped? child-inst) (not swap-in-copy?))
                           (ctf/find-content-ref-shape nil container libraries child-inst
                                                       :include-deleted? true
                                                       :with-context? true))
        ;; copy shapes in the main's orientation, without the turn the copy inherits
        in-main          (fn [shape]
                           (-> (cond-> shape (some? inherited-turn) inherited-turn)
                               (ctk/reposition-shape (cond-> root-inst (some? inherited-turn) inherited-turn)
                                                     root-main)))

        ;; The parent's inverse sync already pushed its geometry. Compare
        ;; against that frame, rather than its original container value.
        placement-container
        (cond-> main-container
          content-main
          (assoc-in [:objects (:id parent-main)]
                    (-> (ctn/get-shape container (:parent-id child-inst))
                        (in-main)
                        (assoc :id (:id parent-main)
                               :shape-ref (:shape-ref parent-main)))))

        ;; the layout child groups the copy authored under a parent with no
        ;; layout, which stay with the copy as an update of a pair keeps them
        kept-items (fn [shape]
                     (let [layout? (if (= (:id shape) (:id child-inst))
                                     (ctsl/any-layout? parent-main)
                                     (ctsl/any-layout? (:objects container) (:parent-id shape)))]
                       (when-not (or layout? (= (:id shape) (:id root-inst)))
                         (set/intersection (set (:touched shape))
                                           (into #{} (map #(ctk/resolve-sync-group (:type shape) %))
                                                 layout-child-attrs)))))

        update-new-shape (fn [new-shape original-shape]
                           (cond-> (in-main new-shape)
                             (and (= (:id original-shape) (:id child-inst))
                                  (ctk/swapped? child-inst)
                                  (not swap-in-copy?))
                             (rehead-pushed-swap content-main placement-container)

                             (seq (kept-items original-shape))
                             (as-> $ (with-touched $ (set/difference (set (:touched $)) (kept-items original-shape))))))

        ;; the copy now follows the main, swap included
        update-original-shape (fn [original-shape new-shape]
                                (-> original-shape
                                    (assoc :shape-ref (:id new-shape))
                                    (with-touched (kept-items original-shape))))

        [new-head new-shapes updated-shapes]
        (ctst/clone-shape child-inst
                          (:id parent-main)
                          (:objects container)
                          :update-new-shape update-new-shape
                          :update-original-shape update-original-shape
                          :frame-id (if (cfh/frame-shape? parent-main)
                                      (:id parent-main)
                                      (:frame-id parent-main)))

        _ (some-> added (vswap! assoc (:id child-inst) (:id new-head)))
        ;; the copy shapes it relinks are changes of the copy's file
        _ (some-> synced-ids (vswap! into (map :id) updated-shapes))

        new-shapes
        (if swap-in-copy?
          (let [objects          (d/index-by :id new-shapes)
                position         (ctf/find-ref-shape nil main-container libraries replaced
                                                     :include-deleted? true
                                                     :with-context? true)
                take-position    (ctf/take-position nil libraries objects new-head (:shape-ref replaced) position)
                position-objects (get-in (meta position) [:container :objects])
                ;; the head takes the place the replaced child authored
                placement        (set/intersection (set (:touched replaced)) placement-groups)
                ;; a plain copy of the position has its size, unless the replaced child or the copy authored its geometry
                sized?           (fn [shape]
                                   (and (= (:id shape) (:id new-head)) position
                                        (not (ctk/swapped? shape))
                                        (not (contains? placement :geometry-group))
                                        (not (ctk/touched-group? shape :geometry-group))))
                positioned       (mapv (fn [shape]
                                         (let [shape (take-position shape)]
                                           (cond-> shape (sized? shape) (sized-like position))))
                                       new-shapes)
                by-id            (d/index-by :id positioned)
                head             (get by-id (:id new-head))
                ;; the position's subtree placed like a head that is a plain copy of it
                placed           (when (and position (not (ctk/swapped? head)))
                                   (placed-like position-objects position head
                                                (authored-constraints by-id (cfh/get-children-ids by-id (:id head)))))
                ;; the shapes that keep their pushed geometry: the head and the subtrees of those that author theirs or are swapped
                kept-ids         (into #{(:id head)}
                                       (comp (filter #(or (ctk/touched-group? % :geometry-group) (ctk/swapped? %)))
                                             (mapcat #(cfh/get-children-ids-with-self by-id (:id %))))
                                       positioned)
                follow-position  (fn [shape]
                                   (let [expected (get placed (:shape-ref shape))]
                                     (if (and expected
                                              (not (contains? kept-ids (:id shape)))
                                              (= (:type shape) (:type expected)))
                                       (merge shape (select-keys expected (cond-> placement-geometry-attrs
                                                                            (= :path (:type shape)) (conj :content))))
                                       shape)))]
            (mapv (fn [shape]
                    (let [shape (cond-> (follow-position shape)
                                  (and (= (:id shape) (:id new-head)) (seq placement))
                                  (update :touched (fnil into #{}) placement))]
                      (cond-> (author-pushed-content shape (get position-objects (:shape-ref shape)))
                        (not= (:id shape) (:id new-head))
                        (-> (author-pushed-constraints (get position-objects (:shape-ref shape)))
                            (author-pushed-items (get by-id (:parent-id shape))
                                                 (get position-objects (:shape-ref shape)))))))
                  positioned))
          new-shapes)

        ;; the link of a copy shape with its main
        set-link
        (fn [shape]
          {:type :mod-obj
           :id (:id shape)
           :operations (mapv (fn [attr] {:type :set :attr attr :val (get shape attr)})
                             [:component-id :component-file :component-root :shape-ref :touched])})]

    (-> changes
        ;; each undo goes with its redo, and the undo list runs backwards:
        ;; the new shapes are deleted, children first, then the parents refit
        (pcb/add-changes main-container
                         (conj (mapv #(assoc (add-obj-change % index) :frame-id (:frame-id %)) new-shapes)
                               {:type :reg-objects :shapes all-parents})
                         (into [{:type :reg-objects :shapes all-parents}]
                               (map (comp del-obj-change :id))
                               new-shapes))
        (pcb/add-changes container
                         (map set-link updated-shapes)
                         (map #(set-link (ctn/get-shape container (:id %))) updated-shapes)))))

(defn- position-in-batch
  "The position of the shape `id` of `container` among the children of its
  parent, as the changes in `changes` so far leave them."
  [changes container id]
  (let [objects    (:objects container)
        parent-id  (:parent-id (get objects id))
        page?      (cfh/page? container)
        ;; a change on the objects of `container`
        in-container? (fn [change]
                        (= (:id container) (if page? (:page-id change) (:component-id change))))
        insert     (fn [shapes index ids]
                     (if (some? index)
                       (d/insert-at-index shapes index ids)
                       (into (filterv (complement (set ids)) shapes) ids)))
        children   (reduce (fn [shapes change]
                             (if-not (in-container? change)
                               shapes
                               (case (:type change)
                                 :del-obj          (filterv #(not= % (:id change)) shapes)
                                 :add-obj          (cond-> shapes
                                                     (= parent-id (:parent-id change))
                                                     (insert (:index change) [(:id change)]))
                                 :mov-objects      (let [moved (:shapes change)]
                                                     (if (= parent-id (:parent-id change))
                                                       (insert shapes (:index change) moved)
                                                       (filterv (complement (set moved)) shapes)))
                                 :reorder-children (cond-> shapes
                                                     (= parent-id (:parent-id change))
                                                     (-> (:shapes change) (vec)))
                                 shapes)))
                           (vec (get-in objects [parent-id :shapes]))
                           (:redo-changes changes))]
    (d/index-of children id)))

(defn- remove-shape
  "Delete `shape` of `container` with its children. Each undo restores a
  shape at the position it had when the changes so far deleted it, so
  siblings that one batch deletes come back in their order."
  [changes shape container]
  (shape-log :info (:id shape) container
             :msg (str "REMOVE-SHAPE " (shape-label shape container)))
  (let [objects (get container :objects)
        parents (cfh/get-parent-ids objects (:id shape))
        ;; from the bottom up
        ids     (reverse (into [(:id shape)] (cfh/get-children-ids objects (:id shape))))
        ;; the builder's objects, when it applies its changes as it goes
        local   (when (pcb/has-objects? changes)
                  (pcb/get-objects changes))]
    (pcb/add-changes changes container
                     (conj (mapv del-obj-change ids)
                           {:type :reg-objects :shapes (vec parents)})
                     ;; the parents are recalculated after the shapes are restored
                     (cons {:type :reg-objects :shapes (vec parents)}
                           (map #(add-obj-change (get objects %)
                                                 (or (cfh/get-position-on-parent local %)
                                                     (if (= % (:id shape))
                                                       (position-in-batch changes container %)
                                                       (cfh/get-position-on-parent objects %))))
                                ids)))))

(defn- longest-increasing
  "The set of the elements of `xs` that form the longest run, not
  necessarily contiguous, whose `key-fn` values increase."
  [key-fn xs]
  (let [xs (vec xs)
        ;; tails[l]: position of the smallest last key of a run of length l+1
        [tails prev]
        (reduce (fn [[tails prev] i]
                  (let [k (key-fn (nth xs i))
                        l (loop [lo 0 hi (count tails)]
                            (if (< lo hi)
                              (let [mid (quot (+ lo hi) 2)]
                                (if (< (key-fn (nth xs (nth tails mid))) k)
                                  (recur (inc mid) hi)
                                  (recur lo mid)))
                              lo))]
                    [(assoc tails l i)
                     (assoc prev i (when (pos? l) (nth tails (dec l))))]))
                [[] {}]
                (range (count xs)))]
    (loop [i   (peek tails)
           run #{}]
      (if (some? i)
        (recur (get prev i) (conj run (nth xs i)))
        run))))

(defn- reorder-copy-children
  "Move the children of the copy shape `shape-inst`, as the changes so far
  left them, into the order of their main shapes among `children-main`,
  moving the fewest: the longest run already in order stays, and each other
  child goes right after the one before it in the main's order."
  [changes shape-inst children-main container]
  (let [main-index (into {} (map-indexed (fn [i child] [(:id child) i])) children-main)
        objects    (pcb/get-objects changes)
        current    (vec (get-in objects [(:id shape-inst) :shapes]))
        index-of   #(get main-index (get-in objects [% :shape-ref]) ##Inf)
        target     (vec (sort-by index-of current))]
    (if (= current target)
      changes
      (let [in-place (longest-increasing index-of current)]
        (first
         (reduce (fn [[changes order] [k id]]
                   (if (contains? in-place id)
                     [changes order]
                     (let [before  (when (pos? k) (nth target (dec k)))
                           after   (fn [order neighbour]
                                     (if (some? neighbour) (inc (d/index-of order neighbour)) 0))
                           from    (d/index-of order id)
                           order'  (d/insert-at-index order (after order before) [id])]
                       [(move-shape changes (get objects id)
                                    (after order' (when (pos? from) (nth order (dec from))))
                                    (after order before)
                                    container)
                        order'])))
                 [changes current]
                 (map-indexed vector target)))))))

(defn- move-shape
  [changes shape index-before index-after container]
  (shape-log :info (:id shape) container
             :msg (str "MOVE " (shape-label shape container) " " index-before " -> " index-after))
  (let [move-to (fn [index]
                  {:type :mov-objects
                   :parent-id (:parent-id shape)
                   :shapes [(:id shape)]
                   :index index
                   :ignore-touched true
                   :allow-altering-copies true})]
    (pcb/add-changes changes container [(move-to index-after)] [(move-to index-before)])))

(defn- set-touched
  "Set the touched groups of the copy shape `shape` to `touched`."
  [changes shape container touched]
  (if (nil? (:shape-ref shape))
    changes
    (do
      (shape-log :info (:id shape) container
                 :msg (str "SET-TOUCHED " (shape-label shape container))
                 :touched touched)
      (let [set-touched (fn [touched]
                          {:type :mod-obj
                           :id (:id shape)
                           :operations [{:type :set-touched :touched touched}]})]
        (pcb/add-changes changes container
                         [(set-touched touched)]
                         [(set-touched (:touched shape))])))))

(defn- change-remote-synced
  [changes shape container remote-synced?]
  (if (nil? (:shape-ref shape))
    changes
    (do
      (shape-log :info (:id shape) container
                 :msg (str "CHANGE-REMOTE-SYNCED? " (shape-label shape container))
                 :remote-synced remote-synced?)
      (let [set-remote-synced (fn [remote-synced]
                                {:type :mod-obj
                                 :id (:id shape)
                                 :operations [{:type :set-remote-synced
                                               :remote-synced remote-synced}]})]
        (pcb/add-changes changes container
                         [(set-remote-synced remote-synced?)]
                         [(set-remote-synced (:remote-synced shape))])))))

(defn oriented-by
  "`shape` with the flips the `:set` operations `roperations` leave on it."
  [shape roperations]
  (reduce (fn [shape {:keys [type attr val]}]
            (cond-> shape (and (= :set type) (#{:flip-x :flip-y} attr)) (assoc attr val)))
          shape roperations))

(defn- update-tokens
  "Token synchronization algorithm. Copy the applied tokens that have changed
   in the origin shape to the dest shape (applying or removing as necessary),
   with the values the origin shape was set to.

   Only the given token attributes are synced. A radius token names a corner
  as its shape shows it, so the tokens of both shapes take the orientation
  of `oriented`, the dest shape with the flips the sync leaves on it."
  [changes container dest-shape orig-shape token-attrs oriented]
  (let [orig-tokens  (ctsr/tokens-in-orientation (get orig-shape :applied-tokens {}) orig-shape oriented)
        dest-tokens  (get dest-shape :applied-tokens {})
        dest-tokens' (reduce (fn [dest-tokens' token-attr]
                               (let [orig-token (get orig-tokens token-attr)
                                     dest-token (get dest-tokens token-attr)]
                                 (if (= orig-token dest-token)
                                   dest-tokens'
                                   (if (nil? orig-token)
                                     (dissoc dest-tokens' token-attr)
                                     (assoc dest-tokens' token-attr orig-token)))))
                             (ctsr/tokens-in-orientation dest-tokens dest-shape oriented)
                             token-attrs)

        ;; The values travel with the tokens: the copy gets the origin's
        values       (when (or (cttv/assigned? orig-shape) (cttv/assigned? dest-shape))
                       (into {}
                             (keep (fn [token-attr]
                                     (when (contains? dest-tokens' token-attr)
                                       (let [value (get-in orig-shape [:token-values token-attr])]
                                         (when (not= value (get-in dest-shape [:token-values token-attr]))
                                           [token-attr value])))))
                             token-attrs))
        old-values   (into {}
                           (map (fn [attr] [attr (get-in dest-shape [:token-values attr])]))
                           (keys values))

        operations   (fn [tokens values]
                       (cond-> []
                         (not= dest-tokens dest-tokens')
                         (conj {:type :set
                                :attr :applied-tokens
                                :val tokens
                                :ignore-touched true})
                         (seq values)
                         (conj {:type :set-token-values
                                :values values})))
        redo-ops     (operations dest-tokens' values)]
    (if (empty? redo-ops)
      changes
      (pcb/add-changes changes container
                       [{:type :mod-obj :id (:id dest-shape) :operations redo-ops}]
                       [{:type :mod-obj :id (:id dest-shape) :operations (operations (:applied-tokens dest-shape) old-values)}]))))

;; The token attributes of each attribute whose tokens sync; the
;; `layout-grid-cells` are not synced automatically.
(def ^:private token-attrs-by-sync-attr
  (into {}
        (comp (remove #(= :layout-grid-cells %))
              (map (juxt identity cto/shape-attr->token-attrs)))
        (keys ctk/sync-attrs)))

(defn generate-update-tokens
  "Copy into `dest-shape` the tokens `origin-shape` applies to the attributes
  it syncs: with `omit-touched?`, only those whose group is not in `touched`;
  with `valid-attrs`, only those attributes (all when nil). Nothing to copy
  or remove when neither shape applies tokens. `oriented` is the dest shape
  with the flips the sync leaves on it."
  [changes container dest-shape origin-shape touched omit-touched? valid-attrs oriented]
  (if (and (empty? (:applied-tokens origin-shape))
           (empty? (:applied-tokens dest-shape)))
    changes
    (let [;; the styles of a text live in its content, so its tokens follow
          ;; the text override groups
          text?   (cfh/text-shape? dest-shape)
          touched (cond-> touched
                    text? (-> set (into (txt/text-overrides touched))))

          applied-tokens
          (reduce-kv (fn [applied-tokens attr token-attrs]
                       (let [sync-group (or (when text? (txt/style-unit-of attr))
                                            (ctk/resolve-sync-group (:type origin-shape) attr)
                                            (ctk/resolve-sync-group (:type dest-shape) attr))]
                         (if (and (or (not omit-touched?) (not (touched sync-group)))
                                  (or (empty? valid-attrs) (contains? valid-attrs attr)))
                           (into applied-tokens token-attrs)
                           applied-tokens)))
                     #{}
                     token-attrs-by-sync-attr)]
      (cond-> changes
        (seq applied-tokens)
        (update-tokens container dest-shape origin-shape applied-tokens oriented)))))

(def ^:private derived-geometry-attrs
  "The geometry a group or bool takes from its children."
  [:x :y :width :height :selrect :points :transform :transform-inverse
   :rotation :flip-x :flip-y])

(defn add-update-attr-changes
  "Add to `changes` the operations of `attr-operations` on `dest-shape`, and
  the update of its parents. The undo of a group or bool whose geometry
  changes restores all of it: its children are undone before it, and fitting
  it to them meanwhile, while it keeps the transform the change gave it,
  rewrites geometry the change did not touch."
  [changes dest-shape container roperations uoperations]
  (let [;; a masked group takes all its geometry from its mask, so it fits
        ;; its mask again after taking its main's
        update-parents {:type :reg-objects
                        :shapes (cond->> (vec (cfh/get-parent-ids (:objects container) (:id dest-shape)))
                                  (:masked-group dest-shape) (into [(:id dest-shape)]))}
        undone         (into #{} (map :attr) uoperations)
        uoperations    (cond-> (vec uoperations)
                         (and (#{:group :bool} (:type dest-shape))
                              (some (set derived-geometry-attrs) undone))
                         (into (comp (remove undone)
                                     (map (fn [attr]
                                            {:type :set :attr attr :val (get dest-shape attr)
                                             :ignore-touched true})))
                               derived-geometry-attrs))]
    (pcb/add-changes changes container
                     [{:type :mod-obj :id (:id dest-shape) :operations roperations}
                      update-parents]
                     ;; undone as the shape first, then its parents
                     [update-parents
                      {:type :mod-obj :id (:id dest-shape) :operations uoperations}])))


(defn- add-update-attr-operations
  [attr dest-shape roperations uoperations attr-val]
  (let [roperation {:type :set
                    :attr attr
                    :val attr-val
                    :ignore-touched true}
        uoperation {:type :set
                    :attr attr
                    :val (get dest-shape attr)
                    :ignore-touched true}]
    [(conj roperations roperation)
     (conj uoperations uoperation)]))

(defn- reset-stale-position-data
  "`roperations` and `uoperations`, plus a reset of the text's
  :position-data when they change its geometry but not its
  position-data. That happens when the copy overrides its content, which
  holds the position-data. The reset makes the renderer measure it again
  at the new place."
  [roperations uoperations dest-shape]
  (if (and (cfh/text-shape? dest-shape)
           (some? (:position-data dest-shape))
           (some #(= :geometry-group (ctk/resolve-sync-group :text (:attr %))) roperations)
           (not-any? #(= :position-data (:attr %)) roperations))
    (add-update-attr-operations :position-data dest-shape roperations uoperations nil)
    [roperations uoperations]))

(defn- check-detached-main
  [changes dest-shape origin-shape]
  ;; Only for direct updates (from main to copy). Check if the main shape
  ;; has been detached. If so, the copy shape must be unheaded (i.e. converted
  ;; into a normal copy and not a nested instance).
  (if (and (= (:shape-ref dest-shape) (:id origin-shape))
           (ctk/subcopy-head? dest-shape)
           (not (ctk/instance-head? origin-shape)))
    (pcb/update-shapes changes [(:id dest-shape)]
                       #(-> % ctk/remove-swap-group ctk/unhead-shape)
                       {:ignore-touched true})
    changes))

(defn- check-swapped-main
  [changes dest-shape origin-shape]
  ;; Only for direct updates (from main to copy). Check if the main shape
  ;; has been swapped. If so, the new component-id and component-file must
  ;; be put into the copy.
  (if (and (= (:shape-ref dest-shape) (:id origin-shape))
           (ctk/instance-head? dest-shape)
           (ctk/instance-head? origin-shape)
           (or (not= (:component-id dest-shape) (:component-id origin-shape))
               (not= (:component-file dest-shape) (:component-file origin-shape))))
    (pcb/update-shapes changes [(:id dest-shape)]
                       #(assoc %
                               :component-id (:component-id origin-shape)
                               :component-file (:component-file origin-shape))
                       {:ignore-touched true})
    changes))

(defn attr-operations
  "The redo and undo `:set` operations, as `[roperations uoperations]`, that
   copy attributes into `dest-shape`. For each of `attrs`, by default
   `updatable-attrs`, `attr-ops` gives the `[attr value]` pairs to set, in
   order: none to leave it alone, and possibly some derived attributes
   before it."
  ([dest-shape attr-ops] (attr-operations dest-shape attr-ops ctk/updatable-attrs))
  ([dest-shape attr-ops attrs]
   (reduce (fn [operations attr]
             (reduce (fn [[roperations uoperations] [attr value]]
                       (add-update-attr-operations attr dest-shape roperations uoperations value))
                     operations
                     (attr-ops attr)))
           [[] '()]
           attrs)))

(defn- synced-text-name
  "The name an untouched copy text takes from `origin-shape`, its main: the
  main's own name, or, when that one follows the main's letters, the name
  that follows the letters the copy shows after the sync."
  [dest-shape origin-shape touched omit-touched?]
  (let [origin-name (:name origin-shape)]
    (if (and omit-touched?
             (touched :content-group)
             (txt/automatic-name? origin-name (:content origin-shape)))
      (let [content (txt/merge-overrides (:content dest-shape)
                                         (:content origin-shape)
                                         (txt/text-overrides touched))]
        (if (txt/automatic-name? origin-name content)
          origin-name
          (or (txt/automatic-name content) origin-name)))
      origin-name)))

(defn- same-sync-value?
  "Compare numeric values exactly, including integer/float representations
   inside geometry. Every nonzero difference still requires a sync."
  [attr value other]
  (or (= value other)
      (let [same-number? (fn [a b] (and (number? a) (number? b) (== a b)))]
        (case attr
          :selrect (and (map? value) (map? other)
                        (= (set (keys value)) (set (keys other)))
                        (every? #(same-number? (get value %) (get other %)) (keys value)))
          :points (and (sequential? value) (sequential? other)
                       (= (count value) (count other))
                       (every? (fn [[a b]]
                                 (and (same-number? (:x a) (:x b))
                                      (same-number? (:y a) (:y b))))
                               (map vector value other)))
          (same-number? value other)))))

(defn- sync-attr-operations
  "The `[attr value]` pairs that sync `attr` from `origin-shape`, a main
   shape placed like `dest-shape`, into `dest-shape`, its copy. With
   `omit-touched?`, an attribute whose group is in `touched` (the copy's
   overrides) is left as it is; a text's content then takes the main's
   letters and styles the copy did not override. `synced-type` is the type
   the copy ends with: a :bool-type follows it, not the main's."
  [dest-shape origin-shape touched omit-touched? synced-type attr]
  (let [sync-group
        (or (ctk/resolve-sync-group (:type origin-shape) attr)
            (ctk/resolve-sync-group (:type dest-shape) attr))

        ;; position-data is a special case because can be affected by
        ;; :geometry-group and :content-group so, if the
        ;; position-data changes but the geometry is touched
        ;; we need to reset the position-data so it's
        ;; calculated again
        reset-pos-data?
        (and (cfh/text-shape? origin-shape)
             (= attr :position-data)
             (not (ctk/attr-equal? :position-data origin-shape dest-shape))
             (touched :geometry-group))

        ;; On texts, when we want to omit the touched attrs, both text (the actual letters)
        ;; and attrs (bold, font, etc) are in the same attr :content.
        ;; If only one of them is touched, we want to address this case and
        ;; only update the untouched one
        text-content-change?
        (and omit-touched?
             (cfh/text-shape? origin-shape)
             (= :content attr)
             (touched sync-group))

        ;; the name of a text may follow its letters
        text-name?
        (and (cfh/text-shape? origin-shape)
             (cfh/text-shape? dest-shape)
             (= :name attr))

        skip?
        (or (and (not text-name?)
                 (or (ctk/attr-equal? attr origin-shape dest-shape)
                     (same-sync-value? attr (get origin-shape attr) (get dest-shape attr))))
            (and (touched sync-group)
                 omit-touched?
                 ;; When it is a text-partial-change, we should generate operations
                 ;; even when omit-touched? is true, but updating only the text or
                 ;; the attributes, omiting the other part
                 (not text-content-change?)))

        attr-val
        (when-not skip?
          (cond
            ;; If position data changes and the geometry group is touched
            ;; we need to put to nil so we can regenerate it
            reset-pos-data?
            nil

            text-content-change?
            (txt/merge-overrides (:content dest-shape)
                                 (:content origin-shape)
                                 (txt/text-overrides touched))

            text-name?
            (synced-text-name dest-shape origin-shape touched omit-touched?)

            :else
            (get origin-shape attr)))

        ;; A bool always keeps a :bool-type, any other type has none.
        ;; Neither does :content come from a main of another type: a group
        ;; keeps the stale path of the bool it was, at the main's position.
        [skip? attr-val]
        (cond
          (and (= attr :content)
               (not= synced-type (:type origin-shape)))
          [true nil]

          (not= attr :bool-type)
          [skip? attr-val]

          (not= synced-type :bool)
          [false nil]

          (nil? attr-val)
          [true nil]

          :else
          [skip? attr-val])]

    (cond
      ;; If the final attr-value is the actual value, skip
      (or skip? (same-sync-value? attr attr-val (get dest-shape attr)))
      []

      ;; On a text-partial-change, we want to force a position-data reset
      ;; so it's calculated again
      text-content-change?
      [[:position-data nil] [attr attr-val]]

      :else
      [[attr attr-val]])))

(defn- update-attrs
  "The main function that implements the attribute sync algorithm. Copy
  attributes that have changed in the origin shape to the dest shape.

  If omit-touched? is true, attributes whose group has been touched
  in the destination shape will not be copied."
  [changes dest-shape origin-shape dest-root origin-root container omit-touched?]

  (shape-log :info (:id dest-shape) container
             :msg (str "SYNC "
                       (:name origin-shape)
                       " "
                       (pretty-uuid (:id origin-shape))
                       " -> "
                       (shape-label dest-shape container)))

  (let [;; To synchronize geometry attributes we need to make a prior
        ;; operation, because coordinates are absolute, but we need to
        ;; sync only the position relative to the origin of the component.
        ;; We solve this by moving the origin shape so it is aligned with
        ;; the dest root before syncing.
        ;; In case of subinstances, the comparison is always done with the
        ;; near component, because this is that we are syncing with.
        origin-shape  (ctk/reposition-shape origin-shape origin-root dest-root)
        touched       (get dest-shape :touched #{})
        ;; a shape that authors its geometry but takes its flips from the
        ;; main gets its own placement mirrored, as its main shape is placed
        mirrored?     (and omit-touched?
                           (touched :geometry-group)
                           (not (touched :flip-group))
                           (some true? (mirror-difference (flip-difference dest-shape origin-shape))))
        mirrored-attrs (when mirrored?
                         (cond-> placement-geometry-attrs (= :path (:type dest-shape)) (conj :content)))
        attr-touched  (fn [attr]
                        (if (contains? mirrored-attrs attr) (disj touched :geometry-group) touched))
        ;; Direct sync of a swapped head reads its content main. Its
        ;; placement comes from the replaced child in the enclosing main.
        content-only? (and omit-touched?
                           (ctk/swapped? dest-shape)
                           (= (:id dest-shape) (:id dest-root)))
        valid-attrs   (when content-only?
                        (set/difference (set (keys ctk/sync-attrs)) placement-attrs))

        ;; :type and :bool-type sync with different groups. The copy keeps
        ;; its own :type when that group is touched, so :bool-type must
        ;; follow the type the copy ends with, not the main: a bool always
        ;; keeps one, any other type has none. Neither does :content come
        ;; from a main of another type: a group keeps the stale path of the
        ;; bool it was, at the main's position.
        type-group  (ctk/resolve-sync-group (:type origin-shape) :type)
        synced-type  (if (and omit-touched? (touched type-group))
                       (:type dest-shape)
                       (:type origin-shape))

        ;; :grow-type syncs in this same pass, so the grow type the copy
        ;; ends with decides which size axes are its own.
        grow-group   (ctk/resolve-sync-group (:type origin-shape) :grow-type)
        synced-grow  (if (touched grow-group)
                       (:grow-type dest-shape)
                       (:grow-type origin-shape))

        origin-shape (cond-> origin-shape
                       omit-touched?
                       (with-own-text-size (assoc dest-shape :grow-type synced-grow)))

        ;; A main of another type than the one the copy keeps has no placement
        ;; the copy can take (a path has no :x nor :width): it mirrors its own.
        origin-shape (if (and mirrored? (not= synced-type (:type origin-shape)))
                       (let [[x? y?] (mirror-difference (flip-difference dest-shape origin-shape))]
                         (merge origin-shape
                                (select-keys (mirrored-on-own-axes dest-shape x? y?) placement-geometry-attrs)))
                       origin-shape)

        [roperations uoperations]
        (attr-operations dest-shape
                         #(when-not (and content-only? (contains? placement-attrs %))
                            (sync-attr-operations dest-shape origin-shape (attr-touched %) omit-touched? synced-type %)))

        [roperations uoperations]
        (reset-stale-position-data roperations uoperations dest-shape)

        oriented      (oriented-by dest-shape roperations)]

    (cond-> changes
      (seq roperations)
      (add-update-attr-changes dest-shape container roperations uoperations)
      :always
      (check-detached-main dest-shape origin-shape)
      :always
      (check-swapped-main dest-shape origin-shape)
      :always
      (generate-update-tokens container dest-shape origin-shape touched omit-touched? valid-attrs oriented))))

(defn- propagate-attrs
  "Helper that puts the origin attributes (attrs) into dest but only if
  not touched the group or if omit-touched? flag is true"
  [dest origin attrs omit-touched?]
  (let [touched (get dest :touched #{})]
    (->> attrs
         (reduce
          (fn [dest attr]
            (let [sync-group
                  (or (ctk/resolve-sync-group (:type origin) attr)
                      (ctk/resolve-sync-group (:type dest) attr))]
              (cond-> dest
                (or (not (touched sync-group))
                    (not omit-touched?))
                (assoc attr (get origin attr)))))
          dest))))

(defn generate-take-placement
  "Give the swapped copy head `shape-inst` the placement of `placed`, the
  shape whose position it takes, expressed in the same coordinates: the
  attributes that place it in its parent (position, rotation, flips,
  constraints and layout item attributes) that the user did not change. Its
  content comes from its own component. With `layout-placed?`, the position
  is left to the layout.
  `objects` holds the subtree of `shape-inst`, which moves with it."
  [changes shape-inst placed objects layout-placed?]
  (let [touched    (get shape-inst :touched #{})
        untouched? (fn [attr]
                     (not (touched (ctk/resolve-sync-group (:type shape-inst) attr))))
        ;; a head that authors its flips takes its place as it shows
        ;; unmirrored, and keeps its mirror in place
        [x? y?]    (when (touched :flip-group) (flip-difference shape-inst placed))
        unmirrored (cond-> shape-inst (or x? y?) (mirrored-on-own-axes x? y?))

        placement  (reduce (fn [attrs attr]
                             (let [value (get placed attr)]
                               (if (and (untouched? attr)
                                        (not= value (get shape-inst attr)))
                                 (assoc attrs attr value)
                                 attrs)))
                           {}
                           placement-attrs)

        orient     (when (untouched? :rotation)
                     (ctk/orient-like unmirrored placed (gsh/shape->center shape-inst)))
        oriented   (cond-> unmirrored (some? orient) (orient))
        ;; turned alike, both take their place at their first corner
        turned?    (and (some? (:transform placed))
                        (not (gmt/unit? (ctk/axes-matrix placed)))
                        (gmt/close? (ctk/axes-matrix placed) (ctk/axes-matrix oriented)))
        position   (fn [shape]
                     (or (when turned? (first (:points shape)))
                         (gpt/point (dm/get-in shape [:selrect :x])
                                    (dm/get-in shape [:selrect :y]))))
        delta      (gpt/subtract (position placed) (position oriented))
        move?      (and (untouched? :x)
                        (not layout-placed?)
                        (not (gpt/almost-zero? delta)))]
    (cond-> changes
      (seq placement)
      (pcb/update-shapes [(:id shape-inst)]
                         (fn [shape]
                           (reduce-kv (fn [shape attr value]
                                        (if (nil? value)
                                          (dissoc shape attr)
                                          (assoc shape attr value)))
                                      shape
                                      placement))
                         {:ignore-touched true})

      (or move? (some? orient))
      (pcb/update-shapes (cfh/get-children-ids-with-self objects (:id shape-inst))
                         #(cond-> %
                            (some? orient) (orient)
                            move?          (gsh/move delta))
                         {:ignore-touched true}))))

(defn generate-sync-advanced-placement
  "Settle the placement of swapped heads whose position reference advanced.
   Read only the position frame; content may still use an older library."
  [changes container libraries ids]
  (reduce
   (fn [changes id]
     (let [objects      (pcb/get-objects changes)
           container    (assoc container :objects objects)
           shape        (get objects id)
           parent       (get objects (:parent-id shape))
           main         (ctf/find-ref-shape nil container libraries shape
                                            :include-deleted? true :with-context? true)
           main-objects (:objects (:container (meta main)))
           main-parent  (get main-objects (:parent-id main))]
       (if (and parent main-parent)
         (let [placed (get (placed-like main-objects main-parent parent (authored-constraints objects [id])) (:id main))]
           (generate-take-placement changes shape placed objects
                                    (and (ctsl/any-layout-immediate-child? objects shape)
                                         (not (ctsl/position-absolute? shape)))))
         changes)))
   changes ids))

(defn- turned-like-parent?
  "Whether `shape` has the size of `main` and the orientation `main` takes
   when turned from `main-parent` to `parent`, wherever each one is. A
   main at the root of its page has an unturned parent. The dimensions in
   `sized`, which a layout gives the shape, are left out."
  ([shape main main-parent parent] (turned-like-parent? shape main main-parent parent #{}))
  ([shape main main-parent parent sized]
   (let [main-parent (when-not (cfh/root? main-parent) main-parent)
         flip?       (fn [key] (odd? (count (filter key [main main-parent parent]))))]
     ;; sizes are pixels: a hundredth of one is float noise
     (and (or (contains? sized :width) (mth/close? (-> shape :selrect :width) (-> main :selrect :width) 0.01))
          (or (contains? sized :height) (mth/close? (-> shape :selrect :height) (-> main :selrect :height) 0.01))
          (gmt/close? (ctk/axes-matrix shape)
                      (gmt/multiply (ctk/axes-matrix parent)
                                    (gmt/inverse (ctk/axes-matrix main-parent))
                                    (ctk/axes-matrix main)))
          (= (boolean (:flip-x shape)) (flip? :flip-x))
          (= (boolean (:flip-y shape)) (flip? :flip-y))))))

(defn layout-sized
  "The dimensions a layout gives `shape`: those it fills in its layout
   parent or hugs as a layout itself, and both once it is turned in a
   layout parent, which resizes it along its own axes."
  [objects shape]
  (let [child? (and (ctsl/any-layout-immediate-child? objects shape)
                    (not (ctsl/position-absolute? shape)))
        owned? #(and (or child? (ctsl/any-layout? shape)) (#{:fill :auto} %))
        sized  (cond-> #{}
                 (owned? (:layout-item-h-sizing shape)) (conj :width)
                 (owned? (:layout-item-v-sizing shape)) (conj :height))]
    (if (and child? (seq sized) (not (mth/close? (mod (or (:rotation shape) 0) 360) 0)))
      #{:width :height}
      sized)))

(defn generate-keep-advanced-placement
  "Make authored the geometry of the copy shapes `ids`, whose references
   advanced, when their next sync would place them elsewhere: their copy
   parent keeps overrides that the new main lacks. Under a plain parent a
   copy is placed freely, and only its orientation and size follow its
   main, turned like that parent, as does one a layout places. A shape that
   authors its geometry but not its flips would still take those of its new
   main, so it keeps the flips it shows. Parents come before their children,
   so each child is checked in its parent's settled frame."
  [changes container libraries ids]
  (reduce
   (fn [changes id]
     (let [objects      (pcb/get-objects changes)
           container    (assoc container :objects objects)
           shape        (get objects id)
           parent       (get objects (:parent-id shape))
           main         (ctf/find-ref-shape nil container libraries shape
                                            :include-deleted? true :with-context? true)
           main-objects (:objects (:container (meta main)))
           main-parent  (get main-objects (:parent-id main))
           ;; a group or bool takes its bounds from its children, so they are
           ;; placed in the board around it
           board?       (and (#{:group :bool} (:type parent)) (#{:group :bool} (:type main-parent))
                             (not (ctsl/any-layout? (get objects (:frame-id shape)))))
           parent       (if board? (get objects (:frame-id shape)) parent)
           main-parent  (if board? (get main-objects (:frame-id main)) main-parent)
           ;; a layout places the shape, so only its size and orientation can be its own
           layout-placed? (and (ctsl/any-layout-immediate-child? objects shape)
                               (not (ctsl/position-absolute? shape)))
           ;; the geometry it authors stays, and only its flips can change
           kept-groups (fn [flips like?]
                         (if (ctk/touched-group? shape :geometry-group)
                           (when (some true? flips) #{:flip-group})
                           (kept-orientation-groups shape flips like?)))
           groups (when (and (some? main)
                             ;; the bounds of a group or bool follow its children's places
                             (not (#{:group :bool} (:type shape))))
                    (if (and (some? (:shape-ref parent)) (not layout-placed?))
                      (when (some? main-parent)
                        (let [expected (get (placed-like main-objects main-parent parent
                                                         (authored-constraints objects [id]))
                                            (:id main))]
                          ;; a place a hundredth of a pixel away is float noise
                          (kept-groups (flip-difference shape expected)
                                       #(close-geometry? % expected 0.01))))
                      (let [main-parent' (when-not (cfh/root? main-parent) main-parent)
                            flip?        (fn [key] (odd? (count (filter key [main main-parent' parent]))))
                            sized        (if layout-placed? (layout-sized objects shape) #{})]
                        (kept-groups [(not= (boolean (:flip-x shape)) (flip? :flip-x))
                                      (not= (boolean (:flip-y shape)) (flip? :flip-y))]
                                     #(turned-like-parent? % main main-parent parent sized)))))
           groups (set/difference (set groups) (set (:touched shape)))]
       (if (seq groups)
         (pcb/update-shapes changes [id]
                            #(update % :touched (fn [touched] (reduce ctk/set-touched-group touched groups)))
                            {:ignore-touched true})
         changes)))
   changes ids))

(defn generate-take-main-constraints
  "Give the copy shapes `ids` the constraints of their mains, unless they
   override them: under a new parent, those that the old one gave them by
   default would show as a change that nobody made."
  [changes container libraries ids]
  (reduce
   (fn [changes id]
     (let [objects (pcb/get-objects changes)
           shape   (get objects id)
           main    (when-not (ctk/touched-group? shape :constraints-group)
                     (ctf/find-ref-shape nil (assoc container :objects objects) libraries shape
                                         :include-deleted? true))
           attrs   (when (some? main)
                     (into []
                           (remove #(ctk/attr-equal? % main shape))
                           [:constraints-h :constraints-v :fixed-scroll]))]
       (cond-> changes
         (seq attrs)
         (pcb/update-shapes [id]
                            #(reduce (fn [shape attr] (d/patch-object shape {attr (get main attr)})) % attrs)
                            {:ignore-touched true}))))
   changes ids))

(defn- update-swapped-placement
  "Synchronizes a swapped copy head with the main shape it replaces, in the
  attributes that place it in its parent. A head with untouched geometry
  that stops filling its parent in a direction is synced with its own
  component, as the layout no longer sizes it. One that fills where the
  layout skews that shape takes the lengths of its own component and the
  turn of that shape, which the layout then skews as it skewed the shape."
  [changes {:keys [root-inst root-main container file libraries]} shape-inst shape-main]
  (let [objects  (:objects container)
        placed   (ctk/reposition-shape shape-main root-main root-inst)
        sizings  [:layout-item-h-sizing :layout-item-v-sizing]
        ;; whether the layout may have sized the head
        filling? (and (not (ctk/touched-group? shape-inst :geometry-group))
                      (some #(= :fill (get shape-inst %)) sizings))
        layout-placed? (and (ctsl/any-layout-immediate-child? objects shape-inst)
                            (not (ctsl/position-absolute? shape-inst)))
        skew?    (and filling? layout-placed? (skewed? placed))
        changes  (if skew?
                   (let [changes (pcb/apply-changes-local changes)]
                     (-> (generate-sync-shape-direct changes file libraries
                                                     (assoc container :objects (pcb/get-objects changes))
                                                     (:id shape-inst) false)
                         (pcb/apply-changes-local)))
                   changes)
        objects  (if skew? (pcb/get-objects changes) objects)
        changes  (generate-take-placement changes
                                          (get objects (:id shape-inst))
                                          (cond-> placed skew? (ctk/unskewed))
                                          objects
                                          layout-placed?)]
    (if filling?
      (let [changes (pcb/apply-changes-local changes)
            objects (pcb/get-objects changes)
            placed  (get objects (:id shape-inst))]
        (if (some #(and (= :fill (get shape-inst %)) (not= :fill (get placed %))) sizings)
          (generate-sync-shape-direct changes file libraries (assoc container :objects objects)
                                      (:id shape-inst) false)
          changes))
      changes)))

(defn- update-layout-children
  "Copy into `dest`, a shape of `container`, the layout attributes of the
  flex or grid shape `src` it pairs with: its sizing, when `src` hugs or
  fixes it, and the layout child attributes of each of its children, from
  the child of `src` it pairs with (`src-child`); a child with none is left
  as it is. With `omit-touched?`, an attribute whose group is touched is
  left as it is. A grid `dest` assigns its cells again when that takes a
  child in or out of its flow. A child whose pair left `src` leaves `dest`
  too, so it takes its new values after that, and never a cell."
  [changes container dest src src-child omit-touched?]
  (let [objects    (:objects container)
        propagated #(if-let [src-child (src-child %)]
                      (propagate-attrs % src-child layout-child-attrs omit-touched?)
                      %)
        leaving?   (fn [id]
                     (when-let [src-child (some-> (get objects id) (src-child))]
                       (not= (:parent-id src-child) (:id src))))
        leaving    (filterv leaving? (:shapes dest))
        staying    (filterv (complement (set leaving)) (:shapes dest))
        ;; whether a child enters or leaves the flow of a grid
        reflow?    (and (ctsl/grid-layout? dest)
                        (some #(let [child (get objects %)]
                                 (and child
                                      (not= (ctsl/position-absolute? child)
                                            (ctsl/position-absolute? (propagated child)))))
                              staying))]
    (pcb/concat-changes
     changes
     (cond-> (-> (pcb/empty-changes)
                 (pcb/with-container container)
                 (pcb/with-objects objects)
                 (pcb/update-shapes
                  [(:id dest)]
                  (fn [dest]
                    (cond-> dest
                      (contains? #{:auto :fix} (:layout-item-h-sizing src))
                      (propagate-attrs src #{:layout-item-h-sizing} omit-touched?)

                      (contains? #{:auto :fix} (:layout-item-v-sizing src))
                      (propagate-attrs src #{:layout-item-v-sizing} omit-touched?)))
                  {:ignore-touched true})
                 (pcb/update-shapes staying propagated {:ignore-touched true}))
       reflow?
       (pcb/update-shapes [(:id dest)] ctsl/assign-cells {:with-objects? true :ignore-touched true})

       (seq leaving)
       (pcb/update-shapes leaving propagated {:ignore-touched true})

       (and reflow? (= :page (:type container)))
       (pcb/reorder-grid-children [(:id dest)])))))

(defn- add-inherited-grid-cells
  "Add default cells in newly inherited tracks without replacing authored cells."
  [shape before]
  (let [old-rows (count (:layout-grid-rows before))
        old-cols (count (:layout-grid-columns before))
        rows     (count (:layout-grid-rows shape))
        cols     (count (:layout-grid-columns shape))
        added    (concat (for [row (range (inc old-rows) (inc rows))
                               column (range 1 (inc cols))] [row column])
                         (for [row (range 1 (inc (min old-rows rows)))
                               column (range (inc old-cols) (inc cols))] [row column]))]
    (reduce (fn [shape [row column]]
              (if (ctsl/cell-by-row-column shape row column)
                shape
                (ctsl/create-cells shape [column row 1 1])))
            shape added)))

(defn- default-cell?
  "Whether `cell` has nothing of its own: automatic, single and aligned by
   default."
  [cell]
  (and (= :auto (:position cell))
       (= 1 (:row-span cell) (:column-span cell))
       (contains? #{nil :auto} (:align-self cell))
       (contains? #{nil :auto} (:justify-self cell))))

(defn- without-default-cells-beyond-tracks
  "`shape` without its default cells past its tracks: their children take a
   free slot again, or a track the grid grows for them, as when they first
   came; the cells with something of their own there are fitted instead."
  [shape]
  (let [rows (count (:layout-grid-rows shape))
        cols (count (:layout-grid-columns shape))]
    (update shape :layout-grid-cells
            (fn [cells]
              (into {}
                    (remove (fn [[_ cell]]
                              (and (default-cell? cell)
                                   (or (> (:row cell) rows) (> (:column cell) cols)))))
                    cells)))))

(defn- children-in-main-order
  "The children of the copy `shape` in the order of the main shapes they
   refer to in `shape-main`."
  [shape objects shape-main]
  (let [rank (into {} (map-indexed (fn [index id] [id index])) (:shapes shape-main))]
    (vec (sort-by #(get rank (:shape-ref (get objects %)) ##Inf) (:shapes shape)))))

(defn- assign-in-main-order
  "`shape` with its children without a cell assigned free cells in the order
   of the main shapes they refer to in `shape-main`, as sync adds them."
  [shape objects shape-main]
  (-> shape
      (assoc :shapes (children-in-main-order shape objects shape-main))
      (ctsl/assign-cells objects)
      (assoc :shapes (:shapes shape))))

(defn- fill-replaced-cells
  "`shape` with the copies that its main `shape-main` puts in place of other
   children in the cells those leave, before the cells after them become
   manual for the gap. `cells-before` are its cells with the children gone.
   Nothing changes unless the children gone leave the only empty cells and
   the new ones, all copies, fill them."
  [shape cells-before objects shape-main]
  (let [in-flow?   (into #{} (remove #(ctsl/position-absolute? objects %)) (:shapes shape))
        occupied?  (fn [cell] (boolean (some in-flow? (:shapes cell))))
        empty-ids  (into #{} (comp (remove occupied?) (map :id)) (vals (:layout-grid-cells shape)))
        vacated    (filterv #(and (contains? empty-ids (:id %)) (seq (:shapes %))) (vals cells-before))
        placed     (into #{} (mapcat :shapes) (vals (:layout-grid-cells shape)))
        added      (filterv #(and (in-flow? %) (not (contains? placed %)))
                            (children-in-main-order shape objects shape-main))]
    (if (and (seq vacated)
             (= (count vacated) (count empty-ids))
             (<= (count vacated) (count added))
             (every? #(ctk/instance-head? (get objects %)) added))
      (reduce (fn [shape [cell-id child-id]]
                (update-in shape [:layout-grid-cells cell-id] assoc :shapes [child-id] :position :auto))
              shape
              (map vector
                   (filter empty-ids (map :id (ctsl/cells-seq shape :sort? true)))
                   added))
      shape)))

(defn- grow-for-children
  "`shape` with the default tracks its grid adds along its flow until each
   child it lays out has a slot, as `ctsl/assign-cells` grows it. Only the
   track lists grow: the cells the grid already holds keep their places."
  [shape objects]
  (let [children (count (remove #(ctsl/position-absolute? objects %) (:shapes shape)))
        row-dir? (= :row (ctsl/grid-direction shape))]
    (loop [shape shape]
      (let [rows (count (:layout-grid-rows shape))
            cols (count (:layout-grid-columns shape))]
        (if (or (zero? rows) (zero? cols) (>= (* rows cols) children))
          shape
          (recur (if row-dir?
                   (update shape :layout-grid-columns (fnil conj []) ctsl/default-track-value)
                   (update shape :layout-grid-rows (fnil conj []) ctsl/default-track-value))))))))

(defn- assign-inherited-grid-cells
  [shape before objects shape-main]
  (if-not (or (< (count (:layout-grid-rows shape)) (count (:layout-grid-rows before)))
              (< (count (:layout-grid-columns shape)) (count (:layout-grid-columns before))))
    (assign-in-main-order shape objects shape-main)
    (let [active? (some #(not (ctsl/position-absolute? objects %)) (:shapes shape))
          ;; Like assign-cells, a grid with participating children needs at
          ;; least one track per axis, including an initially empty grid.
          target  (cond-> shape
                    (and active? (empty? (:layout-grid-rows shape)))
                    (assoc :layout-grid-rows [ctsl/default-track-value])

                    (and active? (empty? (:layout-grid-columns shape)))
                    (assoc :layout-grid-columns [ctsl/default-track-value]))]
      (-> target
          ;; the tracks the children need come first, so a grid that grows
          ;; back the tracks it lost keeps its own cells where they were
          (grow-for-children objects)
          (without-default-cells-beyond-tracks)
          (ctsl/check-deassigned-cells objects)
          (ctsl/fit-cells-to-tracks)
          ;; a child without a free slot grows a default track to hold it
          (assign-in-main-order objects shape-main)))))

(defn- keep-cell-ids
  "`shape` with the cells its tracks add, those its main `shape-main` lacks,
   under the ids of the cells of `shape-copy` in the same place, so each sync
   gives them the same ids."
  [shape shape-copy shape-main]
  (let [place      (juxt :row :column :row-span :column-span)
        main-ids   (set (keys (:layout-grid-cells shape-main)))
        previous   (into {}
                         (comp (map val)
                               (remove #(contains? main-ids (:id %)))
                               (map (juxt place :id)))
                         (:layout-grid-cells shape-copy))]
    (update shape :layout-grid-cells
            (fn [cells]
              (into {}
                    (map (fn [[id cell]]
                           (let [id (if (contains? main-ids id) id (get previous (place cell) id))]
                             [id (assoc cell :id id)])))
                    cells)))))

(defn copy-grid-cells
  "The grid copy `shape-copy` with the cells of its main `shape-main`, its
   own children in place of the main's, laid out in its own direction: the
   cells of a copy without cell overrides."
  [shape-copy shape-main objects]
  (let [ids-map
        (into {}
              (comp
               (map #(get objects %))
               (keep
                (fn [copy-shape]
                  ;; Paired children refer to this near main, which can
                  ;; belong to another component when resetting nested copies.
                  (when-let [ref (:shape-ref copy-shape)]
                    [ref (:id copy-shape)]))))
              (:shapes shape-copy))]
    (-> shape-copy
        (assoc :layout-grid-cells (-> shape-main (ctsl/remap-grid-cells ids-map) :layout-grid-cells))
        ;; a copy with its own track lists keeps its main's cells within them
        (cond-> (or (not= (count (:layout-grid-rows shape-copy)) (count (:layout-grid-rows shape-main)))
                    (not= (count (:layout-grid-columns shape-copy)) (count (:layout-grid-columns shape-main))))
          (-> (ctsl/fit-cells-to-tracks)
              (keep-cell-ids shape-copy shape-main)))
        (ctsl/assign-cells objects))))

(defn- take-main-grid-cells
  "The grid copy `shape-copy` with the cells of its main `shape-main`, and
  the main's track lists, but for those it overrides when `omit-touched?`."
  [shape-copy shape-main objects omit-touched?]
  (-> shape-copy
      ;; the tracks it does not override are its main's, which the
      ;; children sync adds before removing others may have grown
      (cond-> (or (not omit-touched?) (not (ctk/touched-group? shape-copy :layout-grid-rows)))
        (assoc :layout-grid-rows (:layout-grid-rows shape-main)))
      (cond-> (or (not omit-touched?) (not (ctk/touched-group? shape-copy :layout-grid-columns)))
        (assoc :layout-grid-columns (:layout-grid-columns shape-main)))
      (copy-grid-cells shape-main objects)))

(defn flow-grid-cells
  "The update that gives a grid of `container` its cells once a child enters
   or leaves its flow. A copy without cell overrides takes its main's cells
   again, as sync gives them; any other grid keeps its own, and assigns or
   frees that of the child."
  [file container libraries]
  (fn [shape objects]
    (let [main (when (and (:shape-ref shape)
                          (not (ctk/touched-group? shape :layout-grid-cells)))
                 (ctf/find-content-ref-shape file container libraries shape :include-deleted? true))]
      (if (= :grid (:layout main))
        (take-main-grid-cells shape main objects true)
        (ctsl/assign-cells shape objects)))))

(defn grid-direction-cells
  "The update that gives a grid shape of `page` the cells it has once its
   direction changes to `dir`: its single-span auto cells reflow in the new
   order. In a copy without cell overrides, a reflow that moves items makes
   the cells an override, and one that moves none leaves the cells its
   main gives it, laid out as sync lays them out in the new direction, so a
   copy that changes its direction back has its main's cells again. The main
   of a swapped head is the root of its own component, which its content
   follows."
  [file page libraries dir]
  (let [container (ctn/make-container page :page)
        objects   (:objects page)]
    (fn [shape]
      (let [from-dir (ctsl/grid-direction shape)]
        (if (or (not= :grid (:layout shape)) (= from-dir dir))
          shape
          (let [reflowed (ctsl/reflow-grid-auto-items-for-direction shape from-dir dir)
                main     (when (and (:shape-ref shape)
                                    (not (ctk/touched-group? shape :layout-grid-cells)))
                           (ctf/find-content-ref-shape file container libraries shape :include-deleted? true))]
            (cond
              (not= :grid (:layout main))
              reflowed

              (not= (:layout-grid-cells reflowed) (:layout-grid-cells shape))
              (update reflowed :touched ctk/set-touched-group :layout-grid-cells)

              :else
              (copy-grid-cells (assoc shape :layout-grid-dir dir) main objects))))))))

(defn- update-grid-copy-attrs
  "Synchronizes the `layout-grid-cells` property from the main shape to the copies"
  [changes shape-before shape-main omit-touched?]
  (-> changes
      (pcb/apply-changes-local)
      (pcb/update-shapes
       [(:id shape-before)]
       (fn [shape-copy objects]
         (let [remove-orphan-cells
               (fn [cells {:keys [shapes]}]
                 (let [child? (set shapes)]
                   (-> cells
                       (update-vals
                        (fn [cell]
                          (update cell :shapes #(filterv child? %)))))))
               copy-cells  (-> shape-copy :layout-grid-cells (remove-orphan-cells shape-copy))
               keep-cells? (and omit-touched? (contains? (:touched shape-copy) :layout-grid-cells))]
           (if keep-cells?
             (-> shape-copy
                 (assoc :layout-grid-cells copy-cells)
                 (fill-replaced-cells (:layout-grid-cells shape-copy) objects shape-main)
                 (add-inherited-grid-cells shape-before)
                 (assign-inherited-grid-cells shape-before objects shape-main))
             ;; Take cells from main and remap the shapes to assign it to the copy
             (take-main-grid-cells shape-copy shape-main objects omit-touched?))))
       {:ignore-touched true :with-objects? true})))

(defn- update-grid-main-attrs
  "Synchronizes the `layout-grid-cells` property from the copy to the main
  shape, once the update main has paired `children-copy`, the copy's
  children, with the main's: each with the main shape `added` for it, or
  else with the one it refers to."
  [changes shape-main shape-copy children-copy added main-container]
  (let [ids-map
        (into {}
              (keep (fn [child]
                      (when-let [main-id (get added (:id child) (:shape-ref child))]
                        [(:id child) main-id])))
              children-copy)

        new-changes
        (-> (pcb/empty-changes)
            (pcb/with-page main-container)
            (pcb/with-objects (:objects main-container))
            (pcb/update-shapes
             [(:id shape-main)]
             (fn [shape-main]
               ;; Take cells from copy and remap the shapes to assign it to the copy
               (let [new-cells (-> (ctsl/remap-grid-cells shape-copy ids-map) :layout-grid-cells)]
                 (assoc shape-main :layout-grid-cells new-cells)))
             {:ignore-touched true}))]
    (pcb/concat-changes changes new-changes)))

(defn generate-sync-file-changes
  "Add to `changes` the sync of the file `file-id` with the assets of
  `asset-type` of the library `library-id` (all types when nil): its
  components, then its colors, then its typographies. Each pass reads the
  file as the passes before it leave it. Mark `::component-sync` on
  the changes when the component pass adds redo."
  ([changes undo-group asset-type file-id asset-id library-id libraries current-file-id]
   (generate-sync-file-changes changes undo-group asset-type file-id asset-id library-id libraries current-file-id false))
  ([changes undo-group asset-type file-id asset-id library-id libraries current-file-id early-return?]
   (let [done? (fn [c] (and early-return? (seq (:redo-changes c))))
         sync  (fn [[changes libraries] pass-type]
                 (if (and (or (nil? asset-type) (= asset-type pass-type))
                          (not (done? changes)))
                   (let [changes' (generate-sync-file changes file-id pass-type asset-id library-id
                                                      libraries current-file-id early-return?)
                         added    (drop (count (:redo-changes changes)) (:redo-changes changes'))]
                     [(cond-> changes'
                        (and (= pass-type :components) (seq added))
                        (vary-meta assoc ::component-sync true))
                      (cond-> libraries
                        (seq added)
                        (update-in [file-id :data] cfc/process-changes added false))])
                   [changes libraries]))]
     (-> [(pcb/set-undo-group changes undo-group) libraries]
         (sync :components)
         (sync :colors)
         (sync :typographies)
         (first)))))


(def ^:private max-main-propagation-depth
  "Maximum number of nested mains the propagation of a main edit climbs through."
  8)

(defn- changed-component-ids
  "Ids of the components whose main `changes` modify, checked against the
  file `data` as it was before the changes."
  [data changes]
  (into #{} (mapcat (partial cfc/mains-changed data)) changes))

(defn generate-main-propagation
  "When `changes` modify a component main (a swap, a move, a group or a new
  board inside it), adds to `changes` the sync of the copies of that main,
  and of the copies of the mains that contain them, so the edit and its
  copies are saved as one valid change set. `libraries` holds the current
  file, without the changes applied, under `file-id`. Return `changes`
  untouched when they modify no main."
  [changes file-id libraries]
  (let [file (get libraries file-id)
        redo (:redo-changes changes)
        ids  (changed-component-ids (:data file) redo)]
    (if (empty? ids)
      changes
      (loop [changes changes
             data    (cfc/process-changes (:data file) redo false)
             index   nil
             ids     ids
             depth   0]
        (cond
          (empty? ids)
          changes

          (>= depth max-main-propagation-depth)
          (do (log/wrn :hint "main propagation reached the nesting limit"
                       :file-id file-id
                       :component-ids (map str ids))
              changes)

          :else
          (let [[changes data index ids]
                (reduce (fn [[changes data index next-ids] component-id]
                          (let [libraries (assoc libraries file-id (assoc file :data data))
                                sync      (generate-sync-component-changes index
                                                                           file-id
                                                                           component-id
                                                                           file-id
                                                                           libraries
                                                                           file-id)
                                sync-redo (:redo-changes sync)]
                            (if (seq sync-redo)
                              (let [data' (cfc/process-changes data sync-redo false)]
                                [(pcb/concat-changes changes sync)
                                 data'
                                 (cfci/advance index data' sync-redo)
                                 (into next-ids (changed-component-ids data sync-redo))])
                              [changes data index next-ids])))
                        [changes
                         data
                         (or index (cfci/advance (cfci/build-index (:data file)) data redo))
                         #{}]
                        ids)]
            (recur changes data index ids (inc depth))))))))

;; Bound repeated processing of a component, not the width of the graph.
(def ^:private max-sync-passes 100)

(defn changed-components
  "Ids of the components whose main `changes` modified, judged against
   `old-data`, the file data before `changes` applied."
  [old-data changes]
  (into #{}
        (mapcat (partial cfc/components-changed old-data))
        (:redo-changes changes)))

(defn- append-sync
  "`changes` followed by those of `sync`, with its `::component-sync` mark."
  [changes sync]
  (cond-> (pcb/concat-changes changes sync)
    (::component-sync (meta sync))
    (vary-meta assoc ::component-sync true)))

(defn- queue-components
  "Add `component-ids` to `queue`, the components a cascade has to sync, as
   `{:pending :ranks}`: the pending ones by rank, and the rank of each
   component. A component ranks before those whose main holds it, so each
   one syncs once, with its main settled. The ranks are worked out when two
   components are pending for the first time. One that they miss, because
   the cascade itself nested its copies in other mains, goes last: that can
   repeat a sync, but never miss it."
  [{:keys [pending ranks]} index data component-ids]
  (let [rank-in (fn [ranks] (map (juxt ranks identity)))]
    (if (some? ranks)
      (let [ranks (reduce (fn [ranks component-id]
                            (cond-> ranks
                              (not (contains? ranks component-id))
                              (assoc component-id (count ranks))))
                          ranks
                          component-ids)]
        {:ranks   ranks
         :pending (into pending (rank-in ranks) component-ids)})
      (let [component-ids (into (set (vals pending)) component-ids)
            ranks         (when (next component-ids)
                            (zipmap (cfci/sort-by-dependency index data component-ids) (range)))]
        {:ranks   ranks
         :pending (into (sorted-map) (rank-in (or ranks (constantly 0))) component-ids)}))))

(defn- sync-cascade
  "Sync the copies of the components `component-ids` of the file `file-id`
   in that file, one per pass, and queue the components each pass changed,
   until none is left. `data` is the file data after `changes`, and `index`
   its component index. `changed-ids` holds the components an earlier sync
   changed. Returns `{:changes :data :component-ids :changed-ids :passes}`,
   with `component-ids` the components synced and `changed-ids` those that a
   sync changed, the earlier one included."
  [changes data index file-id component-ids changed-ids libraries current-file-id passes]
  (loop [changes  changes
         data     data
         index    index
         queue    (queue-components nil index data component-ids)
         synced   #{}
         changed  changed-ids
         attempts {}
         passes   passes]
    (let [[rank component-id] (first (:pending queue))]
      (cond
        (nil? component-id)
        {:changes changes :data data :component-ids synced :changed-ids changed :passes passes}

        (>= (get attempts component-id 0) max-sync-passes)
        (throw (ex-info "Component sync did not settle"
                        {:type ::sync-not-settled
                         :pending (vec (vals (:pending queue)))
                         :passes passes}))

        :else
        (let [libraries (assoc-in libraries [file-id :data] data)
              sync      (generate-sync-component-changes index
                                                         file-id
                                                         component-id
                                                         file-id
                                                         libraries
                                                         current-file-id)
              data'     (cfc/process-changes data (:redo-changes sync) false)
              index'    (cfci/advance index data' (:redo-changes sync))
              more      (disj (changed-components data sync) component-id)]
          (recur (append-sync changes sync)
                 data'
                 index'
                 (-> (update queue :pending dissoc rank)
                     (queue-components index' data' more))
                 (conj synced component-id)
                 (into changed more)
                 (update attempts component-id (fnil inc 0))
                 (inc passes)))))))

(defn generate-sync-components-cascade
  "Sync the copies of the components `component-ids` of the file `file-id`
   in that file, then those of the components each sync changed, until
   none is left (`mem:common/component-sync-contract`, decision (c)).
   `libraries` holds every file by id, `file-id` included. Returns
   `{:changes :data :component-ids :passes}`: the changes of every pass in
   order, the file data after them, the components synced and the number
   of passes."
  [changes file-id component-ids libraries current-file-id]
  (let [data (get-in libraries [file-id :data])]
    (sync-cascade changes data (cfci/build-index data) file-id component-ids #{}
                  libraries current-file-id 0)))

(defn- sync-library-components
  "Sync the copies, in the file `file-id`, of the components `component-ids`
   of another library, one after another. Returns the changes, the file
   data after them, its component index and the components of the file they
   changed."
  [changes data index file-id component-ids library-id libraries current-file-id]
  (reduce (fn [[changes data index changed] component-id]
            (let [sync  (generate-sync-component-changes index
                                                         file-id
                                                         component-id
                                                         library-id
                                                         (assoc-in libraries [file-id :data] data)
                                                         current-file-id)
                  data' (cfc/process-changes data (:redo-changes sync) false)]
              [(append-sync changes sync)
               data'
               (cfci/advance index data' (:redo-changes sync))
               (into changed (changed-components data sync))]))
          [changes data index #{}]
          component-ids))

(defn generate-sync-file-cascade
  "As `generate-sync-file-changes`, then the cascade of
   `generate-sync-components-cascade` from the components of `file-id`
   that sync changed. For components, `asset-id` can also be a set of ids:
   they sync in one cascade."
  [changes undo-group asset-type file-id asset-id library-id libraries current-file-id]
  (let [changes       (pcb/set-undo-group changes undo-group)
        data          (get-in libraries [file-id :data])
        component-ids (when (= :components asset-type)
                        (if (uuid? asset-id) #{asset-id} asset-id))]
    (cond
      (nil? component-ids)
      (let [sync    (generate-sync-file-changes (pcb/empty-changes)
                                                undo-group asset-type file-id asset-id library-id
                                                libraries current-file-id)
            data'   (cfc/process-changes data (:redo-changes sync) false)
            changed (changed-components data sync)
            index   (when (seq changed)
                      (cfci/advance (cfci/build-index data) data' (:redo-changes sync)))]
        (sync-cascade (append-sync changes sync)
                      data' index file-id changed changed
                      libraries current-file-id 1))

      (= file-id library-id)
      (sync-cascade changes data (cfci/build-index data) file-id component-ids #{}
                    libraries current-file-id 0)

      :else
      (let [[changes data index changed]
            (sync-library-components changes data (cfci/build-index data) file-id component-ids
                                     library-id libraries current-file-id)]
        (sync-cascade changes data index file-id changed changed
                      libraries current-file-id (count component-ids))))))

(defn- settle-reset-placement
  "Place a reset nested head as an ordinary copy of its position when its
   geometry was overridden, or a copy between it and the head that owns its
   ref keeps its own: its subtree takes the placement a sync of that head
   gives. Other heads keep the placement they have."
  [changes file libraries container shape-id]
  (let [objects (pcb/get-objects changes)
        shape   (get objects shape-id)
        parent  (get objects (:parent-id shape))
        ;; the head as it was before the reset cleared its overrides
        before  (ctn/get-shape container shape-id)]
    (if (and (= :page (:type container))
             (:shape-ref parent)
             (not (ctk/swapped? shape)))
      (let [container (ctn/make-container (assoc container :objects objects) :page)
            component (ctf/find-ref-component file container libraries shape :include-deleted? true)
            head      (d/seek #(= (:id component) (:component-id %))
                              (ctn/get-parent-copy-heads objects parent))
            ;; the copies from the parent up to that head
            between   (when head
                        (into [] (d/take-until #(= (:id head) (:id %)))
                              (cfh/get-parents-with-self objects (:id parent))))]
        (if (and head
                 (some #(ctk/touched-group? % :geometry-group)
                       (cons before between)))
          (let [file     (assoc-in file [:data :pages-index (:id container) :objects] objects)
                proposal (generate-sync-shape-direct (-> (pcb/empty-changes)
                                                         (pcb/with-container container)
                                                         (pcb/with-objects objects))
                                                     file (assoc libraries (:id file) file)
                                                     container (:id head) false)
                placed   (pcb/get-objects proposal)
                ;; the sync places the parent before its layout does; follow the parent where it is
                offset   (if-let [proposed (get placed (:id parent))]
                           (gpt/subtract (first (:points parent)) (first (:points proposed)))
                           (gpt/point 0 0))]
            (pcb/update-shapes
             changes (cfh/get-children-ids-with-self objects shape-id)
             (fn [shape]
               (let [expected (cond-> (get placed (:id shape))
                                (not (gpt/close? offset (gpt/point 0 0))) (gsh/move offset))
                     attrs    (cond-> placement-geometry-attrs
                                (= :path (:type shape)) (conj :content))]
                 (if (= (:type shape) (:type expected))
                   (merge shape (select-keys expected attrs))
                   shape)))
             {:ignore-touched true}))
          changes))
      changes)))

(defn- reset-layout-item
  "Give a reset head the layout item values it inherits: those of its ref
   when its parent is the copy of the ref's layout parent, or a swapped head
   whose main is that parent. Sync passes them from parent to children, so
   the reset of the head alone keeps them."
  [changes file libraries container shape-id]
  (let [objects (pcb/get-objects changes)
        shape   (get objects shape-id)
        parent  (get objects (:parent-id shape))
        ref     (when (and (:layout parent) (:shape-ref parent))
                  (ctf/find-ref-shape file (assoc container :objects objects) libraries shape
                                      :include-deleted? true :with-context? true))
        ref-parent (get-in (meta ref) [:container :objects (:parent-id ref)])
        ;; whether sync pairs the parent with the ref's parent
        paired? (or (= (:id ref-parent) (:shape-ref parent))
                    (and (ctk/main-instance? ref-parent)
                         (= (:component-id ref-parent) (:component-id parent))))]
    (if (and ref (:layout ref-parent) paired?)
      (pcb/update-shapes changes [shape-id] #(propagate-attrs % ref layout-child-attrs false)
                         {:ignore-touched true})
      changes)))

(defn generate-reset-component
  "Reset the copy head to its near main. A swapped head turns back into the
  component of the main shape it refers to, keeping its id. A nested head
  also takes its position's placement and inherited layout item values,
  and its grid parent's cells follow when that takes it in or out of the
  flow."
  [changes file-full libraries container id]
  (-> changes
      (pcb/with-container container)
      (pcb/with-objects (:objects container))
      (generate-sync-shape-direct file-full libraries container id true)
      (settle-reset-placement file-full libraries container id)
      (reset-layout-item file-full libraries container id)
      (reassign-parent-grid-cells file-full libraries container id)))
