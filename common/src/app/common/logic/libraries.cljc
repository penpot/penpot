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
   [app.common.types.path.segment :as segment]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.shape.layout :as ctsl]
   [app.common.types.text :as txt]
   [app.common.types.token :as cto]
   [app.common.types.typography :as cty]
   [clojure.set :as set]))

;; Change this to :info :debug or :trace to debug this module, or :warn to reset to default
(log/set-level! :warn)

;; Add uuids here to filter logs to only show specific shapes or containers (and all shapes
;; contained in them).
(def log-shape-ids #{})
(def log-container-ids #{})

(def updatable-attrs
  (->> (keys ctk/sync-attrs)
       ;; We don't update the flex-child attrs
       (remove ctk/swap-keep-attrs)
       ;; We don't do automatic update of the `layout-grid-cells` property.
       (remove #(= :layout-grid-cells %))))

;; Attrs whose value drifts by float noise when a shape is moved; they
;; are compared with tolerance during sync. The rest compare exactly.
(def ^:private drifting-geometry-attrs
  #{:x :y :width :height :selrect :points})

;; Constraints where nil means "the default for the shape's placement",
;; so nil and that default are the same value.
(def ^:private default-constraints-fns
  {:constraints-h gsh/default-constraints-h
   :constraints-v gsh/default-constraints-v})

(defn- position-data-close?
  "Compares text position-data entry by entry: numbers with tolerance,
  every other field (fills, fonts, text) exactly."
  [a b]
  (let [a (vec a)
        b (vec b)]
    (and (= (count a) (count b))
         (every? true? (map mth/close-map? a b)))))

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

(defn- attr-equal?
  [attr origin-shape dest-shape]
  (let [origin-val (get origin-shape attr)
        dest-val   (get dest-shape attr)]
    (or (= origin-val dest-val)
        (cond
          ;; close-attrs? zips :points and would ignore a length mismatch
          (= :points attr)
          (and (= (count origin-val) (count dest-val))
               (gsh/close-attrs? attr origin-val dest-val))

          (contains? drifting-geometry-attrs attr)
          (gsh/close-attrs? attr origin-val dest-val)

          ;; A resize rebuilds the matrices from the points, which adds
          ;; float noise to a rotated shape
          (contains? #{:transform :transform-inverse} attr)
          (and (some? origin-val)
               (some? dest-val)
               (gmt/close? origin-val dest-val))

          (and (= :content attr)
               (or (cfh/path-shape? origin-shape) (cfh/bool-shape? origin-shape)))
          (segment/content-close? origin-val dest-val)

          (= :position-data attr)
          (position-data-close? origin-val dest-val)

          (contains? default-constraints-fns attr)
          (let [default ((get default-constraints-fns attr) dest-shape)]
            (= (or origin-val default) (or dest-val default)))

          :else
          false))))

;; Flex-child layout attrs synced between main and copy (interactions are only kept on swap)
(def ^:private flex-child-attrs
  (disj ctk/swap-keep-attrs :interactions))

;; Attributes that place a shape in its parent
(def ^:private placement-attrs
  (conj flex-child-attrs :constraints-h :constraints-v :fixed-scroll))

;; Touched groups of the placement attributes and of the position
(def placement-groups
  (into #{:geometry-group} (map #(ctk/resolve-sync-group :rect %)) placement-attrs))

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
(declare generate-sync-shape)
(declare asset-user?)

(declare generate-sync-shape-direct)
(declare sync-shape-recursive)
(declare direct-sync)
(declare inverse-sync)
(declare mark-local-changes)

(declare compare-children)
(declare add-shape-to-instance)
(declare add-shape-to-main)
(declare remove-shape)
(declare move-shape)
(declare change-touched)
(declare change-remote-synced)
(declare update-attrs)
(declare update-grid-main-attrs)
(declare update-grid-copy-attrs)
(declare update-flex-child-main-attrs)
(declare update-flex-child-copy-attrs)
(declare update-swapped-placement)
(declare orient-like)
(declare reposition-shape)
(declare make-change)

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

(defn generate-sync-file
  "Generate changes to synchronize all shapes in all pages of the given file,
  that use assets of the given type in the given library.

  If an asset id is given, only shapes linked to this particular asset will
  be synchronized.

  If early-return? is true, stops as soon as the first change is generated."
  ([changes file-id asset-type asset-id library-id libraries current-file-id]
   (generate-sync-file changes file-id asset-type asset-id library-id libraries current-file-id false))
  ([changes file-id asset-type asset-id library-id libraries current-file-id early-return?]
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

   (let [file (get-in libraries [file-id :data])]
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
                                            asset-id
                                            library-id
                                            container
                                            libraries
                                            current-file-id)))))))))

(defn- generate-sync-container
  "Generate changes to synchronize all shapes in a particular container (a page
  or a component) that use assets of the given type in the given library."
  [changes asset-type asset-id library-id container libraries current-file-id]

  (if (cfh/page? container)
    (container-log :debug (:id container) :msg "Sync page in local file" :page-id (:id container))
    (container-log :debug (:id container) :msg "Sync component in local library" :component-id (:id container)))

  (let [objects       (:objects container)
        asset-user?   (asset-user? asset-type asset-id library-id)
        ;; Deepest first, so a copy places its swapped children after their own sync
        linked-shapes (->> (persistent!
                            (reduce-kv (fn [shapes _ shape]
                                         (cond-> shapes (asset-user? shape) (conj! shape)))
                                       (transient [])
                                       objects))
                           (sort-by #(- (count (cfh/get-parent-ids objects (:id %))))))]
    (loop [shapes (seq linked-shapes)
           changes (-> changes
                       (pcb/with-container container)
                       (pcb/with-objects objects))]
      (if-let [shape (first shapes)]
        (recur (next shapes)
               (let [changes  (pcb/apply-changes-local changes)
                     objects' (pcb/get-objects changes)
                     shape'   (get objects' (:id shape))]
                 ;; An earlier change of this loop may have deleted the shape (a broken
                 ;; swap slot can do it); then it is skipped.
                 (if shape'
                   (generate-sync-shape asset-type
                                        changes
                                        library-id
                                        (assoc container :objects objects')
                                        shape'
                                        libraries
                                        current-file-id)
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

(defmulti generate-sync-shape
  "Generate changes to synchronize one shape from all assets of the given type
  that is using, in the given library."
  (fn [asset-type _changes _library-id _container _shape _libraries _current-file-id] asset-type))

(defmethod generate-sync-shape :components
  [_ changes _library-id container shape libraries current-file-id]
  (let [shape-id  (:id shape)
        file      (get libraries current-file-id)]
    (generate-sync-shape-direct changes file libraries container shape-id false)))

(defmethod generate-sync-shape :colors
  [_ changes library-id _ shape libraries _]
  (shape-log :debug (:id shape) nil :msg "Sync colors of shape" :shape (:name shape))
  (clla/generate-sync-colors changes library-id shape libraries))

(defmethod generate-sync-shape :typographies
  [_ changes library-id container shape libraries _]
  (shape-log :debug (:id shape) nil :msg "Sync typographies of shape" :shape (:name shape))
  (clla/generate-sync-typographies changes library-id container shape libraries))

;; ---- Component synchronization helpers ----

;; Three sources of component synchronization:
;;
;;  - NORMAL SYNC: when a component is updated, any shape that use it,
;;    must be synchronized. All attributes that have changed in the
;;    component and whose attr group has not been "touched" in the dest
;;    shape are copied.
;;
;;      generate-sync-shape-direct (reset = false)
;;
;;  - FORCED SYNC: when the "reset" command is applied to some shape,
;;    all attributes that have changed in the component are copied, and
;;    the "touched" flags are cleared.
;;
;;      generate-sync-shape-direct (reset = true)
;;
;;  - INVERSE SYNC: when the "update component" command is used in some
;;    shape, all the attributes that have changed in the shape are copied
;;    into the linked component. The "touched" flags are also cleared in
;;    the origin shape.
;;
;;      generate-sync-shape-inverse
;;
;;  The initial shape is always a group (a root instance), so all the
;;  children are recursively synced, too. A root instance is a group shape
;;  that has the "component-id" attribute and also "component-root?" is true.
;;
;;  The children lists of the instance and the component shapes are compared
;;  side-by-side. Any new, deleted or moved child modifies (and "touches")
;;  the parent shape.
;;
;;  When a shape inside a component is in turn an instance of another
;;  component, the synchronization is more complex:
;;
;;    [Page]
;;    Instance-2         #--> Component-2          (#--> = root instance)
;;      IShape-2-1        -->   Shape-2-1          (@--> = nested instance)
;;      Subinstance-2-2  @-->   Component-1        ( --> = shape ref)
;;        IShape-2-2-1    -->     Shape-1-1
;;
;;    [Component-1]
;;    Component-1
;;      Shape-1-1
;;
;;    [Component-2]
;;    Component-2
;;      Shape-2-1
;;      Subcomponent-2-2 @--> Component-1
;;        Shape-2-2-1     -->   Shape-1-1
;;
;;   * A SUBINSTANCE ACTUALLY HAS TWO MAINS. For example IShape-2-2-1
;;     depends on Shape-2-2-1 (in the "near" component) but also on
;;     Shape-1-1-1 (in the "remote" component). The "shape-ref" attribute
;;     always refer to the remote shape, and it's guaranteed that it's
;;     always a final shape, not an instance. The relationship between the
;;     shape and the near shape is that both point to the same remote.
;;
;;   * THE INITIAL VALUE of IShape-2-2-1 comes from the near component
;;     Shape-2-2-1 (although the shape-ref attribute points to the direct
;;     component Shape-1-1). The touched flags of IShape-2-2-1 start
;;     cleared at first, and activate on any attribute change onwards.
;;
;;   * IN A NORMAL SYNC, the sync process starts in the root instance and
;;     continues recursively with the children of the root instance and
;;     the component. Therefore, IShape-2-2-1 is synced with Shape-2-2-1.
;;
;;   * IN A FORCED SYNC, IF THE INITIAL SHAPE IS THE ROOT INSTANCE, the
;;     order is the same, and IShape-2-2-1 is reset from Shape-2-2-1 and
;;     marked as not touched.
;;
;;   * IF THE INITIAL SHAPE IS THE SUBINSTANCE, the sync is done against
;;     the remote component. Therefore, IShape-2-2-1 is synched with
;;     Shape-1-1. Then the "touched" flags are reset, and the
;;     "remote-synced" flag is set (it will be set until the shape is
;;     touched again or it's synced forced normal or inverse with the
;;     near component).
;;
;;   * IN AN INVERSE SYNC, IF THE INITIAL SHAPE IS THE ROOT INSTANCE, the
;;     order is the same as in the normal sync. Therefore, IShape-2-2-1
;;     values are copied into Shape-2-2-1, and then its touched flags are
;;     cleared. Then, the "touched" flags THAT ARE TRUE are copied to
;;     Shape-2-2-1. This may cause that Shape-2-2-1 is now touched respect
;;     to Shape-1-1, and so, some attributes are not copied in a subsequent
;;     normal sync. Or, if "remote-synced" flag is set in IShape-2-2-1,
;;     all touched flags are cleared in Shape-2-2-1 and "remote-synced"
;;     is removed.
;;
;;   * IN AN INVERSE SYNC INITIATED IN THE SUBINSTANCE, the update is done
;;     to the remote component. E.g. IShape-2-2-1 attributes are copied into
;;     Shape-1-1, and then touched cleared and "remote-synced" flag set.
;;
;;     #### WARNING: there are two conditions that are invisible to user:
;;       - When the near shape (Shape-2-2-1) is touched respect the remote
;;         one (Shape-1-1), there is no asterisk displayed anywhere.
;;       - When the instance shape (IShape-2-2-1) is synced with the remote
;;         shape (remote-synced = true), the user will see that this shape
;;         is different than the one in the near component (Shape-2-2-1)
;;         but it's not touched.

(defn generate-sync-shape-direct
  "Generate changes to synchronize one shape that is the root of a component
  instance, and all its children, from the given component."
  [changes file libraries container shape-id reset?]
  (shape-log :debug shape-id container
             :msg "Sync shape direct" :shape-inst (str shape-id) :reset? reset?)
  (let [shape-inst (ctn/get-shape container shape-id)
        library    (dm/get-in libraries [(:component-file shape-inst) :data])
        component  (ctkl/get-component library (:component-id shape-inst) true)]
    (if (and (ctk/in-component-copy? shape-inst)
             (or (ctf/direct-copy? shape-inst component container nil libraries) reset?)) ; In a normal sync, we don't want to sync remote mains, only direct/near
      (if component
        (let [shape-main (if reset?
                           ;; the reset is against the ref-shape, not against the original shape of the component
                           (ctf/find-ref-shape file container libraries shape-inst)
                           (ctf/get-content-ref-shape library component shape-inst))]
          (sync-shape-recursive changes
                                direct-sync
                                {:container     container
                                 :component     component
                                 :library       library
                                 :file          file
                                 :libraries     libraries
                                 :root-inst     shape-inst
                                 :root-main     shape-main
                                 :reset?        reset?
                                 :initial-root? (:component-root shape-inst)}
                                shape-inst
                                shape-main))

        ;; If the component is not found, because the master component has been
        ;; deleted or the library unlinked, do nothing.
        changes)
      changes)))

(defn- find-main-container
  "Find the container that has the main shape.

  When walking up through nested component copies, each intermediate component
  may live in a different library/file. We resolve the right file-data for each
  component via `ctf/find-component-file` so we can locate components that span
  multiple libraries."
  [container-inst shape-inst shape-main library file libraries component]
  (loop [shape-inst' shape-inst
         library'    library
         component'  component]
    (let [container (ctf/get-component-container library' component')]
      (if (some? (ctn/get-shape container (:id shape-main)))
        container
        (let [parent      (ctn/get-shape container-inst (:parent-id shape-inst'))
              shape-inst' (ctn/get-head-shape (:objects container-inst) parent)
              next-file   (some-> shape-inst'
                                  :component-file
                                  (->> (ctf/find-component-file file libraries)))
              next-data   (some-> next-file :data)
              component'  (when next-data
                            (or (ctkl/get-component next-data (:component-id shape-inst'))
                                (ctkl/get-deleted-component next-data (:component-id shape-inst'))))]
          (if (some? component')
            (recur shape-inst' next-data component')
            nil))))))

(defn- geometry-sync-delta
  "Offset the sync applies to the top-left of `dest-shape` when it copies the
  geometry of `origin-shape`."
  [dest-shape origin-shape dest-root origin-root]
  (gpt/subtract (grc/rect->point (:selrect (reposition-shape origin-shape origin-root dest-root)))
                (grc/rect->point (:selrect dest-shape))))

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

(defn- sync-shape-recursive
  "Synchronize `shape-inst`, a shape of a copy, with `shape-main`, the main
  shape it refers to, then pair their children (`compare-children`) and walk
  each pair. `direction` says which way the values go and what each case
  writes: `direct-sync` (main to copy, a normal sync or a reset) or
  `inverse-sync` (copy to main). `ctx` holds what stays the same along the
  walk: the copy's `:container`, the `:component`, its `:library`, `:file`
  and `:libraries`, the roots `:root-inst` and `:root-main`, `:reset?` and
  `:initial-root?`.

  Each function of `direction` takes the changes and a step, which is `ctx`
  plus the pair (`:shape-inst`, `:shape-main`), the container of the main
  shape (`:main-container`) and their children (`:children-inst`,
  `:children-main`):
    - `:sync-shape` syncs the pair itself;
    - `:only-inst`, `:only-main`, `:swapped` and `:moved` handle the
      children `compare-children` does not walk (see its callbacks); an
      inverse sync pairs no swapped child, so it has no `:swapped`;
    - `:after-children` runs once the children are done.
  `:main-container` (ctx, shape-inst, shape-main -> container) finds the
  container of the main shape, and `:inverse?` goes to `compare-children`."
  [changes direction {:keys [container reset?] :as ctx} shape-inst shape-main]
  (shape-log :debug (:id shape-inst) container
             :msg (if (:inverse? direction) "Sync shape inverse recursive" "Sync shape direct recursive")
             :shape-inst (str (:name shape-inst) " " (pretty-uuid (:id shape-inst)))
             :component (:name (:component ctx)))

  (if (nil? shape-main)
    ;; This should not occur, but protect against it in any case
    changes
    (let [main-container ((:main-container direction) ctx shape-inst shape-main)
          step           (assoc ctx
                                :shape-inst     shape-inst
                                :shape-main     shape-main
                                :main-container main-container
                                :children-inst  (vec (ctn/get-direct-children container shape-inst))
                                :children-main  (vec (ctn/get-direct-children main-container shape-main)))
          walk           (fn [changes child-inst child-main]
                           (sync-shape-recursive changes direction ctx child-inst child-main))]
      (as-> changes $
        ((:sync-shape direction) $ step)
        (compare-children $
                          shape-inst
                          (:children-inst step)
                          (:children-main step)
                          container
                          (partial (:only-inst direction) step)
                          (partial (:only-main direction) step)
                          walk
                          (some-> (:swapped direction) (partial step))
                          (partial (:moved direction) step)
                          (:inverse? direction)
                          (or (:inverse? direction) reset?))
        ((:after-children direction) $ step)))))

(def ^:private direct-sync
  "Sync from a main into its copy (see `sync-shape-recursive`). A normal sync
  leaves the copy's overrides (touched groups) as they are; a reset
  (`:reset?`) overwrites them and clears them. A reset that starts below the
  copy root sets `:remote-synced`."
  {:inverse?
   false

   :main-container
   (fn [{:keys [container library file libraries component]} shape-inst shape-main]
     (find-main-container container shape-inst shape-main library file libraries component))

   :sync-shape
   (fn [changes {:keys [shape-inst shape-main container library component root-inst root-main
                        reset? initial-root?]}]
     (let [omit-touched? (not reset?)]
       (cond-> changes
         :always
         (update-attrs shape-inst
                       shape-main
                       root-inst
                       root-main
                       container
                       omit-touched?)

         (ctsl/flex-layout? shape-main)
         (update-flex-child-copy-attrs shape-main
                                       shape-inst
                                       library
                                       component
                                       container
                                       omit-touched?)

         reset?
         (change-touched shape-inst
                         shape-main
                         container
                         {:reset-touched? true})

         (and initial-root? reset?)
         (change-remote-synced shape-inst container nil)

         (and (not initial-root?) reset?)
         (change-remote-synced shape-inst container true))))

   :only-inst
   (fn [{:keys [container]} changes child-inst]
     (shape-log :trace (:id child-inst) container
                :msg "Only inst"
                :child-inst (str (:name child-inst) " " (pretty-uuid (:id child-inst))))
     (remove-shape changes child-inst container))

   :only-main
   (fn [{:keys [container main-container children-main root-inst root-main reset? initial-root?]}
        changes child-main]
     (shape-log :trace (:id child-main) main-container
                :msg "Only main"
                :child-main (str (:name child-main) " " (pretty-uuid (:id child-main))))
     (add-shape-to-instance changes
                            child-main
                            (d/index-of children-main
                                        child-main)
                            main-container
                            container
                            root-inst
                            root-main
                            (and (not initial-root?) reset?)))

   :swapped
   (fn [{:keys [container root-inst root-main]} changes child-inst child-main]
     (shape-log :trace (:id child-inst) container
                :msg "Swapped"
                :child-inst (str (:name child-inst) " " (pretty-uuid (:id child-inst)))
                :child-main (str (:name child-main) " " (pretty-uuid (:id child-main))))
     (if (ctk/swapped? child-inst)
       (update-swapped-placement changes
                                 child-inst
                                 child-main
                                 root-inst
                                 root-main
                                 container)
       changes))

   :moved
   (fn [{:keys [container children-inst children-main]} changes child-inst child-main]
     (shape-log :trace (:id child-inst) container
                :msg "Move"
                :child-inst (str (:name child-inst) " " (pretty-uuid (:id child-inst)))
                :child-main (str (:name child-main) " " (pretty-uuid (:id child-main))))
     (move-shape
      changes
      child-inst
      (d/index-of children-inst child-inst)
      (d/index-of children-main child-main)
      container))

   :after-children
   (fn [changes {:keys [shape-inst shape-main library component reset?]}]
     (cond-> changes
       (ctsl/grid-layout? shape-inst)
       (update-grid-copy-attrs
        (:id shape-inst)
        shape-main
        library
        component
        (not reset?))))})

(defn generate-rename-component
  "Generate the changes for rename the component with the given id, in the current file library."
  [changes id new-name library-data]
  (let [[path name]   (cpn/split-group-name new-name)]
    (-> changes
        (pcb/with-library-data library-data)
        (pcb/update-component id #(assoc % :path path :name name)))))

(defn generate-sync-shape-inverse
  "Generate changes to update the component a shape is linked to, from
  the values in the shape and all its children."
  [changes file libraries container shape-id]
  (shape-log :debug shape-id container :msg "Sync shape inverse" :shape (str shape-id))
  (let [shape-inst     (ctn/get-shape container shape-id)
        library        (dm/get-in libraries [(:component-file shape-inst) :data])
        component      (ctkl/get-component library (:component-id shape-inst))

        shape-main     (when component
                         (ctf/find-remote-shape container libraries shape-inst))

        initial-root?  (:component-root shape-inst)

        ;; The component name is normalized (path separators with one space at
        ;; each side), so the name synced to the main instance root must be
        ;; normalized too. Otherwise the root would not match the component's
        ;; path+name and the file would fail :invalid-main-instance-name.
        rename?        (and (some? component)
                            (contains? (:touched shape-inst) :name-group))
        original-name  (:name shape-inst)
        clean-name     (when rename?
                         (cpn/clean-path original-name))
        shape-inst     (cond-> shape-inst
                         (some? clean-name)
                         (assoc :name clean-name))

        root-inst      shape-inst
        root-main      (ctf/get-component-root library component)

        ;; When the synced shape is itself the component's main instance root,
        ;; `find-remote-shape` returns nil and the recursive sync never reaches
        ;; it, so it must be renamed explicitly to keep it matching the
        ;; component's path+name.
        main-root?     (and (some? component)
                            (= (:id shape-inst) (:main-instance-id component)))

        changes        (cond-> changes
                         (some? clean-name)
                         (generate-rename-component (:component-id shape-inst) clean-name library))

        changes        (if component
                         (let [synced-ids (volatile! #{})]
                           (-> (sync-shape-recursive changes
                                                     inverse-sync
                                                     {:container     container
                                                      :component     component
                                                      :library       library
                                                      :file          file
                                                      :libraries     libraries
                                                      :root-inst     root-inst
                                                      :root-main     root-main
                                                      :initial-root? initial-root?
                                                      :synced-ids    synced-ids}
                                                     shape-inst
                                                     shape-main)
                               (mark-local-changes @synced-ids)))
                         changes)

        changes        (cond-> changes
                         (and (some? clean-name)
                              main-root?
                              (not= clean-name original-name))
                         (-> (update :redo-changes conj
                                     (make-change container
                                                  {:type :mod-obj
                                                   :id (:id shape-inst)
                                                   :local-change? true
                                                   :operations [{:type :set
                                                                 :attr :name
                                                                 :val clean-name}]}))
                             (update :undo-changes conj
                                     (make-change container
                                                  {:type :mod-obj
                                                   :id (:id shape-inst)
                                                   :local-change? true
                                                   :operations [{:type :set
                                                                 :attr :name
                                                                 :val original-name}]}))))]

    changes))

(def ^:private inverse-sync
  "Sync from a copy into its main, the update main of a copy (see
  `sync-shape-recursive`). The copy's values, overrides included, go into
  the main; the copy's touched groups move to the main (the copy keeps a
  swap). Started below the copy root, it sets the copy's `:remote-synced`."
  {:inverse?
   true

   :main-container
   (fn [{:keys [library component]} _ _]
     (ctf/get-component-container library component))

   :sync-shape
   (fn [changes {:keys [shape-inst shape-main container main-container root-inst root-main
                        initial-root?]}]
     (cond-> changes
       :always
       (-> (update-attrs shape-main
                         shape-inst
                         root-main
                         root-inst
                         main-container
                         false)
           (change-touched shape-inst
                           shape-main
                           container
                           {:reset-touched? true :keep-swap? true})
           (change-touched shape-main
                           shape-inst
                           main-container
                           {:copy-touched? true}))

       (ctsl/flex-layout? shape-main)
       (update-flex-child-main-attrs shape-main
                                     shape-inst
                                     main-container
                                     container
                                     false)

       (ctsl/grid-layout? shape-main)
       (update-grid-main-attrs shape-main
                               shape-inst
                               main-container
                               container
                               false)

       initial-root?
       (change-remote-synced shape-inst container nil)

       (not initial-root?)
       (change-remote-synced shape-inst container true)))

   :only-inst
   (fn [{:keys [component container main-container children-inst root-inst root-main libraries]}
        changes child-inst]
     (add-shape-to-main changes
                        child-inst
                        (d/index-of children-inst
                                    child-inst)
                        component
                        main-container
                        container
                        root-inst
                        root-main
                        libraries))

   :only-main
   (fn [{:keys [main-container]} changes child-main]
     (remove-shape changes child-main main-container))

   :moved
   (fn [{:keys [main-container children-inst children-main]} changes child-inst child-main]
     (move-shape
      changes
      child-main
      (d/index-of children-main child-main)
      (d/index-of children-inst child-inst)
      main-container))

   :after-children
   (fn [changes {:keys [shape-inst synced-ids]}]
     (vswap! synced-ids conj (:id shape-inst))
     changes)})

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
  the callback of each case. A child pairs with the main child it refers to;
  a swapped child pairs that way too, and takes `swapped-cb` in a normal sync,
  `both-cb` in a reset, and does not pair in an inverse sync, so the main
  child it replaces is removed and the swapped child is added in its place.
  An inverse sync (which passes `reset?`) never calls `swapped-cb`, so it
  passes nil.

  The children are walked in order, side by side. A child out of place is
  looked up by its reference (`index-positions`), not searched, so the walk
  takes linear time; a child taken out of order is skipped when the walk
  reaches it."
  [changes shape-inst children-inst children-main container-inst only-inst-cb only-main-cb both-cb swapped-cb moved-cb inverse? reset?]
  (shape-log :trace (:id shape-inst) container-inst :msg "Compare children")
  (let [pair?
        (fn [child-main child-inst]
          (and (ctk/is-main-of? child-main child-inst)
               (not (and inverse? (ctk/swapped? child-inst)))))

        synced-pair?
        (fn [child-main child-inst]
          (and (ctk/is-main-of? child-main child-inst)
               (or reset? (not (ctk/swapped? child-inst)))))

        insts        (vec children-inst)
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
        (shape-log :trace (:id shape-inst) container-inst
                   :msg "Comparing"
                   :main (str (:name child-main) " " (pretty-uuid (:id child-main)))
                   :inst (str (:name child-inst) " " (pretty-uuid (:id child-inst))))
        (cond
          (and (nil? child-inst) (nil? child-main))
          changes

          (nil? child-inst)
          (reduce only-main-cb changes (remaining mains j taken-mains))

          (nil? child-main)
          (reduce only-inst-cb changes (remaining insts i taken-insts))

          :else
          (if (pair? child-main child-inst)
            (recur (inc i)
                   (inc j)
                   taken-insts
                   taken-mains
                   (if (synced-pair? child-main child-inst)
                     (both-cb changes child-inst child-main)
                     (swapped-cb changes child-inst child-main)))

            (let [child-inst' (find-child insts-by-ref (:id child-main) insts i taken-insts
                                          #(pair? child-main %))
                  child-main' (find-child mains-by-id (:shape-ref child-inst) mains j taken-mains
                                          #(pair? % child-inst))]
              (cond
                (nil? child-inst')
                (recur i
                       (inc j)
                       taken-insts
                       taken-mains
                       (only-main-cb changes child-main))

                (nil? child-main')
                (recur (inc i)
                       j
                       taken-insts
                       taken-mains
                       (only-inst-cb changes child-inst))

                :else
                (if inverse?
                  (let [synced? (synced-pair? child-main' child-inst)]
                    (recur (inc i)
                           j
                           taken-insts
                           (conj taken-mains (:id child-main'))
                           (cond-> changes
                             synced?
                             (both-cb child-inst child-main')
                             (not synced?)
                             (swapped-cb child-inst child-main')
                             :always
                             (moved-cb child-inst child-main'))))
                  (let [synced? (synced-pair? child-main child-inst')]
                    (recur i
                           (inc j)
                           (conj taken-insts (:id child-inst'))
                           taken-mains
                           (cond-> changes
                             synced?
                             (both-cb child-inst' child-main)
                             (not synced?)
                             (swapped-cb child-inst' child-main)
                             :always
                             (moved-cb child-inst' child-main)))))))))))))

(defn- add-shape-to-instance
  [changes component-shape index component-page container root-instance root-main set-remote-synced?]
  (shape-log :info (:id component-shape) component-page
             :msg (str "ADD [P " (pretty-uuid (:id container)) "] "
                       (:name component-shape)
                       " "
                       (pretty-uuid (:id component-shape))))
  (let [component-parent-shape (ctn/get-shape component-page (:parent-id component-shape))
        ;; a swapped root refers to the shape it replaces, not to the main root
        parent-shape           (if (= (:id component-parent-shape) (:id root-main))
                                 root-instance
                                 (d/seek #(ctk/is-main-of? component-parent-shape %)
                                         (cfh/get-children-with-self (:objects container)
                                                                     (:id root-instance))))
        all-parents            (into [(:id parent-shape)]
                                     (cfh/get-parent-ids (:objects container)
                                                         (:id parent-shape)))

        update-new-shape (fn [new-shape original-shape]
                           (let [new-shape (reposition-shape new-shape
                                                             root-main
                                                             root-instance)]
                             (cond-> new-shape
                               (= (:id original-shape) (:id component-shape))
                               (assoc :frame-id (if (= (:type parent-shape) :frame)
                                                  (:id parent-shape)
                                                  (:frame-id parent-shape)))

                               set-remote-synced?
                               (assoc :remote-synced true)

                               :always
                               (-> (assoc :shape-ref (:id original-shape))
                                   (dissoc :touched))))) ; New shape, by definition, is synced to the main shape

        update-original-shape (fn [original-shape _new-shape]
                                original-shape)

        [_ new-shapes _]
        (ctst/clone-shape component-shape
                          (:id parent-shape)
                          (get component-page :objects)
                          :update-new-shape update-new-shape
                          :update-original-shape update-original-shape
                          :dest-objects (get container :objects))

        add-obj-change (fn [changes shape']
                         (update changes :redo-changes conj
                                 (make-change
                                  container
                                  (as-> {:type :add-obj
                                         :id (:id shape')
                                         :parent-id (:parent-id shape')
                                         :index index
                                         :ignore-touched true
                                         :obj shape'} $
                                    (cond-> $
                                      (:frame-id shape')
                                      (assoc :frame-id (:frame-id shape')))))))

        del-obj-change (fn [changes shape']
                         (update changes :undo-changes conj
                                 (make-change
                                  container
                                  {:type :del-obj
                                   :id (:id shape')
                                   :ignore-touched true})))

        changes' (reduce add-obj-change changes new-shapes)
        changes' (update changes' :redo-changes conj (make-change
                                                      container
                                                      {:type :reg-objects
                                                       :shapes all-parents}))
        ;; Conj reg before the deletions, so undo recalculates the parents
        ;; after removing the shapes.
        changes' (update changes' :undo-changes conj (make-change
                                                      container
                                                      {:type :reg-objects
                                                       :shapes all-parents}))
        changes' (reduce del-obj-change changes' new-shapes)]

    (pcb/apply-changes-local changes')))

(defn- add-shape-to-main
  [changes shape index component component-container page root-instance root-main libraries]
  (shape-log :info (:id shape) page
             :msg (str "ADD [C " (pretty-uuid (:id component-container)) "] "
                       (:name shape)
                       " "
                       (pretty-uuid (:id shape))))
  (let [parent-shape           (ctn/get-shape page (:parent-id shape))
        component-parent-shape (d/seek #(ctk/is-main-of? % parent-shape)
                                       (cfh/get-children-with-self (:objects component-container)
                                                                   (:id root-main)))
        all-parents  (into [(:id component-parent-shape)]
                           (cfh/get-parent-ids (:objects component-container)
                                               (:id component-parent-shape)))

        ;; A swapped head pushed to the main replaces the main child it refers to.
        ;; Inside a copy of the main it takes the position of that child;
        ;; elsewhere it is a plain copy of its own component.
        swap-in-copy?    (and (ctk/swapped? shape)
                              (seq (ctn/get-parent-copy-heads (:objects component-container)
                                                              component-parent-shape)))
        replaced         (when swap-in-copy?
                           (ctn/get-shape component-container (:shape-ref shape)))

        update-new-shape (fn [new-shape original-shape]
                           (cond-> (reposition-shape new-shape
                                                     root-instance
                                                     root-main)
                             (and (= (:id original-shape) (:id shape))
                                  (ctk/swapped? shape)
                                  (not swap-in-copy?))
                             (-> (assoc :shape-ref (swap-content-root-id libraries shape))
                                 (ctk/remove-swap-group))))

        ;; the copy now follows the main, swap included
        update-original-shape (fn [original-shape new-shape]
                                (-> original-shape
                                    (assoc :shape-ref (:id new-shape))
                                    (ctk/remove-swap-group)))

        [new-head new-shapes updated-shapes]
        (ctst/clone-shape shape
                          (:id component-parent-shape)
                          (get page :objects)
                          :update-new-shape update-new-shape
                          :update-original-shape update-original-shape
                          :frame-id (if (cfh/frame-shape? component-parent-shape)
                                      (:id component-parent-shape)
                                      (:frame-id component-parent-shape)))

        new-shapes
        (if swap-in-copy?
          (let [objects  (d/index-by :id new-shapes)
                position (ctf/find-ref-shape nil component-container libraries replaced
                                             :include-deleted? true
                                             :with-context? true)]
            (mapv (ctf/take-position nil libraries objects new-head (:shape-ref replaced) position)
                  new-shapes))
          new-shapes)

        add-obj-change (fn [changes shape']
                         (update changes :redo-changes conj
                                 (cond-> (make-change
                                          component-container
                                          {:type :add-obj
                                           :id (:id shape')
                                           :parent-id (:parent-id shape')
                                           :frame-id (:frame-id shape')
                                           :index index
                                           :ignore-touched true
                                           :obj shape'}))))

        mod-obj-change (fn [changes shape']
                         (let [shape-original (ctn/get-shape page (:id shape'))]
                           (-> changes
                               (update :redo-changes conj
                                       {:type :mod-obj
                                        :page-id (:id page)
                                        :id (:id shape')
                                        :operations [{:type :set
                                                      :attr :component-id
                                                      :val (:component-id shape')}
                                                     {:type :set
                                                      :attr :component-file
                                                      :val (:component-file shape')}
                                                     {:type :set
                                                      :attr :component-root
                                                      :val (:component-root shape')}
                                                     {:type :set
                                                      :attr :shape-ref
                                                      :val (:shape-ref shape')}
                                                     {:type :set
                                                      :attr :touched
                                                      :val (:touched shape')}]})
                               (update :undo-changes conj
                                       {:type :mod-obj
                                        :page-id (:id page)
                                        :id (:id shape-original)
                                        :operations [{:type :set
                                                      :attr :component-id
                                                      :val (:component-id shape-original)}
                                                     {:type :set
                                                      :attr :component-file
                                                      :val (:component-file shape-original)}
                                                     {:type :set
                                                      :attr :component-root
                                                      :val (:component-root shape-original)}
                                                     {:type :set
                                                      :attr :shape-ref
                                                      :val (:shape-ref shape-original)}
                                                     {:type :set
                                                      :attr :touched
                                                      :val (:touched shape-original)}]}))))

        del-obj-change (fn [changes shape']
                         (update changes :undo-changes conj
                                 {:type :del-obj
                                  :id (:id shape')
                                  :page-id (:id page)
                                  :ignore-touched true}))

        changes' (reduce add-obj-change changes new-shapes)
        changes' (update changes' :redo-changes conj {:type :reg-objects
                                                      :component-id (:id component)
                                                      :shapes all-parents})
        ;; Conj reg before the other undo changes, so undo recalculates the
        ;; parents after removing the shapes.
        changes' (update changes' :undo-changes conj (make-change
                                                      component-container
                                                      {:type :reg-objects
                                                       :shapes all-parents}))
        changes' (reduce mod-obj-change changes' updated-shapes)
        changes' (reduce del-obj-change changes' new-shapes)]

    (-> changes'
        (pcb/apply-changes-local))))

(defn- remove-shape
  [changes shape container]
  (shape-log :info (:id shape) container
             :msg (str "REMOVE-SHAPE "
                       (if (cfh/page? container) "[P " "[C ")
                       (pretty-uuid (:id container)) "] "
                       (:name shape)
                       " "
                       (pretty-uuid (:id shape))))
  (let [objects    (get container :objects)
        parents    (cfh/get-parent-ids objects (:id shape))
        children   (cfh/get-children-ids objects (:id shape))
        ids        (-> (into [(:id shape)] children)
                       (reverse)) ;; Remove from bottom to top

        add-redo-change (fn [changes id]
                          (update changes :redo-changes conj
                                  (make-change
                                   container
                                   {:type :del-obj
                                    :id id
                                    :ignore-touched true})))

        add-undo-change (fn [changes id]
                          (let [shape' (get objects id)]
                            (update changes :undo-changes conj
                                    (make-change
                                     container
                                     (as-> {:type :add-obj
                                            :id id
                                            :index (cfh/get-position-on-parent objects id)
                                            :parent-id (:parent-id shape')
                                            :ignore-touched true
                                            :obj shape'} $
                                       (cond-> $
                                         (:frame-id shape')
                                         (assoc :frame-id (:frame-id shape'))))))))

        changes' (-> (reduce add-redo-change changes ids)
                     (update :redo-changes conj (make-change
                                                 container
                                                 {:type :reg-objects
                                                  :shapes (vec parents)}))
                     ;; Conj reg before the additions, so undo recalculates
                     ;; the parents after restoring the shapes.
                     (update :undo-changes conj (make-change
                                                 container
                                                 {:type :reg-objects
                                                  :shapes (vec parents)})))

        changes' (reduce add-undo-change
                         changes'
                         ids)]

    (pcb/apply-changes-local changes')))

(defn- move-shape
  [changes shape index-before index-after container]
  (shape-log :info (:id shape) container
             :msg (str "MOVE "
                       (if (cfh/page? container) "[P " "[C ")
                       (pretty-uuid (:id container)) "] "
                       (:name shape)
                       " "
                       (pretty-uuid (:id shape))
                       " "
                       index-before
                       " -> "
                       index-after))
  (-> changes
      (update :redo-changes conj (make-change
                                  container
                                  {:type :mov-objects
                                   :parent-id (:parent-id shape)
                                   :shapes [(:id shape)]
                                   :index index-after
                                   :ignore-touched true
                                   :allow-altering-copies true}))
      (update :undo-changes conj (make-change
                                  container
                                  {:type :mov-objects
                                   :parent-id (:parent-id shape)
                                   :shapes [(:id shape)]
                                   :index index-before
                                   :ignore-touched true
                                   :allow-altering-copies true}))
      (pcb/apply-changes-local)))

(defn change-touched
  "Update the touched groups of the dest shape: clear them (`reset-touched?`,
  keeping the swap with `keep-swap?`), add those of the origin shape
  (`copy-touched?`) or leave them as they are."
  [changes dest-shape origin-shape container
   {:keys [reset-touched? keep-swap? copy-touched?] :as options}]
  (if (nil? (:shape-ref dest-shape))
    changes
    (do
      (shape-log :info (:id dest-shape) container
                 :msg (str "CHANGE-TOUCHED "
                           (if (cfh/page? container) "[P " "[C ")
                           (pretty-uuid (:id container)) "] "
                           (:name dest-shape)
                           " "
                           (pretty-uuid (:id dest-shape)))
                 :options options)
      (let [new-touched (cond
                          (and reset-touched? keep-swap? (ctk/swapped? dest-shape))
                          #{:swap-group}

                          reset-touched?
                          nil

                          copy-touched?
                          (if (:remote-synced origin-shape)
                            nil
                            (set/union
                             (:touched dest-shape)
                             (:touched origin-shape)))

                          :else
                          (:touched dest-shape))]

        (-> changes
            (update :redo-changes conj (make-change
                                        container
                                        {:type :mod-obj
                                         :id (:id dest-shape)
                                         :operations
                                         [{:type :set-touched
                                           :touched new-touched}]}))
            (update :undo-changes conj (make-change
                                        container
                                        {:type :mod-obj
                                         :id (:id dest-shape)
                                         :operations
                                         [{:type :set-touched
                                           :touched (:touched dest-shape)}]}))
            (pcb/apply-changes-local))))))

(defn- change-remote-synced
  [changes shape container remote-synced?]
  (if (nil? (:shape-ref shape))
    changes
    (do
      (shape-log :info (:id shape) container
                 :msg (str "CHANGE-REMOTE-SYNCED? "
                           (if (cfh/page? container) "[P " "[C ")
                           (pretty-uuid (:id container)) "] "
                           (:name shape)
                           " "
                           (pretty-uuid (:id shape)))
                 :remote-synced remote-synced?)
      (-> changes
          (update :redo-changes conj (make-change
                                      container
                                      {:type :mod-obj
                                       :id (:id shape)
                                       :operations
                                       [{:type :set-remote-synced
                                         :remote-synced remote-synced?}]}))
          (update :undo-changes conj (make-change
                                      container
                                      {:type :mod-obj
                                       :id (:id shape)
                                       :operations
                                       [{:type :set-remote-synced
                                         :remote-synced (:remote-synced shape)}]}))
          (pcb/apply-changes-local)))))

(defn- update-tokens
  "Token synchronization algorithm. Copy the applied tokens that have changed
   in the origin shape to the dest shape (applying or removing as necessary).

   Only the given token attributes are synced."
  [changes container dest-shape orig-shape token-attrs]
  (let [orig-tokens  (get orig-shape :applied-tokens {})
        dest-tokens  (get dest-shape :applied-tokens {})
        dest-tokens' (reduce (fn [dest-tokens' token-attr]
                               (let [orig-token (get orig-tokens token-attr)
                                     dest-token (get dest-tokens token-attr)]
                                 (if (= orig-token dest-token)
                                   dest-tokens'
                                   (if (nil? orig-token)
                                     (dissoc dest-tokens' token-attr)
                                     (assoc dest-tokens' token-attr orig-token)))))
                             dest-tokens
                             token-attrs)]
    (if (= dest-tokens dest-tokens')
      changes
      (-> changes
          (update :redo-changes conj (make-change
                                      container
                                      {:type :mod-obj
                                       :id (:id dest-shape)
                                       :operations [{:type :set
                                                     :attr :applied-tokens
                                                     :val dest-tokens'
                                                     :ignore-touched true}]}))
          (update :undo-changes conj (make-change
                                      container
                                      {:type :mod-obj
                                       :id (:id dest-shape)
                                       :operations [{:type :set
                                                     :attr :applied-tokens
                                                     :val dest-tokens
                                                     :ignore-touched true}]}))
          (pcb/apply-changes-local)))))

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
  or remove when neither shape applies tokens."
  [changes container dest-shape origin-shape touched omit-touched? valid-attrs]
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
        (update-tokens container dest-shape origin-shape applied-tokens)))))

(defn add-update-attr-changes
  "Add to `changes` the operations of `attr-operations` on `dest-shape`, and
  the update of its parents."
  [changes dest-shape container roperations uoperations]
  (let [all-parents (cfh/get-parent-ids (:objects container)
                                        (:id dest-shape))]
    (-> changes
        (update :redo-changes conj (make-change
                                    container
                                    {:type :mod-obj
                                     :id (:id dest-shape)
                                     :operations roperations}))
        (update :redo-changes conj (make-change
                                    container
                                    {:type :reg-objects
                                     :shapes all-parents}))
        ;; undone as the shape first, then its parents
        (update :undo-changes conj (make-change
                                    container
                                    {:type :reg-objects
                                     :shapes all-parents}))
        (update :undo-changes conj (make-change
                                    container
                                    {:type :mod-obj
                                     :id (:id dest-shape)
                                     :operations (vec uoperations)}))
        (pcb/apply-changes-local))))


(defn text-content-with-overrides
  "The content of a text that takes the overrides `groups` (text override
   groups, see `txt/text-overrides`) from `own-content` and everything else
   from `source-content`."
  [own-content source-content groups]
  (if (empty? groups)
    source-content
    (txt/merge-overrides own-content source-content groups)))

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
    (pcb/update-shapes changes [(:id dest-shape)] ctk/unhead-shape {:ignore-touched true})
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
   copy attributes into `dest-shape`. For each of `updatable-attrs`,
   `attr-ops` gives the `[attr value]` pairs to set, in order: none to
   leave it alone, and possibly some derived attributes before it."
  [dest-shape attr-ops]
  (reduce (fn [operations attr]
            (reduce (fn [[roperations uoperations] [attr value]]
                      (add-update-attr-operations attr dest-shape roperations uoperations value))
                    operations
                    (attr-ops attr)))
          [[] '()]
          updatable-attrs))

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
             (not (attr-equal? :position-data origin-shape dest-shape))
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

        skip?
        (or (attr-equal? attr origin-shape dest-shape)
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
            (text-content-with-overrides (:content dest-shape)
                                         (:content origin-shape)
                                         (txt/text-overrides touched))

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
      (or skip? (= attr-val (get dest-shape attr)))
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
                       (if (cfh/page? container) "[P " "[C ")
                       (pretty-uuid (:id container)) "] "
                       (:name dest-shape)
                       " "
                       (pretty-uuid (:id dest-shape))))

  (let [;; To synchronize geometry attributes we need to make a prior
        ;; operation, because coordinates are absolute, but we need to
        ;; sync only the position relative to the origin of the component.
        ;; We solve this by moving the origin shape so it is aligned with
        ;; the dest root before syncing.
        ;; In case of subinstances, the comparison is always done with the
        ;; near component, because this is that we are syncing with.
        origin-shape (reposition-shape origin-shape origin-root dest-root)
        touched      (get dest-shape :touched #{})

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

        [roperations uoperations]
        (attr-operations dest-shape
                         #(sync-attr-operations dest-shape origin-shape touched omit-touched? synced-type %))

        [roperations uoperations]
        (reset-stale-position-data roperations uoperations dest-shape)]

    (cond-> changes
      (seq roperations)
      (add-update-attr-changes dest-shape container roperations uoperations)
      :always
      (check-detached-main dest-shape origin-shape)
      :always
      (check-swapped-main dest-shape origin-shape)
      :always
      (generate-update-tokens container dest-shape origin-shape touched omit-touched? nil))))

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

(defn- get-flex-child-main
  "The near-main child that owns this copy child's flex-item attrs.
  Both ordinary and swapped copies keep the position in shape-ref."
  [main-container main-component child-copy]
  (ctn/get-shape main-container (:shape-ref child-copy)))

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

        placement  (reduce (fn [attrs attr]
                             (let [value (get placed attr)]
                               (if (and (untouched? attr)
                                        (not= value (get shape-inst attr)))
                                 (assoc attrs attr value)
                                 attrs)))
                           {}
                           placement-attrs)

        position   (fn [shape]
                     (gpt/point (dm/get-in shape [:selrect :x])
                                (dm/get-in shape [:selrect :y])))
        delta      (gpt/subtract (position placed) (position shape-inst))
        move?      (and (untouched? :x)
                        (not layout-placed?)
                        (not (gpt/almost-zero? delta)))
        orient     (when (untouched? :rotation)
                     (orient-like shape-inst placed (gsh/shape->center shape-inst)))]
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

(defn- update-swapped-placement
  "Synchronizes a swapped copy head with the main shape it replaces, in the
  attributes that place it in its parent."
  [changes shape-inst shape-main root-inst root-main container]
  (let [objects (:objects container)]
    (generate-take-placement changes
                             shape-inst
                             (reposition-shape shape-main root-main root-inst)
                             objects
                             (and (ctsl/any-layout-immediate-child? objects shape-inst)
                                  (not (ctsl/position-absolute? shape-inst))))))

(defn- update-flex-child-copy-attrs
  "Synchronizes the attributes inside the flex-child items (main->copy)"
  [changes shape-main shape-copy main-container main-component copy-container omit-touched?]

  (let [new-changes
        (-> (pcb/empty-changes)
            (pcb/with-container copy-container)
            (pcb/with-objects (:objects copy-container))

            ;; The layout-item-sizing needs to be update when the parent is auto or fix
            (pcb/update-shapes
             [(:id shape-copy)]
             (fn [shape-copy]
               (cond-> shape-copy
                 (contains? #{:auto :fix} (:layout-item-h-sizing shape-main))
                 (propagate-attrs shape-main #{:layout-item-h-sizing} omit-touched?)

                 (contains? #{:auto :fix} (:layout-item-v-sizing shape-main))
                 (propagate-attrs shape-main #{:layout-item-v-sizing} omit-touched?)))
             {:ignore-touched true})

            ;; Update the child flex properties from the parent
            (pcb/update-shapes
             (:shapes shape-copy)
             (fn [child-copy]
               (if-let [child-main (get-flex-child-main main-container main-component child-copy)]
                 (propagate-attrs child-copy child-main flex-child-attrs omit-touched?)
                 child-copy))
             {:ignore-touched true}))]
    (pcb/concat-changes changes new-changes)))

(defn- update-flex-child-main-attrs
  "Synchronizes the attributes inside the flex-child items (copy->main)"
  [changes shape-main shape-copy main-container copy-container omit-touched?]
  (let [new-changes
        (-> (pcb/empty-changes)
            (pcb/with-page main-container)
            (pcb/with-objects (:objects main-container))

            ;; The layout-item-sizing needs to be update when the parent is auto or fix
            (pcb/update-shapes
             [(:id shape-main)]
             (fn [shape-main]
               (cond-> shape-main
                 (contains? #{:auto :fix} (:layout-item-h-sizing shape-copy))
                 (propagate-attrs shape-copy #{:layout-item-h-sizing} omit-touched?)

                 (contains? #{:auto :fix} (:layout-item-v-sizing shape-copy))
                 (propagate-attrs shape-copy #{:layout-item-v-sizing} omit-touched?)))
             {:ignore-touched true})

            ;; Updates the children properties from the parent
            (pcb/update-shapes
             (:shapes shape-main)
             (fn [child-main]
               (let [child-copy (ctf/get-shape-in-copy copy-container child-main shape-copy)]
                 (-> child-main
                     (propagate-attrs child-copy flex-child-attrs omit-touched?))))
             {:ignore-touched true}))]
    (pcb/concat-changes changes new-changes)))

(defn- update-grid-copy-attrs
  "Synchronizes the `layout-grid-cells` property from the main shape to the copies"
  [changes shape-copy-id shape-main main-container main-component omit-touched?]
  (-> changes
      (pcb/apply-changes-local)
      (pcb/update-shapes
       [shape-copy-id]
       (fn [shape-copy objects]
         (let [ids-map
               (into {}
                     (comp
                      (map #(get objects %))
                      (keep
                       (fn [copy-shape]
                         (let [main-shape (ctf/get-ref-shape main-container main-component copy-shape)]
                           [(:id main-shape) (:id copy-shape)]))))
                     (:shapes shape-copy))

               remove-orphan-cells
               (fn [cells {:keys [shapes]}]
                 (let [child? (set shapes)]
                   (-> cells
                       (update-vals
                        (fn [cell]
                          (update cell :shapes #(filterv child? %)))))))
               ;; Take cells from main and remap the shapes to assign it to the copy
               copy-cells (-> shape-copy :layout-grid-cells (remove-orphan-cells shape-copy))
               main-cells (-> shape-main (ctsl/remap-grid-cells ids-map) :layout-grid-cells)]
           (-> shape-copy
               (assoc :layout-grid-cells
                      (ctsl/merge-cells main-cells copy-cells omit-touched?))
               (ctsl/assign-cells objects))))
       {:ignore-touched true :with-objects? true})))

(defn- update-grid-main-attrs
  "Synchronizes the `layout-grid-cells` property from the copy to the main shape"
  [changes shape-main shape-copy main-container copy-container _omit-touched?]
  (let [ids-map
        (into {}
              (comp
               (map #(dm/get-in main-container [:objects %]))
               (keep
                (fn [main-shape]
                  (let [copy-shape (ctf/get-shape-in-copy copy-container main-shape shape-copy)]
                    [(:id copy-shape) (:id main-shape)]))))
              (:shapes shape-main))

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

(defn reposition-shape
  "Expresses the shape (belonging to the origin-root instance) in the frame of the
  dest-root instance, making the geometry of both instances directly comparable —
  and copyable.

  If the dest root's geometry is NOT overridden (touched), the instance follows
  the origin's transformation verbatim (including rotation and flips), so a
  translation by the roots' (untransformed) position delta suffices — position is
  free per-instance placement.

  If the dest root's geometry IS overridden (e.g. the user rotated the copy as a
  whole), the instance keeps its own placement transform, so the origin shape is
  additionally transformed by the roots' relative transformation (rotation /
  flips) around the dest root center — geometric changes then land expressed in
  the dest instance's own frame instead of wiping its placement."
  [shape origin-root dest-root]
  (let [shape-pos        (fn [shape]
                           (gpt/point (dm/get-in shape [:selrect :x])
                                      (dm/get-in shape [:selrect :y])))

        origin-root-pos  (shape-pos origin-root)
        dest-root-pos    (shape-pos dest-root)
        delta            (gpt/subtract dest-root-pos origin-root-pos)

        shape            (gsh/move shape delta)]
    (if-not (ctk/touched-group? dest-root :geometry-group)
      shape
      (let [origin-transform (d/nilv (:transform origin-root) (gmt/matrix))
            dest-transform   (d/nilv (:transform dest-root) (gmt/matrix))
            rel-transform    (gmt/multiply dest-transform (gmt/inverse origin-transform))]
        (if ^boolean (gmt/unit? rel-transform)
          shape
          ;; The roots differ in rotation/flips: rotate the whole (already moved)
          ;; shape around the dest root center by the roots' relative transform.
          ;; The :rotation attribute delta is fed through the :modifiers path so
          ;; apply-transform keeps it consistent with the resulting matrix.
          (let [center       (grc/rect->center (:selrect dest-root))
                rel-rotation (mod (- (d/nilv (:rotation dest-root) 0)
                                     (d/nilv (:rotation origin-root) 0))
                                  360)]
            (-> shape
                (assoc-in [:modifiers :rotation] rel-rotation)
                (gsh/apply-transform (gmt/transform-in center rel-transform))
                (dissoc :modifiers))))))))

(defn- make-change
  [container change]
  (if (cfh/page? container)
    (assoc change :page-id (:id container))
    (assoc change :component-id (:id container))))

(defn orient-like
  "A function that turns each shape of the subtree of `head` around `center`,
  so that `head` takes the flips and then the rotation of `target`; nil when
  they already agree."
  [head target center]
  (let [flip-x? (not= (true? (:flip-x head)) (true? (:flip-x target)))
        flip-y? (not= (true? (:flip-y head)) (true? (:flip-y target)))
        flip    (when (or flip-x? flip-y?)
                  (ctm/resize-modifiers (gpt/point (if flip-x? -1 1) (if flip-y? -1 1)) center))
        head'   (cond-> head (some? flip) (gsh/transform-shape flip))
        angle   (- (d/nilv (:rotation target) 0) (d/nilv (:rotation head') 0))
        rotate? (not (mth/close? (mod angle 360) 0 0.01))
        angle   (if (> angle 180) (- angle 360) angle)]
    (when (or (some? flip) rotate?)
      (fn [shape]
        (cond-> shape
          (some? flip)
          (gsh/transform-shape flip)

          rotate?
          (as-> shape (gsh/transform-shape shape (ctm/rotation-modifiers shape center angle))))))))

(defn- maybe-sync
  [c enabled? done? f]
  (if (and enabled? (not (done? c)))
    (f c)
    c))

(defn generate-sync-file-changes
  ([changes undo-group asset-type file-id asset-id library-id libraries current-file-id]
   (generate-sync-file-changes changes undo-group asset-type file-id asset-id library-id libraries current-file-id false))
  ([changes undo-group asset-type file-id asset-id library-id libraries current-file-id early-return?]
   (let [sync-components?   (or (nil? asset-type) (= asset-type :components))
         sync-colors?       (or (nil? asset-type) (= asset-type :colors))
         sync-typographies? (or (nil? asset-type) (= asset-type :typographies))
         done?              (fn [c] (and early-return? (seq (:redo-changes c))))]
     (-> (pcb/set-undo-group changes undo-group)
         (maybe-sync sync-components? done? #(generate-sync-file % file-id :components asset-id library-id libraries current-file-id early-return?))
         (maybe-sync sync-colors? done? #(generate-sync-file % file-id :colors asset-id library-id libraries current-file-id early-return?))
         (maybe-sync sync-typographies? done? #(generate-sync-file % file-id :typographies asset-id library-id libraries current-file-id early-return?))))))


(def ^:private max-main-propagation-depth
  "Maximum number of nested mains the propagation of a main edit climbs through."
  8)

(defn- changed-component-ids
  "Ids of the components whose main `changes` modify, checked against the
  file `data` as it was before the changes."
  [data changes]
  (into #{} (mapcat (partial cfc/components-changed data)) changes))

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
          (let [[changes data ids]
                (reduce (fn [[changes data next-ids] component-id]
                          (let [libraries (assoc libraries file-id (assoc file :data data))
                                sync      (generate-sync-file-changes (pcb/empty-changes nil)
                                                                      nil
                                                                      :components
                                                                      file-id
                                                                      component-id
                                                                      file-id
                                                                      libraries
                                                                      file-id)
                                sync-redo (:redo-changes sync)]
                            (if (seq sync-redo)
                              [(pcb/concat-changes changes sync)
                               (cfc/process-changes data sync-redo false)
                               (into next-ids (changed-component-ids data sync-redo))]
                              [changes data next-ids])))
                        [changes data #{}]
                        ids)]
            (recur changes data ids (inc depth))))))))

(defn generate-reset-component
  "Reset the copy head to its near main. A swapped head turns back into the
  component of the main shape it refers to, keeping its id."
  [changes file-full libraries container id]
  (-> changes
      (pcb/with-container container)
      (pcb/with-objects (:objects container))
      (generate-sync-shape-direct file-full libraries container id true)))
