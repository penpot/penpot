;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.changes
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-merge :as mch]
   [app.common.files.component-index :as cfci]
   ;; Loading the namespace app.common.files.validate registers the `:validate-shapes`
   ;; method of `app.common.files.changes/process-change`, used when a commit is
   ;; applied locally.
   ^{:clj-kondo/ignore [:unused-namespace]}
   [app.common.files.validate]
   [app.common.logging :as log]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence.commits :as pcm]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.tokens.lookup :as tlookup]
   [app.main.features :as features]
   [app.main.worker :as mw]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.shape :as wasm.shape]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

;; Change this to :info :debug or :trace to debug this module
(log/set-level! :warn)

(def page-change?
  #{:add-page :mod-page :del-page :mov-page})

(def update-layout-attr?
  #{:hidden})

(def commit?
  (ptk/type? ::commit))

(def changes-applied?
  (ptk/type? ::changes-applied))

(def changes-recorded?
  (ptk/type? ::changes-recorded))

(defn changes-recorded
  "The commit has applied and its undo entry has been recorded. Derived
   edits can now follow it without reversing transaction history."
  [transition]
  (ptk/data-event ::changes-recorded transition))

(defn- fix-page-id
  "For events that modifies the page, page-id does not comes
  as a property so we assign it from the `id` property."
  [{:keys [id type page] :as change}]
  (cond-> change
    (and (page-change? type)
         (nil? (:page-id change)))
    (assoc :page-id (or id (:id page)))))

(defn- update-indexes
  "Given a commit, send the changes to the worker for updating the
  indexes."
  [commit attr]
  (ptk/reify ::update-indexes
    ptk/WatchEvent
    (watch [_ _ _]
      (let [changes (->> (get commit attr)
                         (map fix-page-id)
                         (filter :page-id)
                         (group-by :page-id))]

        (->> (rx/from changes)
             (rx/merge-map (fn [[page-id changes]]
                             (log/debug :hint "update-indexes" :page-id page-id :changes (count changes))
                             (mw/ask! {:cmd :index/update
                                       :page-id page-id
                                       :changes changes})))
             (rx/catch (fn [cause]
                         (log/warn :hint "unable to update index"
                                   :cause cause)
                         (rx/empty)))
             (rx/ignore))))))

(def ^:private xf:map-page-id
  ;; Component-only changes have no :page-id; keep drops those nils so
  ;; update-object-indices does not create a nil key in :pages-index.
  (keep :page-id))

(def ^:private wasm-structural-change-types
  #{:add-obj :mov-objects})

(defn- redo-changes-need-wasm-object-sync?
  [redo-changes]
  (some #(contains? wasm-structural-change-types (:type %)) redo-changes))

(defn- sync-wasm-structural-changes
  [{:keys [redo-changes]}]
  (ptk/reify ::sync-wasm-structural-changes
    ptk/EffectEvent
    (effect [_ state _]
      (when (wasm.api/initialized?)
        (let [objects (dsh/lookup-page-objects state)
              shapes
              (into []
                    (comp
                     (keep (fn [{:keys [type id parent-id]}]
                             (when (contains? wasm-structural-change-types type)
                               (case type
                                 :add-obj id
                                 :mov-objects parent-id))))
                     (distinct)
                     (keep #(wasm.api/get-render-shape objects %)))
                    redo-changes)]

          (wasm.api/process-objects shapes objects)
          (wasm.api/request-render "sync-wasm-structural-changes"))))))

(defn- wasm-object-sync
  "The event that re-syncs the WASM model after `commit`'s structural
  changes, or nil when it needs none."
  [state {:keys [redo-changes ignore-wasm?]}]
  (when (and (not ignore-wasm?)
             (features/active-feature? state "render-wasm/v1")
             (redo-changes-need-wasm-object-sync? redo-changes))
    (sync-wasm-structural-changes {:redo-changes redo-changes})))

(defn- apply-changes-locally
  "Applies `commit-event` to the local file data. Only when it succeeds does
  it emit the `::commit` event that persistence and undo watch; when it
  raises, the commit is never emitted, so a rejected edit is not saved or
  undone."
  [commit-event]
  ;; The file data before the commit, for the `::changes-applied` event
  (let [old-data (volatile! nil)]
    (ptk/reify ::apply-changes-locally
      ptk/UpdateEvent
      (update [_ state]
        (let [commit    (deref commit-event)
              libraries (dsh/lookup-libraries state)
              {:keys [file-id redo-changes ignore-wasm? source]} commit
              _         (vreset! old-data (get-in state [:files file-id :data]))
              pending   (when (= :remote source)
                          (not-empty (pcm/pending-commits (:persistence state) file-id)))

              undo-changes
              (if pending
                (->> pending
                     (map :undo-changes)
                     (reverse)
                     (mapcat identity)
                     (vec))
                nil)

              redo-changes
              (if pending
                (into redo-changes
                      (mapcat :redo-changes)
                      pending)
                redo-changes)

              ;; Only a local commit validates: it is the one that can break the
              ;; references, with the libraries and the changes in state. Remote
              ;; changes and pending replays run against other libraries or with
              ;; commits not applied yet, so their `:validate-shapes` changes
              ;; would reject valid data and drop the remote change.
              redo-changes
              (if (= :local source)
                redo-changes
                (vec (cpc/skip-validate-changes redo-changes)))

              apply-changes
              (fn [fdata]
                (let [fdata' (cpc/process-changes fdata undo-changes false libraries)
                      fdata' (cpc/process-changes fdata' redo-changes false libraries)
                      pids   (into #{} xf:map-page-id redo-changes)
                      fdata' (reduce #(ctst/update-object-indices %1 %2) fdata' pids)]
                  ;; The token lookup and the component index of each page
                  ;; follow its changes
                  (doseq [pid pids]
                    (let [objects  (dm/get-in fdata [:pages-index pid :objects])
                          objects' (dm/get-in fdata' [:pages-index pid :objects])
                          changes  (concat undo-changes redo-changes)]
                      (tlookup/advance pid objects objects' changes)
                      (cfci/advance-page pid objects objects' changes)))
                  fdata'))]

          (if (and (not ignore-wasm?) (features/active-feature? state "render-wasm/v1"))
            ;; Update the wasm model
            (let [shape-changes (js/Map.)

                  state
                  (binding [cts/*shape-changes* shape-changes]
                    (update-in state [:files file-id :data] apply-changes))]

              (let [objects (dm/get-in state [:files file-id :data :pages-index (:current-page-id state) :objects])]
                (wasm.shape/process-shape-changes! objects (es6-iterator-seq (.entries shape-changes))))

              state)

            ;; wasm renderer deactivated
            (update-in state [:files file-id :data] apply-changes))))

      ptk/WatchEvent
      (watch [_ state _]
        (let [commit  (deref commit-event)
              {:keys [file-id source]} commit
              pending (when (= :remote source)
                        (not-empty (pcm/pending-commits (:persistence state) file-id)))]

          (rx/concat
           ;; `:add-obj` / `:mov-objects` are not tracked via `*shape-changes*`.
           ;; Emit only for structural commits, after file data is in state.
           (when-let [event (wasm-object-sync state commit)]
             (rx/of event))

           ;; The commit reaches persistence and undo only now, once the local
           ;; application above has succeeded; the watch does not run otherwise.
           (rx/of commit-event)

           (rx/of (ptk/data-event ::changes-applied
                                  {:commit commit
                                   :old-data @old-data}))

           (if pending
             (rx/concat
              (->> (rx/from (reverse pending))
                   (rx/map (fn [pending-commit] (update-indexes pending-commit :undo-changes))))
              (rx/of (update-indexes commit :redo-changes))
              (->> (rx/from pending)
                   (rx/map (fn [pending-commit] (update-indexes pending-commit :redo-changes)))))
             (rx/of (update-indexes commit :redo-changes)))))))))

(defn commit*
  "Create a commit event instance"
  [{:keys [commit-id redo-changes undo-changes origin save-undo? features
           file-id file-revn file-vern undo-group tags stack-undo? source ignore-wasm?
           selected-before translation? skip-component-sync? undo-index]}]

  (assert (cpc/check-changes redo-changes)
          "expect valid vector of changes for redo-changes")

  (assert (cpc/check-changes undo-changes)
          "expect valid vector of changes for undo-changes")

  (let [commit-id (or commit-id (uuid/next))
        source    (d/nilv source :local)
        ;; The component sync emits a `reg-objects` per touched shape, so a
        ;; component swap or a wide group edit fills the batch with hundreds of
        ;; them for a handful of groups. Fusing per container keeps the batch
        ;; equivalent and much smaller. It runs here so every commit is already
        ;; fused on its way to the store, the undo stack and the save queue,
        ;; redo and undo alike.
        redo-changes (mch/merge-reg-objects redo-changes)
        undo-changes (mch/merge-reg-objects undo-changes)
        commit    {:id commit-id
                   :created-at (ct/now)
                   :source source
                   :origin (ptk/type origin)
                   :features features
                   :file-id file-id
                   :file-revn file-revn
                   :file-vern file-vern
                   :changes redo-changes
                   :redo-changes redo-changes
                   :undo-changes undo-changes
                   :save-undo? save-undo?
                   :undo-group undo-group
                   :tags tags
                   :stack-undo? stack-undo?
                   :ignore-wasm? ignore-wasm?
                   :selected-before selected-before
                   :translation? translation?
                   :skip-component-sync? skip-component-sync?
                   ;; Undo history index an undo or redo commit moved away from
                   :undo-index undo-index}]

    (ptk/reify ::commit
      cljs.core/IDeref
      (-deref [_] commit))))

(defn commit
  "Applies a commit locally and, only when it succeeds, emits the `::commit`
  event that persistence and undo watch. A failure aborts before the commit
  is emitted, so a rejected edit is not saved or undone."
  [params]
  (apply-changes-locally (commit* params)))

(defn rebase-commits
  "Undoes `undo`, applies `remote` and redoes `redo` on the local data of
  `file-id`, commits oldest first. Nothing is saved or added to the undo
  history; if the changes fail to apply, the file is reloaded.

  Not a commit, so commit watchers miss it: once it has run, its deref
  gives `{:file-id :changes :failed}` (`:failed` true when the file
  reloads instead)."
  [file-id {:keys [undo remote redo]}]
  (let [commit  {:file-id file-id
                 :redo-changes (-> []
                                   (into (mapcat :undo-changes) (reverse undo))
                                   (into remote)
                                   (into (mapcat :redo-changes) redo))}
        event   (apply-changes-locally (ptk/data-event ::commit commit))
        failed? (volatile! false)]
    (ptk/reify ::rebase-commits
      IDeref
      (-deref [_]
        {:file-id file-id
         :changes (:redo-changes commit)
         :failed  @failed?})

      ptk/UpdateEvent
      (update [_ state]
        (if (dsh/lookup-file-data state file-id)
          (try
            (ptk/update event state)
            (catch :default cause
              (log/error :hint "unable to rebase commits" :file-id (str file-id) :cause cause)
              (vreset! failed? true)
              state))
          state))

      ptk/WatchEvent
      (watch [_ state _]
        (cond
          @failed?
          (rx/of (ptk/event ::dw/reload-current-file))

          (dsh/lookup-file-data state file-id)
          (rx/concat
           (when-let [event (wasm-object-sync state commit)]
             (rx/of event))
           (rx/of (update-indexes commit :redo-changes)))

          :else
          (rx/empty))))))

(defn- resolve-file-revn
  [state file-id]
  (:revn (dsh/lookup-file state file-id)))

(defn- resolve-file-vern
  [state file-id]
  (:vern (dsh/lookup-file state file-id)))

(defn- get-stacked-undo-group
  "The undo group of the history entry that a `stack-undo?` commit is
   added to: the entry at the current undo index, unless an open undo
   transaction already holds changes (then the commit joins the
   transaction instead). Mirrors `app.main.data.workspace.undo/append-undo`."
  [state]
  (let [{:keys [items index transaction]} (:workspace-undo state)]
    (when (and (empty? (:undo-changes transaction))
               (empty? (:redo-changes transaction))
               (some? index)
               (>= index 0))
      (dm/get-in items [index :undo-group]))))

(defn- changed-ids
  "Ids of the shapes `changes` modify."
  [changes]
  (into #{} (keep #(when (= :mod-obj (:type %)) (:id %))) changes))

(defn action-undo-group
  "The undo group of the pending or late undo action (see
   `app.main.data.workspace.undo/start-action`) a commit derived from
   earlier ones belongs to, given the ids of the shapes it changes: the
   action of the newest applied history entry that changed one of them,
   unless the edit being made (the open transaction) did too. An edit
   made since that changed one of them is newer, so the commit follows
   it rather than the action. Lets a late commit (a text resized once its
   font loads, a layout reflown) join the action that caused it rather
   than an edit made since."
  [state ids]
  (let [{:keys [transaction items index actions late-actions]} (:workspace-undo state)
        groups (into (or actions #{}) late-actions)]
    (when (and (seq groups) (seq ids))
      (let [touches? #(some ids (changed-ids (:redo-changes %)))]
        (when-not (touches? transaction)
          (let [items (or items [])
                index (or index (dec (count items)))
                item  (->> (subvec items 0 (max 0 (inc index)))
                           (rseq)
                           (filter touches?)
                           (first))]
            (when (some? item)
              (if (contains? groups (:undo-group item))
                (:undo-group item)
                (some groups (:undo-groups item))))))))))

(defn commit-changes
  "Schedules a list of changes to execute now, and add the corresponding undo changes to
   the undo stack.

   Options:
   - save-undo?: if set to false, do not add undo changes.
   - undo-group: if some consecutive changes (or even transactions) share the same
                 undo-group, they will be undone or redone in a single step. Without
                 it, a `stack-undo?` commit that records undo takes the group of
                 the pending undo action it derives from (see
                 `action-undo-group`) or of the history entry it is added to, a
                 commit made while an undo transaction is open joins the
                 transaction's group, and any other gets a new one.
   - ignore-save-lock: commit even while the save-failure lock holds. Only for
                 commits that are not user edits: the undo of rolled-back
                 commits and data derived from commits already made.
   "
  [{:keys [redo-changes undo-changes save-undo? undo-group tags stack-undo? file-id
           translation? skip-component-sync? ignore-save-lock]
    :or {save-undo? true
         stack-undo? false
         tags #{}}
    :as params}]
  (ptk/reify ::commit-changes
    ev/PerformanceEvent

    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id     (or file-id (:current-file-id state))
            uchg        (vec undo-changes)
            rchg        (vec redo-changes)
            features    (get state :features)
            permissions (get state :permissions)]

        ;; Historical previews must not create edits to the live file. Check
        ;; this when creating commits so previously queued edits can still save.
        ;; While saves fail, a user edit would queue behind the failed save.
        ;; Refusals answer with an empty stream (never nil) so callers can
        ;; uniformly subscribe and observe termination.
        (if (and (:can-edit permissions)
                 (not (dm/get-in state [:workspace-global :preview-id]))
                 (or ignore-save-lock (not (plk/locked? state))))
          (do
            (log/trace :hint "commit-changes" :redo-changes redo-changes)
            (let [selected   (dm/get-in state [:workspace-local :selected])
                  tx         (dm/get-in state [:workspace-undo :transaction])
                  ;; A stacked commit that records undo belongs to the action
                  ;; of the entry it is added to, and so do the commits it
                  ;; starts, so one undo reverts them all. A commit that
                  ;; records no undo joins no entry, so it keeps a group of
                  ;; its own. Inside an undo transaction, the group of its
                  ;; history entry (taken from its first commit), or the one
                  ;; it was opened with
                  undo-group (or undo-group
                                 (when (and stack-undo? save-undo? (seq undo-changes))
                                   (or (action-undo-group state (changed-ids rchg))
                                       (get-stacked-undo-group state)))
                                 (:undo-group tx)
                                 (:commit-group tx)
                                 (uuid/next))]
              (rx/of (commit (-> params
                                 (assoc :undo-group undo-group)
                                 (assoc :features features)
                                 (assoc :tags tags)
                                 (assoc :stack-undo? stack-undo?)
                                 (assoc :save-undo? save-undo?)
                                 (assoc :file-id file-id)
                                 (assoc :file-revn (resolve-file-revn state file-id))
                                 (assoc :file-vern (resolve-file-vern state file-id))
                                 (assoc :undo-changes uchg)
                                 (assoc :redo-changes rchg)
                                 (assoc :selected-before selected)
                                 (assoc :translation? translation?)
                                 (assoc :skip-component-sync? skip-component-sync?))))))
          (rx/empty))))))
