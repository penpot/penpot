;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.undo
  "Undo management for the workspace.

   There are **undo entries**, **undo transactions** and **undo groups**.
   The undo stack has a maximum size of `MAX-UNDO-SIZE` (50) entries.

   Undo entries:
     - Consist of `:undo-changes`, `:redo-changes`, `:undo-group`, `:tags`, `:translation`
     - Can be:
       - `added`: pushes a new entry on top of the undo stack
       - `stacked`: appends undo/redo changes to the last undo item under
         `:workspace-undo :items`
       - `accumulated`: extends the current transaction with new changes;
         a change that only sets attributes of the object the previous one
         set is merged into it

   Undo transactions:
    - Are a way to incrementally merge incoming changes into a single
      undo entry.
    - Are identified by a unique id, typically a `(js/Symbol)`
    - There is at most one current undo transaction.
    - Have a timeout, defaulting to 20s
    - Are _accumulated_ into the current transaction via
      `accumulate-undo-entry`

   Undo groups:
    - Can contain multiple undo entries
    - Undo entries in a groups must be consecutive

   Undo tags:
    - Known values: `:alt-duplication` (copy-and-move with mouse+alt)

   Undo actions:
    - An action whose commits come over time, and that has to be undone
      at once: a change of the active token themes, the values it
      propagates and the texts resized once their fonts are loaded.
    - Identified by an undo group, registered with `start-action` until
      `finish-action`.
    - Its commits (with its undo group) are added to its history entry
      even when other edits were made since, and never join an open
      transaction. See also `app.main.data.changes/action-undo-group`.
    - Undo and redo wait until no action is pending.
    - An action that waits too long is ended as late (`finish-action`
      with `:late?`): undo and redo no longer wait for it. Its late
      commits are added to its history entry while it is the current one
      (nothing was done since), and make an entry of their own otherwise.
   "
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cpc]
   [app.common.logging :as log]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.shape.layout :as ctl]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.common :as dcm]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence.lock :as plk]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

;; Change this to :info :debug or :trace to debug this module
(log/set-level! :warn)

(def ^:private
  discard-transaction-time-millis (* 20 1000))

(def ^:private
  schema:undo-entry
  [:map {:title "undo-entry"}
   [:undo-changes [:vector cpc/schema:change]]
   [:redo-changes [:vector cpc/schema:change]]
   [:undo-group ::sm/uuid]
   ;; Undo groups of every commit the entry holds
   [:undo-groups {:optional true} [:set ::sm/uuid]]
   [:tags [:set :keyword]]
   [:selected-before {:optional true} [:maybe [:set ::sm/uuid]]]
   [:selected-after {:optional true} [:maybe [:set ::sm/uuid]]]
   [:translation :boolean]
   ;; When the entry was pushed onto the stack; used by the actions
   ;; history panel to show a relative timestamp next to each entry.
   ;; Issue #7660.
   [:timestamp {:optional true} [:maybe some?]]
   ;; Display name of the profile that created the entry. The undo
   ;; stack is client-side per profile, so this is always the current
   ;; user; still stored explicitly so the UI does not need to reach
   ;; into profile state while rendering. Issue #7660.
   [:by {:optional true} [:maybe :string]]])

(def check-undo-entry
  (sm/check-fn schema:undo-entry))

(def MAX-UNDO-SIZE 50)

(defn- conj-undo-entry
  [undo data]
  (let [undo (conj undo data)
        cnt  (count undo)]
    (if (> cnt MAX-UNDO-SIZE)
      (subvec undo (- cnt MAX-UNDO-SIZE))
      undo)))

(defn materialize-undo
  "Updates the state to point to a specific index in the undo stack.
   Used to materialize the undo stack when the user selects an entry
   in the undo history."
  [_changes index]
  (ptk/reify ::materialize-undo
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-undo assoc :index index))))

(defn- profile-display-name
  "Best-effort display name for the current profile. Prefers the full
  name, falls back to the email, and finally to nil so the UI can
  simply skip the 'by …' suffix when we have nothing useful to show.
  Issue #7660."
  [state]
  (let [profile (get state :profile)]
    (or (:fullname profile)
        (:email profile))))

(defn- stamp-entry
  "Attach creation metadata to an undo entry. We only stamp the timestamp
  and author when they are missing so already-enriched entries (e.g.
  coming from an accumulated transaction that was opened earlier) keep
  their original creation time and attribution. Issue #7660."
  [state entry]
  (cond-> entry
    (nil? (:timestamp entry)) (assoc :timestamp (ct/now))
    (nil? (:by entry))        (assoc :by (profile-display-name state))))

(defn- add-undo-entry
  [state entry]
  (if (and entry
           (not-empty (:undo-changes entry))
           (not-empty (:redo-changes entry)))
    (let [index (get-in state [:workspace-undo :index] -1)
          items (get-in state [:workspace-undo :items] [])
          items (->> items (take (inc index)) (into []))
          items (conj-undo-entry items (stamp-entry state entry))]
      (-> state
          (update :workspace-undo assoc :items items
                  :index (min (inc index)
                              (dec MAX-UNDO-SIZE)))))
    state))

(defn- stack-undo-entry
  "Extends the selected undo entry with new changes if it
   exists, or creates a new entry if it doesn't. When stacking onto an
   existing entry, the entry's original timestamp is preserved so the
   history panel keeps showing when the action originated. Issue #7660."
  [state {:keys [undo-changes redo-changes undo-group selected-after translation] :as entry} index]
  (if (>= index 0)
    (update-in state [:workspace-undo :items index]
               (fn [item]
                 (cond-> (-> item
                             (update :undo-changes #(into undo-changes %))
                             (update :redo-changes #(into % redo-changes))
                             (update :undo-groups (fnil conj #{}) undo-group)
                             (update :translation #(and % translation)))
                   (= index (get-in state [:workspace-undo :index]))
                   (assoc :selected-after selected-after))))
    (add-undo-entry state entry)))

(defn- set-operations?
  [operations]
  (every? #(= :set (:type %)) operations))

(def ^:private copy-state-operation?
  "Operations that restore the copy state of a shape, which `pcb/update-shapes`
   adds after the :set operations of every undo change."
  #(contains? #{:set-touched :set-remote-synced} (:type %)))

(defn- split-copy-state
  "The operations of `change` that are not copy state ones, and those that are."
  [change]
  (let [operations (:operations change)]
    [(filterv (complement copy-state-operation?) operations)
     (filterv copy-state-operation? operations)]))

(defn- same-target?
  [a b]
  (and (= :mod-obj (:type a) (:type b))
       (= (:id a) (:id b))
       (= (:page-id a) (:page-id b))
       (= (:component-id a) (:component-id b))))

(defn- same-flags?
  "True when every attribute set by both `older` and `newer` operations is
   set with the same flags."
  [older newer]
  (let [older (d/index-by :attr older)]
    (every? (fn [{:keys [attr] :as op}]
              (let [other (get older attr)]
                (or (nil? other)
                    (and (= (:ignore-touched op) (:ignore-touched other))
                         (= (:ignore-geometry op) (:ignore-geometry other))))))
            newer)))

(defn- merge-redo-change
  "`older` redo change also setting the attributes of `newer`, with the
   values of `newer`; nil when they cannot be merged."
  [older newer]
  (let [older-ops (:operations older)
        newer-ops (:operations newer)]
    (when (and (same-target? older newer)
               (set-operations? older-ops)
               (set-operations? newer-ops)
               (same-flags? older-ops newer-ops))
      (let [newer-by-attr (d/index-by :attr newer-ops)
            older-attrs   (into #{} (map :attr) older-ops)]
        (assoc older :operations
               (-> []
                   (into (map #(get newer-by-attr (:attr %) %)) older-ops)
                   (into (remove #(contains? older-attrs (:attr %))) newer-ops)))))))

(defn- merge-undo-change
  "`older` undo change also restoring the attributes only `newer` sets, to
   their values from before both changes; nil when they cannot be merged.
   The copy state of `older`, the oldest, is restored last."
  [older newer]
  (let [[older-ops older-state] (split-copy-state older)
        [newer-ops newer-state] (split-copy-state newer)]
    (when (and (same-target? older newer)
               ;; only the copy state of the older change is restored
               (= (empty? older-state) (empty? newer-state))
               (set-operations? older-ops)
               (set-operations? newer-ops)
               (same-flags? older-ops newer-ops))
      (let [older-attrs (into #{} (map :attr) older-ops)]
        (assoc older :operations
               (-> older-ops
                   (into (remove #(contains? older-attrs (:attr %))) newer-ops)
                   (into older-state)))))))

(defn- merge-transaction-changes
  "`tx` with the new change pair merged into its adjacent ones when all only set
   attributes of one object (so typing keeps one copy of a text); nil otherwise."
  [tx undo-changes redo-changes]
  (when (and (= 1 (count undo-changes))
             (= 1 (count redo-changes)))
    (let [;; Undo changes run newest first, redo changes oldest first
          older-undo (first (:undo-changes tx))
          older-redo (peek (:redo-changes tx))
          undo       (some-> older-undo (merge-undo-change (first undo-changes)))
          redo       (some-> older-redo (merge-redo-change (first redo-changes)))]
      (when (and (some? undo) (some? redo) (same-target? undo redo))
        {:undo-changes (assoc (:undo-changes tx) 0 undo)
         :redo-changes (conj (pop (:redo-changes tx)) redo)}))))

(defn- accumulate-undo-entry
  "Extends the current undo transaction with new changes, merging them
   into the previous ones when both only set attributes of the same object."
  [state {:keys [undo-changes redo-changes undo-group tags selected-before selected-after translation]}]
  (-> state
      (update-in [:workspace-undo :transaction]
                 (fn [tx]
                   (if-let [merged (merge-transaction-changes tx undo-changes redo-changes)]
                     (merge tx merged)
                     (-> tx
                         (update :undo-changes #(into undo-changes %))
                         (update :redo-changes #(into % redo-changes))))))
      (update-in [:workspace-undo :transaction :translation]
                 #(and % translation))
      (cond-> (nil? (get-in state [:workspace-undo :transaction :undo-group]))
        (assoc-in [:workspace-undo :transaction :undo-group] undo-group))
      (update-in [:workspace-undo :transaction :undo-groups] (fnil conj #{}) undo-group)
      (cond-> (nil? (get-in state [:workspace-undo :transaction :selected-before]))
        (assoc-in [:workspace-undo :transaction :selected-before] selected-before))
      (assoc-in [:workspace-undo :transaction :selected-after] selected-after)
      (assoc-in [:workspace-undo :transaction :tags] tags)))

(defn- late-action?
  [state undo-group]
  (contains? (get-in state [:workspace-undo :late-actions]) undo-group))

(defn- action-entry-index
  "Index of the applied history entry of the pending or late undo action
   `undo-group`, if any."
  [state undo-group]
  (let [{:keys [items index actions late-actions]} (:workspace-undo state)]
    (when (or (contains? actions undo-group)
              (contains? late-actions undo-group))
      (let [items (or items [])
            index (or index (dec (count items)))]
        (d/index-of-pred (subvec items 0 (max 0 (inc index)))
                         #(contains? (:undo-groups %) undo-group))))))

(defn- add-to-action-entry
  "Adds the changes of `entry` to the history entry at `entry-index`, as
   the last ones made by its action."
  [state entry-index {:keys [undo-changes redo-changes translation]}]
  (update-in state [:workspace-undo :items entry-index]
             (fn [item]
               (-> item
                   (update :undo-changes #(into undo-changes %))
                   (update :redo-changes #(into % redo-changes))
                   (update :translation #(and % translation))))))

(defn start-action
  "Registers the undo action `undo-group` as pending (see the namespace
   docstring)."
  [undo-group]
  (ptk/reify ::start-action
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:workspace-undo :actions] (fnil conj #{}) undo-group))))

(defn finish-action
  "Ends the undo action `undo-group`: later commits are recorded as usual.
   With `:late?`, ends a pending action whose commits may still come:
   undo and redo stop waiting for it, but its commits still go to its
   history entry while it is the current one."
  ([undo-group]
   (finish-action undo-group nil))
  ([undo-group {:keys [late?]}]
   (ptk/reify ::finish-action
     ptk/UpdateEvent
     (update [_ state]
       (let [pending? (contains? (get-in state [:workspace-undo :actions]) undo-group)]
         (-> state
             (update-in [:workspace-undo :actions] disj undo-group)
             (update-in [:workspace-undo :late-actions]
                        (if (and late? pending?)
                          #((fnil conj #{}) % undo-group)
                          #(disj % undo-group)))))))))

(defn- pending-action?
  [state]
  (d/not-empty? (get-in state [:workspace-undo :actions])))

(defn- after-actions
  "`event` once no undo action is pending: right away if none is, else
   at the end of one (`event` checks again)."
  [state stream event]
  (when (pending-action? state)
    (->> stream
         (rx/filter (ptk/type? ::finish-action))
         (rx/take 1)
         (rx/map (constantly event)))))

(defn append-undo
  "Add changes to undo history. Delayed changes extend their applied undo
   group across later edits or transactions, even without stacking.
   Stacked changes without a matching group extend the current entry. The
   entry of a pending undo action goes to the action's history entry, or
   starts it."
  [entry stack?]

  (assert (check-undo-entry entry))
  (assert (boolean? stack?))

  (ptk/reify ::append-undo
    ptk/UpdateEvent
    (update [_ state]
      (let [selected-after (dm/get-in state [:workspace-local :selected])
            entry          (assoc entry
                                  :selected-after selected-after
                                  :undo-groups #{(:undo-group entry)})
            index          (get-in state [:workspace-undo :index] -1)
            transaction    (get-in state [:workspace-undo :transaction])
            in-group?      (fn [item group]
                             (or (= group (:undo-group item))
                                 (contains? (:undo-groups item) group)))
            group-index    (when (and (:undo-group entry)
                                      (not (in-group? transaction (:undo-group entry))))
                             (last (keep-indexed
                                    (fn [index item]
                                      (when (in-group? item (:undo-group entry)) index))
                                    (take (inc index) (get-in state [:workspace-undo :items])))))]
        (cond
          (contains? (get-in state [:workspace-undo :actions]) (:undo-group entry))
          (if-let [entry-index (action-entry-index state (:undo-group entry))]
            (add-to-action-entry state entry-index entry)
            (add-undo-entry state entry))

          ;; A late commit joins its action only if nothing was done since,
          ;; else it is undone alone, apart from the edits made meanwhile.
          ;; The action is then over: what derives from that commit stacks
          ;; onto its entry as usual
          (late-action? state (:undo-group entry))
          (let [entry-index (action-entry-index state (:undo-group entry))
                {:keys [items index transaction]} (:workspace-undo state)]
            (if (and (some? entry-index)
                     (= entry-index (or index (dec (count items))))
                     (empty? (:undo-changes transaction))
                     (empty? (:redo-changes transaction)))
              (add-to-action-entry state entry-index entry)
              (let [undo-group (uuid/next)]
                (-> state
                    (update-in [:workspace-undo :late-actions] disj (:undo-group entry))
                    (add-undo-entry (assoc entry
                                           :undo-group undo-group
                                           :undo-groups #{undo-group}))))))

          ;; A delayed derived change still belongs to its primary action,
          ;; even after another edit or transaction has started. An entry
          ;; that holds the group only among the groups stacked into it
          ;; takes the change too: undo walks entries by their own group.
          (and (some? group-index)
               (or stack? (< group-index index) transaction
                   (not= (:undo-group entry)
                         (get-in state [:workspace-undo :items group-index :undo-group]))))
          (stack-undo-entry state entry group-index)

          (and (get-in state [:workspace-undo :transaction])
               (or (not stack?)
                   (d/not-empty? (get-in state [:workspace-undo :transaction :undo-changes]))
                   (d/not-empty? (get-in state [:workspace-undo :transaction :redo-changes]))))
          (accumulate-undo-entry state entry)

          stack?
          (stack-undo-entry state entry index)

          :else
          (add-undo-entry state entry))))))

(def empty-tx
  {:undo-changes [] :redo-changes [] :translation true})

(declare check-open-transactions)

(defn start-undo-transaction
  "Start a transaction, so that changes in it are added together into a single undo entry."
  [id & {:keys [timeout] :or {timeout discard-transaction-time-millis}}]
  (ptk/reify ::start-undo-transaction
    ptk/UpdateEvent
    (update [_ state]
      (log/info :hint "start-undo-transaction")

      (update state :workspace-undo
              (fn [undo-state]
                (-> undo-state
                    ;; Commits made while it is open without an undo group of
                    ;; their own get this one
                    (update :transaction #(d/nilv % (assoc empty-tx :commit-group (uuid/next))))
                    (update :transactions-pending assoc id (ct/now))))))

    ptk/WatchEvent
    (watch [_ _ stream]
      (when (and timeout (pos? timeout))
        (let [stoper (rx/filter (ptk/type? ::start-undo-transaction) stream)]
          (->> (rx/of (check-open-transactions timeout))
               ;; Wait the configured time
               (rx/delay timeout)
               (rx/take-until stoper)))))))

(defn discard-undo-transaction
  "Updates the state to discard any current and pending undo transaction."
  []
  (ptk/reify ::discard-undo-transaction
    ptk/UpdateEvent
    (update [_ state]
      (log/info :hint "discard-undo-transaction")
      (update state :workspace-undo dissoc :transaction :transactions-pending))))

(defn- add-transaction-undo-entry
  "Conditionally add an undo entry from the current transaction. That
  only happens when no pending transactions are available and the
  current transaction exists."
  [state]
  (let [undo-state (get state :workspace-undo)
        current-tx (get undo-state :transaction)
        pending-tx (get undo-state :transactions-pending)]
    (if (and (some? current-tx)
             (empty? pending-tx))
      (-> state
          (add-undo-entry (dissoc current-tx :commit-group))
          (update :workspace-undo dissoc :transaction))
      state)))

(defn commit-undo-transaction
  [id]
  (ptk/reify ::commit-undo-transaction
    ptk/UpdateEvent
    (update [_ state]
      (log/info :hint "commit-undo-transaction")
      (-> state
          (update-in [:workspace-undo :transactions-pending] dissoc id)
          (add-transaction-undo-entry)))))

(defn forget-undo-groups
  "Drops the undo history from the first entry holding a commit of
  `undo-groups` on, and empties the open transaction when the history is
  cut or it holds one of them; its later commits keep the undo group of
  its earlier ones. `undo-index`, when not nil, is the index the oldest
  reverted undo or redo commit moved away from: the history points there
  again."
  [undo-groups undo-index]
  (ptk/reify ::forget-undo-groups
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-undo
              (fn [{:keys [items index transaction] :as undo}]
                (let [reverted?   #(some undo-groups (:undo-groups %))
                      first-index (d/index-of-pred items reverted?)
                      last-index  (dec (count items))
                      index       (if (some? undo-index)
                                    (min undo-index last-index)
                                    (d/nilv index last-index))]
                  (cond-> (assoc undo :index index)
                    (some? first-index)
                    (assoc :items (subvec items 0 first-index)
                           :index (min index (dec first-index)))

                    (and (some? transaction)
                         (or (some? first-index) (reverted? transaction)))
                    (assoc :transaction
                           (assoc empty-tx :commit-group (or (:undo-group transaction)
                                                             (:commit-group transaction)))))))))))

(def reinitialize-undo
  "Clears the undo stack, removing all entries and transactions."
  (ptk/reify ::reset-undo
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-undo {}))))

(defn check-open-transactions
  [timeout]
  (ptk/reify ::check-open-transactions
    ptk/WatchEvent
    (watch [_ state _]
      (log/info :hint "check-open-transactions" :timeout timeout)
      (let [pending-ts (-> (dm/get-in state [:workspace-undo :transactions-pending])
                           (update-vals #(ct/diff-ms % (ct/now))))]
        (->> pending-ts
             (filter (fn [[_ ts]] (>= ts timeout)))
             (rx/from)
             (rx/tap #(js/console.warn (dm/str "FORCE COMMIT TRANSACTION AFTER " (second %) "MS")))
             (rx/map first)
             (rx/map commit-undo-transaction))))))

(defn- restore-selection
  "Restores the selection state from an undo entry."
  [selected-ids]
  (ptk/reify ::restore-selection
    ptk/UpdateEvent
    (update [_ state]
      (if (some? selected-ids)
        (assoc-in state [:workspace-local :selected] selected-ids)
        state))))

(defn- history-runs
  "The runs of `pairs` (`[applied inverse]` per history entry, in the order
   they apply) that share a destination file, as `[file-id applied inverse]`.
   The inverse of a run undoes it; within an entry, the last run of a file
   carries the entry's inverse for that file."
  [pairs]
  (->> pairs
       (mapcat (fn [[applied inverse]]
                 (let [runs (partition-by ::file-id applied)
                       last-run (into {} (map-indexed (fn [i run] [(::file-id (first run)) i])) runs)]
                   (map-indexed (fn [i run]
                                  (let [file-id (::file-id (first run))]
                                    [file-id
                                     (vec run)
                                     (if (= i (get last-run file-id))
                                       (filterv #(= file-id (::file-id %)) inverse)
                                       [])]))
                                runs))))
       (partition-by first)
       (map (fn [segments]
              [(ffirst segments)
               (into [] (mapcat second) segments)
               (into [] (mapcat #(nth % 2)) (reverse segments))]))))

(defn- commit-history-changes
  "Replay the history `pairs` (see `history-runs`) in order, keeping each run
   in its destination file. Older entries without a destination use the
   current file. Each commit is undoable by a rollback, which also puts the
   history back to `undo-index`. `translation` marks them as moves only."
  [origin undo-index pairs translation]
  (->> (history-runs pairs)
       (map (fn [[file-id applied inverse]]
              (dch/commit-changes {:file-id file-id
                                   :redo-changes (mapv #(dissoc % ::file-id) applied)
                                   :undo-changes (mapv #(dissoc % ::file-id) inverse)
                                   :undo-index undo-index
                                   :origin origin
                                   :save-undo? false
                                   :translation? translation})))
       (rx/from)))

(defn undo-to-index
  "Repeat undoing or redoing until dest-index is reached."
  [dest-index]
  (ptk/reify ::undo-to-index
    ptk/WatchEvent
    (watch [it state stream]
      (or
       (after-actions state stream it)
       (let [objects (dsh/lookup-page-objects state)
             edition (get-in state [:workspace-local :edition])
             drawing (get state :workspace-drawing)]
         ;; While saves fail the history stays still: its commit would be
         ;; refused after the index moved
         (when-not (or (plk/locked? state)
                       (and (or (some? edition) (some? (:object drawing)))
                            (not (ctl/grid-layout? objects edition))))
           (let [undo  (:workspace-undo state)
                 items (:items undo)
                 index (or (:index undo) (dec (count items)))]
             (when (and (some? items)
                        (<= -1 dest-index (dec (count items))))
               (let [pairs (cond
                             (< dest-index index)
                             (->> (subvec items (inc dest-index) (inc index))
                                  (reverse)
                                  (map (juxt :undo-changes :redo-changes)))
                             (> dest-index index)
                             (->> (subvec items (inc index) (inc dest-index))
                                  (map (juxt :redo-changes :undo-changes)))
                             :else [])
                     changes (into [] (mapcat first) pairs)
                     ;; a replay of moves only is itself a move
                     translation (->> (subvec items
                                              (inc (min dest-index index))
                                              (inc (max dest-index index)))
                                      (every? :translation))]
                 (when (seq changes)
                   (rx/concat
                    (rx/of (materialize-undo changes dest-index))
                    (commit-history-changes it index pairs translation))))))))))))

(declare ^:private assure-valid-current-page)

(def undo
  "Undo the last action, or the last action in a group.
   If there is an open transaction, it will undo to the last transaction
   index. While an undo action is pending, waits for it to end, so its
   history entry is complete (see the namespace docstring)."
  (ptk/reify ::undo
    ptk/WatchEvent
    (watch [it state stream]
      (or
       (after-actions state stream it)
       (let [objects (dsh/lookup-page-objects state)
             edition (get-in state [:workspace-local :edition])
             drawing (get state :workspace-drawing)]

         ;; Editors handle their own undo's; nothing is undone while saves fail
         (when (and (not (plk/locked? state))
                    (or (and (nil? edition) (nil? (:object drawing)))
                        (ctl/grid-layout? objects edition)))
           (let [undo  (:workspace-undo state)
                 items (:items undo)
                 index (or (:index undo) (dec (count items)))]
             (when-not (or (empty? items) (= index -1))
               (let [item (get items index)
                     changes (:undo-changes item)
                     undo-group (:undo-group item)

                     find-first-group-idx
                     (fn [index]
                       (if (= (dm/get-in items [index :undo-group]) undo-group)
                         (recur (dec index))
                         (inc index)))

                     undo-group-index
                     (when undo-group
                       (find-first-group-idx index))]

                 (if undo-group
                   (let [first-item (get items undo-group-index)]
                     (rx/of (undo-to-index (dec undo-group-index))
                            (restore-selection (:selected-before first-item))))
                   (rx/concat
                    (rx/of (materialize-undo changes (dec index)))
                    (commit-history-changes it index [[changes (:redo-changes item)]] (:translation item))
                    (rx/of (restore-selection (:selected-before item))
                           (assure-valid-current-page)))))))))))))

(def redo
  (ptk/reify ::redo
    ptk/WatchEvent
    (watch [it state stream]
      (or
       (after-actions state stream it)
       (let [objects (dsh/lookup-page-objects state)
             edition (get-in state [:workspace-local :edition])
             drawing (get state :workspace-drawing)]

         ;; Editors handle their own undo's; nothing is undone while saves fail
         (when (and (not (plk/locked? state))
                    (or (and (nil? edition) (nil? (:object drawing)))
                        (ctl/grid-layout? objects edition)))
           (let [undo  (:workspace-undo state)
                 items (:items undo)
                 index (or (:index undo) (dec (count items)))]
             (when-not (or (empty? items) (= index (dec (count items))))
               (let [item (get items (inc index))
                     changes (:redo-changes item)
                     undo-group (:undo-group item)
                     find-last-group-idx (fn flgidx [index]
                                           (let [item (get items index)]
                                             (if (= (:undo-group item) undo-group)
                                               (flgidx (inc index))
                                               (dec index))))

                     redo-group-index (when undo-group
                                        (find-last-group-idx (inc index)))]
                 (if undo-group
                   (let [last-item (get items redo-group-index)]
                     (rx/of (undo-to-index redo-group-index)
                            (restore-selection (:selected-after last-item))))
                   (rx/concat
                    (rx/of (materialize-undo changes (inc index)))
                    (commit-history-changes it index [[changes (:undo-changes item)]] (:translation item))
                    (rx/of (restore-selection (:selected-after item))))))))))))))

(defn- assure-valid-current-page
  []
  (ptk/reify ::assure-valid-current-page
    ptk/WatchEvent
    (watch [_ state _]
      (let [page-id (:current-page-id state)
            pages   (-> (dsh/lookup-file-data state)
                        (get :pages))]
        (if (contains? pages page-id)
          (rx/empty)
          (rx/of (dcm/go-to-workspace :page-id (first pages))))))))
