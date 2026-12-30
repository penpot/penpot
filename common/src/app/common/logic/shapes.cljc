;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.logic.shapes
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.shapes-helpers :as cfsh]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.flex-layout :as flex]
   [app.common.geom.shapes.grid-layout :as grid]
   [app.common.logic.variant-properties :as clvp]
   [app.common.math :as mth]
   [app.common.types.component :as ctk]
   [app.common.types.container :as ctn]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.shape.radius :as ctsr]
   [app.common.types.shape.token :as ctst]
   [app.common.types.text :as ctt]
   [app.common.types.token :as cto]
   [app.common.uuid :as uuid]
   [clojure.set :as set]))

(def text-typography-style-attrs (set ctt/text-typography-attrs))

(defn- relative-position
  "Position of `shape` on `axis` (`:x` or `:y`) relative to its parent board,
  the one the position tokens give. `points` gives the points of a shape
  (by default its own)."
  ([objects shape axis]
   (relative-position objects shape axis :points))
  ([objects shape axis points]
   (let [bbox  (-> (points shape) grc/points->rect)
         frame (cfh/get-parent-frame objects shape)
         fbox  (some-> (points frame) grc/points->rect)]
     (- (get bbox axis) (get (or fbox frame) axis 0)))))

(defn- generate-unapply-tokens
  "When updating attributes that have a token applied, we must unapply it, because the value
  of the attribute now has been given directly, and does not come from the token.
  When applying a typography asset style we also unapply any typographic tokens."
  [changes objects changed-sub-attr changed-item-index]
  (let [new-objects     (pcb/get-objects changes)
        mod-obj-changes (->> (:redo-changes changes)
                             (filter #(= (:type %) :mod-obj)))

        ;; The points the changes set, which the objects of the builder lack
        ;; when it skips applying them locally
        new-points
        (into {}
              (for [change mod-obj-changes
                    op     (:operations change)
                    :when  (and (= :set (:type op)) (= :points (:attr op)))]
                [(:id change) (:val op)]))

        points-after
        (fn [shape]
          (get new-points (:id shape) (:points shape)))

        text-changed-attrs
        (fn [shape]
          (let [new-shape (get new-objects (:id shape))
                attrs     (ctt/get-diff-attrs (:content shape) (:content new-shape))

                attrs     (cond-> attrs
                            ;; Unapply token when applying typography asset style
                            (seq (set/intersection text-typography-style-attrs attrs))
                            (into cto/typography-keys)

                            ;; Unapply font-weight when changing the font-family attribute
                            (and (:font-id attrs) (ctst/font-weight-applied? shape))
                            (conj :font-weight))]
            (apply set/union (map cto/shape-attr->token-attrs attrs))))

        check-attr
        (fn [shape changes attr]
          (let [shape-id    (dm/get-prop shape :id)
                tokens      (get shape :applied-tokens {})
                ;; Fill and stroke tokens only ever live on the first item of
                ;; the collection, so editing a later item or reordering items
                ;; while the first one stays in place must not unapply them.
                later-item? (and (contains? #{:fills :strokes} attr)
                                 (if (some? changed-item-index)
                                   (not (zero? changed-item-index))
                                   (= (first (get shape attr))
                                      (first (get (get new-objects shape-id) attr)))))
                ;; Position tokens are relative to the parent board
                same-place? (and (contains? #{:x :y} attr)
                                 (if (contains? new-points shape-id)
                                   (mth/close? (relative-position objects shape attr)
                                               (relative-position objects shape attr points-after))
                                   (when-let [new-shape (get new-objects shape-id)]
                                     (mth/close? (relative-position objects shape attr)
                                                 (relative-position new-objects new-shape attr)))))
                ;; a radius token names a corner as the shape shows it
                attr        (cond->> attr
                              (contains? #{:r1 :r2 :r3 :r4} attr) (ctsr/shown-corner shape))
                token-attrs (when-not (or later-item? same-place?)
                              (if (and (cfh/text-shape? shape) (= attr :content))
                                (text-changed-attrs shape)
                                (cto/shape-attr->token-attrs attr changed-sub-attr)))]

            (if (some #(contains? tokens %) token-attrs)
              (pcb/update-shapes changes [shape-id] #(cto/unapply-tokens-from-shape % token-attrs))
              changes)))

        check-shape
        (fn [changes mod-obj-change]
          (let [shape (get objects (:id mod-obj-change))
                attrs (into []
                            (comp (filter #(= (:type %) :set))
                                  (map :attr))
                            (:operations mod-obj-change))]
            (reduce (partial check-attr shape)
                    changes
                    attrs)))]

    (reduce check-shape changes mod-obj-changes)))

(defn touch-text-typography
  "Applying a typography authors every unit it sets, even equal values.
   Merely editing text content keeps the ordinary changed-unit rule."
  [shape]
  (if (and (= :text (:type shape)) (ctk/in-component-copy? shape))
    (-> shape
        (update :touched (fnil into #{})
                #{:content-group :text-content-typography :text-content-family
                  :text-content-weight :text-content-size :text-content-line-height
                  :text-content-spacing :text-content-case})
        (dissoc :remote-synced))
    shape))

(defn generate-update-shapes
  [changes ids update-fn objects {:keys [attrs changed-sub-attr changed-item-index ignore-tree ignore-touched with-objects? translation? skip-grid-reassignment? skip-validation? extra-context derived?]}]
  (let [redo-count (count (:redo-changes changes))
        before    (or objects (pcb/lookup-objects changes))
        changes   (reduce
                   (fn [changes id]
                     ;; a shape the transform leaves untouched changes only
                     ;; as a consequence of it: no attribute touches
                     (let [ignore (or (true? (get ignore-tree id)) ignore-touched)
                           opts {:attrs attrs
                                 :ignore-geometry? (get ignore-tree id)
                                 ;; the radius tokens a flip moves with their
                                 ;; corners are no override
                                 :ignore-touched (if (and (not ignore) (contains? attrs :applied-tokens))
                                                   #{:applied-tokens}
                                                   ignore)
                                 :with-objects? with-objects?
                                 :derived? derived?}]
                       (pcb/update-shapes changes [id] update-fn (d/without-nils opts))))
                   (cond-> changes
                     (some? objects) (pcb/with-objects objects))
                   ids)
        ;; Translation keeps cell assignments; direction changes reflow them
        ;; explicitly.
        grid-ids (when-not (or translation? skip-grid-reassignment?)
                   (->> ids (filter (partial ctl/grid-layout? objects))))
        hidden-grid-ids
        (when-not (or translation? skip-grid-reassignment?)
          (let [after (pcb/lookup-objects changes)]
            (into (d/ordered-set)
                  (keep (fn [id]
                          (let [old (get before id)
                                new (get after id)
                                parent-id (:parent-id new)]
                            (when (and (not= (boolean (:hidden old)) (boolean (:hidden new)))
                                       (ctl/grid-layout? after parent-id))
                              parent-id))))
                  ids)))
        changes (cond-> changes
                  (seq grid-ids)
                  (as-> changes
                        ;; a grid the update does not touch reassigns its cells as a consequence
                        (reduce (fn [changes id]
                                  (pcb/update-shapes changes [id] ctl/assign-cell-positions
                                                     {:with-objects? true
                                                      :ignore-touched (boolean (or (true? (get ignore-tree id)) ignore-touched))}))
                                changes grid-ids)
                    (pcb/reorder-grid-children changes ids))

                  (seq hidden-grid-ids)
                  (-> (pcb/update-shapes hidden-grid-ids ctl/assign-cells
                                         {:with-objects? true :ignore-touched true})
                      (pcb/reorder-grid-children hidden-grid-ids))

                  (not (true? ignore-touched))
                  (generate-unapply-tokens objects changed-sub-attr changed-item-index))

        ;; Only validate changes on a page (not on a component container)
        page-id (when (pcb/has-page-id? changes)
                  (pcb/get-page-id changes))

        ;; Only validate when the update actually produced changes: an
        ;; otherwise no-op update would add a commit of its own.
        changed? (> (count (:redo-changes changes)) redo-count)

        ;; skip-validation? is for updates that can't break the references
        ;; between components (e.g. geometry only). The validation covers
        ;; the whole instance, so it could stop on copies that other
        ;; changes have not synced yet. Computing the instance roots is only
        ;; worth it when the validation is going to run.
        modified-components (when (and changed? page-id (not skip-validation?))
                              (ctn/get-all-instance-roots objects ids))

        changes (if (seq modified-components)
                  (pcb/validate-shapes changes
                                       page-id
                                       modified-components
                                       (cond-> (str "generate-update-shapes: " ids " " attrs)
                                         (some? extra-context)
                                         (str " \n  -> from " extra-context)))
                  changes)]
    changes))

(defn- generate-update-shape-flags
  [changes ids objects {:keys [blocked hidden] :as flags}]
  (let [update-fn
        (fn [obj]
          (cond-> obj
            (boolean? blocked) (assoc :blocked blocked)
            (boolean? hidden) (assoc :hidden hidden)))

        ids     (if (boolean? blocked)
                  (into ids (->> ids (mapcat #(cfh/get-children-ids objects %))))
                  ids)]
    (-> changes
        (pcb/update-shapes ids update-fn {:attrs #{:blocked :hidden}}))))

;; Deleting shapes inside a surviving component main transitively removes their
;; copies across all pages. Whole-main and component-swap deletions are excluded.

(defn- mutilates-main?
  "Whether deleting `id` takes a shape out of a component main that survives.
  `deleted-ids` are all the ids the deletion removes from the page."
  [objects deleted-ids id]
  (->> (cfh/get-parent-ids objects id)
       (some (fn [parent-id]
               (let [parent (get objects parent-id)]
                 (and (:main-instance parent)
                      (not (contains? deleted-ids parent-id))))))))

(defn- build-shape-ref-index
  "Index every referencing shape by shape-ref and page."
  [pages-index page-objects]
  (reduce (fn [index page-id]
            (reduce (fn [index shape]
                      (if-let [shape-ref (:shape-ref shape)]
                        (update index shape-ref (fnil conj []) [page-id (:id shape)])
                        index))
                    index
                    (vals (page-objects page-id))))
          {}
          (keys pages-index)))

(defn- collect-copy-deletions
  "Collect dangling copy roots and their subtree ids by page.
  `scheduled` prevents duplicate deletions during transitive traversal."
  [ref-index descendants-of dangling scheduled]
  (loop [dangling  dangling
         scheduled scheduled
         result    {}]
    (if (empty? dangling)
      result
      (let [hits
            (into #{}
                  (comp (mapcat ref-index)
                        (remove (fn [[_ id]] (contains? scheduled id))))
                  dangling)

            ;; Ancestor subtrees already contain nested hits.
            nested
            (into #{}
                  (mapcat (fn [[page-id id]] (descendants-of page-id id)))
                  hits)

            subtrees
            (into []
                  (comp (remove (fn [[_ id]] (contains? nested id)))
                        (map (fn [[page-id id]]
                               [page-id id (-> (descendants-of page-id id)
                                               (set)
                                               (conj id))])))
                  hits)

            deleted
            (into #{} (mapcat #(nth % 2)) subtrees)]
        (recur deleted
               (into scheduled deleted)
               (reduce (fn [result [page-id root-id ids]]
                         (-> result
                             (update-in [page-id :roots]
                                        (fnil conj (d/ordered-set))
                                        root-id)
                             (update-in [page-id :ids] (fnil into #{}) ids)))
                       result
                       subtrees))))))

(defn- propagated-copy-deletions
  "Collect propagated copy deletions unless component sync owns the operation."
  [objects pages-index page-objects deleted-ids allow-altering-copies]
  (if (or allow-altering-copies (nil? pages-index))
    {}
    (let [dangling (into #{}
                         (filter #(mutilates-main? objects deleted-ids %))
                         deleted-ids)]
      (if (empty? dangling)
        {}
        (collect-copy-deletions (build-shape-ref-index pages-index page-objects)
                                ;; Cache subtrees shared by multiple references.
                                (memoize (fn [page-id id]
                                           (cfh/get-children-ids (page-objects page-id) id)))
                                dangling
                                deleted-ids)))))

(declare generate-delete-shapes)

(defn- generate-copy-deletions
  "Delete propagated copy roots through each page's normal deletion workflow."
  [changes data page pages-index copy-deletions]
  (reduce-kv (fn [changes pid {:keys [roots]}]
               (let [options     {:ignore-touched true
                                  :allow-altering-copies true}
                     target-page (if (= pid (:id page))
                                   page
                                   (get pages-index pid))]
                 (if (= pid (:id page))
                   (second (generate-delete-shapes changes roots options))
                   (let [[_ target-changes]
                         (generate-delete-shapes (pcb/empty-changes nil pid)
                                                 data
                                                 target-page
                                                 (:objects target-page)
                                                 roots
                                                 options)]
                     (pcb/concat-changes-without-local changes target-changes)))))
             changes
             copy-deletions))

(defn- groups-losing-mask
  "The masked groups whose mask, their first child, is among `ids`."
  [objects ids]
  (into #{}
        (keep (fn [id]
                (let [parent (get objects (:parent-id (get objects id)))]
                  (when (and (:masked-group parent)
                             (= id (first (:shapes parent))))
                    (:id parent)))))
        ids))

(defn generate-delete-shapes
  ([changes file page objects ids options]
   (generate-delete-shapes (-> changes
                               (pcb/with-page page)
                               (pcb/with-objects objects)
                               (pcb/with-library-data file))
                           ids
                           options))
  ([changes ids {:keys [ignore-touched
                        allow-altering-copies
                        ;; We will delete the shapes and its descendants.
                        ;; ignore-children-fn is used to ignore some descendants
                        ;; on the deletion process. It should receive a shape id
                        ;; and return a boolean
                        ignore-children-fn
                        ignore-mask
                        ignore-flows-for]
                 :or {ignore-children-fn (constantly false)
                      ignore-mask false
                      ignore-flows-for #{}}}]
   (let [objects (pcb/get-objects changes)
         data    (pcb/get-library-data changes)
         page-id (pcb/get-page-id changes)
         page    (if (pcb/has-page? changes)
                   (pcb/get-page changes)
                   (ctpl/get-page data page-id))
         ids     (cfh/clean-loops objects ids)

         in-component-copy?
         (fn [shape-id]
           ;; Look for shapes that are inside a component copy, but are
           ;; not the root. In this case, they must not be deleted,
           ;; but hidden (to be able to recover them more easily).
           ;; If we want to specifically allow altering the copies, this is
           ;; a special case, like a component swap, in which case we want
           ;; to delete the old shape
           (let [shape (get objects shape-id)]
             (and (ctn/has-any-copy-parent? objects shape)
                  (not allow-altering-copies))))

         [ids-to-delete ids-to-hide]
         (loop [ids-seq       (seq ids)
                ids-to-delete []
                ids-to-hide   []]
           (let [id (first ids-seq)]
             (if (nil? id)
               [ids-to-delete ids-to-hide]
               (if (in-component-copy? id)
                 (recur (rest ids-seq)
                        ids-to-delete
                        (conj ids-to-hide id))
                 (recur (rest ids-seq)
                        (conj ids-to-delete id)
                        ids-to-hide)))))

         lookup  (d/getf objects)

         ;; a group whose mask is deleted becomes a plain group
         groups-to-unmask
         (when-not ignore-mask
           (groups-losing-mask objects ids-to-delete))

         id-to-delete? (set ids-to-delete)

         interacting-shapes
         (into []
               (filter (fn [shape]
                         ;; If any of the deleted shapes is the destination of
                         ;; some interaction, this must be deleted, too.
                         (let [interactions (:interactions shape)]
                           (some #(and (ctsi/has-destination %)
                                       (id-to-delete? (:destination %)))
                                 interactions))))
               (vals objects))

         all-parents
         (reduce (fn [res id]
                   ;; All parents of any deleted shape must be resized.
                   (into res (cfh/get-parent-ids objects id)))
                 (d/ordered-set)
                 (concat ids-to-delete ids-to-hide))

         ;; Descendants of deleted shapes must be also deleted,
         ;; except the ignored ones by the function ignore-children-fn
         descendants-to-delete
         (->> ids-to-delete
              (reduce (fn [res id]
                        (into res (cfh/get-children-ids
                                   objects
                                   id
                                   {:ignore-children-fn ignore-children-fn})))
                      [])
              (reverse)
              (into (d/ordered-set)))

         find-all-empty-parents
         (fn recursive-find-empty-parents [empty-parents]
           (let [all-ids   (into empty-parents ids-to-delete)
                 contains? (partial contains? all-ids)
                 xform     (comp (map lookup)
                                 (filter #(or (cfh/group-shape? %) (cfh/bool-shape? %) (ctk/is-variant-container? %)))
                                 (remove #(->> (:shapes %) (remove contains?) seq))
                                 (map :id))
                 parents   (into #{} xform all-parents)]
             (if (= empty-parents parents)
               empty-parents
               (recursive-find-empty-parents parents))))

         empty-parents
         ;; Any parent whose children are all deleted, must be deleted too.
         ;; If we want to specifically allow altering the copies, this is a special case,
         ;; for example during a component swap. in this case we are replacing a shape by
         ;; other one, so must not delete empty parents.
         (if-not allow-altering-copies
           (into (d/ordered-set) (find-all-empty-parents #{}))
           #{})

         components-to-delete
         (reduce (fn [components id]
                   (let [shape (get objects id)]
                     (if (and (= (:component-file shape) (:id data)) ;; Main instances should exist only in local file
                              (:main-instance shape))                ;; but check anyway
                       (conj components (:component-id shape))
                       components)))
                 []
                 (into ids-to-delete descendants-to-delete))

         ;; Empty main parents also leave their copies dangling.
         all-deleted-ids
         (-> (set ids-to-delete)
             (into descendants-to-delete)
             (into empty-parents))

         changes
         (reduce (fn [changes [id flow]]
                   (if (and (contains? all-deleted-ids (:starting-frame flow))
                            (not (contains? ignore-flows-for (:starting-frame flow))))
                     (-> changes
                         (pcb/with-page page)
                         (pcb/set-flow id nil))
                     changes))
                 changes
                 (:flows page))

         pages-index
         (when data
           (or (:pages-index data)
               (dm/get-in data [:data :pages-index])))

         page-objects
         (fn [id]
           (if (= id (:id page))
             objects
             (dm/get-in pages-index [id :objects])))

         copy-deletions
         (propagated-copy-deletions objects pages-index page-objects
                                    all-deleted-ids allow-altering-copies)

         ;; Propagated copy deletions supersede hiding the same shapes.
         ids-to-hide
         (if-let [deleted (seq (get-in copy-deletions [(:id page) :ids]))]
           (into [] (remove (set deleted)) ids-to-hide)
           ids-to-hide)

         guides-to-delete
         (->> (:guides page)
              (vals)
              (filter #(id-to-delete? (:frame-id %)))
              (map :id))

         changes (reduce (fn [changes guide-id]
                           (-> changes
                               (pcb/with-page page)
                               (pcb/set-guide guide-id nil)))
                         changes
                         guides-to-delete)

         changes (reduce (fn [changes component-id]
                           ;; It's important to delete the component before the main instance, because we
                           ;; need to store the instance position if we want to restore it later.
                           (pcb/delete-component changes component-id (:id page)))
                         changes
                         components-to-delete)

         changes (-> changes
                     (generate-update-shape-flags ids-to-hide objects {:hidden true})
                     (pcb/remove-objects descendants-to-delete {:ignore-touched true})
                     (pcb/remove-objects ids-to-delete {:ignore-touched ignore-touched})
                     (pcb/remove-objects empty-parents)
                     (generate-copy-deletions data page pages-index copy-deletions)
                     (pcb/update-shapes all-parents
                                        (fn [shape objects]
                                          (if (ctl/grid-layout? shape)
                                            (ctl/assign-cell-positions shape objects)
                                            shape))
                                        {:ignore-touched true :with-objects? true})
                     (pcb/resize-parents all-parents)
                     ;; a copy's group unmasked as its main's is no override
                     (pcb/update-shapes groups-to-unmask
                                        (fn [shape]
                                          (assoc shape :masked-group false))
                                        {:ignore-touched (boolean ignore-touched)})
                     (pcb/update-shapes (map :id interacting-shapes)
                                        (fn [shape]
                                          (d/update-when shape :interactions
                                                         (fn [interactions]
                                                           (into []
                                                                 (remove #(and (ctsi/has-destination %)
                                                                               (id-to-delete? (:destination %))))
                                                                 interactions))))))

         modified-components (ctn/get-all-instance-roots objects all-deleted-ids)

         ;; There is no need to validate deleted objects. Probably also no need to validate hidden or unmasked objects,
         ;; but we may think of it

         changes (if (seq modified-components)
                   (pcb/validate-shapes changes
                                        page-id
                                        modified-components
                                        (str "generate-delete-shapes: " ids))
                   changes)]

     [all-parents changes])))


(defn- find-empty-variant-containers
  [objects excluded-parent-id ids parent-ids]
  (let [ids (set ids)]
    (reduce (fn [to-delete candidate-id]
              (let [parent (get objects candidate-id)]
                (if (and (ctk/is-variant-container? parent)
                         (empty? (remove ids (:shapes parent))))
                  (conj to-delete (:id parent))
                  to-delete)))
            #{}
            (remove #(= % excluded-parent-id) parent-ids))))

(defn- generate-relocate-valid
  [changes parent-id to-index ids {:keys [cell ignore-parents?]}]
  (let [objects     (pcb/get-objects changes)
        ids         (cfh/order-by-indexed-shapes objects ids)
        shapes      (map (d/getf objects) ids)
        parent      (get objects parent-id)
        all-parents (into #{parent-id} (map #(cfh/get-parent-id objects %)) ids)
        parents     (if ignore-parents? #{parent-id} all-parents)
        old-parents (disj parents parent-id)

        arriving-ids (remove #(= parent-id (cfh/get-parent-id objects %)) ids)

        children-ids (mapcat #(cfh/get-children-ids-with-self objects %) ids)

        child-heads (mapcat #(ctn/get-child-heads objects %) ids)

        child-heads-ids (map :id child-heads)

        variant-shapes (filter ctk/is-variant? shapes)

        groups-to-delete
        (loop [current-id  (first parents)
               to-check    (rest parents)
               removed-id? (set ids)
               result #{}]

          (if-not current-id
            ;; Base case, no next element
            result

            (let [group (get objects current-id)]
              (if (and (not= :frame (:type group))
                       (not= current-id parent-id)
                       (empty? (remove removed-id? (:shapes group))))

                ;; Adds group to the remove and check its parent
                (let [to-check (concat to-check [(cfh/get-parent-id objects current-id)])]
                  (recur (first to-check)
                         (rest to-check)
                         (conj removed-id? current-id)
                         (conj result current-id)))

                ;; otherwise recur
                (recur (first to-check)
                       (rest to-check)
                       removed-id?
                       result)))))

        ;; a group whose mask moves out of it becomes a plain group
        groups-to-unmask
        (disj (groups-losing-mask objects ids) parent-id)

        index-cell-data  (when to-index (ctl/get-cell-by-index parent to-index))
        cell (or cell (and index-cell-data [(:row index-cell-data) (:column index-cell-data)]))


        ;; Parents that are a variant-container that becomes empty
        empty-variant-cont (find-empty-variant-containers objects parent-id ids all-parents)

        ;; Variant containers changed by the move: the ones the variants come
        ;; from (unless they are deleted for being empty) and the one they go
        ;; into. The shapes taken out of a variant are validated by
        ;; generate-make-shapes-no-variant
        variant-cont-to-validate
        (cond-> (into #{}
                      (comp (keep :variant-id)
                            (remove empty-variant-cont))
                      variant-shapes)
          (ctk/is-variant-container? parent)
          (conj parent-id))]

    (if (and (ctk/is-variant-container? parent)
             (not (every? ctk/main-instance? shapes)))
      changes
      (-> changes
          ;; Remove layout-item properties and tokens when moving a shape outside a layout
          (cond-> (not (ctl/any-layout? parent))
            (-> (pcb/update-shapes ids ctl/remove-layout-item-data {:ignore-touched true})
                (pcb/update-shapes ids cto/unapply-layout-item-tokens)))

          ;; Hide in the viewer the boards moved into a board
          (cond-> (and (not= uuid/zero parent-id) (cfh/frame-shape? parent))
            (pcb/update-shapes ids #(cond-> % (cfh/frame-shape? %) (assoc :hide-in-viewer true))))

          ;; Remove component-root property when moving a shape inside a component
          (cond-> (ctn/get-instance-root objects parent)
            (pcb/update-shapes children-ids #(dissoc % :component-root)))

          ;; Add component-root property when moving a component outside a component
          (cond-> (not (ctn/get-instance-root objects parent))
            (pcb/update-shapes child-heads-ids #(assoc % :component-root true)))

          ;; Remove variant info and rename when moving outside a variant-container
          (cond-> (not (ctk/is-variant-container? parent))
            (clvp/generate-make-shapes-no-variant variant-shapes))

          ;; Add variant info and rename when moving into a different variant-container
          (cond-> (ctk/is-variant-container? parent)
            (clvp/generate-make-shapes-variant child-heads parent))

          ;; Move the shapes
          (pcb/change-parent parent-id
                             shapes
                             to-index)

          ;; A move also removes children from their previous layout.
          (pcb/update-shapes (disj all-parents parent-id)
                             (fn [shape objects]
                               (if (ctl/grid-layout? shape)
                                 (ctl/assign-cell-positions shape objects)
                                 shape))
                             {:ignore-touched true :with-objects? true})

          ;; Remove empty groups
          (pcb/remove-objects groups-to-delete)

          ;; Unmask groups whose mask have moved outside
          (pcb/update-shapes groups-to-unmask
                             (fn [shape]
                               (assoc shape :masked-group false)))

          ;; Reset constraints depending on the new parent
          (pcb/update-shapes ids
                             (fn [shape]
                               (let [frame-id    (if (= (:type parent) :frame)
                                                   (:id parent)
                                                   (:frame-id parent))
                                     moved-shape (assoc shape
                                                        :parent-id parent-id
                                                        :frame-id frame-id)]
                                 (assoc shape
                                        :constraints-h (gsh/default-constraints-h moved-shape)
                                        :constraints-v (gsh/default-constraints-v moved-shape))))
                             {:ignore-touched true})

          ;; A hug parent cannot give room to a fill shape that arrives, so
          ;; the shape is fixed and the parent keeps hugging
          (pcb/update-shapes arriving-ids
                             (fn [shape objects]
                               (ctl/fix-child-sizing objects {} shape))
                             {:with-objects? true})

          ;; A hug parent that loses the children that sized it stops hugging
          (pcb/update-shapes old-parents
                             (fn [parent]
                               (cond-> parent
                                 (ctl/change-h-sizing? (:id parent) objects (:shapes parent))
                                 (assoc :layout-item-h-sizing :fix)

                                 (ctl/change-v-sizing? (:id parent) objects (:shapes parent))
                                 (assoc :layout-item-v-sizing :fix))))

          ;; Change the grid cell in a grid layout
          (cond-> (ctl/grid-layout? objects parent-id)
            (-> (pcb/update-shapes
                 [parent-id]
                 (fn [frame objects]
                   (let [[row column] cell]
                     (-> frame
                         ;; Assign the cell when pushing into a specific grid cell
                         (cond-> (some? cell)
                           (-> (ctl/free-cell-shapes ids)
                               (ctl/push-into-cell ids row column)))
                         (ctl/assign-cells objects)
                         (ctl/assign-cell-positions objects))))
                 {:with-objects? true})
                (pcb/reorder-grid-children [parent-id])))

          ;; If parent locked, lock the added shapes
          (cond-> (:blocked parent)
            (pcb/update-shapes ids #(assoc % :blocked true)))

          ;; Resize parent containers that need to
          (pcb/resize-parents parents)

          ;; Remove parents when are a variant-container that becomes empty
          (cond-> (seq empty-variant-cont)
            (#(second (generate-delete-shapes % empty-variant-cont {}))))

          (cond-> (seq variant-cont-to-validate)
            (pcb/validate-shapes (pcb/get-page-id changes)
                                 variant-cont-to-validate
                                 (str "generate-relocate: " (vec ids) " to parent " parent-id)))))))

(defn generate-relocate
  "Move `ids` into `parent-id`, with the changes that keep components,
   variants, layouts and constraints coherent. Shapes whose move
   `cfc/valid-move?` refuses are left out; with none left, `changes` is
   returned as is."
  [changes parent-id to-index ids & {:as options}]
  (let [objects (pcb/get-objects changes)
        ids     (filterv #(cfc/valid-move? objects parent-id %) ids)]
    (if (empty? ids)
      changes
      (generate-relocate-valid changes parent-id to-index ids options))))

(defn- generate-move-shapes-into-frame-valid
  [changes frame-id shapes objects remove-layout-data?]
  (let [parent-id          (dm/get-in objects [frame-id :parent-id])
        ids                (remove #(= % parent-id) shapes)
        to-move            (->> ids
                                (map (d/getf objects))
                                (filter some?))
        new-parent         (get objects frame-id)
        variant-shapes     (filter ctk/is-variant? to-move)
        all-parents        (into #{frame-id} (map #(cfh/get-parent-id objects %)) ids)
        empty-variant-cont (find-empty-variant-containers objects frame-id ids all-parents)]
    (if (empty? to-move)
      changes
      (-> changes
          (cond-> (not (ctk/is-variant-container? new-parent))
            (clvp/generate-make-shapes-no-variant variant-shapes))
          (cfsh/prepare-move-shapes-into-frame frame-id shapes objects remove-layout-data?)
          (cond-> (seq empty-variant-cont)
            (#(second (generate-delete-shapes % empty-variant-cont {}))))))))

(defn generate-move-shapes-into-frame
  "Reparent `shapes` into `frame-id`, stripping variant records when a
   variant main leaves its container. Shapes whose move `cfc/valid-move?`
   refuses are left out; with none left, `changes` is returned as is. The
   builder must already have objects and library data."
  [changes frame-id shapes objects remove-layout-data?]
  (let [shapes (filterv #(cfc/valid-move? objects frame-id %) shapes)]
    (if (empty? shapes)
      changes
      (generate-move-shapes-into-frame-valid changes frame-id shapes objects remove-layout-data?))))

(def initial-flex-layout
  {:layout                 :flex
   :layout-flex-dir        :row
   :layout-gap-type        :multiple
   :layout-gap             {:row-gap 0 :column-gap 0}
   :layout-align-items     :start
   :layout-justify-content :start
   :layout-align-content   :stretch
   :layout-wrap-type       :nowrap
   :layout-padding-type    :simple
   :layout-padding         {:p1 0 :p2 0 :p3 0 :p4 0}})

(def initial-grid-layout
  {:layout :grid
   :layout-grid-dir        :row
   :layout-gap-type        :multiple
   :layout-gap             {:row-gap 0 :column-gap 0}
   :layout-align-items     :start
   :layout-justify-items   :start
   :layout-align-content   :stretch
   :layout-justify-content :stretch
   :layout-padding-type    :simple
   :layout-padding         {:p1 0 :p2 0 :p3 0 :p4 0}
   :layout-grid-cells      {}
   :layout-grid-rows       []
   :layout-grid-columns    []})

(defn- reorder-flex-children
  "`shape` with its laid out children in the order that keeps them where
  they are. A copy keeps the order of its main."
  [shape objects]
  (let [children (->> (cfh/get-immediate-children objects (:id shape))
                      (remove ctl/position-absolute?))
        ids      (when-not (ctk/in-component-copy? shape)
                   (flex/layout-order children shape))]
    (cond-> shape
      (some? ids) (ctl/reorder-children ids))))

(defn layout-initializer
  "A function of a shape and the objects that gives the shape a layout of
  `type` (`:flex` or `:grid`), with its parameters calculated from its
  children when `calculate-params?`. The children of a flex layout with
  calculated parameters are reordered to stay where they are. A shape that
  was not a board (`from-frame?` false) also shows its content and hides in
  the viewer."
  [type from-frame? calculate-params?]
  (let [[initial-layout-data calculate-params]
        (case type
          :flex [initial-flex-layout flex/calculate-params]
          :grid [initial-grid-layout grid/calculate-params])]

    (fn [shape objects]
      (let [shape
            (-> shape
                (merge initial-layout-data)

                ;; If the original shape is not a frame we set clip content and show-viewer to false
                (cond-> (not from-frame?)
                  (assoc :show-content true :hide-in-viewer true)))

            params (when calculate-params?
                     (calculate-params objects (cfh/get-immediate-children objects (:id shape)) shape))]
        (cond-> (merge shape params)
          (and (= type :flex) calculate-params?)
          (reorder-flex-children objects)

          (= type :grid)
          (-> (ctl/assign-cells objects) ctl/reorder-grid-children))))))

(defn change-show-in-viewer
  [shape hide?]
  (assoc shape :hide-in-viewer hide?))

(defn add-new-interaction
  [shape interaction]
  (update shape :interactions ctsi/add-interaction interaction))

(defn show-in-viewer
  "Auto-unhide the shape in viewer when it becomes an interaction
   destination, but only when the user has not explicitly hidden it.
   Preserves explicit `:hide-in-viewer true` so that adding or updating
   an interaction whose destination has been deliberately hidden does not
   silently flip the viewer-visibility flag the user set. See #9049."
  [shape]
  (if (true? (:hide-in-viewer shape))
    shape
    (dissoc shape :hide-in-viewer)))
