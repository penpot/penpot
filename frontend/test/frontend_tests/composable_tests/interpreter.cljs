;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.composable-tests.interpreter
  "Runs composable component cases through the frontend (see
   `mem:frontend/composable-component-tests`). It installs the situation's
   files in the global store (the component watcher reads it through
   `app.main.refs`), starts the workspace watchers, maps each user operation
   to the workspace events a user action dispatches (`op->events`) and waits
   for the work they cause (`await-step`). The app's own watcher syncs the
   copies; only the library update of case H is an explicit `sync-file`, as
   in the app. `check` is the test entry point."
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.tokens :as cfo]
   [app.common.geom.rect :as grc]
   [app.common.logic.shapes :as cls]
   [app.common.logic.variants :as clv]
   [app.common.test-helpers.composable.comp.files :as cf]
   [app.common.test-helpers.composable.comp.nodes :as n]
   [app.common.test-helpers.composable.comp.undo-check :as uc]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.golden-master :as thgm]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.bool :as dwb]
   [app.main.data.workspace.groups :as dwg]
   [app.main.data.workspace.interactions :as dwi]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.path.shapes-to-path :as dwps]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.texts :as dwtx]
   [app.main.data.workspace.thumbnails :as dwth]
   [app.main.data.workspace.tokens.application :as dwta]
   [app.main.data.workspace.tokens.library-edit :as dwtl]
   [app.main.data.workspace.transforms :as dwt]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.variants :as dwv]
   [app.main.features :as features]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.streams :as ms]
   [app.plugins.reflow :as pwrf]
   [app.util.dom :as dom]
   [beicon.v2.core :as rx]
   [cljs.test :as t]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.pages :as thp]
   [potok.v2.core :as ptk]))

;; --------------------------------------------------------------------------
;; Thumbnails: the component watcher renders them, which reaches `window`,
;; absent headless, so tests stub `dwth/update-thumbnail` (see `fixture`).
;; --------------------------------------------------------------------------

(defonce ^:private original-update-thumbnail (atom nil))

(defn- show-page
  "The workspace showing the page `page-id`, as the pages panel leaves it."
  [page-id]
  (ptk/reify ::show-page
    ptk/UpdateEvent
    (update [_ state] (assoc state :current-page-id page-id))))

(defn- noop-thumbnail-event []
  (ptk/reify ::noop-thumbnail
    ptk/WatchEvent
    (watch [_ _ _] (rx/empty))))

(defn install-thumbnail-noop!
  "Replace `dwth/update-thumbnail` with a no-op event so no thumbnail rendering
   runs (it would reach `window`, absent headless). Restore with
   `restore-thumbnail!`. Idempotent."
  []
  (when (nil? @original-update-thumbnail)
    (reset! original-update-thumbnail dwth/update-thumbnail)
    (set! dwth/update-thumbnail (fn [& _] (noop-thumbnail-event)))))

(defn restore-thumbnail!
  "Restore the real `dwth/update-thumbnail` saved by `install-thumbnail-noop!`."
  []
  (when-let [orig @original-update-thumbnail]
    (set! dwth/update-thumbnail orig)
    (reset! original-update-thumbnail nil)))

(declare uninstall-situation)

;; Whether shapes were WASM shape proxies before the running test. A test that
;; starts the WASM renderer can leave `cts/wasm-enabled?` on for later tests.
;; Cases use records; renderer boundary tests opt into proxies explicitly.
(defonce ^:private wasm-shapes-before (atom nil))

(def fixture
  "An `:each` fixture for tests that run the component watcher: a fresh label
   map, no thumbnail rendering and shapes as records (see
   `wasm-shapes-before`), and the watchers `install-situation` starts stopped at the
   end. Its `:after` runs after an async test's `done`, so it covers the
   whole test."
  {:before (fn []
             (cthi/reset-idmap!)
             (install-thumbnail-noop!)
             (reset! wasm-shapes-before cts/wasm-enabled?)
             (set! cts/wasm-enabled? false))
   :after  (fn []
             (uninstall-situation)
             (restore-thumbnail!)
             (set! cts/wasm-enabled? @wasm-shapes-before))})

;; --------------------------------------------------------------------------
;; Operations as workspace events
;; --------------------------------------------------------------------------

(declare current-file)

(defn- variant-action-events
  "The workspace events of the `n/VariantAction` `op`."
  [{:keys [action params]} situation]
  (let [id     #(tm/target-shape-id situation %)
        select #(dws/select-shapes (into (d/ordered-set) (map id) %))]
    (case action
      :transform
      [(dwv/transform-in-variant (id (:target params)))]

      :combine
      (if (:selected? params)
        [(select (:targets params))
         (dwv/combine-selected-as-variants {:trigger "workspace:context-menu"})]
        [(dwv/combine-as-variants (mapv id (:targets params)) {:trigger "workspace:context-menu"})])

      :rename
      [(dwv/rename-comp-or-variant-and-main (:id (n/component-of situation (:target params)))
                                            (:name params))]

      :shortcut
      [(select (:targets params))
       (case (:kind params)
         :create-component (dwv/add-component-or-variant)
         :duplicate        (dwv/duplicate-or-add-variant))])))

(defn op->events
  "The workspace events a user action dispatches for the comp operation `op`,
   built from `situation` and from the same helpers the common node uses."
  [op situation]
  (cond
    (instance? n/EditGrid op)
    (let [{:keys [target action value]} op
          id                         (tm/target-shape-id situation target)
          shape                      (tm/shape-by-id situation id)]
      (case action
        :direction [(dwsl/change-grid-direction [id] value)]
        :cell (let [cell (first (filter #(= [(:row value) (:column value)] [(:row %) (:column %)])
                                        (vals (:layout-grid-cells shape))))]
                [(dwsl/update-grid-cells id [(:id cell)] (:props value))])))

    (instance? n/ChangeProperty op)
    (let [{:keys [target property value]} op
          id (tm/target-shape-id situation target)]
      (case property
        ;; the sidebar's layout child margin
        :margin
        (let [shape (n/set-property {} property value)]
          [(dwsl/update-layout-child [id] (select-keys shape [:layout-item-margin
                                                              :layout-item-margin-type]))])

        (:layout-item-margin :layout-item-margin-type :layout-item-align-self
                             :layout-item-h-sizing :layout-item-v-sizing
                             :layout-item-min-w :layout-item-max-w
                             :layout-item-min-h :layout-item-max-h
                             :layout-item-absolute :layout-item-z-index)
        [(dwsl/update-layout-child [id] {property value})]

        ;; the layers panel's rename, which renames a main's component too
        :name
        [(dw/end-rename-shape id value)]

        ;; Container controls use the sidebar transaction and reflow event.
        (:layout-flex-dir :layout-wrap-type :layout-justify-content
                          :layout-align-content :layout-gap-type :layout-padding-type :layout-justify-items
                          :layout-gap :layout-padding :layout-align-items)
        [(dwsl/update-layout [id] {property value})]

        [(dwsh/update-shapes #{id} (fn [shape] (n/set-property shape property value)))]))

    (instance? n/EditText op)
    ;; the WASM text editor's session: one undo transaction holding the
    ;; typing commit and the commit on blur
    (let [{:keys [target edit value]} op
          id                     (tm/target-shape-id situation target)
          shape                  (tm/shape-by-id situation id)
          {:keys [content name]} (n/text-edit-commit shape edit value)]
      (if-let [{typography-id :id file-id :file-id} (:typography op)]
        [(dwtx/apply-typography #{id}
                                (get-in (cf/all-files situation) [file-id :data :typographies typography-id])
                                file-id)]
        [(dwu/start-undo-transaction id :timeout nil)
         (dwtx/update-text-shape-content id content :update-name? (some? name) :name name)
         (dwtx/update-text-shape-content id content :update-name? (some? name) :name name :finalize? true)
         (dwu/commit-undo-transaction id)]))

    (instance? n/Rotate op)
    ;; A node turns by its angle, including after an earlier rotation.
    (let [{:keys [target angle]} op]
      [(dwt/increase-rotation [(tm/target-shape-id situation target)] angle {:delta? true})])

    (instance? n/MoveShape op)
    ;; the sidebar position, in page coordinates
    (let [{:keys [target dx dy]} op
          id                     (tm/target-shape-id situation target)
          {:keys [x y]}          (grc/points->rect (:points (tm/shape-by-id situation id)))]
      [(dwt/update-position id {:x (+ x dx) :y (+ y dy)} {:absolute? true})])

    (instance? n/ChangeHeight op)
    ;; the sidebar height
    (let [{:keys [target value]} op]
      [(dwt/update-dimensions [(tm/target-shape-id situation target)] :height value)])

    (instance? n/TransformShape op)
    (let [{:keys [target action value]} op
          id (tm/target-shape-id situation target)
          shape (tm/shape-by-id situation id)]
      (case action
        :move (let [[dx dy] value
                    {:keys [x y]} (grc/points->rect (:points shape))]
                [(dwt/update-position id {:x (+ x dx) :y (+ y dy)} {:absolute? true})])
        (:width :height) [(dwt/update-dimensions [id] action value)]
        :rotate [(dwt/increase-rotation [id] value {:delta? true})]
        :flip-x [(dwt/flip-horizontal-selected [id])]
        :flip-y [(dwt/flip-vertical-selected [id])]))

    (instance? n/SwapShape op)
    (let [{:keys [target to keep-touched?]} op]
      [(dwl/component-swap (tm/shape-by-id situation (tm/target-shape-id situation target))
                           (n/swap-target-file-id situation to)
                           (n/swap-target-id situation to)
                           (boolean keep-touched?))])

    (instance? n/EditStructure op)
    ;; the context menu's group, mask, bool and path actions on the shapes
    ;; the operation names
    (let [{:keys [action targets params]} op
          ids (mapv #(tm/target-shape-id situation %) targets)]
      (case action
        :group   [(dwg/group-shapes nil ids)]
        :mask    [(dwg/mask-group ids)]
        :ungroup [(dwg/ungroup-shapes ids)]
        :unmask  [(dwg/unmask-group ids)]
        :bool    [(dwb/create-bool (:bool-type params) :ids ids)]
        :path    [(dwps/convert-selected-to-path ids)]))

    (instance? n/EditGridTrack op)
    ;; the grid editor's track menu, and its merge of the cells of an area
    (let [{:keys [target action value]} op
          id (tm/target-shape-id situation target)
          {:keys [type index track to move-content? row column row-span column-span]} value]
      (case action
        :add     [(dwsl/add-layout-track [id] type track index)]
        :remove  [(dwsl/remove-layout-track [id] type index)]
        :resize  [(dwsl/change-layout-track [id] type index track)]
        :reorder [(dwsl/reorder-layout-track [id] type index to move-content?)]
        :merge   (let [cells (->> (vals (:layout-grid-cells (tm/shape-by-id situation id)))
                                  (filter #(and (<= row (:row %) (+ row row-span -1))
                                                (<= column (:column %) (+ column column-span -1))))
                                  (mapv :id))]
                   [(dwsl/merge-cells id cells)])))

    (instance? n/MoveToCell op)
    ;; the board's new cells, as a canvas drop commits them
    (let [{:keys [board child row column]} op]
      [(dwsh/update-shapes #{(tm/target-shape-id situation board)}
                           (n/move-to-cell-fn (tm/target-shape-id situation child) row column)
                           {:with-objects? true})])

    (instance? n/SwitchVariant op)
    (let [head-id (tm/target-shape-id situation (:target op))
          shape   (tm/shape-by-id situation head-id)]
      [(dwv/variants-switch {:shapes [shape]
                             :pos    (n/switch-pos situation op)
                             :val    (n/switch-value situation op)})])

    (instance? n/ApplyToken op)
    (let [data  (:data (current-file))
          token (-> (cfo/get-tokens-in-active-sets (cfo/get-tokens-status data)
                                                   (cfo/get-tokens-lib data))
                    (get (:token-name op)))]
      [(dwta/apply-token {:shape-ids  [(tm/target-shape-id situation (:target op))]
                          :attributes n/radius-attrs
                          :token      token})])

    (instance? n/EditTokenValue op)
    ;; as the token form commits an edit: the token, which propagates
    ;; itself in the same undo step
    (let [data      (:data (current-file))
          lib       (cfo/get-tokens-lib data)
          token-set (ctob/get-set-by-name lib "composable")
          token     (ctob/get-token-by-name lib "composable" (:token-name op))]
      [(dwtl/update-token (ctob/get-id token-set) (:id token) {:value (:value op)})])

    (instance? n/UnapplyToken op)
    [(dwta/unapply-token {:shape-ids  [(tm/target-shape-id situation (:target op))]
                          :attributes n/radius-attrs
                          :token-name (:token-name op)})]

    (instance? n/VariantAction op)
    (variant-action-events op situation)

    (instance? n/AddVariant op)
    [(dwv/add-new-variant (:id (n/member-root situation (:set-name op) (:member op))))]

    (instance? n/EditVariantProperty op)
    ;; the design tab's variant property edits
    (let [[edit & args] (n/variant-property-call situation op)]
      [(case edit
         :add       (let [[variant-id opts] args]
                      (dwv/add-new-property variant-id opts))
         :remove    (apply dwv/remove-property args)
         :rename    (let [[variant-id pos name] args]
                      (dwv/update-property-name variant-id pos name {:trigger "workspace:design-tab"}))
         :reorder   (apply dwv/reorder-variant-properties args)
         :set-value (let [[component-id pos value] args]
                      (dwv/update-property-value [component-id] pos value))
         ;; the layers panel's rename of the member's main
         :rename-in-layers (let [{:keys [set-name params]} op]
                             (dw/rename-shape-or-variant (:id (n/member-root situation set-name (:member params)))
                                                         (last args)))
         :remove-empty (apply dwv/remove-empty-properties args)
         :error (let [[component-id value] args]
                  (if (some? value)
                    (dwv/update-error component-id value)
                    (dwv/update-error component-id))))])

    (instance? n/Detach op)
    [(dwl/detach-component (tm/target-shape-id situation (:target op)))]

    (instance? n/ResetOverrides op)
    [(dwl/reset-component (tm/target-shape-id situation (:target op)))]

    (instance? n/UpdateMain op)
    (let [id (tm/target-shape-id situation (:target op))
          shape (tm/shape-by-id situation id)]
      [(dwl/update-component-sync id (:component-file shape))])

    (instance? n/DeleteComponent op)
    (let [root (tm/shape-by-id situation (tm/target-shape-id situation (:target op)))]
      [(dwl/delete-component {:id (:component-id root)})])

    (instance? n/Duplicate op)
    [(dws/duplicate-shapes #{(tm/target-shape-id situation (:target op))}
                           :change-selection? false)]

    (instance? n/PasteToRoot op)
    ;; the clipboard's copy of the shape, from its file's page that holds it,
    ;; pasted with the root selected; on another page or from another file,
    ;; with nothing selected and the pointer where the node puts the corner
    (let [file    (current-file)
          page    (get-in file [:data :pages-index (:current-page-id @st/state)])
          id      (tm/target-shape-id situation (:target op))
          source  (if-let [from (:from-file op)] (get-in @st/state [:files from]) file)
          src-page (or (d/seek #(contains? (:objects %) id) (vals (get-in source [:data :pages-index]))) page)
          data    (thp/simulate-copy-shape #{id} (:objects src-page) (:files @st/state) src-page source
                                           #{"components/v2"} 46)
          dest    (if-let [to-page (:to-page op)] (get-in file [:data :pages-index to-page]) page)]
      (cond
        (:to-page op)
        ;; pasted on another page, which the workspace shows for it
        (do (rx/push! ms/mouse-position (n/paste-point dest))
            [(show-page (:id dest))
             (dws/deselect-all)
             (dw/paste-shapes data)
             (show-page (:id page))])

        (:from-file op)
        (do (rx/push! ms/mouse-position (n/paste-point dest))
            [(dws/deselect-all)
             (dw/paste-shapes data)])

        :else
        [(dws/select-shape uuid/zero)
         (dw/paste-shapes data)]))

    (instance? n/NestCopy op)
    (let [parent-id (tm/target-shape-id situation (:into op))
          copy-id   (tm/target-shape-id situation (:copy op))
          index     (n/nest-target-index situation parent-id)]
      (if-let [cell (:cell op)]
        ;; the canvas drop into a grid cell
        [(dwt/move-shapes-to-frame #{copy-id} parent-id index cell)]
        [(dwsh/relocate-shapes #{copy-id} parent-id index)]))

    (instance? n/RenameComponent op)
    ;; the assets panel's rename
    (let [shape (tm/shape-by-id situation (tm/target-shape-id situation (:target op)))]
      [(dwl/rename-component-and-main-instance (:component-id shape) (:value op))])

    (instance? n/SetInteractions op)
    ;; the prototype panel: edit the first interaction or add one, and remove
    ;; the rest
    (let [shape   (tm/shape-by-id situation (tm/target-shape-id situation (:target op)))
          current (vec (:interactions shape))
          [wanted] (:interactions op)]
      (cond-> []
        (and wanted (seq current))
        (conj (dwi/update-interaction shape 0 (constantly wanted)))

        (and wanted (empty? current))
        (conj (dwi/add-interaction nil (:id shape) wanted))

        :always
        (into (repeatedly (- (count current) (if wanted 1 0)) #(dwi/remove-interaction shape (if wanted 1 0))))))

    (instance? n/AnnotateComponent op)
    (let [shape (tm/shape-by-id situation (tm/target-shape-id situation (:target op)))]
      [(dw/update-component-annotation (:component-id shape) (:annotation op))])

    (instance? n/RestoreComponent op)
    [(dwl/restore-component (:id (tm/file situation))
                            (n/deleted-component-id situation (:deletion op)))]

    (instance? n/MoveChild op)
    (let [{:keys [target parent to-index]} op]
      [(dwsh/relocate-shapes #{(tm/resolve-shape-id situation target)}
                             (tm/resolve-shape-id situation parent)
                             to-index)])

    (instance? n/RemoveChild op)
    [(dwsh/delete-shapes #{(tm/target-shape-id situation (:target op))})]

    (instance? n/AddChild op)
    (let [{:keys [parent new-label shape-params]} op
          parent (tm/shape-by-id situation (tm/target-shape-id situation parent))]
      [(dwsh/add-shape (n/child-shape parent new-label shape-params)
                       {:no-select? true})])

    (instance? n/SyncFromLibrary op)
    ;; the library update the "library updated" dialog runs
    [(dwl/sync-file (:current-file-id @st/state) (or (:source op) (n/library-id situation)))]

    (instance? n/Undo op)
    (vec (repeat (:times op) dwu/undo))

    (instance? n/UndoBeforeSync op)
    ;; emitted together, so the undo commits before the watcher inspects the edit
    (let [{:keys [target property value]} op]
      [(dwsh/update-shapes #{(tm/target-shape-id situation target)}
                           (fn [shape] (n/set-property shape property value)))
       dwu/undo])

    (instance? n/Redo op)
    [dwu/redo]

    :else
    (throw (ex-info (str "op->events: no frontend realisation for " (pr-str (type op)))
                    {:op op}))))

;; --------------------------------------------------------------------------
;; Interpreter
;; --------------------------------------------------------------------------

;; Longest a step may take to settle; a step that takes longer fails.
(def ^:private step-timeout-ms 10000)

(defn- install-situation-event
  "An event that installs the situation's file as the current one, its
   auxiliary files as linked libraries, and an empty undo stack, so an undo
   never reaches the previous variant's entries."
  [situation]
  (let [file (tm/file situation)
        aux  (tm/aux-files situation)]
    (ptk/reify ::install-file-event
      ptk/UpdateEvent
      (update [_ state]
        (assoc state
               :current-file-id (:id file)
               :workspace-load-id (uuid/next)
               :current-page-id (cthf/current-page-id file)
               :permissions {:can-edit true}
               :workspace-undo {}
               :files (into {(:id file) file}
                            (map (fn [[lib-id lib]] [lib-id (assoc lib :library-of (:id file))]))
                            aux))))))

(defn current-file
  "The current file in the global store."
  []
  (let [st @st/state]
    (get-in st [:files (:current-file-id st)])))

(defn refresh-generated
  "Read every generated file after events, keeping library installation
   metadata out of the portable situation. Undo snapshots still keep it."
  [situation]
  (-> situation
      (tm/with-file (current-file))
      (tm/with-aux-files
        (into {} (map (fn [[id _]]
                        [id (dissoc (get-in @st/state [:files id]) :library-of)]))
              (tm/aux-files situation)))))

(defn fill-of
  "The fill color of the shape `label` in the live file."
  [label]
  (-> (cths/get-shape (current-file) label) :fills first :fill-color))

(defn fill-commit
  "A commit that fills the shape `label` (or each of the labels in a
   collection) of the live file with `color`, with `opts` merged into the
   commit params."
  [label color opts]
  (let [page    (cthf/current-page (current-file))
        changes (cls/generate-update-shapes
                 (pcb/empty-changes nil (:id page))
                 (into #{} (map cthi/id) (if (keyword? label) [label] label))
                 #(assoc % :fills (cths/sample-fills-color :fill-color color))
                 (:objects page)
                 {})]
    (dch/commit-changes (merge {:redo-changes (:redo-changes changes)
                                :undo-changes (:undo-changes changes)}
                               opts))))

(def ^:private undo-transaction-ms
  "How long a step waits for an undo transaction its events left open; some
   steps keep one open on purpose, so the wait ends without failing."
  200)

(defn- await-ready
  "A promise that resolves with true once `ready?` holds, polling, or with
   false after `timeout-ms`."
  [ready? timeout-ms]
  (let [start (js/Date.now)]
    (js/Promise.
     (fn [resolve]
       (letfn [(poll []
                 (cond
                   (ready?)                                  (resolve true)
                   (> (- (js/Date.now) start) timeout-ms)   (resolve false)
                   :else                                     (js/setTimeout poll 5)))]
         (poll))))))

(defn await-step
  "Emit `events` and return a promise of `:settled` once the pending work of
   `app.main.data.workspace.reflow` drains (component sync, layout and text
   reflow, token resolution), as the plugin `waitForLayoutUpdate` waits; or
   of `{:timeout pending}` after `timeout-ms` (default `step-timeout-ms`).
   Work must be opened while the events are processed; for events whose
   effect waits on something that opens none (a dialog shown to the user),
   pass `ready?`, which must hold before the pending work is awaited."
  ([events] (await-step events step-timeout-ms))
  ([events timeout-ms] (await-step events timeout-ms nil))
  ([events timeout-ms ready?]
   (doseq [e events] (st/emit! e))
   (-> (if ready? (await-ready ready? timeout-ms) (js/Promise.resolve true))
       (.then (fn [ready]
                (if ready
                  (-> (pwrf/wait-for-layout-update nil timeout-ms)
                      ;; an event may close its undo transaction on a later
                      ;; tick, as combining variants does
                      (.then #(await-ready (fn [] (nil? (get-in @st/state [:workspace-undo :transaction])))
                                           undo-transaction-ms))
                      (.then (constantly :settled))
                      (.catch (fn [_] {:timeout (wrf/pending)})))
                  {:timeout {:not-ready (wrf/pending)}}))))))

(defn- describe-pending
  "The pending work map with the ids replaced by their test labels, if any."
  [pending]
  (update-keys pending #(or (cthi/label %) %)))

(defn- unwrap
  "The concrete operation of an op unit: the op chosen by a RecordedChoice,
   through nested choices (e.g. an optional one-of)."
  [op]
  (if (tm/recorded-choice? op) (recur (tm/choice-of op)) op))

(defn- record-choices
  "Record in `situation` each choice on the way from the op unit `op` to its
   concrete op, outermost first, as nested `RecordedChoice`s' own `apply-to`
   does. Returns the situation."
  [situation op]
  (if (tm/recorded-choice? op)
    (recur (tm/record-choice situation op) (tm/choice-of op))
    situation))

(defn- record-op
  "`situation` with the live file and the application of the settled op unit
   `op`: its choices first, then the op's own fields and its
   `n/applied-result`, if any."
  [situation op]
  (let [before    (tm/file situation)
        situation (-> situation
                      (refresh-generated)
                      (record-choices op))
        op        (unwrap op)
        record    (cond-> (dissoc (into {} op) ::tm/id)
                    (and (instance? n/SyncFromLibrary op) (nil? (:source op)))
                    (dissoc :source)

                    ;; a paste on its own page of its own file names neither
                    (instance? n/PasteToRoot op)
                    (as-> record (cond-> record
                                   (nil? (:to-page op)) (dissoc :to-page)
                                   (nil? (:from-file op)) (dissoc :from-file)))

                    (satisfies? n/IAppliedResult op)
                    (merge (n/applied-result op before (tm/file situation))))]
    (tm/record-application situation op record)))

(defn- op-events
  "The workspace events of the op unit `op` (for a choice, of the chosen op)."
  [op situation]
  (op->events (unwrap op) situation))

(defn- install-file-event
  "An event that makes `file` the current file in the store, the result of a
   `sync-op?` operation."
  [file]
  (ptk/reify ::install-file
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (assoc :current-file-id (:id file)
                 :current-page-id (cthf/current-page-id file))
          (assoc-in [:files (:id file)] file)))))

;; --------------------------------------------------------------------------
;; Undo/redo round trip (see `app.common.test-helpers.composable.comp.undo-check`)
;;
;; Run on every user step that dispatches events: undo gives back the file
;; and the undo index before the step, redo those after it, so a step adds
;; exactly one undo entry or group. File installs (`sync-op?`) add none and
;; are the baseline the end-of-variant round trip undoes back to.
;; --------------------------------------------------------------------------

(defn- undo-index
  "The workspace undo index: the entry the next undo reverts, -1 when none."
  []
  (let [{:keys [index items]} (:workspace-undo @st/state)]
    (or index (dec (count items)))))

(defn snapshot
  "The normalized live files the round trip compares. WASM regenerates
   `:position-data` by measuring, so it is left out there."
  []
  (uc/snapshot-files (:files @st/state)
                     {:position-data? (not (features/active-feature? @st/state "render-wasm/v1"))}))

(defn- mark-baseline
  [situation]
  (uc/mark-baseline situation (undo-index) (snapshot)))

(defn- settle-store
  "Emit `event` and wait for it to settle. Resolves with nil, or with the
   reason it did not settle."
  [event]
  (.then (await-step [event])
         (fn [result]
           (when-not (= :settled result)
             (str "did not settle; pending: " (pr-str (describe-pending (:timeout result))))))))

(defn- round-trip-move
  "Emit `event` (undo or redo) and check that the file equals the snapshot
   `expected` and the undo index `expected-index`, recording failures of
   `phase` at `step`. Resolves with `[situation settled?]`."
  [situation event step phase expected expected-index]
  (.then (settle-store event)
         (fn [error]
           (if error
             [(uc/add-error situation step phase error) false]
             [(-> situation
                  (uc/compare-states step phase expected (snapshot))
                  (uc/compare-index step (keyword (str (name phase) "-index"))
                                    expected-index (undo-index)))
              true]))))

(defn- check-step
  "The round trip of user step `op`, given the snapshot `before` and the undo
   history taken before it. Account for entries dropped by the history cap."
  [situation op before index-before items-before]
  (let [items-after (get-in @st/state [:workspace-undo :items])
        evicted     (or (first (keep-indexed (fn [index item]
                                               (when (= item (first items-after)) index))
                                             (take (inc index-before) items-before)))
                        0)
        step        (uc/step situation op)
        baseline    (uc/baseline situation)
        situation   (cond-> situation
                      (pos? evicted)
                      (uc/mark-baseline (- (:depth baseline) evicted) (:snapshot baseline))
                      (> evicted (inc (:depth baseline)))
                      (uc/add-error step :expired-baseline "Undo entries expired before the segment was checked"))
        after       (snapshot)
        index-after (undo-index)]
    (if (and (= index-before index-after)
             (zero? evicted)
             (= (:undo-group (get items-before index-before))
                (:undo-group (get items-after index-after))))
      (js/Promise.resolve (uc/compare-states situation step :no-undo-entry before after))
      (.then (round-trip-move situation dwu/undo step :undo before (- index-before evicted))
             (fn [[situation settled?]]
               (if settled?
                 (.then (round-trip-move situation dwu/redo step :redo after index-after)
                        first)
                 situation))))))

(defn- repeat-move
  "Emit `event` (undo or redo) until `done?` holds, at most `limit` times.
   Resolves with `[situation times]`, `situation` holding a failure of
   `phase` when a move did not settle."
  [situation event phase done? limit]
  (letfn [(step [times]
            (if (or (done?) (>= times limit))
              (js/Promise.resolve [situation times])
              (.then (settle-store event)
                     (fn [error]
                       (if error
                         [(uc/add-error situation nil phase error) times]
                         (step (inc times)))))))]
    (step 0)))

(defn- check-variant
  "Undo the retained history segment back to its baseline, then redo it.
   Also runs before the cap drops entries, so every segment gets checked."
  [situation]
  (let [{:keys [depth] :as baseline} (uc/baseline situation)
        final       (snapshot)
        final-index (undo-index)
        limit       (- final-index depth)]
    (if (pos? limit)
      (.then (repeat-move situation dwu/undo :variant-undo #(<= (undo-index) depth) limit)
             (fn [[situation times]]
               (let [situation (uc/compare-states situation nil :variant-undo
                                                  (:snapshot baseline) (snapshot))]
                 (.then (repeat-move situation dwu/redo :variant-redo
                                     #(>= (undo-index) final-index) times)
                        (fn [[situation _]]
                          (uc/compare-states situation nil :variant-redo final (snapshot)))))))
      (js/Promise.resolve situation))))

(defn- sync-op?
  "Whether the op unit `op` runs its `apply-to` on the live file instead of
   dispatching events: assembly nodes, `skip` and inline tests."
  [op]
  (let [op (unwrap op)]
    (or (instance? tm/Skip op)
        (instance? tm/Test op)
        (= :assembly (n/op-kind op)))))

(defn- run-sync-op
  "Run the `apply-to` of the `sync-op?` op unit `op` on the live file and
   install the result. Returns the situation."
  [situation op]
  (let [situation (tm/with-file situation (current-file))
        situation (tm/apply-to op situation)]
    (st/emit! (install-file-event (tm/file situation)))
    ;; a file install is the round trip's new baseline; a skipped optional
    ;; and an inline test install nothing new
    (cond-> situation
      (and (::undo-check? situation)
           (not (instance? tm/Test (unwrap op)))
           (not (instance? tm/Skip (unwrap op))))
      (mark-baseline))))

(defonce ^:private step-errors
  ;; The errors the store reported (`st/on-error`) while a step ran: Potok
  ;; catches an error thrown by an event, so the step would settle as if the
  ;; event did nothing.
  (atom []))

(defn- describe-op
  "`op` as its fields: the JS test build strips record names."
  [op]
  (pr-str (dissoc (into {} op) ::tm/id)))

;; --------------------------------------------------------------------------
;; Golden master: the store's files after each user, undo and redo step and
;; at the end of each variant (see `app.common.test-helpers.golden-master`).
;; `golden_master.edn` next to this file keeps the digests, the full lines go
;; to `tmp/golden-master-frontend/` at the repository root. Record from
;; `frontend/` with `PENPOT_GOLDEN_MASTER=record node target/tests/test.js
;; --focus frontend-tests.composable-tests.comp.sync-test`, only on purpose.
;; --------------------------------------------------------------------------

(def ^:private golden-digests-path "test/frontend_tests/composable_tests/golden_master.edn")

(def ^:private golden-lines-dir "../tmp/golden-master-frontend")

(def ^:private golden-kinds #{:user :frontend-only :undo :redo})

;; The states of the running variant.
(defonce ^:private golden-steps (atom []))

(defn- golden-recording?
  []
  (= "record" (.. js/process -env -PENPOT_GOLDEN_MASTER)))

(defn- store-files
  "The current file, then the other files of the store."
  []
  (let [st @st/state]
    (cons (current-file)
          (->> (vals (:files st))
               (remove #(= (:id %) (:current-file-id st)))))))

(defn- golden-state
  [extra]
  (thgm/state-lines (store-files) extra
                    {:position-data? (not (features/active-feature? @st/state "render-wasm/v1"))}))

(defn- observe-golden-step
  []
  (swap! golden-steps conj (golden-state nil)))

(defn- golden-variant
  "The golden master entry of a variant that ended with `situation` (nil when
   a step failed)."
  [situation]
  (if situation
    (let [failures (into #{} (map (juxt :phase :signature)) (uc/failures situation))]
      {:transcript (thgm/transcript situation (thgm/id-names (store-files)))
       :states     (conj @golden-steps (golden-state {:undo-failures failures}))})
    {:transcript "the variant failed" :states []}))

(defn- check-golden-master
  "Record or compare the golden master `variants` of the case `group`."
  [group variants]
  (if (golden-recording?)
    (thgm/write-digests golden-digests-path
                        (assoc (or (thgm/read-digests golden-digests-path) {})
                               group (thgm/record-group golden-lines-dir group variants)))
    (thgm/compare-group golden-lines-dir group variants
                        (get (thgm/read-digests golden-digests-path) group))))

(defn- run-ops
  "Run the op units `ops` in order, each `sync-op?` one on the live file and
   the others as events awaited with `await-step`. Resolves with the final
   situation, or with nil after failing the test when a step did not settle
   or one of its events raised an error."
  [situation ops]
  (if (empty? ops)
    (js/Promise.resolve situation)
    (let [op           (first ops)
          kind         (let [op (unwrap op)]
                         (when (satisfies? n/IComponentOperation op)
                           (n/op-kind op)))
          check-step?  (and (::undo-check? situation)
                            (contains? #{:user :frontend-only} kind))
          before       (when check-step? (snapshot))
          index-before (undo-index)
          items-before (when check-step? (get-in @st/state [:workspace-undo :items]))]
      (cond
        ;; Check the complete segment while its baseline is still reachable.
        ;; Leave room for a primary commit and its delayed layout entry.
        (and check-step?
             (>= index-before (- dwu/MAX-UNDO-SIZE 2))
             (< (:depth (uc/baseline situation)) index-before))
        (.then (check-variant situation) #(run-ops (mark-baseline %) ops))

        (sync-op? op)
        (let [situation (run-sync-op situation op)]
          (when (and (not (::generated situation)) (contains? golden-kinds kind))
            (observe-golden-step))
          (run-ops situation (rest ops)))
        :else
        (do
          (reset! step-errors [])
          (.then (await-step (op-events op situation) step-timeout-ms)
                 (fn [result]
                   (let [[errors] (reset-vals! step-errors [])]
                     (cond
                       (seq errors)
                       (do
                         (t/is false (str "Step raised an error: " (describe-op (unwrap op))
                                          "; " (ex-message (first errors))))
                         nil)

                       (not= :settled result)
                       (do
                         (t/is false (str "Step did not settle in " step-timeout-ms "ms: "
                                          (describe-op (unwrap op))
                                          "; pending: " (pr-str (describe-pending (:timeout result)))))
                         nil)

                       :else
                       (let [situation (record-op situation op)]
                         (when (and (not (::generated situation)) (contains? golden-kinds kind))
                           (observe-golden-step))
                         (cond
                           check-step?
                           ;; go on from the redone file, as the pure runner does
                           (.then (check-step situation (unwrap op) before index-before items-before)
                                  #(run-ops (refresh-generated %) (rest ops)))

                           ;; never undo past the state a case's own undo went back to
                           (and (::undo-check? situation)
                                (= :undo kind)
                                (< (undo-index) (:depth (uc/baseline situation))))
                           (run-ops (mark-baseline situation) (rest ops))

                           :else
                           (run-ops situation (rest ops)))))))))))))

(defonce ^:private original-store
  ;; The store at load time. Some test namespaces `set!` st/state and
  ;; st/stream and never restore them, while the `app.main.refs` lenses the
  ;; component watcher reads stay bound to these atoms.
  {:state st/state :stream st/stream})

(defn- restore-global-store!
  "Point st/state / st/stream back at the load-time originals (see
   `original-store`)."
  []
  (set! st/state (:state original-store))
  (set! st/stream (:stream original-store)))

(defn- stop-watcher
  "Stop the propagation watcher of the last variant: the thumbnail updates
  it leaves waiting would otherwise run after the test, without the no-op
  thumbnails."
  []
  (let [{:keys [current-file-id current-page-id]} @st/state]
    (when (and current-file-id current-page-id)
      (st/emit! (dwpg/finalize-page current-file-id current-page-id)))))

(defn- headless-text-measurement
  "Stands in for the DOM text measurement, which needs a browser. A text whose
   content changes stays pending until the renderer starts measuring it (see
   `app.main.data.workspace.texts`); this starts and ends that measurement
   for each text a `:text/reflow` names, leaving its geometry and
   `:position-data` as they are. Replaces itself when started again."
  []
  (ptk/reify ::headless-text-measurement
    ptk/WatchEvent
    (watch [_ _ stream]
      (->> stream
           (rx/filter (ptk/type? :text/reflow))
           (rx/map deref)
           ;; after the text watcher opened its wait for the measurement
           (rx/observe-on :async)
           (rx/tap (fn [{:keys [ids]}]
                     (wrf/finish! (wrf/start! :text-measure ids))))
           (rx/ignore)
           (rx/take-until (rx/filter (ptk/type? ::headless-text-measurement) stream))
           (rx/take-until (rx/filter (ptk/type? ::stop-headless-text-measurement) stream))))))

(defn install-situation
  "Install `situation` in the global store and start the watchers the workspace
   starts, replacing the previous variant's, plus the headless stand-in for
   the DOM text measurement. Restores the global store first (a preceding
   namespace may have swapped it) and forgets any pending work left over, so a
   step that timed out earlier cannot hold up this variant's steps. Stopping
   the previous layout watcher clears it too, but on the first install of a run
   there is none. Returns the situation."
  [situation]
  (restore-global-store!)
  (wrf/reset-pending!)
  (st/emit! (install-situation-event situation)
            (dw/initialize-edit-watchers)
            (dwl/watch-library-changes)
            (headless-text-measurement))
  situation)

(defn uninstall-situation
  "Stop the watchers `install-situation` started and forget their pending work, so
   they do not react to what later tests do with the store."
  []
  (st/emit! (ptk/data-event ::dw/finalize-workspace)
            (dw/finalize-edit-watchers)
            ;; the component and token watchers stop when the page closes
            (ptk/data-event :app.main.data.workspace.pages/finalize-page)
            (ptk/data-event ::stop-headless-text-measurement)
            ;; a pending batch finds nothing to delete when its timer fires
            ;; (the store holds nil until a test installs something)
            #(dissoc (or % {}) ::dwth/thumbnails-deletion-queue))
  (wrf/reset-pending!))

(defn start-generated
  "Install a generated world with the same watchers and undo checks as cases."
  [situation]
  (-> situation
      (assoc ::undo-check? true ::generated true)
      (uc/with-runner :frontend)
      (install-situation)
      (mark-baseline)))

(defn- get-generated-references
  [situation]
  (into {} (for [[file-id file] (cf/all-files situation)
                 objects (cf/object-trees file)
                 [id shape] objects
                 :when (:shape-ref shape)]
             [[file-id id] {:shape shape
                            :sources (dissoc (cf/reference-libraries situation file-id id) file-id)}])))

(defn- get-reference-patches
  [before after]
  (reduce (fn [patches key]
            (if (= (get before key) (get after key))
              patches
              (-> patches
                  (assoc-in [:before key] (get-in before [key :sources]))
                  (assoc-in [:after key] (get-in after [key :sources])))))
          {} (into (set (keys before)) (keys after))))

(defn- restore-generated-references
  [situation patches]
  (reduce-kv (fn [situation [file-id id] sources]
               (if sources
                 (assoc-in situation [:shape-libraries file-id id] sources)
                 (update-in situation [:shape-libraries file-id] dissoc id)))
             situation (or patches {})))

(defn ^:async run-generated-step
  "Drive a resolved node through real events, settlement and undo/redo."
  [situation op]
  (let [index-before (undo-index)
        items-before (get-in @st/state [:workspace-undo :items])
        after        (cond-> (await (run-ops situation [op]))
                       (instance? n/Detach op)
                       (some-> (n/record-unlinked-children (tm/target-shape-id situation (:target op)))))]
    (if-not (and after (:accepted-libraries situation))
      after
      (let [index-after (undo-index)
            items       (get-in @st/state [:workspace-undo :items])]
        (cond
          (instance? n/Undo op)
          (reduce (fn [s index]
                    (restore-generated-references s
                                                  (get-in situation [::reference-history (:undo-group (get items-before index)) :before])))
                  after (range index-before index-after -1))

          (instance? n/Redo op)
          (reduce (fn [s index]
                    (restore-generated-references s
                                                  (get-in situation [::reference-history (:undo-group (get items index)) :after])))
                  after (range (inc index-before) (inc index-after)))

          :else
          (let [file-id (:id (tm/file situation))
                inputs  (cf/all-files situation)
                ;; Pull requests use the loaded before-state. Update-main
                ;; authors the source itself; its independent intent check
                ;; still compares that source against the copy's before-state.
                after   (cond
                          (instance? n/UpdateMain op)
                          (let [shape      (tm/shape-by-id situation (tm/target-shape-id situation (:target op)))
                                source     (:component-file shape)
                                components (cf/affected-components (get inputs source) #{(:component-id shape)})
                                dependents (cf/affected-components (get inputs file-id)
                                                                   (cf/dependent-components (get inputs file-id) source components))
                                authored   (cf/all-files after)]
                            (-> after
                                (cf/remember-copies source source components authored)
                                (cf/remember-copies file-id source components authored)
                                (cf/remember-copies file-id file-id dependents authored)))

                          (instance? n/SyncFromLibrary op)
                          ;; the copies take this library as loaded and keep the
                          ;; versions of the others they had accepted
                          (let [source (or (:source op) (n/library-id situation))
                                after  (assoc-in after [:accepted-libraries file-id source] (get inputs source))]
                            (cf/remember-copies after file-id source
                                                (set (keys (get-in inputs [source :data :components])))
                                                (merge inputs (get-in after [:accepted-libraries file-id]))))

                          (or (instance? n/ResetOverrides op)
                              (instance? n/SwapShape op)
                              (and (instance? n/SwitchVariant op)
                                   (clv/find-switch-target inputs
                                                           (tm/shape-by-id situation (tm/target-shape-id situation (:target op)))
                                                           (n/switch-pos situation op)
                                                           (n/switch-value situation op))))
                          (cf/remember-subtree after file-id (tm/target-shape-id situation (:target op)) inputs)

                          (instance? n/Duplicate op)
                          (cf/inherit-references after file-id (tm/target-shape-id situation (:target op))
                                                 (:new-head (n/applied-result op (tm/file situation) (tm/file after))))

                          :else after)
                patches (get-reference-patches (get-generated-references situation) (get-generated-references after))
                item    (get items index-after)
                group   (:undo-group item)]
            (cond-> after
              ;; A no-entry request must not extend the preceding action.
              ;; Compare entries: capped history can replace its last item
              ;; without advancing its index.
              (and group (not= item (get items-before index-before)) (seq (:before patches)))
              (update-in [::reference-history group]
                         (fn [prior]
                           {:before (merge (:before patches) (:before prior))
                            :after (merge (:after prior) (:after patches))})))))))))

(defn- get-generated-editor
  [situation]
  {:situation (dissoc (refresh-generated situation) ::source-editors)
   :load-id (:workspace-load-id @st/state)
   :undo (:workspace-undo @st/state)})

(defn- resume-generated-editor
  [{:keys [situation load-id undo]}]
  (let [file (tm/file situation)
        load-id (or load-id (uuid/next))]
    (uninstall-situation)
    (st/emit! (ptk/reify ::resume-generated-editor
                ptk/UpdateEvent
                (update [_ state]
                  (assoc state :current-file-id (:id file)
                         :workspace-load-id load-id
                         :current-page-id (cthf/current-page-id file)
                         :workspace-undo undo)))
              (dw/initialize-edit-watchers)
              (dwl/watch-library-changes)
              (headless-text-measurement))
    (let [situation (refresh-generated situation)
          baseline  (uc/baseline situation)
          current   (snapshot)]
      (if (and baseline
               (= (uc/snapshot (dissoc file :library-of)
                               {:position-data? (not (features/active-feature? @st/state "render-wasm/v1"))})
                  (dissoc (get-in current [:files (:id file)]) :library-of)))
        ;; Keep the verified segment while only foreign inputs changed.
        (uc/mark-baseline situation (:depth baseline)
                          (assoc current :files
                                 (assoc (:files current) (:id file)
                                        (get-in baseline [:snapshot :files (:id file)]))))
        ;; A foreign editor wrote this file after its last verified segment.
        ;; Retain its undo entries, but start the next segment at this state.
        (mark-baseline situation)))))

(defn ^:async run-generated-source-step
  "Run a source edit in its owning editor and retain both undo histories.
   Returning to the consumer loads source data without accepting it."
  [situation owner op]
  (let [situation (await (check-variant situation))
        _        (t/is (empty? (uc/failures situation)) (pr-str (uc/failures situation)))
        consumer (get-generated-editor situation)
        files    (cf/all-files situation)
        editor   (or (get-in situation [::source-editors owner])
                     {:situation (-> (tm/make-situation (get files owner))
                                     (tm/with-aux-files (dissoc files owner))
                                     (assoc ::undo-check? true ::generated true)
                                     (uc/with-runner :frontend))
                      :undo {}})
        editor   (update editor :situation merge (select-keys situation [:accepted-libraries :shape-libraries]))
        source   (resume-generated-editor editor)
        before   (snapshot)
        source   (await (run-generated-step source op))]
    (when-not source
      (throw (ex-info "Source editor step failed" {:owner owner})))
    (t/is (= (dissoc (:files before) owner) (dissoc (:files (snapshot)) owner))
          "A source editor must not write another file")
    (let [changed? (not= before (snapshot))
          source   (await (check-variant source))
          editor   (get-generated-editor source)
          consumer (update consumer :situation merge (select-keys source [:accepted-libraries :shape-libraries]))
          baseline (uc/baseline (:situation consumer))
          live     (resume-generated-editor consumer)
          ;; The consumer's verified history can itself write the source.
          ;; A real source edit closes that segment; a no-op keeps it exact.
          live     (if changed?
                     (mark-baseline live)
                     (uc/mark-baseline live (:depth baseline) (:snapshot baseline)))]
      (t/is (empty? (uc/failures source)) (pr-str (uc/failures source)))
      (-> live
          (assoc ::source-editors (assoc (::source-editors situation) owner editor))
          (tm/record-application op {:library-id owner})))))

(defn finish-generated
  [situation]
  (check-variant situation))

(defn- run-variant
  "Set up one variant on the global store and run its ops. `setup` returns a
   situation (file + roles). With `undo-check?`, runs the undo/redo round
   trip of each user step and of the variant. Resolves with the final
   situation, or nil when a step failed."
  [setup ops undo-check?]
  ;; a fresh label map per variant, as `tm/run-each` does
  (cthi/reset-idmap!)
  (reset! golden-steps [])
  (let [situation (-> (setup)
                      (assoc ::undo-check? undo-check?)
                      (uc/with-runner :frontend)
                      (install-situation))]
    (.then (run-ops (cond-> situation undo-check? (mark-baseline)) ops)
           (fn [situation]
             (if (and situation undo-check?)
               (.then (check-variant situation)
                      ;; the asserter judges the state the operations produced
                      #(uc/with-failures-of situation %))
               situation)))))

(defn- assertions-made
  "How many assertions (passed, failed or errored) the running test has
   reported so far."
  []
  (let [{:keys [pass fail error]} (:report-counters (t/get-current-env))]
    (+ pass fail error)))

;; --------------------------------------------------------------------------
;; Test entry point
;; --------------------------------------------------------------------------

(defn check
  "Run every variant of `case-map` through the frontend, apply `asserter`
   (default the case map's `:asserter`) to each result and check its undo/redo
   round trip (`app.common.test-helpers.composable.comp.undo-check`). A
   variant that makes no assertion fails, and so does a known undo failure
   that applies to no variant; an error in a variant is reported and the next
   one runs. Calls the async test's `done` at the end. RPC calls are mocked,
   `rx/timer` fires at once, for the delayed RPC of the library update, and
   DOM lookups find nothing, for the delayed focus after adding a variant."
  ([done case-map] (check done case-map (:asserter case-map)))
  ([done {:keys [setup operation] :as case-map} asserter]
   (mock/with-mocks
     {rp/cmd!           mock/rpc-cmd-mock
      rx/timer          mock/timer-mock
      dom/get-element   (constantly nil)}
     (fn [inner-done]
       (let [variants (tm/enumerate operation)
             on-error @st/on-error
             applied  (atom #{})
             group    (-> (t/get-current-env) :testing-vars first meta :name keyword)
             golden   (atom [])
             judge    (fn [variant]
                        (let [made (assertions-made)]
                          (-> (js/Promise.resolve)
                              (.then #(run-variant setup (tm/sequence-ops variant) (uc/enabled? case-map)))
                              (.then (fn [situation]
                                       (swap! golden conj (golden-variant situation))
                                       (when situation
                                         (t/testing (str "operations:\n  " (tm/describe-applied situation))
                                           (when asserter
                                             (asserter situation))
                                           (t/is (< made (assertions-made)) "the variant made no assertion")
                                           (uc/check-case situation case-map)
                                           (swap! applied into (uc/applying-marks situation case-map))))))
                              (.catch (fn [e]
                                        (t/report {:type :error :message "the variant raised an error"
                                                   :expected nil :actual e}))))))]
         (t/is (seq variants) "the case has no variant")
         (reset! st/on-error (fn [e] (swap! step-errors conj e) (on-error e)))
         (-> (reduce (fn [p variant] (.then p #(judge variant))) (js/Promise.resolve) variants)
             (.then #(uc/check-marks-applied case-map :frontend @applied))
             (.then #(check-golden-master group @golden))
             (.catch (fn [e] (t/report {:type :error :message "the case raised an error"
                                        :expected nil :actual e})))
             (.finally (fn []
                         (reset! st/on-error on-error)
                         (stop-watcher)
                         (inner-done))))))
     done)))
