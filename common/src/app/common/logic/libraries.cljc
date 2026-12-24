;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.logic.libraries
  #?(:cljs (:require-macros [app.common.logic.libraries :refer [shape-log container-log]]))
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.variant :as cfv]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.modifiers :as gm]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.common :as gco]
   [app.common.geom.shapes.text :as gst]
   [app.common.logging :as log]
   [app.common.logic.shapes :as cls]
   [app.common.logic.variant-properties :as clvp]
   [app.common.math :as mth]
   [app.common.path-names :as cpn]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.library :as ctl]
   [app.common.types.modifiers :as ctm]
   [app.common.types.page :as ctp]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.path.segment :as segment]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.types.shape.layout :as ctsl]
   [app.common.types.text :as txt]
   [app.common.types.token :as cto]
   [app.common.types.token-values :as cttv]
   [app.common.types.typography :as cty]
   [app.common.types.variant :as ctv]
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

;; Flex-child layout attrs synced between main and copy (interactions are only kept on swap)
(def ^:private flex-child-attrs
  (disj ctk/swap-keep-attrs :interactions))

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
(declare generate-sync-text-shape)
(declare uses-assets?)

(declare generate-sync-shape-direct)
(declare generate-sync-shape-direct-recursive)
(declare generate-sync-shape-inverse-recursive)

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

;; ---- Components and instances creation ----

(defn- duplicate-component
  "Clone the root shape of the component and all children. Generate new
  ids from all of them. Optionally set the component-file if the file where the
  new component will reside is different than the origin one."
  [component new-component-id new-component-file library-data force-id delta variant-id]
  (let [main-instance-page  (ctf/get-component-page library-data component)
        main-instance-shape (ctf/get-component-root library-data component)
        delta               (or delta (gpt/point (+ (:width main-instance-shape) 50) 0))

        ids-map             (volatile! {})
        inverted-ids-map    (volatile! {})
        nested-main-heads   (volatile! #{})

        update-original-shape
        (fn [original-shape new-shape]
              ; Save some ids for later
          (vswap! ids-map assoc (:id original-shape) (:id new-shape))
          (vswap! inverted-ids-map assoc (:id new-shape) (:id original-shape))
          (when (and (ctk/main-instance? original-shape)
                     (not= (:component-id original-shape) (:id component)))
            (vswap! nested-main-heads conj (:id original-shape)))
          original-shape)

        update-new-shape
        (fn [new-shape _]
          (cond-> new-shape
            ;; Link the new main to the new component, and re-root it
            ;; to the destination file when duplicating across files.
            ;; Only the outer main matches `(:id component)`, so
            ;; nested main-instances are not touched here.
            (= (:component-id new-shape) (:id component))
            (assoc :component-id new-component-id)

            (and (= (:component-id new-shape) (:id component))
                 (some? new-component-file)
                 (not= new-component-file (:component-file new-shape)))
            (assoc :component-file new-component-file)

            ; If it is the instance root, add it the variant-id
            (and (ctk/instance-root? new-shape) (some? variant-id))
            (assoc :variant-id variant-id)

            :always
            (gsh/move delta)))

        [new-instance-shape new-instance-shapes _]
        (ctst/clone-shape main-instance-shape
                          (:parent-id main-instance-shape)
                          (:objects main-instance-page)
                          :update-new-shape update-new-shape
                          :update-original-shape update-original-shape
                          :force-id force-id)
        remap-frame
        (fn [shape]
              ; Remap all frame-ids internal to the component to the new shapes
          (update shape :frame-id
                  #(get @ids-map % (:frame-id shape))))

        convert-nested-main
        (fn [shape]
              ; If there is some nested main instance, convert it into a copy of
              ; main nested in the original component.
          (let [origin-shape-id (get @inverted-ids-map (:id shape))
                objects         (:objects main-instance-page)
                parent-ids      (cfh/get-parent-ids-seq-with-self objects origin-shape-id)]
            (cond-> shape
              (@nested-main-heads origin-shape-id)
              (dissoc :main-instance)

              (some @nested-main-heads parent-ids)
              (assoc :shape-ref origin-shape-id))))

        xf-shape (comp (map remap-frame)
                       (map convert-nested-main))

        new-instance-shapes (into [] xf-shape new-instance-shapes)]

    [new-instance-shape new-instance-shapes]))

(defn generate-duplicate-component
  "Create a new component copied from the one with the given id."
  [changes library component-id new-component-id & {:keys [new-component-file new-shape-id apply-changes-local-library? delta new-variant-id page-id]}]
  (let [component          (ctkl/get-component (:data library) component-id)
        new-name           (:name component)

        main-instance-page (ctf/get-component-page (:data library) component)
        ;; Since variants, we can duplicate a component into another page
        target-page-id     (or page-id (:id main-instance-page))

        [new-main-instance-shape new-main-instance-shapes]
        (duplicate-component component new-component-id new-component-file (:data library) new-shape-id delta new-variant-id)]

    [new-main-instance-shape
     (-> changes
         (pcb/with-page-id target-page-id)
         (pcb/with-objects (:objects main-instance-page))
         (pcb/add-objects new-main-instance-shapes {:ignore-touched true})
         (pcb/add-component new-component-id
                            (:path component)
                            new-name
                            []
                            (:id new-main-instance-shape)
                            target-page-id
                            (:annotation component)
                            (or new-variant-id (:variant-id component))
                            (:variant-properties component)
                            {:apply-changes-local-library? apply-changes-local-library?})
         ;; Update grid layout if the new main instance is inside
         (pcb/update-shapes
          [(:frame-id new-main-instance-shape)]
          (fn [shape objects]
            (cond-> shape
              (ctsl/grid-layout? shape)
              (ctsl/assign-cells objects)))
          {:with-objects? true}))]))


(defn generate-instantiate-component
  "Generate changes to create a new instance from a component."
  ([changes objects file-id component-id position page libraries]
   (generate-instantiate-component changes objects file-id component-id position page libraries nil nil nil {}))
  ([changes objects file-id component-id position page libraries old-id parent-id frame-id params]
   (generate-instantiate-component changes objects file-id component-id position page libraries old-id parent-id frame-id {} params))
  ([changes objects file-id component-id position page libraries old-id parent-id frame-id ids-map
    {:keys [force-frame? swap-slot]
     :or {force-frame? false}}]

   (let [component     (ctf/get-component libraries file-id component-id)
         library       (get libraries file-id)
         parent        (when parent-id (get objects parent-id))

         ;; When we are intanciating a variant, it can't be on a variant-container
         parent        (when parent
                         (if (and (ctk/is-variant? component)
                                  (ctk/is-variant-container? parent))
                           (get objects (:parent-id parent))
                           parent))
         parent-id     (d/nilv (:id parent) parent-id)
         frame-id      (d/nilv (:frame-id parent) frame-id)

         parent-in-component? (and (some? parent) (ctn/in-any-component? objects parent))

         ;; A copy created by a swap keeps the slot of the shape it
         ;; replaces. Set it from the start, so the validation below sees
         ;; the copy complete
         set-swap-slot #(cond-> %
                          (nil? (ctk/get-swap-slot %))
                          (ctk/set-swap-slot swap-slot))

         [new-shape new-shapes]
         (ctn/make-component-instance page
                                      component
                                      (:data library)
                                      position
                                      (cond-> {}
                                        (contains? ids-map old-id)
                                        (assoc :force-id (get ids-map old-id))

                                        force-frame?
                                        (assoc :force-frame-id frame-id)))

         new-shape     (set-swap-slot new-shape)

         first-shape
         (cond-> (set-swap-slot (first new-shapes))
           (not (nil? parent-id))
           (assoc :parent-id parent-id)
           (and (not (nil? parent)) (= :frame (:type parent)))
           (assoc :frame-id (:id parent))
           (and (not (nil? parent)) (not= :frame (:type parent)))
           (assoc :frame-id (:frame-id parent))
           parent-in-component?
           (dissoc :component-root)
           (and (some? parent) (not parent-in-component?))
           (assoc :component-root true)
           (and (nil? parent) (not (nil? frame-id)))
           (assoc :frame-id frame-id))

         ;; on copy/paste old id is used later to reorder the paster layers
         changes
         (cond-> (pcb/add-object changes first-shape {:ignore-touched true})
           (some? old-id) (pcb/amend-last-change #(assoc % :old-id old-id)))

         duplicated-parent?
         (->> ids-map vals (some #(= % (:parent-id first-shape))))

         grid-parent?
         (and (ctsl/grid-layout? objects (:parent-id first-shape)) (not duplicated-parent?))

         changes
         (if grid-parent?
           (let [target-cell (-> position meta :cell)

                 [row column]
                 (when (some? target-cell)
                   [(:row target-cell) (:column target-cell)])]
             (-> changes
                 (pcb/update-shapes
                  [(:parent-id first-shape)]
                  (fn [shape objects]
                    (-> shape
                        (ctsl/assign-cells objects)
                        (cond-> (and (some? row) (some? column))
                          (-> (ctsl/push-into-cell [(:id first-shape)] row column)
                              (ctsl/assign-cells objects)))))
                  {:with-objects? true})
                 (pcb/reorder-grid-children [(:parent-id first-shape)])))
           changes)

         changes
         (reduce #(pcb/add-object %1 %2 {:ignore-touched true})
                 changes
                 (rest new-shapes))

         ;; A copy nested inside another component can't be validated on
         ;; its own, as the validator needs the context of its ancestors.
         ;; Validate the root of the enclosing instance instead, which also
         ;; checks the parents that may change (e.g. layouts)
         ids-to-validate (if (ctk/instance-root? first-shape)
                           (cond-> [(:id first-shape)]
                             grid-parent?
                             (conj (:parent-id first-shape)))
                           (ctn/get-all-instance-roots objects [(:parent-id first-shape)]))

         changes (if (seq ids-to-validate)
                   (pcb/validate-shapes changes
                                        (:id page)
                                        ids-to-validate
                                        (str "generate-instantiate-component: " component-id
                                             " under parent-id" (or parent-id " root")))
                   changes)]

     [new-shape changes])))

(declare generate-detach-recursive)
(declare generate-advance-nesting-level)
(declare generate-detach-immediate)

(defn generate-detach-instance
  "Generate changes to remove the links between a shape and all its children
  with a component."
  [changes container libraries shape-id]
  (let [shape (ctn/get-shape container shape-id)]
    (shape-log :debug shape-id container
               :msg "Detach instance" :shape-id shape-id :container (:id container))
    (generate-detach-recursive changes container libraries shape-id true (true? (:component-root shape)))))

(defn- generate-detach-recursive
  [changes container libraries shape-id first component-root?]
  (let [shape (ctn/get-shape container shape-id)]
    (shape-log :trace shape-id container
               :msg "  Processing" :shape-id shape-id)
    (if (and (ctk/instance-head? shape) (not first))
      ; Subinstances are not detached
      (cond-> changes
        component-root?
        ; If the initial shape was component-root, first level subinstances are converted in top instances
        (pcb/update-shapes [shape-id] #(do (log/trace :msg "  -> promote to root")
                                           (assoc % :component-root true)))

        (some? (ctk/get-swap-slot shape))
        ; First level subinstances of a detached component can't have swap-slot
        (pcb/update-shapes [shape-id] #(do (log/trace :msg "  -> remove swap-slot")
                                           (ctk/remove-swap-slot %)))

        (nil? (ctk/get-swap-slot shape))
        ; Near shape-ref of shape and children need to be advanced one level
        ; (except if the head is already swapped)
        (generate-advance-nesting-level nil container libraries (:id shape)))

      ;; Otherwise, detach the shape and all children
      (let [children-ids (:shapes shape)]
        (log/trace :msg "  -> detach")
        (reduce #(generate-detach-recursive %1 container libraries %2 false component-root?)
                (pcb/update-shapes changes [(:id shape)] ctk/detach-shape)
                children-ids)))))

(defn- generate-advance-nesting-level
  [changes file container libraries shape-id]
  (log/trace :msg "  -> advance-nesting-level")
  (let [detached-ids (atom #{})
        ;; Nested heads swapped in this copy, and their descendants, already
        ;; point to the swapped-in main, so they must not be advanced
        children  (let [objects       (:objects container)
                        swapped-head? #(let [shape (get objects %)]
                                         (and (ctk/instance-head? shape)
                                              (some? (ctk/get-swap-slot shape))))]
                    (->> (cfh/get-children-ids objects shape-id {:ignore-children-fn swapped-head?})
                         (cons shape-id)
                         (map (d/getf objects))))
        skip-near (fn [changes shape]
                    (shape-log :trace (:id shape) container
                               :msg "     * advancing" :shape-id (:id shape))
                    (if (contains? @detached-ids (:id shape))
                      (do (log/trace :msg "       (detached)")
                          changes)
                      (let [ref-shape (ctf/find-ref-shape file container libraries shape {:include-deleted? true})]
                        (cond-> changes
                          (some? (:shape-ref ref-shape))
                          (pcb/update-shapes [(:id shape)] #(do (log/trace :msg (str "       (advanced to " (:shape-ref ref-shape) ")"))
                                                                (assoc % :shape-ref (:shape-ref ref-shape))))

                          ;; When advancing level, the normal touched groups (not swap slots) of the
                          ;; ref-shape must be merged into the current shape, because they refer to
                          ;; the new referenced shape.
                          (some? ref-shape)
                          (pcb/update-shapes
                           [(:id shape)]
                           #(do (log/trace :msg "       (merge touched)")
                                (log/trace :msg (str "       (ref-shape: " (:id ref-shape) ")"))
                                (log/trace :msg (str "       (ref touched: " (:touched ref-shape) ")"))
                                (assoc % :touched
                                       (set/union (:touched shape)
                                                  (ctk/normal-touched-groups ref-shape)))))

                          ;; Swap slot must also be copied if the current shape has not any,
                          ;; except if this is the first level subcopy.
                          (and (some? (ctk/get-swap-slot ref-shape))
                               (nil? (ctk/get-swap-slot shape))
                               (not= (:id shape) shape-id))
                          (pcb/update-shapes [(:id shape)] #(do (log/trace :msg (str "       (got swap-slot " (ctk/get-swap-slot ref-shape) ")"))
                                                                (ctk/set-swap-slot % (ctk/get-swap-slot ref-shape))))

                          ;; If we can't get the ref-shape (e.g. it's in an external library not linked),
                          ;: we can't do a suitable advance. So it's better to detach the shape and all its
                          ;; children (and add to detached-ids so they are not processed again).
                          (nil? ref-shape)
                          (generate-detach-immediate container (:id shape) detached-ids)))))]

    (reduce skip-near changes children)))

(defn- generate-detach-immediate
  [changes container shape-id detached-ids]
  (let [shape-and-children (cfh/get-children-ids-with-self (:objects container) shape-id)]
    (log/trace :msg "       (cannot advance; detach shape and children)")
    (swap! detached-ids #(into % shape-and-children))
    (pcb/update-shapes changes shape-and-children ctk/detach-shape)))

(defn prepare-restore-component
  ([changes library-data component-id current-page]
   (let [component    (ctkl/get-deleted-component library-data component-id)
         page         (or (ctf/get-component-page library-data component)
                          (when (some #(= (:id current-page) %) (:pages library-data)) ;; If the page doesn't belong to the library, it's not valid
                            current-page)
                          (ctpl/get-last-page library-data))]
     (prepare-restore-component changes library-data component-id page nil nil nil nil)))

  ([changes library-data component-id page position old-id parent-id frame-id]
   (let [library-data      (if (pcb/has-library-data? changes)
                             (pcb/get-library-data changes)
                             library-data)
         component         (ctkl/get-deleted-component library-data component-id)
         objects           (if (pcb/has-objects? changes)
                             (pcb/get-objects changes)
                             (:objects page))
         parent            (get objects parent-id)
         main-inst         (get-in component [:objects (:main-instance-id component)])
         inside-component? (some? (ctn/get-instance-root (:objects page) parent))
         shapes            (cfh/get-children-with-self (:objects component) (:main-instance-id component))

         is-variant?       (ctk/is-variant? component)

         orig-pos          (gpt/point (:x main-inst) (:y main-inst))
         delta             (if position
                             (gpt/subtract position orig-pos)
                             (gpt/point 0 0))
         minusdelta        (gpt/point (- (:x delta)) (- (:y delta)))

         moved-shapes      (map #(gsh/move % delta) shapes)

         first-shape       (cond-> (first moved-shapes)
                             (not (nil? parent-id))
                             (assoc :parent-id parent-id)
                             (not (nil? frame-id))
                             (assoc :frame-id frame-id)
                             (and (nil? frame-id) parent (= :frame (:type parent)))
                             (assoc :frame-id parent-id)
                             (and (nil? frame-id) parent (not= :frame (:type parent)))
                             (assoc :frame-id (:frame-id parent))
                             inside-component?
                             (dissoc :component-root)
                             (not inside-component?)
                             (assoc :component-root true))

         restoring-into-parent (get objects (:parent-id first-shape))
         into-variant?         (ctk/is-variant-container? restoring-into-parent)

         changes           (-> changes
                               (pcb/with-page page)
                               (pcb/with-objects (:objects page))
                               (pcb/with-library-data library-data))
         changes           (cond-> (pcb/add-object changes first-shape {:ignore-touched true})
                             (some? old-id) (pcb/amend-last-change #(assoc % :old-id old-id))) ; on copy/paste old id is used later to reorder the paster layers
         changes           (reduce #(pcb/add-object %1 %2 {:ignore-touched true})
                                   changes
                                   (rest moved-shapes))
         changes           (cond-> changes
                             ;; Transform variant info into name when restoring into a parent that is not a variant-container,
                             ;; or when restoring into a variant-container that doesn't exists anymore
                             (and is-variant?
                                  (or (and parent (not (ctk/is-variant-container? parent)))
                                      (nil? restoring-into-parent)))
                             (clvp/generate-make-shapes-no-variant [first-shape])
                             ;; Add variant info and rename when restoring into a variant-container
                             into-variant?
                             (clvp/generate-make-shapes-variant [first-shape] restoring-into-parent))
         changes           (cond-> (pcb/restore-component changes component-id (:id page) minusdelta)
                             ;; generate-make-shapes-variant does not validate, so validate the
                             ;; container with the restored component inside
                             into-variant?
                             (pcb/validate-shapes (:id page)
                                                  [(:id restoring-into-parent)]
                                                  (str "prepare-restore-component: " component-id)))]
     {:changes changes
      :shape (first moved-shapes)})))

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
                  (pcb/concat-changes ;;TODO Remove concat changes
                   changes
                   (generate-sync-container (pcb/empty-changes nil)
                                            asset-type
                                            asset-id
                                            library-id
                                            container
                                            libraries
                                            current-file-id)))))))))

(defn generate-sync-library
  "Generate changes to synchronize all shapes in all components of the
  local library of the given file, that use assets of the given type in
  the given library.

  If an asset id is given, only shapes linked to this particular asset will
  be synchronized.

  If early-return? is true, stops as soon as the first change is generated."
  ([changes file-id asset-type asset-id library-id libraries current-file-id]
   (generate-sync-library changes file-id asset-type asset-id library-id libraries current-file-id false))
  ([changes file-id asset-type asset-id library-id libraries current-file-id early-return?]
   (assert (contains? #{:colors :components :typographies} asset-type))
   (assert (or (nil? asset-id) (uuid? asset-id)))
   (assert (uuid? file-id))
   (assert (uuid? library-id))

   (container-log :info asset-id
                  :msg "Sync local components with library"
                  :asset-type asset-type
                  :asset-id asset-id
                  :file (pretty-file file-id libraries current-file-id)
                  :library (pretty-file library-id libraries current-file-id))

   (let [file (get-in libraries [file-id :data])]
     (loop [local-components (ctkl/components-seq file)
            changes          changes]
       (let [local-component (first local-components)]
         (if (or (nil? local-component)
                 (and early-return? (seq (:redo-changes changes))))
           changes
           (recur (next local-components)
                  (pcb/concat-changes ;;TODO Remove concat changes
                   changes
                   (generate-sync-container (pcb/empty-changes nil)
                                            asset-type
                                            asset-id
                                            library-id
                                            (cfh/make-container local-component :component)
                                            libraries
                                            current-file-id)))))))))

(defn has-newer-copies?
  "Whether the file has copies of components of the given library that a sync
  skips because a newer version wrote their overrides."
  [file-data library-id]
  (boolean
   (some (fn [{:keys [objects]}]
           (some #(and (ctk/uses-library-components? % library-id)
                       (ctn/newer-copy? objects %))
                 (vals objects)))
         (ctf/object-containers-seq file-data))))

(defn- generate-sync-container
  "Generate changes to synchronize all shapes in a particular container (a page
  or a component) that use assets of the given type in the given library."
  [changes asset-type asset-id library-id container libraries current-file-id]

  (if (cfh/page? container)
    (container-log :debug (:id container) :msg "Sync page in local file" :page-id (:id container))
    (container-log :debug (:id container) :msg "Sync component in local library" :component-id (:id container)))

  (let [objects       (:objects container)
        ;; Deepest first, so a copy places its swapped children after their own sync
        linked-shapes (->> (vals objects)
                           (filter #(uses-assets? asset-type asset-id % library-id))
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
                 ;; The shape could have been deleted in previous changes, if this nested component
                 ;; comes from components-v1 era or if there has been some error with the swap slot.
                 ;; In that case, we just skip it.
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

(defmulti uses-assets?
  "Checks if a shape uses some asset of the given type in the given library."
  (fn [asset-type _ _ _] asset-type))

(defmethod uses-assets? :components
  [_ component-id shape library-id]
  (if (nil? component-id)
    (ctk/uses-library-components? shape library-id)
    (ctk/instance-of? shape library-id component-id)))

(defmethod uses-assets? :colors
  [_ color-id shape library-id]
  (if (nil? color-id)
    (cts/uses-library-colors? shape library-id)
    (cts/uses-library-color? shape library-id color-id)))

(defmethod uses-assets? :typographies
  [_ typography-id shape library-id]
  (if (nil? typography-id)
    (cty/uses-library-typographies? shape library-id)
    (cty/uses-library-typography? shape library-id typography-id)))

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

  ;; Synchronize a shape that uses some colors of the library. The value of the
  ;; color in the library is copied to the shape.
  (let [library-colors (get-in libraries [library-id :data :colors])]
    (pcb/update-shapes changes
                       [(:id shape)]
                       #(ctl/sync-colors % library-id library-colors))))

(defmethod generate-sync-shape :typographies
  [_ changes library-id container shape libraries _]
  (shape-log :debug (:id shape) nil :msg "Sync typographies of shape" :shape (:name shape))

  ;; Synchronize a shape that uses some typographies of the library. The attributes
  ;; of the typography are copied to the shape."
  (let [typographies  (get-in libraries [library-id :data :typographies])
        update-node (fn [node]
                      (if-let [typography (get typographies (:typography-ref-id node))]
                        (merge node (dissoc typography :name :id))
                        (dissoc node :typography-ref-id
                                :typography-ref-file)))]
    (generate-sync-text-shape changes shape container update-node)))

(defn- generate-sync-text-shape
  [changes shape container update-node]
  (let [old-content (:content shape)
        new-content (txt/transform-nodes update-node old-content)

        redo-change
        (make-change
         container
         {:type :mod-obj
          :id (:id shape)
          :operations [{:type :set
                        :attr :content
                        :val new-content}
                       {:type :set
                        :attr :position-data
                        :val nil}]})

        undo-change
        (make-change
         container
         {:type :mod-obj
          :id (:id shape)
          :operations [{:type :set
                        :attr :content
                        :val old-content}
                       {:type :set
                        :attr :position-data
                        :val nil}]})

        changes'    (-> changes
                        (update :redo-changes conj redo-change)
                        (update :undo-changes conj undo-change))]

    (if (= new-content old-content)
      changes
      (-> changes'
          (pcb/apply-changes-local)))))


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

(defn- find-near-main
  "The nearest copy head around `shape` whose main has the shape that `shape`
  refers to, with that main: `:root-inst`, `:root-main`, `:component`, `:library` (the data
  of its file) and `:container` (where the main is)."
  [file libraries container shape]
  (some (fn [head]
          (let [library   (:data (ctf/find-component-file file libraries (:component-file head)))
                component (when (some? library)
                            (ctkl/get-component library (:component-id head) true))]
            (when (and (some? component)
                       (some? (ctf/get-ref-shape library component shape)))
              {:root-inst head
               :root-main (ctf/get-component-root library component)
               :component component
               :library library
               :container (ctf/get-component-container library component)})))
        (reverse (ctn/get-parent-copy-heads (:objects container) shape))))

(defn- follow-newer-copy-head
  "Generate changes to make a nested head of a copy that the sync skips follow
  the shape it refers to, if the main swapped or detached it. If that changes
  its content, it gets the one of the main."
  [changes file libraries container head-id]
  (let [container (assoc container :objects (pcb/get-objects changes))
        head      (ctn/get-shape container head-id)
        near-main (when (some? head)
                    (find-near-main file libraries container head))
        ref-shape (when (some? near-main)
                    (ctn/get-shape (:container near-main) (:shape-ref head)))
        detached? (and (some? ref-shape)
                       (not (ctk/instance-head? ref-shape)))
        swapped?  (and (some? ref-shape)
                       (not detached?)
                       (not (ctk/newer-swap? head))
                       (or (not= (:component-id head) (:component-id ref-shape))
                           (not= (:component-file head) (:component-file ref-shape))))]
    (if-not (or detached? swapped?)
      changes
      (let [changes   (-> changes
                          (pcb/update-shapes [head-id]
                                             #(if detached?
                                                (-> (ctk/unhead-shape %)
                                                    (d/update-when :touched disj :swap-group))
                                                (assoc %
                                                       :component-id (:component-id ref-shape)
                                                       :component-file (:component-file ref-shape)))
                                             {:ignore-touched true})
                          (pcb/apply-changes-local))
            container (assoc container :objects (pcb/get-objects changes))
            {:keys [root-inst root-main component library]} near-main]
        (if (and detached? (not (ctk/newer-swap? head)))
          changes
          (cond-> (generate-sync-shape-direct-recursive changes container
                                                        (ctn/get-shape container head-id)
                                                        component library file libraries ref-shape
                                                        root-inst root-main false false nil)
            ;; The step above fills the cells only if the head was a grid before it
            (ctsl/grid-layout? ref-shape)
            (update-grid-copy-attrs head-id ref-shape library component true)

            :always
            (pcb/apply-changes-local)))))))

(defn- lost-swap?
  "Whether the main around `shape`, a swap of this version, no longer has the
  shape it replaced. It can't be known if that main is missing."
  [file libraries container shape]
  (let [parent    (ctn/get-shape container (:parent-id shape))
        ;; The content of a newer swap comes from the main of its component, not
        ;; from the shape that the swap refers to
        parent    (cond-> parent
                    (ctk/newer-swap? parent)
                    (assoc :shape-ref
                           (:main-instance-id
                            (ctf/resolve-component parent file libraries :include-deleted? true))))
        near-main (find-near-main file libraries container parent)
        container (:container near-main)
        slot      (ctk/get-swap-slot shape)
        replaced? #(or (= slot (:id %))
                       (= slot (ctf/find-swap-slot % container file libraries)))]
    (and (some? near-main)
         ;; The replaced shape is almost always in the same parent, and looking
         ;; for the slot of every shape of the main is slow
         (not-any? replaced? (ctn/get-direct-children container
                                                      (ctn/get-shape container (:shape-ref parent))))
         (not-any? replaced? (cfh/get-children (:objects container)
                                               (:id (:root-main near-main)))))))

(defn- lost-ref?
  "Whether the main no longer has the shape that `shape` refers to, or replaced.
  It can't be known when the library of a component around it is missing."
  [file libraries container shape]
  (and (some? (:shape-ref shape))
       (if (some? (ctk/get-swap-slot shape))
         (lost-swap? file libraries container shape)
         (nil? (ctf/find-ref-shape file container libraries shape :include-deleted? true)))
       (every? #(some? (ctf/resolve-component % file libraries :include-deleted? true))
               (ctn/get-parent-heads (:objects container) shape))))

(defn- remove-lost-shapes
  "Generate changes to remove from the children of a copy, at any depth, the
  shapes that its main no longer has."
  [changes file libraries container shape-id]
  (reduce (fn [changes child-id]
            (let [child (ctn/get-shape container child-id)]
              (if (lost-ref? file libraries container child)
                (remove-shape changes child container true)
                (remove-lost-shapes changes file libraries container child-id))))
          changes
          (:shapes (ctn/get-shape container shape-id))))

(defn- stale-grid?
  "Whether the cells of the grid have shapes that aren't its children any more."
  [shape]
  (and (ctsl/grid-layout? shape)
       (let [child? (set (:shapes shape))]
         (not-every? child? (mapcat :shapes (vals (:layout-grid-cells shape)))))))

(defn- generate-sync-newer-copy
  "Generate changes to make a copy that the sync skips (see `ctn/newer-copy?`)
  follow its main only where it would be invalid: the nested heads that the main
  swapped or detached and the shapes that it no longer has. The rest stays as it
  is until a newer version syncs it."
  [changes file libraries container shape-inst]
  (let [head-ids (->> (cfh/get-children (:objects container) (:id shape-inst))
                      (filter ctk/subcopy-head?)
                      (map :id))
        changes  (reduce #(follow-newer-copy-head %1 file libraries container %2)
                         changes
                         head-ids)
        changes  (-> changes
                     (remove-lost-shapes file libraries
                                         (assoc container :objects (pcb/get-objects changes))
                                         (:id shape-inst))
                     (pcb/apply-changes-local))
        grid-ids (->> (cfh/get-children-with-self (pcb/get-objects changes) (:id shape-inst))
                      (filter stale-grid?)
                      (map :id))]
    (-> changes
        (pcb/update-shapes grid-ids ctsl/assign-cells {:ignore-touched true :with-objects? true})
        (pcb/apply-changes-local))))

(defn generate-sync-shape-direct
  "Generate changes to synchronize one shape that is the root of a component
  instance, and all its children, from the given component. In a copy with
  overrides written by a newer version, a sync only does what keeps it valid
  (see `generate-sync-newer-copy`) and a reset does nothing."
  [changes file libraries container shape-id reset?]
  (shape-log :debug shape-id container
             :msg "Sync shape direct" :shape-inst (str shape-id) :reset? reset?)
  (let [shape-inst (ctn/get-shape container shape-id)
        library    (dm/get-in libraries [(:component-file shape-inst) :data])
        component  (ctkl/get-component library (:component-id shape-inst) true)]
    (cond
      ;; In a normal sync, we don't want to sync remote mains, only direct/near.
      ;; A newer swap refers to the shape it replaces, but it's near its own main.
      (not (and (ctk/in-component-copy? shape-inst)
                (or reset?
                    (ctk/newer-swap? shape-inst)
                    (ctf/direct-copy? shape-inst component container nil libraries))))
      changes

      (ctn/newer-copy? (:objects container) shape-inst)
      (if reset?
        changes
        (let [changes (generate-sync-newer-copy changes file libraries container shape-inst)
              objects (pcb/get-objects changes)]
          ;; Without its newer overrides, the copy syncs as any other
          (if (ctn/newer-copy? objects shape-inst)
            changes
            (recur changes file libraries (assoc container :objects objects) shape-id reset?))))

      :else
      (let [shape-main (when component
                         (if reset?
                           ;; the reset is against the ref-shape, not against the original shape of the component
                           (ctf/find-ref-shape file container libraries shape-inst)
                           (ctf/get-ref-shape library component shape-inst)))

            initial-root?  (:component-root shape-inst)

            root-inst      shape-inst
            root-main      shape-main]

        (if component
          (generate-sync-shape-direct-recursive changes
                                                container
                                                shape-inst
                                                component
                                                library
                                                file
                                                libraries
                                                shape-main
                                                root-inst
                                                root-main
                                                reset?
                                                initial-root?
                                                nil)

          ;; If the component is not found, because the master component has been
          ;; deleted or the library unlinked, do nothing.
          changes)))))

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
  (gpt/subtract (grc/rect->point (:selrect (ctk/reposition-shape origin-shape origin-root dest-root)))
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

(defn- resize-with-parent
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

(defn- generate-sync-shape-direct-recursive
  "Syncs `shape-inst` and its children from `shape-main`. `parent-change` is
  the geometry of the parent of `shape-inst` before and after the sync, or
  nil."
  [changes container shape-inst component library file libraries shape-main root-inst root-main reset? initial-root? parent-change]
  (shape-log :debug (:id shape-inst) container
             :msg "Sync shape direct recursive"
             :shape-inst (str (:name shape-inst) " " (pretty-uuid (:id shape-inst)))
             :component (:name component))

  (if (nil? shape-main)
    ;; This should not occur, but protect against it in any case
    changes
    (let [omit-touched?        (not reset?)
          clear-remote-synced? (and initial-root? reset?)
          set-remote-synced?   (and (not initial-root?) reset?)
          geometry-kept?       (and omit-touched?
                                    (ctk/touched-group? shape-inst :geometry-group))
          main-geometry        (ctk/reposition-shape shape-main root-main root-inst)
          follow-modifiers     (when (and geometry-kept? (some? parent-change))
                                 (let [[parent-before parent-after] parent-change]
                                   (follow-parent-modifiers shape-inst parent-before parent-after)))
          shape-after          (cond
                                 (not geometry-kept?)   main-geometry
                                 (some? follow-modifiers) (gsh/transform-shape shape-inst follow-modifiers)
                                 :else                  shape-inst)
          ;; Offset between where the sync leaves shape-inst and where the main puts it
          main-gap             (gpt/subtract (grc/rect->point (:selrect shape-after))
                                             (grc/rect->point (:selrect main-geometry)))
          changes
          (cond-> changes
            :always
            (update-attrs shape-inst
                          shape-main
                          root-inst
                          root-main
                          container
                          omit-touched?)

            (and (some? follow-modifiers) (not (ctm/empty? follow-modifiers)))
            (update-geometry-untouched [(:id shape-inst)]
                                       #(gsh/transform-shape % follow-modifiers)
                                       container)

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

            clear-remote-synced?
            (change-remote-synced shape-inst container nil)

            set-remote-synced?
            (change-remote-synced shape-inst container true))

          component-container (find-main-container container shape-inst shape-main library file libraries component)

          children-inst       (vec (ctn/get-direct-children container shape-inst))
          children-main       (vec (ctn/get-direct-children component-container shape-main))

          only-inst (fn [changes child-inst]
                      (shape-log :trace (:id child-inst) container
                                 :msg "Only inst"
                                 :child-inst (str (:name child-inst) " " (pretty-uuid (:id child-inst))))
                      (if-not (and omit-touched?
                                   (contains? (:touched shape-inst)
                                              :shapes-group))
                        (remove-shape changes
                                      child-inst
                                      container
                                      omit-touched?)
                        changes))

          only-main (fn [changes child-main]
                      (shape-log :trace (:id child-main) component-container
                                 :msg "Only main"
                                 :child-main (str (:name child-main) " " (pretty-uuid (:id child-main))))
                      (if-not (and omit-touched?
                                   (contains? (:touched shape-inst)
                                              :shapes-group))
                        (add-shape-to-instance changes
                                               child-main
                                               (d/index-of children-main
                                                           child-main)
                                               component-container
                                               container
                                               root-inst
                                               root-main
                                               omit-touched?
                                               set-remote-synced?)
                        changes))

          both (fn [changes child-inst child-main]
                 (shape-log :trace (:id child-inst) container
                            :msg "Both"
                            :child-inst (str (:name child-inst) " " (pretty-uuid (:id child-inst)))
                            :child-main (str (:name child-main) " " (pretty-uuid (:id child-main))))
                 (generate-sync-shape-direct-recursive changes
                                                       container
                                                       child-inst
                                                       component
                                                       library
                                                       file
                                                       libraries
                                                       child-main
                                                       root-inst
                                                       root-main
                                                       reset?
                                                       initial-root?
                                                       [shape-inst shape-after]))

          swapped (fn [changes child-inst child-main]
                    (shape-log :trace (:id child-inst) container
                               :msg "Match slot"
                               :child-inst (str (:name child-inst) " " (pretty-uuid (:id child-inst)))
                               :child-main (str (:name child-main) " " (pretty-uuid (:id child-main))))
                    ;; A swapped child follows its parent and, if the user didn't move it,
                    ;; goes to the place of the slot's occupant in the main
                    (generate-follow-parent changes container child-inst shape-inst shape-after
                                            (when-not (ctk/touched-group? child-inst :geometry-group)
                                              #(gpt/add (geometry-sync-delta % child-main root-inst root-main)
                                                        main-gap))))

          moved (fn [changes child-inst child-main]
                  (shape-log :trace (:id child-inst) container
                             :msg "Move"
                             :child-inst (str (:name child-inst) " " (pretty-uuid (:id child-inst)))
                             :child-main (str (:name child-main) " " (pretty-uuid (:id child-main))))
                  (move-shape
                   changes
                   child-inst
                   (d/index-of children-inst child-inst)
                   (d/index-of children-main child-main)
                   container
                   omit-touched?))

          changes
          (compare-children changes
                            shape-inst
                            children-inst
                            children-main
                            container
                            component-container
                            file
                            libraries
                            only-inst
                            only-main
                            both
                            swapped
                            moved
                            false
                            reset?)

          changes
          (cond-> changes
            (ctsl/grid-layout? shape-inst)
            (update-grid-copy-attrs
             (:id shape-inst)
             shape-main
             library
             component
             omit-touched?))]

      changes)))

(defn generate-rename-component
  "Generate the changes for rename the component with the given id, in the current file library."
  [changes id new-name library-data]
  (let [[path name]   (cpn/split-group-name new-name)]
    (-> changes
        (pcb/with-library-data library-data)
        (pcb/update-component id #(assoc % :path path :name name)))))

(defn generate-sync-shape-inverse
  "Generate changes to update the component a shape is linked to, from
  the values in the shape and all its children. A copy with overrides written
  by a newer version generates no changes."
  [changes file libraries container shape-id]
  (shape-log :debug shape-id container :msg "Sync shape inverse" :shape (str shape-id))
  (let [shape-inst     (ctn/get-shape container shape-id)
        library        (dm/get-in libraries [(:component-file shape-inst) :data])
        component      (when-not (ctn/newer-copy? (:objects container) shape-inst)
                         (ctkl/get-component library (:component-id shape-inst)))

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
                         (generate-sync-shape-inverse-recursive changes
                                                                container
                                                                shape-inst
                                                                component
                                                                library
                                                                file
                                                                libraries
                                                                shape-main
                                                                root-inst
                                                                root-main
                                                                initial-root?)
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

(defn- generate-sync-shape-inverse-recursive
  [changes container shape-inst component library file libraries shape-main root-inst root-main initial-root?]
  (shape-log :trace (:id shape-inst) container
             :msg "Sync shape inverse recursive"
             :shape (str (:name shape-inst))
             :component (:name component))

  (if (nil? shape-main)
    ;; This should not occur, but protect against it in any case
    changes
    (let [component-container  (ctf/get-component-container library component)

          omit-touched?        false
          set-remote-synced?   (not initial-root?)
          clear-remote-synced? initial-root?

          changes (cond-> changes
                    :always
                    (-> (update-attrs shape-main
                                      shape-inst
                                      root-main
                                      root-inst
                                      component-container
                                      omit-touched?)
                        (change-touched shape-inst
                                        shape-main
                                        container
                                        {:reset-touched? true})
                        (change-touched shape-main
                                        shape-inst
                                        component-container
                                        {:copy-touched? true}))

                    (ctsl/flex-layout? shape-main)
                    (update-flex-child-main-attrs shape-main
                                                  shape-inst
                                                  component-container
                                                  container
                                                  omit-touched?)

                    (ctsl/grid-layout? shape-main)
                    (update-grid-main-attrs shape-main
                                            shape-inst
                                            component-container
                                            container
                                            omit-touched?)

                    clear-remote-synced?
                    (change-remote-synced shape-inst container nil)

                    set-remote-synced?
                    (change-remote-synced shape-inst container true))

          children-inst   (mapv #(ctn/get-shape container %)
                                (:shapes shape-inst))
          children-main   (mapv #(ctn/get-shape component-container %)
                                (:shapes shape-main))

          only-inst (fn [changes child-inst]
                      (add-shape-to-main changes
                                         child-inst
                                         (d/index-of children-inst
                                                     child-inst)
                                         component
                                         component-container
                                         container
                                         root-inst
                                         root-main))

          only-main (fn [changes child-main]
                      (remove-shape changes
                                    child-main
                                    component-container
                                    false))

          both (fn [changes child-inst child-main]
                 (generate-sync-shape-inverse-recursive changes
                                                        container
                                                        child-inst
                                                        component
                                                        library
                                                        file
                                                        libraries
                                                        child-main
                                                        root-inst
                                                        root-main
                                                        initial-root?))

          swapped (fn [changes child-inst child-main]
                    (shape-log :trace (:id child-inst) container
                               :msg "Match slot"
                               :child-inst (str (:name child-inst) " " (pretty-uuid (:id child-inst)))
                               :child-main (str (:name child-main) " " (pretty-uuid (:id child-main))))
                    ;; For now we don't make any sync here.
                    changes)

          moved (fn [changes child-inst child-main]
                  (move-shape
                   changes
                   child-main
                   (d/index-of children-main child-main)
                   (d/index-of children-inst child-inst)
                   component-container
                   false))

          changes
          (compare-children changes
                            shape-inst
                            children-inst
                            children-main
                            container
                            component-container
                            file
                            libraries
                            only-inst
                            only-main
                            both
                            swapped
                            moved
                            true
                            true)

          ;; The inverse sync may be made on a component that is inside a
          ;; remote library. We need to separate changes that are from
          ;; local and remote files.
          check-local (fn [change]
                        (cond-> change
                          (= (:id change) (:id shape-inst))
                          (assoc :local-change? true)))]

      (-> changes
          (update :redo-changes (partial mapv check-local))
          (update :undo-changes (partial map check-local))))))


;; ---- Operation generation helpers ----

(defn- compare-children
  [changes shape-inst children-inst children-main container-inst container-main file libraries only-inst-cb only-main-cb both-cb swapped-cb moved-cb inverse? reset?]
  (shape-log :trace (:id shape-inst) container-inst :msg "Compare children")
  (loop [children-inst (seq (or children-inst []))
         children-main (seq (or children-main []))
         changes       changes]
    (let [child-inst (first children-inst)
          child-main (first children-main)]
      (shape-log :trace (:id shape-inst) container-inst
                 :msg "Comparing"
                 :main (str (:name child-main) " " (pretty-uuid (:id child-main)))
                 :inst (str (:name child-inst) " " (pretty-uuid (:id child-inst))))
      (cond
        (and (nil? child-inst) (nil? child-main))
        changes

        (nil? child-inst)
        (reduce only-main-cb changes children-main)

        (nil? child-main)
        (reduce only-inst-cb changes children-inst)

        :else
        (if (or (ctk/is-main-of? child-main child-inst)
                (and (ctf/match-swap-slot? child-main child-inst container-inst container-main file libraries)
                     (not reset?)))
          (recur (next children-inst)
                 (next children-main)
                 (if (ctk/is-main-of? child-main child-inst)
                   (both-cb changes child-inst child-main)
                   (swapped-cb changes child-inst child-main)))

          (let [child-inst' (d/seek #(or (ctk/is-main-of? child-main %)
                                         (and (ctf/match-swap-slot? child-main % container-inst container-main file libraries)
                                              (not reset?)))
                                    children-inst)
                child-main' (d/seek #(or (ctk/is-main-of? % child-inst)
                                         (and (ctf/match-swap-slot? % child-inst container-inst container-main file libraries)
                                              (not reset?)))
                                    children-main)]
            (cond
              (nil? child-inst')
              (recur children-inst
                     (next children-main)
                     (only-main-cb changes child-main))

              (nil? child-main')
              (recur (next children-inst)
                     children-main
                     (only-inst-cb changes child-inst))

              :else
              (if inverse?
                (let [is-main? (ctk/is-main-of? child-main' child-inst)]
                  (recur (next children-inst)
                         (remove #(= (:id %) (:id child-main')) children-main)
                         (cond-> changes
                           is-main?
                           (both-cb child-inst child-main')
                           (not is-main?)
                           (swapped-cb child-inst child-main')
                           :always
                           (moved-cb child-inst child-main'))))
                (let [is-main? (ctk/is-main-of? child-main child-inst')]
                  (recur (remove #(= (:id %) (:id child-inst')) children-inst)
                         (next children-main)
                         (cond-> changes
                           is-main?
                           (both-cb child-inst' child-main)
                           (not is-main?)
                           (swapped-cb child-inst' child-main)
                           :always
                           (moved-cb child-inst' child-main))))))))))))

(defn- add-shape-to-instance
  [changes component-shape index component-page container root-instance root-main omit-touched? set-remote-synced?]
  (shape-log :info (:id component-shape) component-page
             :msg (str "ADD [P " (pretty-uuid (:id container)) "] "
                       (:name component-shape)
                       " "
                       (pretty-uuid (:id component-shape))))
  (let [component-parent-shape (ctn/get-shape component-page (:parent-id component-shape))
        ;; A newer swap refers to the shape it replaces, but has other content
        parent-shape           (d/seek #(and (ctk/is-main-of? component-parent-shape %)
                                             (not (ctk/newer-swap? %)))
                                       (cfh/get-children-with-self (:objects container)
                                                                   (:id root-instance)))
        all-parents            (into [(:id parent-shape)]
                                     (cfh/get-parent-ids (:objects container)
                                                         (:id parent-shape)))

        update-new-shape (fn [new-shape original-shape]
                           (let [new-shape (ctk/reposition-shape new-shape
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

    (if (and (ctk/touched-group? parent-shape :shapes-group) omit-touched?)
      changes
      (-> changes'
          (pcb/apply-changes-local)))))

(defn- add-shape-to-main
  [changes shape index component component-container page root-instance root-main]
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

        update-new-shape (fn [new-shape _original-shape]
                           (ctk/reposition-shape new-shape
                                                 root-instance
                                                 root-main))

        update-original-shape (fn [original-shape new-shape]
                                (assoc original-shape
                                       :shape-ref (:id new-shape)))

        [_new-shape new-shapes updated-shapes]
        (ctst/clone-shape shape
                          (:id component-parent-shape)
                          (get page :objects)
                          :update-new-shape update-new-shape
                          :update-original-shape update-original-shape
                          :frame-id (if (cfh/frame-shape? component-parent-shape)
                                      (:id component-parent-shape)
                                      (:frame-id component-parent-shape)))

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
  [changes shape container omit-touched?]
  (shape-log :info (:id shape) container
             :msg (str "REMOVE-SHAPE "
                       (if (cfh/page? container) "[P " "[C ")
                       (pretty-uuid (:id container)) "] "
                       (:name shape)
                       " "
                       (pretty-uuid (:id shape))))
  (let [objects    (get container :objects)
        parents    (cfh/get-parent-ids objects (:id shape))
        parent     (first parents)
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

    (if (and (ctk/touched-group? parent :shapes-group) omit-touched?)
      changes
      (-> changes'
          (pcb/apply-changes-local)))))

(defn- move-shape
  [changes shape index-before index-after container omit-touched?]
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
  (let [parent (ctn/get-shape container (:parent-id shape))

        changes' (-> changes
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
                                                  :allow-altering-copies true})))]

    (if (and (ctk/touched-group? parent :shapes-group) omit-touched?)
      changes
      (-> changes'
          (pcb/apply-changes-local)))))

(defn change-touched
  [changes dest-shape origin-shape container
   {:keys [reset-touched? copy-touched?] :as options}]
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
   in the origin shape to the dest shape (applying or removing as necessary),
   with the values the origin shape was set to.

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

        redo-ops     (cond-> []
                       (not= dest-tokens dest-tokens')
                       (conj {:type :set
                              :attr :applied-tokens
                              :val dest-tokens'
                              :ignore-touched true})
                       (seq values)
                       (conj {:type :set-token-values
                              :values values}))
        undo-ops     (cond-> []
                       (not= dest-tokens dest-tokens')
                       (conj {:type :set
                              :attr :applied-tokens
                              :val dest-tokens
                              :ignore-touched true})
                       (seq values)
                       (conj {:type :set-token-values
                              :values old-values}))]
    (if (empty? redo-ops)
      changes
      (-> changes
          (update :redo-changes conj (make-change
                                      container
                                      {:type :mod-obj
                                       :id (:id dest-shape)
                                       :operations redo-ops}))
          (update :undo-changes conj (make-change
                                      container
                                      {:type :mod-obj
                                       :id (:id dest-shape)
                                       :operations undo-ops}))
          (pcb/apply-changes-local)))))

(defn- generate-update-tokens
  [changes container dest-shape origin-shape touched omit-touched? valid-attrs]
  ;; valid-attrs is a set of attrs to consider on the update. If it is nil, it will consider all the attrs
  (let [attrs
        (->> (keys ctk/sync-attrs)
             ;; We don't update the flex-child attrs
             (remove #(= :layout-grid-cells %)))

        applied-tokens
        (reduce (fn [applied-tokens attr]
                  (let [sync-group  (or (ctk/resolve-sync-group (:type origin-shape) attr)
                                        (ctk/resolve-sync-group (:type dest-shape) attr))
                        token-attrs (cto/shape-attr->token-attrs attr)]
                    (if  (and (or (not omit-touched?) (not (touched sync-group)))
                              (or (empty? valid-attrs) (contains? valid-attrs attr)))
                      (into applied-tokens token-attrs)
                      applied-tokens)))
                #{}
                attrs)]
    (cond-> changes
      (seq applied-tokens)
      (update-tokens container dest-shape origin-shape applied-tokens))))

(defn- add-update-attr-changes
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
        ;; Conj reg before mod, so undo restores the shape and then its
        ;; parents. Do not append with concat: it nests one lazy seq per
        ;; shape and overflows the stack on big syncs.
        (update :undo-changes conj
                (make-change
                 container
                 {:type :reg-objects
                  :shapes all-parents})
                (make-change
                 container
                 {:type :mod-obj
                  :id (:id dest-shape)
                  :operations (vec uoperations)}))
        (pcb/apply-changes-local))))


(defn- text-fits?
  "Whether the paragraphs and runs of `main-content` have a place for all the
  text of `content`. A newer version marks the ones added in a copy only as
  `:text-content-text`."
  [content main-content]
  (= (txt/content->text content)
     (txt/content->text (txt/copy-text-keys content main-content))))

(defn- text-change-value
  [touched-content   ;; The :content of the copy text before updating
   untouched-content ;; The :content of the main component
   touched]

  (let [main-comps-diff (txt/get-diff-type touched-content untouched-content)
        diff-structure? (contains? main-comps-diff :text-content-structure)

        touched-attrs       (txt/get-first-paragraph-text-attrs touched-content)
        ;; Have touched content an uniform style?
        thed-unif-style?    (txt/equal-attrs? touched-content touched-attrs)

        untouched-attrs     (txt/get-first-paragraph-text-attrs untouched-content)
        ;; Have untouched content an uniform style?
        untched-unif-style? (txt/equal-attrs? untouched-content untouched-attrs)]
    (cond
      ;; Both text and attrs has been touched, keep the
      ;; touched-content
      (and (touched :text-content-text) (touched :text-content-attribute))
      touched-content

      (or (touched :text-content-structure)
          (and (touched :text-content-text)
               (not (text-fits? touched-content untouched-content))))
      ;; Special case for adding or removing paragraphs:
      ;; If the structure has been touched, but the attrs don't,
      ;; and both have uniform attributes, we keep the touched-content structure and
      ;; texts, updating its attrs to make them like the untouched-content
      (if (and (not (touched :text-content-attribute)) thed-unif-style? untched-unif-style?)
        (txt/copy-attrs-keys touched-content untouched-attrs)
        ;; In other case, we keep the touched content
        touched-content)

      (touched :text-content-text)
      ;; Keep the texts touched in touched-content, so copy the
      ;; texts from touched-content into untouched-content
      (txt/copy-text-keys touched-content untouched-content)

      (touched :text-content-attribute)
      ;; The untouched content has a different structure, but the touched content had't
      ;; touched the structure
      (if diff-structure?
        ;; If both have uniform attributes, we keep the untouched-content structure and
        ;; texts, updating its attrs to make them like the touched-content
        (if (and thed-unif-style? untched-unif-style?)
          (txt/copy-attrs-keys untouched-content touched-attrs)
          ;; In other case, we keep the touched content
          touched-content)

        ;; Keep the attrs touched in touched-content, so copy the
        ;; texts from untouched-content into touched-content
        (txt/copy-text-keys untouched-content touched-content))


      ;; Nothing is touched
      :else
      untouched-content)))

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
        origin-shape (ctk/reposition-shape origin-shape origin-root dest-root)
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
                       (with-own-text-size (assoc dest-shape :grow-type synced-grow)))]

    (loop [attrs ctk/updatable-attrs
           roperations []
           uoperations '()]

      (let [attr (first attrs)]

        (if (nil? attr)
          (let [[roperations uoperations]
                (reset-stale-position-data roperations uoperations dest-shape)]
            (cond-> changes
              (seq roperations)
              (add-update-attr-changes dest-shape container roperations uoperations)
              :always
              (check-detached-main dest-shape origin-shape)
              :always
              (check-swapped-main dest-shape origin-shape)
              :always
              (generate-update-tokens container dest-shape origin-shape touched omit-touched? nil)))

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

                skip-operations?
                (or (ctk/attr-equal? attr origin-shape dest-shape)
                    (and (touched sync-group)
                         omit-touched?
                         ;; When it is a text-partial-change, we should generate operations
                         ;; even when omit-touched? is true, but updating only the text or
                         ;; the attributes, omiting the other part
                         (not text-content-change?)))

                attr-val
                (when-not skip-operations?
                  (cond
                    ;; If position data changes and the geometry group is touched
                    ;; we need to put to nil so we can regenerate it
                    reset-pos-data?
                    nil

                    text-content-change?
                    (text-change-value (:content dest-shape)
                                       (:content origin-shape)
                                       touched)

                    :else
                    (get origin-shape attr)))

                [skip-operations? attr-val]
                (cond
                  (and (= attr :content)
                       (not= synced-type (:type origin-shape)))
                  [true nil]

                  (not= attr :bool-type)
                  [skip-operations? attr-val]

                  (not= synced-type :bool)
                  [false nil]

                  (nil? attr-val)
                  [true nil]

                  :else
                  [skip-operations? attr-val])

                ;; If the final attr-value is the actual value, skip
                skip-operations?
                (or skip-operations?
                    (= attr-val (get dest-shape attr)))

                ;; On a text-partial-change, we want to force a position-data reset
                ;; so it's calculated again
                [roperations uoperations]
                (if (and text-content-change? (not skip-operations?))
                  (add-update-attr-operations :position-data dest-shape roperations uoperations nil)
                  [roperations uoperations])

                [roperations' uoperations']
                (if skip-operations?
                  [roperations uoperations]
                  (add-update-attr-operations attr dest-shape roperations uoperations attr-val))]
            (recur (next attrs)
                   roperations'
                   uoperations')))))))

(defn- set-path-new-values
  [current-shape prev-shape transform]
  (let [new-content   (segment/transform-content
                       (:content current-shape)
                       (gmt/transform-in (gpt/point 0 0) transform))
        new-points    (-> (segment/content->selrect new-content)
                          (grc/rect->points))
        points-center (gco/points->center new-points)
        new-selrect   (gsh/calculate-selrect new-points points-center)
        shape         (assoc current-shape
                             :content new-content
                             :points new-points
                             :selrect new-selrect)

        prev-center   (segment/content-center (:content prev-shape))
        delta         (gpt/subtract points-center (first new-points))
        new-pos       (gpt/subtract prev-center delta)]
    (gsh/absolute-move shape new-pos)))

(defn- switch-path-change-value
  [prev-shape           ; The shape before the switch
   current-shape        ; The shape after the switch (a clean copy)
   ref-shape            ; The referenced shape on the main component
                        ; before the switch
   attr]
  (let [old-width (-> ref-shape :selrect :width)
        new-width (-> prev-shape :selrect :width)

        old-height (-> ref-shape :selrect :height)
        new-height (-> prev-shape :selrect :height)

        transform (-> (gpt/point (/ new-width old-width)
                                 (/ new-height old-height))
                      (gmt/scale-matrix))

        shape     (set-path-new-values current-shape prev-shape transform)]
    (get shape attr)))


(defn- switch-text-change-value
  [prev-content         ; The :content of the text before the switch
   current-content      ; The :content of the text after the switch (a clean copy)
   ref-content touched] ; The :content of the referenced text on the main component before the switch
  (let [;; We need the differences between the contents on the main
        ;; components. current-content is the content of a clean copy,
        ;; so for all effects its the same as the content on its main
        main-comps-diff      (txt/get-diff-type ref-content current-content)
        can-keep-text?       (not (contains? main-comps-diff :text-content-text))
        can-keep-attr?       (not (contains? main-comps-diff :text-content-attribute))
        main-diff-structure? (contains? main-comps-diff :text-content-structure)

        current-attrs        (txt/get-first-paragraph-text-attrs current-content)
        ;; Have current content an uniform style?
        curr-unif-style?     (txt/equal-attrs? current-content current-attrs)
        prev-attrs           (txt/get-first-paragraph-text-attrs prev-content)
        ;; Have prev content an uniform style?
        prev-unif-style?     (txt/equal-attrs? prev-content prev-attrs)
        ref-attrs            (txt/get-first-paragraph-text-attrs ref-content)
        ;; Have ref content an uniform style?
        ref-unif-style?      (txt/equal-attrs? ref-content ref-attrs)]
    (cond
      ;; When the main components have a difference in structure
      ;; (different number of paragraph or text entries)
      main-diff-structure?
      ;; Special case for adding or removing paragraphs:
      ;; If the structure has changed between ref-content and current-content,
      ;; but each one have uniform attributes, and the attrs on the main
      ;; components were equal, we keep the touched-content structure and
      ;; texts, updating its attrs to make them like the current-content
      (if (and curr-unif-style?
               ref-unif-style?
               prev-unif-style?
               (= ref-attrs current-attrs))
        (txt/copy-attrs-keys current-content prev-attrs)
        ;; In any other case of structure change, we discard all
        ;; the overrides and keep the content of the current-shape
        current-content)

      ;; When the main components are equal, we keep the updated
      ;; content from previous-shape as is
      (and can-keep-text? can-keep-attr?)
      prev-content

      ;; When we can't keep anything, we discard all the
      ;; overrides and keep the content of the current-shape
      (and (not can-keep-text?) (not can-keep-attr?))
      current-content

      ;; Special case for added or removed paragraphs:
      ;; If the structure has changed on current-content, but it has uniform attributes
      ;; and the previous-content also has uniform attributes, and we can keep the changes
      ;; on the text, we keep the touched-content structure and texts, updating
      ;; its attrs to make them like the current-content
      (and (touched :text-content-structure)
           curr-unif-style?
           prev-unif-style?)
      (if can-keep-text?
        (txt/copy-attrs-keys prev-content current-attrs)
        (txt/copy-attrs-keys current-content prev-attrs))

      ;; In any other case of structure change, we discard all
      ;; the overrides and keep the content of the current-shape
      (touched :text-content-structure)
      current-content

      ;; When the text has paragraphs or runs that current-content doesn't,
      ;; and we can keep it, we keep the whole previous-content, with the
      ;; attrs of the current-content if both are uniform
      (and (touched :text-content-text)
           can-keep-text?
           (not (text-fits? prev-content current-content)))
      (if (and curr-unif-style? prev-unif-style?)
        (txt/copy-attrs-keys prev-content current-attrs)
        prev-content)

      ;; When there is a change on :text-content-text,
      ;; and and we can keep it, we copy the texts from
      ;; previous-shape over the attrs of current-shape
      (and
       (touched :text-content-text) can-keep-text?)
      (txt/copy-text-keys prev-content current-content)

      ;; When there is a change on :text-content-attribute,
      ;; and we can keep it, we copy the texts from current-shape
      ;; over the attrs of previous-shape
      (and
       (touched :text-content-attribute) can-keep-attr?)
      (txt/copy-text-keys current-content prev-content)

      ;; In any other case, we discard all the overrides
      ;; and keep the content of the current-shape
      :else
      current-content)))


(defn- switch-fixed-layout-geom-change-value
  [prev-shape           ; The shape before the switch
   current-shape        ; The shape after the switch (a clean copy)
   origin-shape         ; The original shape
   attr]
  ;; When there is a layout with fixed h or v sizing, we need
  ;; to keep the width/height (and recalculate selrect and points)
  (let [prev-width     (-> prev-shape :selrect :width)
        current-width  (-> current-shape :selrect :width)
        origin-width   (-> origin-shape :selrect :width)

        prev-height    (-> prev-shape :selrect :height)
        current-height (-> current-shape :selrect :height)
        origin-height  (-> origin-shape :selrect :height)

        x              (-> current-shape :selrect :x)
        y              (-> current-shape :selrect :y)


        h-sizing       (:layout-item-h-sizing prev-shape)
        v-sizing       (:layout-item-v-sizing prev-shape)

        final-width    (if (= :fix h-sizing)
                         current-width
                         (if (= origin-width current-width)
                           prev-width       ;; same-size: preserve override
                           current-width))  ;; different-size: use new component's

        final-height   (if (= :fix v-sizing)
                         current-height
                         (if (= origin-height current-height)
                           prev-height      ;; same-size: preserve override
                           current-height)) ;; different-size: use new component's

        selrect        (assoc (:selrect current-shape)
                              :width final-width
                              :height final-height
                              :x x
                              :y y
                              :x1 x
                              :y1 y
                              :x2 (+ x final-width)
                              :y2 (+ y final-height))]

    (case attr
      :width
      final-width

      :height
      final-height

      :selrect
      selrect

      :points
      (-> selrect
          (grc/rect->points)
          (gsh/transform-points
           (grc/rect->center selrect)
           (or (:transform current-shape) (gmt/matrix)))))))


(defn- switch-geom-change-value
  [prev-shape current-shape attr]
  ;; Composite geometry stores absolute coordinates. When preserving a size
  ;; override across variants, keep the target variant's position and only carry
  ;; the previous dimensions; otherwise :x/:y can disagree with :selrect/:points.
  (let [prev-selrect (:selrect prev-shape)
        current-selrect (:selrect current-shape)
        final-width (:width prev-selrect)
        final-height (:height prev-selrect)
        x (:x current-selrect)
        y (:y current-selrect)
        selrect (assoc current-selrect
                       :width final-width
                       :height final-height
                       :x x
                       :y y
                       :x1 x
                       :y1 y
                       :x2 (+ x final-width)
                       :y2 (+ y final-height))]
    (case attr
      :selrect
      selrect

      :points
      (-> selrect
          (grc/rect->points)
          (gsh/transform-points
           (grc/rect->center selrect)
           (or (:transform current-shape) (gmt/matrix)))))))


(defn- equal-geometry?
  "Returns true when the value of `attr` in `shape` is considered equal
   to the corresponding value in `origin-shape`, ignoring positional
   displacement (x/y).
   For :selrect we compare width/height only;
   for :points we normalise each vector so the first point is the
   origin before comparing.
   For :content on path shapes we compare the bounding-box width/height
   of the path segments, again ignoring absolute position.

   Comparisons use `mth/close?` (and `gpt/close?` for points) rather than
   exact `=` because `previous-shape` here may carry sub-pixel drift from
   interactive transform modifiers (e.g. an alt-drag duplicate of a
   variant whose children are component instances). Without tolerance
   this guard would miss equivalent geometries and let the `:else` branch
   in `update-attrs-on-switch` carry stale `:selrect`/`:points` from the
   pre-switch shape onto the freshly instantiated target."
  [shape origin-shape attr]
  (or (and (= attr :selrect)
           (mth/close? (-> shape :selrect :width)  (-> origin-shape :selrect :width))
           (mth/close? (-> shape :selrect :height) (-> origin-shape :selrect :height)))
      (and (= attr :points)
           (let [normalize-pts (fn [pts]
                                 (when (seq pts)
                                   (let [f (first pts)]
                                     (mapv #(gpt/subtract % f) pts))))
                 a (normalize-pts (get shape :points))
                 b (normalize-pts (get origin-shape :points))]
             (and (= (count a) (count b))
                  (every? identity (map gpt/close? a b)))))
      (and (= attr :content)
           (cfh/path-shape? shape)
           (let [ca (:content shape)
                 cb (:content origin-shape)]
             (and (some? ca) (some? cb)
                  (let [selrect-a (segment/content->selrect ca)
                        selrect-b (segment/content->selrect cb)]
                    (and (some? selrect-a) (some? selrect-b)
                         (mth/close? (:width selrect-a) (:width selrect-b))
                         (mth/close? (:height selrect-a) (:height selrect-b)))))))))

(defn update-attrs-on-switch
  "Copy attributes that have changed in the shape previous to the switch
   to the current shape (post switch). Used only on variants switch"
  ;; NOTE: This function have similitudes but is very different to
  ;; update-attrs:
  ;; In components (update-attrs), the source shape is "clean", and the destination
  ;; shape may have touched elements that shouldn't be overwritten.
  ;; In variants (update-attrs-on-switch), the destination shape is "clean",
  ;; and it's the source shape that may have touched elements, and we only want
  ;; to copy those touched elements.
  [changes current-shape previous-shape current-root prev-root origin-ref-shape container]
  (let [;; We need to sync only the position relative to the origin of the component.
        ;; (see update-attrs for a full explanation)
        previous-shape (-> previous-shape
                           (resize-with-parent (get (:objects container) (:parent-id previous-shape))
                                               (get (pcb/get-objects changes) (:parent-id current-shape)))
                           (ctk/reposition-shape prev-root current-root))
        touched        (get previous-shape :touched #{})
        text-auto?     (and (cfh/text-shape? current-shape)
                            (contains? #{:auto-height :auto-width} (:grow-type current-shape)))]

    (loop [attrs       ctk/updatable-attrs
           roperations []
           uoperations '()]
      (if-let [attr (first attrs)]
        (let [sync-group
              (ctk/resolve-sync-group (:type previous-shape) attr)

              skip-operations?
              (or
               ;; For auto text, avoid copying geometry-driven attrs on switch.
               (and text-auto?
                    (contains? #{:points :selrect :width :height :position-data} attr))

               ;; If the attribute is not valid for the destiny, don't copy it
               (not (cts/is-allowed-switch-keep-attr? attr (:type current-shape)))

               ;; If the values are already equal, don't copy them
               (= (get previous-shape attr) (get current-shape attr))

               ;; If :selrect/:points values are already equal ignoring displacement,
               ;; don't copy them
               (equal-geometry? previous-shape origin-ref-shape attr)

               ;; If the attr is not touched, don't copy it
               (not (touched sync-group))

               ;; If both variants (origin and destiny) don't have the same value
               ;; for that attribute, don't copy it.
               ;; Exceptions: :points :selrect and :content can be different
               ;;
               ;; Sample:
               ;; 1. We have a variant with C1 (bg red) and C2 (bg blue).
               ;; 2. We make a copy of C1 called Copy.
               ;; 3. We set Copy’s bg to green (so it it has an override on the bg).
               ;; 4. We switch Copy to use C2 as base.
               ;; 5. The bg of Copy now is blue (we ignore the override)
               (and
                (not (contains? #{:points :selrect :content} attr))
                (not= (get origin-ref-shape attr) (get current-shape attr)))

               ;; The :content attr cant't be copied to elements of different type
               (and (= attr :content) (not= (:type previous-shape) (:type current-shape))))

              ;; On texts, both text (the actual letters)
              ;; and attrs (bold, font, etc) are in the same attr :content.
              ;; If only one of them is touched, we want to address this case and
              ;; only update the untouched one
              text-change?
              (and (not skip-operations?)
                   (cfh/text-shape? current-shape)
                   (cfh/text-shape? previous-shape)
                   (= :content attr)
                   (touched sync-group))

              path-change?
              (and (= :path (:type current-shape))
                   (contains? #{:points :selrect :content} attr))

              ;; position-data is a special case because can be affected by :geometry-group and :content-group
              ;; so, if the position-data changes but the geometry is touched we need to reset the position-data
              ;; so it's calculated again
              reset-pos-data? (and
                               (not skip-operations?)
                               (cfh/text-shape? previous-shape)
                               (or (= attr :position-data) (= attr :selrect))
                               (not= (:position-data previous-shape) (:position-data current-shape))
                               (touched :geometry-group))

              skip-operations? (or skip-operations?
                                   ;; If we are going to reset the position data, skip the selrect attr
                                   (and reset-pos-data? (= attr :selrect))
                                   ;; Avoid copying composite geometry attrs (:selrect/:points) when the
                                   ;; variant dimensions differ but neither sizing is :fix. Without this,
                                   ;; :width/:height are correctly skipped by the check above
                                   ;; but :selrect/:points would still carry the old override dimensions,
                                   ;; leaving the shape in an inconsistent state. When :fix sizing is
                                   ;; present, switch-fixed-layout-geom-change-value handles the composite
                                   ;; attrs and must NOT be bypassed. Path shapes are also handled
                                   ;; separately via switch-path-change-value.
                                   (and (contains? #{:selrect :points} attr)
                                        (not path-change?)
                                        (not (or (= :fix (:layout-item-h-sizing previous-shape))
                                                 (= :fix (:layout-item-v-sizing previous-shape))))
                                        (or (not= (get origin-ref-shape :width) (get current-shape :width))
                                            (not= (get origin-ref-shape :height) (get current-shape :height)))))
              attr-val
              (when-not skip-operations?
                (cond
                  ;; If position data changes and the geometry group is touched
                  ;; we need to put to nil so we can regenerate it
                  reset-pos-data?
                  nil

                  text-change?
                  (switch-text-change-value (:content previous-shape)
                                            (:content current-shape)
                                            (:content origin-ref-shape)
                                            touched)

                  path-change?
                  (switch-path-change-value previous-shape
                                            current-shape
                                            origin-ref-shape
                                            attr)

                  (and (or (= :fix (:layout-item-h-sizing previous-shape))
                           (= :fix (:layout-item-v-sizing previous-shape)))
                       (contains? #{:points :selrect :width :height} attr))
                  (switch-fixed-layout-geom-change-value previous-shape current-shape origin-ref-shape attr)

                  (and (contains? #{:points :selrect} attr)
                       (not path-change?))
                  (switch-geom-change-value previous-shape current-shape attr)

                  :else
                  (get previous-shape attr)))

              ;; If the final attr-value is the actual value, skip
              skip-operations? (or skip-operations?
                                   (= attr-val (get current-shape attr)))

              ;; On a text-change, we want to force a position-data reset
              ;; so it's calculated again
              [roperations uoperations]
              (if (and (not skip-operations?) text-change?)
                (add-update-attr-operations :position-data current-shape roperations uoperations nil)
                [roperations uoperations])

              ;; On a rotation operation we need to keep also the transformation matrixes
              [roperations uoperations]
              (if (and (not skip-operations?) (= attr :rotation))
                (let [[roperations uoperations]
                      (add-update-attr-operations
                       :transform current-shape roperations uoperations (:transform previous-shape))]
                  (add-update-attr-operations
                   :transform-inverse current-shape roperations uoperations (:transform-inverse previous-shape)))
                [roperations uoperations])

              [roperations' uoperations']
              (if skip-operations?
                [roperations uoperations]
                (add-update-attr-operations attr current-shape roperations uoperations attr-val))]
          (recur (next attrs)
                 roperations'
                 uoperations'))

        (let [updated-attrs (into #{} (comp (filter #(= :set (:type %)))
                                            (map :attr))
                                  roperations)
              updated-sync-groups (into #{}
                                        (keep #(ctk/resolve-sync-group (:type previous-shape) %))
                                        updated-attrs)
              text-sub-touched #{:text-content-text :text-content-attribute :text-content-structure}
              new-touched (set/union (or (:touched current-shape) #{})
                                     updated-sync-groups
                                     (when (contains? updated-sync-groups :content-group)
                                       (set/intersection (or (:touched previous-shape) #{})
                                                         text-sub-touched)))
              roperations (into [{:type :set-touched :touched new-touched}] roperations)
              uoperations (into (list {:type :set-touched :touched (:touched current-shape)}) uoperations)]
          (cond-> changes
            (> (count roperations) 1)
            (-> (add-update-attr-changes current-shape container roperations uoperations)
                (generate-update-tokens container current-shape previous-shape touched false updated-attrs))))))))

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
  Non-swapped copies match by shape-ref; swapped copies match by swap slot
  (the original occupant of the parent layout slot)."
  [main-container main-component child-copy]
  (or (ctf/get-ref-shape main-container main-component child-copy)
      (some->> (ctk/get-swap-slot child-copy)
               (ctf/get-component-shape main-container main-component))))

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
         (let [component-page
               (ctf/get-component-page main-container main-component)

               component-swap-children
               (->> shape-main
                    :shapes
                    (map #(get (:objects component-page) %))
                    (filter #(some? (ctk/get-swap-slot %)))
                    (group-by ctk/get-swap-slot))

               ids-map
               (into {}
                     (comp
                      (map #(get objects %))
                      (keep
                       (fn [copy-shape]
                         (let [main-shape
                               (if (some? (ctk/get-swap-slot copy-shape))
                                 (first (get component-swap-children (ctk/get-swap-slot copy-shape)))
                                 (ctf/get-ref-shape main-container main-component copy-shape))]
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

(defn- make-change
  [container change]
  (if (cfh/page? container)
    (assoc change :page-id (:id container))
    (assoc change :component-id (:id container))))

(defn generate-add-component-changes
  [changes root objects file-id page-id variant-props]
  (let [name (:name root)
        variant-id  (when (ctk/is-variant? root) (:parent-id root))
        props       (when (ctk/is-variant? root) (get variant-props (:component-id root)))

        [path name] (cpn/split-group-name name)

        ;; The name of the main instance root must match the path+name of the
        ;; component. The component name is normalized here (via split-group-name),
        ;; so the root shape name must be normalized too. Otherwise creating a
        ;; component from a shape with an unnormalized name (e.g. "Group/Subgroup")
        ;; would leave a main instance failing :invalid-main-instance-name.
        normalized-name (cpn/merge-path-item path name)

        [root-shape updated-shapes]
        (ctn/convert-shape-in-component (assoc root :name normalized-name) objects file-id)

        changes     (-> changes
                        (cond-> (not= normalized-name (:name root))
                          (pcb/update-shapes [(:id root)] #(assoc % :name normalized-name)
                                             {:ignore-touched true}))
                        (pcb/add-component (:id root-shape)
                                           path
                                           name
                                           updated-shapes
                                           (:id root)
                                           page-id
                                           nil
                                           variant-id
                                           props
                                           {:apply-changes-local-library? true}))]
    [root-shape changes]))

(defn generate-add-component
  "If there is exactly one id, and it's a frame, and not already a component,
  use it as root. Otherwise, create a frame that contains all ids. Then, make a
  component with it, and link all shapes to their corresponding one in the component."
  [changes shapes objects page-id file-id prepare-create-board]

  (let [changes      (pcb/with-page-id changes page-id)
        shapes-count (count shapes)
        first-shape  (first shapes)

        from-singe-frame?
        (and (= 1 shapes-count)
             (cfh/frame-shape? first-shape))

        [root changes old-root-ids]
        (if (and (= shapes-count 1)
                 (cfh/frame-shape? first-shape)
                 (not (ctk/instance-head? first-shape)))
          [first-shape
           (-> changes
               (pcb/with-page-id page-id)
               (pcb/with-objects objects))
           (:shapes first-shape)]

          (let [root-name (if (= 1 shapes-count)
                            (:name first-shape)
                            "Component 1")

                shape-ids (into (d/ordered-set) (map :id) shapes)

                [root changes]
                (prepare-create-board changes
                                      (uuid/next)
                                      (:parent-id first-shape)
                                      objects
                                      shape-ids
                                      nil
                                      root-name
                                      true)]

            [root changes shape-ids]))

        changes
        (cond-> changes
          (not from-singe-frame?)
          (pcb/update-shapes
           (:shapes root)
           (fn [shape]
             (assoc shape :constraints-h :scale :constraints-v :scale))))

        objects' (assoc objects (:id root) root)

        [root-shape changes] (generate-add-component-changes changes root objects' file-id page-id nil)

        changes  (pcb/update-shapes changes
                                    old-root-ids
                                    #(dissoc % :component-root)
                                    [:component-root])]

    [root (:id root-shape) changes]))

(defn generate-restore-component
  "Restore a deleted component, with the given id, in the given file library."
  [changes library-data component-id library-id current-page objects]
  (let [{:keys [changes shape]} (prepare-restore-component changes library-data component-id current-page)
        parent-id (:parent-id shape)

        insert-before?
        (and (ctsl/flex-layout? objects parent-id)
             (not (ctsl/reverse? objects parent-id)))

        objects
        (-> objects
            (assoc (:id shape) shape)
            (cond-> (and (some? parent-id) insert-before?)
              (update-in [parent-id :shapes] #(d/concat-vec [(:id shape)] %)))
            (cond-> (and (some? parent-id) (not insert-before?))
              (update-in [parent-id :shapes] conj (:id shape))))

        ;; Adds a resize-parents operation so the groups are updated. We add all the new objects
        new-objects-ids (->> changes :redo-changes (filter #(= (:type %) :add-obj)) (mapv :id))
        changes (-> changes
                    (pcb/with-objects objects)
                    (pcb/resize-parents new-objects-ids)
                    ;; Fix the order of the children inside the parent
                    (cond-> (ctsl/any-layout? objects parent-id)
                      (pcb/reorder-children parent-id (get-in objects [parent-id :shapes]))))]
    (assoc changes :file-id library-id)))

(defn generate-detach-component
  "Generate changes for remove all references to components in the shape,
  with the given id and all its children, at the current page."
  [changes id file page-id libraries]
  (let [container (ctn/get-container file :page page-id)]
    (-> changes
        (pcb/with-container container)
        (pcb/with-objects (:objects container))
        (generate-detach-instance container libraries id))))

(defn generate-new-shape-for-swap
  [changes shape file page libraries id-new-component index target-cell keep-props-values]
  (let [objects      (:objects page)
        position     (gpt/point (:x shape) (:y shape))
        changes      (-> changes
                         (pcb/with-objects objects))
        position     (-> position (with-meta {:cell target-cell}))
        parent       (get objects (:parent-id shape))
        inside-comp? (ctn/in-any-component? objects parent)

        ;; if the shape isn't inside a main component, it shouldn't have a swap slot
        swap-slot    (when inside-comp?
                       (ctf/find-swap-slot shape
                                           page
                                           {:id (:id file)
                                            :data file}
                                           libraries))

        [new-shape changes]
        ;; When we make a swap of an item, there can be copies which swap-slot points to that item
        ;; so we want to assign the item id to the new instanciated copy, to mantain that reference
        (generate-instantiate-component changes
                                        objects
                                        (:id file)
                                        id-new-component
                                        position
                                        page
                                        libraries
                                        (:id shape)
                                        (:parent-id shape)
                                        (:frame-id shape)
                                        {(:id shape) (:id shape)} ;; keep the id of the original shape
                                        {:force-frame? true
                                         :swap-slot swap-slot})

        ;; The attributes of `keep-props-values` get their value restored in the
        ;; new shape. Keep too the touched groups they belong to, so the override
        ;; stays marked as such (otherwise a later sync would overwrite it).
        kept-touched-groups
        (->> (keys keep-props-values)
             (keep #(ctk/resolve-sync-group (:type new-shape) %))
             (filter #(contains? (:touched shape) %))
             (into #{}))

        new-shape (update new-shape :touched (fnil into #{}) kept-touched-groups)]

    [new-shape (-> changes
                   ;; Restore the properties
                   (pcb/update-shapes [(:id new-shape)]
                                      #(d/patch-object % keep-props-values)
                                      {:ignore-touched true})  ;; Touched attribute has already been set above

                   ;; We need to set the same index as the original shape
                   (pcb/change-parent (:parent-id shape) [new-shape] index {:allow-altering-copies true
                                                                            :ignore-touched true})
                   (change-touched new-shape
                                   shape
                                   (ctn/make-container page :page)
                                   {}))]))

(defn generate-component-swap
  [changes objects shape file page libraries id-new-component
   index target-cell keep-props-values ignore-swapped?]
  (let [;; When we keep the touched properties, we can't delete the
        ;; swapped children (we will keep them too). That includes the
        ;; children swapped in an outer main, above the main of the shape
        ignore-swapped-fn
        (if ignore-swapped?
          (let [outer-swaps (ctf/get-outer-swaps (ctn/make-container page :page) libraries shape)]
            #(or (some? (ctk/get-swap-slot (get objects %)))
                 (contains? outer-swaps %)))
          (constantly false))

        ;; In the cases where the swapped shape was the first element of the masked group it would make the group to loose the
        ;; mask property as part of the sanitization check on generate-delete-shapes, passing "ignore-mask" to prevent this
        [all-parents changes]
        (-> changes
            (cls/generate-delete-shapes
             file page objects (d/ordered-set (:id shape))
             {:allow-altering-copies true :ignore-children-fn ignore-swapped-fn :ignore-mask true :ignore-flows-for #{(:id shape)}}))
        [new-shape changes]
        (-> changes
            (generate-new-shape-for-swap shape file page libraries id-new-component index target-cell keep-props-values))]
    [new-shape all-parents changes]))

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
         ;; library-changes
         (maybe-sync sync-components? done? #(generate-sync-library % file-id :components asset-id library-id libraries current-file-id early-return?))
         (maybe-sync sync-colors? done? #(generate-sync-library % file-id :colors asset-id library-id libraries current-file-id early-return?))
         (maybe-sync sync-typographies? done? #(generate-sync-library % file-id :typographies asset-id library-id libraries current-file-id early-return?))
         ;; file-changes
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

(defn generate-sync-head
  [changes file-full libraries container id reset?]
  (let [shape-inst (ctn/get-shape container id)
        objects    (:objects container)
        parent     (get objects (:parent-id shape-inst))
        head       (ctn/get-component-shape objects parent)
        changes
        (-> changes
            (pcb/with-container container)
            (pcb/with-objects (:objects container))
            (generate-sync-shape-direct file-full libraries container (:id head) reset?))]
    changes))

(defn generate-reset-component
  "Generate changes to reset the overrides of a copy, and its swap if it has
  one. A reset that would change overrides written by a newer version (see
  `ctn/resets-newer-copy?`) generates no changes."
  [changes file-full libraries container id]
  (let [objects    (:objects container)
        shape      (ctn/get-shape container id)
        newer?     (ctn/resets-newer-copy? objects shape)
        swap-slot  (when-not newer?
                     (ctk/get-swap-slot shape))
        changes
        (cond-> (-> changes
                    (pcb/with-container container)
                    (pcb/with-objects objects))
          (not newer?)
          (generate-sync-shape-direct file-full libraries container id true))]

    ;; If the shape has been swapped, the reset also have to undo the swap. As the
    ;; shape has been reset and it's not touched now, by the sync above, if we
    ;; do another reset of the parent, the shape will be reset as it is in the
    ;; near main component.
    (cond-> changes
      (some? swap-slot)
      (generate-sync-head file-full libraries container id true))))

(defn generate-duplicate-flows
  [changes shapes page ids-map]
  (let [flows            (get page :flows)
        unames           (volatile! (cfh/get-used-names (vals flows)))
        has-flow?        (partial ctp/get-frame-flow flows)]

    (reduce (fn [changes frame-id]
              (if-let [new-frame-id (get ids-map frame-id)]
                (let [name     (cfh/generate-unique-name "Flow" @unames :immediate-suffix? true)
                      flow-id  (uuid/next)
                      new-flow {:id flow-id
                                :name name
                                :starting-frame new-frame-id}]

                  (vswap! unames conj name)
                  (-> changes
                      (pcb/with-page page)
                      (pcb/set-flow flow-id new-flow)))
                changes))

            changes
            (->> shapes
                 (filter cfh/frame-shape?)
                 (map :id)
                 (filter has-flow?)))))

(defn generate-duplicate-guides
  [changes shapes page ids-map delta]
  (let [guides (get page :guides)
        frames (filter cfh/frame-shape? shapes)]

    ;; FIXME: this can be implemented efficiently just indexing guides
    ;; by frame-id instead of iterate over all guides all the time

    (reduce (fn [changes frame]
              (let [new-id     (get ids-map (:id frame))
                    new-frame  (gsh/move frame delta)]

                (reduce-kv (fn [changes _ guide]
                             (if (= (:id frame) (:frame-id guide))
                               (let [guide-id (uuid/next)
                                     position (if (= (:axis guide) :x)
                                                (+ (:position guide) (- (:x new-frame) (:x frame)))
                                                (+ (:position guide) (- (:y new-frame) (:y frame))))
                                     guide    {:id guide-id
                                               :frame-id new-id
                                               :position position
                                               :axis (:axis guide)}]
                                 (pcb/set-guide changes guide-id guide))
                               changes))
                           changes
                           guides)))
            (pcb/with-page changes page)
            frames)))

(defn- duplicate-variant
  [changes library component base-pos parent page-id into-new-variant? new-component-file]
  (let [component-page   (ctpl/get-page (:data library) (:main-instance-page component))
        objects          (:objects component-page)
        component-shape  (get objects (:main-instance-id component))
        orig-pos         (gpt/point (:x component-shape) (:y component-shape))
        delta            (gpt/subtract base-pos orig-pos)
        new-component-id (uuid/next)
        [shape changes]  (generate-duplicate-component changes
                                                       library
                                                       (:id component)
                                                       new-component-id
                                                       {:apply-changes-local-library? true
                                                        :delta delta
                                                        :new-variant-id (if into-new-variant? nil (:id parent))
                                                        :page-id page-id
                                                        :new-component-file new-component-file})
        value             (when into-new-variant?
                            (str ctv/value-prefix
                                 (-> (cfv/extract-properties-values (:data library) objects (:id parent))
                                     last
                                     :value
                                     count
                                     inc)))]

    [shape
     (cond-> changes
       into-new-variant?
       (clvp/generate-make-shapes-variant [shape] parent)

       ;; If it has the same parent, update the value of the last property
       (and into-new-variant? (= (:variant-id component) (:id parent)))
       (clvp/generate-update-property-value new-component-id (-> component :variant-properties count dec) value)

       :always
       (pcb/change-parent (:id parent) [shape] 0)

       ;; generate-make-shapes-variant does not validate, so validate the
       ;; container once the shape is inside it
       into-new-variant?
       (pcb/validate-shapes page-id
                            [(:id parent)]
                            (str "duplicate-variant: " (:id component) " into " (:id parent))))]))


(defn generate-duplicate-component-change
  [changes objects page main parent-id frame-id delta libraries library-data ids-map & {:keys [new-component-file]}]
  (let [main-id        (:id main)
        component-id   (:component-id main)
        ;; Source library file id (where the component was originally
        ;; defined). Renamed from `file-id` to make the contrast with
        ;; `new-component-file` explicit when duplicating across files.
        source-file-id (:component-file main)
        component      (ctf/get-component libraries source-file-id component-id)
        pos            (as-> (gsh/move main delta) $
                         (gpt/point (:x $) (:y $)))

        parent         (get objects parent-id)


        ;; When we duplicate a variant alone, we will instanciate it
        ;; When we duplicate a variant along with its variant-container, we will duplicate it
        in-variant-container? (contains? ids-map (:variant-id main))

        restore-component
        #(let [{:keys [shape changes]}
               (prepare-restore-component changes
                                          library-data
                                          component-id
                                          page
                                          pos
                                          main-id
                                          parent-id
                                          frame-id)]
           [shape changes])


        [_shape changes]
        (cond
          (nil? component)
          (restore-component)

          (and (ctk/is-variant? main) in-variant-container?)
          (duplicate-variant changes
                             (get libraries source-file-id)
                             component
                             pos
                             parent
                             (:id page)
                             false
                             new-component-file)

          (ctk/is-variant-container? parent)
          (duplicate-variant changes
                             (get libraries source-file-id)
                             component
                             pos
                             parent
                             (:id page)
                             true
                             new-component-file)
          :else
          (generate-instantiate-component changes
                                          objects
                                          source-file-id
                                          component-id
                                          pos
                                          page
                                          libraries
                                          main-id
                                          parent-id
                                          frame-id
                                          ids-map
                                          {}))]
    changes))

(defn generate-duplicate-shape-change
  ([changes objects page ids ids-map obj delta level-delta libraries library-data file-id]
   (generate-duplicate-shape-change changes objects page ids ids-map obj delta level-delta libraries library-data file-id (:frame-id obj) (:parent-id obj) false false true nil))
  ([changes objects page ids ids-map obj delta level-delta libraries library-data file-id variant-props]
   (generate-duplicate-shape-change changes objects page ids ids-map obj delta level-delta libraries library-data file-id (:frame-id obj) (:parent-id obj) false false true variant-props))

  ([changes objects page ids ids-map obj delta level-delta libraries library-data file-id frame-id parent-id duplicating-component? child? remove-swap-slot? variant-props]
   (cond
     (nil? obj)
     changes

     (ctf/is-main-of-known-component? obj libraries)
     (generate-duplicate-component-change changes objects page obj parent-id frame-id delta libraries library-data ids-map {:new-component-file file-id})

     :else
     (let [frame?      (cfh/frame-shape? obj)
           group?      (cfh/group-shape? obj)
           bool?       (cfh/bool-shape? obj)
           new-id      (ids-map (:id obj))
           parent-id   (or parent-id frame-id)
           parent      (get objects parent-id)
           name        (:name obj)

           is-component-root?     (or (:saved-component-root obj)
                                      ;; Backward compatibility
                                      (:saved-component-root? obj)
                                      (ctk/instance-root? obj))
           duplicating-component? (or duplicating-component? (ctk/instance-head? obj))
           is-component-main?     (ctk/main-instance? obj)
           subinstance-head?      (ctk/subinstance-head? obj)
           instance-root?         (ctk/instance-root? obj)
           parent-not-in-copy     (not (ctk/in-component-copy? parent))

           into-component?        (and duplicating-component?
                                       (ctn/in-any-component? objects parent))

           level-delta            (if (some? level-delta)
                                    level-delta
                                    (ctn/get-nesting-level-delta objects obj parent))
           new-shape-ref          (ctf/advance-shape-ref nil page libraries obj level-delta {:include-deleted? true})



           regenerate-component
           (fn [changes shape]
             (let [[_ changes] (generate-add-component-changes changes shape objects file-id (:id page) variant-props)]
               changes))

           new-obj
           (-> obj
               (assoc :id new-id
                      :name name
                      :parent-id parent-id
                      :frame-id frame-id)

               (cond-> (and (not instance-root?)
                            subinstance-head?
                            remove-swap-slot?
                            parent-not-in-copy)
                 (ctk/remove-swap-slot))

               (dissoc :shapes
                       :use-for-thumbnail)

               (cond-> (not is-component-root?)
                 (dissoc :main-instance))

               (cond-> into-component?
                 (dissoc :component-root))

               (cond-> (and (ctk/instance-head? obj)
                            (not into-component?))
                 (assoc :component-root true))

               (cond-> (or frame? group? bool?)
                 (assoc :shapes []))

               (cond-> (and (some? new-shape-ref)
                            (not= new-shape-ref (:shape-ref obj)))
                 (assoc :shape-ref new-shape-ref))

               (gsh/move delta)
               (d/update-when :interactions #(ctsi/remap-interactions % ids-map objects))

               (cond-> (ctsl/grid-layout? obj)
                 (ctsl/remap-grid-cells ids-map))

               (cond-> (and (ctk/is-variant-container? parent)
                            (ctk/main-instance? obj))
                 (assoc :variant-id parent-id))

               (cond-> (and (ctk/is-variant? obj) (not (ctk/is-variant-container? parent)))
                 (-> (assoc :name (ctv/variant-name-to-name obj))
                     (dissoc :variant-id))))

           new-obj (cond-> new-obj
                     (not duplicating-component?)
                     (ctk/detach-shape))

           ;; We want the first added object to touch it's parent, but not subsequent children
           changes (-> (pcb/add-object changes new-obj {:ignore-touched (and duplicating-component? child?)})
                       (pcb/amend-last-change #(assoc % :old-id (:id obj)))
                       (cond-> (ctsl/grid-layout? objects (:parent-id obj))
                         (-> (pcb/update-shapes [(:parent-id obj)] ctsl/assign-cells {:with-objects? true})
                             (pcb/reorder-grid-children [(:parent-id obj)]))))

           changes (cond-> changes
                     (and is-component-root? is-component-main?)
                     (regenerate-component new-obj))

           ;; Unknown-component paste into a variant set: align props/names
           ;; after regenerate. Reload the shape so we use the new component-id.
           ;; Prefit the component name/path to the container so
           ;; create-new-properties-from-variant does not treat the component
           ;; full name as a former set name and inflate properties (add-name?).
           changes (cond-> changes
                     (and is-component-root?
                          is-component-main?
                          (ctk/is-variant-container? parent))
                     (as-> $
                           (let [shape         (get (pcb/get-objects $) (:id new-obj))
                                 [cpath cname] (cpn/split-group-name (:name parent))
                                 changes       (pcb/update-component
                                                $
                                                (:component-id shape)
                                                #(assoc % :name cname :path cpath)
                                                {:apply-changes-local-library? true})]
                             (clvp/generate-make-shapes-variant changes [shape] parent))))

           ;; This is needed for the recursive call to find the new object as parent
           page' (ctst/add-shape (:id new-obj)
                                 new-obj
                                 {:objects objects}
                                 (:frame-id new-obj)
                                 (:parent-id new-obj)
                                 nil
                                 true)]

       (reduce (fn [changes child]
                 (generate-duplicate-shape-change changes
                                                  (:objects page')
                                                  page
                                                  ids
                                                  ids-map
                                                  child
                                                  delta
                                                  level-delta
                                                  libraries
                                                  library-data
                                                  file-id
                                                  (if frame? new-id frame-id)
                                                  new-id
                                                  duplicating-component?
                                                  true
                                                  (and remove-swap-slot?
                                                       ;; only remove swap slot of children when the current shape
                                                       ;; is not a subinstance head nor a instance root
                                                       (not subinstance-head?)
                                                       (not instance-root?))
                                                  variant-props))
               changes
               (map (d/getf objects) (:shapes obj)))))))

(defn generate-duplicate-changes
  "Prepare objects to duplicate: generate new id, give them unique names,
  move to the desired position, and recalculate parents and frames as needed."
  [changes all-objects page ids delta libraries library-data file-id & {:keys [variant-props alt-duplication?]}]
  (let [shapes         (map (d/getf all-objects) ids)
        all-ids        (reduce #(into %1 (cons %2 (cfh/get-children-ids all-objects %2))) (d/ordered-set) ids)

        ;; We need ids-map for remapping the grid layout. But when duplicating the guides
        ;; we calculate a new one because the components will have created new shapes.
        ids-map        (into {} (map #(vector % (uuid/next))) all-ids)

        ;; If there is an alt-duplication we change to root
        ;; For variants so the copy is made as a child of root
        ;; This is because inside a variant-container can't be a copy
        ;; For other shape this way the layout won't be changed when duplicated
        ;; and if you move outside the layout will not change
        shapes  (map (fn [shape]
                       (cond-> shape
                         alt-duplication?
                         (assoc :parent-id uuid/zero :frame-id uuid/zero)))
                     shapes)

        changes (-> changes
                    (pcb/with-page page)
                    (pcb/with-objects all-objects)
                    (pcb/with-library-data library-data))

        changes
        (->> shapes
             (reduce #(generate-duplicate-shape-change %1
                                                       all-objects
                                                       page
                                                       ids
                                                       ids-map
                                                       %2
                                                       delta
                                                       nil
                                                       libraries
                                                       library-data
                                                       file-id
                                                       variant-props)
                     changes))

        ;; We need to check the changes to get the ids-map
        ids-map
        (into {}
              (comp
               (filter #(= :add-obj (:type %)))
               (map #(vector (:old-id %) (-> % :obj :id))))
              (:redo-changes changes))

        ;; Look for the instance roots from the new shapes, where they have
        ;; been pasted. A copy pasted inside another component is a nested
        ;; copy, so the root of the enclosing instance is validated instead
        ;; of the copy alone
        ids-to-validate
        (ctn/get-all-instance-roots (pcb/get-objects changes)
                                    (keep ids-map ids))

        changes (if (seq ids-to-validate)
                  (pcb/validate-shapes changes
                                       (:id page)
                                       ids-to-validate
                                       (cond-> (str "generate-duplicate-changes: " ids)))
                  changes)]

    (-> changes
        (generate-duplicate-flows shapes page ids-map)
        (generate-duplicate-guides shapes page ids-map delta))))

(defn generate-duplicate-changes-update-indices
  "Updates the changes to correctly set the indexes of the duplicated objects,
  depending on the index of the original object respect their parent."
  [changes objects ids]
  (let [;; index-map is a map that goes from parent-id => vector([id index-in-parent])
        index-map (reduce (fn [index-map id]
                            (let [parent-id    (get-in objects [id :parent-id])
                                  parent-index (cfh/get-position-on-parent objects id)]
                              (update index-map parent-id (fnil conj []) [id parent-index])))
                          {}
                          ids)

        inc-indices
        (fn [[offset result] [id index]]
          [(inc offset) (conj result [id (+ index offset)])])

        fix-indices
        (fn [_ entry]
          (->> entry
               (sort-by second)
               (reduce inc-indices [1 []])
               (second)
               (into {})))

        objects-indices (->> index-map (d/mapm fix-indices) (vals) (reduce merge))]

    (pcb/amend-changes
     changes
     (fn [change]
       (assoc change :index (get objects-indices (:old-id change)))))))
