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
     - Preserve ordered, destination-scoped `:contributions` for replay and
       each commit's `[file-id vern undo-group]` in `:origins` for restore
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
     - Its commits join its history entry only if they can cross intervening
       actions safely. See also `app.main.data.changes/action-undo-group`.
    - Undo and redo wait until no action is pending.
    - An action that waits too long is ended as late (`finish-action`
       with `:late?`): undo and redo no longer wait for it. Later commits
       without an explicit origin join while that action is current or
       get their own entry after an intervening edit.
    - A contribution with an explicit origin cannot create a fragment
       when its original action is no longer applied.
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
   [app.main.data.persistence :as-alias dps]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.versions :as-alias dwv]
   [beicon.v2.core :as rx]
   [clojure.set :as set]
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
   ;; File, version and undo group of each commit the entry holds
   [:origins {:optional true} [:set [:tuple ::sm/uuid :int ::sm/uuid]]]
   [:contributions {:optional true} [:vector :any]]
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

(defn- get-undo-entry
  "Builds an undo entry from one local commit; the flat changes describe the
   entry to History, while contributions retain the replay destinations."
  [{:keys [source save-undo? undo-changes redo-changes undo-group tags stack-undo?
           selected-before translation? file-id file-vern]
    :as commit}]
  (when (and (= :local source) save-undo? (seq undo-changes))
    (let [contribution (select-keys commit [:file-id :file-vern :undo-group :undo-changes
                                            :redo-changes ::dch/undo-footprint])]
      {:entry (assoc (select-keys commit [::dch/undo-origin ::dch/mixed-undo-origins])
                     :undo-changes undo-changes
                     :redo-changes redo-changes
                     :undo-group undo-group
                     :origins (if (and file-id (some? file-vern)) #{[file-id file-vern undo-group]} #{})
                     :contributions [contribution]
                     :tags tags
                     :selected-before selected-before
                     :translation (boolean translation?))
       :stack stack-undo?})))

(defn- get-entry-groups
  [{:keys [undo-group undo-groups]}]
  (cond-> (or undo-groups #{}) undo-group (conj undo-group)))

(defn- get-action-range
  "Gets the consecutive [start end] rows of the action containing `row`."
  [items row]
  (when (get items row)
    (loop [start 0, end 0, groups (get-entry-groups (first items))]
      (let [next-groups (get-entry-groups (get items (inc end)))]
        (cond
          (some groups next-groups) (recur start (inc end) (into groups next-groups))
          (<= start row end) [start end]
          :else (recur (inc end) (inc end) next-groups))))))

(defn- get-provenance-groups
  [entry]
  (into (get-entry-groups entry) (map #(nth % 2)) (:origins entry)))

(defn- invalidate-groups
  [undo groups]
  (cond-> undo
    (seq groups)
    (-> (update :actions #(set/difference % groups))
        (update :late-actions #(set/difference % groups))
        (update :invalidated-groups (fnil into #{}) groups))))

(defn- conj-undo-entry
  [undo data]
  (let [undo (conj undo data)
        cnt  (count undo)]
    (if-let [[_ end] (get-action-range undo (- cnt MAX-UNDO-SIZE 1))]
      [(subvec undo (inc end)) (subvec undo 0 (inc end))]
      [undo nil])))

(defn- blocked?
  [state]
  (or (plk/locked? state)
      (dch/restore-edit-blocked? state (:current-file-id state))))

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
    (nil? (:history-id entry)) (assoc :history-id (uuid/next))
    (nil? (:timestamp entry)) (assoc :timestamp (ct/now))
    (nil? (:by entry))        (assoc :by (profile-display-name state))))

(defn- add-undo-entry
  [state entry]
  (if (and entry
           (not-empty (:undo-changes entry))
           (not-empty (:redo-changes entry)))
    (let [{:keys [items index]} (:workspace-undo state)
          index (or index (dec (count items)))
          items (->> items (take (inc index)) (into []))
          [kept cut] (conj-undo-entry items (stamp-entry state entry))]
      (update state :workspace-undo
              (fn [undo]
                (let [active (into (:actions undo #{}) (:late-actions undo))
                      groups (into #{} (comp (mapcat get-provenance-groups) (filter active)) cut)]
                  (-> undo
                      (invalidate-groups groups)
                      (assoc :items kept
                             :history-generation (or (:history-generation undo) (uuid/next))
                             :index (dec (count kept))))))))
    state))

(defn- get-contributions
  [entry]
  (or (:contributions entry)
      ;; Keep a missing destination visible if an old entry is combined with
      ;; a known one, rather than replaying just the known half of the action.
      (when (or (seq (:redo-changes entry)) (seq (:undo-changes entry))) [nil])))

(defn- combine-entry
  [item {:keys [undo-changes redo-changes undo-group origins selected-after translation] :as entry}]
  (-> item
      (update :undo-changes #(into undo-changes %))
      (update :redo-changes #(into % redo-changes))
      (assoc :contributions (into (vec (get-contributions item)) (get-contributions entry)))
      (update :undo-groups (fnil conj #{}) undo-group)
      (update :origins (fnil into #{}) origins)
      (update :translation #(and % translation))
      (assoc :selected-after selected-after)))

(defn- stack-undo-entry
  "Extends the selected undo entry with new changes if it
   exists, or creates a new entry if it doesn't. When stacking onto an
   existing entry, the entry's original timestamp is preserved so the
   history panel keeps showing when the action originated. Issue #7660."
  [state entry]
  (let [{:keys [items index]} (:workspace-undo state)
        index (or index (dec (count items)))]
    (if (>= index 0)
      (update-in state [:workspace-undo :items index] combine-entry entry)
      (add-undo-entry state entry))))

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
  [state {:keys [undo-changes redo-changes undo-group selected-before tags] :as entry}]
  (update-in state [:workspace-undo :transaction]
             (fn [tx]
               (let [older    (peek (:contributions tx))
                     newer    (when (= 1 (count (:contributions entry)))
                                (first (:contributions entry)))
                     same-destination? (and (:file-id older) (some? (:file-vern older))
                                            (= (select-keys older [:file-id :file-vern])
                                               (select-keys newer [:file-id :file-vern])))
                     merged    (when same-destination?
                                 (merge-transaction-changes older undo-changes redo-changes))
                     combined  (-> (combine-entry tx entry)
                                   (assoc :tags tags
                                          :undo-group (or (:undo-group tx) undo-group)
                                          :selected-before (or (:selected-before tx) selected-before)))]
                 (if merged
                   (let [contribution (-> (merge older merged)
                                          (update :undo-groups (fnil into #{(:undo-group older)})
                                                  (or (:undo-groups newer) #{(:undo-group newer)}))
                                          (update ::dch/undo-footprint
                                                  (fn [footprint]
                                                    (when (and footprint (::dch/undo-footprint newer))
                                                      (merge-with into footprint (::dch/undo-footprint newer))))))]
                     (-> combined
                         (merge (merge-transaction-changes tx undo-changes redo-changes))
                         (assoc :contributions (conj (pop (:contributions tx)) contribution))))
                   combined)))))

(defn start-action
  "Registers the undo action `undo-group` as pending (see the namespace
   docstring)."
  [undo-group]
  (ptk/reify ::start-action
    ptk/UpdateEvent
    (update [_ state]
      (if (contains? (get-in state [:workspace-undo :invalidated-groups]) undo-group)
        state
        (update-in state [:workspace-undo :actions] (fnil conj #{}) undo-group)))))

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
  (when (and (not (dch/restore-edit-blocked? state (:current-file-id state)))
             (pending-action? state))
    (->> stream
         (rx/filter #(or (ptk/type? ::finish-action %)
                         (ptk/type? ::dps/reconciliation-result %)))
         (rx/take 1)
         (rx/take-until (rx/filter #(or (ptk/type? ::dwv/restore-version %)
                                        (ptk/type? ::dw/initialize-workspace %)
                                        (ptk/type? ::dw/finalize-workspace %))
                                   stream))
         (rx/map (constantly event)))))

(declare append-derived-entry drop-unsafe-derived-actions)

(defn append-undo
  "Adds to the undo stack or the active transaction. Derived work extends
   its applied action only if it can cross later edits safely. A pending
   action may create its first entry."
  [entry stack?]

  (assert (check-undo-entry entry))
  (assert (boolean? stack?))

  (ptk/reify ::append-undo
    ptk/UpdateEvent
    (update [_ state]
      (let [{:keys [actions late-actions invalidated-groups transaction items index]} (:workspace-undo state)
            group          (:undo-group entry)
            origin         (::dch/undo-origin entry)
            mixed-origins  (::dch/mixed-undo-origins entry)
            selected-after (dm/get-in state [:workspace-local :selected])
            entry          (assoc entry
                                  :selected-after selected-after
                                  :undo-groups #{group})
            index          (or index (dec (count items)))]
        (cond
          (seq mixed-origins)
          (drop-unsafe-derived-actions state entry mixed-origins)

          origin
          (append-derived-entry state entry origin false)

          (contains? invalidated-groups group)
          state

          (contains? actions group)
          (append-derived-entry state entry group true)

          ;; Without an explicit origin, work that timed out still has its
          ;; existing contract: it joins only the current action or starts
          ;; its own history entry after an intervening edit.
          (contains? late-actions group)
          (if (and (contains? (get-entry-groups (get items index)) group)
                   (empty? (:undo-changes transaction))
                   (empty? (:redo-changes transaction)))
            (append-derived-entry state entry group false)
            (let [separate-group (uuid/next)]
              (-> state
                  (update-in [:workspace-undo :late-actions] disj group)
                  (add-undo-entry (assoc entry :undo-group separate-group
                                         :undo-groups #{separate-group})))))

          ;; Some producers name the original action with its local group,
          ;; without an explicit origin. Do not stack across unsafe edits.
          (and group
               (not (contains? (get-entry-groups transaction) group))
               (or stack? transaction (not= group (:undo-group (get items index))))
               (some #(contains? (get-entry-groups %) group) (take (inc index) items)))
          (append-derived-entry state entry group false)

          (and transaction
               (not (:invalidated transaction))
               (or (not stack?)
                   (d/not-empty? (:undo-changes transaction))
                   (d/not-empty? (:redo-changes transaction))))
          (accumulate-undo-entry state entry)

          stack?
          (stack-undo-entry state entry)

          :else
          (add-undo-entry state entry))))))

(defn watch-commits
  "Records the same undo entries in the workspace and in focused event stores."
  [stream]
  (->> stream
       (rx/filter dch/changes-applied?)
       (rx/map deref)
       ;; `changes-recorded` starts the commits derived from the edit. Not
       ;; `mapcat`: it queues them and runs each one inside the end of the
       ;; one before, and about a thousand overflow the stack and stop the
       ;; store.
       (rx/merge-map
        (fn [{:keys [commit] :as transition}]
          (if-let [{:keys [entry stack]} (get-undo-entry commit)]
            (rx/of (append-undo entry stack) (dch/changes-recorded transition))
            (rx/of (dch/changes-recorded transition)))))))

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
                (-> (cond-> undo-state
                      (get-in undo-state [:transaction :invalidated])
                      (dissoc :transaction :transactions-pending))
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

(defn- get-rollback-index
  [{:keys [items history-generation]} cursor]
  (if (map? cursor)
    (let [{:keys [applied entries generation]} cursor
          ids    (mapv :history-id items)
          prefix (count (take-while applied ids))]
      (when (and (= generation history-generation)
                 (or (empty? items) (some entries ids))
                 (not-any? applied (subvec ids prefix)))
        (dec prefix)))
    cursor))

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
  its earlier ones. `undo-index` identifies the former boundary of the oldest
  reverted undo or redo commit: restore it only if it still belongs to this
  stack."
  [undo-groups undo-index]
  (ptk/reify ::forget-undo-groups
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-undo
              (fn [{:keys [items index transaction] :as undo}]
                (let [undo-index  (get-rollback-index undo undo-index)
                      reverted?   #(some undo-groups (:undo-groups %))
                      first-index (d/index-of-pred items reverted?)
                      last-index  (dec (count items))
                      index       (if (some? undo-index)
                                    (min undo-index last-index)
                                    (d/nilv index last-index))]
                  (cond-> (assoc undo :index index)
                    (some? first-index)
                    (assoc :items (subvec items 0 first-index)
                           :index (min index (dec first-index)))

                    (and (some? transaction) (not (:invalidated transaction))
                         (or (some? first-index) (reverted? transaction)))
                    (assoc :transaction
                           (assoc empty-tx :commit-group (or (:undo-group transaction)
                                                             (:commit-group transaction)))))))))))

(defn- get-entry-footprint
  [entry]
  (reduce (fn [paths contribution]
            (let [target (:file-id contribution)]
              (if-let [footprint (::dch/undo-footprint contribution)]
                (merge-with into paths footprint)
                (let [scope (if target [target] [])]
                  (-> paths
                      (update :reads conj scope)
                      (update :writes conj scope)
                      (update :unproved conj target))))))
          {:reads #{} :writes #{} :unproved #{}}
          (get-contributions entry)))

(defn- get-restore-footprint
  [file-id vern {:keys [origins] :as entry}]
  (let [groups    (get-provenance-groups entry)
        obsolete? #(and (= file-id (first %)) (not= vern (second %)))
        paths     (get-entry-footprint entry)
        relevant  (fn [path] (= file-id (first path)))]
    (assoc paths
           :groups groups
           :affected (or (some obsolete? origins)
                         (some (fn [{id :file-id version :file-vern}]
                                 (obsolete? [id version]))
                               (get-contributions entry))
                         (contains? (:unproved paths) nil)
                         (and (seq (:unproved paths))
                              (some #(not= file-id %) (:unproved paths)))
                         (and (not-every? #(= file-id (first %)) origins)
                              (some relevant (:reads paths))))
           ;; The obsolete library's data is gone, unlike the effects on
           ;; consumers. Never treat those old writes as installed-version edits.
           :reads (into #{} (remove relevant) (:reads paths))
           :writes (into #{} (remove relevant) (:writes paths)))))

(defn- get-path-prefixes
  [path]
  (map #(subvec path 0 %) (range (inc (count path)))))

(defn- add-paths
  [index paths]
  (-> index
      (update :paths into paths)
      (update :prefixes into (mapcat get-path-prefixes) paths)))

(defn- overlaps?
  [{:keys [paths prefixes]} others]
  (some #(or (contains? prefixes %) (some paths (get-path-prefixes %))) others))

(defn- conflicts?
  [reads writes other]
  (or (overlaps? writes (:reads other))
      (overlaps? writes (:writes other))
      (overlaps? reads (:writes other))))

(defn- get-dependent-entries
  [footprints seed]
  (loop [remaining (into [] (map-indexed vector) footprints)
         removed   #{}
         groups    (or (:groups seed) #{})
         reads     (add-paths {:paths #{} :prefixes #{}} (:reads seed))
         writes    (add-paths {:paths #{} :prefixes #{}} (:writes seed))]
    (let [affected (filterv (fn [[_ held]]
                              (or (:affected held)
                                  (some groups (:groups held))
                                  (conflicts? reads writes held)))
                            remaining)]
      (if (empty? affected)
        removed
        (let [newly-removed (into #{} (map first) affected)]
          (recur (filterv #(not (contains? newly-removed (first %))) remaining)
                 (into removed newly-removed)
                 (into groups (mapcat (comp :groups second)) affected)
                 (add-paths reads (mapcat (comp :reads second) affected))
                 (add-paths writes (mapcat (comp :writes second) affected))))))))

(defn get-obsolete-undo-entries
  "Indices of the entries that cannot survive replacing a linked library.
   Follow both directions of the affected actions' reads/writes and shared
   groups. The open transaction, if present, is the last entry."
  [entries file-id vern]
  (get-dependent-entries (map #(get-restore-footprint file-id vern %) entries) nil))

(defn- get-entries-with-transaction
  [{:keys [items transaction]}]
  (cond-> (or items [])
    (seq (:redo-changes transaction)) (conj transaction)))

(defn- remove-undo-entries
  "Removes whole actions without replaying them, preserving the applied prefix."
  [state entries removed]
  (if (seq removed)
    (let [{:keys [items index transaction] :as undo} (:workspace-undo state)
          end    (count items)
          index  (or index (dec end))
          groups (into #{} (comp (map entries) (mapcat get-provenance-groups)) removed)
          keep?  (fn [i] (not (contains? removed i)))
          tx?    (contains? removed end)
          group  (or (:undo-group transaction) (:commit-group transaction))
          groups (cond-> groups
                   (and tx? (:commit-group transaction)) (conj (:commit-group transaction))
                   (and tx? group) (conj group))]
      (assoc state :workspace-undo
             (cond-> (-> undo
                         (assoc :items (into [] (keep-indexed #(when (keep? %1) %2)) items)
                                :index (dec (count (filter keep? (range (inc index))))))
                         (invalidate-groups groups))
               tx? (assoc :transaction (assoc empty-tx :commit-group group :invalidated true)))))
    state))

(defn- get-order-footprint
  [entry]
  (let [{:keys [order-uncertain order-writes] :as paths} (get-entry-footprint entry)]
    (-> paths
        (update :reads into order-uncertain)
        (update :writes into order-uncertain)
        (update :writes into order-writes)
        (assoc :groups (get-provenance-groups entry)))))

(defn- drop-unsafe-derived-actions
  [state entry origins]
  (let [entries   (get-entries-with-transaction (:workspace-undo state))
        footprint (update (get-order-footprint entry) :groups into origins)]
    (remove-undo-entries state entries
                         (get-dependent-entries (map get-order-footprint entries) footprint))))

(defn- append-derived-entry
  [state entry origin pending]
  (let [{:keys [items index transaction invalidated-groups] :as undo} (:workspace-undo state)
        items   (or items [])
        index   (or index (dec (count items)))
        applied (subvec items 0 (inc index))
        row     (d/index-of-pred applied #(contains? (get-entry-groups %) origin))
        end     (when (some? row) (second (get-action-range items row)))
        suffix  (inc index)
        entries (get-entries-with-transaction undo)
        held?   (not (contains? invalidated-groups origin))]
    (cond
      (and held? (not (:invalidated transaction))
           (contains? (get-entry-groups transaction) origin))
      (accumulate-undo-entry state entry)

      (and pending (nil? row) (not-any? #(contains? (get-entry-groups %) origin) (subvec items suffix)))
      (add-undo-entry state entry)

      :else
      (let [footprint (get-order-footprint entry)
            reads     (add-paths {:paths #{} :prefixes #{}} (:reads footprint))
            writes    (add-paths {:paths #{} :prefixes #{}} (:writes footprint))
            crosses?  #(conflicts? reads writes (get-order-footprint %))
            tx?       (seq (:redo-changes transaction))]
        (if (and held? (some? end) (<= end index)
                 (not-any? crosses? (subvec applied (inc end)))
                 (not (and tx? (crosses? transaction))))
          (let [redo    (subvec items suffix)
                removed (get-dependent-entries (map get-order-footprint redo) (dissoc footprint :groups))
                state   (remove-undo-entries state entries (into #{} (map #(+ suffix %)) removed))]
            (update-in state [:workspace-undo :items end]
                       (fn [item]
                         (combine-entry item (cond-> entry
                                               (or (< end index) tx?)
                                               (assoc :selected-after (:selected-after item)))))))
          ;; The model and queue already have the contribution. Drop the
          ;; original action and dependent actions rather than reordering
          ;; their inverses or adding a fragment at the current cursor.
          (drop-unsafe-derived-actions state entry #{origin}))))))

(defn forget-other-file-versions
  "Drops whole actions invalidated by a linked library replacement."
  [state file-id vern]
  (let [entries (get-entries-with-transaction (:workspace-undo state))]
    (remove-undo-entries state entries (get-obsolete-undo-entries entries file-id vern))))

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

(defn- assure-valid-current-page
  []
  (ptk/reify ::assure-valid-current-page
    ptk/WatchEvent
    (watch [_ state _]
      (let [page-id (:current-page-id state)
            pages   (-> (dsh/lookup-file-data state)
                        (get :pages))]
        (if (some #{page-id} pages)
          (rx/empty)
          (rx/of (dcm/go-to-workspace :page-id (first pages))))))))

(defn- replay-allowed?
  [state]
  (let [edition (get-in state [:workspace-local :edition])
        drawing (get-in state [:workspace-drawing :object])]
    (and (not (blocked? state))
         (or (and (nil? edition) (nil? drawing))
             (ctl/grid-layout? (dsh/lookup-page-objects state) edition)))))

(defn- get-replay-steps
  [entries undo?]
  (let [contributions (into [] (mapcat get-contributions) entries)
        forward       (if undo? :undo-changes :redo-changes)
        inverse       (if undo? :redo-changes :undo-changes)]
    (when (and (seq contributions)
               (every? #(and (:file-id %) (some? (:file-vern %))
                             (seq (:undo-changes %)) (seq (:redo-changes %)))
                       contributions))
      (->> (if undo? (rseq contributions) contributions)
           (partition-by (juxt :file-id :file-vern))
           (mapv (fn [[first-step :as steps]]
                   (assoc (select-keys first-step [:file-id :file-vern])
                          :redo-changes (into [] (mapcat forward) steps)
                          :undo-changes (into [] (mapcat inverse) (reverse steps)))))))))

(defn- get-opening
  [state]
  (select-keys state [:current-file-id :workspace-load-id]))

(defn- replay-to-index
  [state origin dest-index selection]
  (let [{:keys [items index history-generation] :as undo} (:workspace-undo state)
        index   (or index (dec (count items)))
        opening (get-opening state)]
    (when (and (not= index dest-index) (replay-allowed? state))
      (let [entries (subvec items (inc (min dest-index index)) (inc (max dest-index index)))]
        (when-let [steps (get-replay-steps entries (< dest-index index))]
          (rx/of (dch/replay-undo
                  state steps
                  #(and (= opening (get-opening %)) (identical? undo (:workspace-undo %))
                        (replay-allowed? %))
                  #(cond-> (assoc-in % [:workspace-undo :index] dest-index)
                     (some? selection) (assoc-in [:workspace-local :selected] selection))
                  {:origin origin
                   :undo-group (uuid/next)
                   :translation (every? :translation entries)
                   :after (assure-valid-current-page)
                   :undo-index {:generation history-generation
                                :applied (into #{} (map :history-id) (take (inc index) items))
                                :entries (into #{} (map :history-id) items)}})))))))

(defn- replay-to-entry
  [origin opening entry-id]
  (ptk/reify ::replay-to-entry
    ptk/WatchEvent
    (watch [it state stream]
      (when (= opening (get-opening state))
        (let [items (get-in state [:workspace-undo :items])
              index (if (= :start entry-id)
                      -1
                      (d/index-of-pred items #(= entry-id (:history-id %))))]
          (when (some? index)
            (or (after-actions state stream it)
                (replay-to-index state origin
                                 (if (= -1 index) -1 (second (get-action-range items index)))
                                 nil))))))))

(defn undo-to-index
  "Moves History to the boundary after the row's entire action."
  ([index] (undo-to-index index nil))
  ([index entry-id]
   (ptk/reify ::undo-to-index
     ptk/WatchEvent
     (watch [it state _]
       (let [entry-id (if (= -1 index)
                        :start
                        (or entry-id (get-in state [:workspace-undo :items index :history-id])))]
         (when entry-id
           (rx/of (replay-to-entry it (get-opening state) entry-id))))))))

(def undo
  (ptk/reify ::undo
    ptk/WatchEvent
    (watch [it state stream]
      (or (after-actions state stream it)
          (let [{:keys [items index]} (:workspace-undo state)
                index (or index (dec (count items)))]
            (when-let [[start _] (and (<= 0 index) (get-action-range items index))]
              (replay-to-index state it (dec start) (get-in items [start :selected-before]))))))))

(def redo
  (ptk/reify ::redo
    ptk/WatchEvent
    (watch [it state stream]
      (or (after-actions state stream it)
          (let [{:keys [items index]} (:workspace-undo state)
                index (or index (dec (count items)))]
            (when-let [[_ end] (get-action-range items (inc index))]
              (replay-to-index state it end (get-in items [end :selected-after]))))))))
