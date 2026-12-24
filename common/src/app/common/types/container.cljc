;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.container
  (:require
   [app.common.data :as d]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.schema :as sm]
   [app.common.time :as-alias ct]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.plugins :refer [schema:plugin-data]]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.text :as cttx]
   [app.common.types.token :as ctt]
   [app.common.uuid :as uuid]
   [clojure.set :as set]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMA
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def valid-container-types
  #{:page :component})

(def schema:container
  (sm/register!
   ^{::sm/type ::container}
   [:map
    [:id ::sm/uuid]
    [:type {:optional true}
     [::sm/one-of valid-container-types]]
    [:name :string]
    [:path {:optional true} [:maybe :string]]
    [:modified-at {:optional true} ::ct/inst]
    [:objects {:optional true}
     [:map-of {:gen/max 10} ::sm/uuid :map]]
    [:plugin-data {:optional true} schema:plugin-data]]))

(def check-container
  (sm/check-fn schema:container))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn make-container
  [page-or-component type]
  (assoc page-or-component :type type))

(defn unmake-container
  [container]
  (dissoc container :type))

(defn page?
  [container]
  (= (:type container) :page))

(defn component?
  [container]
  (= (:type container) :component))

(defn get-container
  [file type id]
  (assert (map? file))
  (assert (contains? valid-container-types type))
  (assert (uuid? id))

  (-> (if (= type :page)
        (ctpl/get-page file id)
        (ctkl/get-component file id))
      (assoc :type type)))

(defn get-shape
  [container shape-id]
  (assert (uuid? shape-id)
          "expected valid uuid for `shape-id`")
  (-> container
      (get :objects)
      (get shape-id)))

(defn shapes-seq
  [container]
  (vals (:objects container)))

(defn update-shape
  [container shape-id f]
  (update-in container [:objects shape-id] f))

(defn get-container-root
  [container]
  (d/seek #(or (nil? (:parent-id %)) (= (:parent-id %) uuid/zero)) (shapes-seq container)))

(defn get-direct-children
  [container shape]
  (map #(get-shape container %) (:shapes shape)))

(defn get-children-in-instance
  "Get the shape and their children recursively, but stopping when
   a component nested instance is found."
  [objects id]
  (letfn [(get-children-rec [children id]
            (let [shape (get objects id)]
              (if (and (ctk/instance-head? shape) (seq children))
                children
                (let [children' (conj children shape)]
                  (into children'
                        (mapcat #(get-children-rec children' %) (:shapes shape)))))))]
    (get-children-rec [] id)))

(defn get-component-shape
  "Get the parent top shape linked to a component main for this shape, if any"
  ([objects shape] (get-component-shape objects shape nil))
  ([objects shape {:keys [allow-main?] :or {allow-main? false} :as options}]
   (let [parent (get objects (:parent-id shape))]
     (cond
       (nil? shape)
       nil

       (cfh/root? shape)
       nil

       (ctk/instance-root? shape)
       shape

       (and (not (ctk/in-component-copy? shape)) (not allow-main?))
       nil

       (and (ctk/instance-head? shape) (not (ctk/in-component-copy? parent)))
       shape ; This case is a copy root inside a main component

       :else
       (get-component-shape objects parent options)))))

(defn get-head-shape
  "Get the parent top or nested shape linked to a component for this shape, if any"
  ([objects shape] (get-head-shape objects shape nil))
  ([objects shape {:keys [allow-main?] :or {allow-main? false} :as options}]
   (cond
     (nil? shape)
     nil

     (cfh/root? shape)
     nil

     (ctk/instance-head? shape)
     shape

     (and (not (ctk/in-component-copy? shape)) (not allow-main?))
     nil

     :else
     (get-head-shape objects (get objects (:parent-id shape)) options))))

(defn get-child-heads
  "Get all recursive childs that are heads (when a head is found, do not
   continue down looking for subsequent nested heads)."
  [objects shape-id]
  (let [shape (get objects shape-id)]
    (if (nil? shape)
      []
      (if (ctk/instance-head? shape)
        [shape]
        (mapcat #(get-child-heads objects %) (:shapes shape))))))

(defn get-parent-heads
  "Get all component heads that are ancestors of the shape, in top-down order
   (include self if it's also a head)."
  [objects shape]
  (->> (cfh/get-parents-with-self objects (:id shape))
       (filter ctk/instance-head?)
       (reverse)))

(defn get-parent-copy-heads
  "Get all component heads that are ancestors of the shape, in top-down order,
   excluding mains (include self if it's also a head)."
  [objects shape]
  (->> (cfh/get-parents-with-self objects (:id shape))
       (filter #(and (ctk/instance-head? %) (ctk/in-component-copy? %)))
       (reverse)))

(defn get-nesting-level-delta
  "Get how many levels a shape will 'go up' if moved under the new parent."
  [objects shape new-parent]
  (let [orig-heads (->> (get-parent-copy-heads objects shape)
                        (remove #(= (:id %) (:id shape))))
        dest-heads (get-parent-copy-heads objects new-parent)

        ;; Calculate how many parent heads share in common the original
        ;; shape and the new parent.
        pairs        (map vector orig-heads dest-heads)
        common-count (count (take-while (fn [[a b]] (= a b)) pairs))]

    (- (count orig-heads) common-count)))

(defn get-instance-root
  "Get the parent shape at the top of the component instance (main or copy)."
  [objects shape]
  (cond
    (nil? shape)
    nil

    (cfh/root? shape)
    nil

    (ctk/instance-root? shape)
    shape

    :else
    (get-instance-root objects (get objects (:parent-id shape)))))

(defn get-all-instance-roots
  "Given a list of shape ids and an objects tree, returns a set with the
  ids of the instance roots related to each of the shapes (see
  ctk/instance-root?).

  For each shape, first look up: if the shape itself or any of its
  ancestors is an instance root, only that root is added. If not, look
  down the descendants of the shape with a depth-first search: each
  instance root found is added, and its own subtree is skipped, while
  the search continues with the other descendants."
  [objects shape-ids]
  (let [visited (volatile! #{})
        result  (volatile! #{})]
    (letfn [(search-up
              ;; Returns true if the shape is already covered: it has an
              ;; instance root at or above it (that is added to the
              ;; result), or it was visited by a previous search. A shape
              ;; is marked as visited only after a root has been found at
              ;; or above it, so a failed search never blocks the
              ;; downward search of the shapes below.
              [shape-id]
              (when-not (contains? @visited shape-id)
                (let [shape (get objects shape-id)]
                  (cond
                    (nil? shape)
                    false

                    (ctk/instance-root? shape)
                    (do (vswap! visited conj shape-id)
                        (vswap! result conj shape-id)
                        true)

                    (cfh/root? shape)
                    false

                    :else
                    (when (search-up (:parent-id shape))
                      (vswap! visited conj shape-id)
                      true)))))

            (search-down
              [shape-id]
              (when-not (contains? @visited shape-id)
                (vswap! visited conj shape-id)
                (let [shape (get objects shape-id)]
                  (when-not (nil? shape)
                    (if (ctk/instance-root? shape)
                      (vswap! result conj shape-id)
                      (run! search-down (:shapes shape)))))))]

      (doseq [shape-id shape-ids]
        (when-not (search-up shape-id)
          (search-down shape-id)))

      @result)))

(defn find-component-main
  "If the shape is a component main instance or is inside one, return that instance.
   Uses an iterative loop with cycle detection to prevent stack overflow on circular
   parent references or malformed data structures."
  ([objects shape]
   (find-component-main objects shape true))
  ([objects shape only-direct-child?]
   (loop [shape   shape
          visited #{}]
     (cond
       (or (nil? shape) (cfh/root? shape))
       nil

       ;; Cycle detected: we have already visited this shape id
       (contains? visited (:id shape))
       nil

       (nil? (:parent-id shape))  ; This occurs in the root of components v1
       shape

       (ctk/main-instance? shape)
       shape

       (and only-direct-child?           ;; If we are asking only for direct childs of a component-main,
            (ctk/instance-head? shape))  ;; stop when we found a instance-head that isn't main-instance
       nil

       (and (not only-direct-child?)
            (ctk/instance-root? shape))
       nil

       :else
       (recur (get objects (:parent-id shape))
              (conj visited (:id shape)))))))

(defn inside-component-main?
  "Check if the shape is a component main instance or is inside one."
  ([objects shape]
   (inside-component-main? objects shape true))
  ([objects shape only-direct-child?]
   (some? (find-component-main objects shape only-direct-child?))))

(defn in-any-component?
  "Check if the shape is part of any component (main or copy), whether it's
   head or not."
  [objects shape]
  (or (ctk/in-component-copy? shape)
      (ctk/instance-head? shape)
      (inside-component-main? objects shape)))

(defn convert-shape-in-component
  "Set the shape as a main root instance, pointing to a new component.
   Also remove component-root of all children. Return the same structure
   as make-component-shape."
  [root objects file-id]
  (let [new-id            (uuid/next)
        inside-component? (some? (get-instance-root objects root))
        new-root          (cond-> (assoc root
                                         :component-id new-id
                                         :component-file file-id
                                         :main-instance true)
                            (not inside-component?)
                            (assoc :component-root true))
        new-children       (->> (cfh/get-children objects (:id root))
                                (map #(dissoc % :component-root)))]
    [(assoc new-root :id new-id)
     (into [new-root] new-children)]))

(defn remove-swap-keep-attrs
  "Remove flex children properties except the fit-content for flex layouts. These are properties
  that we don't have to propagate to copies but will be respected when swapping components"
  [shape]
  (let [layout-item-h-sizing (when (and (ctl/any-layout? shape) (ctl/auto-width? shape)) :auto)
        layout-item-v-sizing (when (and (ctl/any-layout? shape) (ctl/auto-height? shape)) :auto)]
    (-> shape
        (d/without-keys ctk/swap-keep-attrs)
        (cond-> (some? layout-item-h-sizing)
          (assoc :layout-item-h-sizing layout-item-h-sizing))
        (cond-> (some? layout-item-v-sizing)
          (assoc :layout-item-v-sizing layout-item-v-sizing)))))

(defn make-component-instance
  "Generate a new instance of the component inside the given container.

  Clone the shapes of the component, generating new names and ids, and
  linking each new shape to the corresponding one of the
  component. Place the new instance coordinates in the given
  position.

  WARNING: This process does not remap media references (on fills, strokes, ...); that is
  delegated to an async process on the backend side that checks unreferenced shapes and
  automatically creates correct references."
  ([page component library-data position]
   (make-component-instance page component library-data position {}))
  ([page component library-data position
    {:keys [main-instance? force-id force-frame-id keep-ids? force-parent-id]
     :or {main-instance? false force-id nil force-frame-id nil keep-ids? false force-parent-id nil}}]
   (let [component-page  (ctpl/get-page library-data (:main-instance-page component))

         component-shape (-> (get-shape component-page (:main-instance-id component))
                             (assoc :parent-id nil) ;; On v2 we force parent-id to nil in order to behave like v1
                             (assoc :frame-id uuid/zero)
                             (remove-swap-keep-attrs))

         orig-pos        (gpt/point (:x component-shape) (:y component-shape))
         delta           (gpt/subtract position orig-pos)

         objects         (:objects page)

         component-children
         (d/index-by :id (cfh/get-children-with-self objects (:id component-shape)))

         frame-id        (or force-frame-id
                             (ctst/get-frame-id-by-position objects
                                                            (gpt/add orig-pos delta)
                                                            {:skip-components? true
                                                             :bottom-frames? true
                                                             ;; We must avoid that destiny frame is inside the component frame
                                                             :validator #(and
                                                                          ;; We must avoid that destiny frame is inside the component frame
                                                                          (nil? (get component-children (:id %)))
                                                                          ;; We must avoid that destiny frame is inside a copy
                                                                          (not (ctk/in-component-copy? %))
                                                                          ;; We must avoid that destiny frame is a variant container,
                                                                          ;; because their children must be variant mains
                                                                          (not (ctk/is-variant-container? %)))}))
         frame           (get-shape page frame-id)
         component-frame (get-component-shape objects frame {:allow-main? true})

         ids-map         (volatile! {})

         update-new-shape
         (fn [new-shape original-shape]
           (let [new-name (:name new-shape)
                 root?    (ctk/instance-root? original-shape)]

             (vswap! ids-map assoc (:id original-shape) (:id new-shape))

             (cond-> new-shape
               :always
               (-> (gsh/move delta)
                   (dissoc :touched :variant-id :variant-name))

               (and main-instance? root?)
               (assoc :main-instance true)

               (not main-instance?)
               (dissoc :main-instance)

               main-instance?
               (dissoc :shape-ref)

               (not main-instance?)
               (assoc :shape-ref (:id original-shape)) ; shape-ref points to the near instance

               (nil? (:parent-id original-shape))
               (assoc :component-id (:id component)
                      :component-file (:id library-data)
                      :component-root true
                      :name new-name)

               (or (some? (:parent-id original-shape)) ; On v2 we have removed the parent-id for component roots
                   (some? component-frame))
               (dissoc :component-root))))

         [new-shape new-shapes _]
         (ctst/clone-shape component-shape
                           (or force-parent-id frame-id)
                           (:objects component-page)
                           :update-new-shape update-new-shape
                           :force-id force-id
                           :keep-ids? keep-ids?
                           :frame-id frame-id
                           :dest-objects (:objects page))

         ;; Fix empty parent-id and remap all grid cells to the new ids.
         remap-ids
         (fn [shape]
           (as-> shape $
             (update $ :parent-id #(or % (:frame-id $)))
             (cond-> $
               (ctl/grid-layout? shape)
               (ctl/remap-grid-cells @ids-map))))]

     [(remap-ids new-shape)
      (map remap-ids new-shapes)])))

(defn get-first-valid-parent
  "Go through the parents until we find a shape that is not a copy of a component nor
   a variant container."
  [objects id]
  (let [shape (get objects id)]
    (if (or (ctk/in-component-copy? shape) (ctk/is-variant-container? shape))
      (get-first-valid-parent objects (:parent-id shape))
      shape)))

(defn newer-copy?
  "Whether the shape is in a component copy and it, or a shape inside it, has
  overrides written by a newer version (see `ctk/newer-touched-groups`)."
  [objects shape]
  (and (ctk/in-component-copy? shape)
       (boolean (some ctk/newer-touched?
                      (cfh/get-children-with-self objects (:id shape))))))

(defn resets-newer-copy?
  "Whether a reset of the shape would reset a newer copy (see `newer-copy?`): the
  shape or, as undoing a swap resets the copy around it, that copy."
  [objects shape]
  (or (newer-copy? objects shape)
      (and (some? (ctk/get-swap-slot shape))
           (newer-copy? objects (get-component-shape objects (get objects (:parent-id shape)))))))

(defn has-any-copy-parent?
  "Check if the shape has any parent that is a copy of a component."
  [objects shape]
  (let [parent (get objects (:parent-id shape))]
    (if (nil? parent)
      false
      (if (ctk/in-component-copy? parent)
        true
        (has-any-copy-parent? objects (:parent-id shape))))))

(defn get-variant-boundary-id
  "Id of the nearest variant main or variant container for this shape, or nil
   when the shape is outside any variant set.

   Nested children resolve to their enclosing main (not the container), so two
   shapes under different variants are treated as different boundaries even
   when they share a set."
  [objects shape]
  (some (fn [s]
          (cond
            (ctk/is-variant? s) (:id s)
            (ctk/is-variant-container? s) (:id s)
            :else nil))
        (cfh/get-parents-with-self objects (:id shape))))

(defn crosses-variant-set-boundary?
  "True when the selection mixes shapes that belong to different variant
   boundaries — including outside vs in-set, two different variant mains
   (even in the same set), or two different variant containers.

   Structure commands (group, mask, board-from-selection, layout) must not
   reparent across that boundary."
  [objects shapes]
  (let [ids (into #{} (map #(get-variant-boundary-id objects %)) shapes)]
    (> (count ids) 1)))

(defn ids-for-structure-op
  "Ids allowed for Group, Mask, and Create board from selection.

   Drops copy-children and variant mains, refuses a cross-boundary or
   container selection, then removes descendants whose ancestor is
   still selected. Mains are dropped before loop-cleaning so a
   selected main does not swallow nested children. Layout does not
   use this helper."
  [objects ids]
  (let [shapes (->> ids
                    (remove #(has-any-copy-parent? objects (get objects %)))
                    (keep (d/getf objects)))]
    (if (or (crosses-variant-set-boundary? objects shapes)
            (some ctk/is-variant-container? shapes))
      []
      (->> shapes
           (remove ctk/is-variant?)
           (map :id)
           (cfh/clean-loops objects)))))

(defn has-any-main?
  "Check if the shape is a main component or has any children or parent that is a main component."
  [objects shape]
  (let [children (cfh/get-children-with-self objects (:id shape))
        parents  (cfh/get-parents objects (:id shape))]
    (or
     (some ctk/main-instance? children)
     (some ctk/main-instance? parents))))

(defn valid-shape-for-component?
  "Check if a main component can be generated from this shape in terms of nested components:
  - A main can't be the ancestor of another main
  - A main can't be nested in copies"
  [objects shape]
  (and
   (not (has-any-main? objects shape))
   (not (has-any-copy-parent? objects shape))))

(defn collect-main-shapes [shape objects]
  (if (ctk/main-instance? shape)
    [shape]
    (if-let [children (cfh/get-children objects (:id shape))]
      (mapcat #(collect-main-shapes % objects) children)
      [])))

(defn get-component-from-shape
  [shape libraries]
  (get-in libraries [(:component-file shape) :data :components (:component-id shape)]))

(defn invalid-structure-for-component?
  "Check if the structure generated nesting children in parent is invalid in terms of nested components"
  [objects parent children pasting? libraries]
  (let [; If the original shapes had been cutted, and we are pasting them now, they aren't
        ; in objects. We can add them to locate later
        objects (merge objects
                       (into {} (map (juxt :id identity) children)))

        ; When we are pasting, the main shapes will be pasted as copies, unless the
        ; original component doesn't exist or is deleted. So for this function purposes, they
        ; are removed from the list
        remove? (fn [shape]
                  (let [component (get-component-from-shape shape libraries)]
                    (and component (not (:deleted component)))))

        selected-components (cond->> (mapcat collect-main-shapes children objects)
                              pasting?
                              (remove #(remove? %)))

        selected-main-instance? (seq selected-components)
        parent-in-component?    (in-any-component? objects parent)
        comps-nesting-loop?     (not (->> children
                                          (map #(cfh/components-nesting-loop? objects (:id %) (:id parent)))
                                          (every? nil?)))]
    (or
     ;;We don't want to change the structure of component copies
     (ctk/in-component-copy? parent)
     (has-any-copy-parent? objects parent)
     ;; If we are moving something containing a main instance the container can't be part of a component (neither main nor copy)
     (and selected-main-instance? parent-in-component?)
     ;; Avoid placing a shape as a direct or indirect child of itself,
     ;; or inside its main component if it's in a copy.
     comps-nesting-loop?)))

(defn parent-validation-cache
  "Pre-computes the `children`-derived data for `find-valid-parent-and-frame-ids`.
   Build once per gesture and pass as `cache`; values are delays so unused
   branches stay unrealized."
  [objects children libraries]
  (let [children-ids (set (map :id children))
        top-children (remove #(contains? children-ids (:parent-id %)) children)
        all-main?    (every? ctk/main-instance? top-children)
        get-variant-id (fn [shape]
                         (when (:component-id shape)
                           (->  (get-component-from-shape shape libraries)
                                :variant-id)))
        descendants (delay (mapcat #(cfh/get-children-with-self objects %) children-ids))
        any-variant-container-descendant (delay (some ctk/is-variant-container? @descendants))
        descendants-variant-ids-set (delay (->> @descendants
                                                (map get-variant-id)
                                                set))
        any-main-descendant
        (delay
          (some
           (fn [shape]
             (some ctk/main-instance? (cfh/get-children-with-self objects (:id shape))))
           children))]
    {:top-children top-children
     :all-main? all-main?
     :descendants descendants
     :any-variant-container-descendant any-variant-container-descendant
     :descendants-variant-ids-set descendants-variant-ids-set
     :any-main-descendant any-main-descendant}))

(defn find-valid-parent-and-frame-ids
  "Navigate through the ancestors until find one that is valid. Returns [ parent-id frame-id ]"
  ([parent-id objects children]
   (find-valid-parent-and-frame-ids parent-id objects children false nil nil))
  ([parent-id objects children pasting? libraries]
   (find-valid-parent-and-frame-ids parent-id objects children pasting? libraries nil))
  ([parent-id objects children pasting? libraries cache]
   (letfn [(get-frame [pid]
             (if (cfh/frame-shape? objects pid) pid (get-in objects [pid :frame-id])))]
     ;; Predicates below are ordered so cheap parent/ascendant checks
     ;; short-circuit before the descendant delays are forced.
     (let [{:keys [top-children all-main? any-variant-container-descendant
                   descendants-variant-ids-set any-main-descendant]}
           (or cache (parent-validation-cache objects children libraries))]

       (loop [parent-id parent-id]
         (let [parent (get objects parent-id)

               ;; We can always move the children to the parent they already have.
               ;; But if we are pasting, those are new items, so it is considered a change
               no-changes?
               (and (every? #(= parent-id (:parent-id %)) top-children)
                    (not pasting?))

               ascendants (cfh/get-parents-with-self objects parent-id)
               any-main-ascendant (some ctk/main-instance? ascendants)
               any-variant-container-ascendant (some ctk/is-variant-container? ascendants)]

           (if (or no-changes?
                   (and (not (invalid-structure-for-component? objects parent children pasting? libraries))
                        ;; If we are moving (not pasting) into a main component, no descendant can be main
                        (or pasting? (not (ctk/main-instance? parent)) (nil? @any-main-descendant))
                        ;; Don't allow variant-container inside variant container nor main
                        (or (and (not any-variant-container-ascendant) (not any-main-ascendant))
                            (not @any-variant-container-descendant))
                        ;; If the parent is a variant-container, all the items should be main
                        (or (not (ctk/is-variant-container? parent)) all-main?)
                        ;; If we are pasting, the parent can't be a "brother" of any of the pasted items,
                        ;; so not have the same variant-id of any descendant
                        (or (not pasting?)
                            (not (ctk/is-variant? parent))
                            (not (contains? @descendants-variant-ids-set (:variant-id parent))))))
             [parent-id (get-frame parent-id)]
             (recur (:parent-id parent)))))))))

;; --- SHAPE UPDATE

(defn- get-token-groups
  "Get the sync attrs groups that are affected by changes in applied tokens.

   If any token has been applied or unapplied in the shape, calculate the corresponding
   attributes and get the groups. If some of the attributes are to be applied in the
   content nodes of a text shape, also return the content groups (only for attributes,
   so the text is not touched)."
  [shape new-applied-tokens]
  (let [old-applied-tokens     (d/nilv (:applied-tokens shape) #{})
        changed-token-attrs    (filter #(not= (get old-applied-tokens %) (get new-applied-tokens %))
                                       ctt/all-keys)
        shape-type             (get shape :type)
        text-shape?            (= shape-type :text)
        attrs-in-text-content? (some #(ctt/attrs-in-text-content %)
                                     changed-token-attrs)

        changed-groups         (into #{}
                                     (comp (map ctt/token-attr->shape-attr)
                                           (keep #(ctk/resolve-sync-group shape-type %)))
                                     changed-token-attrs)

        changed-groups      (if (and text-shape?
                                     (d/not-empty? changed-groups)
                                     attrs-in-text-content?)
                              (conj changed-groups :content-group :text-content-attribute)
                              changed-groups)]
    changed-groups))

(defn- geometry-attr?
  "True when `attr`, of the sync `group`, is geometry for a shape of `type`:
  it never touches the shape by itself."
  [type attr group]
  (and (or (= group :geometry-group)
           ;; :content in paths are also considered geometric
           (and (= group :content-group)
                (= type :path)))
       ;; TODO: the check of :width and :height probably may be
       ;; removed after the check added in
       ;; data/workspace/modifiers/check-delta function.
       (not (#{:width :height} attr))))

(defn- equal-attr?
  "True when `val` and `shape-val` are the same value of `attr`. For
  geometric attributes, there are cases in that the value changes slightly
  (e.g. when rounding to pixel, or when recalculating text positions in
  different zoom levels): changes smaller than 1 pixel are ignored."
  [attr val shape-val geometry?]
  (if geometry?
    (gsh/close-attrs? attr val shape-val 1)
    (gsh/close-attrs? attr val shape-val)))

(defn set-shape-attr
  "Assign attribute to shape with touched logic.

  The returned shape will contain a metadata associated with it
  indicating if shape is touched or not."
  [shape attr val & {:keys [ignore-touched ignore-geometry]}]
  (let [type      (get shape :type)
        group     (ctk/resolve-sync-group type attr)
        shape-val (get shape attr)

        ignore?
        (or ignore-touched
            ;; position-data is a derived attribute
            (= attr :position-data))

        is-geometry?
        (geometry-attr? type attr group)

        in-copy?
        (ctk/in-component-copy? shape)

        equal?
        (equal-attr? attr val shape-val is-geometry?)

        touched?
        (and group
             (not equal?)
             (not (and ignore-geometry is-geometry?)))

        ;; Touched groups only apply to copies, and comparing text
        ;; contents is costly, so they are computed only when needed.
        groups
        (when (and in-copy?
                   (not ignore?)
                   (not (and ignore-geometry is-geometry?)))
          (let [content-diff-type
                (when (and (= type :text) (= attr :content))
                  (cttx/get-diff-type (:content shape) val))

                token-groups
                (if (= attr :applied-tokens)
                  (get-token-groups shape val)
                  #{})]
            (cond-> token-groups
              (and group (not equal?))
              (set/union #{group} content-diff-type))))]

    (cond-> shape
      ;; Depending on the origin of the attribute change, we need or not to
      ;; set the "touched" flag for the group the attribute belongs to.
      ;; In some cases we need to ignore touched only if the attribute is
      ;; geometric (position, width or transformation).
      (not-empty groups)
      (-> (update :touched (fn [touched]
                             (reduce #(ctk/set-touched-group %1 %2)
                                     touched
                                     groups)))
          (dissoc :remote-synced))

      (nil? val)
      (dissoc attr)

      (some? val)
      (assoc attr val)

      :always
      (vary-meta assoc ::touched touched?))))

(defn set-shape-attrs-ignoring-touched
  "`shape` with `operations`, `:set` operations that ignore touched, applied
  in one step (`cts/set-attrs`): what `set-shape-attr` does for each of them,
  with the touched mark of the last one."
  [shape operations]
  (let [type (get shape :type)]
    (loop [operations (seq operations)
           attrs      []
           pending    {}
           touched?   nil]
      (if-let [{:keys [attr val ignore-geometry]} (first operations)]
        (let [group     (ctk/resolve-sync-group type attr)
              geometry? (geometry-attr? type attr group)
              shape-val (if (contains? pending attr) (get pending attr) (get shape attr))]
          (recur (next operations)
                 (conj attrs [attr val])
                 (assoc pending attr val)
                 (and group
                      (not (equal-attr? attr val shape-val geometry?))
                      (not (and ignore-geometry geometry?)))))
        (vary-meta (cts/set-attrs shape attrs) assoc ::touched touched?)))))
