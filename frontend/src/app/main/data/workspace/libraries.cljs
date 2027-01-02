;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.libraries
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as ch]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.component-index :as cfci]
   [app.common.files.helpers :as cfh]
   [app.common.files.shapes-helpers :as cfsh]
   [app.common.geom.point :as gpt]
   [app.common.logging :as log]
   [app.common.logic.duplicate :as cld]
   [app.common.logic.groups :as clg]
   [app.common.logic.instances :as cli]
   [app.common.logic.libraries :as cll]
   [app.common.logic.library-assets :as clla]
   [app.common.logic.shapes :as cls]
   [app.common.logic.tokens :as clo]
   [app.common.logic.variants :as clv]
   [app.common.path-names :as cpn]
   [app.common.time :as ct]
   [app.common.types.color :as ctc]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.library :as ctl]
   [app.common.types.shape :as cts]
   [app.common.types.text :as cttx]
   [app.common.types.typography :as ctt]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.comments :as dc]
   [app.main.data.common :as dcm]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.main-propagation :as dwmp]
   [app.main.data.workspace.notifications :as-alias dwn]
   [app.main.data.workspace.pages :as-alias dwpg]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.specialized-panel :as dwsp]
   [app.main.data.workspace.thumbnails :as dwt]
   [app.main.data.workspace.thumbnails-wasm :as dwt.wasm]
   [app.main.data.workspace.tokens.application :as dwta]
   [app.main.data.workspace.tokens.correction :as dwtc]
   [app.main.data.workspace.tokens.drain :as-alias dwtd]
   [app.main.data.workspace.tokens.leader :as leader]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.data.workspace.transforms :as dwtr]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.wasm-text :as dwwt]
   [app.main.data.workspace.zoom :as dwz]
   [app.main.features :as features]
   [app.main.features.pointer-map :as fpmap]
   [app.main.fonts :as fonts]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.util.color :as uc]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

;; Change this to :info :debug or :trace to debug this module, or :warn to reset to default
(log/set-level! :warn)

(defn- debug-pretty-file
  [file-id state]
  (if (= file-id (:current-file-id state))
    "<local>"
    (str "<" (get-in state [:files file-id :name]) ">")))

(defn- log-changes
  [changes file]
  (let [extract-change
        (fn [change]
          (let [shape (when (:id change)
                        (cond
                          (:page-id change)
                          (get-in file [:pages-index
                                        (:page-id change)
                                        :objects
                                        (:id change)])
                          (:component-id change)
                          (get-in file [:components
                                        (:component-id change)
                                        :objects
                                        (:id change)])
                          :else nil))

                prefix (if (:component-id change) "[C] " "[P] ")

                extract (cond-> {:type (:type change)
                                 :raw-change change}
                          shape
                          (assoc :shape (str prefix (:name shape))
                                 :shape-id (str (:id shape)))
                          (:obj change)
                          (assoc :obj (:name (:obj change))
                                 :obj-id (:id (:obj change)))
                          (:operations change)
                          (assoc :operations (:operations change)))]
            extract))]
    (map extract-change changes)))

(declare sync-file)
(declare notify-sync-file)

(defn extract-path-if-missing
  [item]
  (let [[path name] (cpn/split-group-name (:name item))]
    (if (and
         (= (:name item) name)
         (contains? item :path))
      item
      (assoc  item :path path :name name))))

(defn- without-color-ref
  "A color picked from a library swatch keeps a reference to it; a library
  color is the swatch itself and takes no reference."
  [color]
  (dissoc color :ref-id :ref-file))

(defn add-color
  ([color]
   (add-color color nil))

  ([color {:keys [rename?] :or {rename? true}}]
   (let [color (-> (without-color-ref color)
                   (update :id #(or % (uuid/next)))
                   (assoc :name (or (get-in color [:image :name])
                                    (:color color)
                                    (uc/gradient-type->string (get-in color [:gradient :type]))))
                   (d/without-nils)
                   (ctc/check-library-color))]

     (ptk/reify ::add-color
       ev/Event
       (-data [_] color)

       ptk/WatchEvent
       (watch [it _ _]
         (let [changes (-> (pcb/empty-changes it)
                           (pcb/add-color color))]
           (rx/of
            (when rename?
              (fn [state] (assoc-in state [:workspace-local :color-for-rename] (:id color))))
            (dch/commit-changes changes))))))))

(def clear-color-for-rename
  (ptk/reify ::clear-color-for-rename
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-local :color-for-rename] nil))))

(defn- update-color*
  [it state color file-id]
  (let [data        (dsh/lookup-file-data state)
        [path name] (cpn/split-group-name (:name color))
        color       (assoc color :path path :name name)
        changes     (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (pcb/update-color color))
        undo-id     (js/Symbol)]
    (rx/of (dwu/start-undo-transaction undo-id)
           (dch/commit-changes changes)
           (sync-file (:id data) file-id :colors (:id color))
           (dwu/commit-undo-transaction undo-id))))

(defn update-color
  [color file-id]
  (assert (uuid? file-id) "expected a uuid instance for `file-id`")

  (let [color (-> (d/without-nils color)
                  (without-color-ref)
                  (ctc/check-library-color))]
    (ptk/reify ::update-color
      ptk/WatchEvent
      (watch [it state _]
        (update-color* it state color file-id)))))

(defn update-color-data
  "Update color data without affecting the path location"
  [color file-id]
  (assert (uuid? file-id) "expected a uuid instance for `file-id`")

  (let [color (-> (d/without-nils color)
                  (without-color-ref)
                  (ctc/check-library-color))]

    (ptk/reify ::update-color-data
      ptk/WatchEvent
      (watch [it state _]
        (let [color (assoc color :name (dm/str (:path color) "/" (:name color)))]
          (update-color* it state color file-id))))))

;; FIXME: revisit why file-id is passed on the event
(defn rename-color
  [file-id id new-name]

  (assert (uuid? id) "expected valid uuid instance for `id`")
  (assert (uuid? file-id) "expected a uuid instance for `file-id`")
  (assert (string? new-name) "expected a string instance for `new-name`")

  (ptk/reify ::rename-color
    ptk/WatchEvent
    (watch [it state _]
      (let [new-name (str/trim new-name)]
        (if (str/empty? new-name)
          (rx/empty)
          (let [data   (dsh/lookup-file-data state)
                color  (-> (ctl/get-color data id)
                           (assoc :name new-name)
                           (d/without-nils)
                           (ctc/check-library-color))]
            (update-color* it state color file-id)))))))

(defn delete-color
  [{:keys [id] :as params}]
  (assert (uuid? id) "expected valid uuid instance for `id`")

  (ptk/reify ::delete-color
    ev/Event
    (-data [_] {:id id})

    ptk/WatchEvent
    (watch [it state _]
      (let [data    (dsh/lookup-file-data state)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (pcb/delete-color id))]
        (rx/of (dch/commit-changes changes))))))

(defn duplicate-color
  [file-id color-id]
  (assert (uuid? file-id) "expected valid uuid for `file-id`")
  (assert (uuid? color-id) "expected valid uuid for `color-id`")

  (ptk/reify ::duplicate-color
    ptk/WatchEvent
    (watch [it state _]
      (let [data      (dsh/lookup-file-data state)
            color     (ctl/get-color data color-id)
            new-color (-> color
                          (assoc :id (uuid/next))
                          (d/without-nils)
                          (ctc/check-library-color))
            changes   (-> (pcb/empty-changes it)
                          (pcb/add-color new-color))]
        (rx/of (dch/commit-changes changes))))))

(defn add-typography
  ([typography] (add-typography typography true))
  ([typography edit?]
   (let [typography (-> (update typography :id #(or % (uuid/next)))
                        (ctt/check-typography))]
     (ptk/reify ::add-typography
       ev/Event
       (-data [_] typography)

       ptk/WatchEvent
       (watch [it _ _]
         (let [changes (-> (pcb/empty-changes it)
                           (pcb/add-typography typography))]
           (rx/of (dch/commit-changes changes)
                  #(cond-> %
                     edit?
                     (assoc-in [:workspace-global :edit-typography] (:id typography))))))))))

(defn- do-update-tipography
  [it state typography file-id]
  (let [data        (dsh/lookup-file-data state)
        typography  (extract-path-if-missing typography)
        changes     (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (pcb/update-typography typography))
        undo-id (js/Symbol)]
    (rx/of (dwu/start-undo-transaction undo-id)
           (dch/commit-changes changes)
           (sync-file (:current-file-id state) file-id :typographies (:id typography))
           (dwu/commit-undo-transaction undo-id))))

(defn update-typography
  [typography file-id]
  (assert (uuid? file-id) "expected valid uuid for `file-id`")
  (let [typography (ctt/check-typography typography)]
    (ptk/reify ::update-typography
      ptk/WatchEvent
      (watch [it state _]
        (do-update-tipography it state typography file-id)))))

(defn rename-typography
  [file-id id new-name]
  (dm/assert! (uuid? file-id))
  (dm/assert! (uuid? id))
  (dm/assert! (string? new-name))
  (ptk/reify ::rename-typography
    ev/Event
    (-data [_] {:id id :name new-name})

    ptk/WatchEvent
    (watch [it state _]
      (when (and (some? new-name) (not= "" new-name))
        (let [data        (dsh/lookup-file-data state)
              [path name] (cpn/split-group-name new-name)
              object      (get-in data [:typographies id])
              new-object  (assoc object :path path :name name)]
          (do-update-tipography it state new-object file-id))))))

(defn delete-typography
  [id]
  (dm/assert! (uuid? id))
  (ptk/reify ::delete-typography
    ev/Event
    (-data [_] {:id id})

    ptk/WatchEvent
    (watch [it state _]
      (let [data    (dsh/lookup-file-data state)
            changes (-> (pcb/empty-changes it)
                        (pcb/with-library-data data)
                        (pcb/delete-typography id))]
        (rx/of (dch/commit-changes changes))))))

(defn duplicate-typography
  [file-id typography-id]
  (assert (uuid? file-id) "expected valid uuid for `file-id`")
  (assert (uuid? typography-id) "expected valid uuid for `typography-id`")

  (ptk/reify ::duplicate-typography
    ptk/WatchEvent
    (watch [it state _]
      (let [data           (dsh/lookup-file-data state)
            typography     (get-in data [:typographies typography-id])
            new-typography (-> typography
                               (assoc :id (uuid/next))
                               (ctt/check-typography))
            changes        (-> (pcb/empty-changes it)
                               (pcb/add-typography new-typography))]
        (rx/of (dch/commit-changes changes))))))

(defn- add-component2
  "This is the second step of the component creation."
  ([selected]
   (add-component2 nil selected))
  ([id-ref selected]
   (ptk/reify ::add-component2
     ev/Event
     (-data [_]
       {::ev/name "add-component"
        :shapes (count selected)})

     ptk/WatchEvent
     (watch [it state _]
       (let [file-id  (:current-file-id state)
             page-id  (:current-page-id state)
             objects  (dsh/lookup-page-objects state file-id page-id)
             shapes   (clg/shapes-for-grouping objects selected)
             parents  (into #{} (map :parent-id) shapes)]
         (when-not (empty? shapes)
           (let [[root component-id changes]
                 (cli/generate-add-component (pcb/empty-changes it) shapes objects page-id file-id
                                             cfsh/prepare-create-artboard-from-selection)]
             (when id-ref
               (reset! id-ref component-id))
             (when-not (empty? (:redo-changes changes))
               (rx/concat
                (rx/of (dch/commit-changes changes)
                       (dws/select-shapes (d/ordered-set (:id root)))
                       (ptk/data-event :layout/update {:ids parents}))

                ;; When activated the wasm rendering we need to recreate its thumbnail on creation
                (if (features/active-feature? state "render-wasm/v1")
                  (rx/of (dwt.wasm/render-thumbnail file-id page-id (:id root) :persist? true))
                  (rx/empty)))))))))))

(defn add-component
  "Add a new component to current file library, from the currently selected shapes.
  This operation is made in two steps, first one for calculate the
  shapes that will be part of the component and the second one with
  the component creation."
  ([]
   (add-component nil nil))

  ([id-ref ids]
   (ptk/reify ::add-component
     ptk/WatchEvent
     (watch [it state _]
       (let [objects            (dsh/lookup-page-objects state)
             selected           (->> (d/nilv ids (dsh/lookup-selected state))
                                     (cfh/clean-loops objects))
             selected-objects   (map #(get objects %) selected)
             ;; We don't want to change the structure of component copies
             can-make-component (every? #(ctn/valid-shape-for-component? objects %) selected-objects)]

         (when can-make-component
           (rx/of (-> (add-component2 id-ref selected)
                      (with-meta (meta it))))))))))

(defn add-multiple-components
  "Add several new components to current file library, from the currently selected shapes."
  []
  (ptk/reify ::add-multiple-components
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects            (dsh/lookup-page-objects state)
            selected           (->> (dsh/lookup-selected state)
                                    (cfh/clean-loops objects))
            selected-objects   (map #(get objects %) selected)
            ;; We don't want to change the structure of component copies
            can-make-component (every? #(ctn/valid-shape-for-component? objects %) selected-objects)
            added-components   (map (fn [id]
                                      (with-meta (add-component2 [id])
                                        {:multiple true}))
                                    selected)
            undo-id (js/Symbol)]
        (when can-make-component
          (rx/concat
           (rx/of (dwu/start-undo-transaction undo-id))
           (rx/from added-components)
           (rx/of (dwu/commit-undo-transaction undo-id))))))))

(defn rename-component
  "Rename the component with the given id, in the current file library."
  [id new-name]
  (dm/assert!
   "expected an uuid instance"
   (uuid? id))

  (dm/assert!
   "expected string for new-name"
   (string? new-name))

  (ptk/reify ::rename-component
    ptk/WatchEvent
    (watch [it state _]
      (let [new-name (str/trim new-name)]
        (if (str/empty? new-name)
          (rx/empty)
          (let [data    (dsh/lookup-file-data state)
                changes (-> (pcb/empty-changes it)
                            (cll/generate-rename-component id new-name data))]
            (rx/of (dch/commit-changes changes))))))))

(defn rename-component-and-main-instance
  [component-id name]
  (ptk/reify ::rename-component-and-main-instance
    ptk/WatchEvent
    (watch [_ state _]
      (let [clean-name (cpn/normalize-path-name name)
            data       (dsh/lookup-file-data state)
            component  (dm/get-in data [:components component-id])]

        (when (and (some? clean-name) component)
          (let [shape-id (:main-instance-id component)
                page-id  (:main-instance-page component)
                undo-id  (js/Symbol)]

            ;; the component and its main root are renamed in one undo step
            (rx/concat
             (rx/of (dwu/start-undo-transaction undo-id)
                    (rename-component component-id clean-name))

             (when (and shape-id page-id)
               (rx/of (dwsh/update-shapes [shape-id] #(assoc % :name clean-name) {:page-id page-id :stack-undo? true})))

             (rx/of (dwu/commit-undo-transaction undo-id)))))))))

(defn duplicate-component
  "Create a new component copied from the one with the given id."
  ([library-id component-id]
   (duplicate-component library-id component-id (uuid/next)))
  ([library-id component-id new-component-id]
   (ptk/reify ::duplicate-component
     ptk/WatchEvent
     (watch [it state _]
       (let [libraries          (dsh/lookup-libraries state)
             library            (get libraries library-id)

             [main-instance changes]
             (-> (pcb/empty-changes it nil)
                 (cld/generate-duplicate-component library component-id new-component-id))]
         (rx/of
          (ptk/data-event :layout/update {:page-id (:main-instance-page (get-in library [:data :components component-id]))
                                          :ids [(:id main-instance)]})
          (dch/commit-changes changes)))))))

(defn delete-component
  "Delete the component with the given id, from the current file library."
  [{:keys [id]}]
  (dm/assert!
   "expected valid uuid for `id`"
   (uuid? id))

  (ptk/reify ::delete-component
    ptk/WatchEvent
    (watch [it state _]
      (let [file-id       (:current-file-id state)
            fdata         (dsh/lookup-file-data state file-id)
            component     (ctkl/get-component fdata id)
            page-id       (:main-instance-page component)
            root-id       (:main-instance-id component)

            page          (dsh/get-page fdata page-id)
            objects       (:objects page)

            undo-group    (uuid/next)
            undo-id       (js/Symbol)

            [all-parents changes]
            (-> (pcb/empty-changes it page-id)
                ;; Deleting main root triggers component delete
                (cls/generate-delete-shapes fdata page objects #{root-id} {:undo-group undo-group
                                                                           :undo-id undo-id}))]
        (rx/of
         (dwu/start-undo-transaction undo-id)
         (dwt/clear-thumbnail (:current-file-id state) page-id root-id "component")
         (dc/detach-comment-thread #{root-id})
         (dch/commit-changes changes)
         (ptk/data-event :layout/update {:ids all-parents :undo-group undo-group})
         (dwu/commit-undo-transaction undo-id))))))

(defn live-library?
  ([library]
   (and (some? library) (nil? (:deleted-at library))))
  ([state library-id]
   (live-library? (dsh/lookup-file state library-id))))

(defn accessible-main-file?
  [state file-id]
  (or (= file-id (:current-file-id state))
      (live-library? state file-id)))

(defn restorable-main-file?
  [state file-id]
  (or (= file-id (:current-file-id state))
      (let [library (dsh/lookup-file state file-id)]
        (and (dsh/installed-library? state library)
             (live-library? library)))))

(defn restore-component
  "Restore a deleted component, with the given id, in the given file library."
  [library-id component-id]
  (dm/assert! (uuid? library-id))
  (dm/assert! (uuid? component-id))
  (ptk/reify ::restore-component
    ptk/WatchEvent
    (watch [it state _]
      (if-not (restorable-main-file? state library-id)
        (rx/empty)
        (let [current-file-id (:current-file-id state)
              local?          (= current-file-id library-id)

              ldata           (dsh/lookup-file-data state library-id)
              component       (get-in ldata [:components component-id])
              comp-page-id    (:main-instance-page component)
              comp-page       (dsh/get-page ldata comp-page-id)
              objects         (:objects comp-page)

              changes (-> (pcb/empty-changes it)
                          (cli/generate-restore-component ldata component-id library-id comp-page objects))

              page-id
              (->> changes :redo-changes (keep :page-id) first)

              frames
              (->> changes :redo-changes (keep :frame-id))]

          (rx/of (dch/commit-changes changes)
                 (when local?
                   (ptk/data-event :layout/update {:page-id page-id :ids frames}))
                 ;; the restored main takes the current values of the tokens it
                 ;; applies, which no token edit reached while it was deleted
                 (if local?
                   (dwtp/propagate-workspace-tokens)
                   (dwtp/propagate-library-tokens library-id page-id [(:main-instance-id component)]))))))))

(defn restore-components
  "Restore multiple deleted component definded by a map with the component id as key and the component library as value"
  [components-data]
  (dm/assert! (map? components-data))
  (ptk/reify ::restore-components
    ptk/WatchEvent
    (watch [_ state _]
      (if-not (every? #(restorable-main-file? state %) (vals components-data))
        (rx/empty)
        (let [undo-id (js/Symbol)]
          (rx/concat
           (rx/of (dwu/start-undo-transaction undo-id))
           (rx/map #(restore-component (val %) (key %)) (rx/from components-data))
           (rx/of (dwu/commit-undo-transaction undo-id))))))))

(defn instantiate-component
  "Create a new shape in the current page, from the component with the given id
  in the given file library. Then selects the newly created instance."
  ([file-id component-id position]
   (instantiate-component file-id component-id position nil))
  ([file-id component-id position {:keys [start-move? initial-point id-ref origin frame-id]}]
   (dm/assert! (uuid? file-id))
   (dm/assert! (uuid? component-id))
   (dm/assert! (gpt/point? position))
   (ptk/reify ::instantiate-component
     ptk/WatchEvent
     (watch [it state _]
       (let [page      (dsh/lookup-page state)
             libraries (dsh/lookup-libraries state)

             objects   (:objects page)
             changes   (-> (pcb/empty-changes it (:id page))
                           (pcb/with-objects objects))

             current-file-id (:current-file-id state)

             [new-shape changes]
             (cli/generate-instantiate-component changes
                                                 objects
                                                 file-id
                                                 component-id
                                                 position
                                                 page
                                                 libraries
                                                 nil
                                                 frame-id
                                                 frame-id
                                                 {:force-frame? (some? frame-id)})
             component (ctn/get-component-from-shape new-shape libraries)

             undo-id (js/Symbol)]

         (when id-ref
           (reset! id-ref (:id new-shape)))

         (rx/of (ev/event
                 (-> {::ev/name "use-library-component"
                      ::ev/origin origin
                      :external-library (not= file-id current-file-id)
                      :is-variant (ctk/is-variant? component)}
                     (merge (meta it))))
                (dwu/start-undo-transaction undo-id)
                (dch/commit-changes changes)
                ;; Make the new instance get the token values from the current file, not from the component's library
                (dwtp/propagate-workspace-tokens {:page-id (:id page) :root-ids [(:id new-shape)]})
                (ptk/data-event :layout/update {:ids [(:id new-shape)]})
                (dws/select-shapes (d/ordered-set (:id new-shape)))
                (when start-move?
                  (dwtr/start-move initial-point #{(:id new-shape)}))
                (dwu/commit-undo-transaction undo-id)))))))

(defn detach-component
  "Remove all references to components in the shape with the given id,
  and all its children, at the current page."
  [id]
  (dm/assert! (uuid? id))
  (ptk/reify ::detach-component
    ptk/WatchEvent
    (watch [it state _]
      (let [page-id   (:current-page-id state)
            file-id   (:current-file-id state)
            objects   (dsh/lookup-page-objects state page-id)

            fdata     (dsh/lookup-file-data state file-id)
            libraries (dsh/lookup-libraries state)]

        (when (ctn/detachable? objects (get objects id))
          (rx/of (dch/commit-changes (-> (pcb/empty-changes it)
                                         (cli/generate-detach-component id fdata page-id libraries)))))))))

(defn detach-components
  "Remove all references to components in the shapes with the given ids"
  [ids]
  (dm/assert! (seq ids))
  (ptk/reify ::detach-components
    ptk/WatchEvent
    (watch [_ _ _]
      (let [undo-id (js/Symbol)]
        (rx/concat
         (rx/of (dwu/start-undo-transaction undo-id))
         (rx/map #(detach-component %) (rx/from ids))
         (rx/of (dwu/commit-undo-transaction undo-id)))))))

(def detach-selected-components
  (ptk/reify ::detach-selected-components
    ptk/WatchEvent
    (watch [it state _]
      (let [page-id          (:current-page-id state)
            file-id          (:current-file-id state)

            ;; FIXME: revisit, inefficient access
            objects          (dsh/lookup-page-objects state page-id)

            libraries        (dsh/lookup-libraries state)
            fdata            (dsh/lookup-file-data state file-id)

            selected         (->> state
                                  (dsh/lookup-selected)
                                  (cfh/clean-loops objects))

            selected-objects (map #(get objects %) selected)
            copies           (filter ctk/in-component-copy? selected-objects)
            can-detach?      (and (seq copies)
                                  (every? #(not (ctn/has-any-copy-parent? objects %)) selected-objects))

            changes (when can-detach?
                      (reduce
                       (fn [changes id]
                         (cli/generate-detach-component changes id fdata page-id libraries))
                       (pcb/empty-changes it)
                       selected))]

        (rx/of (when can-detach?
                 (dch/commit-changes changes)))))))

(defn go-to-component-file
  [file-id component update-layout?]

  (assert (uuid? file-id) "expected an uuid for `file-id`")
  (assert (ctk/check-component component) "expected a valid component")

  (ptk/reify ::nav-to-component-file
    ptk/WatchEvent
    (watch [_ state _]
      (if-not (accessible-main-file? state file-id)
        (rx/empty)
        (let [params (-> (rt/get-params state)
                         (assoc :file-id file-id)
                         (assoc :page-id (:main-instance-page component))
                         (assoc :component-id (:id component))
                         (assoc :update-layout update-layout?))]
          (rx/of (rt/nav :workspace params ::rt/new-window true)))))))

(defn page-tokens-ready?
  "Whether `event` tells that the page `page-id` holds the values of its
  tokens."
  [page-id event]
  (and (ptk/type? ::dwtc/tokens-ready event)
       (= page-id (:page-id (deref event)))))

(defn go-to-page-then
  "Open the page `page-id` and, at the first event of `stream` that
  `ready?` takes, emit the events of `(f)`."
  [stream ready? page-id f]
  (rx/merge
   (->> stream
        (rx/filter ready?)
        (rx/take 1)
        (rx/observe-on :async)
        (rx/mapcat (fn [_] (f))))
   (rx/of (dcm/go-to-workspace :page-id page-id))))

(defn go-to-local-component
  ;; id is the id of the component to go
  ;; additional-ids are ids of additional components on the same page
  ;; that will be selected and zoomed along the main one
  ;; update-layout? indicates if it should send a :layout/update event
  ;; for the parents of the component
  [& {:keys [id additional-ids update-layout? retries] :or {retries 0} :as options}]
  (ptk/reify ::go-to-local-component
    ptk/WatchEvent
    (watch [_ state stream]
      (let [current-page-id (:current-page-id state)
            data            (dsh/lookup-file-data state)
            objects         (dsh/lookup-page-objects state current-page-id)

            select-and-zoom
            (fn [ids]
              (let [parent-ids (when update-layout?
                                 (keep #(-> (get objects %) :parent-id) ids))]

                (if (and update-layout? (empty? parent-ids) (< retries 8))
                  ;; The objects are not loaded yet, wait and try again
                  (->> (rx/of (go-to-local-component (assoc options :retries (inc retries))))
                       (rx/delay 250))
                  (rx/concat
                   (rx/of (dws/select-shapes ids)
                          dwz/zoom-to-selected-shape)
                   (when update-layout?
                     (rx/of (ptk/data-event :layout/update {:ids parent-ids})))))))

            get-main-instance-id
            (fn [id page-id]
              (let [component (dm/get-in data [:components id])]
                (when (= (:main-instance-page component) page-id)
                  (:main-instance-id component))))]

        (when-let [component (dm/get-in data [:components id])]
          (let [page-id  (:main-instance-page component)
                shape-id (:main-instance-id component)
                additional-shape-ids (keep #(get-main-instance-id % page-id)
                                           additional-ids)
                ids (into (d/ordered-set shape-id) additional-shape-ids)]
            (when (some? page-id)
              (if (= page-id current-page-id)
                (select-and-zoom ids)
                (go-to-page-then stream (partial page-tokens-ready? page-id) page-id #(select-and-zoom ids))))))))))

(defn library-thumbnails-fetched
  [thumbnails]
  (ptk/reify ::library-thumbnails-fetched
    ptk/UpdateEvent
    (update [_ state]
      (update state :thumbnails merge
              (d/update-vals thumbnails (fn [uri] {:uri uri :rendered-at nil}))))))

(defn fetch-library-thumbnails
  [library-id]
  (ptk/reify ::fetch-library-thumbnails
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :get-file-object-thumbnails {:file-id library-id :tag "component"})
           (rx/map library-thumbnails-fetched)))))

(defn library-change-effects
  "Refreshes the effects of a library delta after the store has applied it."
  ([library-id changes notify-token-update?]
   (library-change-effects library-id changes notify-token-update? nil))
  ([library-id changes notify-token-update? {:keys [previous-tokens context]}]
   (ptk/reify ::library-change-effects
     IDeref
     (-deref [_] library-id)
     ptk/WatchEvent
     (watch [_ state stream]
       (let [stopper-s (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                                       (ptk/type? ::dw/initialize-workspace %)
                                       (and (ptk/type? ::library-change-effects %)
                                            (= library-id @%)))
                                  stream)
             opts      {:previous-tokens previous-tokens :context context}]
         (->>
          (rx/merge
           (->> (rx/of library-id)
                (rx/delay 5000)
                (rx/map fetch-library-thumbnails))
           (when (and (ch/tokens-lib-changed? changes)
                      (or (nil? context) (dwtp/reconciliation-context-current? state context)))
             (if (dwta/lazy? state)
               (rx/concat
                ;; The file-topic notification already drives the open file's page check.
                (when (not= library-id (:current-file-id state))
                  (rx/of (dwtc/check-page {:ids #{} :remote? true})))
                (when (leader/file-leader? (:workspace-presence state) (:session-id state))
                  (rx/of (dwtp/propagate-workspace-tokens (assoc opts :thumbnails-only? true)))))
               (rx/of (dwtp/propagate-workspace-tokens opts))))
           (when (and notify-token-update? (ch/notifiable-token-change-occured? changes))
             (rx/of (ntf/info (tr "workspace.tokens.notifications.source-sets-or-themes-updated")))))
          (rx/take-until stopper-s)))))))

(defn reset-component
  "Cancels all modifications in the shape with the given id, and all its children, in
  the current page. Set all attributes equal to the ones in the linked component,
  and untouched."
  [id]
  (dm/assert! (uuid? id))
  (ptk/reify ::reset-component
    ptk/WatchEvent
    (watch [it state _]
      (log/info :msg "RESET-COMPONENT of shape" :id (str id))
      (let [libraries  (:files state)
            page-id    (:current-page-id state)

            file       (dsh/lookup-file state)
            data       (:data file)

            container  (ctn/get-container data :page page-id)
            undo-id    (js/Symbol)

            changes
            (-> (pcb/empty-changes it)
                (cll/generate-reset-component file libraries container id))]

        (log/debug :msg "RESET-COMPONENT finished" :js/rchanges (log-changes
                                                                 (:redo-changes changes)
                                                                 file))
        (rx/of (dwu/start-undo-transaction undo-id)
               (dch/commit-changes changes)
               (dwu/commit-undo-transaction undo-id))))))

(defn reset-components
  "Cancels all modifications in the shapes with the given ids"
  [ids]
  (dm/assert! (seq ids))
  (ptk/reify ::reset-components
    ptk/WatchEvent
    (watch [_ _ _]
      (let [undo-id (js/Symbol)]
        (rx/concat
         (rx/of (dwu/start-undo-transaction undo-id))
         (rx/map #(reset-component %) (rx/from ids))
         (rx/of (dwu/commit-undo-transaction undo-id)))))))

(defn- valid-main-target?
  [state shape accepted-file-id]
  (and (ctk/instance-head? shape)
       (= accepted-file-id (:component-file shape))
       (accessible-main-file? state accepted-file-id)))

(defn update-component
  "Modify the component linked to the shape with the given id, in the
  current page, so that all attributes of its shapes are equal to the
  shape and its children. Also set all attributes of the shape
  untouched.

  NOTE: It's possible that the component to update is defined in an
  external library file, so this function may cause to modify a file
  different of that the one we are currently editing."
  ([id] (update-component id nil))
  ([id undo-group] (update-component id undo-group nil))
  ([id undo-group accepted-file-id]
   (dm/assert! (uuid? id))
   (ptk/reify ::update-component
     ptk/WatchEvent
     (watch [it state _]
       (log/info :msg "UPDATE-COMPONENT of shape" :id (str id) :undo-group undo-group)
       (let [;; One undo group for the commits in both files
             undo-group    (or undo-group (uuid/next))
             page-id       (:current-page-id state)

             libraries     (dsh/lookup-libraries state)
             file          (dsh/lookup-file state)
             fdata         (:data file)

             container     (ctn/get-container fdata :page page-id)
             shape         (ctn/get-shape container id)]

         (if-not (valid-main-target? state shape (or accepted-file-id (:component-file shape)))
           (rx/empty)
           (let [[local-changes nonlocal-changes]
                 (-> (pcb/empty-changes it)
                     (pcb/set-undo-group undo-group)
                     (pcb/with-container container)
                     (cll/generate-sync-shape-inverse libraries container id)
                     (cll/split-local-changes))]

             (log/debug :msg "UPDATE-COMPONENT finished"
                        :js/local-changes (log-changes
                                           (:redo-changes local-changes)
                                           fdata)
                        :js/nonlocal-changes (log-changes
                                              (:redo-changes nonlocal-changes)
                                              fdata))

             (rx/concat
              (rx/of
               (when (seq (:redo-changes local-changes))
                 (dch/commit-changes (assoc local-changes
                                            :file-id (:id file))))
               (when (seq (:redo-changes nonlocal-changes))
                 (dch/commit-changes (assoc nonlocal-changes
                                            :file-id (:component-file shape)))))
              ;; the layouts it changes in this file, the main's among them
              ;; when its component is local, reflow as those of the copies
              ;; a sync changes
              (->> (cond-> (:redo-changes local-changes)
                     (= (:component-file shape) (:id file))
                     (into (:redo-changes nonlocal-changes)))
                   (mapcat #(map (fn [frame] [(:page-id %) (:id frame)]) (ch/frames-changed fdata %)))
                   (distinct)
                   (group-by first)
                   (map (fn [[page-id frames]]
                          (ptk/data-event :layout/update {:page-id page-id
                                                          :ids (mapv second frames)
                                                          :undo-group undo-group})))
                   (rx/from))))))))))

(defn- update-component-thumbnail-sync
  [state component-id file-id tag]
  (let [data      (dsh/lookup-file-data state file-id)
        component (ctkl/get-component data component-id)
        page-id   (:main-instance-page component)
        root-id   (:main-instance-id component)]
    (if (features/active-feature? state "render-wasm/v1")
      ;; WASM: ask the worker to render it for the UI, without uploading;
      ;; the debounced path (update-component-thumbnail) uploads it. Frame
      ;; thumbnails are only shown by the SVG viewport.
      (when (= tag "component")
        (dwt.wasm/render-thumbnail file-id page-id root-id))
      (dwt/update-thumbnail file-id page-id root-id tag "update-component-thumbnail-sync"))))

(defn- render-component-thumbnail-event
  [[component-id file-id]]
  (let [file-id (or file-id (:current-file-id @st/state))]
    (update-component-thumbnail-sync
     @st/state component-id file-id "component")))

(defn- component-sync-provenance
  [provenance file-id]
  (cond-> (select-keys provenance [:revision-undo-group ::source-context ::dch/undo-origin])
    (get-in provenance [::target-contexts file-id])
    (assoc ::dch/derived-from (get-in provenance [::target-contexts file-id]))))

(defn- sync-source-current?
  [state provenance]
  (if-let [{:keys [file-id] :as context} (::source-context provenance)]
    (= context (dch/get-commit-context state file-id))
    true))

(defn- component-sync-events
  "The events that sync the copies of the components `component-ids` of the
  library `file-id`: in the current file, and in the library when it is
  another file."
  [current-file-id component-ids file-id undo-group provenance]
  (map (fn [target-id]
         (sync-file target-id file-id :components component-ids undo-group
                    (component-sync-provenance provenance target-id)))
       (cond-> [current-file-id]
         (not= current-file-id file-id) (conj file-id))))

(defn update-component-sync
  "Update the main of the copy `shape-id` from the copy (see
  `update-component`), in one undo entry with the sync of its copies."
  ([shape-id file-id] (update-component-sync shape-id file-id nil))
  ([shape-id file-id undo-group]
   (ptk/reify ::update-component-sync
     ptk/WatchEvent
     (watch [_ state _]
       (let [page         (dsh/lookup-page state)
             shape        (ctn/get-shape page shape-id)
             component-id (:component-id shape)
             undo-id      (js/Symbol)
             ;; One undo group for the update and the syncs, in any file
             undo-group   (or undo-group (uuid/next))]
         (if-not (valid-main-target? state shape file-id)
           (rx/empty)
           (rx/concat
            (rx/of (dwu/start-undo-transaction undo-id)
                   (update-component shape-id undo-group file-id)
                   ;; The main may be on another page.
                   (update-component-thumbnail-sync state component-id file-id "frame")
                   (update-component-thumbnail-sync state component-id file-id "component"))
            (rx/from (component-sync-events (:current-file-id state) #{component-id} file-id undo-group nil))
            (rx/of (dwu/commit-undo-transaction undo-id)))))))))

(defn launch-components-sync
  "Launch a sync of the current file and of the library file of the
  components `component-ids`, a set."
  ([component-ids file-id] (launch-components-sync component-ids file-id nil))
  ([component-ids file-id undo-group]
   (launch-components-sync component-ids file-id undo-group nil))
  ([component-ids file-id undo-group provenance]
   (ptk/reify ::launch-components-sync
     ptk/WatchEvent
     (watch [_ state _]
       (let [current-file-id (:current-file-id state)
             undo-id         (js/Symbol)
             provenance      (cond-> provenance undo-group (assoc ::dch/undo-origin undo-group))
             ;; One undo group for the syncs of both files
             undo-group      (or undo-group (uuid/next))]
         (when (and current-file-id (sync-source-current? state provenance))
           (rx/concat
            (rx/of (dwu/start-undo-transaction undo-id))
            (rx/from (component-sync-events current-file-id component-ids file-id undo-group provenance))
            (rx/of (dwu/commit-undo-transaction undo-id)))))))))

(defn update-component-thumbnails
  "Update the thumbnails of `components`, a coll of [component-id file-id]:
  rendered and uploaded by the worker with render-wasm, one after another
  otherwise."
  [components]
  (ptk/reify ::update-component-thumbnails
    ptk/WatchEvent
    (watch [_ state _]
      (if (features/active-feature? state "render-wasm/v1")
        (->> (rx/from components)
             (rx/map (fn [[component-id file-id]]
                       (let [data      (dsh/lookup-file-data state file-id)
                             component (ctkl/get-component data component-id)]
                         (when component
                           (dwt.wasm/render-thumbnail file-id
                                                      (:main-instance-page component)
                                                      (:main-instance-id component)
                                                      :persist? true)))))
             (rx/filter some?))
        (->> (rx/from components)
             (rx/map (fn [[component-id file-id]]
                       (update-component-thumbnail-sync state component-id file-id "component"))))))))

(def component-swap-layout-ids-type
  "Companion DataEvent type emitted by `component-swap` when `:skip-layout?`
   is set. Batch callers filter this exact keyword (libraries ns) — never a
   bare `::component-swap-layout-ids` in another namespace."
  ::component-swap-layout-ids)

(def ^:private component-swap-batch-done-type
  ::component-swap-batch-done)

(defn coalesce-skipped-layout
  "While `swap-source` runs, collect companion layout-id DataEvents from
   `stream`, then emit the union of ids for each destination and context.

   `swap-source` must emit WatchEvents already configured with
   `:skip-layout? true`. Uses a done marker (not `(rx/take (count …))`) so
   no-op swaps cannot hang the fold. Reads the buffer inside `rx/defer` so
   the id set is not frozen empty when `watch` returns."
  [stream swap-source]
  (let [layouts (volatile! {})]
    (rx/concat
     (rx/merge
      (->> stream
           (rx/take-until (rx/filter (ptk/type? component-swap-batch-done-type) stream))
           (rx/filter (ptk/type? component-swap-layout-ids-type))
           (rx/tap (fn [ev]
                     (let [payload @ev
                           target  (dissoc payload :ids)]
                       (vswap! layouts update target (fnil into []) (:ids payload)))))
           (rx/ignore))
      (rx/concat
       swap-source
       (rx/of (ptk/data-event component-swap-batch-done-type {}))))
     (rx/defer
      #(rx/from (map (fn [[target ids]]
                       (ptk/data-event :layout/update (assoc target :ids ids)))
                     @layouts))))))

(defn- closest-font-variant
  "The id of the variant of the family of the text node `node` closest to its
   weight and style, when its variant is not one of the family's."
  [node]
  (when-let [font (fonts/get-font-data (:font-id node))]
    (when-not (d/seek #(= (:id %) (:font-variant-id node)) (:variants font))
      (:id (fonts/find-closest-variant font (:font-weight node) (:font-style node))))))

(defn fix-font-variants
  "`changes` with each text content they set given variants of its own
   families: a sync or a variant switch can take a copy text's family from
   one side and its weight from the other (`mem:common/component-sync-contract`)."
  [changes]
  (let [fix-operation
        (fn [{:keys [type attr val] :as operation}]
          (if (and (= type :set) (= attr :content) (cttx/is-root-node? val))
            (update operation :val cttx/update-font-variants closest-font-variant)
            operation))]
    (update changes :redo-changes
            (fn [redo-changes]
              (mapv (fn [change]
                      (cond-> change
                        (= :mod-obj (:type change))
                        (update :operations #(mapv fix-operation %))))
                    redo-changes)))))

(defn component-swap
  "Swaps a component with another one.

   Optional `opts`:
   - `:skip-select?` — do not emit `select-shape` after the swap (batch callers
     restore selection once).
   - `:skip-layout?` — do not emit `:layout/update`; emit a companion
     `component-swap-layout-ids-type` DataEvent instead so the batch can
     coalesce one layout update."
  ([shape file-id id-new-component keep-touched?]
   (component-swap shape file-id id-new-component keep-touched? nil))
  ([shape file-id id-new-component keep-touched?
    {:keys [skip-select? skip-layout?] :or {skip-select? false skip-layout? false}}]
   (dm/assert! (uuid? id-new-component))
   (dm/assert! (uuid? file-id))
   (ptk/reify ::component-swap
     ptk/WatchEvent
     (watch [it state _]
       ;; First delete shapes so we have space in the layout otherwise we can have problems
       ;; in the grid creating new rows/columns to make space
       (let [libraries (dsh/lookup-libraries state)
             page      (dsh/lookup-page state)
             objects   (:objects page)]
         ;; Re-read from live state: sibling swaps / layout can move this head.
         ;; Gone from objects → no-op (do not swap a closed-over stale shape).
         (if-let [shape (get objects (:id shape))]
           (let [ldata      (dsh/lookup-file-data state file-id)
                 undo-id    (js/Symbol)
                 tx         (get-in state [:workspace-undo :transaction])
                 undo-group (or (:undo-group tx) (:commit-group tx)
                                (uuid/next))

                 [new-shape changes update-layout-ids]
                 (-> (pcb/empty-changes it (:id page))
                     (pcb/set-undo-group undo-group)
                     (clv/generate-component-swap-in-place page libraries ldata shape
                                                           id-new-component keep-touched?))

                 updated-objects  (pcb/get-objects changes)
                 new-children-ids (cfh/get-children-ids-with-self updated-objects (:id new-shape))
                 new-text-ids     (->> new-children-ids
                                       (keep (fn [id]
                                               (when-let [child (get updated-objects id)]
                                                 (when (and (cfh/text-shape? child)
                                                            (not= :fixed (:grow-type child)))
                                                   id))))
                                       (vec))

                 ;; A swap inside a main also syncs the copies of that main,
                 ;; so the commit does not leave them with the old component
                 {:keys [changes layout-ids follow-up]}
                 (dwmp/propagate-main-changes state changes (:id page))

                 update-layout-ids (concat update-layout-ids new-children-ids layout-ids)]
             (rx/of
              (dwu/start-undo-transaction undo-id)
              (dwmp/commit-with-follow-up
               (fix-font-variants changes)
               (fn [commit]
                 (let [group        (:undo-group commit)
                       undo-options {:undo-group group
                                     :revision-undo-group (get commit :revision-undo-group group)
                                     :page-id (:id page)
                                     ::dch/derived-from (::dch/context commit)
                                     ::dch/undo-origin group}
                       layout       (assoc undo-options :ids update-layout-ids)]
                   (rx/concat
                    (follow-up commit)
                    (rx/of
                     ;; Use the current file's tokens, not the component library's.
                     (dwtp/propagate-workspace-tokens
                      (assoc (dissoc undo-options ::dch/undo-origin)
                             :root-ids [(:id new-shape)]))
                     (when (and (features/active-feature? state "render-wasm/v1")
                                (seq new-text-ids))
                       (dwwt/resize-wasm-text-all new-text-ids
                                                  (assoc undo-options :skip-component-sync? true)))
                     (if skip-layout?
                       (ptk/data-event component-swap-layout-ids-type
                                       (assoc layout :file-id (:file-id commit)))
                       (dwmp/layout-update commit layout))
                     (when-not skip-select?
                       (dws/select-shape (:id new-shape) false)))))))
              (dwu/commit-undo-transaction undo-id)))
           (rx/empty)))))))

(defn component-multi-swap
  "Swaps several components with another one"
  [shapes file-id id-new-component]
  (dm/assert! (seq shapes))
  (dm/assert! (uuid? id-new-component))
  (dm/assert! (uuid? file-id))
  (ptk/reify ::component-multi-swap
    ev/Event
    (-data [_]
      {::ev/name "component-swap"})

    ptk/WatchEvent
    (watch [_ state stream]
      (let [undo-id   (js/Symbol)
            swap-opts {:skip-select? true :skip-layout? true}]
        (log/info :msg "COMPONENT-SWAP"
                  :file (debug-pretty-file file-id state)
                  :id-new-component id-new-component
                  :undo-id undo-id)
        (rx/concat
         (rx/of (dwu/start-undo-transaction undo-id))
         (coalesce-skipped-layout
          stream
          (->> (rx/from shapes)
               (rx/map #(component-swap % file-id id-new-component false swap-opts))))
         (rx/of (dwu/commit-undo-transaction undo-id)
                (dwsp/open-specialized-panel :component-swap)))))))

(def valid-asset-types
  #{:colors :components :typographies})

(def ^:private text-size-attrs
  "Shape attributes whose change can change the size of an auto-grow text."
  #{:grow-type :width :height :layout-item-h-sizing :layout-item-v-sizing})

(defn- without-fills
  "Text `content` without its fills, which do not change its layout."
  [content]
  (cttx/transform-nodes #(apply dissoc % :fills cttx/text-fill-attrs) content))

(defn- text-size-change?
  "True when `change` can change the size of the text `shape`: it sets a
  size attribute, or content that differs in more than its fills. Sync only
  emits operations for attributes that changed."
  [shape {:keys [type operations]}]
  (and (= :mod-obj type)
       (some (fn [{:keys [attr val] :as op}]
               (and (= :set (:type op))
                    (or (contains? text-size-attrs attr)
                        (and (= :content attr)
                             (not= (without-fills (:content shape))
                                   (without-fills val))))))
             operations)))

(defn- grow-type-after
  "Grow type of text `shape` once `change` is applied."
  [shape {:keys [operations]}]
  (or (->> operations
           (filter #(and (= :set (:type %)) (= :grow-type (:attr %))))
           (last)
           :val)
      (:grow-type shape)))

(defn- sync-auto-grow-text-ids-on-page
  "Text ids from sync redo-changes on `page-id` that are auto-grow once the
  change is applied and whose size the change can alter. Shapes come from
  pre-commit `objects`; the grow type comes from the change when it sets
  one. Off-page, non-text and ids :fixed after the change are excluded."
  [changes page-id objects]
  (into []
        (comp
         (filter #(= page-id (:page-id %)))
         (filter (fn [{:keys [id] :as change}]
                   (when-let [shape (get objects id)]
                     (and (cfh/text-shape? shape)
                          (not= :fixed (grow-type-after shape change))
                          (text-size-change? shape change)))))
         (map :id)
         (distinct))
        (:redo-changes changes)))

(defn set-updating-library
  [updating?]
  (ptk/reify ::set-updating-library
    ptk/UpdateEvent
    (update [_ state]
      (if updating?
        (assoc state :updating-library true)
        (dissoc state :updating-library)))))

(defn- sync-file-follow-up
  "After a sync commit, schedule current-page auto-grow text re-measure,
   then layout. Re-measure heals box size only; it does not clear a stale
  :geometry-group flag. The re-measure commit carries
  :skip-component-sync? so it does not start another sync; the resize
  itself never marks :geometry-group (it uses :ignore-touched). Keep
  per-page updated-frames layout and thumbnail clears.
  An auto-grow text copy with overridden content keeps its own size on
  sync on each axis its content sets (width for :auto-width, height for
  both), using the grow type the copy ends with after the sync: the
  main's size on that axis is not a change. The copy still
  follows the main's position and other axis. When the sync changes its
  content or size, the re-measure updates the size on the current page,
  and the page-open check on other pages."
  [commit updated-frames current-page-id objects wasm?]
  (let [undo-options  (assoc (select-keys commit [:revision-undo-group :undo-group])
                             ::dch/derived-from (::dch/context commit)
                             ::dch/undo-origin (:undo-group commit))
        layout-event  (fn [page-id ids]
                        (ptk/data-event :layout/update
                                        (assoc undo-options :file-id (:file-id commit)
                                               :page-id page-id :ids ids)))
        remeasure-ids (when (and wasm? (some? current-page-id))
                        (sync-auto-grow-text-ids-on-page commit current-page-id objects))
        frames-by-page (group-by :page-id updated-frames)
        ;; Re-measure-only layout when the current page has texts to heal but
        ;; no synced frames entry (covers empty updated-frames too).
        remeasure-only-layout? (and (seq remeasure-ids)
                                    (nil? (get frames-by-page current-page-id)))]
    (rx/concat
     ;; Schedule re-measure before layout (swap pattern: debounce ~40ms vs
     ;; layout buffer ~100ms).
     (when (seq remeasure-ids)
       (rx/of (dwwt/resize-wasm-text-all remeasure-ids
                                         (assoc undo-options :page-id current-page-id :skip-component-sync? true))))
     (rx/merge
      ;; Per-page layout for synced frames; merge re-measure ids into the
      ;; current page so hug sees the post-re-measure box.
      (->> frames-by-page
           (map (fn [[page-id frames]]
                  (let [ids (cond-> (mapv :id frames)
                              (and (= page-id current-page-id)
                                   (seq remeasure-ids))
                              (into remeasure-ids))]
                    (layout-event page-id ids))))
           (rx/from))
      (when remeasure-only-layout?
        (rx/of (layout-event current-page-id remeasure-ids)))
      (dwmp/clear-frame-thumbnails (:file-id commit) updated-frames)))))

(defn- mark-library-synced
  "Tells the backend that `file-id` is synced with `library-id`. Only the
  update notice depends on it, so a failure (e.g. edit rights lost
  meanwhile) is logged and ignored."
  [file-id library-id]
  (->> (rp/cmd! :update-file-library-sync-status
                {:file-id file-id
                 :library-id library-id})
       (rx/catch (fn [cause]
                   (log/warn :hint "unable to mark the library as synced"
                             :file-id (str file-id)
                             :library-id (str library-id)
                             :cause cause)
                   (rx/empty)))))

(defn- restore-library-synced-at
  "Puts back the sync date of `library-id` a rejected sync moved forward,
   so its update notice can show again."
  [library-id synced-at]
  (ptk/reify ::restore-library-synced-at
    ptk/UpdateEvent
    (update [_ state]
      (d/update-in-when state [:files library-id] assoc :synced-at synced-at))))

(defn- sync-save-events
  [stream frontend-s {:keys [file-id library-id file-vern undo-group synced-at restore-at refused
                             started-live?]}]
  (let [stopper-s     (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                                      (ptk/type? ::dw/initialize-workspace %)
                                      (and (ptk/type? ::dw/bundle-fetched %)
                                           (= file-id (:file-id @%))
                                           (not= file-vern (get-in @% [:file :vern]))))
                                 stream)
        same-file?    #(contains? (:file-ids @%) file-id)
        same-group?   #(contains? (:undo-groups @%) undo-group)
        rejected-s    (->> stream
                           (rx/filter (ptk/type? ::dps/save-rejected))
                           (rx/filter same-file?)
                           (rx/filter same-group?))
        rolled-back-s (->> stream
                           (rx/filter (ptk/type? ::dps/rolled-back))
                           (rx/filter same-file?))
        restore       (if (= ::unchanged synced-at)
                        (rx/empty)
                        (rx/of (restore-library-synced-at library-id synced-at)))
        saved-s       (->> (rx/concat (rx/ignore frontend-s) (rx/of nil))
                           (rx/mapcat (fn [_]
                                        (if @refused
                                          (rx/of ::refused)
                                          (->> (rx/timer 3000)
                                               (rx/mapcat (fn [_] (dps/wait-persisted)))
                                               (rx/map (constantly ::saved))
                                               (rx/if-empty ::failed))))))]
    (->> (rx/merge (rx/map (constantly ::rejected) rejected-s) saved-s)
         (rx/take 1)
         (rx/mapcat
          (fn [outcome]
            (case outcome
              ::refused restore
              ::saved
              (rx/concat
               ;; The library can disappear or move to trash during the save.
               (when started-live?
                 (rx/of (ptk/reify ::mark-library-synced
                          ptk/WatchEvent
                          (watch [_ state _]
                            (when (live-library? state library-id)
                              (mark-library-synced file-id library-id))))))
               (when restore-at
                 (rx/of #(d/update-in-when % [:files library-id]
                                           (fn [library]
                                             (if (identical? restore-at (::dps/restored-library-at library))
                                               (dissoc library ::dps/restored-library-at)
                                               library))))))
              ;; Restore the date now, but check for updates only when the
              ;; rollback reaches the live file. Terminal releases keep the
              ;; existing file-only match.
              (rx/merge
               (->> (cond->> rolled-back-s
                      (= outcome ::rejected) (rx/filter same-group?))
                    (rx/take 1)
                    (rx/mapcat (fn [_] (dps/wait-persisted)))
                    (rx/map (fn [_] (notify-sync-file))))
               restore))))
         (rx/take-until stopper-s))))

(defn sync-file
  "Synchronize the given file from the given library. Walk through all
  shapes in all pages in the file that use some color, typography or
  component of the library, and copy the new values to the shapes. Do
  it also for shapes inside components of the local file library.

  If it's known that only one asset has changed, you can give its
  type and id, and only shapes that use it will be synced, thus avoiding
  a lot of unneeded checks. For components, the id can also be a set.
  Only a sync of the whole library marks it as synced, so the updates of
  its other assets are still offered."
  ([file-id library-id]
   (sync-file file-id library-id nil nil))
  ([file-id library-id asset-type asset-id]
   (sync-file file-id library-id asset-type asset-id nil))
  ([file-id library-id asset-type asset-id undo-group]
   (sync-file file-id library-id asset-type asset-id undo-group nil))
  ([file-id library-id asset-type asset-id undo-group provenance]
   (dm/assert! (uuid? file-id))
   (dm/assert! (uuid? library-id))
   (dm/assert! (or (nil? asset-type)
                   (contains? valid-asset-types asset-type)))
   (dm/assert! (or (nil? asset-id)
                   (uuid? asset-id)
                   (and (= :components asset-type)
                        (set? asset-id))))
   (let [;; The sync date this sync replaced, if it replaced one
         synced-at (volatile! ::unchanged)]
     (ptk/reify ::sync-file
       ptk/UpdateEvent
       (update [_ state]
         (if (and (not= file-id library-id)
                  (nil? asset-type)
                  (nil? asset-id)
                  (sync-source-current? state provenance)
                  (dch/restore-allows-commit? state file-id (::dch/derived-from provenance)))
           (do (vreset! synced-at (dm/get-in state [:files library-id :synced-at]))
               (d/update-in-when state [:files library-id] assoc :synced-at (ct/now)))
           state))

       ptk/WatchEvent
       (watch [it state stream]
         (when (and (some? file-id) (some? library-id)
                    (sync-source-current? state provenance)
                    (dch/restore-allows-commit? state file-id (::dch/derived-from provenance)))
           (let [tx              (dm/get-in state [:workspace-undo :transaction])
                 ;; The sync, text re-measure and layout share a local undo group.
                 ;; Inside an undo transaction (color and typography edits)
                 ;; the group is the transaction's, so the edit and its sync
                 ;; undo and roll back together
                 undo-group      (or undo-group (:undo-group tx) (:commit-group tx) (uuid/next))

                 _               (log/info :msg "SYNC-FILE"
                                           :file (debug-pretty-file file-id state)
                                           :library (debug-pretty-file library-id state)
                                           :asset-type asset-type
                                           :asset-id asset-id
                                           :undo-group undo-group)

                 ldata           (dsh/lookup-file-data state file-id)
                 libraries       (dsh/lookup-libraries state)
                 current-file-id (:current-file-id state)

                 ;; the components of the file the sync changes are synced
                 ;; too, until none is left, in one commit
                 {:keys [changes changed-ids]}
                 (cll/generate-sync-file-cascade (pcb/empty-changes it)
                                                 undo-group
                                                 asset-type
                                                 file-id
                                                 asset-id
                                                 library-id
                                                 libraries
                                                 current-file-id)

                 changes         (fix-font-variants changes)

                 updated-frames  (dwmp/changed-frames ldata changes)

                 pending-ids     (dwmp/sync-file-pending-ids file-id changes)

                 current-page-id (when (= current-file-id file-id) (:current-page-id state))
                 consumer-base   (when (and current-file-id (not= file-id current-file-id))
                                   (dch/get-commit-context state current-file-id))

                 commit-changes  (cond-> (merge changes
                                                (select-keys provenance [::dch/derived-from ::dch/undo-origin])
                                                {:file-id file-id})
                                   (not= file-id library-id)
                                   (assoc ::dch/undo-dependencies #{library-id})

                                   (::cll/component-sync (meta changes))
                                   (merge (select-keys provenance [:revision-undo-group])
                                          {:revision-tags #{:derived/component-sync}}))

                 refused         (volatile! false)
                 frontend-sync   (rx/of
                                  (set-updating-library false)
                                  (ntf/hide {:tag :sync-dialog})
                                  (when (seq (:redo-changes changes))
                                    (dwmp/commit-with-follow-up
                                     commit-changes
                                     (fn [commit]
                                       (rx/concat
                                        (sync-file-follow-up
                                         commit updated-frames current-page-id
                                         (dsh/lookup-page-objects state file-id current-page-id)
                                         (features/active-feature? state "render-wasm/v1"))
                                        ;; Copies in the open file also depend on
                                        ;; the components changed by this cascade.
                                        (when (and consumer-base (seq changed-ids))
                                          (let [provenance (assoc (select-keys commit [:revision-undo-group])
                                                                  ::source-context (::dch/context commit)
                                                                  ::dch/derived-from consumer-base
                                                                  ::dch/undo-origin (:undo-group commit))]
                                            (rx/of (sync-file current-file-id file-id :components
                                                              changed-ids undo-group provenance))))))
                                     (fn []
                                       (vreset! refused true)
                                       (rx/empty)))))]

             (log/debug :msg "SYNC-FILE finished" :js/rchanges (log-changes
                                                                (:redo-changes changes)
                                                                ldata))
             (cond->> (wrf/with-pending :sync-file pending-ids frontend-sync)
               (and (not= file-id library-id) (nil? asset-type) (nil? asset-id))
               ;; Subscribe to rejection before the sync emits any commits.
               ;; Start the flush timer only after those events are emitted.
               (rx/connect
                (fn [frontend-s]
                  (rx/merge
                   (sync-save-events stream frontend-s
                                     {:file-id file-id
                                      :library-id library-id
                                      :file-vern (:vern (dsh/lookup-file state file-id))
                                      :undo-group undo-group
                                      :refused refused
                                      :restore-at (get-in state [:files library-id ::dps/restored-library-at])
                                      :synced-at @synced-at
                                      :started-live? (live-library? state library-id)})
                   frontend-s)))))))))))


;; FIXME: the data should be set on the backend for clock consistency


(def ignore-sync
  "Mark the file as ignore syncs. All library changes before this moment will not
   ber notified to sync."
  (ptk/reify ::ignore-sync
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (:current-file-id state)]
        (assoc-in state [:files file-id :ignore-sync-until] (ct/now))))

    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)]
        (->> (rp/cmd! :ignore-file-library-sync-status
                      {:file-id file-id
                       :date (ct/now)})
             (rx/ignore))))))

(defn assets-need-sync
  "Get a lazy sequence of all the assets of each type in the library that have
  been modified after the last sync of the library. The sync date may be
  overriden by providing a ignore-until parameter."
  ([library file-data]
   (assets-need-sync library file-data nil))
  ([library file-data ignore-until]
   (when (not= (:id library) (:id file-data))
     (let [sync-date (max (:synced-at library) (or ignore-until 0))]
       (when (> (:modified-at library) sync-date)
         (ctf/used-assets-changed-since file-data library sync-date))))))

(defn- restored-sync-check?
  [library ignore-until]
  (when-let [restore-at (::dps/restored-library-at library)]
    (or (nil? ignore-until) (> restore-at ignore-until))))

(defn- sync-writes?
  [libraries file-id library-id asset-type asset-id]
  (seq (:redo-changes
        (cll/generate-sync-file-changes (pcb/empty-changes) nil asset-type file-id
                                        asset-id library-id libraries file-id true))))

(defn- uses-library-assets?
  [file-data library-id]
  (some #(or (ctk/uses-library-components? % library-id)
             (cts/uses-library-colors? % library-id)
             (ctt/uses-library-typographies? % library-id))
        (mapcat ctn/shapes-seq (ctf/containers-seq file-data))))

(defn- get-restored-sync-candidates
  [file-data {:keys [id data]}]
  (let [{:keys [colors typographies]} data]
    (for [container (ctf/containers-seq file-data)
          shape (ctn/shapes-seq container)
          [asset-type asset-id]
          (concat (when (ctk/uses-library-components? shape id)
                    [[:component (:component-id shape)]])
                  (map #(vector :color %) (ctl/get-color-ids-to-sync shape id colors))
                  (map #(vector :typography %) (clla/get-typography-ids-to-sync shape id typographies)))]
      {:asset-type asset-type
       :asset-id asset-id
       :shape-id (:id shape)
       :container-id (:id container)})))

(defn get-library-sync-assets
  "List used assets to offer for sync. After a live restore, consider older
   definitions and missing assets whose references would be detached."
  [libraries file-data library ignore-until]
  (cond
    ;; An unread library does not prove that any definition disappeared.
    (nil? (:data library))
    nil

    (restored-sync-check? library ignore-until)
    (let [file-id    (:id file-data)
          library-id (:id library)
          libraries  (assoc-in libraries [file-id :data] file-data)]
      (sequence
       (comp (d/distinct-xf (juxt :asset-type :asset-id))
             (filter (fn [{:keys [asset-type asset-id]}]
                       (or (not= :component asset-type)
                           (sync-writes? libraries file-id library-id :components asset-id)))))
       (get-restored-sync-candidates file-data library)))

    (some? (:deleted-at library))
    (let [file-id    (:id file-data)
          library-id (:id library)
          libraries  (assoc-in libraries [file-id :data] file-data)]
      (when-let [candidates (seq (assets-need-sync library file-data ignore-until))]
        ;; All candidates read the same consumer snapshot. Share its index
        ;; instead of scanning the file per component, and skip it for styles.
        (let [index               (delay (cfci/build-index file-data))
              pairs               (into #{} (map (juxt :asset-type :asset-id)) candidates)
              changed-component?  (fn [[asset-type asset-id]]
                                    (when (= :component asset-type)
                                      (seq (:redo-changes
                                            (cll/generate-sync-component-changes
                                             @index file-id asset-id library-id libraries file-id)))))
              components          (into #{} (filter changed-component?) pairs)
              colors-typographies (into #{}
                                        (comp (remove #(= :component (:asset-type %)))
                                              (map (juxt :asset-type :asset-id)))
                                        (get-restored-sync-candidates file-data library))
              effective           (into components colors-typographies)]
          (sequence
           (comp (filter (fn [{:keys [asset-type asset-id]}]
                           (contains? effective [asset-type asset-id])))
                 (d/distinct-xf (juxt :asset-type :asset-id)))
           candidates))))

    :else
    (assets-need-sync library file-data ignore-until)))

(defn- mark-tokens-source-synced
  "Record that the file is in sync with its tokens source, as it was at
  `modified-at`. For a source marked for deletion, update only the local
  date. The date also tells which assets have updates to accept, so it
  stays when the file uses any of them."
  [{:keys [context library-id modified-at]}]
  (ptk/reify ::mark-tokens-source-synced
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id   (:file-id context)
            file-data (dsh/lookup-file-data state file-id)
            library   (dsh/lookup-file state library-id)]
        (when (and (dwtp/reconciliation-context-current? state context)
                   (= library-id (:tokens-source file-data))
                   (= modified-at (:modified-at library))
                   (empty? (get-library-sync-assets (dsh/lookup-libraries state) file-data library nil)))
          (rx/concat
           (rx/of #(d/update-in-when % [:files library-id] assoc :synced-at modified-at))
           (when (live-library? state library-id)
             (mark-library-synced file-id library-id))))))))

(defmethod ptk/resolve ::tokens-source-propagation
  [_ {:keys [run-id context] :as params}]
  ;; Follows the propagation `run-id` of a tokens source that changed while
  ;; the file was closed (see `app.main.data.workspace.tokens.correction`).
  ;; Without a failure, the sync is recorded once its values are saved.
  (ptk/reify ::tokens-source-propagation
    ptk/WatchEvent
    (watch [_ _ stream]
      (let [file-id   (:file-id context)
            stopper-s (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                                      (ptk/type? ::dw/initialize-workspace %)
                                      (ptk/type? ::dwtp/propagation-failed %)
                                      (and (or (ptk/type? ::dps/save-rejected %)
                                               (ptk/type? ::dps/rolled-back %))
                                           (contains? (:file-ids @%) file-id)))
                                 stream)]
        (->> stream
             (rx/filter (ptk/type? ::dwtp/propagation-finished))
             (rx/filter #(= run-id (deref %)))
             (rx/take 1)
             ;; As `sync-file`: the pause that groups the edits, and the save
             (rx/mapcat (fn [_] (rx/timer 3000)))
             (rx/mapcat (fn [_] (dps/wait-persisted)))
             (rx/map (fn [_] (mark-tokens-source-synced params)))
             (rx/take-until stopper-s))))))

(defn update-libraries
  "Sync the file `file-id` from each library of `library-ids`, then
  propagate the file's tokens, so that its copies take the token values
  of the file's token status, not the library's."
  [file-id library-ids]
  (ptk/reify ::update-libraries
    ptk/WatchEvent
    (watch [_ state _]
      ;; The selection can outlive the data that produced the offer.
      (let [installed (when (= file-id (:current-file-id state))
                        (filter #(dsh/installed-library? state (dsh/lookup-file state %)) library-ids))]
        (if (seq installed)
          (rx/concat
           (rx/from (map #(sync-file file-id %) installed))
           (rx/of (dwtp/propagate-workspace-tokens)))
          (rx/of (set-updating-library false)))))))

(defn notify-sync-file
  "Notify the user that there are updates in the libraries used by the
   current file, and ask if he wants to update them now."
  []
  (ptk/reify ::notify-sync-file
    ptk/WatchEvent
    (watch [_ state stream]
      (let [file-id      (:current-file-id state)
            file         (dsh/lookup-file state file-id)
            file-data    (get file :data)
            ignore-until (get file :ignore-sync-until)
            permissions  (:permissions state)
            stopper-s    (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                                         (ptk/type? ::dw/initialize-workspace %))
                                    stream)

            libraries-need-sync
            (->> (vals (get state :files))
                 (filter #(dsh/installed-library? state %))
                 (filter (fn [library]
                           (if (restored-sync-check? library ignore-until)
                             (uses-library-assets? file-data (:id library))
                             (seq (assets-need-sync library file-data ignore-until))))))]

        (if-not (and (:can-edit permissions)
                     (seq libraries-need-sync))
          ;; No candidate libraries to check for actual changes.
          (rx/empty)

          ;; Defer the expensive change generation check to avoid blocking the UI.
          ;; For files with many libraries, this prevents stuttering/freezing.
          (->> (rx/timer 0)
               (rx/map (fn [_]
                         ;; This runs asynchronously on the next tick.
                         ;; Filter libraries to only those that would produce actual sync changes.
                         (let [libraries (dsh/lookup-libraries state)]
                           (filterv (fn [library]
                                      (if (or (restored-sync-check? library ignore-until)
                                              (some? (:deleted-at library)))
                                        (seq (get-library-sync-assets libraries file-data library ignore-until))
                                        (sync-writes? libraries file-id (:id library) nil nil)))
                                    libraries-need-sync))))
               (rx/filter seq)
               (rx/map (fn [libraries-with-changes]
                         (let [do-more-info
                               #(modal/show! :libraries-dialog {:starting-tab "updates" :file-id file-id})

                               do-update
                               #(st/emit! (update-libraries file-id (map :id libraries-with-changes))
                                          (ntf/hide))

                               do-dismiss
                               #(st/emit! ignore-sync (ntf/hide))]

                           (ntf/dialog
                            :content (tr "workspace.updates.there-are-updates")
                            :controls :inline-actions
                            :links   [{:label (tr "workspace.updates.more-info")
                                       :callback do-more-info}]
                            :cancel {:label (tr "workspace.updates.dismiss")
                                     :callback do-dismiss}
                            :accept {:label (tr "workspace.updates.update")
                                     :callback do-update}
                            :tag :sync-dialog))))
               (rx/take-until stopper-s)))))))

(defn touch-components
  "Update the modified-at attribute of the components `ids` of the file
  `file-id` (the open one when nil) to now, in a single commit. `context`
  is the state of the edit it follows, if any (`dch/get-commit-context`)."
  ([ids] (touch-components ids nil nil nil))
  ([ids file-id revision-undo-group context]
   (dm/assert!
    "expected a collection of uuids for `ids`"
    (every? uuid? ids))
   (ptk/reify ::touch-components
     cljs.core/IDeref
     (-deref [_] (map #(vector % file-id) ids))

     ptk/WatchEvent
     (watch [it state _]
       (let [file-id (or file-id (:current-file-id state))]
         (when (dch/restore-allows-commit? state file-id context)
           (let [data    (dsh/lookup-file-data state file-id)
                 now     (ct/now)
                 changes (reduce (fn [changes id] (pcb/touch-component changes id now))
                                 (-> (pcb/empty-changes it)
                                     (pcb/with-library-data data))
                                 ids)]
             (when (seq (:redo-changes changes))
               (rx/of (dch/commit-changes {:origin it
                                           :file-id file-id
                                           :redo-changes (:redo-changes changes)
                                           :undo-changes []
                                           :save-undo? false
                                           :revision-tags #{:derived/touch-component}
                                           :revision-undo-group revision-undo-group
                                           ::dch/derived-from context
                                           ;; Follows an already applied change, including undo/redo.
                                           :ignore-save-lock true}))))))))))

(defn- persist-shared-component-thumbnails
  "Update the thumbnails of `components`, a coll of [component-id file-id],
  when their file is a shared library, so the files that use it see them.
  The workspace renders its own stale thumbnails when it shows them."
  [components]
  (ptk/reify ::persist-shared-component-thumbnails
    ptk/WatchEvent
    (watch [_ state _]
      (let [shared? (fn [[_ file-id]] (:is-shared (dsh/lookup-file state file-id)))]
        (when-let [components (seq (filter shared? components))]
          (rx/of (update-component-thumbnails components)))))))

(defn components-changed
  "Mark the components `component-ids`, a set, modified and sync their copies
   in the open file and their library as one action. The component watcher
   also updates thumbnails."
  ([component-ids file-id undo-group]
   (components-changed component-ids file-id undo-group undo-group))
  ([component-ids file-id undo-group revision-undo-group]
   (components-changed component-ids file-id undo-group revision-undo-group nil))
  ([component-ids file-id undo-group revision-undo-group provenance]
   (ptk/reify ::components-changed
     cljs.core/IDeref
     (-deref [_] (map #(vector % file-id) component-ids))

     ptk/WatchEvent
     (watch [_ _ _]
       (rx/of
        (touch-components component-ids file-id revision-undo-group (::source-context provenance))
        (launch-components-sync component-ids file-id undo-group
                                (assoc provenance :revision-undo-group revision-undo-group)))))))

(def ^:private propagation-tail-ms
  "Wait after the work that sets the token values ends, for the commits
  that follow it: the batch of its last commit, and the geometry the
  renderer applies after the values."
  100)

(defn- main-ancestor
  "The main instance `shape` is or lies inside, through any copies nested in
  it, or nil."
  [objects shape]
  (loop [shape shape]
    (cond
      (or (nil? shape) (cfh/root? shape)) nil
      (ctk/main-instance? shape)          shape
      :else                               (recur (get objects (:parent-id shape))))))

(defn- moves-whole-mains?
  "Whether the `changes` of a translation commit, applied on the file
  `data`, move only shapes outside mains, or whole mains: every shape they
  move inside a main moves with the main's root."
  [data changes]
  (every? (fn [[page-id changes]]
            (let [objects (dm/get-in data [:pages-index page-id :objects])
                  ids     (into #{} (map :id) changes)]
              (every? (fn [id]
                        (let [main (main-ancestor objects (get objects id))]
                          (or (nil? main)
                              (contains? ids (:id main)))))
                      ids)))
          (group-by :page-id (filter #(= :mod-obj (:type %)) changes))))

(defn watch-component-changes
  "Watch the state for changes that affect to any main instance. If a change is detected will call
   components-changed, so changes are immediately propagated to the components and copies."
  []
  (ptk/reify ::watch-component-changes
    ptk/WatchEvent
    (watch [_ state stream]
      (let [stopper-s
            (->> stream
                 (rx/map ptk/type)
                 (rx/filter (fn [event-type]
                              (or (= ::dwpg/finalize-page event-type)
                                  (= ::dw/initialize-workspace event-type)
                                  (= ::dw/finalize-workspace event-type)
                                  (= ::watch-component-changes event-type)))))

            ;; the flag (or WASM) turns on the thumbnails of components
            thumbnails?
            (or (contains? cf/flags :component-thumbnails)
                (features/active-feature? state "render-wasm/v1"))

            ;; Barriers cover detection and the derived work of each commit.
            ;; Every local commit opens one, so a wait covers the watcher's
            ;; decision for any commit: sync, only touch, or drop.
            pending-sync-barriers* (atom #{})

            start-sync-barrier
            (fn [{:keys [commit old-data]}]
              (let [file-id (:file-id commit)
                    task    (when (uuid? file-id) (wrf/start! :sync-file [file-id]))
                    source  (::dch/context commit)
                    state   @st/state
                    current (:current-file-id state)
                    targets (when source
                              (cond-> {file-id source}
                                (and current (not= current file-id))
                                (assoc current (dch/get-commit-context state current))))]
                (when task
                  (swap! pending-sync-barriers* conj task))
                [(cond-> commit
                   source (assoc ::source-context source ::target-contexts targets))
                 task old-data]))

            finish-sync-barrier!
            (fn [task]
              (when task
                (wrf/finish! task)
                (swap! pending-sync-barriers* disj task)))

            local-commits-s
            (->> stream
                 (rx/filter dch/changes-recorded?)
                 (rx/map deref)
                 (rx/filter #(= :local (get-in % [:commit :source])))
                 ;; Keep waits pending while component changes are checked.
                 (rx/map start-sync-barrier)
                 (rx/share))

            ;; A translation commit that moves whole mains changes no
            ;; component; one that moves a shape inside a main does. Derived /
            ;; corrective commits (font-load selrect fix, position-data regen)
            ;; are not user component edits.
            dropped-commit?
            (fn [[{:keys [translation? skip-component-sync? changes]} _ old-data]]
              (or skip-component-sync?
                  (and translation?
                       (moves-whole-mains? old-data changes))))

            dropped-commits-s
            (->> local-commits-s
                 (rx/filter dropped-commit?)
                 (rx/tap (comp finish-sync-barrier! second))
                 (rx/ignore))

            commits-s
            (->> local-commits-s
                 (rx/filter (complement dropped-commit?))
                 (rx/share))

            get-component-changes
            (fn [old-data {:keys [file-id changes save-undo? undo-group tags] :as commit}]
              (let [changed-components
                    (when (and old-data
                               (= file-id (:current-file-id state) (:id old-data)))
                      (into #{}
                            (mapcat (partial ch/components-changed old-data))
                            changes))
                    provenance          (select-keys commit [::source-context ::target-contexts])
                    revision-undo-group (get commit :revision-undo-group undo-group)]
                (cond
                  (empty? changed-components)
                  nil

                  ;; The propagation already updated the copies, undoable or not
                  (contains? tags :token-propagation)
                  (map #(vector [::propagated-component-changed % (:id old-data) nil provenance]
                                revision-undo-group)
                       changed-components)

                  save-undo?
                  (do
                    (log/info :hint "detected component changes"
                              :ids (map str changed-components)
                              :undo-group undo-group)
                    [[[::components-changed changed-components (:id old-data) undo-group provenance]
                      revision-undo-group]])

                  :else
                  ;; Undos only bump :modified-at.
                  (map #(vector [::touch-components % file-id nil provenance] revision-undo-group)
                       changed-components))))

            get-component-events
            (fn [components]
              (->> components
                   (map (fn [[[type id file-id undo-group provenance] revision-undo-group]]
                          (case type
                            ::components-changed
                            (components-changed id file-id undo-group revision-undo-group provenance)
                            ::propagated-component-changed
                            (ptk/data-event ::propagated-component-changed
                                            [id file-id (::source-context provenance) revision-undo-group]))))
                   (rx/from)))

            ;; One touch for all the components that share the file, the
            ;; source state and the undo group
            get-touch-events
            (fn [components]
              (->> components
                   (group-by (fn [[[_ _ file-id _ provenance] revision-undo-group]]
                               [file-id (::source-context provenance) revision-undo-group]))
                   (map (fn [[[file-id context revision-undo-group] entries]]
                          (touch-components (into #{} (map (comp second first)) entries)
                                            file-id revision-undo-group context)))
                   (rx/from)))

            with-sync-barriers
            (fn [events tasks]
              (->> (rx/concat events
                              ;; Hold the barrier through derived layout dispatch.
                              (->> (rx/of nil) (rx/observe-on :async) (rx/ignore)))
                   (rx/finalize #(run! finish-sync-barrier! tasks))))

            touch-only?
            (fn [[{:keys [save-undo? tags]}]]
              (and (not save-undo?) (not (contains? tags :token-propagation))))

            touches-s
            (->> commits-s (rx/filter touch-only?) (rx/share))

            component-events-s
            (->> (rx/merge
                  ;; Sync immediately, before the next edit changes the base.
                  (->> commits-s
                       (rx/filter (complement touch-only?))
                       (rx/merge-map
                        (fn [[commit task old-data]]
                          (with-sync-barriers
                            (get-component-events (get-component-changes old-data commit))
                            [task]))))
                  ;; Undo/redo and other touch-only edits can share a timestamp
                  ;; bump. Keep their barriers and never merge different bases.
                  (->> touches-s
                       (rx/buffer-until (rx/debounce 0 touches-s))
                       (rx/merge-map
                        (fn [batch]
                          (let [groups (->> batch
                                            (mapcat (fn [[commit _ old-data]]
                                                      (get-component-changes old-data commit)))
                                            (reduce (fn [groups [key group]]
                                                      (assoc groups key (when (= group (get groups key group)) group)))
                                                    (d/ordered-map)))]
                            (with-sync-barriers (get-touch-events groups) (map second batch)))))))
                 (rx/share))

            notifier-s
            (->> component-events-s
                 (rx/debounce 5000)
                 (rx/tap #(log/trc :hint "buffer initialized")))

            ;; A rollback is a rebase, not a commit: no component change
            ;; is detected, so the thumbnails of the mains it reverted are
            ;; rendered and uploaded here, each rebase checked against the
            ;; file data right before it
            rolled-back-thumbnails-s
            (->> stream
                 (rx/filter (ptk/type? ::dch/rebase-commits))
                 (rx/map deref)
                 (rx/filter (complement :failed))
                 ;; Its own data pairing: `workspace-data-s` is shared and
                 ;; does not replay the current data to a late subscriber
                 (rx/with-latest-from
                   (->> (rx/from-atom refs/workspace-data {:emit-current-value? true})
                        (rx/concat (rx/of nil))
                        (rx/buffer 2 1)
                        (rx/map first)))
                 (rx/mapcat
                  (fn [[{:keys [file-id changes]} old-data]]
                    (let [ids (when (= file-id (:id old-data))
                                (into #{} (mapcat (partial ch/components-changed old-data)) changes))]
                      (if (seq ids)
                        (rx/of (update-component-thumbnails (map #(vector % file-id) ids)))
                        (rx/empty))))))]

        (->> (rx/merge
              dropped-commits-s
              component-events-s

              ;; Components changed by a token propagation are marked as
              ;; modified once, when the propagation finishes, or when the
              ;; page check or the drain is done with a page.
              (->> component-events-s
                   (rx/filter (ptk/type? ::propagated-component-changed))
                   (rx/map deref)
                   (rx/buffer-until
                    (->> stream
                         (rx/filter #(contains? #{::dwtp/propagation-finished
                                                  ::dwtc/tokens-ready
                                                  ::dwtd/page-applied}
                                                (ptk/type %)))
                         (rx/delay propagation-tail-ms)))
                   (rx/filter seq)
                   (rx/mapcat (fn [changed]
                                (let [state @st/state
                                      valid (filter (fn [[_ file-id context]]
                                                      (dch/restore-allows-commit? state file-id context))
                                                    changed)]
                                  (->> (group-by (fn [[_ file-id context]] [file-id context]) valid)
                                       (mapcat (fn [[[file-id context] entries]]
                                                 (let [ids    (into #{} (map first) entries)
                                                       groups (into #{} (map #(nth % 3)) entries)
                                                       group  (when (= 1 (count groups)) (first groups))]
                                                   (cond-> [(touch-components ids file-id group context)]
                                                     thumbnails?
                                                     (conj (persist-shared-component-thumbnails
                                                            (map #(vector % file-id) ids)))))))
                                       (rx/from))))))

              ;; the thumbnails of components, apart from their sync
              (if thumbnails?
                (rx/merge

                 ;; WASM only: render the thumbnail on every component
                 ;; change so single edits (fill, etc.) update without waiting
                 ;; for the 5 s idle upload.
                 ;; Non-WASM persists on every render, so it stays on the
                 ;; debounced path below to avoid per-edit backend posts.
                 (if (features/active-feature? state "render-wasm/v1")
                   (rx/merge
                    (->> component-events-s
                         (rx/filter (ptk/type? ::components-changed))
                         (rx/mapcat (comp rx/from deref))
                         (rx/map render-component-thumbnail-event))
                    ;; Shows the thumbnails the worker renders
                    (dwt.wasm/component-thumbnail-events))
                   (rx/empty))

                 ;; Persist to the server in batches, 5s after the user
                 ;; goes idle.
                 (->> component-events-s
                      (rx/filter (ptk/type? ::components-changed))
                      (rx/mapcat (comp rx/from deref))
                      (rx/buffer-until notifier-s)
                      (rx/map #(update-component-thumbnails (into #{} %))))

                 ;; Undo/redo emit touch-components instead.
                 (->> component-events-s
                      (rx/filter (ptk/type? ::touch-components))
                      (rx/mapcat (comp rx/from deref))
                      (rx/map render-component-thumbnail-event))

                 rolled-back-thumbnails-s)
                (rx/empty)))

             (rx/take-until stopper-s)
             (rx/finalize #(wrf/finish-tasks! @pending-sync-barriers*)))))))

(defn sync-tokens-status-with-lib
  []
  (ptk/reify ::sync-tokens-status-with-lib
    ptk/WatchEvent
    (watch [_ state _]
      (let [tokens-lib    (dsh/lookup-tokens-lib state)
            tokens-status (dsh/lookup-tokens-status state)]
        (when (and tokens-lib tokens-status)
          (let [data    (dsh/lookup-file-data state)
                changes (-> (pcb/empty-changes)
                            (pcb/with-library-data data)
                            (clo/generate-sync-tokens-status-with-lib tokens-status tokens-lib))]
            (rx/of (dch/commit-changes changes))))))))

(defn watch-token-changes
  "Watch the state for changes that affect the tokens library. If a change is detected,
   launches a sync-tokens-status event so the tokens-status is kept in sync with the library."
  []
  (ptk/reify ::watch-token-changes
    ptk/WatchEvent
    (watch [_ _ stream]
      (let [stopper-s
            (->> stream
                 (rx/map ptk/type)
                 (rx/filter (fn [event-type]
                              (or (= ::dwpg/finalize-page event-type)
                                  (= ::watch-token-changes event-type)))))

            changes-s
            (->> stream
                 (rx/filter dch/commit?)
                 (rx/map deref)
                 (rx/filter #(= :local (:source %)))
                 (rx/observe-on :async))]

        (->> changes-s
             (rx/filter (comp ch/tokens-lib-changed? :changes))
             (rx/debounce 5000)
             (rx/map (fn [_] (sync-tokens-status-with-lib)))
             (rx/take-until stopper-s))))))

(defn watch-library-changes
  "Starts the watchers that propagate edits of the file's library while a page
  is open: component changes to the copies, token changes to the tokens
  status. They stop when the page is finalized."
  []
  (ptk/reify ::watch-library-changes
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (watch-component-changes)
             (watch-token-changes)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Backend interactions
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn set-file-shared
  [id is-shared]
  {:pre [(uuid? id) (boolean? is-shared)]}
  (ptk/reify ::set-file-shared
    ev/Event
    (-data [_]
      {::ev/origin "workspace"
       :id id
       :shared is-shared})

    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:files id] assoc :is-shared is-shared))

    ptk/WatchEvent
    (watch [_ state _]
      (let [params        {:id id :is-shared is-shared}]
        (rx/concat
         (->> (rp/cmd! :set-file-shared params)
              (rx/ignore))
         (when is-shared
           (let [has-variants? (->> (dsh/lookup-file-data state)
                                    :components
                                    vals
                                    (some ctk/is-variant?))]
             (if has-variants?
               (rx/of (ev/event {::ev/name "set-file-variants-shared" ::ev/origin "workspace"}))
               (rx/empty)))))))))

;; --- Link and unlink Files

(defn library-inventory-warning
  []
  (ntf/warn (tr "workspace.libraries.inventory-load-failed")))

(defn handle-inventory-error
  [cause]
  (if (= :authentication (:type (ex-data cause)))
    (rx/throw cause)
    (rx/of ::inventory-load-failed)))

(defn get-library-dependencies
  [file-id]
  (rp/cmd! :get-file-libraries {:file-id file-id}))

(defn get-library-dependency-refresh
  "Share an inventory refresh only while it is in flight for this operation."
  [file-id]
  (let [in-flight (volatile! nil)]
    (fn [state]
      (or @in-flight
          (let [order  (get-in state [::inventory-order :sequence] 0)
                before (:files state)]
            (vreset! in-flight (->> (rx/defer #(get-library-dependencies file-id))
                                    (rx/map #(hash-map :entries % :order order :before before))
                                    (rx/finalize #(vreset! in-flight nil))
                                    (rx/share))))))))

(defn- get-library-file
  [file-id {:keys [id deleted-at]} features fresh]
  (if (some? deleted-at)
    (->> (rp/cmd! :get-linked-library {:file-id file-id :library-id id :features features})
         (rx/mapcat (partial fpmap/resolve-linked-library file-id)))
    (let [params (cond-> {:id id :features features}
                   fresh (with-meta {::rp/cache "no-store"}))]
      (->> (rp/cmd! :get-file params)
           (rx/mapcat fpmap/resolve-file)))))

(defn- get-library-thumbnails
  [{:keys [id deleted-at]}]
  (if (some? deleted-at)
    (rx/empty)
    (rp/cmd! :get-file-object-thumbnails {:file-id id :tag "component"})))

(defn- inventory-current?
  [state id order]
  (<= (get-in state [::inventory-order :entries id] 0) order))

(defn- drop-library
  [id scope order]
  (let [removed? (volatile! false)]
    (ptk/reify ::drop-broken-library
      ptk/UpdateEvent
      (update [_ state]
        (if (and (dps/library-link-current? state id scope)
                 (if order
                   (inventory-current? state id order)
                   (nil? (get-in state [:files id :data]))))
          (do (vreset! removed? true)
              (update state :files dissoc id))
          state))

      ptk/WatchEvent
      (watch [_ state _]
        (when @removed?
          (when-let [retry (dps/retry-after-file-read state id)]
            (rx/of retry)))))))

(defn- library-load-warning
  [{:keys [name]}]
  (ntf/warn (tr "workspace.libraries.load-failed" name)))

(defn- reconcile-inventory-metadata
  [known before entry]
  (merge known (dps/reconcile-inventory-metadata known before entry)))

(defn library-load-failed
  [file-id {:keys [id] :as library} cause scope {:keys [before order]}]
  (ptk/reify ::library-load-failed
    ptk/UpdateEvent
    (update [_ state]
      (if (and order (inventory-current? state id order)
               (dps/library-link-current? state id scope)
               (get-in state [:files id :data]))
        (update-in state [:files id] reconcile-inventory-metadata before library)
        state))

    ptk/WatchEvent
    (watch [_ state _]
      (when (dps/library-link-current? state id scope)
        (when-not (= :not-found (:type (ex-data cause)))
          (log/error :hint "unable to load library"
                     :file-id (str file-id)
                     :library-id (str id)
                     :cause cause))
        (rx/of (drop-library id scope nil)
               (library-load-warning library))))))

(defn- with-current-library
  "Resume a library operation with the current state of the store that emitted it."
  [current? f]
  (let [state-s (rx/subject)]
    (rx/merge
     (->> state-s
          (rx/take 1)
          (rx/filter current?)
          (rx/mapcat f))
     (rx/of (ptk/reify ::check-library-load
              ptk/WatchEvent
              (watch [_ state _]
                (rx/push! state-s state)
                (rx/empty)))))))

(defn load-library
  "Load one dependency, refreshing its inventory at most once after a direct read misses."
  [{file-id :library-consumer :as scope} {:keys [id deleted-at] :as library} features refresh-inventory]
  (let [current?         #(dps/library-link-current? % id scope)
        link-result      (:link-result scope)
        delivered        (when link-result (volatile! false))
        skip-thumbnails? (volatile! false)
        not-found?       #(= :not-found (:type (ex-data %)))]
    (letfn [(authentication-error? [cause]
              (= :authentication (:type (ex-data cause))))

            (propagate-authentication [cause]
              (with-current-library current? (fn [_] (rx/throw cause))))

            (handle-read-error [entry inventory cause]
              (if (authentication-error? cause)
                (propagate-authentication cause)
                (do (vreset! skip-thumbnails? true)
                    (rx/of (library-load-failed file-id entry cause scope inventory)))))

            (read-library [entry previous fresh]
              (->> (get-library-file file-id entry features fresh)
                   (rx/map
                    (fn [file]
                      (when (and link-result (not= id (:id file)))
                        (throw (js/Error. "Unexpected linked library")))
                      (let [inventory {:before (select-keys previous [:is-indirect :synced-at :deleted-at])
                                       :after {:is-indirect (:is-indirect entry)
                                               :synced-at (:synced-at entry)
                                               :deleted-at (:deleted-at file)}}]
                        (when delivered (vreset! delivered true))
                        (dps/linked-library-loaded
                         scope (-> file
                                   (assoc :library-of file-id)
                                   (vary-meta assoc ::dps/library-inventory inventory))))))
                   (rx/if-empty (dps/resume-unloaded-library-restore
                                 scope id {:before previous :after entry}))))

            (retry-read [{:keys [before entries order cause]}]
              (with-current-library
                current?
                (fn [_]
                  ;; A failed inventory cannot establish that the route is gone.
                  (if cause
                    (if (authentication-error? cause)
                      (rx/throw cause)
                      (rx/of (library-load-warning library)
                             (dps/resume-unloaded-library-restore scope id)))
                    (if-let [entry (d/seek #(= id (:id %)) entries)]
                      (do
                        (when (:deleted-at entry)
                          (vreset! skip-thumbnails? true))
                        (->> (read-library entry (get before id) true)
                             (rx/catch (partial handle-read-error entry {:before (get before id) :order order}))))
                      (do (vreset! skip-thumbnails? true)
                          (rx/of (drop-library id scope order)
                                 (dps/resume-unloaded-library-restore scope id))))))))

            (recover-library [state]
              (->> (refresh-inventory state)
                   (rx/catch #(rx/of {:cause %}))
                   (rx/mapcat retry-read)
                   (rx/if-empty (dps/resume-unloaded-library-restore scope id))))]
      (rx/merge
       (->> (read-library library library false)
            (rx/catch
             (fn [cause]
               (if (and (nil? deleted-at) (not-found? cause))
                 (with-current-library current? recover-library)
                 (handle-read-error library nil cause))))
            (rx/finalize #(when (and delivered (not @delivered))
                            (rx/push! link-result false))))
       (rx/defer
        (fn []
          (if @skip-thumbnails?
            (rx/empty)
            (->> (get-library-thumbnails library)
                 (rx/map (fn [thumbnails]
                           (fn [state]
                             (if (and (current? state)
                                      (not @skip-thumbnails?)
                                      (nil? (get-in state [:files id :deleted-at])))
                               (ptk/update (library-thumbnails-fetched thumbnails) state)
                               state))))
                 (rx/catch (fn [cause]
                             (if (authentication-error? cause)
                               (propagate-authentication cause)
                               (rx/empty))))))))))))

(defn- merge-library-inventory
  [known library]
  ;; An inventory revision does not advance (or replace) the loaded data's base.
  (merge known (cond-> library (:data known) (dissoc :revn :vern))))

(defn- library-opening-current?
  [state file-id load-id]
  (and (= file-id (:current-file-id state))
       (= load-id (:workspace-load-id state))))

(defn libraries-fetched
  [file-id load-id libraries confirmations & [order]]
  (ptk/reify ::libraries-fetched
    ptk/UpdateEvent
    (update [_ state]
      (if (library-opening-current? state file-id load-id)
        (let [fresh-ids (into #{} (map :id) libraries)
              current?  #(and (inventory-current? state % (or order 0))
                              (= (get confirmations %)
                                 (get-in state [:workspace-library-link-confirmations %])))]
          (update state :files
                  (fn [files]
                    (let [files (reduce-kv
                                 (fn [files id library]
                                   (if (and (= file-id (:library-of library))
                                            (not= id file-id)
                                            (not (contains? fresh-ids id))
                                            (current? id))
                                     (dissoc files id)
                                     files))
                                 files
                                 files)]
                      (reduce
                       (fn [files {:keys [id] :as library}]
                         (if (current? id)
                           (let [known      (get files id)
                                 same-load? (and (= file-id (:library-of known))
                                                 (= load-id (first (:library-link-id known))))
                                 library    (if same-load?
                                              (merge-library-inventory known library)
                                              library)]
                             (assoc files id (assoc library :library-of file-id)))
                           files))
                       files
                       libraries)))))
        state))))

(defn- opening-ended?
  [event]
  (or (ptk/type? ::dw/finalize-workspace event)
      (ptk/type? ::dw/initialize-workspace event)))

(defn- library-load-replaced?
  [load-id id order event]
  (when (ptk/type? ::load-library-file event)
    (when-let [[opening library-id next-order] @event]
      (and (= load-id opening) (= id library-id) (< order next-order)))))

(defn- load-library-file
  "Load one dependency and its thumbnails under the current workspace scope."
  [file-id {:keys [id] :as library} load-id confirmation-id order replace-link? refresh-inventory link-result]
  (let [link-id  [load-id (uuid/next)]
        admitted (volatile! nil)
        current? #(and (library-opening-current? % file-id load-id)
                       (inventory-current? % id order)
                       (= confirmation-id (get-in % [:workspace-library-link-confirmations id])))]
    (ptk/reify ::load-library-file
      IDeref
      (-deref [_] @admitted)

      ptk/UpdateEvent
      (update [_ state]
        (if (current? state)
          (do
            ;; Only a load that has been admitted can supersede another one.
            (vreset! admitted [load-id id order])
            (-> state
                (assoc-in [:workspace-library-load-orders id] order)
                (update-in [:files id]
                           (fn [known]
                             (let [same-load? (and (= file-id (:library-of known))
                                                   (= load-id (first (:library-link-id known))))
                                   known      (if same-load? known {:id id})]
                               (assoc (if same-load? known library)
                                      :id id
                                      :library-of file-id
                                      :library-link-id (if replace-link?
                                                         link-id
                                                         (or (:library-link-id known) link-id))))))))
          state))
      ptk/WatchEvent
      (watch [_ state stream]
        (if-not (and @admitted (current? state))
          (when link-result
            (rx/push! link-result false)
            (rx/empty))
          (let [scope {:library-consumer file-id :load-id load-id
                       :library-link-id (get-in state [:files id :library-link-id])
                       :library-link-confirmation-id confirmation-id
                       :library-load-order order :link-result link-result}
                entry (get-in state [:files id])
                stop  (rx/filter #(or (opening-ended? %)
                                      (library-load-replaced? load-id id order %)) stream)]
            (->> (load-library scope entry (:features state) refresh-inventory)
                 (rx/take-until stop))))))))

(declare refresh-library-inventory)

(defn- link-usage-events
  [file-id library-id library]
  (let [variants-count (-> library :library-summary :variants count)
        tokens-count   (or (-> library :library-summary :tokens-count) 0)]
    (when (or (pos? variants-count) (pos? tokens-count))
      (rx/of
       (ptk/reify ::link-usage
         ptk/WatchEvent
         (watch [_ _ _]
           (->> (rp/cmd! :get-library-usage {:file-id library-id})
                (rx/mapcat (fn [library-usage]
                             (let [used-in (:used-in library-usage)]
                               (rx/from
                                (cond-> []
                                  (pos? variants-count)
                                  (conj (ev/event {::ev/name "link-file-to-library-variants"
                                                   :file-id file-id
                                                   :library-id library-id
                                                   :variants-count variants-count
                                                   :library-used-in used-in}))

                                  (pos? tokens-count)
                                  (conj (ev/event {::ev/name "link-file-to-library-tokens"
                                                   :file-id file-id
                                                   :library-id library-id
                                                   :tokens-count tokens-count
                                                   :library-used-in used-in}))))))))))))))

(defn link-file-to-library
  ([file-id library-id]
   (link-file-to-library {:file-id file-id :library-id library-id :confirmation-id (uuid/next)}))
  ([{:keys [file-id library-id confirmation-id] :as operation}]
   (ptk/reify ::link-file-to-library
     ev/Event
     (-data [_]
       {::ev/name "link-file-to-library"
        :file-id file-id
        :library-id library-id})

     ptk/WatchEvent
     (watch [_ state stream]
       (let [load-id      (:workspace-load-id state)
             operation    (merge {:load-id load-id} operation)
             ;; Only the explicit target reports a result. Its load and possible
             ;; restore run in separate Potok watches, outside the POST stream.
             result       (rx/subject)
             confirmed    (volatile! nil)
             canceled?    (fn [event]
                            (or (opening-ended? event)
                                (and (ptk/type? ::detach-library event)
                                     (= library-id (:library-id (ev/-data event))))
                                (and @confirmed
                                     (or (library-load-replaced? load-id library-id @confirmed event)
                                         (and (ptk/type? ::confirm-library-link event)
                                              (= library-id (first @event))
                                              (not= confirmation-id (second @event)))))))
             finished     (fn [success]
                            (ptk/data-event ::link-file-to-library-finished (assoc operation :success success)))]
         (if-not (library-opening-current? state file-id (:load-id operation))
           (rx/of (finished false))
           (rx/merge
            (->> result (rx/take 1) (rx/map finished))
            (->> stream (rx/filter canceled?) (rx/take-until result) (rx/take 1)
                 (rx/tap #(rx/push! result false)) (rx/ignore))
            (->> (rx/concat
                  (->> (rp/cmd! :link-file-to-library {:file-id file-id :library-id library-id})
                       (rx/take 1)
                       (rx/throw-if-empty #(js/Error. "Missing link response"))
                       (rx/mapcat (fn [dependencies]
                                    (refresh-library-inventory
                                     file-id library-id load-id
                                     {:link-ids (into #{library-id} dependencies)
                                      :confirmation-id confirmation-id :link-result result :confirmed confirmed})))
                       (rx/catch (fn [cause]
                                   (rx/push! result false)
                                   (if (= (:code (ex-data cause)) :circular-library-reference)
                                     (rx/of (ntf/error (tr "errors.circular-library-reference")))
                                     (rx/throw cause)))))
                  (link-usage-events file-id library-id (get-in state [:shared-files library-id])))
                 (rx/take-until (rx/filter opening-ended? stream))))))))))

(defn cleanup-unlinked-libraries
  "Apply a link or unlink inventory only to dependencies it still describes."
  [file-id load-id link-ids confirmations libraries & [{:keys [order before ids explicit-id link-result]
                                                        :or {order 0}}]]
  (let [inventory (d/index-by :id libraries)
        accepted  (volatile! [])
        refresh   (get-library-dependency-refresh file-id)]
    (ptk/reify ::cleanup-unlinked-libraries
      ptk/UpdateEvent
      (update [_ state]
        (if (library-opening-current? state file-id load-id)
          (reduce
           (fn [state id]
             (let [known   (dsh/lookup-file state id)
                   linked? (= file-id (:library-of known))
                   entry   (get inventory id)]
               (if (and (not= id file-id)
                        (inventory-current? state id order)
                        ;; A removed direct link may still have an indirect route.
                        (or explicit-id linked? (nil? entry) (:is-indirect entry))
                        (= (get confirmations id)
                           (get-in state [:workspace-library-link-confirmations id]))
                        (or (not linked?)
                            (and (contains? link-ids id)
                                 (= (get link-ids id) (:library-link-id known)))))
                 (do
                   (vswap! accepted conj id)
                   (cond-> (assoc-in state [::inventory-order :entries id] order)
                     (and linked? entry)
                     (assoc-in [:files id] (reconcile-inventory-metadata known (get before id known) entry))

                     (and linked? (nil? entry))
                     (update :files dissoc id)))
                 state)))
           state
           (or ids (keys link-ids)))
          state))

      ptk/WatchEvent
      (watch [_ state _]
        (when (and link-result (not (and (some #{explicit-id} @accepted) (get inventory explicit-id))))
          (rx/push! link-result false))
        (rx/from
         (keep (fn [id]
                 (let [entry (get inventory id)
                       known (dsh/lookup-file state id)]
                   (when (and entry
                              (or (not= file-id (:library-of known))
                                  (and explicit-id
                                       (or (= explicit-id id)
                                           (not= load-id (first (:library-link-id known)))
                                           (empty? (:data known))))))
                     (load-library-file file-id entry load-id (get confirmations id) order
                                        (and (= explicit-id id) (:is-indirect (get before id)))
                                        refresh (when (= explicit-id id) link-result)))))
               @accepted))))))

(defn- refresh-library-inventory
  [file-id library-id load-id {:keys [link-ids confirmation-id previous-confirmation link-result confirmed]}]
  (let [confirmed (or confirmed (volatile! nil))]
    (rx/concat
     (rx/of (ptk/reify ::confirm-library-link
              IDeref
              (-deref [_] (when (and @confirmed confirmation-id) [library-id confirmation-id]))
              ptk/UpdateEvent
              (update [_ state]
                (if (and (library-opening-current? state file-id load-id)
                         (or confirmation-id
                             (= previous-confirmation
                                (get-in state [:workspace-library-link-confirmations library-id]))))
                  (let [order (inc (get-in state [::inventory-order :sequence] 0))]
                    (vreset! confirmed order)
                    ;; Possible routes block old inventories, not payloads or restores.
                    (cond-> (reduce #(assoc-in %1 [::inventory-order :entries %2] order)
                                    (assoc-in state [::inventory-order :sequence] order)
                                    (or link-ids [library-id]))
                      confirmation-id
                      (assoc-in [:workspace-library-link-confirmations library-id] confirmation-id)))
                  state))))
     (with-current-library
       (fn [state]
         (let [current (and @confirmed (library-opening-current? state file-id load-id))]
           (when (and link-result (not current))
             (rx/push! link-result false))
           current))
       (fn [state]
         (let [before        (:files state)
               confirmations (:workspace-library-link-confirmations state)
               order         @confirmed
               loaded-links  (into {}
                                   (keep (fn [[id file]]
                                           (when (= file-id (:library-of file))
                                             [id (:library-link-id file)])))
                                   before)
               ids           (or link-ids (into (set (keys loaded-links))
                                                (keys (get-in state [::inventory-order :entries]))))]
           ;; Only the GET after a confirmed link can fail locally here.
           (->> (cond->> (get-library-dependencies file-id)
                  link-result (rx/throw-if-empty #(js/Error. "Missing library inventory"))
                  link-result (rx/catch handle-inventory-error))
                (rx/mapcat
                 (fn [libraries]
                   (if (= ::inventory-load-failed libraries)
                     (do
                       (rx/push! link-result false)
                       (with-current-library
                         #(and (library-opening-current? % file-id load-id)
                               (= confirmation-id (get-in % [:workspace-library-link-confirmations library-id])))
                         (fn [_] (rx/of (library-inventory-warning)))))
                     (rx/of (cleanup-unlinked-libraries
                             file-id load-id loaded-links confirmations libraries
                             {:order order :before before :ids ids
                              :link-result link-result :explicit-id (when confirmation-id library-id)}))))))))))))

(defn unlink-file-from-library
  [file-id library-id]
  (ptk/reify ::detach-library
    ev/Event
    (-data [_]
      {::ev/name "detach-library"
       :file-id file-id
       :library-id library-id})

    ptk/UpdateEvent
    (update [_ state]
      (update state :files dissoc library-id))

    ptk/WatchEvent
    (watch [_ state _]
      (let [load-id      (:workspace-load-id state)
            confirmation (get-in state [:workspace-library-link-confirmations library-id])]
        (->> (rp/cmd! :unlink-file-from-library {:file-id file-id :library-id library-id})
             (rx/mapcat (fn [_]
                          (refresh-library-inventory file-id library-id load-id
                                                     {:previous-confirmation confirmation}))))))))
