;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.shapes
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.shapes-helpers :as cfsh]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.schema :as sm]
   [app.common.types.component :as ctc]
   [app.common.types.container :as ctn]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.shape.layout :as ctl]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.comments :as dc]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.collapse :as dwco]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.main-propagation :as dwmp]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.reflow.signals :as wrfs]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.undo :as dwu]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defn- add-undo-group
  [changes state]
  (let [undo            (:workspace-undo state)
        items           (:items undo)
        index           (or (:index undo) (dec (count items)))
        prev-item       (when-not (or (empty? items) (= index -1))
                          (get items index))
        undo-group      (:undo-group prev-item)
        add-undo-group? (and
                         (not (nil? undo-group))
                         (= (get-in changes [:redo-changes 0 :type]) :mod-obj)
                         (= (get-in prev-item [:redo-changes 0 :type]) :add-obj)
                         (contains? (:tags prev-item) :alt-duplication))] ;; This is a copy-and-move with mouse+alt

    (cond-> changes add-undo-group? (assoc :undo-group undo-group))))

(defn update-shapes-buffer-start
  "Starts accumulating `update-shapes` into one commit per page. With
  `undo-group`, those commits have it; `tags` are added to them."
  ([]
   (update-shapes-buffer-start nil))
  ([{:keys [undo-group tags]}]
   (ptk/reify ::update-shapes-buffer-start
     ptk/UpdateEvent
     (update [_ state]
       (cond-> (assoc state
                      ::update-shapes-buffer true
                      ::update-shapes-buffer-tags tags)
         (some? undo-group)
         (assoc ::update-shapes-buffer-undo-group undo-group))))))

(defn update-shapes-buffer-stop
  []
  (ptk/reify ::update-shapes-buffer-stop
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (assoc ::update-shapes-buffer false)
          (dissoc ::update-shapes-buffer-undo-group)))))

(defn- get-text-reflow
  [page-id ids]
  (when (seq ids)
    {:page-id page-id :ids ids :attempt-id (uuid/next)}))

(defn- commit-with-text-reflow
  [changes {:keys [attempt-id]} follow-up]
  (if (or attempt-id follow-up)
    (dwmp/commit-with-follow-up
     changes
     (or follow-up (constantly (rx/empty)))
     (if attempt-id
       #(rx/of (ptk/data-event :text/reflow-cancel {:attempt-id attempt-id}))
       rx/empty))
    (dch/commit-changes changes)))

(defn- get-buffered-text-reflow
  [state page-id ids]
  (when (= page-id (get state :current-page-id))
    ;; Analyze accumulated objects through the same path as immediate updates.
    (let [objects         (dsh/lookup-page-objects state page-id)
          changed-objects (-> (get-in state [::update-shapes-buffer-changes page-id])
                              (pcb/lookup-objects))
          {:keys [text-ids]}
          (wrfs/reflow-ids state page-id objects changed-objects ids nil)]
      (get-text-reflow page-id text-ids))))

(defn wait-buffer-commit
  "Completes, without emitting, once the open shape-update buffer commits
  or the workspace closes."
  [stream]
  (->> stream
       (rx/filter (ptk/type? ::update-shapes-buffer-commit))
       (rx/take 1)
       (rx/take-until (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                                      (ptk/type? ::dw/initialize-workspace %))
                                 stream))
       (rx/ignore)))

(defn gesture-context-current?
  "A gesture must finish on its original page, opening and base. Unlike
  derived edits, a gesture cannot join a restore drain."
  [state page-id context]
  (let [file-id (:current-file-id state)]
    (and (= page-id (:current-page-id state))
         (= context (dch/get-commit-context state file-id))
         (not (dch/restore-edit-blocked? state file-id)))))

(defn- shape-update-allowed?
  [state file-id page-id props]
  (and (dch/restore-allows-commit? state file-id (::dch/derived-from props))
       (if-let [context (::gesture-context props)]
         (and (= file-id (:current-file-id state))
              (gesture-context-current? state page-id context))
         true)))

(defn update-shapes-buffer-commit
  []
  (ptk/reify ::update-shapes-buffer-commit
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)
            changes (into {}
                          (filter (fn [[page-id changes]]
                                    (shape-update-allowed? state file-id page-id changes)))
                          (get state ::update-shapes-buffer-changes))
            text-reflows
            (into {}
                  (keep (fn [[page-id ids]]
                          (when (seq (get-in changes [page-id :redo-changes]))
                            (when-let [reflow (get-buffered-text-reflow state page-id ids)]
                              [page-id reflow]))))
                  (get state ::update-shapes-buffer-text-candidates))

            tags
            (get state ::update-shapes-buffer-tags)

            commits
            (map (fn [[page-id changes]]
                   (commit-with-text-reflow
                    (cond-> changes
                      (seq tags) (update :tags (fnil into #{}) tags))
                    (get text-reflows page-id) nil))
                 changes)]
        ;; Open bridges before commits start rendering.
        (rx/concat (rx/map #(ptk/data-event :text/reflow %) (rx/from (vals text-reflows)))
                   (rx/from commits))))))

;; Looks for the objects data in the state, if there is an "in progress"
;; update-shapes-buffer will return the objeccts inside the current changes
;; to be applied.
(defn lookup-changed-objects
  [state page-id]
  (let [changes-objects
        (-> (get-in state [::update-shapes-buffer-changes page-id])
            (pcb/lookup-objects))]
    (or changes-objects (dsh/lookup-page-objects state page-id))))

(defn- resolve-revision-props
  [props resolve-group objects redo from]
  (if (some? resolve-group)
    (assoc props :revision-undo-group (resolve-group objects (subvec redo from)))
    props))

(defn- accumulate-revision
  "Track the provenance of the redo actually added to a buffered commit."
  [before after objects props]
  (let [from (count (:redo-changes before))
        redo (:redo-changes after)]
    (if (> (count redo) from)
      (let [props (resolve-revision-props props (::resolve-revision-group props) objects redo from)
            group (get props :revision-undo-group (:undo-group props))
            group (when (or (not (contains? before :revision-undo-group))
                            (= group (:revision-undo-group before)))
                    group)]
        (cond-> (assoc after :revision-undo-group group
                       ::dch/derived-from (when (or (zero? from)
                                                    (= (::dch/derived-from before) (::dch/derived-from props)))
                                            (::dch/derived-from props)))
          (::gesture-context props)
          (assoc ::gesture-context (::gesture-context props))

          (and (:ignore-save-lock props) (or (zero? from) (:ignore-save-lock before)))
          (assoc :ignore-save-lock true)

          (not (:ignore-save-lock props))
          (dissoc :ignore-save-lock)

          (seq (:revision-tags props))
          (update :revision-tags (fnil into #{}) (:revision-tags props))))
      after)))

(defn flow-grid-cells
  "The update that gives a grid of the page its cells once a child enters or
  leaves its flow."
  [state file-id page-id]
  (cll/flow-grid-cells (dsh/lookup-file state file-id)
                       (dsh/lookup-page state file-id page-id)
                       (dsh/lookup-libraries state)))

;; Accumulates the update shapes changes into a single commit-changes
;; The accumulation is marked between the events `start` and `stop` in between
;; those events all the `update-shapes` will be agregated together with this event.
;; After a `stop` arrives the `commit` will send the changes at the same time.
(defn update-shapes-buffer
  ([ids update-fn]
   (update-shapes-buffer ids update-fn nil))
  ([ids update-fn
    {:keys [reg-objects? save-undo? stack-undo? attrs ignore-tree page-id
            ignore-touched undo-group with-objects? changed-sub-attr changed-item-index
            translation? skip-grid-reassignment? skip-component-sync? moved-bool-ids derived? resize-ids
            skip-validation?]
     :or {reg-objects? false
          save-undo? true
          stack-undo? false
          ignore-touched false
          with-objects? false}
     :as props}]
   (let [cur-event (js/Symbol)]
     (ptk/reify ::update-shapes-buffer
       ptk/UpdateEvent
       (update [it state]
         (cond
           (not (shape-update-allowed? state (:current-file-id state) page-id props))
           state

           (nil? (::update-shapes-buffer-event state))
           (assoc state ::update-shapes-buffer-event cur-event)

           :else
           (let [page-id (or page-id (get state :current-page-id))
                 ;; An admitted worker can reach a buffer containing an
                 ;; uncommitted edit. Do not incorporate that draft.
                 previous (get-in state [::update-shapes-buffer-changes page-id])
                 state    (cond-> state
                            (and previous
                                 (not (shape-update-allowed? state (:current-file-id state) page-id previous)))
                            (-> (update ::update-shapes-buffer-changes dissoc page-id)
                                (update ::update-shapes-buffer-text-candidates dissoc page-id)))
                 objects (lookup-changed-objects state page-id)
                 undo-group (or undo-group (::update-shapes-buffer-undo-group state))
                 text-ids
                 (into #{}
                       (filter #(cfh/text-shape? objects %))
                       ids)
                 state
                 (update-in
                  state
                  [::update-shapes-buffer-changes page-id]
                  (fn [changes]
                    (let [updated
                          (-> (or changes
                                  (-> (pcb/empty-changes it page-id)
                                      (pcb/with-objects objects)
                                      (pcb/set-save-undo? save-undo?)
                                      (pcb/set-stack-undo? stack-undo?)
                                      (cond-> undo-group
                                        (pcb/set-undo-group undo-group))))
                              (cls/generate-update-shapes
                               ids
                               update-fn
                               nil
                               {:attrs attrs
                                :changed-sub-attr changed-sub-attr
                                :changed-item-index changed-item-index
                                :ignore-tree ignore-tree
                                :ignore-touched ignore-touched
                                :with-objects? with-objects?
                                :skip-grid-reassignment? skip-grid-reassignment?
                                :flow-cells (flow-grid-cells state (:current-file-id state) page-id)
                                :derived? derived?
                                :skip-validation? skip-validation?})
                              (cond-> reg-objects? (pcb/resize-parents (or resize-ids ids) moved-bool-ids))
                              (pcb/set-translation? translation?)
                              (pcb/set-skip-component-sync? skip-component-sync?))]
                      (accumulate-revision changes updated objects props))))]
             ;; Check buffered text candidates when the buffer is committed.
             (if (or (empty? text-ids)
                     (not (wrfs/text-reflow-candidate? state props)))
               state
               (update-in state
                          [::update-shapes-buffer-text-candidates page-id]
                          (fnil into #{})
                          text-ids)))))

       ptk/WatchEvent
       (watch [_ state stream]
         (if (= (::update-shapes-buffer-event state) cur-event)
           (let [stopper (->> stream (rx/filter (ptk/type? ::update-shapes-buffer-stop)))]
             (rx/concat
              (rx/merge
               (->> stream
                    (rx/filter (ptk/type? ::update-shapes-buffer))
                    (rx/take-until stopper)
                    (rx/last)
                    (rx/map update-shapes-buffer-commit))
               (rx/of (update-shapes-buffer ids update-fn props)))

              (rx/of #(dissoc %
                              ::update-shapes-buffer-changes
                              ::update-shapes-buffer-text-candidates
                              ::update-shapes-buffer-event
                              ::update-shapes-buffer-tags))))
           (rx/empty)))))))

(defn- any-group-like?
  "Whether any of `ids` or their ancestors is group-like."
  [objects ids]
  (let [cache (js/Map.)
        group-like?
        (fn group-like? [id]
          (let [cached (.get cache id)]
            (if (some? cached)
              cached
              (let [shape     (get objects id)
                    parent-id (:parent-id shape)
                    result    (boolean
                               (or (cfh/group-like-shape? shape)
                                   (and (some? parent-id)
                                        (not= parent-id id)
                                        (group-like? parent-id))))]
                (.set cache id result)
                result))))]
    (boolean (some group-like? ids))))

(defn update-shapes
  ([ids update-fn]
   (update-shapes ids update-fn nil))
  ([ids update-fn
    {:as props
     :keys [reg-objects? save-undo? stack-undo? attrs ignore-tree file-id page-id
            ignore-touched undo-group with-objects? changed-sub-attr changed-item-index translation?
            skip-grid-reassignment? skip-component-sync? moved-bool-ids derived? resize-ids skip-validation?
            extra-context ignore-save-lock settle-component-placement?]
     :or {reg-objects? false
          save-undo? true
          stack-undo? false
          ignore-touched false
          with-objects? false}}]

   (assert (every? uuid? ids) "expect a coll of uuid for `ids`")
   (assert (fn? update-fn) "the `update-fn` should be a valid function")

   (ptk/reify ::update-shapes
     ptk/WatchEvent
     (watch [it state _]

       (let [current-file-id (:current-file-id state)
             file-id         (or file-id current-file-id)
             local-file?     (= file-id current-file-id)]
         (cond
           (not (shape-update-allowed? state file-id page-id props))
           (rx/empty)

           (and local-file? (::update-shapes-buffer state))
           (rx/of (update-shapes-buffer ids update-fn props))

           :else
           (let [page-id   (or page-id (get state :current-page-id))
                 objects   (dsh/lookup-page-objects state file-id page-id)
                 ids       (into [] (filter some?) ids)

                 ;; Parent resizing only reads the builder objects for groups
                 skip-local?
                 (and translation? (not (any-group-like? objects ids)))

                 changes
                 (-> (pcb/empty-changes it page-id)
                     (pcb/set-save-undo? save-undo?)
                     (pcb/set-stack-undo? stack-undo?)
                     (pcb/skip-local skip-local?)
                     (cls/generate-update-shapes ids
                                                 update-fn
                                                 objects
                                                 {:attrs attrs
                                                  :changed-sub-attr changed-sub-attr
                                                  :changed-item-index changed-item-index
                                                  :ignore-tree ignore-tree
                                                  :ignore-touched ignore-touched
                                                  :with-objects? with-objects?
                                                  :translation? translation?
                                                  :skip-grid-reassignment? skip-grid-reassignment?
                                                  :flow-cells (flow-grid-cells state file-id page-id)
                                                  :skip-validation? skip-validation?
                                                  :derived? derived?
                                                  :extra-context extra-context})
                     ;; A copy keeps the placement its old constraint gave it.
                     (cond-> (not ignore-touched)
                       (cll/generate-author-constraint-places
                        (ctn/make-container (dsh/lookup-page state file-id page-id) :page)
                        (dsh/lookup-libraries state)
                        objects ids))
                     (cond-> undo-group
                       (pcb/set-undo-group undo-group))
                     (pcb/set-translation? translation?)
                     (pcb/set-skip-component-sync? skip-component-sync?))

                 {:keys [layout-ids text-ids]}
                 (when local-file?
                   (wrfs/reflow-ids-of-changes state page-id objects changes ids props))

                 changes
                 (-> (cond-> changes
                       (not (or (::dch/undo-origin props) (::dch/mixed-undo-origins props))) (add-undo-group state))
                     (merge (select-keys props [:revision-tags :revision-undo-group ::dch/derived-from
                                                ::dch/undo-origin ::dch/mixed-undo-origins]))
                     (assoc :file-id file-id :ignore-wasm? (not local-file?)))

                 text-reflow
                 (when (seq (:redo-changes changes))
                   (get-text-reflow page-id text-ids))

                 follow-up
                 (when layout-ids
                   (fn [commit]
                     (rx/of (dwmp/layout-update commit {:page-id page-id :ids layout-ids}))))]

             (rx/concat
              ;; Announces the texts still to be re-measured, so a reflow wait
              ;; covers the render that measures them. Goes before the commit,
              ;; which is what triggers that render.
              (if text-reflow
                (rx/of (ptk/data-event :text/reflow text-reflow))
                (rx/empty))

              (if (seq (:redo-changes changes))
                (let [changes (cond-> changes
                                reg-objects? (pcb/resize-parents (or resize-ids ids) moved-bool-ids)
                                ignore-save-lock (assoc :ignore-save-lock true)
                                (and settle-component-placement? (not skip-component-sync?))
                                (cll/generate-sync-transformed-placement
                                 (dsh/lookup-file state file-id)
                                 (dsh/lookup-libraries state)
                                 (dsh/lookup-page state file-id page-id) objects ids))
                      changes (resolve-revision-props
                               changes (::resolve-revision-group props)
                               objects (:redo-changes changes) 0)]
                  (rx/of (commit-with-text-reflow changes text-reflow follow-up)))
                (rx/empty))))))))))

(defn add-shape
  ([shape]
   (add-shape shape {}))
  ([shape {:keys [no-select? no-update-layout? skip-edition?]}]

   (cts/check-shape shape)

   (ptk/reify ::add-shape
     ptk/UpdateEvent
     (update [_ state]
       (cond-> state
         (and (cfh/text-shape? shape) (nil? (:content shape)))
         (update :workspace-new-text-shapes (fnil conj #{}) (:id shape))))

     ptk/WatchEvent
     (watch [it state _]
       (let [page-id  (:current-page-id state)
             objects  (dsh/lookup-page-objects state page-id)

             [shape changes]
             (-> (pcb/empty-changes it page-id)
                 (pcb/with-objects objects)
                 (cfsh/prepare-add-shape shape objects))

             changes
             (cond-> changes
               (cfh/text-shape? shape)
               (pcb/set-undo-group (:id shape)))

             undo-id
             (js/Symbol)

             parent-type
             (cfh/get-shape-type objects (:parent-id shape))

             ;; Skip edition when using embedded editor (v3) and shape already has content (e.g. paste)
             start-edition? (and (cfh/text-shape? shape)
                                 (not (and skip-edition? (some? (:content shape)))))]

         (rx/concat
          (rx/of (dwu/start-undo-transaction undo-id)
                 ;; A new text has no geometry until the pipeline measures it,
                 ;; so it raises the same signal an edit does.
                 (when (wrfs/new-text-reflow? state shape)
                   (ptk/data-event :text/reflow {:ids [(:id shape)] :page-id page-id}))
                 (dch/commit-changes changes)
                 (when-not no-update-layout?
                   (ptk/data-event :layout/update {:ids [(:parent-id shape)]}))
                 (when-not no-select?
                   (dws/select-shapes (d/ordered-set (:id shape))))
                 (dwu/commit-undo-transaction undo-id))
          (when start-edition?
            (->> (rx/of (dwe/start-edition-mode (:id shape)))
                 (rx/observe-on :async)))

          (rx/of (ev/event {::ev/name "create-shape"
                            ::ev/origin "workspace:add-shape"
                            :type (get shape :type)
                            :parent-type parent-type}))

          (when (cfh/has-layout? objects (:parent-id shape))
            (rx/of (ev/event {::ev/name "layout-add-element"
                              ::ev/origin "workspace:add-shape"
                              :type (get shape :type)
                              :parent-type parent-type})))))))))

(defn move-shapes-into-frame
  [frame-id shapes]
  (ptk/reify ::move-shapes-into-frame
    ptk/WatchEvent
    (watch [it state _]
      (let [page-id (:current-page-id state)
            objects (dsh/lookup-page-objects state page-id)
            shapes  (->> shapes
                         (remove #(dm/get-in objects [% :blocked]))
                         (cfh/order-by-indexed-shapes objects))

            data    (dsh/lookup-file-data state)
            changes (-> (pcb/empty-changes it page-id)
                        (pcb/with-objects objects)
                        (pcb/with-library-data data)
                        (cls/generate-move-shapes-into-frame frame-id shapes objects true))]

        (if (some? changes)
          (rx/of (dch/commit-changes changes))
          (rx/empty))))))

(defn fix-hug-parents-sizing
  "Turns each flex parent in `parent-ids` to fix on the axes where its
  remaining children would collapse because of the hug, so it stops hugging
  at its current size. `page-id` nil means the open page."
  [parent-ids page-id]
  (ptk/reify ::fix-hug-parents-sizing
    ptk/WatchEvent
    (watch [_ state _]
      (let [page-id (or page-id (:current-page-id state))
            objects (dsh/lookup-page-objects state page-id)
            fix     (fn [{:keys [id shapes] :as parent}]
                      (if (seq (remove (partial ctl/position-absolute? objects) shapes))
                        (cond-> parent
                          (ctl/change-h-sizing? id objects shapes)
                          (assoc :layout-item-h-sizing :fix)

                          (ctl/change-v-sizing? id objects shapes)
                          (assoc :layout-item-v-sizing :fix))
                        parent))]
        (rx/of (update-shapes (filter objects parent-ids) fix {:page-id page-id}))))))

(declare update-shape-flags)

(defn delete-shapes
  ([ids] (delete-shapes nil ids {}))
  ([page-id ids] (delete-shapes page-id ids {}))
  ([page-id ids options]
   (assert (sm/check-set-of-uuid ids))

   (ptk/reify ::delete-shapes
     ptk/WatchEvent
     (watch [it state _]
       (let [file-id       (:current-file-id state)
             page-id       (or page-id (:current-page-id state))

             fdata         (dsh/lookup-file-data state file-id)
             page          (dsh/get-page fdata page-id)
             objects       (:objects page)
             deleted-ids   (into #{} (mapcat #(cfh/get-children-ids-with-self objects %)) ids)

             undo-id    (or (:undo-id options) (js/Symbol))
             undo-group (or (:undo-group options)
                            (get-in state [:workspace-undo :transaction :undo-group])
                            (uuid/next))
             [all-parents changes]
             (-> (pcb/empty-changes it (:id page))
                 (pcb/set-undo-group undo-group)
                 (cls/generate-delete-shapes fdata page objects ids
                                             {:ignore-touched (:allow-altering-copies options)
                                              :undo-id undo-id}))]

         (wrf/cancel-shapes! deleted-ids)
         (rx/of (dwu/start-undo-transaction undo-id)
                (dc/detach-comment-thread ids)
                (dwmp/commit-with-follow-up
                 changes
                 (fn [commit]
                   (rx/of (fix-hug-parents-sizing all-parents page-id)
                          (dwmp/layout-update commit {:page-id page-id :ids all-parents}))))
                (dwu/commit-undo-transaction undo-id)))))))

(defn create-and-add-shape
  ([type frame-x frame-y attrs]
   (create-and-add-shape type frame-x frame-y attrs nil))
  ([type frame-x frame-y {:keys [width height] :as attrs} {:keys [skip-edition?]}]
   (ptk/reify ::create-and-add-shape
     ptk/WatchEvent
     (watch [_ state _]
       (let [vbc       (dsh/get-viewport-center state)
             x         (:x attrs (- (:x vbc) (/ width 2)))
             y         (:y attrs (- (:y vbc) (/ height 2)))
             page-id   (:current-page-id state)
             objects   (dsh/lookup-page-objects state page-id)
             frame-id  (-> (dsh/lookup-page-objects state page-id)
                           (ctst/top-nested-frame {:x frame-x :y frame-y}))

             selected  (dsh/lookup-selected state)
             base      (cfh/get-base-shape objects selected)

             parent-id (if (or (nil? base)
                               (and (= 1 (count selected))
                                    (cfh/frame-shape? (get objects (first selected))))
                               (empty? selected))
                         frame-id
                         (:parent-id base))

             ;; If the parent-id or the frame-id are component-copies, we need to get the first not copy parent
             parent-id (:id (ctn/get-first-valid-parent objects parent-id))   ;; We don't want to change the structure of component copies
             frame-id  (:id (ctn/get-first-valid-parent objects frame-id))

             shape     (cts/setup-shape
                        (-> attrs
                            (assoc :type type)
                            (assoc :x x)
                            (assoc :y y)
                            (assoc :frame-id frame-id)
                            (assoc :parent-id parent-id)))]

         (rx/of (add-shape shape {:skip-edition? skip-edition?})))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Artboard
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn create-artboard-from-shapes
  ([shapes id parent-id index name delta]
   (create-artboard-from-shapes shapes id parent-id index name delta true))
  ([shapes id parent-id index name delta layout-update?]
   (ptk/reify ::create-artboard-from-shapes
     ptk/WatchEvent
     (watch [it state _]
       (let [page-id      (:current-page-id state)
             objects      (dsh/lookup-page-objects state page-id)

             changes      (-> (pcb/empty-changes it page-id)
                              (pcb/with-objects objects))

             [frame-shape changes]
             (cfsh/prepare-create-artboard-from-selection changes
                                                          id
                                                          parent-id
                                                          objects
                                                          shapes
                                                          index
                                                          name
                                                          false
                                                          nil
                                                          delta)

             undo-id (js/Symbol)

             {:keys [changes layout-ids follow-up]}
             (when changes
               (dwmp/propagate-main-changes state changes page-id))]

         (when changes
           (rx/of
            (dwu/start-undo-transaction undo-id)
            (dwmp/commit-with-follow-up
             changes
             (fn [commit]
               (rx/concat
                (follow-up commit)
                (rx/of
                 (dws/select-shapes (d/ordered-set (:id frame-shape)))
                 (when layout-update?
                   (dwmp/layout-update commit {:page-id page-id
                                               :ids (into [(:id frame-shape)] layout-ids)}))
                 (ev/event {::ev/name "create-board"
                            :converted-from (cfh/get-selected-type objects shapes)
                            :parent-type (cfh/get-shape-type objects (:parent-id frame-shape))})))))
            (dwu/commit-undo-transaction undo-id))))))))

(defn create-artboard-from-selection
  ([]
   (create-artboard-from-selection nil))
  ([id]
   (create-artboard-from-selection id nil))
  ([id parent-id]
   (create-artboard-from-selection id parent-id nil))
  ([id parent-id index]
   (create-artboard-from-selection id parent-id index nil))
  ([id parent-id index name]
   (create-artboard-from-selection id parent-id index name nil))
  ([id parent-id index name delta]
   (ptk/reify ::create-artboard-from-selection
     ptk/WatchEvent
     (watch [_ state _]
       (let [page-id  (:current-page-id state)
             objects  (dsh/lookup-page-objects state page-id)
             selected (vec (ctn/ids-for-structure-op
                            objects
                            (dsh/get-selected-ids state)))]

         (when (seq selected)
           (rx/of (create-artboard-from-shapes selected id parent-id index name delta))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Shape Flags
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn update-shape-flags
  [ids flags]
  (assert (every? uuid? ids)
          "expected valid coll of uuids")

  (let [{:keys [blocked hidden undo-group]}
        (cts/check-shape-generic-attrs flags)]

    (ptk/reify ::update-shape-flags
      ptk/WatchEvent
      (watch [_ state _]
        (let [update-fn
              (fn [obj]
                (cond-> obj
                  (boolean? blocked) (assoc :blocked blocked)
                  (boolean? hidden) (assoc :hidden hidden)))
              objects (dsh/lookup-page-objects state)
              ;; We have change only the hidden behaviour, to hide only the
              ;; selected shape, block behaviour remains the same.
              ids     (if (boolean? blocked)
                        (into ids (->> ids (mapcat #(cfh/get-children-ids objects %))))
                        ids)]
          (if (boolean? hidden)
            (let [undo-id    (js/Symbol)
                  parent-ids (into #{} (keep #(cfh/get-parent-id objects %)) ids)]
              (rx/of (dwu/start-undo-transaction undo-id)
                     (update-shapes ids update-fn {:attrs #{:blocked :hidden} :undo-group undo-group})
                     (fix-hug-parents-sizing parent-ids nil)
                     (dwu/commit-undo-transaction undo-id)))
            (rx/of (update-shapes ids update-fn {:attrs #{:blocked :hidden} :undo-group undo-group}))))))))

(defn toggle-visibility-selected
  []
  (ptk/reify ::toggle-visibility-selected
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected   (dsh/lookup-selected state)
            objects    (dsh/lookup-page-objects state)
            parent-ids (into #{} (keep #(cfh/get-parent-id objects %)) selected)
            undo-id    (js/Symbol)]
        (rx/of (dwu/start-undo-transaction undo-id)
               (update-shapes selected #(update % :hidden not))
               (fix-hug-parents-sizing parent-ids nil)
               (dwu/commit-undo-transaction undo-id))))))

(defn toggle-lock-selected
  []
  (ptk/reify ::toggle-lock-selected
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected (dsh/lookup-selected state)]
        (rx/of (update-shapes selected #(update % :blocked not)))))))


;; FIXME: this need to be refactored


(defn toggle-file-thumbnail-selected
  []
  (ptk/reify ::toggle-file-thumbnail-selected
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected   (dsh/lookup-selected state)
            fdata      (dsh/lookup-file-data state)
            pages      (-> fdata :pages-index vals)
            undo-id  (js/Symbol)]

        (rx/concat
         (rx/of (dwu/start-undo-transaction undo-id))
         ;; First: clear the `:use-for-thumbnail` flag from all not
         ;; selected frames.
         (rx/from
          (->> pages
               (mapcat
                (fn [{:keys [objects id] :as page}]
                  (->> (ctst/get-frames objects)
                       (sequence
                        (comp (filter :use-for-thumbnail)
                              (map :id)
                              (remove selected)
                              (map (partial vector id)))))))
               (d/group-by first second)
               (map (fn [[page-id frame-ids]]
                      (update-shapes frame-ids #(dissoc % :use-for-thumbnail) {:page-id page-id})))))

         ;; And finally: toggle the flag value on all the selected shapes
         (rx/of (update-shapes selected #(update % :use-for-thumbnail not))
                (dwu/commit-undo-transaction undo-id)))))))


;; --- Change Shape Order (D&D Ordering)


(defn relocate-shapes
  [ids parent-id to-index & [ignore-parents?]]
  (dm/assert! (every? uuid? ids))
  (dm/assert! (set? ids))
  (dm/assert! (uuid? parent-id))
  (dm/assert! (number? to-index))

  (ptk/reify ::relocate-shapes
    ptk/WatchEvent
    (watch [it state _]
      (let [page-id  (:current-page-id state)
            objects  (dsh/lookup-page-objects state page-id)
            data     (dsh/lookup-file-data state)

            ;; Ignore any shape whose parent is also intended to be moved
            ids      (cfh/clean-loops objects ids)

            ;; If we try to move a parent into a child we remove it
            ids      (filter #(not (cfh/is-parent? objects parent-id %)) ids)

            all-parents (into #{parent-id} (map #(cfh/get-parent-id objects %)) ids)

            changes (-> (pcb/empty-changes it)
                        (pcb/with-page-id page-id)
                        (pcb/with-objects objects)
                        (pcb/with-library-data data)
                        (cls/generate-relocate
                         parent-id
                         to-index
                         ids
                         :ignore-parents? ignore-parents?))

            add-component-to-variant? (ctn/head-into-variant? objects parent-id (map objects ids))

            add-new-variant? (and
                              ;; The parent is a variant container
                              (-> parent-id objects ctc/is-variant-container?)
                              ;; Any of the shapes is a main instance
                              (some (comp ctc/main-instance? objects) ids))

            undo-id (js/Symbol)

            {:keys [changes layout-ids follow-up]}
            (dwmp/propagate-main-changes state changes page-id)]

        (rx/of
         (dwu/start-undo-transaction undo-id)
         (dwmp/commit-with-follow-up
          changes
          (fn [commit]
            (rx/concat
             (follow-up commit)
             (rx/of (dwco/expand-collapse parent-id)
                    (dwmp/layout-update commit {:page-id page-id :ids (concat all-parents ids layout-ids)})
                    (when add-component-to-variant?
                      (ev/event {::ev/name "add-component-to-variant"}))
                    (when add-new-variant?
                      (ev/event {::ev/name "add-new-variant" ::ev/origin "workspace:move-shapes-in-layers-tab"}))))))
         (dwu/commit-undo-transaction undo-id))))))
