;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.pages
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.transit :as t]
   [app.common.types.component :as ctc]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctn]
   [app.common.types.objects-map :as omap]
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.common :as dcm]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.workspace.drawing :as dwd]
   [app.main.data.workspace.fix-deleted-fonts :as fdf]
   [app.main.data.workspace.layout :as layout]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.thumbnails :as dwth]
   [app.main.errors]
   [app.main.features :as features]
   [app.main.router :as rt]
   [app.main.worker :as mw]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.shape :as wasm.shape]
   [app.util.http :as http]
   [app.util.i18n :as i18n :refer [tr]]
   [app.worker.trim :as trim]
   [beicon.v2.core :as rx]
   [cljs.spec.alpha :as s]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(def default-workspace-local {:zoom 1})

(defn- select-frame-tool
  [file-id page-id]
  (ptk/reify ::select-frame-tool
    ptk/WatchEvent
    (watch [_ state _]
      (let [page (dsh/lookup-page state file-id page-id)]
        (when (ctp/is-empty? page)
          (rx/of (dwd/select-for-drawing :frame)))))))

(def ^:private xf:collect-file-media
  "Resolve and collect all file media on page objects"
  (comp (map second)
        (keep (fn [{:keys [metadata fill-image]}]
                (cond
                  (some? metadata)   (cf/resolve-file-media metadata)
                  (some? fill-image) (cf/resolve-file-media fill-image))))))

(defn- get-page-cache
  [state file-id page-id]
  (dm/get-in state [:workspace-cache [file-id page-id]]))

(defn- initialize-page*
  "Second phase of page initialization, once we know the page is
  available in the state"
  [file-id page-id]
  (ptk/reify ::initialize-page*
    ptk/UpdateEvent
    (update [_ state]
      ;; Skip `ctst/start-page-index`: eager `::index-frames` kept realized
      ;; frames in ObjectsMap meta/cache (~+8 MiB Window JS after A→B→A).
      ;; `get-frames` can walk keys; commits still use lazy
      ;; `update-object-indices`. Finalize strips leftover index meta.
      (let [page  (dsh/lookup-page state file-id page-id)
            local (or (get-page-cache state file-id page-id) default-workspace-local)]

        (-> state
            (assoc :current-page-id page-id)
            (assoc :workspace-local (assoc local :selected (d/ordered-set)))
            (assoc :workspace-trimmed-page (dm/select-keys page [:id :name]))

            ;; FIXME: this should be done on `initialize-layout` (?)
            (update :workspace-layout layout/load-layout-flags)
            (update :workspace-global layout/load-layout-state))))

    ptk/WatchEvent
    (watch [_ state _]
      (let [page (dsh/lookup-page state file-id page-id)
            ;; WASM loads fills/images through its own path. Prefetching
            ;; every file-media as a data-URI on page open fills
            ;; `app.util.cache` (4h) and was ~+66 MiB Window JS after A→B→A.
            wasm? (features/active-feature? state "render-wasm/v1")
            ;; Trim before postMessage so the worker clone is the slim
            ;; index shape, not the full ObjectsMap / fat page.
            index-page (trim/trim-page page)]
        (rx/merge
         (rx/of (ptk/data-event ::initialized page-id))
         (if wasm?
           (rx/empty)
           (let [uris (into #{} xf:collect-file-media (:objects page))]
             (->> (rx/from uris)
                  (rx/map #(http/fetch-data-uri % false))
                  (rx/ignore))))
         (->> (mw/ask! {:cmd :index/initialize :page index-page})
              (rx/ignore)))))))

(defn initialize-page
  [file-id page-id]
  (assert (uuid? file-id) "expected valid uuid for `file-id`")
  (assert (uuid? page-id) "expected valid uuid for `page-id`")

  (ptk/reify ::initialize-page
    ptk/WatchEvent
    (watch [_ state _]
      (if (dsh/lookup-page state file-id page-id)
        (rx/concat
         (rx/of (initialize-page* file-id page-id)
                (fdf/fix-deleted-fonts-for-page file-id page-id))

         ;; Disable thumbnail generation in wasm renderer
         (if (features/active-feature? state "render-wasm/v1")
           (rx/empty)
           (rx/of (dwth/watch-state-changes file-id page-id)))

         (rx/of (dwl/watch-component-changes))
         (rx/of (dwl/watch-token-changes))

         (let [profile (:profile state)
               props   (get profile :props)]
           (when (not (:workspace-visited props))
             (rx/of (select-frame-tool file-id page-id)))))

        ;; NOTE: this redirect is necessary for cases where user
        ;; explicitly passes an non-existing page-id on the url
        ;; params, so on check it we can detect that there are no data
        ;; for the page and redirect user to an existing page
        (rx/of (dcm/go-to-workspace :file-id file-id ::rt/replace true))))))

(defn finalize-page
  [file-id page-id]
  (assert (uuid? file-id) "expected valid uuid for `file-id`")
  (assert (uuid? page-id) "expected valid uuid for `page-id`")

  (ptk/reify ::finalize-page
    ptk/UpdateEvent
    (update [_ state]
      (let [local (-> (:workspace-local state)
                      (dissoc :edition :edit-path :selected
                              :selected-pages :selected-pages-anchor))
            exit? (not= :workspace (rt/lookup-name state))
            state (-> state
                      ;; Drop realized ObjectsMap shapes (and WASM u32 uuid
                      ;; buffers on keys) so leaving a large page does not
                      ;; keep its CLJS decode cache in the Window heap.
                      (dsh/update-page file-id page-id
                                       (fn [page]
                                         ;; Clears decode cache and eager
                                         ;; `::index-frames` on the whole lineage.
                                         (update page :objects omap/release-page-objects)))
                      (update :workspace-cache assoc [file-id page-id] local)
                      (dissoc :current-page-id
                              :workspace-local
                              :workspace-trimmed-page
                              :workspace-focus-selected))]

        (cond-> state
          exit? (dissoc :workspace-drawing))))

    ptk/EffectEvent
    (effect [_ _ _]
      ;; Free the worker's copy of the page and its indexes. Also drop the
      ;; main-thread transit uuid identity cache: the worker already clears
      ;; its own on `:index/finalize`, and without this the Window keeps
      ;; UUID instances (and any leftover `__u32_buffer`) across switches.
      (t/clear-uuid-cache)
      ;; Drop ShapeProxies from the previous page upload before the next
      ;; viewport init (does not wait for the next initialize-viewport).
      (wasm.api/clear-upload-shapes)
      (mw/emit! {:cmd :index/finalize :page-id page-id}))))
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Workspace Page CRUD
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn update-page-root
  [file-id page-id]
  (ptk/reify ::update-page-root
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (update-in [:files file-id :data :pages-index page-id :objects uuid/zero] wasm.shape/create-shape)))))

(defn create-page
  [{:keys [page-id file-id]}]
  (let [id (or page-id (uuid/next))]
    (ptk/reify ::create-page
      ev/Event
      (-data [_]
        {:id id
         :file-id file-id})

      ptk/WatchEvent
      (watch [it state _]
        (let [pages   (-> (dsh/lookup-file-data state)
                          (get :pages-index))
              unames  (cfh/get-used-names pages)
              name    (cfh/generate-unique-name "Page" unames :immediate-suffix? true)
              changes (-> (pcb/empty-changes it)
                          (pcb/add-empty-page id name))]

          (rx/concat
           (rx/of (dch/commit-changes changes))
           (if (features/active-feature? state "render-wasm/v1")
             (rx/of (update-page-root file-id id))
             (rx/empty))))))))

(defn start-rename-page-item
  [id]
  (ptk/reify ::start-rename-page-item
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-local :page-item] id))))

(defn stop-rename-page-item
  []
  (ptk/reify ::stop-rename-page-item
    ptk/UpdateEvent
    (update [_ state]
      (let [local (-> (:workspace-local state)
                      (dissoc :page-item))]
        (assoc state :workspace-local local)))))

(defn create-page-and-focus
  "Create a page from the sitemap and move the focus to it: open the new
  page and start renaming it. Only the user who adds the page gets the
  focus; a page added by someone else arrives as a change and leaves
  their sitemap alone."
  [{:keys [file-id]}]
  (let [id (uuid/next)]
    (ptk/reify ::create-page-and-focus
      ptk/WatchEvent
      (watch [_ _ stream]
        ;; The rename waits for the new page to initialize, because
        ;; initializing a page replaces `:workspace-local`.
        (rx/merge
         (->> stream
              (rx/filter (ptk/type? ::initialized))
              (rx/filter #(= id (deref %)))
              (rx/take 1)
              (rx/map #(start-rename-page-item id)))
         (rx/of (create-page {:page-id id :file-id file-id})
                :interrupt
                (dcm/go-to-workspace :file-id file-id :page-id id)))))))

(defn duplicate-page
  [page-id]
  (ptk/reify ::duplicate-page
    ptk/WatchEvent
    (watch [it state _]
      (let [new-page-id        (uuid/next)
            fdata              (dsh/lookup-file-data state)
            pages              (get fdata :pages-index)
            page               (get pages page-id)

            unames             (cfh/get-used-names pages)
            suffix-fn          (fn [copy-count]
                                 (str/concat " "
                                             (tr "dashboard.copy-suffix")
                                             (when (> copy-count 1)
                                               (str " " copy-count))))
            base-name          (:name page)
            name               (cfh/generate-unique-name base-name unames :suffix-fn suffix-fn)
            objects            (update-vals (:objects page) #(dissoc % :use-for-thumbnail))

            main-not-variant-ids (set (keep #(when (and (ctc/main-instance? (val %)) (not (ctc/is-variant? (val %))))
                                               (key %)) objects))
            ids-to-remove      (set (apply concat (map #(cfh/get-children-ids objects %) main-not-variant-ids)))

            add-component-copy
            (fn [objs id shape]
              (let [component (ctkl/get-component fdata (:component-id shape))
                    parent-id (when (not= (:parent-id shape) uuid/zero) (:parent-id shape))
                    [new-shape new-shapes]
                    (ctn/make-component-instance page
                                                 component
                                                 fdata
                                                 (gpt/point (:x shape) (:y shape))
                                                 {:keep-ids? true
                                                  :force-frame-id (:frame-id shape)
                                                  :force-parent-id parent-id})
                    children (into {} (map (fn [shape] [(:id shape) shape]) new-shapes))
                    objs (assoc objs id new-shape)]
                (merge objs children)))

            ;; List of the shapes that are a variant component main
            variant-mains    (->> objects
                                  vals
                                  (filter ctc/is-variant?))

            ;; Map ids of several variants related old ids to new
            variants-ids-map (->> variant-mains
                                  (reduce (fn [ids-map shape]
                                            (assoc ids-map
                                                   (:id shape) (uuid/next)
                                                   (:component-id shape) (uuid/next)
                                                   (:variant-id shape) (uuid/next)))
                                          {}))

            update-variant-values
            (fn [shape]
              (let [new-shape (cond-> shape
                                (contains? shape :component-id)
                                (assoc :component-id (get variants-ids-map (:component-id shape)))
                                (contains? shape :variant-id)
                                (assoc :variant-id (get variants-ids-map (:variant-id shape))))]
                new-shape))

            add-comp
            (fn [changes main]
              (let [new-component-id (get variants-ids-map (:component-id main))
                    new-variant-id   (get variants-ids-map (:variant-id main))
                    main-instance-id (get variants-ids-map (:id main))
                    component        (ctkl/get-component fdata (:component-id main))]
                (pcb/add-component changes
                                   new-component-id
                                   (:path component)
                                   (:name component)
                                   []
                                   main-instance-id
                                   new-page-id
                                   (:annotation component)
                                   new-variant-id
                                   (:variant-properties component))))

            ;; Generate the new page objects from the old page objects
            objects
            (reduce
             (fn [objs [id shape]]
               (cond
                 ;; If it is a component main (and not a variant) we don't want to
                 ;; copy it. We want to instanciate (copy) it
                 (contains? main-not-variant-ids id)
                 (add-component-copy objs id shape)

                 ;; If it is in the remove list, ignore it
                 (contains? ids-to-remove id)
                 objs

                 ;; If it is a variant-container or a variant component,
                 ;; update its values to new ids
                 (contains? variants-ids-map id)
                 (assoc objs id (update-variant-values shape))

                 ;; In other case, simply copy it
                 :else
                 (assoc objs id shape)))
             {}
             objects)

            ;; Remap parents and childs with the new ids generated for variants
            objects
            (reduce-kv
             (fn [objs _ {:keys [id parent-id frame-id] :as shape}]
               (assoc objs
                      (get variants-ids-map id id)
                      (-> shape
                          (assoc :id (get variants-ids-map id id))
                          (assoc :parent-id (get variants-ids-map parent-id parent-id))
                          (assoc :frame-id (get variants-ids-map frame-id frame-id))
                          (cond->
                           (contains? shape :shapes)
                            (assoc :shapes (mapv #(get variants-ids-map % %) (:shapes shape)))))))
             {}
             objects)

            page    (-> page
                        (assoc :name name)
                        (assoc :id new-page-id)
                        (assoc :objects
                               objects))

            changes (-> (pcb/empty-changes it)
                        (pcb/add-page page)
                        (pcb/with-page page)
                        (pcb/with-objects objects)
                        ;; Create new components for each duplicated variant main
                        (as-> changes
                              (reduce add-comp changes variant-mains)))]
        (rx/of (dch/commit-changes changes))))))

(s/def ::rename-page
  (s/keys :req-un [::id ::name]))

(defn rename-page
  [id name]
  (dm/assert! (uuid? id))
  (dm/assert! (string? name))
  (ptk/reify ::rename-page
    ptk/WatchEvent
    (watch [it state _]
      (let [page (dsh/lookup-page state id)]
        ;; Keeping the same name commits nothing, so the next undo still
        ;; reverts the last visible change (for example, the page creation).
        (if (= name (:name page))
          (rx/empty)
          (let [objects          (:objects page)
                empty-page?      (and (= 1 (count objects))
                                      (= uuid/zero (first (keys objects))))
                changes          (-> (pcb/empty-changes it)
                                     (pcb/with-page page)
                                     (pcb/mod-page page {:name name}))
                pages            (-> (dsh/lookup-file-data state) :pages)
                index            (d/index-of pages id)
                prev-id          (when (and (some? index) (pos? index))
                                   (nth pages (dec index) nil))
                next-id          (when (some? index)
                                   (nth pages (inc index) nil))
                fallback-page-id (or prev-id next-id)
                separator?       (= "---" (str/trim name))]
            (rx/concat
             (rx/of (dch/commit-changes changes))
             ;; Go to other page only if page is empty (only has the root shape)
             ;; and the separator page is being renamed, otherwise user can rename
             ;; any page to separator and be forced to go to another page
             (when (and separator?
                        empty-page?
                        (= id (:current-page-id state))
                        (some? fallback-page-id))
               (rx/of (dcm/go-to-workspace :page-id fallback-page-id))))))))))

(defn- delete-page-components
  [changes page]
  (let [components-to-delete (->> page
                                  :objects
                                  vals
                                  (filter #(true? (:main-instance %)))
                                  (map :component-id))

        changes (reduce (fn [changes component-id]
                          (pcb/delete-component changes component-id (:id page)))
                        changes
                        components-to-delete)]
    changes))

(defn delete-page
  [id]
  (ptk/reify ::delete-page
    ptk/WatchEvent
    (watch [it state _]
      (let [file-id (:current-file-id state)
            fdata   (dsh/lookup-file-data state file-id)
            pindex  (:pages-index fdata)
            pages   (:pages fdata)

            index   (d/index-of pages id)
            page    (get pindex id)]

        (if (nil? page)
          (rx/empty)
          (let [page    (assoc page :index index)
                pages   (filter #(not= % id) pages)

                changes (-> (pcb/empty-changes it)
                            (pcb/with-library-data fdata)
                            (delete-page-components page)
                            (pcb/del-page page))]

            (rx/of (dch/commit-changes changes)
                   (when (= id (:current-page-id state))
                     (dcm/go-to-workspace {:page-id (first pages)})))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Page selection (sitemap multi-selection)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn clear-page-selection
  "Clear the sitemap multi-selection state."
  []
  (ptk/reify ::clear-page-selection
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-local dissoc :selected-pages :selected-pages-anchor))))

(defn select-page
  "Set the sitemap selection to a single page (plain click). It also
  sets the anchor used by range (shift+click) selection."
  [id]
  (ptk/reify ::select-page
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-local assoc
              :selected-pages (d/ordered-set id)
              :selected-pages-anchor id))))

(defn toggle-page-selection
  "Add or remove a page from the sitemap multi-selection (ctrl/cmd + click)."
  [id]
  (ptk/reify ::toggle-page-selection
    ptk/UpdateEvent
    (update [_ state]
      (let [current-id (:current-page-id state)
            selected   (or (not-empty (dm/get-in state [:workspace-local :selected-pages]))
                           (d/ordered-set current-id))
            selected   (if (contains? selected id)
                         (disj selected id)
                         (conj selected id))]
        (update state :workspace-local assoc
                :selected-pages selected
                :selected-pages-anchor id)))))

(defn select-pages-range
  "Select every page between the current anchor and `id`, both included
  (shift + click). The anchor is kept unchanged."
  [id]
  (ptk/reify ::select-pages-range
    ptk/UpdateEvent
    (update [_ state]
      (let [current-id (:current-page-id state)
            pages      (-> (dsh/lookup-file-data state) :pages vec)
            anchor     (or (dm/get-in state [:workspace-local :selected-pages-anchor])
                           current-id)
            a-idx      (d/index-of pages anchor)
            b-idx      (d/index-of pages id)]
        (if (and (some? a-idx) (some? b-idx))
          (let [start (min a-idx b-idx)
                end   (inc (max a-idx b-idx))
                range (subvec pages start end)]
            (update state :workspace-local assoc
                    :selected-pages (into (d/ordered-set) range)))
          state)))))

(defn delete-pages
  "Delete a collection of pages in a single change (single undo entry),
  always keeping at least one page in the file."
  [ids]
  (ptk/reify ::delete-pages
    ptk/WatchEvent
    (watch [it state _]
      (let [file-id (:current-file-id state)
            fdata   (dsh/lookup-file-data state file-id)
            pindex  (:pages-index fdata)
            pages   (:pages fdata)

            ids     (set ids)
            ;; A file must keep at least one page: if every page is
            ;; selected, keep the first one in page order.
            ids     (if (>= (count ids) (count pages))
                      (set (rest (filter ids pages)))
                      ids)

            ;; Pages to delete, in page order.
            del-ids   (filter ids pages)
            remaining (remove ids pages)

            changes (reduce
                     (fn [changes id]
                       (let [page (-> (get pindex id)
                                      (assoc :index (d/index-of pages id)))]
                         (-> changes
                             (delete-page-components page)
                             (pcb/del-page page))))
                     (-> (pcb/empty-changes it)
                         (pcb/with-library-data fdata))
                     (reverse del-ids))]

        (if (empty? del-ids)
          (rx/empty)
          (rx/of (dch/commit-changes changes)
                 (clear-page-selection)
                 (when (contains? ids (:current-page-id state))
                   (dcm/go-to-workspace {:page-id (first remaining)}))))))))
