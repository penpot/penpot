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
   [app.common.logging :as log]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence.commits :as pcm]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.persistence.replay :as replay]
   [app.main.data.workspace :as-alias dw]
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
                    (keep (fn [{:keys [type id parent-id]}]
                            (when (contains? wasm-structural-change-types type)
                              (get objects (case type
                                             :add-obj id
                                             :mov-objects parent-id)))))
                    redo-changes)]

          (wasm.api/process-objects shapes)
          (wasm.api/request-render "sync-wasm-structural-changes"))))))

(defn- apply-changes-localy
  [{:keys [file-id redo-changes ignore-wasm? change-steps observe-step] :as commit} pending]
  (ptk/reify ::apply-changes-localy
    ptk/UpdateEvent
    (update [_ state]
      (let [undo-changes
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

            apply-changes
            (fn [fdata]
              (let [steps (or change-steps [undo-changes redo-changes])
                    fdata (reduce-kv (fn [data index changes]
                                       (let [updated (cpc/process-changes data changes false)]
                                         (when observe-step
                                           (observe-step index data updated))
                                         updated))
                                     fdata steps)
                    pids  (into #{} (comp cat xf:map-page-id) steps)]
                (reduce #(ctst/update-object-indices %1 %2) fdata pids)))]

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
      ;; `:add-obj` / `:mov-objects` are not tracked via `*shape-changes*`.
      ;; Emit only for structural commits, after file data is in state.
      (when (and (not ignore-wasm?)
                 (features/active-feature? state "render-wasm/v1")
                 (redo-changes-need-wasm-object-sync? redo-changes))
        (rx/of (sync-wasm-structural-changes {:redo-changes redo-changes}))))))

(defn commit
  "Create a commit event instance"
  [{:keys [commit-id redo-changes undo-changes origin save-undo? features
           file-id file-revn base-revn file-vern undo-group tags revision-tags
           stack-undo? source ignore-wasm? selected-before translation? skip-component-sync? undo-index]
    :or {revision-tags #{}}
    :as params}]

  (assert (cpc/check-changes redo-changes)
          "expect valid vector of changes for redo-changes")

  (assert (cpc/check-changes undo-changes)
          "expect valid vector of changes for undo-changes")

  (let [commit-id (or commit-id (uuid/next))
        source    (d/nilv source :local)
        local?    (= source :local)
        ;; The component sync emits a `reg-objects` per touched shape, so a
        ;; component swap or a wide group edit fills the batch with hundreds of
        ;; them for a handful of groups. Fusing per container keeps the batch
        ;; equivalent and much smaller. It runs here so every commit is already
        ;; fused on its way to the store, the undo stack and the save queue,
        ;; redo and undo alike.
        redo-changes (mch/merge-reg-objects redo-changes)
        undo-changes (mch/merge-reg-objects undo-changes)
        commit    (cond-> {:id commit-id
                           :created-at (ct/now)
                           :source source
                           :origin (ptk/type origin)
                           :features features
                           :file-id file-id
                           :file-revn file-revn
                           :base-revn base-revn
                           :file-vern file-vern
                           :changes redo-changes
                           :redo-changes redo-changes
                           :undo-changes undo-changes
                           :save-undo? save-undo?
                           :undo-group undo-group
                           :tags tags
                           :revision-tags revision-tags
                           :stack-undo? stack-undo?
                           :ignore-wasm? ignore-wasm?
                           :selected-before selected-before
                           :translation? translation?
                           :skip-component-sync? skip-component-sync?
                           ;; Undo history index an undo or redo commit moved away from
                           :undo-index undo-index}
                    (contains? params :revision-undo-group)
                    (assoc :revision-undo-group (:revision-undo-group params)))
        proof     (volatile! nil)]

    (ptk/reify ::commit
      cljs.core/IDeref
      (-deref [_] (merge commit @proof))

      ptk/UpdateEvent
      (update [_ state]
        (when local?
          (when-let [base (get-in state [:persistence :file-order file-id :base-id])]
            (when-let [targets (replay/capture (dsh/lookup-file-data state file-id) commit)]
              (vreset! proof {:replay-base base :replay-targets targets}))))
        state)

      ptk/WatchEvent
      (watch [_ state _]
        (let [pending (when-not local?
                        (not-empty (pcm/pending-commits (:persistence state) file-id)))]
          (rx/concat
           (rx/of (apply-changes-localy commit pending))
           (if pending
             (rx/concat
              (->> (rx/from (reverse pending))
                   (rx/map (fn [commit] (update-indexes commit :undo-changes))))
              (rx/of (update-indexes commit :redo-changes))
              (->> (rx/from pending)
                   (rx/map (fn [commit] (update-indexes commit :redo-changes)))))
             (rx/of (update-indexes commit :redo-changes)))))))))

(defn rebase-commits
  "Undoes `undo`, applies `remote` and redoes `redo` without saving or
  adding undo history. A guarded rebase can supply `prepare`, checked in
  the model update itself, and `on-applied` to record success atomically.
  `after` receives the final state and outcome instead of the default
  reload on failure. `separate-steps` preserves touched passes and worker
  ordering at the undo/remote/redo boundaries. An `observe-remote-step`
  callback receives the data before and after each separate remote step;
  publish any evidence it collects only in `on-applied`."
  [file-id {:keys [prepare after on-skipped] :as plan}]
  (let [applied (volatile! nil)
        outcome (volatile! :skipped)]
    (ptk/reify ::rebase-commits
      IDeref
      (-deref [_]
        {:file-id file-id
         :changes (:redo-changes @applied)
         :failed  (= :failed @outcome)})

      ptk/UpdateEvent
      (update [_ state]
        (if (dsh/lookup-file-data state file-id)
          (if-let [{:keys [undo remote remote-steps redo on-applied separate-steps observe-remote-step]}
                   (if prepare (prepare state) plan)]
            (let [remote-steps (or remote-steps [(vec remote)])
                  start        (count undo)
                  end          (+ start (count remote-steps))
                  steps  (if separate-steps
                           (-> (mapv :undo-changes (reverse undo))
                               (into remote-steps)
                               (into (map :redo-changes) redo))
                           [(into [] (mapcat :undo-changes) (reverse undo))
                            (vec remote)
                            (into [] (mapcat :redo-changes) redo)])
                  commit (cond-> {:file-id file-id
                                  :redo-changes (into [] cat steps)}
                           separate-steps (assoc :change-steps steps)
                           (and separate-steps observe-remote-step)
                           (assoc :observe-step (fn [index before after]
                                                  (when (<= start index (dec end))
                                                    (observe-remote-step before after)))))]
              (try
                (let [updated (cond-> (ptk/update (apply-changes-localy commit nil) state)
                                on-applied on-applied)]
                  (vreset! applied commit)
                  (vreset! outcome :applied)
                  updated)
                (catch :default cause
                  (log/error :hint "unable to rebase commits" :file-id (str file-id) :cause cause)
                  (vreset! outcome :failed)
                  state)))
            (if on-skipped (on-skipped state) state))
          state))

      ptk/WatchEvent
      (watch [_ state stream]
        (rx/concat
         (if-let [commit @applied]
           (rx/merge
            (or (ptk/watch (apply-changes-localy commit nil) state stream) (rx/empty))
            (->> (rx/from (or (:change-steps commit) [(:redo-changes commit)]))
                 (rx/map #(update-indexes (assoc commit :redo-changes %) :redo-changes))))
           (rx/empty))
         (cond
           after (after state @outcome)
           (= :failed @outcome) (rx/of (ptk/event ::dw/reload-current-file))
           :else (rx/empty)))))))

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
   - revision-tags: set of editor tags for the saved revision, not local control tags.
   - revision-undo-group: override the revision's undo group without changing local undo.
                          An explicit nil means the causal group is not known.
   - ::resolve-revision-undo-group: internal alternative to the override. Called
     with the file ID and vern that the commit will carry.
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
            (let [file-revn  (resolve-file-revn state file-id)
                  file-vern  (resolve-file-vern state file-id)
                  get-group  (::resolve-revision-undo-group params)
                  selected   (dm/get-in state [:workspace-local :selected])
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
              (rx/of (-> (dissoc params ::resolve-revision-undo-group)
                         (cond-> get-group
                           (assoc :revision-undo-group (get-group file-id file-vern)))
                         (assoc :undo-group undo-group)
                         (assoc :features features)
                         (assoc :tags tags)
                         (assoc :stack-undo? stack-undo?)
                         (assoc :save-undo? save-undo?)
                         (assoc :file-id file-id)
                         (assoc :file-revn file-revn :base-revn file-revn)
                         (assoc :file-vern file-vern)
                         (assoc :undo-changes uchg)
                         (assoc :redo-changes rchg)
                         (assoc :selected-before selected)
                         (assoc :translation? translation?)
                         (assoc :skip-component-sync? skip-component-sync?)
                         (commit)))))
          (rx/empty))))))
