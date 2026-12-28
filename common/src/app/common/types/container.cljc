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
   [app.common.math :as mth]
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
  (letfn [(get-children-rec [result id top?]
            (let [shape (get objects id)]
              (if (and (ctk/instance-head? shape) (not top?))
                result
                (reduce #(get-children-rec %1 %2 false)
                        (conj result shape)
                        (:shapes shape)))))]
    (get-children-rec [] id true)))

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
        common-count (count (take-while (fn [[a b]] (= (:id a) (:id b))) pairs))]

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

       (nil? (:parent-id shape))  ; A shape without parent ends the walk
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

  Clone the shapes of the component, generating new ids, and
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

         update-new-shape
         (fn [new-shape original-shape]
           (let [root? (ctk/instance-root? original-shape)]
             (cond-> new-shape
               :always
               (-> (gsh/move delta)
                   (dissoc :variant-id :variant-name))

               (not main-instance?)
               (dissoc :touched :remote-synced)

               (and main-instance? root?)
               (assoc :main-instance true)

               (not main-instance?)
               (dissoc :main-instance)

               (not main-instance?)
               (assoc :shape-ref (:id original-shape)) ; shape-ref points to the near instance

               (nil? (:parent-id original-shape))
               (assoc :component-id (:id component)
                      :component-file (:id library-data)
                      :component-root true)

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

         ;; the root has no parent in the component; it goes to its frame
         fix-parent-id
         (fn [shape]
           (update shape :parent-id #(or % (:frame-id shape))))]

     [(fix-parent-id new-shape)
      (map fix-parent-id new-shapes)])))

(defn head-into-variant?
  "Whether placing `shapes` under `parent-id` puts a component head inside
  a variant."
  [objects parent-id shapes]
  (and (some ctk/instance-head? shapes)
       (some ctk/is-variant? (cfh/get-parents-with-self objects parent-id))))

(defn get-first-valid-parent
  "Go through the parents until we find a shape that is not a copy of a component nor
   a variant container."
  [objects id]
  (let [shape (get objects id)]
    (if (or (ctk/in-component-copy? shape) (ctk/is-variant-container? shape))
      (get-first-valid-parent objects (:parent-id shape))
      shape)))

(defn has-any-copy-parent?
  "Check if the shape has any parent that is a copy of a component."
  [objects shape]
  (let [parent (get objects (:parent-id shape))]
    (cond
      (or (nil? parent) (cfh/root? shape)) false
      (ctk/in-component-copy? parent)      true
      :else                                (has-any-copy-parent? objects parent))))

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

(defn detachable?
  "Whether the shape can be detached from its component: a copy shape that
  is not inside another copy."
  [objects shape]
  (and (ctk/in-component-copy? shape)
       (not (has-any-copy-parent? objects shape))))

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

(defn- main-shapes
  "The shapes of the main of `component` in the file data `data`: its main
  instance on a page, or the shapes a deleted component keeps."
  [data component]
  (if (:deleted component)
    (vals (:objects component))
    (cfh/get-children-with-self
     (get-in data [:pages-index (:main-instance-page component) :objects])
     (:main-instance-id component))))

(defn held-component-ids
  "Ids of the components of the copies and mains among `shapes`, and of the
  components the mains of these hold, through every level. A sync or a
  reset brings back what a main holds, even where a copy swapped it."
  [shapes libraries]
  (loop [pending (filterv :component-id shapes)
         ids     #{}]
    (if-let [shape (peek pending)]
      (let [id (:component-id shape)]
        (if (contains? ids id)
          (recur (pop pending) ids)
          (let [data      (get-in libraries [(:component-file shape) :data])
                component (get-in data [:components id])]
            (recur (cond-> (pop pending)
                     (some? component)
                     (into (filter :component-id) (main-shapes data component)))
                   (conj ids id)))))
      ids)))

(defn- nesting-loop?
  "Whether nesting `children` below `parent` would hold a component inside
  its own main, directly or through the mains of the components it holds."
  [objects parent children libraries]
  (let [parent-ids (into #{} (keep :component-id) (cfh/get-parents-with-self objects (:id parent)))]
    (and (seq parent-ids)
         (boolean (some parent-ids
                        (held-component-ids (mapcat #(cfh/get-children-with-self objects (:id %)) children)
                                            libraries))))))

(defn invalid-structure-for-component?
  "Check if the structure generated nesting children in parent is invalid in
  terms of nested components: a change of a copy's structure, a main inside
  a component, or a component nesting loop."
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
        comps-nesting-loop?     (nesting-loop? objects parent children libraries)]
    (or
     ;;We don't want to change the structure of component copies
     (ctk/in-component-copy? parent)
     (has-any-copy-parent? objects parent)
     ;; If we are moving something containing a main instance the container can't be part of a component (neither main nor copy)
     (and selected-main-instance? parent-in-component?)
     ;; Avoid a component nesting loop: a main inside itself, or a copy
     ;; inside its own main or the main of a component it holds. A plain
     ;; shape moved into its own subtree passes;
     ;; the move itself (`relocate-shapes`) refuses it.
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

(def ^:private token-attr->text-groups
  "Token attribute set in the content of a text -> the text override groups
   of the styles it sets."
  {:font-family     #{:text-content-family}
   :font-weight     #{:text-content-weight}
   :font-size       #{:text-content-size}
   :line-height     #{:text-content-line-height}
   :letter-spacing  #{:text-content-spacing}
   :text-case       #{:text-content-case}
   :text-decoration #{:text-content-decoration}
   :fill            #{:text-content-fills}
   :typography      #{:text-content-family :text-content-weight :text-content-size
                      :text-content-line-height :text-content-spacing :text-content-case
                      :text-content-decoration}})

(defn- get-token-groups
  "Get the sync attrs groups that are affected by changes in applied tokens.

   If any token has been applied or unapplied in the shape, calculate the corresponding
   attributes and get the groups. Tokens set in the content nodes of a text shape give
   `:content-group` and the text override groups of the styles they set."
  [shape new-applied-tokens]
  (let [old-applied-tokens  (d/nilv (:applied-tokens shape) #{})
        changed-token-attrs (filter #(not= (get old-applied-tokens %) (get new-applied-tokens %))
                                    ctt/all-keys)
        shape-type          (get shape :type)
        text-shape?         (= shape-type :text)
        in-content?         #(and text-shape? (contains? ctt/attrs-in-text-content %))

        shape-groups        (into #{}
                                  (comp (remove in-content?)
                                        (map ctt/token-attr->shape-attr)
                                        (keep #(ctk/resolve-sync-group shape-type %)))
                                  changed-token-attrs)

        text-groups         (into #{}
                                  (comp (filter in-content?)
                                        (mapcat token-attr->text-groups))
                                  changed-token-attrs)]
    (cond-> shape-groups
      (seq text-groups)
      (into (conj text-groups :content-group)))))

(defn- geometry-attr?
  "True when `attr`, of the sync `group`, is geometry for a shape of `type`:
  it never touches the shape by itself."
  [type attr group]
  (and (or (= group :geometry-group)
           (= group :flip-group)
           ;; :content in paths are also considered geometric
           (and (= group :content-group)
                (= type :path)))
       ;; TODO: the check of :width and :height probably may be
       ;; removed after the check added in
       ;; data/workspace/modifiers/check-delta function.
       (not (#{:width :height} attr))))

(defn mirrored-in-place?
  "Whether `shape` is `old` mirrored on its own axes: other flips over the
   same corners, with the same size and turn. Such a flip changes nothing
   but the flip, though it rewrites the transform."
  [old shape]
  (let [corners (:points shape)]
    (and (or (not= (boolean (:flip-x old)) (boolean (:flip-x shape)))
             (not= (boolean (:flip-y old)) (boolean (:flip-y shape))))
         ;; a path stores no size: its bounds hold it
         (some? (:selrect old)) (some? (:selrect shape))
         (mth/close? (get-in old [:selrect :width]) (get-in shape [:selrect :width]) 0.01)
         (mth/close? (get-in old [:selrect :height]) (get-in shape [:selrect :height]) 0.01)
         (mth/close? (mod (d/nilv (:rotation old) 0) 360) (mod (d/nilv (:rotation shape) 0) 360) 0.01)
         (= (count (:points old)) (count corners) 4)
         (every? (fn [point] (some #(gpt/close? point %) corners)) (:points old)))))

(defn flip-only-operations
  "`operations` for `shape` with the geometry they rewrite marked as not
   touching it, when they only mirror it in place (`mirrored-in-place?`):
   such a flip authors the flip and nothing else."
  [shape operations]
  (let [sets (filter #(and (= :set (:type %)) (not (:ignore-touched %))) operations)]
    (if (and (ctk/in-component-copy? shape)
             (some #(#{:flip-x :flip-y} (:attr %)) sets)
             (mirrored-in-place? shape (cts/set-attrs shape (mapv (juxt :attr :val) sets))))
      (mapv (fn [{:keys [attr] :as op}]
              (cond-> op
                (and (= :set (:type op))
                     (not (#{:flip-x :flip-y} attr))
                     (geometry-attr? (:type shape) attr (ctk/resolve-sync-group (:type shape) attr)))
                (assoc :ignore-geometry true)))
            operations)
      operations)))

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

  The returned shape carries in its metadata (`::touched`) whether this or
  an earlier attribute set on it changed something component sync reads;
  `:position-data`, re-measured from the content, never does."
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
             (not= attr :position-data)
             (not (and ignore-geometry is-geometry?)))

        ;; Depending on the origin of the attribute change, we need or not to
        ;; set the "touched" flag for the group the attribute belongs to.
        ;; In some cases we need to ignore touched only if the attribute is
        ;; geometric (position, width or transformation).
        may-touch?
        (and in-copy?
             (not ignore?)
             (not (and ignore-geometry is-geometry?)))

        ;; a text's content touches the groups of what the edit changes
        ;; in it, and none when it changes nothing a copy can override; a
        ;; copy child taken out of its layout's flow keeps the place the
        ;; layout gave it, as its own geometry
        content-groups
        (when (and may-touch? group (not equal?))
          (cond
            (and (= type :text) (= attr :content))
            (let [groups (cttx/changed-groups (:content shape) val)]
              (cond-> groups (seq groups) (conj group)))

            (and (= attr :layout-item-absolute) (true? val))
            #{group :geometry-group}

            :else
            #{group}))

        token-groups
        (if (and may-touch? (= attr :applied-tokens))
          (get-token-groups shape val)
          #{})

        groups
        (set/union token-groups content-groups)]

    (cond-> shape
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
      (vary-meta update ::touched #(or % touched?)))))

(defn set-shape-attrs-ignoring-touched
  "`shape` with `operations`, `:set` operations that ignore touched, applied
  in one step (`cts/set-attrs`): what `set-shape-attr` does for each of them,
  touched mark included."
  [shape operations]
  (let [type (get shape :type)]
    (loop [operations (seq operations)
           attrs      []
           pending    {}
           touched?   (::touched (meta shape))]
      (if-let [{:keys [attr val ignore-geometry]} (first operations)]
        (let [group     (ctk/resolve-sync-group type attr)
              geometry? (geometry-attr? type attr group)
              shape-val (if (contains? pending attr) (get pending attr) (get shape attr))]
          (recur (next operations)
                 (conj attrs [attr val])
                 (assoc pending attr val)
                 (or touched?
                     (and group
                          (not (equal-attr? attr val shape-val geometry?))
                          (not= attr :position-data)
                          (not (and ignore-geometry geometry?))))))
        (vary-meta (cts/set-attrs shape attrs) assoc ::touched touched?)))))
